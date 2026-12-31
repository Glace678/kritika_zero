/* 【模块职责】维护战令权威赛季、日常点数步数对账、档位解锁资格、0x9ECF 领奖与 0xF95E 同步构包。
 * 【上游入口与下游输出】P12ProgressionMiscService、BattlePassRoyalAndReturnService 与 P12CashShop 调用；只读 p4_daily_mission，读写 battle_pass_* 及 progression_reward_claim。
 * 【线程模型与不变量】0x9ECF 与 0xF250 在同一 BEGIN IMMEDIATE 事务内基于 p4_daily_mission 单调推进 unlocked_step，绝不松动付费档位门禁；校验、去重与发奖失败全量回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动校验、同步键或 0xF95E 构包后运行 BattlePassRoyalAndReturnRegression、PhaseDProgressionRegression 与 P12AllWavesRegression。
 */

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.TradeModels;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.world.zenithboss.WorldBossQueries;
import org.jfzr.redteam.guards.L069_BattlePassGuard;

/** Server-authoritative battle-pass progress, tier entitlement, and 0x9ECF reward claim service. */
public final class BattlePassRewardService {
  public static final String DEFAULT_SEASON = "S1";
  public static final int FREE_GRADE = BattlePassTrackTable.FREE_GRADE;
  public static final int PAID_GRADE = BattlePassTrackTable.PAID_GRADE;
  public static final int MAX_GRADE = BattlePassTrackTable.MAX_GRADE;
  public static final int MAX_STEP = BattlePassTrackTable.MAX_STEP;
  public static final int POINTS_PER_STEP = 100;
  public static final int S2C_SYNC_BATTLE_PASS = 0xF95E;
  public static final long DEFAULT_SEASON_DURATION_SECONDS = 30L * 86400L;

  public static final String OVERRIDE_SYNC_BP_OPCODE = "syncBattlePassOpcode";
  public static final String OVERRIDE_SYNC_BP_POINTS = "syncBattlePassBp";
  public static final String OVERRIDE_SYNC_BP_STEP = "syncBattlePassStep";
  public static final String OVERRIDE_SYNC_BP_PUSH_HEX = "syncBattlePassPushHex";

  public static final int RESULT_OK = 0;
  public static final int RESULT_INVALID_REQUEST = 1;
  public static final int RESULT_ALREADY_CLAIMED = 2;
  public static final int RESULT_SEASON_INACTIVE = 3;
  public static final int RESULT_GRADE_LOCKED = 4;
  public static final int RESULT_STEP_LOCKED = 5;
  public static final int RESULT_DELIVERY_FAILED = 6;

  public record SeasonConfig(
      String seasonId, int maxStep, int maxGrade, long startEpochSeconds, long endEpochSeconds) {
    public SeasonConfig(String seasonId, int maxStep, int maxGrade) {
      this(seasonId, maxStep, maxGrade, 0L, 0L);
    }

    public long startedAt() {
      return startEpochSeconds;
    }

    public long endedAt() {
      return endEpochSeconds;
    }
  }

  private record EntitlementMatch(String productKey, boolean alreadyBound) {}

  record SeasonPurchaseTarget(String seasonId, long expiresAtMillis) {}

  public record DailySyncResult(int bpPoints, int unlockedStep) {}

  private record ProgressRow(int unlockedStep, int maxUnlockedGrade, boolean royalUnlocked) {}

  private record ClaimOutcome(
      int resultCode,
      ProgressionRewardGrantor.GrantResult grant,
      int bpPoints,
      int unlockedStep,
      Packet syncPush) {}

  private BattlePassRewardService() {}

  public static void configureSeason(
      P12WaveStateDao stateDao, String seasonId, boolean active, int maxStep, int maxGrade) {
    configureSeason(stateDao, seasonId, active, maxStep, maxGrade, null);
  }

  public static void configureSeason(
      P12WaveStateDao stateDao,
      String seasonId,
      boolean active,
      int maxStep,
      int maxGrade,
      Long startedAtEpochSeconds) {
    stateDao.runAtomic(
        true,
        conn -> {
          configureSeason(conn, seasonId, active, maxStep, maxGrade, startedAtEpochSeconds);
          return null;
        });
  }

  public static void configureSeason(
      Connection conn, String seasonId, boolean active, int maxStep, int maxGrade)
      throws SQLException {
    configureSeason(conn, seasonId, active, maxStep, maxGrade, null);
  }

  public static void configureSeason(
      Connection conn,
      String seasonId,
      boolean active,
      int maxStep,
      int maxGrade,
      Long startedAtEpochSeconds)
      throws SQLException {
    String cleanSeason = requireSeason(seasonId);
    if (maxStep < 1 || maxStep > MAX_STEP || maxGrade < FREE_GRADE || maxGrade > MAX_GRADE) {
      throw new IllegalArgumentException("Invalid battle pass season limits");
    }
    if (startedAtEpochSeconds != null && startedAtEpochSeconds < 0L) {
      throw new IllegalArgumentException("startedAtEpochSeconds must be non-negative");
    }
    ensureSeasonWindowColumns(conn);
    long nowSec = System.currentTimeMillis() / 1000L;
    long insertStartedAt = startedAtEpochSeconds != null ? startedAtEpochSeconds : nowSec;
    long insertEndedAt = active ? 0L : nowSec;
    boolean hasEndsAt = TradeModels.columnExists(conn, "battle_pass_season", "ends_at");
    String startedAtUpdate =
        startedAtEpochSeconds != null
            ? "started_at=excluded.started_at,"
            : "started_at=CASE WHEN battle_pass_season.started_at IS NOT NULL "
                + "AND battle_pass_season.started_at > 0 "
                + "THEN battle_pass_season.started_at ELSE excluded.started_at END,";
    String endedAtUpdate =
        "ended_at=CASE WHEN excluded.active = 1 THEN 0 "
            + "WHEN battle_pass_season.ended_at IS NOT NULL AND battle_pass_season.ended_at > 0 "
            + "THEN battle_pass_season.ended_at ELSE excluded.updated_at END,";
    if (hasEndsAt) {
      long anchorStart = insertStartedAt > 0L ? insertStartedAt : nowSec;
      long insertEndsAt = anchorStart + DEFAULT_SEASON_DURATION_SECONDS;
      String sql =
          "INSERT INTO battle_pass_season"
              + "(season_id,active,max_step,max_grade,started_at,ended_at,ends_at,updated_at) "
              + "VALUES(?,?,?,?,?,?,?,?) "
              + "ON CONFLICT(season_id) DO UPDATE SET "
              + "active=excluded.active,max_step=excluded.max_step,max_grade=excluded.max_grade,"
              + startedAtUpdate
              + endedAtUpdate
              + "ends_at=COALESCE(battle_pass_season.ends_at,excluded.ends_at),"
              + "updated_at=excluded.updated_at";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setString(1, cleanSeason);
        ps.setInt(2, active ? 1 : 0);
        ps.setInt(3, maxStep);
        ps.setInt(4, maxGrade);
        ps.setLong(5, insertStartedAt);
        ps.setLong(6, insertEndedAt);
        ps.setLong(7, insertEndsAt);
        ps.setLong(8, nowSec);
        ps.executeUpdate();
      }
      return;
    }
    String sql =
        "INSERT INTO battle_pass_season"
            + "(season_id,active,max_step,max_grade,started_at,ended_at,updated_at) "
            + "VALUES(?,?,?,?,?,?,?) "
            + "ON CONFLICT(season_id) DO UPDATE SET "
            + "active=excluded.active,max_step=excluded.max_step,max_grade=excluded.max_grade,"
            + startedAtUpdate
            + endedAtUpdate
            + "updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, cleanSeason);
      ps.setInt(2, active ? 1 : 0);
      ps.setInt(3, maxStep);
      ps.setInt(4, maxGrade);
      ps.setLong(5, insertStartedAt);
      ps.setLong(6, insertEndedAt);
      ps.setLong(7, nowSec);
      ps.executeUpdate();
    }
  }

  public static void advanceProgress(
      P12WaveStateDao stateDao, int characterId, String seasonId, int unlockedStep) {
    stateDao.runAtomic(
        true,
        conn -> {
          advanceProgress(conn, characterId, seasonId, unlockedStep);
          return null;
        });
  }

  public static void advanceProgress(
      Connection conn, int characterId, String seasonId, int unlockedStep) throws SQLException {
    String cleanSeason = requireSeason(seasonId);
    if (characterId <= 0 || unlockedStep < 1 || unlockedStep > MAX_STEP) {
      throw new IllegalArgumentException("Invalid battle pass progress advancement");
    }
    String sql =
        "INSERT INTO battle_pass_progress"
            + "(character_id,season_id,unlocked_step,max_unlocked_grade,royal_unlocked,updated_at) "
            + "VALUES(?,?,?,1,0,unixepoch()) ON CONFLICT(character_id,season_id) DO UPDATE SET "
            + "unlocked_step=MAX(unlocked_step,excluded.unlocked_step),updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, cleanSeason);
      ps.setInt(3, unlockedStep);
      ps.executeUpdate();
    }
  }

  public static void unlockGrade(
      P12WaveStateDao stateDao,
      int characterId,
      String seasonId,
      int maxGrade,
      boolean royalUnlocked) {
    stateDao.runAtomic(
        true,
        conn -> {
          unlockGrade(conn, characterId, seasonId, maxGrade, royalUnlocked);
          return null;
        });
  }

  public static void unlockGrade(
      Connection conn, int characterId, String seasonId, int maxGrade, boolean royalUnlocked)
      throws SQLException {
    String cleanSeason = requireSeason(seasonId);
    if (characterId <= 0 || maxGrade < FREE_GRADE || maxGrade > MAX_GRADE) {
      throw new IllegalArgumentException("Invalid battle pass grade unlock");
    }
    String targetSeason = resolveUnlockTargetSeason(conn, cleanSeason);
    if (maxGrade > FREE_GRADE || royalUnlocked) {
      bindActivePaidEntitlement(conn, characterId, targetSeason, System.currentTimeMillis());
    }
    String sql =
        "INSERT INTO battle_pass_progress"
            + "(character_id,season_id,unlocked_step,max_unlocked_grade,royal_unlocked,updated_at) "
            + "VALUES(?,?,0,?,?,unixepoch()) ON CONFLICT(character_id,season_id) DO UPDATE SET "
            + "max_unlocked_grade=MAX(max_unlocked_grade,excluded.max_unlocked_grade),"
            + "royal_unlocked=MAX(royal_unlocked,excluded.royal_unlocked),updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, targetSeason);
      ps.setInt(3, maxGrade);
      ps.setInt(4, royalUnlocked ? 1 : 0);
      ps.executeUpdate();
    }
  }

  static String entitlementKey(String seasonId, long productId) {
    return "battle_pass:" + requireSeason(seasonId) + ":" + productId;
  }

  static SeasonPurchaseTarget resolveActiveSeasonPurchaseTarget(Connection conn)
      throws SQLException {
    SeasonConfig active = resolveActiveSeason(conn);
    if (active == null) {
      return null;
    }
    long expirySeconds = resolveSeasonExpiryEpochSeconds(conn, active.seasonId());
    return new SeasonPurchaseTarget(active.seasonId(), Math.multiplyExact(expirySeconds, 1000L));
  }

  static boolean hasActivePaidEntitlement(
      Connection conn, long characterId, String seasonId, long nowMillis) throws SQLException {
    return findEligiblePaidEntitlement(conn, characterId, seasonId, nowMillis) != null;
  }

  static boolean bindActivePaidEntitlement(
      Connection conn, long characterId, String seasonId, long nowMillis) throws SQLException {
    if (characterId <= 0L
        || seasonId == null
        || seasonId.isBlank()
        || !TradeModels.tableExists(conn, "p12_cashshop_entitlement")) {
      return false;
    }
    ensureEntitlementBindingTable(conn);
    String cleanSeason = seasonId.trim();
    EntitlementMatch match = findEligiblePaidEntitlement(conn, characterId, cleanSeason, nowMillis);
    if (match == null) {
      return false;
    }
    if (match.alreadyBound()) {
      return true;
    }
    String insertSql =
        "INSERT OR IGNORE INTO battle_pass_entitlement_binding"
            + "(character_id,product_key,season_id,bound_at) VALUES(?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(insertSql)) {
      ps.setLong(1, characterId);
      ps.setString(2, match.productKey());
      ps.setString(3, cleanSeason);
      ps.setLong(4, nowMillis);
      ps.executeUpdate();
    }
    return isBoundToSeason(conn, characterId, match.productKey(), cleanSeason);
  }

  private static EntitlementMatch findEligiblePaidEntitlement(
      Connection conn, long characterId, String seasonId, long nowMillis) throws SQLException {
    if (characterId <= 0L
        || seasonId == null
        || seasonId.isBlank()
        || !TradeModels.tableExists(conn, "p12_cashshop_entitlement")) {
      return null;
    }
    String cleanSeason = seasonId.trim();
    boolean hasBindingTable = TradeModels.tableExists(conn, "battle_pass_entitlement_binding");
    String sql =
        hasBindingTable
            ? "SELECT e.product_key, b.season_id FROM p12_cashshop_entitlement e "
                + "LEFT JOIN battle_pass_entitlement_binding b "
                + "ON b.character_id = e.character_id AND b.product_key = e.product_key "
                + "WHERE e.character_id = ? AND e.product_key LIKE 'battle_pass:%' "
                + "AND e.quantity > 0 AND (e.expires_at = 0 OR e.expires_at > ?) "
                + "ORDER BY e.product_key ASC"
            : "SELECT product_key, NULL FROM p12_cashshop_entitlement "
                + "WHERE character_id = ? AND product_key LIKE 'battle_pass:%' "
                + "AND quantity > 0 AND (expires_at = 0 OR expires_at > ?) "
                + "ORDER BY product_key ASC";
    EntitlementMatch scopedUnbound = null;
    EntitlementMatch unscopedUnbound = null;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setLong(2, nowMillis);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String productKey = rs.getString(1);
          String boundSeason = rs.getString(2);
          if (boundSeason != null && !boundSeason.equals(cleanSeason)) {
            continue;
          }
          String embeddedSeason = extractEmbeddedSeason(productKey);
          if (embeddedSeason != null && !embeddedSeason.equals(cleanSeason)) {
            continue;
          }
          if (cleanSeason.equals(boundSeason)) {
            return new EntitlementMatch(productKey, true);
          }
          if (embeddedSeason != null && scopedUnbound == null) {
            scopedUnbound = new EntitlementMatch(productKey, false);
          } else if (embeddedSeason == null && unscopedUnbound == null) {
            unscopedUnbound = new EntitlementMatch(productKey, false);
          }
        }
      }
    }
    return scopedUnbound != null ? scopedUnbound : unscopedUnbound;
  }

  private static String extractEmbeddedSeason(String productKey) {
    if (productKey == null || !productKey.startsWith("battle_pass:")) {
      return null;
    }
    String suffix = productKey.substring("battle_pass:".length());
    int sep = suffix.indexOf(':');
    if (sep <= 0) {
      return null;
    }
    return suffix.substring(0, sep).trim();
  }

  private static boolean isBoundToSeason(
      Connection conn, long characterId, String productKey, String seasonId) throws SQLException {
    String sql =
        "SELECT season_id FROM battle_pass_entitlement_binding "
            + "WHERE character_id = ? AND product_key = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setString(2, productKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && seasonId.equals(rs.getString(1));
      }
    }
  }

  private static void ensureSeasonWindowColumns(Connection conn) throws SQLException {
    if (!TradeModels.tableExists(conn, "battle_pass_season")) {
      return;
    }
    if (!TradeModels.columnExists(conn, "battle_pass_season", "started_at")) {
      try (PreparedStatement ps =
          conn.prepareStatement(
              "ALTER TABLE battle_pass_season ADD COLUMN started_at INTEGER NOT NULL DEFAULT 0")) {
        ps.executeUpdate();
      }
    }
    if (!TradeModels.columnExists(conn, "battle_pass_season", "ended_at")) {
      try (PreparedStatement ps =
          conn.prepareStatement(
              "ALTER TABLE battle_pass_season ADD COLUMN ended_at INTEGER NOT NULL DEFAULT 0")) {
        ps.executeUpdate();
      }
    }
  }

  private static void ensureEntitlementBindingTable(Connection conn) throws SQLException {
    String ddl =
        "CREATE TABLE IF NOT EXISTS battle_pass_entitlement_binding ("
            + "character_id INTEGER NOT NULL,"
            + "product_key TEXT NOT NULL,"
            + "season_id TEXT NOT NULL,"
            + "bound_at INTEGER NOT NULL,"
            + "PRIMARY KEY (character_id, product_key))";
    try (PreparedStatement ps = conn.prepareStatement(ddl)) {
      ps.executeUpdate();
    }
  }

  public static DailySyncResult syncProgressFromDailyTodo(
      P12WaveStateDao stateDao, long characterId, SeasonConfig season) {
    return stateDao.runAtomic(true, conn -> syncProgressFromDailyTodo(conn, characterId, season));
  }

  public static DailySyncResult syncProgressFromDailyTodo(
      Connection conn, long characterId, SeasonConfig season) throws SQLException {
    if (characterId <= 0L || characterId > Integer.MAX_VALUE) {
      return new DailySyncResult(0, 0);
    }
    SeasonConfig active = season == null ? resolveActiveSeason(conn) : season;
    if (active == null) {
      return new DailySyncResult(0, 0);
    }
    int totalPoints = readClaimedDailyPoints(conn, characterId, active);
    int derivedStep = Math.min(active.maxStep(), totalPoints / POINTS_PER_STEP);
    if (derivedStep > 0 && TradeModels.tableExists(conn, "battle_pass_progress")) {
      advanceProgress(conn, (int) characterId, active.seasonId(), derivedStep);
    }
    return new DailySyncResult(totalPoints, readProgress(conn, (int) characterId, active.seasonId()).unlockedStep());
  }

  public static Packet buildSyncBattlePassPush(P12WaveStateDao stateDao, long characterId) {
    return stateDao.runAtomic(
        false,
        conn -> {
          SeasonConfig active = resolveActiveSeason(conn);
          int bpPoints = readClaimedDailyPoints(conn, characterId, active);
          return buildSyncBattlePassPush(conn, characterId, active, bpPoints);
        });
  }

  public static Packet buildSyncBattlePassPush(
      P12WaveStateDao stateDao, long characterId, SeasonConfig season, int bpPoints) {
    return stateDao.runAtomic(false, conn -> buildSyncBattlePassPush(conn, characterId, season, bpPoints));
  }

  public static Packet buildSyncBattlePassPush(
      Connection conn, long characterId, SeasonConfig season, int bpPoints) throws SQLException {
    return buildSyncBattlePassPush(conn, characterId, season, bpPoints, System.currentTimeMillis());
  }

  public static Packet buildSyncBattlePassPush(
      Connection conn, long characterId, SeasonConfig season, int bpPoints, long nowMillis)
      throws SQLException {
    SeasonConfig active = season == null ? resolveActiveSeason(conn) : season;
    String seasonId = active == null ? DEFAULT_SEASON : active.seasonId();
    ProgressRow progress =
        characterId > 0L && characterId <= Integer.MAX_VALUE
            ? readProgress(conn, (int) characterId, seasonId)
            : new ProgressRow(0, FREE_GRADE, false);
    boolean paidEntitlementActive =
        active != null
            && characterId > 0L
            && hasActivePaidEntitlement(conn, characterId, seasonId, nowMillis);
    int effectiveGrade =
        (paidEntitlementActive && progress.royalUnlocked())
            ? Math.max(FREE_GRADE, progress.maxUnlockedGrade())
            : FREE_GRADE;
    long royalOid =
        (paidEntitlementActive && progress.royalUnlocked() && characterId > 0L)
            ? characterId
            : 0L;
    long expiryMicros = Phase9Payloads.micros(resolveSeasonExpiryEpochSeconds(conn, seasonId));
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("Info", "16655:17110");
    fields.put("Bp", Integer.toUnsignedLong(Math.max(0, bpPoints)));
    fields.put("Grade", (long) effectiveGrade);
    fields.put("RewardedLevel", buildRewardedLevelMap(conn, characterId, seasonId));
    fields.put("RoyalOidPlayer", royalOid);
    fields.put("SeasonExpiry", expiryMicros);
    return P12BinaryWireCodec.encodeS2c(S2C_SYNC_BATTLE_PASS, fields);
  }

  static void putSyncBattlePassOverrides(
      Map<String, Object> overrides, int bpPoints, int unlockedStep, Packet syncPush) {
    if (overrides == null || syncPush == null) {
      return;
    }
    overrides.put(OVERRIDE_SYNC_BP_OPCODE, S2C_SYNC_BATTLE_PASS);
    overrides.put(OVERRIDE_SYNC_BP_POINTS, Math.max(0, bpPoints));
    overrides.put(OVERRIDE_SYNC_BP_STEP, Math.max(0, unlockedStep));
    overrides.put(OVERRIDE_SYNC_BP_PUSH_HEX, HexFormat.of().formatHex(syncPush.body()));
    appendPushPacket(overrides, syncPush);
  }

  private static void appendPushPacket(Map<String, Object> overrides, Packet pushPacket) {
    Object existing = overrides.get(WorldBossQueries.PUSH_PACKETS_KEY);
    if (existing instanceof List<?> current) {
      List<Packet> combined = new ArrayList<>(current.size() + 1);
      for (Object item : current) {
        if (item instanceof Packet packet) {
          combined.add(packet);
        }
      }
      combined.add(pushPacket);
      overrides.put(WorldBossQueries.PUSH_PACKETS_KEY, combined);
      return;
    }
    overrides.put(WorldBossQueries.PUSH_PACKETS_KEY, List.of(pushPacket));
  }
  static void handleRewardRequest(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    int[] parsed = parseGradeAndStep(packet.body());
    int grade = parsed[0];
    int step = parsed[1];
    if (characterId <= 0 || grade < FREE_GRADE || grade > MAX_GRADE || step < 1 || step > MAX_STEP) {
      markRejected(overrides, Math.max(0, grade), Math.max(0, step), RESULT_INVALID_REQUEST);
      return;
    }
    long nowMillis = System.currentTimeMillis();
    ClaimOutcome outcome;
    try {
      outcome =
          stateDao.runAtomic(true, conn -> claimAtomic(conn, characterId, grade, step, nowMillis));
    } catch (BusinessRejectionException rejected) {
      markRejected(overrides, grade, step, RESULT_DELIVERY_FAILED);
      return;
    }
    applyOutcome(overrides, grade, step, outcome);
  }

  private static int[] parseGradeAndStep(byte[] body) {
    if (body == null || body.length < 4) {
      return new int[] {0, 0};
    }
    PacketReader reader = new PacketReader(body);
    if (body.length >= 8) {
      return new int[] {(int) reader.u32(), (int) reader.u32()};
    }
    return new int[] {FREE_GRADE, (int) reader.u32()};
  }

  private static ClaimOutcome claimAtomic(
      Connection conn, int characterId, int grade, int step, long nowMillis) throws SQLException {
    if (!hasCharacterRow(conn, characterId)) {
      return new ClaimOutcome(RESULT_INVALID_REQUEST, null, 0, 0, null);
    }
    SeasonConfig season = resolveActiveSeason(conn);
    if (season == null) {
      return new ClaimOutcome(RESULT_SEASON_INACTIVE, null, 0, 0, null);
    }
    DailySyncResult synced = syncProgressFromDailyTodo(conn, characterId, season);
    ProgressRow progress = readProgress(conn, characterId, season.seasonId());
    int code;
    ProgressionRewardGrantor.GrantResult grant = null;
    if (grade > season.maxGrade() || grade > progress.maxUnlockedGrade()) {
      code = RESULT_GRADE_LOCKED;
    } else if (grade > FREE_GRADE
        && (!progress.royalUnlocked()
            || !bindActivePaidEntitlement(conn, characterId, season.seasonId(), nowMillis))) {
      code = RESULT_GRADE_LOCKED;
    } else if (step > season.maxStep() || step > progress.unlockedStep()) {
      code = RESULT_STEP_LOCKED;
    } else {
      BattlePassTrackTable.TrackReward reward = BattlePassTrackTable.lookup(grade, step);
      if (reward == null) {
        code = RESULT_INVALID_REQUEST;
      } else {
        grant = executeGrant(conn, characterId, season.seasonId(), grade, step, reward);
        code = grant.newlyClaimed() ? RESULT_OK : RESULT_ALREADY_CLAIMED;
      }
    }
    Packet push = buildSyncBattlePassPush(conn, characterId, season, synced.bpPoints(), nowMillis);
    return new ClaimOutcome(code, grant, synced.bpPoints(), progress.unlockedStep(), push);
  }

  private static ProgressionRewardGrantor.GrantResult executeGrant(
      Connection conn, int characterId, String seasonId, int grade, int step,
      BattlePassTrackTable.TrackReward reward) throws SQLException {
    try {
      return grantTrackReward(conn, characterId, seasonId, grade, step, reward);
    } catch (SQLException ex) {
      throw ex;
    } catch (RewardInventory.Full | IllegalArgumentException | ArithmeticException rejected) {
      throw new BusinessRejectionException("Battle pass delivery rejected: " + rejected.getMessage());
    } catch (Exception ex) {
      throw new SQLException("Battle pass reward grant failed", ex);
    }
  }

  private static ProgressionRewardGrantor.GrantResult grantTrackReward(
      Connection conn, int characterId, String seasonId, int grade, int step,
      BattlePassTrackTable.TrackReward reward) throws Exception {
    ProgressionRewardGrantor.ensureSchema(conn);
    Map<String, Integer> usableItems = resolveUsableItems(conn, reward.items());
    String rewardKey = seasonId.trim() + "_g" + grade + "_s" + step;
    if (!insertClaimRow(conn, characterId, rewardKey, usableItems, reward.gold())) {
      return new ProgressionRewardGrantor.GrantResult(
          false, 0L, readGold(conn, characterId), List.of(),
          ProgressionRewardGrantor.SCOPE_BATTLE_PASS, rewardKey);
    }
    List<FeatureDb.InventoryChange> granted = new ArrayList<>();
    for (Map.Entry<String, Integer> entry : usableItems.entrySet()) {
      granted.addAll(RewardInventory.give(conn, characterId, entry.getKey(), entry.getValue()));
    }
    long newGold = addGold(conn, characterId, reward.gold());
    return new ProgressionRewardGrantor.GrantResult(
        true, reward.gold(), newGold, List.copyOf(granted),
        ProgressionRewardGrantor.SCOPE_BATTLE_PASS, rewardKey);
  }

  private static boolean insertClaimRow(
      Connection conn, int characterId, String rewardKey, Map<String, Integer> items, long gold)
      throws SQLException {
    String sql =
        "INSERT OR IGNORE INTO progression_reward_claim"
            + "(character_id,reward_scope,reward_key,items_summary,gold_granted,claimed_at) "
            + "VALUES(?,?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setString(2, ProgressionRewardGrantor.SCOPE_BATTLE_PASS);
      ps.setString(3, rewardKey);
      ps.setString(4, items.toString());
      ps.setLong(5, gold);
      ps.setLong(6, System.currentTimeMillis() / 1000L);
      return ps.executeUpdate() > 0;
    }
  }

  private static Map<String, Integer> resolveUsableItems(
      Connection conn, Map<String, Integer> configured) throws SQLException {
    Map<String, Integer> usable = new LinkedHashMap<>();
    if (configured.isEmpty()
        || !TradeModels.tableExists(conn, "ItemInfo")
        || !TradeModels.tableExists(conn, "inventory_tab_map")) {
      return usable;
    }
    for (Map.Entry<String, Integer> entry : configured.entrySet()) {
      if (isItemUsable(conn, entry.getKey())) {
        usable.put(entry.getKey(), entry.getValue());
      }
    }
    return usable;
  }

  private static boolean isItemUsable(Connection conn, String itemId) throws SQLException {
    String sql =
        "SELECT 1 FROM ItemInfo i JOIN inventory_tab_map m ON m.code=i.InventoryTab "
            + "AND m.code<>'PENDING' WHERE i.Id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static long readGold(Connection conn, int characterId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalArgumentException("Unknown character: " + characterId);
        }
        return rs.getLong(1);
      }
    }
  }

  private static long addGold(Connection conn, int characterId, long delta) throws SQLException {
    long next = Math.addExact(readGold(conn, characterId), delta);
    if (next < 0L || next > Integer.MAX_VALUE) {
      throw new IllegalArgumentException("Gold overflow during battle pass grant");
    }
    try (PreparedStatement ps =
        conn.prepareStatement("UPDATE game_character SET gold=? WHERE id=?")) {
      ps.setLong(1, next);
      ps.setInt(2, characterId);
      if (ps.executeUpdate() != 1) {
        throw new IllegalStateException("Character gold update failed");
      }
    }
    return next;
  }

  private static String resolveUnlockTargetSeason(Connection conn, String requestedSeason)
      throws SQLException {
    if (!DEFAULT_SEASON.equals(requestedSeason)) {
      return requestedSeason;
    }
    SeasonConfig active = resolveActiveSeason(conn);
    if (active != null && !DEFAULT_SEASON.equals(active.seasonId())) {
      return active.seasonId();
    }
    return requestedSeason;
  }

  static String resolveActiveSeasonId(Connection conn) throws SQLException {
    SeasonConfig season = resolveActiveSeason(conn);
    return season == null ? null : season.seasonId();
  }

  static SeasonConfig resolveActiveSeason(Connection conn) throws SQLException {
    SeasonConfig active =
        L069_BattlePassGuard.resolveActiveUnexpiredSeason(
            conn, System.currentTimeMillis() / 1000L);
    if (active == null) {
      return null;
    }
    return enrichSeasonWindow(conn, active);
  }

  private static SeasonConfig enrichSeasonWindow(Connection conn, SeasonConfig season)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "battle_pass_season")) {
      return season;
    }
    boolean hasStarted = TradeModels.columnExists(conn, "battle_pass_season", "started_at");
    boolean hasEnded = TradeModels.columnExists(conn, "battle_pass_season", "ended_at");
    boolean hasEnds = TradeModels.columnExists(conn, "battle_pass_season", "ends_at");
    if (!hasStarted && !hasEnded && !hasEnds) {
      return season;
    }
    String startExpr = hasStarted ? "COALESCE(started_at, 0)" : "0";
    String endedExpr = hasEnded ? "COALESCE(ended_at, 0)" : "0";
    String endsExpr = hasEnds ? "COALESCE(ends_at, 0)" : "0";
    String sql =
        "SELECT "
            + startExpr
            + ", "
            + endedExpr
            + ", "
            + endsExpr
            + " FROM battle_pass_season WHERE season_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, season.seasonId());
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return season;
        }
        long startedAt = Math.max(0L, rs.getLong(1));
        long endedAt = Math.max(0L, rs.getLong(2));
        long endsAt = Math.max(0L, rs.getLong(3));
        long effectiveEnd = resolveEffectiveEnd(endedAt, endsAt);
        return new SeasonConfig(
            season.seasonId(), season.maxStep(), season.maxGrade(), startedAt, effectiveEnd);
      }
    }
  }

  private static long resolveEffectiveEnd(long endedAt, long endsAt) {
    if (endedAt > 0L && endsAt > 0L) {
      return Math.min(endedAt, endsAt);
    }
    return endedAt > 0L ? endedAt : endsAt;
  }

  private static int readClaimedDailyPoints(
      Connection conn, long characterId, SeasonConfig season) throws SQLException {
    if (characterId <= 0L || season == null || !TradeModels.tableExists(conn, "p4_daily_mission")) {
      return 0;
    }
    long windowStart = Math.max(1L, season.startedAt());
    long windowEnd = season.endedAt();
    if (windowEnd > 0L && windowEnd < windowStart) {
      return 0;
    }
    String sql =
        windowEnd > 0L
            ? "SELECT COALESCE(SUM(points), 0) FROM p4_daily_mission "
                + "WHERE owner = ? AND claimed_at >= ? AND claimed_at <= ?"
            : "SELECT COALESCE(SUM(points), 0) FROM p4_daily_mission "
                + "WHERE owner = ? AND claimed_at >= ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setLong(2, windowStart);
      if (windowEnd > 0L) {
        ps.setLong(3, windowEnd);
      }
      try (ResultSet rs = ps.executeQuery()) {
        long total = rs.next() ? rs.getLong(1) : 0L;
        return (int) Math.max(0L, Math.min(Integer.MAX_VALUE, total));
      }
    }
  }

  private static P12BinaryWireCodec.ContainerPayload buildRewardedLevelMap(
      Connection conn, long characterId, String seasonId) throws SQLException {
    if (characterId <= 0L || !TradeModels.tableExists(conn, "progression_reward_claim")) {
      return P12BinaryWireCodec.ContainerPayload.mapOf(List.of());
    }
    Map<Integer, Integer> maxStepByGrade = new TreeMap<>();
    String prefix = seasonId + "_g";
    String sql =
        "SELECT reward_key FROM progression_reward_claim "
            + "WHERE character_id = ? AND reward_scope = ? AND reward_key LIKE ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setString(2, ProgressionRewardGrantor.SCOPE_BATTLE_PASS);
      ps.setString(3, prefix + "%");
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          parseClaimKey(rs.getString(1), prefix, maxStepByGrade);
        }
      }
    }
    List<Map.Entry<byte[], byte[]>> entries = new ArrayList<>(maxStepByGrade.size());
    for (Map.Entry<Integer, Integer> entry : maxStepByGrade.entrySet()) {
      entries.add(
          Map.entry(
              new PacketWriter().u32(entry.getKey()).toByteArray(),
              new PacketWriter().u32(entry.getValue()).toByteArray()));
    }
    return P12BinaryWireCodec.ContainerPayload.mapOf(entries);
  }

  private static void parseClaimKey(
      String key, String prefix, Map<Integer, Integer> maxStepByGrade) {
    if (key == null || !key.startsWith(prefix)) {
      return;
    }
    int stepSep = key.indexOf("_s", prefix.length());
    if (stepSep <= prefix.length() || stepSep + 2 >= key.length()) {
      return;
    }
    int grade = parsePositiveInt(key.substring(prefix.length(), stepSep));
    int step = parsePositiveInt(key.substring(stepSep + 2));
    if (grade >= FREE_GRADE && step >= 1) {
      maxStepByGrade.merge(grade, step, Math::max);
    }
  }

  private static int parsePositiveInt(String text) {
    if (text.isEmpty() || text.length() > 9) {
      return -1;
    }
    for (int i = 0; i < text.length(); i++) {
      char ch = text.charAt(i);
      if (ch < '0' || ch > '9') {
        return -1;
      }
    }
    return Integer.parseInt(text);
  }

  static long resolveSeasonExpiryEpochSeconds(Connection conn, String seasonId)
      throws SQLException {
    long nowEpoch = System.currentTimeMillis() / 1000L;
    if (!TradeModels.tableExists(conn, "battle_pass_season")) {
      return nowEpoch + DEFAULT_SEASON_DURATION_SECONDS;
    }
    boolean hasWindowCols = hasSeasonWindowColumns(conn);
    String sql =
        hasWindowCols
            ? "SELECT started_at, ends_at, updated_at FROM battle_pass_season WHERE season_id = ?"
            : "SELECT updated_at FROM battle_pass_season WHERE season_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, seasonId);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          long startedAt = hasWindowCols ? rs.getLong(1) : 0L;
          long endsAt = hasWindowCols ? rs.getLong(2) : 0L;
          long updatedAt = hasWindowCols ? rs.getLong(3) : rs.getLong(1);
          long startEpoch = resolveWindowStart(startedAt, updatedAt, nowEpoch);
          return resolveWindowEnd(endsAt, startEpoch);
        }
      }
    }
    return nowEpoch + DEFAULT_SEASON_DURATION_SECONDS;
  }

  private static boolean hasSeasonWindowColumns(Connection conn) throws SQLException {
    return TradeModels.columnExists(conn, "battle_pass_season", "started_at")
        && TradeModels.columnExists(conn, "battle_pass_season", "ends_at");
  }

  private static long resolveWindowStart(long startedAt, long updatedAt, long fallback) {
    if (startedAt > 0L) {
      return startedAt;
    }
    if (updatedAt > 0L) {
      return updatedAt;
    }
    return fallback;
  }

  private static long resolveWindowEnd(long endsAt, long startEpoch) {
    if (endsAt > 0L) {
      return endsAt;
    }
    return startEpoch + DEFAULT_SEASON_DURATION_SECONDS;
  }

  private static ProgressRow readProgress(Connection conn, int characterId, String seasonId)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "battle_pass_progress")) {
      return new ProgressRow(0, FREE_GRADE, false);
    }
    String sql =
        "SELECT unlocked_step, max_unlocked_grade, royal_unlocked "
            + "FROM battle_pass_progress WHERE character_id = ? AND season_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, seasonId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return new ProgressRow(0, FREE_GRADE, false);
        }
        return new ProgressRow(rs.getInt(1), rs.getInt(2), rs.getInt(3) != 0);
      }
    }
  }

  private static boolean hasCharacterRow(Connection conn, int characterId) throws SQLException {
    if (!TradeModels.tableExists(conn, "game_character")) {
      return false;
    }
    try (PreparedStatement ps = conn.prepareStatement("SELECT 1 FROM game_character WHERE id = ?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void applyOutcome(
      Map<String, Object> overrides, int grade, int step, ClaimOutcome outcome) {
    putSyncBattlePassOverrides(
        overrides, outcome.bpPoints(), outcome.unlockedStep(), outcome.syncPush());
    if (outcome.resultCode() == RESULT_OK && outcome.grant() != null) {
      ProgressionRewardGrantor.GrantResult grant = outcome.grant();
      overrides.put("Result", RESULT_OK);
      overrides.put("Grade", grade);
      overrides.put("Level", step);
      overrides.put("RewardGranted", true);
      overrides.put("GoldGranted", grant.goldGranted());
      overrides.put("DuplicateClaim", false);
      overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
      if (!grant.items().isEmpty()) {
        overrides.put(P12StockSaveBridge.STOCK_ITEMS_SYNC_KEY, grant.items());
      }
      return;
    }
    boolean duplicate = outcome.resultCode() == RESULT_ALREADY_CLAIMED;
    overrides.put("Result", outcome.resultCode());
    overrides.put("Grade", grade);
    overrides.put("Level", step);
    overrides.put("RewardGranted", false);
    overrides.put("GoldGranted", 0L);
    overrides.put("DuplicateClaim", duplicate);
  }

  private static void markRejected(
      Map<String, Object> overrides, int grade, int step, int resultCode) {
    overrides.put("Result", resultCode);
    overrides.put("Grade", grade);
    overrides.put("Level", step);
    overrides.put("RewardGranted", false);
    overrides.put("GoldGranted", 0L);
    overrides.put("DuplicateClaim", false);
  }

  private static String requireSeason(String seasonId) {
    if (seasonId == null || seasonId.isBlank()) {
      throw new IllegalArgumentException("Season id is required");
    }
    return seasonId.trim();
  }
}

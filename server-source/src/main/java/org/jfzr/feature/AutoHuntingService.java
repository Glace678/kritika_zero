/* 【模块职责】管理自动挂机狩猎（0xDA0D/0x7AF6/0xEDBA）的权威状态机、独立表持久化、经验升级结算与登录动态投影。
 * 【上游入口与下游输出】P12ProgressionMiscService 委派入场/领奖/取消；读写 p12_auto_hunting_session 与角色金币/背包/经验，并导出登录投影。
 * 【线程模型与不变量】建表独立预提交防回滚撤销；入场、发奖（含经验）、取消均在单次 runAtomic 内按 IDLE/ACTIVE/REWARDED/CANCELLED 流转。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更时长上限、经验系数或投影字段后运行 AutoHuntingStateMachineRegression 与 P12AllWavesRegression。
 */

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.regex.Pattern;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterProgressionDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.TradeModels;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleProtocolDefaults;
import org.jfzr.session.Session;
import org.jfzr.social.community.SocialBody;

public final class AutoHuntingService {
  public static final String TABLE_NAME = "p12_auto_hunting_session";
  public static final String STATUS_IDLE = "IDLE";
  public static final String STATUS_ACTIVE = "ACTIVE";
  public static final String STATUS_REWARDED = "REWARDED";
  public static final String STATUS_CANCELLED = "CANCELLED";
  public static final String REWARD_SCOPE = "AUTO_HUNTING";
  public static final int MAX_STEP_LEVEL = 100;
  public static final int MAX_SESSION_MINUTES = 480;
  public static final int MAX_DAILY_MINUTES = 480;
  public static final int MAX_DAILY_REWARDS = 8;
  public static final long REENTRY_COOLDOWN_SECONDS = 60L;
  public static final long GOLD_PER_MINUTE_BASE = 50L;
  public static final long GOLD_PER_MINUTE_STEP = 25L;
  // 保守默认离线挂机经验系数（仓库静态库缺失 AutoHuntingInfo.xml，待原版表校准）
  public static final long EXP_PER_MINUTE_BASE = 20L;
  public static final long EXP_PER_MINUTE_STEP = 10L;

  private static final List<String> FULL_PROGRESSION_TABLES =
      List.of(
          "character_progression",
          "character_exp_event",
          "character_exp_curve",
          "gameplay_setting",
          "SkillPointPerLevelInfo",
          "SkillPointInfo",
          "ClassInfo");

  private static final int MAX_REGION_ID_LENGTH = 64;
  private static final Pattern REGION_ID_PATTERN =
      Pattern.compile("^[A-Za-z0-9_-]{1," + MAX_REGION_ID_LENGTH + "}$");
  private static final long MIN_REWARD_SECONDS = 60L;
  private static final int MAX_REWARD_STONES = 10;
  private static final String REWARD_ITEM_ID = "Event_Bind_EnhanceStone";
  private static final Pattern STAGE_PATTERN = Pattern.compile("[A-Za-z0-9_.-]{1," + MAX_REGION_ID_LENGTH + "}");
  private static final Set<String> DEFAULT_ALLOWED_REGIONS =
      Set.of(
          "Region_Forest", "Region_Low", "Region_High", "Region_Other",
          "Region_Cap", "Region_X", "Region_Plains", "Region_Ruins", "Region_Volcano");
  private static final List<String> FORBIDDEN_STAGE_TOKENS =
      List.of(
          "village", "town", "lobby", "plaza", "square", "hub", "tutorial",
          "pvp", "arena", "raid", "worldboss", "cinematic", "guildwar", "bossrush");
  private static final List<String> ALLOWED_STAGE_PREFIXES =
      List.of("stage", "field", "region", "hunt", "autohunt", "ep");
  private static volatile Set<String> allowedRegions = DEFAULT_ALLOWED_REGIONS;

  private static final String CREATE_TABLE_SQL =
      "CREATE TABLE IF NOT EXISTS p12_auto_hunting_session ("
          + "character_id INTEGER PRIMARY KEY, region_id TEXT NOT NULL DEFAULT '',"
          + "step_level INTEGER NOT NULL DEFAULT 0, status TEXT NOT NULL DEFAULT 'IDLE',"
          + "started_at INTEGER NOT NULL DEFAULT 0, settled_at INTEGER NOT NULL DEFAULT 0,"
          + "hunting_time_min INTEGER NOT NULL DEFAULT 0, last_claim_key TEXT NOT NULL DEFAULT '',"
          + "daily_day_key TEXT NOT NULL DEFAULT '', daily_minutes_used INTEGER NOT NULL DEFAULT 0,"
          + "daily_reward_count INTEGER NOT NULL DEFAULT 0, cooldown_until INTEGER NOT NULL DEFAULT 0,"
          + "updated_at INTEGER NOT NULL DEFAULT 0)";

  private static final AutoHuntingSnapshot IDLE_SNAPSHOT =
      new AutoHuntingSnapshot("", 0, STATUS_IDLE, 0L, 0L, 0, "", false);

  private static final WeakHashMap<Database, Boolean> SCHEMA_COMMITTED = new WeakHashMap<>();

  public record AutoHuntingSnapshot(
      String regionId, int stepLevel, String status, long startedAt, long settledAt,
      int huntingTimeMin, String dailyDayKey, boolean isTodayAutoHunting) {}

  private record SessionRow(
      String regionId, int stepLevel, String status, long startedAt,
      String dailyDayKey, int dailyMinutesUsed, int dailyRewardCount, long cooldownUntil) {}

  private record SettlementResult(
      List<FeatureDb.InventoryChange> grantedItems,
      CharacterProgressionDao.Change progressionChange) {}

  private AutoHuntingService() {}

  public static Set<String> allowedRegions() {
    return allowedRegions;
  }

  public static void configureAllowedRegions(Set<String> regions) {
    allowedRegions =
        (regions == null || regions.isEmpty()) ? DEFAULT_ALLOWED_REGIONS : Set.copyOf(regions);
  }

  public static void resetAllowedRegions() {
    allowedRegions = DEFAULT_ALLOWED_REGIONS;
  }

  public static void enter(
      P12WaveStateDao stateDao, int characterId, Session clientSession,
      Packet packet, Map<String, Object> overrides) {
    Packet decoded = SocialBody.businessPacket(clientSession, packet);
    SocialBody body = new SocialBody(decoded);
    String regionId = body.id();
    int stepLevel = body.positive();
    body.done();
    requireValidHuntingSession(characterId, clientSession);
    SocialBody.require(
        regionId != null && REGION_ID_PATTERN.matcher(regionId).matches(), "invalid regionId");
    SocialBody.require(stepLevel <= MAX_STEP_LEVEL, "stepLevel out of range");

    ensureSchemaCommitted(stateDao);
    long nowEpoch = Instant.now().getEpochSecond();
    String dayKey = businessDayKey(nowEpoch);
    stateDao.runAtomic(true, conn -> {
      int level = requireCharacterLevel(conn, characterId);
      SocialBody.require(level >= stepLevel, "character level below step requirement");
      verifyRegionAllowed(conn, regionId);
      SessionRow existing = readSession(conn, characterId);
      SocialBody.require(
          existing == null || !STATUS_ACTIVE.equals(existing.status()),
          "auto hunting session already active");
      SocialBody.require(
          existing == null || nowEpoch >= existing.cooldownUntil(),
          "auto hunting reentry cooldown active");
      boolean sameDay = existing != null && dayKey.equals(existing.dailyDayKey());
      int usedMinutes = sameDay ? Math.max(0, existing.dailyMinutesUsed()) : 0;
      int rewardCount = sameDay ? Math.max(0, existing.dailyRewardCount()) : 0;
      SocialBody.require(usedMinutes < MAX_DAILY_MINUTES, "daily auto hunting minutes exhausted");
      SocialBody.require(rewardCount < MAX_DAILY_REWARDS, "daily auto hunting reward limit reached");
      upsertActiveSession(
          conn, characterId, regionId, stepLevel, nowEpoch, dayKey, usedMinutes, rewardCount);
      syncProgressionState(conn, characterId, STATUS_ACTIVE, stepLevel, nowEpoch * 1000L);
      return null;
    });

    byte[] oidBytes = new PacketWriter().u64(characterId).toByteArray();
    overrides.put("OidPlayers", ContainerPayload.arrayOf(List.of(oidBytes), 0));
    overrides.put("Result", 0);
  }

  public static void reward(
      P12WaveStateDao stateDao, int characterId, Session clientSession,
      Packet packet, Map<String, Object> overrides) {
    Packet decoded = SocialBody.businessPacket(clientSession, packet);
    new SocialBody(decoded).done();
    requireValidHuntingSession(characterId, clientSession);

    ensureSchemaCommitted(stateDao);
    long nowEpoch = Instant.now().getEpochSecond();
    String dayKey = businessDayKey(nowEpoch);
    SettlementResult settlement =
        stateDao.runAtomic(true, conn -> settleActiveSession(conn, characterId, nowEpoch, dayKey));

    byte[] resultEntry = new PacketWriter().u32(0).toByteArray();
    overrides.put("Results", ContainerPayload.arrayOf(List.of(resultEntry), 0));
    overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, true);
    if (settlement.grantedItems() != null && !settlement.grantedItems().isEmpty()) {
      overrides.put(P12StockSaveBridge.STOCK_ITEMS_SYNC_KEY, settlement.grantedItems());
    }
    if (settlement.progressionChange() != null && settlement.progressionChange().applied()) {
      overrides.put(P12StockSaveBridge.PROGRESSION_SYNC_KEY, settlement.progressionChange());
    }
  }

  public static void cancel(
      P12WaveStateDao stateDao, int characterId, Session clientSession,
      Packet packet, Map<String, Object> overrides) {
    Packet decoded = SocialBody.businessPacket(clientSession, packet);
    new SocialBody(decoded).done();
    requireValidHuntingSession(characterId, clientSession);

    ensureSchemaCommitted(stateDao);
    long nowEpoch = Instant.now().getEpochSecond();
    long cooldownUntil = nowEpoch + REENTRY_COOLDOWN_SECONDS;
    stateDao.runAtomic(true, conn -> {
      String sql =
          "UPDATE p12_auto_hunting_session SET status=?, started_at=0, cooldown_until=?, updated_at=? "
              + "WHERE character_id=? AND status=?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setString(1, STATUS_CANCELLED);
        ps.setLong(2, cooldownUntil);
        ps.setLong(3, nowEpoch);
        ps.setInt(4, characterId);
        ps.setString(5, STATUS_ACTIVE);
        SocialBody.require(ps.executeUpdate() == 1, "no active auto hunting session");
      }
      syncProgressionState(conn, characterId, STATUS_CANCELLED, 0, nowEpoch * 1000L);
      return null;
    });

    overrides.put("OidPlayer", (long) characterId);
    overrides.put("Result", 0);
  }

  public static AutoHuntingSnapshot loadSnapshot(Connection conn, int characterId)
      throws SQLException {
    if (characterId <= 0 || !TradeModels.tableExists(conn, TABLE_NAME)) {
      return IDLE_SNAPSHOT;
    }
    String sql =
        "SELECT region_id, step_level, status, started_at, settled_at, "
            + "hunting_time_min, daily_day_key "
            + "FROM p12_auto_hunting_session WHERE character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return IDLE_SNAPSHOT;
        }
        String dayKey = rs.getString(7);
        boolean today = businessDayKey(Instant.now().getEpochSecond()).equals(dayKey);
        return new AutoHuntingSnapshot(
            rs.getString(1), rs.getInt(2), rs.getString(3), rs.getLong(4),
            rs.getLong(5), rs.getInt(6), dayKey, today);
      }
    }
  }

  public static Map<String, Object> toDynamicAutoHunting(AutoHuntingSnapshot snapshot) {
    AutoHuntingSnapshot safe = snapshot == null ? IDLE_SNAPSHOT : snapshot;
    long startMicros = safe.startedAt() > 0L
        ? RoleProtocolDefaults.micros(
            LocalDateTime.ofInstant(Instant.ofEpochSecond(safe.startedAt()), ZoneOffset.UTC))
        : 0L;
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("RegionId", safe.regionId() == null ? "" : safe.regionId());
    out.put("HuntingTimeMin", (long) Math.max(0, safe.huntingTimeMin()));
    out.put("StartTime", startMicros);
    out.put("StepLevel", (long) Math.max(0, safe.stepLevel()));
    return out;
  }

  public static long toIsTodayAutoHuntingFlag(AutoHuntingSnapshot snapshot) {
    return snapshot != null && snapshot.isTodayAutoHunting() ? 1L : 0L;
  }

  public static long computeExpReward(int cappedMinutes, int stepLevel) {
    int minutes = Math.max(0, Math.min(cappedMinutes, MAX_SESSION_MINUTES));
    int step = Math.max(0, Math.min(stepLevel, MAX_STEP_LEVEL));
    long perMinute =
        Math.addExact(EXP_PER_MINUTE_BASE, Math.multiplyExact((long) step, EXP_PER_MINUTE_STEP));
    return Math.multiplyExact((long) minutes, perMinute);
  }

  @SuppressWarnings("unchecked")
  public static void applyDynamicProjection(
      Connection conn, int characterId, Map<String, Object> dynamicValues) throws SQLException {
    if (conn == null || dynamicValues == null) {
      return;
    }
    AutoHuntingSnapshot snapshot = loadSnapshot(conn, characterId);
    dynamicValues.put("AutoHunting", toDynamicAutoHunting(snapshot));
    Object preventionObj = dynamicValues.get("CurrentPreventLeaving");
    if (preventionObj instanceof Map<?, ?>) {
      ((Map<String, Object>) preventionObj)
          .put("IsTodayAutoHunting", toIsTodayAutoHuntingFlag(snapshot));
    }
  }

  private static void verifyRegionAllowed(Connection conn, String regionId) throws SQLException {
    SocialBody.require(
        regionId != null && REGION_ID_PATTERN.matcher(regionId).matches(), "invalid regionId");
    boolean hasRegionTable =
        TradeModels.tableExists(conn, "RegionInfo")
            && TradeModels.columnExists(conn, "RegionInfo", "Id");
    boolean hasStageTable =
        TradeModels.tableExists(conn, "StageInfo")
            && TradeModels.columnExists(conn, "StageInfo", "Id");
    if (!hasRegionTable && !hasStageTable) {
      SocialBody.require(allowedRegions.contains(regionId), "unregistered auto hunting region");
      return;
    }
    boolean allowed = (hasRegionTable && regionExistsInTable(conn, "RegionInfo", regionId))
        || (hasStageTable && regionExistsInTable(conn, "StageInfo", regionId));
    SocialBody.require(allowed, "unknown auto hunting region");
  }

  private static boolean regionExistsInTable(Connection conn, String table, String regionId)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement("SELECT 1 FROM " + table + " WHERE Id=? LIMIT 1")) {
      ps.setString(1, regionId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void ensureSchemaCommitted(P12WaveStateDao stateDao) {
    Database db = stateDao.database();
    synchronized (SCHEMA_COMMITTED) {
      if (Boolean.TRUE.equals(SCHEMA_COMMITTED.get(db))) {
        return;
      }
      stateDao.runAtomic(true, conn -> {
        try (Statement st = conn.createStatement()) {
          st.execute(CREATE_TABLE_SQL);
        }
        ensureExtraColumns(conn);
        ProgressionRewardGrantor.ensureSchema(conn);
        return null;
      });
      SCHEMA_COMMITTED.put(db, Boolean.TRUE);
    }
  }

  private static void ensureExtraColumns(Connection conn) throws SQLException {
    for (String col : List.of("daily_minutes_used", "daily_reward_count", "cooldown_until")) {
      if (!TradeModels.columnExists(conn, TABLE_NAME, col)) {
        try (Statement st = conn.createStatement()) {
          st.execute("ALTER TABLE " + TABLE_NAME + " ADD COLUMN " + col + " INTEGER NOT NULL DEFAULT 0");
        }
      }
    }
  }

  private static SettlementResult settleActiveSession(
      Connection conn, int characterId, long nowEpoch, String dayKey) throws SQLException {
    requireCharacterLevel(conn, characterId);
    SessionRow session = readSession(conn, characterId);
    SocialBody.require(
        session != null && STATUS_ACTIVE.equals(session.status()) && session.startedAt() > 0L,
        "no active auto hunting session");
    verifyRegionAllowed(conn, session.regionId());
    long elapsedSeconds = nowEpoch - session.startedAt();
    SocialBody.require(elapsedSeconds >= MIN_REWARD_SECONDS, "hunting duration below minimum");
    boolean sameDay = dayKey.equals(session.dailyDayKey());
    int usedMinutes = sameDay ? Math.max(0, session.dailyMinutesUsed()) : 0;
    int rewardCount = sameDay ? Math.max(0, session.dailyRewardCount()) : 0;
    int remainingMinutes = MAX_DAILY_MINUTES - usedMinutes;
    SocialBody.require(remainingMinutes > 0, "daily auto hunting minutes exhausted");
    SocialBody.require(rewardCount < MAX_DAILY_REWARDS, "daily auto hunting reward limit reached");
    int sessionMinutes = (int) Math.min(elapsedSeconds / 60L, MAX_SESSION_MINUTES);
    int cappedMinutes = Math.min(sessionMinutes, remainingMinutes);
    long goldReward =
        (long) cappedMinutes
            * (GOLD_PER_MINUTE_BASE + (long) session.stepLevel() * GOLD_PER_MINUTE_STEP);
    long expReward = computeExpReward(cappedMinutes, session.stepLevel());
    String claimKey = "ah_" + characterId + "_" + session.startedAt();
    List<FeatureDb.InventoryChange> grantedItems = grantOptionalItem(conn, characterId, cappedMinutes);
    int stoneCount = grantedItems.stream().mapToInt(FeatureDb.InventoryChange::added).sum();
    String itemsSummary = stoneCount > 0 ? REWARD_ITEM_ID + "=" + stoneCount : "";
    recordIdempotentClaim(conn, characterId, claimKey, itemsSummary, goldReward, nowEpoch);
    CharacterProgressionDao.Change progressionChange =
        grantExpInTx(conn, characterId, claimKey, expReward);
    addGoldAtomic(conn, characterId, goldReward);
    closeSessionRewarded(
        conn, characterId, nowEpoch, cappedMinutes, claimKey, dayKey,
        usedMinutes + cappedMinutes, rewardCount + 1, nowEpoch + REENTRY_COOLDOWN_SECONDS);
    syncProgressionState(conn, characterId, STATUS_REWARDED, cappedMinutes, nowEpoch * 1000L);
    return new SettlementResult(grantedItems, progressionChange);
  }

  private static CharacterProgressionDao.Change grantExpInTx(
      Connection conn, int characterId, String claimKey, long expReward) throws SQLException {
    if (expReward <= 0L || !TradeModels.columnExists(conn, "game_character", "exp")) {
      return null;
    }
    if (hasFullProgressionSchema(conn)) {
      try {
        return CharacterProgressionDao.grant(
            conn, characterId, claimKey, expReward, REWARD_SCOPE);
      } catch (SQLException sqlFailure) {
        throw sqlFailure;
      } catch (Exception failure) {
        throw new SQLException("auto hunting exp grant failed", failure);
      }
    }
    return applyMinimalExpInTx(conn, characterId, expReward);
  }

  private static boolean hasFullProgressionSchema(Connection conn) throws SQLException {
    if (!TradeModels.columnExists(conn, "game_character", "level")
        || !TradeModels.columnExists(conn, "game_character", "class_id")
        || !TradeModels.columnExists(conn, "game_character", "updated_at")) {
      return false;
    }
    for (String table : FULL_PROGRESSION_TABLES) {
      if (!TradeModels.tableExists(conn, table)) {
        return false;
      }
    }
    return true;
  }

  private static CharacterProgressionDao.Change applyMinimalExpInTx(
      Connection conn, int characterId, long expDelta) throws SQLException {
    boolean hasLevel = TradeModels.columnExists(conn, "game_character", "level");
    String selectSql =
        hasLevel
            ? "SELECT level, exp FROM game_character WHERE id=? AND delete_at IS NULL LIMIT 1"
            : "SELECT 1, exp FROM game_character WHERE id=? AND delete_at IS NULL LIMIT 1";
    int beforeLevel;
    long beforeExp;
    try (PreparedStatement ps = conn.prepareStatement(selectSql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        SocialBody.require(rs.next(), "character not found");
        beforeLevel = Math.max(1, rs.getInt(1));
        beforeExp = Math.max(0L, rs.getLong(2));
      }
    }
    long totalExp;
    try {
      totalExp = Math.addExact(beforeExp, expDelta);
    } catch (ArithmeticException overflow) {
      throw new BusinessRejectionException("exp overflow during auto hunting reward");
    }
    int afterLevel = beforeLevel;
    long afterExp = totalExp;
    if (hasLevel && TradeModels.tableExists(conn, "character_exp_curve")) {
      long[] leveled = advanceMinimalCurve(conn, beforeLevel, totalExp);
      afterLevel = (int) leveled[0];
      afterExp = leveled[1];
    }
    persistMinimalCharacterExp(conn, characterId, hasLevel, afterLevel, afterExp);
    CharacterProgressionDao.State before =
        new CharacterProgressionDao.State(beforeLevel, beforeExp, 0);
    CharacterProgressionDao.State after =
        new CharacterProgressionDao.State(afterLevel, afterExp, 0);
    return new CharacterProgressionDao.Change(true, before, after, expDelta);
  }

  private static long[] advanceMinimalCurve(Connection conn, int startLevel, long totalExp)
      throws SQLException {
    int maxLevel = readMaxLevel(conn);
    int level = startLevel;
    long exp = totalExp;
    long cost = readRequiredExp(conn, level);
    while (level < maxLevel && cost > 0L && exp >= cost) {
      exp -= cost;
      level++;
      cost = readRequiredExp(conn, level);
    }
    if (level >= maxLevel && cost > 0L) {
      exp = Math.min(exp, cost);
    }
    return new long[] {level, exp};
  }

  private static void persistMinimalCharacterExp(
      Connection conn, int characterId, boolean hasLevel, int level, long exp)
      throws SQLException {
    String sql =
        hasLevel
            ? "UPDATE game_character SET level=?, exp=? WHERE id=?"
            : "UPDATE game_character SET exp=? WHERE id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      if (hasLevel) {
        ps.setInt(1, level);
        ps.setLong(2, exp);
        ps.setInt(3, characterId);
      } else {
        ps.setLong(1, exp);
        ps.setInt(2, characterId);
      }
      SocialBody.require(ps.executeUpdate() == 1, "character exp update failed");
    }
  }

  private static int readMaxLevel(Connection conn) throws SQLException {
    if (TradeModels.tableExists(conn, "gameplay_setting")) {
      String sql = "SELECT value FROM gameplay_setting WHERE key='progression.max_level' LIMIT 1";
      try (PreparedStatement ps = conn.prepareStatement(sql);
          ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          return Integer.parseInt(rs.getString(1).trim());
        }
      }
    }
    try (PreparedStatement ps =
            conn.prepareStatement("SELECT COALESCE(MAX(level), 1) FROM character_exp_curve");
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? Math.max(1, rs.getInt(1)) : 1;
    }
  }

  private static long readRequiredExp(Connection conn, int level) throws SQLException {
    String column =
        TradeModels.columnExists(conn, "character_exp_curve", "required_exp")
            ? "required_exp"
            : "exp_required";
    if (!TradeModels.columnExists(conn, "character_exp_curve", column)) {
      return 0L;
    }
    String sql = "SELECT " + column + " FROM character_exp_curve WHERE level=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, level);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Math.max(0L, rs.getLong(1)) : 0L;
      }
    }
  }

  private static int requireCharacterLevel(Connection conn, int characterId) throws SQLException {
    SocialBody.require(
        TradeModels.tableExists(conn, "game_character"), "game_character table missing");
    String sql = "SELECT level FROM game_character WHERE id=? AND delete_at IS NULL";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        SocialBody.require(rs.next(), "character not found");
        return rs.getInt(1);
      }
    }
  }

  private static SessionRow readSession(Connection conn, int characterId) throws SQLException {
    String sql =
        "SELECT region_id, step_level, status, started_at, daily_day_key, "
            + "daily_minutes_used, daily_reward_count, cooldown_until "
            + "FROM p12_auto_hunting_session WHERE character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new SessionRow(
            rs.getString(1), rs.getInt(2), rs.getString(3), rs.getLong(4),
            rs.getString(5), rs.getInt(6), rs.getInt(7), rs.getLong(8));
      }
    }
  }

  private static void upsertActiveSession(
      Connection conn, int characterId, String regionId, int stepLevel,
      long nowEpoch, String dayKey, int dailyMinutesUsed, int dailyRewardCount)
      throws SQLException {
    String sql =
        "INSERT INTO p12_auto_hunting_session (character_id, region_id, step_level, status, started_at, "
            + "settled_at, hunting_time_min, last_claim_key, daily_day_key, daily_minutes_used, "
            + "daily_reward_count, cooldown_until, updated_at) "
            + "VALUES (?, ?, ?, ?, ?, 0, 0, '', ?, ?, ?, 0, ?) "
            + "ON CONFLICT(character_id) DO UPDATE SET region_id=excluded.region_id, "
            + "step_level=excluded.step_level, status=excluded.status, started_at=excluded.started_at, "
            + "settled_at=0, hunting_time_min=0, daily_day_key=excluded.daily_day_key, "
            + "daily_minutes_used=excluded.daily_minutes_used, "
            + "daily_reward_count=excluded.daily_reward_count, cooldown_until=0, updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, regionId);
      ps.setInt(3, stepLevel);
      ps.setString(4, STATUS_ACTIVE);
      ps.setLong(5, nowEpoch);
      ps.setString(6, dayKey);
      ps.setInt(7, dailyMinutesUsed);
      ps.setInt(8, dailyRewardCount);
      ps.setLong(9, nowEpoch);
      ps.executeUpdate();
    }
  }

  private static void closeSessionRewarded(
      Connection conn, int characterId, long nowEpoch, int cappedMinutes, String claimKey,
      String dayKey, int dailyMinutesUsed, int dailyRewardCount, long cooldownUntil)
      throws SQLException {
    String sql =
        "UPDATE p12_auto_hunting_session SET status=?, settled_at=?, hunting_time_min=?, "
            + "last_claim_key=?, daily_day_key=?, daily_minutes_used=?, daily_reward_count=?, "
            + "cooldown_until=?, updated_at=? WHERE character_id=? AND status=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, STATUS_REWARDED);
      ps.setLong(2, nowEpoch);
      ps.setInt(3, cappedMinutes);
      ps.setString(4, claimKey);
      ps.setString(5, dayKey);
      ps.setInt(6, dailyMinutesUsed);
      ps.setInt(7, dailyRewardCount);
      ps.setLong(8, cooldownUntil);
      ps.setLong(9, nowEpoch);
      ps.setInt(10, characterId);
      ps.setString(11, STATUS_ACTIVE);
      SocialBody.require(ps.executeUpdate() == 1, "auto hunting session no longer active");
    }
  }

  private static void recordIdempotentClaim(
      Connection conn, int characterId, String claimKey, String itemsSummary,
      long goldGranted, long nowEpoch) throws SQLException {
    String sql = "INSERT OR IGNORE INTO progression_reward_claim "
        + "(character_id, reward_scope, reward_key, items_summary, gold_granted, claimed_at) "
        + "VALUES (?, ?, ?, ?, ?, ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setString(2, REWARD_SCOPE);
      ps.setString(3, claimKey);
      ps.setString(4, itemsSummary);
      ps.setLong(5, goldGranted);
      ps.setLong(6, nowEpoch);
      SocialBody.require(ps.executeUpdate() == 1, "duplicate auto hunting reward claim");
    }
  }

  private static List<FeatureDb.InventoryChange> grantOptionalItem(
      Connection conn, int characterId, int cappedMinutes) throws SQLException {
    int count = Math.min(MAX_REWARD_STONES, cappedMinutes / 30);
    if (count <= 0
        || !itemUsable(conn, REWARD_ITEM_ID)
        || !TradeModels.tableExists(conn, "character_inventory")) {
      return List.of();
    }
    try {
      List<FeatureDb.InventoryChange> changes =
          RewardInventory.give(conn, characterId, REWARD_ITEM_ID, count);
      return changes == null ? List.of() : List.copyOf(changes);
    } catch (RewardInventory.Full full) {
      throw new BusinessRejectionException("inventory full for auto hunting reward");
    } catch (SQLException ex) {
      throw ex;
    } catch (Exception ex) {
      throw new SQLException("auto hunting item grant failed", ex);
    }
  }

  private static boolean itemUsable(Connection conn, String itemId) throws SQLException {
    if (!TradeModels.tableExists(conn, "ItemInfo")
        || !TradeModels.tableExists(conn, "inventory_tab_map")) {
      return false;
    }
    String sql =
        "SELECT 1 FROM ItemInfo i JOIN inventory_tab_map m "
            + "ON m.code=i.InventoryTab AND m.code<>'PENDING' "
            + "WHERE i.Id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void addGoldAtomic(Connection conn, int characterId, long delta)
      throws SQLException {
    long currentGold;
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT gold FROM game_character WHERE id=? AND delete_at IS NULL")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        SocialBody.require(rs.next(), "character not found");
        currentGold = rs.getLong(1);
      }
    }
    long nextGold;
    try {
      nextGold = Math.addExact(currentGold, delta);
    } catch (ArithmeticException overflow) {
      throw new BusinessRejectionException("gold overflow during auto hunting reward");
    }
    SocialBody.require(nextGold >= 0L && nextGold <= Integer.MAX_VALUE, "gold cap exceeded");
    try (PreparedStatement ps =
        conn.prepareStatement("UPDATE game_character SET gold=? WHERE id=?")) {
      ps.setLong(1, nextGold);
      ps.setInt(2, characterId);
      SocialBody.require(ps.executeUpdate() == 1, "character gold update failed");
    }
  }

  private static void syncProgressionState(
      Connection conn, int characterId, String stateValue, int levelValue, long nowMillis)
      throws SQLException {
    String sql =
        "INSERT INTO p12_progression_state "
            + "(character_id, state_key, state_value, level_value, updated_at) "
            + "VALUES (?, 'auto_hunting', ?, ?, ?) "
            + "ON CONFLICT(character_id, state_key) DO UPDATE SET "
            + "state_value=excluded.state_value, level_value=excluded.level_value, "
            + "updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, stateValue);
      ps.setInt(3, levelValue);
      ps.setLong(4, nowMillis);
      ps.executeUpdate();
    }
  }

  private static void requireValidHuntingSession(int characterId, Session clientSession) {
    SocialBody.require(
        clientSession != null && characterId > 0 && characterId == clientSession.characterId(),
        "invalid character");
    SocialBody.require(clientSession.playerSerial() > 0, "unbound player serial");
    SocialBody.require(!clientSession.villageEntry(), "town entry not allowed for auto hunting");
    SocialBody.require(
        isAllowedHuntingStage(clientSession.currentStage()), "invalid stage for auto hunting");
  }

  private static boolean isAllowedHuntingStage(String stage) {
    if (stage == null || !STAGE_PATTERN.matcher(stage).matches()) {
      return false;
    }
    String lower = stage.toLowerCase(Locale.ROOT);
    return FORBIDDEN_STAGE_TOKENS.stream().noneMatch(lower::contains)
        && ALLOWED_STAGE_PREFIXES.stream().anyMatch(lower::startsWith);
  }

  public static String businessDayKey(long epochSeconds) {
    return DailyGrants.businessDay(Instant.ofEpochSecond(epochSeconds)).toString();
  }
}

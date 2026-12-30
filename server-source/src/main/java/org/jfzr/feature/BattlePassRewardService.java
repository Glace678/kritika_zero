/* 【模块职责】维护战令权威赛季、步数进度与档位解锁资格，并在单事务内校验和发放 0x9ECF 奖励。
 * 【上游入口与下游输出】P12ProgressionMiscService 与 P12CashShop 调用；读写 battle_pass_* 及 progression_reward_claim。
 * 【线程模型与不变量】0x9ECF 禁止推进进度或自动递增步数；校验、去重与发奖同属单次 BEGIN IMMEDIATE 事务，失败全量回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动校验或同步键后运行 Phase19ProgressionProof 与 PhaseDProgressionRegression。
 */

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.TradeModels;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;

/** Server-authoritative battle-pass progress, tier entitlement, and 0x9ECF reward claim service. */
public final class BattlePassRewardService {
  public static final String DEFAULT_SEASON = "S1";
  public static final int FREE_GRADE = 1;
  public static final int PAID_GRADE = 2;
  public static final int MAX_GRADE = 10;
  public static final int MAX_STEP = 1000;

  public static final int RESULT_OK = 0;
  public static final int RESULT_INVALID_REQUEST = 1;
  public static final int RESULT_ALREADY_CLAIMED = 2;
  public static final int RESULT_SEASON_INACTIVE = 3;
  public static final int RESULT_GRADE_LOCKED = 4;
  public static final int RESULT_STEP_LOCKED = 5;
  public static final int RESULT_DELIVERY_FAILED = 6;

  private record SeasonConfig(String seasonId, int maxStep, int maxGrade) {}

  private record ProgressRow(int unlockedStep, int maxUnlockedGrade, boolean royalUnlocked) {}

  private record ClaimOutcome(int resultCode, ProgressionRewardGrantor.GrantResult grant) {}

  private BattlePassRewardService() {}

  public static void configureSeason(
      P12WaveStateDao stateDao, String seasonId, boolean active, int maxStep, int maxGrade) {
    stateDao.runAtomic(
        true,
        conn -> {
          configureSeason(conn, seasonId, active, maxStep, maxGrade);
          return null;
        });
  }

  public static void configureSeason(
      Connection conn, String seasonId, boolean active, int maxStep, int maxGrade)
      throws SQLException {
    String cleanSeason = requireSeason(seasonId);
    if (maxStep < 1 || maxStep > MAX_STEP || maxGrade < FREE_GRADE || maxGrade > MAX_GRADE) {
      throw new IllegalArgumentException("Invalid battle pass season limits");
    }
    String sql =
        "INSERT INTO battle_pass_season(season_id,active,max_step,max_grade,updated_at) "
            + "VALUES(?,?,?,?,unixepoch()) ON CONFLICT(season_id) DO UPDATE SET "
            + "active=excluded.active,max_step=excluded.max_step,max_grade=excluded.max_grade,"
            + "updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, cleanSeason);
      ps.setInt(2, active ? 1 : 0);
      ps.setInt(3, maxStep);
      ps.setInt(4, maxGrade);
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
    String sql =
        "INSERT INTO battle_pass_progress"
            + "(character_id,season_id,unlocked_step,max_unlocked_grade,royal_unlocked,updated_at) "
            + "VALUES(?,?,0,?,?,unixepoch()) ON CONFLICT(character_id,season_id) DO UPDATE SET "
            + "max_unlocked_grade=MAX(max_unlocked_grade,excluded.max_unlocked_grade),"
            + "royal_unlocked=MAX(royal_unlocked,excluded.royal_unlocked),updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, cleanSeason);
      ps.setInt(3, maxGrade);
      ps.setInt(4, royalUnlocked ? 1 : 0);
      ps.executeUpdate();
    }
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
    ClaimOutcome outcome;
    try {
      outcome = stateDao.runAtomic(true, conn -> claimAtomic(conn, characterId, grade, step));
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
      Connection conn, int characterId, int grade, int step) throws SQLException {
    if (!hasCharacterRow(conn, characterId)) {
      return new ClaimOutcome(RESULT_INVALID_REQUEST, null);
    }
    SeasonConfig season = resolveActiveSeason(conn);
    if (season == null) {
      return new ClaimOutcome(RESULT_SEASON_INACTIVE, null);
    }
    ProgressRow progress = readProgress(conn, characterId, season.seasonId());
    if (grade > season.maxGrade() || grade > progress.maxUnlockedGrade()) {
      return new ClaimOutcome(RESULT_GRADE_LOCKED, null);
    }
    if (grade >= PAID_GRADE
        && !hasPaidClaimAccess(conn, characterId, progress, System.currentTimeMillis())) {
      return new ClaimOutcome(RESULT_GRADE_LOCKED, null);
    }
    if (step > season.maxStep() || step > progress.unlockedStep()) {
      return new ClaimOutcome(RESULT_STEP_LOCKED, null);
    }
    ProgressionRewardGrantor.GrantResult grant = executeGrant(conn, characterId, season.seasonId(), grade, step);
    int code = grant.newlyClaimed() ? RESULT_OK : RESULT_ALREADY_CLAIMED;
    return new ClaimOutcome(code, grant);
  }

  private static ProgressionRewardGrantor.GrantResult executeGrant(
      Connection conn, int characterId, String seasonId, int grade, int step) throws SQLException {
    try {
      return ProgressionRewardGrantor.grantBattlePassReward(conn, characterId, seasonId, grade, step);
    } catch (SQLException ex) {
      throw ex;
    } catch (RewardInventory.Full | IllegalArgumentException | ArithmeticException rejected) {
      throw new BusinessRejectionException("Battle pass delivery rejected: " + rejected.getMessage());
    } catch (Exception ex) {
      throw new SQLException("Battle pass reward grant failed", ex);
    }
  }

  static String resolveActiveSeasonId(Connection conn) throws SQLException {
    SeasonConfig season = resolveActiveSeason(conn);
    return season == null ? null : season.seasonId();
  }

  private static boolean hasPaidClaimAccess(
      Connection conn, int characterId, ProgressRow progress, long nowMillis) throws SQLException {
    if (!progress.royalUnlocked()) {
      return false;
    }
    if (!TradeModels.tableExists(conn, "p12_cashshop_entitlement")) {
      return true;
    }
    String sql =
        "SELECT COUNT(*), "
            + "COALESCE(SUM(CASE WHEN quantity > 0 AND (expires_at = 0 OR expires_at > ?) "
            + "THEN 1 ELSE 0 END), 0) "
            + "FROM p12_cashshop_entitlement "
            + "WHERE character_id = ? AND product_key LIKE 'battle_pass:%'";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, nowMillis);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next() || rs.getInt(1) == 0) {
          return true;
        }
        return rs.getInt(2) > 0;
      }
    }
  }

  private static SeasonConfig resolveActiveSeason(Connection conn) throws SQLException {
    if (!TradeModels.tableExists(conn, "battle_pass_season")) {
      return new SeasonConfig(DEFAULT_SEASON, MAX_STEP, MAX_GRADE);
    }
    try (PreparedStatement countStmt = conn.prepareStatement("SELECT COUNT(*) FROM battle_pass_season");
        ResultSet countRs = countStmt.executeQuery()) {
      if (countRs.next() && countRs.getInt(1) == 0) {
        return new SeasonConfig(DEFAULT_SEASON, MAX_STEP, MAX_GRADE);
      }
    }
    String sql =
        "SELECT season_id, max_step, max_grade FROM battle_pass_season "
            + "WHERE active = 1 ORDER BY updated_at DESC, season_id DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      if (!rs.next()) {
        return null;
      }
      return new SeasonConfig(rs.getString(1), rs.getInt(2), rs.getInt(3));
    }
  }

  private static ProgressRow readProgress(Connection conn, int characterId, String seasonId)
      throws SQLException {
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

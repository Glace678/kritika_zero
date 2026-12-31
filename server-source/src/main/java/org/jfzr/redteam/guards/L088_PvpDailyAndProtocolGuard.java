// 【模块职责】提供 PVP 每日奖励同事务原子入账守卫、多人房投降结算守卫与攻城战积分权威边界校验。
// 【上游入口与下游输出】供 PvpMatchStore/PvpPacketHandler 单行接线调用，读写 l088_pvp_daily_wallet_ledger 与 game_character。
// 【线程模型与不变量】依赖调用方 SQLite 写事务（BEGIN IMMEDIATE），以条件 CAS 保证账本与钱包严格一致且并发重领零双发。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改奖励上限或协议守卫阈值后运行 org.jfzr.redteam.L088_PvpBettingRankingRaceTest。
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.jfzr.pvp.PvpMatchService;

/**
 * Self-contained L088 security guard capsule for PVP daily rewards, multiplayer forfeit
 * settlement authority, and guild siege score/step validation.
 */
public final class L088_PvpDailyAndProtocolGuard {
  public static final long DAILY_MAX_REWARD_GOLD =
      PvpMatchService.DAILY_PARTICIPATION_GOLD + PvpMatchService.DAILY_FIRST_WIN_GOLD;
  public static final int DEFAULT_MAX_SIEGE_STEP_DELTA = 100;

  private static final String TABLE_LEDGER = "l088_pvp_daily_wallet_ledger";
  private static final String TABLE_CHARACTER = "game_character";
  private static final String TABLE_DAILY_PROGRESS = "pvp_daily_reward_progress";

  private static final String DDL_LEDGER =
      "CREATE TABLE IF NOT EXISTS " + TABLE_LEDGER + " ("
          + "day_key TEXT NOT NULL, "
          + "character_id INTEGER NOT NULL, "
          + "credited_gold INTEGER NOT NULL DEFAULT 0, "
          + "updated_at INTEGER NOT NULL, "
          + "PRIMARY KEY (day_key, character_id))";

  private L088_PvpDailyAndProtocolGuard() {}

  /** Ensures the idempotency wallet ledger table exists prior to transactional execution. */
  public static void ensureSchema(Connection conn) throws SQLException {
    if (conn == null) {
      throw new IllegalArgumentException("Connection must not be null");
    }
    try (Statement st = conn.createStatement()) {
      st.execute(DDL_LEDGER);
    }
  }

  /**
   * Atomically credits daily PVP gold into {@code game_character.gold} within the caller's active
   * SQLite write transaction while enforcing per-day idempotency and exact ledger parity.
   *
   * <p>Preserves stock daily reward tiers (500 participation + 1000 first win = 1500 daily cap).
   * Returns the actual gold credited to the wallet, or {@code 0L} on replay or ineligible input.
   */
  public static long creditDailyRewardAtomicallyInTx(
      Connection conn, int characterId, String dayKey, long deltaGold) throws SQLException {
    if (conn == null) {
      throw new IllegalArgumentException("Connection must not be null");
    }
    if (characterId <= 0 || dayKey == null || dayKey.isBlank() || deltaGold <= 0L) {
      return 0L;
    }
    if (!tableExists(conn, TABLE_CHARACTER)) {
      return 0L;
    }
    if (!tableExists(conn, TABLE_LEDGER)) {
      ensureSchema(conn);
    }
    long nowMs = System.currentTimeMillis();
    insertLedgerRowIfAbsent(conn, dayKey, characterId, nowMs);
    long alreadyCredited = readCreditedGold(conn, dayKey, characterId);
    long targetCeiling = resolveDailyCeiling(conn, dayKey, characterId);
    long remaining = Math.max(0L, targetCeiling - alreadyCredited);
    long grant = Math.min(deltaGold, remaining);
    if (grant <= 0L) {
      return 0L;
    }
    if (!compareAndAddLedgerGold(
        conn, dayKey, characterId, alreadyCredited, grant, targetCeiling, nowMs)) {
      return 0L;
    }
    if (!addWalletGold(conn, characterId, grant)) {
      revertLedgerGold(conn, dayKey, characterId, grant, nowMs);
      return 0L;
    }
    return grant;
  }

  /**
   * Authoritative multiplayer forfeit settlement guard.
   *
   * <p>Refuses early match settlement whenever the forfeiting player's team still has surviving
   * teammates or when at least two active teams remain. Negative counts fail closed.
   */
  public static boolean shouldSettleOnForfeit(
      int activeTeamMembersRemaining, int activeTeamsRemaining) {
    if (activeTeamMembersRemaining < 0 || activeTeamsRemaining < 0) {
      return false;
    }
    if (activeTeamMembersRemaining > 0) {
      return false;
    }
    return activeTeamsRemaining < 2;
  }

  /**
   * Authoritative guild siege score/step refresh guard.
   *
   * <p>Rejects negative score deltas, deltas exceeding {@code maxStepDelta}, non-positive caps,
   * and any client-supplied {@code stepOverride} (must be {@code 0}).
   */
  public static boolean validateSiegeScoreDelta(
      int scoreDelta, int stepOverride, int maxStepDelta) {
    if (maxStepDelta <= 0) {
      return false;
    }
    if (scoreDelta < 0 || scoreDelta > maxStepDelta) {
      return false;
    }
    return stepOverride == 0;
  }

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void insertLedgerRowIfAbsent(
      Connection conn, String dayKey, int characterId, long nowMs) throws SQLException {
    String sql = "INSERT OR IGNORE INTO " + TABLE_LEDGER
        + "(day_key, character_id, credited_gold, updated_at) VALUES(?, ?, 0, ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, dayKey);
      ps.setInt(2, characterId);
      ps.setLong(3, nowMs);
      ps.executeUpdate();
    }
  }

  private static long readCreditedGold(Connection conn, String dayKey, int characterId)
      throws SQLException {
    String sql = "SELECT credited_gold FROM " + TABLE_LEDGER
        + " WHERE day_key=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, dayKey);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Math.max(0L, rs.getLong(1)) : 0L;
      }
    }
  }

  private static long resolveDailyCeiling(Connection conn, String dayKey, int characterId)
      throws SQLException {
    if (!tableExists(conn, TABLE_DAILY_PROGRESS)) {
      return DAILY_MAX_REWARD_GOLD;
    }
    String sql = "SELECT reward_gold FROM " + TABLE_DAILY_PROGRESS
        + " WHERE day_key=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, dayKey);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return DAILY_MAX_REWARD_GOLD;
        }
        long progressGold = rs.getLong(1);
        if (progressGold <= 0L) {
          return DAILY_MAX_REWARD_GOLD;
        }
        return Math.min(DAILY_MAX_REWARD_GOLD, progressGold);
      }
    }
  }

  private static boolean compareAndAddLedgerGold(
      Connection conn, String dayKey, int characterId, long expectedCredited,
      long grant, long ceiling, long nowMs) throws SQLException {
    String sql = "UPDATE " + TABLE_LEDGER
        + " SET credited_gold = credited_gold + ?, updated_at = ? "
        + "WHERE day_key=? AND character_id=? AND credited_gold=? AND credited_gold + ? <= ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, grant);
      ps.setLong(2, nowMs);
      ps.setString(3, dayKey);
      ps.setInt(4, characterId);
      ps.setLong(5, expectedCredited);
      ps.setLong(6, grant);
      ps.setLong(7, ceiling);
      return ps.executeUpdate() == 1;
    }
  }

  private static boolean addWalletGold(Connection conn, int characterId, long grant)
      throws SQLException {
    String sql = "UPDATE " + TABLE_CHARACTER + " SET gold = gold + ? WHERE id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, grant);
      ps.setInt(2, characterId);
      return ps.executeUpdate() == 1;
    }
  }

  private static void revertLedgerGold(
      Connection conn, String dayKey, int characterId, long grant, long nowMs) throws SQLException {
    String sql = "UPDATE " + TABLE_LEDGER
        + " SET credited_gold = MAX(0, credited_gold - ?), updated_at = ? "
        + "WHERE day_key=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, grant);
      ps.setLong(2, nowMs);
      ps.setString(3, dayKey);
      ps.setInt(4, characterId);
      ps.executeUpdate();
    }
  }
}

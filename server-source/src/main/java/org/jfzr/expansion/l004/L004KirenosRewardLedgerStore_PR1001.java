/* 【模块职责】管理奇雷诺斯领奖独立幂等账本表 l004_kirenos_reward_ledger 并与存量领奖表只读交叉核验。
 * 【上游入口与下游输出】供 L004KirenosRewardService_PR1001 调用；惰性建表于写事务外，只读核验 rank_kirenos_reward_claim。
 * 【线程模型与不变量】主键 (character_id, season_key) 保证并发与跨重启最多记账一次；不修改存量共享表。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更表结构或交叉核验后运行 L004KirenosRewardSecurityTest_PR1001。
 */

package org.jfzr.expansion.l004;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels;

/** Lazy-DDL idempotent ledger store for Kirenos season rewards with legacy table cross-check. */
public final class L004KirenosRewardLedgerStore_PR1001 {
  public static final String TABLE_LEDGER = "l004_kirenos_reward_ledger";
  public static final String TABLE_LEGACY_CLAIM = "rank_kirenos_reward_claim";

  private static final String LEDGER_DDL =
      "CREATE TABLE IF NOT EXISTS l004_kirenos_reward_ledger ("
          + "character_id INTEGER NOT NULL, "
          + "season_key TEXT NOT NULL, "
          + "tier_id TEXT NOT NULL, "
          + "knights_level INTEGER NOT NULL, "
          + "reward_payload_json TEXT NOT NULL, "
          + "claimed_at INTEGER NOT NULL, "
          + "PRIMARY KEY (character_id, season_key))";

  public record LedgerEntry(
      long characterId,
      String seasonKey,
      String tierId,
      int knightsLevel,
      String rewardPayloadJson,
      long claimedAt) {}

  private L004KirenosRewardLedgerStore_PR1001() {}

  /** Lazily creates the ledger table on an independent autocommit connection outside WriteTxn. */
  public static void ensureSchema(Database db) throws SQLException {
    try (Connection conn = db.open()) {
      ensureSchema(conn);
    }
  }

  /** Lazily creates the ledger table idempotently on the provided connection. */
  public static void ensureSchema(Connection conn) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      stmt.execute(LEDGER_DDL);
    }
  }

  /** Returns true if (characterId, seasonKey) is already claimed in L004 ledger or legacy table. */
  public static boolean isClaimedInEitherLedger(
      Connection conn, long characterId, String seasonKey) throws SQLException {
    if (existsInLedger(conn, characterId, seasonKey)) {
      return true;
    }
    return existsInLegacyClaim(conn, characterId, seasonKey);
  }

  /** Atomically inserts a ledger row; returns true only for the first writer under PK constraint. */
  public static boolean tryInsertClaim(Connection conn, LedgerEntry entry) throws SQLException {
    String sql =
        "INSERT OR IGNORE INTO l004_kirenos_reward_ledger("
            + "character_id, season_key, tier_id, knights_level, reward_payload_json, claimed_at) "
            + "VALUES(?,?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, entry.characterId());
      ps.setString(2, entry.seasonKey());
      ps.setString(3, entry.tierId());
      ps.setInt(4, entry.knightsLevel());
      ps.setString(5, entry.rewardPayloadJson());
      ps.setLong(6, entry.claimedAt());
      return ps.executeUpdate() == 1;
    }
  }

  public static Optional<LedgerEntry> findClaim(
      Connection conn, long characterId, String seasonKey) throws SQLException {
    if (!TradeModels.tableExists(conn, TABLE_LEDGER)) {
      return Optional.empty();
    }
    String sql =
        "SELECT character_id, season_key, tier_id, knights_level, reward_payload_json, claimed_at "
            + "FROM l004_kirenos_reward_ledger WHERE character_id = ? AND season_key = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setString(2, seasonKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Optional.of(readEntry(rs)) : Optional.empty();
      }
    }
  }

  public static List<LedgerEntry> listClaims(Connection conn, long characterId) throws SQLException {
    if (!TradeModels.tableExists(conn, TABLE_LEDGER)) {
      return List.of();
    }
    String sql =
        "SELECT character_id, season_key, tier_id, knights_level, reward_payload_json, claimed_at "
            + "FROM l004_kirenos_reward_ledger WHERE character_id = ? "
            + "ORDER BY claimed_at ASC, season_key ASC";
    List<LedgerEntry> entries = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          entries.add(readEntry(rs));
        }
      }
    }
    return List.copyOf(entries);
  }

  private static boolean existsInLedger(Connection conn, long characterId, String seasonKey)
      throws SQLException {
    if (!TradeModels.tableExists(conn, TABLE_LEDGER)) {
      return false;
    }
    String sql =
        "SELECT 1 FROM l004_kirenos_reward_ledger WHERE character_id = ? AND season_key = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setString(2, seasonKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean existsInLegacyClaim(Connection conn, long characterId, String seasonKey)
      throws SQLException {
    if (!TradeModels.tableExists(conn, TABLE_LEGACY_CLAIM)) {
      return false;
    }
    String sql =
        "SELECT 1 FROM rank_kirenos_reward_claim WHERE season_key = ? AND character_id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, seasonKey);
      ps.setLong(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static LedgerEntry readEntry(ResultSet rs) throws SQLException {
    return new LedgerEntry(
        rs.getLong(1),
        rs.getString(2),
        rs.getString(3),
        rs.getInt(4),
        rs.getString(5),
        rs.getLong(6));
  }
}

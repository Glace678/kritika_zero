// 【模块职责】管理独立奇雷诺斯领奖幂等账本表 l004_kirenos_reward_ledger 及其与存量领奖表的只读交叉核验。
// 【上游入口与下游输出】供 L004KirenosRewardService 惰性建表、查重和事务内写入，不触碰核心迁移类。
// 【线程模型与不变量】主键 (character_id, season_key) 保证单角色单赛季最多记账一次；建表在写事务外幂等提交。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更账本列或历史表核验逻辑后运行 L004KirenosRewardSecurityTest。

package org.jfzr.expansion.l004;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels;

/** 奇雷诺斯领奖独立幂等账本存储（支持惰性建表与历史 rank_kirenos_reward_claim 只读交叉核验）。 */
public final class L004KirenosRewardLedgerStore {
  public static final String LEDGER_TABLE = "l004_kirenos_reward_ledger";
  public static final String LEGACY_CLAIM_TABLE = "rank_kirenos_reward_claim";

  private static final String LEDGER_DDL =
      "CREATE TABLE IF NOT EXISTS " + LEDGER_TABLE + " ("
          + "character_id INTEGER NOT NULL,"
          + "season_key TEXT NOT NULL,"
          + "tier_id TEXT NOT NULL,"
          + "knights_level INTEGER NOT NULL,"
          + "reward_payload_json TEXT NOT NULL,"
          + "claimed_at INTEGER NOT NULL,"
          + "PRIMARY KEY (character_id, season_key))";

  public record LedgerEntry(
      int characterId,
      String seasonKey,
      String tierId,
      int knightsLevel,
      String rewardPayloadJson,
      long claimedAt) {}

  private final Database database;
  private volatile boolean schemaReady;

  public L004KirenosRewardLedgerStore(Database database) {
    if (database == null) {
      throw new IllegalArgumentException("database must not be null");
    }
    this.database = database;
  }

  /** 在独立连接与写事务外幂等建表，避免业务拒绝回滚导致 DDL 丢失。 */
  public void ensureSchema() throws SQLException {
    if (schemaReady) {
      return;
    }
    synchronized (this) {
      if (schemaReady) {
        return;
      }
      try (Connection conn = database.open();
          Statement stmt = conn.createStatement()) {
        stmt.execute("PRAGMA busy_timeout=5000");
        stmt.execute(LEDGER_DDL);
      }
      schemaReady = true;
    }
  }

  /** 事务内检查新账本或存量 rank_kirenos_reward_claim（只读）是否已存在该赛季领奖记录。 */
  public boolean isAlreadyClaimed(Connection conn, int characterId, String seasonKey)
      throws SQLException {
    if (existsInLedger(conn, characterId, seasonKey)) {
      return true;
    }
    return existsInLegacyTable(conn, characterId, seasonKey);
  }

  /** 聚合查询角色在新账本与存量表（只读）中已领取的全部赛季键集合。 */
  public Set<String> findClaimedSeasons(Connection conn, int characterId) throws SQLException {
    Set<String> claimed = new HashSet<>();
    if (TradeModels.tableExists(conn, LEDGER_TABLE)) {
      collectSeasons(conn, "SELECT season_key FROM " + LEDGER_TABLE + " WHERE character_id = ?",
          characterId, claimed);
    }
    if (TradeModels.tableExists(conn, LEGACY_CLAIM_TABLE)) {
      collectSeasons(conn,
          "SELECT season_key FROM " + LEGACY_CLAIM_TABLE + " WHERE character_id = ?",
          characterId, claimed);
    }
    return claimed;
  }

  /** 在调用方 BEGIN IMMEDIATE 事务内原子写入领奖账本；返回 true 表示首次记账成功。 */
  public boolean tryInsertClaim(Connection conn, LedgerEntry entry) throws SQLException {
    String sql = "INSERT OR IGNORE INTO " + LEDGER_TABLE + "("
        + "character_id, season_key, tier_id, knights_level, reward_payload_json, claimed_at) "
        + "VALUES(?, ?, ?, ?, ?, ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, entry.characterId());
      ps.setString(2, entry.seasonKey());
      ps.setString(3, entry.tierId());
      ps.setInt(4, entry.knightsLevel());
      ps.setString(5, entry.rewardPayloadJson());
      ps.setLong(6, entry.claimedAt());
      return ps.executeUpdate() == 1;
    }
  }

  /** 在同一事务内回填实发后的完整奖励回执 JSON。 */
  public void updateRewardPayload(
      Connection conn, int characterId, String seasonKey, String rewardPayloadJson)
      throws SQLException {
    String sql = "UPDATE " + LEDGER_TABLE
        + " SET reward_payload_json = ? WHERE character_id = ? AND season_key = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, rewardPayloadJson);
      ps.setInt(2, characterId);
      ps.setString(3, seasonKey);
      if (ps.executeUpdate() != 1) {
        throw new SQLException("Failed to update L004 kirenos reward payload");
      }
    }
  }

  public Optional<LedgerEntry> findEntry(int characterId, String seasonKey) throws SQLException {
    try (Connection conn = database.open()) {
      return findEntry(conn, characterId, seasonKey);
    }
  }

  /** 在调用方事务连接内读取指定角色与赛季的账本条目，供待补发回执原子核销使用。 */
  public Optional<LedgerEntry> findEntry(Connection conn, int characterId, String seasonKey)
      throws SQLException {
    if (!TradeModels.tableExists(conn, LEDGER_TABLE)) {
      return Optional.empty();
    }
    String sql = "SELECT character_id, season_key, tier_id, knights_level, "
        + "reward_payload_json, claimed_at FROM " + LEDGER_TABLE
        + " WHERE character_id = ? AND season_key = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, seasonKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Optional.of(readRow(rs)) : Optional.empty();
      }
    }
  }

  public List<LedgerEntry> listEntries(int characterId) throws SQLException {
    try (Connection conn = database.open()) {
      if (!TradeModels.tableExists(conn, LEDGER_TABLE)) {
        return List.of();
      }
      String sql = "SELECT character_id, season_key, tier_id, knights_level, "
          + "reward_payload_json, claimed_at FROM " + LEDGER_TABLE
          + " WHERE character_id = ? ORDER BY claimed_at ASC, season_key ASC";
      List<LedgerEntry> out = new ArrayList<>();
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            out.add(readRow(rs));
          }
        }
      }
      return List.copyOf(out);
    }
  }

  private boolean existsInLedger(Connection conn, int characterId, String seasonKey)
      throws SQLException {
    if (!TradeModels.tableExists(conn, LEDGER_TABLE)) {
      return false;
    }
    return rowExists(conn,
        "SELECT 1 FROM " + LEDGER_TABLE + " WHERE character_id = ? AND season_key = ? LIMIT 1",
        characterId, seasonKey);
  }

  private boolean existsInLegacyTable(Connection conn, int characterId, String seasonKey)
      throws SQLException {
    if (!TradeModels.tableExists(conn, LEGACY_CLAIM_TABLE)) {
      return false;
    }
    return rowExists(conn,
        "SELECT 1 FROM " + LEGACY_CLAIM_TABLE + " WHERE character_id = ? AND season_key = ? LIMIT 1",
        characterId, seasonKey);
  }

  private static boolean rowExists(
      Connection conn, String sql, int characterId, String seasonKey) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, seasonKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void collectSeasons(
      Connection conn, String sql, int characterId, Set<String> target) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String season = rs.getString(1);
          if (season != null && !season.isBlank()) {
            target.add(season);
          }
        }
      }
    }
  }

  private static LedgerEntry readRow(ResultSet rs) throws SQLException {
    return new LedgerEntry(
        rs.getInt(1),
        rs.getString(2),
        rs.getString(3),
        rs.getInt(4),
        rs.getString(5),
        rs.getLong(6));
  }
}

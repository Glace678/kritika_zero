/* 【模块职责】集中管理 L017 扩展表按需惰性建表与只读存在性检查。
 * 【上游入口与下游输出】供 L017AtomicFinisherArbiter、L017RankSnapshotStore、L017IdempotentRewardLedger 调用。
 * 【线程模型与不变量】仅在写事务内建表；空库只读查询先查 sqlite_master，绝不触发任何 DDL。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改表结构后运行 L017ConcurrencyAndIdempotencyTest 验证幂等与跨重启。
 */

package org.jfzr.expansion.l017;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

final class L017Schema {
  static final String TABLE_FINISHER_CLAIMS = "l017_wb_finisher_claims";
  static final String TABLE_RANK_SNAPSHOT_META = "l017_wb_rank_snapshot_meta";
  static final String TABLE_RANK_SNAPSHOTS = "l017_wb_rank_snapshots";
  static final String TABLE_REWARD_LEDGER = "l017_wb_reward_ledger";

  private L017Schema() {}

  static boolean tableExists(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  static void ensureFinisherTable(Connection conn) throws SQLException {
    String ddl =
        "CREATE TABLE IF NOT EXISTS " + TABLE_FINISHER_CLAIMS + " ("
            + "instance_id INTEGER PRIMARY KEY,"
            + "character_id INTEGER NOT NULL CHECK(character_id > 0),"
            + "player_name TEXT NOT NULL DEFAULT '',"
            + "guild_id INTEGER NOT NULL DEFAULT 0,"
            + "class_type INTEGER NOT NULL DEFAULT 0,"
            + "killed_at INTEGER NOT NULL)";
    try (Statement st = conn.createStatement()) {
      st.execute(ddl);
    }
  }

  static void ensureRankSnapshotTables(Connection conn) throws SQLException {
    String metaDdl =
        "CREATE TABLE IF NOT EXISTS " + TABLE_RANK_SNAPSHOT_META + " ("
            + "instance_id INTEGER PRIMARY KEY,"
            + "settled_status TEXT NOT NULL CHECK(settled_status IN ('KILLED','EXPIRED')),"
            + "total_individual INTEGER NOT NULL DEFAULT 0,"
            + "total_guild INTEGER NOT NULL DEFAULT 0,"
            + "total_effective_damage INTEGER NOT NULL DEFAULT 0,"
            + "frozen_at INTEGER NOT NULL)";
    String snapDdl =
        "CREATE TABLE IF NOT EXISTS " + TABLE_RANK_SNAPSHOTS + " ("
            + "instance_id INTEGER NOT NULL,"
            + "scope TEXT NOT NULL CHECK(scope IN ('INDIVIDUAL','GUILD')),"
            + "rank_pos INTEGER NOT NULL CHECK(rank_pos > 0),"
            + "entity_id INTEGER NOT NULL CHECK(entity_id > 0),"
            + "display_name TEXT NOT NULL DEFAULT '',"
            + "guild_id INTEGER NOT NULL DEFAULT 0,"
            + "class_type INTEGER NOT NULL DEFAULT 0,"
            + "total_damage INTEGER NOT NULL CHECK(total_damage >= 0),"
            + "member_count INTEGER NOT NULL DEFAULT 1,"
            + "total_participants INTEGER NOT NULL DEFAULT 0,"
            + "share_bps INTEGER NOT NULL DEFAULT 0,"
            + "frozen_at INTEGER NOT NULL,"
            + "PRIMARY KEY(instance_id, scope, entity_id))";
    String idxDdl =
        "CREATE INDEX IF NOT EXISTS idx_l017_wb_rank_snapshots_order"
            + " ON " + TABLE_RANK_SNAPSHOTS + "(instance_id, scope, rank_pos)";
    try (Statement st = conn.createStatement()) {
      st.execute(metaDdl);
      st.execute(snapDdl);
      st.execute(idxDdl);
    }
  }

  static void ensureRewardLedgerTable(Connection conn) throws SQLException {
    String ddl =
        "CREATE TABLE IF NOT EXISTS " + TABLE_REWARD_LEDGER + " ("
            + "instance_id INTEGER NOT NULL,"
            + "character_id INTEGER NOT NULL CHECK(character_id > 0),"
            + "channel TEXT NOT NULL CHECK(channel IN"
            + " ('DAMAGE_TIER','RANK_SETTLEMENT','FINISHER_EASTER_EGG')),"
            + "rank_pos INTEGER NOT NULL DEFAULT 0,"
            + "guild_rank_pos INTEGER NOT NULL DEFAULT 0,"
            + "reward_points INTEGER NOT NULL DEFAULT 0,"
            + "reward_items TEXT NOT NULL DEFAULT '',"
            + "claimed_at INTEGER NOT NULL,"
            + "PRIMARY KEY(instance_id, character_id, channel))";
    try (Statement st = conn.createStatement()) {
      st.execute(ddl);
    }
  }
}

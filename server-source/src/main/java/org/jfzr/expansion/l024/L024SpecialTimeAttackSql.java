/* 【模块职责】集中定义独占表 l024_special_time_attack_state 的唯一权威 DDL、CAS SQL 语句与行映射辅助。
 * 【上游入口与下游输出】仅供同包 L024SpecialTimeAttackStore 调用，确保服务与调度器共享同一表结构与排序契约。
 * 【线程模型与不变量】无状态只读工具类；所有 SQL 使用参数绑定，严禁拼接不可信输入。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更列定义或排序后运行 L024SpecialTimeAttackTest 与 L024TimeAttackLifecycleTest。
 */

package org.jfzr.expansion.l024;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import org.jfzr.economy.TradeModels;
import org.jfzr.expansion.l024.L024SpecialTimeAttackStore.Status;
import org.jfzr.expansion.l024.L024SpecialTimeAttackStore.TimeAttackRow;

/** Package-private SQL definitions and row mapping for {@code l024_special_time_attack_state}. */
final class L024SpecialTimeAttackSql {

  static final String SCHEMA_DDL = """
      CREATE TABLE IF NOT EXISTS l024_special_time_attack_state (
        character_id INTEGER NOT NULL,
        business_day_cst TEXT NOT NULL DEFAULT '',
        time_attack_id TEXT NOT NULL,
        spent_fatigue INTEGER NOT NULL DEFAULT 0,
        is_complete INTEGER NOT NULL DEFAULT 0 CHECK(is_complete IN (0, 1)),
        is_reward INTEGER NOT NULL DEFAULT 0 CHECK(is_reward IN (0, 1)),
        status TEXT NOT NULL DEFAULT 'ACTIVE',
        started_time_ms INTEGER NOT NULL DEFAULT 0,
        end_time_ms INTEGER NOT NULL DEFAULT 0,
        completed_time_ms INTEGER NOT NULL DEFAULT 0,
        tier_depth INTEGER NOT NULL DEFAULT 1,
        visited_rule_ids TEXT NOT NULL DEFAULT '',
        version INTEGER NOT NULL DEFAULT 0,
        is_expired INTEGER NOT NULL DEFAULT 0 CHECK(is_expired IN (0, 1)),
        PRIMARY KEY (character_id, time_attack_id))
      """;

  private static final String SELECT_COLUMNS = """
      SELECT character_id, business_day_cst, time_attack_id, spent_fatigue, is_complete, is_reward,
             status, started_time_ms, end_time_ms, completed_time_ms, tier_depth, visited_rule_ids,
             version, is_expired
      FROM l024_special_time_attack_state
      """;

  static final String SELECT_ROW_SQL =
      SELECT_COLUMNS + " WHERE character_id = ? AND time_attack_id = ?";

  static final String SELECT_LATEST_SQL =
      SELECT_COLUMNS
          + """
          WHERE character_id = ?
          ORDER BY business_day_cst DESC,
                   is_reward ASC,
                   is_expired ASC,
                   tier_depth DESC,
                   started_time_ms DESC,
                   CASE WHEN time_attack_id = '' THEN 0 ELSE 1 END ASC,
                   version DESC
          LIMIT 1
          """;

  static final String INSERT_ROW_SQL = """
      INSERT INTO l024_special_time_attack_state (
        character_id, business_day_cst, time_attack_id, spent_fatigue, is_complete, is_reward,
        status, started_time_ms, end_time_ms, completed_time_ms, tier_depth, visited_rule_ids,
        version, is_expired)
      VALUES (?, ?, ?, 0, 0, 0, 'ACTIVE', ?, ?, 0, ?, ?, 0, 0)
      """;

  static final String UPSERT_RECORD_SQL = """
      INSERT INTO l024_special_time_attack_state (
        character_id, business_day_cst, time_attack_id, spent_fatigue, is_complete, is_reward,
        status, started_time_ms, end_time_ms, completed_time_ms, tier_depth, visited_rule_ids,
        version, is_expired)
      VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?)
      ON CONFLICT(character_id, time_attack_id) DO UPDATE SET
        business_day_cst = excluded.business_day_cst,
        spent_fatigue = excluded.spent_fatigue,
        is_complete = excluded.is_complete,
        is_reward = excluded.is_reward,
        status = excluded.status,
        started_time_ms = excluded.started_time_ms,
        end_time_ms = excluded.end_time_ms,
        completed_time_ms = excluded.completed_time_ms,
        tier_depth = excluded.tier_depth,
        visited_rule_ids = excluded.visited_rule_ids,
        version = version + 1,
        is_expired = excluded.is_expired
      """;

  static final String UPDATE_PROGRESS_SQL = """
      UPDATE l024_special_time_attack_state
      SET spent_fatigue = ?, is_complete = ?, status = ?, completed_time_ms = ?, version = version + 1
      WHERE character_id = ? AND time_attack_id = ?
        AND is_reward = 0 AND is_expired = 0 AND version = ?
      """;

  static final String CLAIM_REWARD_CAS_SQL = """
      UPDATE l024_special_time_attack_state
      SET is_reward = 1, status = 'REWARDED', version = version + 1
      WHERE character_id = ? AND time_attack_id = ?
        AND is_complete = 1 AND is_reward = 0 AND is_expired = 0
        AND end_time_ms > ? AND version = ?
      """;

  static final String MARK_EXPIRED_SQL = """
      UPDATE l024_special_time_attack_state
      SET is_expired = 1, status = 'EXPIRED', version = version + 1
      WHERE character_id = ? AND time_attack_id = ?
        AND is_reward = 0 AND is_expired = 0 AND version = ?
      """;

  static final String DELETE_BY_CHAR_SQL =
      "DELETE FROM l024_special_time_attack_state WHERE character_id = ?";

  private L024SpecialTimeAttackSql() {}

  static TimeAttackRow mapRow(ResultSet rows) throws SQLException {
    String rawVisited = rows.getString(12);
    List<String> visited =
        rawVisited == null || rawVisited.isBlank()
            ? List.of()
            : Arrays.asList(rawVisited.split(","));
    String rawStatus = rows.getString(7);
    Status status = rawStatus == null || rawStatus.isBlank() ? Status.ACTIVE : Status.valueOf(rawStatus);
    return new TimeAttackRow(
        rows.getInt(1),
        rows.getString(2),
        rows.getString(3),
        rows.getInt(4),
        rows.getInt(5) == 1,
        rows.getInt(6) == 1,
        status,
        rows.getLong(8),
        rows.getLong(9),
        rows.getLong(10),
        rows.getInt(11),
        visited,
        rows.getLong(13),
        rows.getInt(14) == 1);
  }

  static boolean canGrantStockItem(Connection connection, String itemId) throws SQLException {
    if (itemId == null || itemId.isBlank()) {
      return false;
    }
    if (!TradeModels.tableExists(connection, "character_inventory")
        || !TradeModels.tableExists(connection, "character_inventory_expansion")
        || !TradeModels.tableExists(connection, "InventoryExtendLevelInfo")
        || !TradeModels.tableExists(connection, "ItemInfo")
        || !TradeModels.tableExists(connection, "inventory_tab_map")) {
      return false;
    }
    String sql = """
        SELECT 1 FROM ItemInfo i
        JOIN inventory_tab_map m ON m.code = i.InventoryTab AND m.code <> 'PENDING'
        WHERE i.Id = ? LIMIT 1
        """;
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setString(1, itemId);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next();
      }
    }
  }
}

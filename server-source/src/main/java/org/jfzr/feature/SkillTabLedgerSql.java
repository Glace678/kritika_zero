/* 【模块职责】封装双技能页元信息表与未结算消费账本快照表的事务内 SQL 读写与游标重放。
 * 【上游入口与下游输出】供 SkillTabSnapshotStore 在调用方 SQLite 事务内复用，读写 p12_character_skill_tab_meta、p12_character_skill_tab_spending_snapshot 与 character_skill_spending。
 * 【线程模型与不变量】所有方法均在调用方事务连接内执行，不执行 DDL；不删改历史已结算 character_skill_spending 审计记录。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动 SQL 或重放逻辑后运行 SkillTabSwitchRegression 与 L149SkillResetSyncTest。
 */

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.economy.TradeModels;

/** 双技能页 SP 元信息与消费账本快照 SQL 读写辅助。 */
final class SkillTabLedgerSql {
  record SpendingRow(
      String skillId, int oldLevel, int newLevel, int spCost, String createdAt) {}

  private SkillTabLedgerSql() {}

  static Integer readProgressionSkillPoints(Connection connection, int characterId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "character_progression")) {
      return null;
    }
    String sql = "SELECT skill_points FROM character_progression WHERE character_id = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getInt(1) : null;
      }
    }
  }

  static void updateProgressionSkillPoints(
      Connection connection, int characterId, int skillPoints) throws SQLException {
    if (!TradeModels.tableExists(connection, "character_progression")) {
      return;
    }
    String sql =
        "INSERT INTO character_progression(character_id, skill_points, updated_at)"
            + " VALUES (?, ?, CURRENT_TIMESTAMP)"
            + " ON CONFLICT(character_id) DO UPDATE SET"
            + " skill_points = excluded.skill_points, updated_at = CURRENT_TIMESTAMP";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setInt(2, Math.max(0, skillPoints));
      stmt.executeUpdate();
    }
  }

  static Integer readTabMetaSkillPoints(Connection connection, int characterId, int tabIndex)
      throws SQLException {
    if (!TradeModels.tableExists(connection, SkillTabSnapshotStore.META_TABLE)) {
      return null;
    }
    String sql =
        "SELECT skill_points FROM "
            + SkillTabSnapshotStore.META_TABLE
            + " WHERE character_id = ? AND skill_tab_index = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setInt(2, tabIndex);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getInt(1) : null;
      }
    }
  }

  static void upsertTabMeta(
      Connection connection,
      int characterId,
      int tabIndex,
      int skillPoints,
      long resetMarkLastId,
      long updatedAt)
      throws SQLException {
    if (!TradeModels.tableExists(connection, SkillTabSnapshotStore.META_TABLE)) {
      return;
    }
    String sql =
        "INSERT INTO "
            + SkillTabSnapshotStore.META_TABLE
            + " (character_id, skill_tab_index, skill_points, reset_mark_last_id, updated_at)"
            + " VALUES (?, ?, ?, ?, ?)"
            + " ON CONFLICT(character_id, skill_tab_index) DO UPDATE SET"
            + " skill_points = excluded.skill_points,"
            + " reset_mark_last_id = excluded.reset_mark_last_id,"
            + " updated_at = excluded.updated_at";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setInt(2, tabIndex);
      stmt.setInt(3, Math.max(0, skillPoints));
      stmt.setLong(4, Math.max(0L, resetMarkLastId));
      stmt.setLong(5, updatedAt);
      stmt.executeUpdate();
    }
  }

  static long readResetMark(Connection connection, int characterId) throws SQLException {
    if (!TradeModels.tableExists(connection, "character_skill_reset_mark")) {
      return 0L;
    }
    String sql = "SELECT last_id FROM character_skill_reset_mark WHERE character_id = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? Math.max(0L, rows.getLong(1)) : 0L;
      }
    }
  }

  static long readMaxSpendingId(Connection connection, int characterId) throws SQLException {
    if (!TradeModels.tableExists(connection, "character_skill_spending")) {
      return 0L;
    }
    String sql = "SELECT COALESCE(MAX(id), 0) FROM character_skill_spending WHERE character_id = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? Math.max(0L, rows.getLong(1)) : 0L;
      }
    }
  }

  static long advanceResetMarkToMax(Connection connection, int characterId) throws SQLException {
    long maxId = readMaxSpendingId(connection, characterId);
    if (!TradeModels.tableExists(connection, "character_skill_reset_mark")) {
      return maxId;
    }
    String sql =
        "INSERT INTO character_skill_reset_mark(character_id, last_id) VALUES (?, ?)"
            + " ON CONFLICT(character_id) DO UPDATE SET last_id = excluded.last_id";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setLong(2, maxId);
      stmt.executeUpdate();
    }
    return maxId;
  }

  static List<SpendingRow> readActiveSpendingRows(
      Connection connection, int characterId, long afterIdExclusive) throws SQLException {
    List<SpendingRow> result = new ArrayList<>();
    if (!TradeModels.tableExists(connection, "character_skill_spending")) {
      return result;
    }
    String sql =
        "SELECT skill_id, old_level, new_level, sp_cost, COALESCE(created_at, CURRENT_TIMESTAMP)"
            + " FROM character_skill_spending WHERE character_id = ? AND id > ? ORDER BY id ASC";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setLong(2, afterIdExclusive);
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          result.add(
              new SpendingRow(
                  rows.getString(1),
                  rows.getInt(2),
                  rows.getInt(3),
                  rows.getInt(4),
                  rows.getString(5)));
        }
      }
    }
    return result;
  }

  static int readActiveSpentSp(Connection connection, int characterId) throws SQLException {
    long resetMark = readResetMark(connection, characterId);
    return sumSpendingCost(readActiveSpendingRows(connection, characterId, resetMark));
  }

  static int sumSpendingCost(List<SpendingRow> rows) {
    int total = 0;
    for (SpendingRow row : rows) {
      total = Math.addExact(total, Math.max(0, row.spCost()));
    }
    return total;
  }

  static void saveSpendingSnapshot(
      Connection connection, int characterId, int tabIndex, List<SpendingRow> rows)
      throws SQLException {
    if (!TradeModels.tableExists(connection, SkillTabSnapshotStore.SPENDING_SNAPSHOT_TABLE)) {
      return;
    }
    String deleteSql =
        "DELETE FROM "
            + SkillTabSnapshotStore.SPENDING_SNAPSHOT_TABLE
            + " WHERE character_id = ? AND skill_tab_index = ?";
    try (PreparedStatement del = connection.prepareStatement(deleteSql)) {
      del.setInt(1, characterId);
      del.setInt(2, tabIndex);
      del.executeUpdate();
    }
    if (rows.isEmpty()) {
      return;
    }
    String insertSql =
        "INSERT INTO "
            + SkillTabSnapshotStore.SPENDING_SNAPSHOT_TABLE
            + " (character_id, skill_tab_index, seq, skill_id, old_level, new_level, sp_cost, created_at)"
            + " VALUES (?, ?, ?, ?, ?, ?, ?, ?)";
    try (PreparedStatement ins = connection.prepareStatement(insertSql)) {
      int seq = 1;
      for (SpendingRow row : rows) {
        ins.setInt(1, characterId);
        ins.setInt(2, tabIndex);
        ins.setInt(3, seq++);
        ins.setString(4, row.skillId());
        ins.setInt(5, row.oldLevel());
        ins.setInt(6, row.newLevel());
        ins.setInt(7, row.spCost());
        ins.setString(8, row.createdAt());
        ins.executeUpdate();
      }
    }
  }

  static long replaySpendingSnapshot(Connection connection, int characterId, int tabIndex)
      throws SQLException {
    long markBeforeReplay = advanceResetMarkToMax(connection, characterId);
    if (!TradeModels.tableExists(connection, SkillTabSnapshotStore.SPENDING_SNAPSHOT_TABLE)
        || !TradeModels.tableExists(connection, "character_skill_spending")) {
      return markBeforeReplay;
    }
    String selectSql =
        "SELECT skill_id, old_level, new_level, sp_cost, created_at FROM "
            + SkillTabSnapshotStore.SPENDING_SNAPSHOT_TABLE
            + " WHERE character_id = ? AND skill_tab_index = ? ORDER BY seq ASC";
    String insertSql =
        "INSERT INTO character_skill_spending"
            + " (character_id, skill_id, old_level, new_level, sp_cost, created_at)"
            + " VALUES (?, ?, ?, ?, ?, ?)";
    try (PreparedStatement sel = connection.prepareStatement(selectSql);
        PreparedStatement ins = connection.prepareStatement(insertSql)) {
      sel.setInt(1, characterId);
      sel.setInt(2, tabIndex);
      try (ResultSet rows = sel.executeQuery()) {
        while (rows.next()) {
          ins.setInt(1, characterId);
          ins.setString(2, rows.getString(1));
          ins.setInt(3, rows.getInt(2));
          ins.setInt(4, rows.getInt(3));
          ins.setInt(5, rows.getInt(4));
          ins.setString(6, rows.getString(5));
          ins.executeUpdate();
        }
      }
    }
    return markBeforeReplay;
  }

  static void deleteCharacterRows(Connection connection, String table, long characterId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, table)) {
      return;
    }
    try (PreparedStatement stmt =
        connection.prepareStatement("DELETE FROM " + table + " WHERE character_id = ?")) {
      stmt.setLong(1, characterId);
      stmt.executeUpdate();
    }
  }
}

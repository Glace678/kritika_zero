/* 【模块职责】管理 P12 道具变换域附加表结构与每库首次独立 DDL 提交。
 * 【上游入口与下游输出】供 ReforgeDiceService 在业务事务前独立建表，输出 p12_dice_reforge_state。
 * 【线程模型与不变量】按 Database 隔离同步初始化；仅在独立 runAtomic 提交返回后发布 committed。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增表须保持纯附加并跑 ReforgeDiceRegression 的回滚免疫用例。
 */

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeModels;

final class ReforgeDiceSchema {
  private static final String DICE_REFORGE_TABLE_DDL =
      "CREATE TABLE IF NOT EXISTS p12_dice_reforge_state ("
          + "character_id INTEGER NOT NULL,"
          + "instance_id INTEGER NOT NULL,"
          + "option_slot INTEGER NOT NULL,"
          + "event_option_id TEXT NOT NULL,"
          + "reforge_count INTEGER NOT NULL DEFAULT 1,"
          + "updated_at INTEGER NOT NULL,"
          + "PRIMARY KEY (character_id, instance_id, option_slot))";

  private static final WeakHashMap<Database, ReforgeDiceSchema> DATABASES =
      new WeakHashMap<>();

  private volatile boolean diceReforgeCommitted;

  private ReforgeDiceSchema() {}

  private static synchronized ReforgeDiceSchema forDatabase(Database database) {
    return DATABASES.computeIfAbsent(database, ignored -> new ReforgeDiceSchema());
  }

  static void ensureDiceReforgeSchema(P12WaveStateDao stateDao) {
    if (stateDao == null || stateDao.database() == null) {
      return;
    }
    ReforgeDiceSchema guard = forDatabase(stateDao.database());
    if (!guard.diceReforgeCommitted) {
      guard.commitDiceReforgeOnce(stateDao);
    }
  }

  private synchronized void commitDiceReforgeOnce(P12WaveStateDao stateDao) {
    if (diceReforgeCommitted) {
      return;
    }
    stateDao.runAtomic(
        true,
        connection -> {
          createDiceReforgeTable(connection);
          return null;
        });
    diceReforgeCommitted = true;
  }

  private static void createDiceReforgeTable(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(DICE_REFORGE_TABLE_DDL);
    }
  }

  static Map<Long, Map<Integer, String>> loadCharacterDiceEventOptions(
      Connection connection, int characterId) throws SQLException {
    if (connection == null || characterId <= 0
        || !TradeModels.tableExists(connection, "p12_dice_reforge_state")) {
      return Map.of();
    }
    String sql =
        "SELECT instance_id, option_slot, event_option_id FROM p12_dice_reforge_state "
            + "WHERE character_id = ? ORDER BY instance_id ASC, option_slot ASC";
    LinkedHashMap<Long, LinkedHashMap<Integer, String>> grouped = new LinkedHashMap<>();
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setInt(1, characterId);
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          grouped
              .computeIfAbsent(rows.getLong(1), ignored -> new LinkedHashMap<>())
              .put(rows.getInt(2), rows.getString(3));
        }
      }
    }
    LinkedHashMap<Long, Map<Integer, String>> result = new LinkedHashMap<>(grouped.size() * 2);
    for (Map.Entry<Long, LinkedHashMap<Integer, String>> entry : grouped.entrySet()) {
      result.put(entry.getKey(), Collections.unmodifiableMap(entry.getValue()));
    }
    return Collections.unmodifiableMap(result);
  }

  static Map<Integer, String> loadDiceEventOptionsByInstanceId(
      Connection connection, long instanceId) throws SQLException {
    if (connection == null || instanceId <= 0L
        || !TradeModels.tableExists(connection, "p12_dice_reforge_state")) {
      return Map.of();
    }
    String sql =
        "SELECT option_slot, event_option_id FROM p12_dice_reforge_state "
            + "WHERE instance_id = ? ORDER BY option_slot ASC";
    LinkedHashMap<Integer, String> result = new LinkedHashMap<>();
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, instanceId);
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          String optionId = rows.getString(2);
          if (optionId != null && !optionId.isBlank()) {
            result.put(rows.getInt(1), optionId);
          }
        }
      }
    }
    return result.isEmpty() ? Map.of() : Collections.unmodifiableMap(result);
  }
}

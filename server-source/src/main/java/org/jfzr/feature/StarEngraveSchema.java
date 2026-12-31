/* 【模块职责】管理 P12 物品改造域扩展表的独立提交 DDL 初始化守卫。
 * 【上游入口与下游输出】供 StarEngraveService 等同包服务在业务事务前调用，提交 p12_item_star_engrave 系列表结构。
 * 【线程模型与不变量】按 Database 维度弱引用缓存 SchemaGuard；DDL 经独立 runAtomic 提交后才置位 committed，防止业务回滚撤销建表。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更表结构后运行 StarEngraveServiceRegression 验证首次拒写回滚后表仍持久存在。
 */

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.protocol.P12ItemWireHelper;

final class StarEngraveSchema {
  private static final WeakHashMap<Database, SchemaGuard> GUARDS = new WeakHashMap<>();

  private static final String[] STAR_ENGRAVE_DDL = {
    "CREATE TABLE IF NOT EXISTS p12_item_star_engrave ("
        + "character_id INTEGER NOT NULL,"
        + "item_row_id INTEGER NOT NULL,"
        + "star_level INTEGER NOT NULL DEFAULT 0 CHECK(star_level >= 0),"
        + "updated_at INTEGER NOT NULL,"
        + "PRIMARY KEY (character_id, item_row_id))",
    "CREATE TABLE IF NOT EXISTS p12_item_star_engrave_pieces ("
        + "character_id INTEGER NOT NULL,"
        + "item_row_id INTEGER NOT NULL,"
        + "piece_slot INTEGER NOT NULL CHECK(piece_slot >= 0),"
        + "active INTEGER NOT NULL DEFAULT 0 CHECK(active IN (0, 1)),"
        + "attempt_count INTEGER NOT NULL DEFAULT 0 CHECK(attempt_count >= 0),"
        + "updated_at INTEGER NOT NULL,"
        + "PRIMARY KEY (character_id, item_row_id, piece_slot))"
  };

  private StarEngraveSchema() {}

  private static final class SchemaGuard {
    private volatile boolean starEngraveCommitted;
  }

  private static synchronized SchemaGuard guardFor(Database database) {
    return GUARDS.computeIfAbsent(database, ignored -> new SchemaGuard());
  }

  static void ensureStarEngraveSchema(P12WaveStateDao stateDao) {
    if (stateDao == null || stateDao.database() == null) {
      return;
    }
    SchemaGuard guard = guardFor(stateDao.database());
    if (guard.starEngraveCommitted) {
      return;
    }
    synchronized (guard) {
      if (guard.starEngraveCommitted) {
        return;
      }
      stateDao.runAtomic(
          true,
          connection -> {
            executeDdl(connection, STAR_ENGRAVE_DDL);
            return null;
          });
      guard.starEngraveCommitted = true;
    }
  }

  private static void executeDdl(Connection connection, String[] statements) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      for (String ddl : statements) {
        statement.execute(ddl);
      }
    }
  }

  static int loadStarLevel(Connection conn, int characterId, long itemRowId) throws SQLException {
    String sql =
        "SELECT star_level FROM p12_item_star_engrave WHERE character_id = ? AND item_row_id = ?";
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setInt(1, characterId);
      query.setLong(2, itemRowId);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  static Map<Integer, P12ItemWireHelper.PieceInfo> loadAllPieces(
      Connection conn, int characterId, long itemRowId) throws SQLException {
    String sql =
        "SELECT piece_slot, active, attempt_count FROM p12_item_star_engrave_pieces "
            + "WHERE character_id = ? AND item_row_id = ? ORDER BY piece_slot ASC";
    Map<Integer, P12ItemWireHelper.PieceInfo> pieces = new LinkedHashMap<>();
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setInt(1, characterId);
      query.setLong(2, itemRowId);
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          pieces.put(rows.getInt(1), new P12ItemWireHelper.PieceInfo(rows.getInt(2) == 1, rows.getInt(3)));
        }
      }
    }
    return Map.copyOf(pieces);
  }

  static Map<Long, P12ItemWireHelper.StarEngraveData> loadAllStarEngraveData(
      Connection conn, int characterId) throws SQLException {
    if (conn == null || characterId <= 0) {
      return Map.of();
    }
    boolean hasLevelTable = TradeModels.tableExists(conn, "p12_item_star_engrave");
    boolean hasPieceTable = TradeModels.tableExists(conn, "p12_item_star_engrave_pieces");
    if (!hasLevelTable && !hasPieceTable) {
      return Map.of();
    }
    LinkedHashMap<Long, Integer> levels = hasLevelTable ? readLevelsByCharacter(conn, characterId) : new LinkedHashMap<>();
    LinkedHashMap<Long, LinkedHashMap<Integer, P12ItemWireHelper.PieceInfo>> piecesByItem =
        hasPieceTable ? readPiecesByCharacter(conn, characterId) : new LinkedHashMap<>();
    LinkedHashSet<Long> allItemIds = new LinkedHashSet<>(levels.keySet());
    allItemIds.addAll(piecesByItem.keySet());
    if (allItemIds.isEmpty()) {
      return Map.of();
    }
    LinkedHashMap<Long, P12ItemWireHelper.StarEngraveData> result = new LinkedHashMap<>(allItemIds.size() * 2);
    for (Long itemId : allItemIds) {
      int level = levels.getOrDefault(itemId, 0);
      Map<Integer, P12ItemWireHelper.PieceInfo> pieces =
          piecesByItem.containsKey(itemId) ? Collections.unmodifiableMap(piecesByItem.get(itemId)) : Map.of();
      result.put(itemId, new P12ItemWireHelper.StarEngraveData(level, pieces));
    }
    return Collections.unmodifiableMap(result);
  }

  static Optional<P12ItemWireHelper.StarEngraveData> loadStarEngraveDataByRowId(
      Connection conn, long itemRowId) throws SQLException {
    if (conn == null || itemRowId <= 0L) {
      return Optional.empty();
    }
    boolean hasLevelTable = TradeModels.tableExists(conn, "p12_item_star_engrave");
    boolean hasPieceTable = TradeModels.tableExists(conn, "p12_item_star_engrave_pieces");
    if (!hasLevelTable && !hasPieceTable) {
      return Optional.empty();
    }
    boolean foundLevel = false;
    int level = 0;
    if (hasLevelTable) {
      try (PreparedStatement q = conn.prepareStatement(
          "SELECT star_level FROM p12_item_star_engrave WHERE item_row_id = ? LIMIT 1")) {
        q.setLong(1, itemRowId);
        try (ResultSet rows = q.executeQuery()) {
          if (rows.next()) {
            foundLevel = true;
            level = rows.getInt(1);
          }
        }
      }
    }
    LinkedHashMap<Integer, P12ItemWireHelper.PieceInfo> pieces = new LinkedHashMap<>();
    if (hasPieceTable) {
      try (PreparedStatement q = conn.prepareStatement(
          "SELECT piece_slot, active, attempt_count FROM p12_item_star_engrave_pieces "
              + "WHERE item_row_id = ? ORDER BY piece_slot ASC")) {
        q.setLong(1, itemRowId);
        try (ResultSet rows = q.executeQuery()) {
          while (rows.next()) {
            pieces.put(rows.getInt(1), new P12ItemWireHelper.PieceInfo(rows.getInt(2) == 1, rows.getInt(3)));
          }
        }
      }
    }
    if (!foundLevel && pieces.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(new P12ItemWireHelper.StarEngraveData(level, Collections.unmodifiableMap(pieces)));
  }

  private static LinkedHashMap<Long, Integer> readLevelsByCharacter(Connection conn, int characterId)
      throws SQLException {
    LinkedHashMap<Long, Integer> levels = new LinkedHashMap<>();
    String sql = "SELECT item_row_id, star_level FROM p12_item_star_engrave WHERE character_id = ? ORDER BY item_row_id ASC";
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setInt(1, characterId);
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          levels.put(rows.getLong(1), rows.getInt(2));
        }
      }
    }
    return levels;
  }

  private static LinkedHashMap<Long, LinkedHashMap<Integer, P12ItemWireHelper.PieceInfo>> readPiecesByCharacter(
      Connection conn, int characterId) throws SQLException {
    LinkedHashMap<Long, LinkedHashMap<Integer, P12ItemWireHelper.PieceInfo>> map = new LinkedHashMap<>();
    String sql =
        "SELECT item_row_id, piece_slot, active, attempt_count FROM p12_item_star_engrave_pieces "
            + "WHERE character_id = ? ORDER BY item_row_id ASC, piece_slot ASC";
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setInt(1, characterId);
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          map.computeIfAbsent(rows.getLong(1), ignored -> new LinkedHashMap<>())
              .put(rows.getInt(2), new P12ItemWireHelper.PieceInfo(rows.getInt(3) == 1, rows.getInt(4)));
        }
      }
    }
    return map;
  }

  static void resetPieces(Connection conn, int characterId, long itemRowId) throws SQLException {
    String sql = "DELETE FROM p12_item_star_engrave_pieces WHERE character_id = ? AND item_row_id = ?";
    try (PreparedStatement statement = conn.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setLong(2, itemRowId);
      statement.executeUpdate();
    }
  }
}

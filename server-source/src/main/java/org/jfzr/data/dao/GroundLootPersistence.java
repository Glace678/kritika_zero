// 【模块职责】记录地面物品、属性、回放与落袋前的所有者归属。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.HashMap;
import java.util.Map;

final class GroundLootPersistence {
  static List<MonsterLootDao.Ground> persistGroundDrops(
      Connection connection,
      long character,
      String run,
      String sector,
      int serial,
      float x,
      float y,
      float z,
      int rank,
      List<MonsterLootDao.Item> items)
      throws Exception {
    var ground = new ArrayList<MonsterLootDao.Ground>();
    int ordinal = 0;

    for (MonsterLootDao.Item item : items) {
      if (item.count() > 0
          && (!item.id().equals("Gold") || item.gold() > 0L)) {
        long id =
            insertGroundItem(
                connection,
                character,
                run,
                sector,
                serial,
                ordinal++,
                x,
                y,
                z,
                rank,
                item);
        persistGroundItemStatuses(connection, id, item);

        MonsterLootDao.Ground drop =
            new MonsterLootDao.Ground(
                id,
                character,
                run,
                sector,
                serial,
                item,
                x,
                y,
                z,
                rank,
                "GROUND");
        drop.serial();
        ground.add(drop);
      }
    }

    return ground;
  }

  static void persistGroundItemStatuses(
      Connection connection, long id, MonsterLootDao.Item item) throws Exception {
    if (item.status().isEmpty()) {
      return;
    }
    try (var insert = connection.prepareStatement("INSERT INTO monster_ground_status VALUES(?,?,?)")) {
      insert.setLong(1, id);
      for (var entry : item.status().entrySet()) {
        insert.setString(2, entry.getKey());
        insert.setDouble(3, entry.getValue());
        if (insert.executeUpdate() != 1) {
          throw new SQLException("Ground loot status was not persisted");
        }
      }
    }
    verifyGroundStatuses(connection, id, item);
  }

  // A single readback binds all rolled attributes to this generated ground identity.
  private static void verifyGroundStatuses(Connection db, long id, MonsterLootDao.Item item)
      throws SQLException {
    var remaining = new HashMap<>(item.status());
    try (var query = db.prepareStatement(
        "SELECT status_key,value FROM monster_ground_status WHERE loot_id=?")) {
      query.setLong(1, id);
      try (var rows = query.executeQuery()) {
        verifyGroundStatusRows(rows, remaining);
      }
    }
    if (!remaining.isEmpty()) {
      throw new SQLException("Ground loot status was not persisted");
    }
  }

  private static void verifyGroundStatusRows(ResultSet rows, Map<String, Double> remaining)
      throws SQLException {
    while (rows.next()) {
      Double expected = remaining.remove(rows.getString(1));
      double value = rows.getDouble(2);
      if (rows.wasNull() || expected == null || value != expected) {
        throw new SQLException("Ground loot status was not persisted");
      }
    }
  }

  static long insertGroundItem(
      Connection connection,
      long character,
      String run,
      String sector,
      int serial,
      int ordinal,
      float x,
      float y,
      float z,
      int rank,
      MonsterLootDao.Item item)
      throws Exception {
    long id;
    try (PreparedStatement insertMonsterGroundLoot =
        connection.prepareStatement(
            "INSERT INTO monster_ground_loot(character_id,run_id,sector_id,npc_serial,ordinal,item_id,quantity,gold,grade,status_xml,x,y,z,npc_rank,enhance_level) VALUES(?,?,?,?,?,?,?,?,?,'',?,?,?,?,?)",
            1)) {
      GroundLootCatalog.identity(insertMonsterGroundLoot, character, run, sector, serial);
      insertMonsterGroundLoot.setInt(5, ordinal);
      insertMonsterGroundLoot.setString(6, item.id());
      insertMonsterGroundLoot.setInt(7, item.count());
      insertMonsterGroundLoot.setLong(8, item.gold());
      insertMonsterGroundLoot.setString(9, item.grade());
      insertMonsterGroundLoot.setFloat(10, x);
      insertMonsterGroundLoot.setFloat(11, y);
      insertMonsterGroundLoot.setFloat(12, z);
      insertMonsterGroundLoot.setInt(13, rank);
      insertMonsterGroundLoot.setInt(14, item.enhanceLevel());
      if (insertMonsterGroundLoot.executeUpdate() != 1) {
        throw new SQLException("Ground loot row was not persisted");
      }

      try (ResultSet rows3 = insertMonsterGroundLoot.getGeneratedKeys()) {
        if (!rows3.next()) {
          throw new IllegalStateException("Missing loot identity");
        }

        id = rows3.getLong(1);
      }
    }

    requireGroundIdentity(connection, id, character, run, sector, serial, ordinal);
    return id;
  }

  private static void requireGroundIdentity(Connection db, long id, long character,
      String run, String sector, int serial, int ordinal) throws SQLException {
    String sql = """
        SELECT id FROM monster_ground_loot
        WHERE character_id=? AND run_id=? AND sector_id=? AND npc_serial=? AND ordinal=?
        """;
    try (var query = db.prepareStatement(sql)) {
      GroundLootCatalog.identity(query, character, run, sector, serial);
      query.setInt(5, ordinal);
      try (var rows = query.executeQuery()) {
        if (!rows.next() || rows.getLong(1) != id || rows.next()) {
          throw new SQLException("Ground loot row was not persisted");
        }
      }
    }
  }

  static void recordDeath(Connection db, long character, String run, String sector, int serial,
      String npc) throws SQLException {
    try (var receipt = db.prepareStatement("INSERT INTO monster_loot_death VALUES(?,?,?,?,?)")) {
      GroundLootCatalog.identity(receipt, character, run, sector, serial);
      receipt.setString(5, npc);
      if (receipt.executeUpdate() != 1) {
        throw new SQLException("Ground loot death receipt was not persisted");
      }
    }
    String sql = """
        SELECT npc_id FROM monster_loot_death
        WHERE character_id=? AND run_id=? AND sector_id=? AND npc_serial=?
        """;
    try (var query = db.prepareStatement(sql)) {
      GroundLootCatalog.identity(query, character, run, sector, serial);
      try (var rows = query.executeQuery()) {
        if (!rows.next() || !npc.equals(rows.getString(1)) || rows.next()) {
          throw new SQLException("Ground loot death receipt was not persisted");
        }
      }
    }
  }

  static boolean alreadyDropped(Connection db, long character, String run, String sector, int serial)
      throws SQLException {
    String sql = """
        SELECT 1 FROM monster_loot_death WHERE character_id=? AND run_id=? AND sector_id=? AND npc_serial=?
        """;
    try (var query = db.prepareStatement(sql)) {
      GroundLootCatalog.identity(query, character, run, sector, serial);
      try (var rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }
}

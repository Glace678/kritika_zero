// 【模块职责】记录地面物品、属性、回放与落袋前的所有者归属。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map.Entry;

final class GroundLootPersistence {
  static List<MonsterLootDao.Ground> persistGroundDrops(
      Connection connection,
      long deathId,
      String deathKey,
      String deathKey2,
      int deathIndex,
      float amount,
      float inputAmount,
      float localAmount,
      int localNumber,
      List<MonsterLootDao.Item> currentEntries)
      throws Exception {
    ArrayList localEntries = new ArrayList();
    int number2 = 0;

    for (MonsterLootDao.Item currentItem :
        (java.lang.Iterable<MonsterLootDao.Item>) (java.lang.Iterable<?>) (currentEntries)) {
      if (currentItem.count() > 0
          && (!currentItem.id().equals("Gold") || currentItem.gold() > 0L)) {
        long identifier =
            insertGroundItem(
                connection,
                deathId,
                deathKey,
                deathKey2,
                deathIndex,
                number2++,
                amount,
                inputAmount,
                localAmount,
                localNumber,
                currentItem);
        persistGroundItemStatuses(connection, identifier, currentItem);

        MonsterLootDao.Ground currentGround =
            new MonsterLootDao.Ground(
                identifier,
                deathId,
                deathKey,
                deathKey2,
                deathIndex,
                currentItem,
                amount,
                inputAmount,
                localAmount,
                localNumber,
                "GROUND");
        currentGround.serial();
        localEntries.add(currentGround);
      }
    }

    return localEntries;
  }

  static void persistGroundItemStatuses(
      Connection connection, long identifier, MonsterLootDao.Item currentItem) throws Exception {
    for (Entry entry : currentItem.status().entrySet()) {
      try (PreparedStatement insertMonsterGroundStatus =
          connection.prepareStatement("INSERT INTO monster_ground_status VALUES(?,?,?)")) {
        insertMonsterGroundStatus.setLong(1, identifier);
        insertMonsterGroundStatus.setString(2, (String) entry.getKey());
        insertMonsterGroundStatus.setDouble(3, (Double) entry.getValue());
        insertMonsterGroundStatus.executeUpdate();
      }
    }
  }

  static long insertGroundItem(
      Connection connection,
      long deathId,
      String deathKey,
      String deathKey2,
      int deathIndex,
      int number2,
      float amount,
      float inputAmount,
      float localAmount,
      int localNumber,
      MonsterLootDao.Item currentItem)
      throws Exception {
    long identifier;
    try (PreparedStatement insertMonsterGroundLoot =
        connection.prepareStatement(
            "INSERT INTO monster_ground_loot(character_id,run_id,sector_id,npc_serial,ordinal,item_id,quantity,gold,grade,status_xml,x,y,z,npc_rank,enhance_level) VALUES(?,?,?,?,?,?,?,?,?,'',?,?,?,?,?)",
            1)) {
      GroundLootCatalog.identity(insertMonsterGroundLoot, deathId, deathKey, deathKey2, deathIndex);
      insertMonsterGroundLoot.setInt(5, number2);
      insertMonsterGroundLoot.setString(6, currentItem.id());
      insertMonsterGroundLoot.setInt(7, currentItem.count());
      insertMonsterGroundLoot.setLong(8, currentItem.gold());
      insertMonsterGroundLoot.setString(9, currentItem.grade());
      insertMonsterGroundLoot.setFloat(10, amount);
      insertMonsterGroundLoot.setFloat(11, inputAmount);
      insertMonsterGroundLoot.setFloat(12, localAmount);
      insertMonsterGroundLoot.setInt(13, localNumber);
      insertMonsterGroundLoot.setInt(14, currentItem.enhanceLevel());
      insertMonsterGroundLoot.executeUpdate();

      try (ResultSet rows3 = insertMonsterGroundLoot.getGeneratedKeys()) {
        if (!rows3.next()) {
          throw new IllegalStateException("Missing loot identity");
        }

        identifier = rows3.getLong(1);
      }
    }

    return identifier;
  }

  static boolean commitLootReplay(
      Connection connection,
      Statement statement,
      long deathId,
      String deathKey,
      String deathKey2,
      int deathIndex)
      throws Exception {
    try (PreparedStatement findMonsterLootDeath =
        connection.prepareStatement(
            "SELECT 1 FROM monster_loot_death WHERE character_id=? AND run_id=? AND sector_id=? AND npc_serial=?")) {
      GroundLootCatalog.identity(findMonsterLootDeath, deathId, deathKey, deathKey2, deathIndex);

      try (ResultSet rows = findMonsterLootDeath.executeQuery()) {
        if (rows.next()) {
          statement.execute("COMMIT");
          return true;
        }
      }
    }
    return false;
  }
}

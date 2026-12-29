// 【模块职责】在一个事务内限定角色、局号、扇区并拾取；重放不重复发放。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.WriteTxn;

final class GroundLootClaims {
  static MonsterLootDao.Claim claim(MonsterLootDao owner,
      long character, String run, String sector, int serial) {
    if (serial <= MonsterLootDao.SERIAL_BASE) {
      return new MonsterLootDao.Claim(2, false, null, List.of(), 0L, 0L);
    }
    try (var connection = owner.db.open(); var tx = WriteTxn.withFiveSecondWait(connection)) {
      return settleGroundClaim(connection, tx, character, run, sector, serial);
    } catch (Exception failure) {
      throw new IllegalStateException("Claim monster ground loot failed", failure);
    }
  }

  private static MonsterLootDao.Claim settleGroundClaim(Connection connection, WriteTxn tx,
      long owner, String run, String sector, int serial) throws Exception {
    int runSerial = serial - MonsterLootDao.SERIAL_BASE;
    var ground = GroundLootPersistence.hasRunSerialColumn(connection)
        ? GroundLootCatalog.loadByRunSerial(connection, owner, run, runSerial)
        : GroundLootCatalog.load(connection, (long) runSerial);
    long gold = RewardInputs.gold(connection, owner, "Missing loot owner");
    if (ground == null || ground.character() != owner || !ground.run().equals(run)
        || !ground.sector().equals(sector)) {
      tx.commit();
      return new MonsterLootDao.Claim(2, false, null, List.of(), gold, gold);
    }
    if (!ground.state().equals("GROUND")) {
      boolean replay = ground.state().equals("PICKED");
      tx.commit();
      return new MonsterLootDao.Claim(replay ? 0 : 2, replay, ground, List.of(), gold, gold);
    }

    long afterGold = gold;
    List<FeatureDb.InventoryChange> entries = List.of();
    if (ground.item().id().equals("Gold")) {
      afterGold = computeAfterGold(gold, ground.item().gold());
      if (afterGold > Integer.MAX_VALUE) {
        return new MonsterLootDao.Claim(3, false, ground, List.of(), gold, gold);
      }
      grantGold(connection, owner, afterGold);
    } else {
      try {
        entries = RewardInventory.give(connection, owner, ground.item().id(), ground.item().count());
      } catch (RewardInventory.Full full) {
        return new MonsterLootDao.Claim(3, false, ground, List.of(), gold, gold);
      }
      applyGroundItemMetadata(connection, owner, ground, entries);
    }

    markGroundItemPicked(connection, ground, entries);
    Set<String> quests = entries.isEmpty() ? Set.of()
        : QuestRuntimeDao.refreshInventoryItem(connection, owner, ground.item().id());
    tx.commit();
    return new MonsterLootDao.Claim(0, false, ground, List.copyOf(entries), gold, afterGold, quests);
  }

  private static long computeAfterGold(long gold, long drop) {
    if (gold < 0 || drop < 0) {
      throw new IllegalStateException("Negative pickup gold");
    }
    try {
      return Math.addExact(gold, drop);
    } catch (ArithmeticException overflow) {
      return (long) Integer.MAX_VALUE + 1L;
    }
  }

  private static void grantGold(Connection connection, long owner, long amount) throws SQLException {
    try (var update = connection.prepareStatement(
        "UPDATE game_character SET gold=? WHERE id=? AND typeof(gold)='integer'"
            + " AND gold BETWEEN 0 AND 2147483647 AND ? BETWEEN 0 AND 2147483647")) {
      update.setLong(1, amount);
      update.setLong(2, owner);
      update.setLong(3, amount);
      if (update.executeUpdate() != 1) {
        throw new IllegalStateException("Pickup gold exceeds native cap or owner missing");
      }
    }
  }

  private static void applyGroundItemMetadata(Connection db, long owner, MonsterLootDao.Ground ground,
      List<FeatureDb.InventoryChange> entries) throws SQLException {
    var item = ground.item();
    if (!item.grade().isBlank()) {
      applyGrade(db, owner, item, entries);
    }
    if (!item.status().isEmpty()) {
      applyStatus(db, item.status(), entries);
    }
  }

  private static void applyGrade(Connection db, long owner, MonsterLootDao.Item item,
      List<FeatureDb.InventoryChange> entries) throws SQLException {
    try (var update = db.prepareStatement(
        "UPDATE character_inventory SET grade=?,enhance_level=? WHERE character_id=? AND id=?")) {
      update.setString(1, item.grade());
      update.setInt(2, item.enhanceLevel());
      update.setLong(3, owner);
      for (var change : entries) {
        update.setLong(4, change.item().id());
        if (update.executeUpdate() != 1) {
          throw new SQLException("Ground item grade was not persisted");
        }
      }
    }
  }

  private static void applyStatus(Connection db, Map<String, Double> status,
      List<FeatureDb.InventoryChange> entries) throws SQLException {
    try (var insert = db.prepareStatement(
        "INSERT OR REPLACE INTO equipment_instance_status(instance_id,kind,status_key,value,source)"
            + " VALUES(?,'STATUS',?,?,'monster-loot')")) {
      for (var change : entries) {
        insertGroundStatus(insert, change.item().id(), status);
      }
    }
  }

  private static void insertGroundStatus(java.sql.PreparedStatement insert, long instance,
      Map<String, Double> status) throws SQLException {
    insert.setLong(1, instance);
    for (var field : status.entrySet()) {
      insert.setString(2, field.getKey());
      insert.setDouble(3, field.getValue());
      if (insert.executeUpdate() != 1) {
        throw new SQLException("Ground item status was not persisted");
      }
    }
  }

  private static void markGroundItemPicked(Connection db, MonsterLootDao.Ground ground,
      List<FeatureDb.InventoryChange> entries) throws SQLException {
    try (var update = db.prepareStatement(
        "UPDATE monster_ground_loot SET state='PICKED',inventory_id=? WHERE id=? AND state='GROUND'")) {
      if (entries.isEmpty()) {
        update.setNull(1, java.sql.Types.INTEGER);
      } else {
        update.setLong(1, entries.getFirst().item().id());
      }
      update.setLong(2, ground.id());
      if (update.executeUpdate() != 1) {
        throw new IllegalStateException("Concurrent ground transfer");
      }
    }
  }
}

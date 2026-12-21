// 【模块职责】在一个事务内限定角色、局号、扇区并拾取；重放不重复发放。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.List;
import java.util.Map.Entry;
import java.util.Set;
import org.jfzr.feature.FeatureDb;

final class GroundLootClaims {
  static MonsterLootDao.Claim claim(MonsterLootDao owner,
      long claimId, String claimKey, String inputClaimKey, int claimIndex) {
    if (claimIndex <= 1610612736) {
      return new MonsterLootDao.Claim(2, false, null, List.of(), 0L, 0L);
    }

    try (Connection connection = owner.db.open();
        Statement statement = connection.createStatement(); ) {
      statement.execute("PRAGMA busy_timeout=5000");
      statement.execute("BEGIN IMMEDIATE");

      try {
        return settleGroundClaim(owner,
            connection, statement, claimId, claimKey, inputClaimKey, claimIndex);
      } catch (Exception failure) {
        statement.execute("ROLLBACK");
        throw failure;
      }

    } catch (Exception currentFailure) {
      throw new IllegalStateException("Claim monster ground loot failed", currentFailure);
    }
  }

  static MonsterLootDao.Claim settleGroundClaim(MonsterLootDao owner,
      Connection connection,
      Statement statement,
      long claimId,
      String claimKey,
      String inputClaimKey,
      int claimIndex)
      throws Exception {
    MonsterLootDao.Ground currentGround = GroundLootCatalog.load(connection, (long) (claimIndex - 1610612736));
    long currentGold = RewardInputs.gold(connection, claimId, "Missing loot owner");
    if (currentGround != null
        && currentGround.character() == claimId
        && currentGround.run().equals(claimKey)
        && currentGround.sector().equals(inputClaimKey)) {
      if (currentGround.state().equals("PICKED")) {
        statement.execute("COMMIT");
        return new MonsterLootDao.Claim(
            0, true, currentGround, List.of(), currentGold, currentGold);
      }

      if (!currentGround.state().equals("GROUND")) {
        statement.execute("COMMIT");
        return new MonsterLootDao.Claim(
            2, false, currentGround, List.of(), currentGold, currentGold);
      }

      long identifier = currentGold;
      List entries;
      if (currentGround.item().id().equals("Gold")) {
        entries = List.of();
        identifier = Math.addExact(currentGold, currentGround.item().gold());

        try (PreparedStatement updateGameCharacter =
            connection.prepareStatement("UPDATE game_character SET gold=? WHERE id=?")) {
          updateGameCharacter.setLong(1, identifier);
          updateGameCharacter.setLong(2, claimId);
          if (updateGameCharacter.executeUpdate() != 1) {
            throw new IllegalArgumentException("Missing pickup owner");
          }
        }
      } else {
        try {
          entries =
              RewardInventory.give(
                  connection, claimId, currentGround.item().id(), currentGround.item().count());
        } catch (RewardInventory.Full full) {
          statement.execute("ROLLBACK");
          return new MonsterLootDao.Claim(
              3, false, currentGround, List.of(), currentGold, currentGold);
        }

        applyGroundItemMetadata(connection, claimId, currentGround, entries);
      }

      markGroundItemPicked(connection, currentGround, entries);

      java.util.Set<String> changedQuests = java.util.Set.of();
      if (!entries.isEmpty()) {
        changedQuests = QuestRuntimeDao.refreshInventoryItem(connection, claimId, currentGround.item().id());
      }

      statement.execute("COMMIT");
      return new MonsterLootDao.Claim(
          0, false, currentGround, List.copyOf(entries), currentGold, identifier, changedQuests);
    }

    statement.execute("COMMIT");
    return new MonsterLootDao.Claim(2, false, null, List.of(), currentGold, currentGold);
  }

  static void applyGroundItemMetadata(
      Connection connection, long claimId, MonsterLootDao.Ground currentGround, List entries)
      throws Exception {
    for (FeatureDb.InventoryChange inventoryChange :
        (java.lang.Iterable<FeatureDb.InventoryChange>) (java.lang.Iterable<?>) (entries)) {
      if (!currentGround.item().grade().isBlank()) {
        try (PreparedStatement updateCharacterInventory =
            connection.prepareStatement(
                "UPDATE character_inventory SET grade=?,enhance_level=? WHERE character_id=? AND id=?")) {
          updateCharacterInventory.setString(1, currentGround.item().grade());
          updateCharacterInventory.setInt(2, currentGround.item().enhanceLevel());
          updateCharacterInventory.setLong(3, claimId);
          updateCharacterInventory.setLong(4, inventoryChange.item().id());
          updateCharacterInventory.executeUpdate();
        }
      }

      for (Entry entry : currentGround.item().status().entrySet()) {
        try (PreparedStatement insertEquipmentInstanceStatus =
            connection.prepareStatement(
                ("INSERT OR REPLACE INTO equipment_instance_status(instance_id,kind,statu"
                    + "s_key,value,source) VALUES(?,'STATUS',?,?,'monster-loot')"))) {
          insertEquipmentInstanceStatus.setLong(1, inventoryChange.item().id());
          insertEquipmentInstanceStatus.setString(2, (String) entry.getKey());
          insertEquipmentInstanceStatus.setDouble(3, (Double) entry.getValue());
          insertEquipmentInstanceStatus.executeUpdate();
        }
      }
    }
  }

  static void markGroundItemPicked(
      Connection connection, MonsterLootDao.Ground currentGround, List entries) throws Exception {
    try (PreparedStatement updateMonsterGroundLoot =
        connection.prepareStatement(
            "UPDATE monster_ground_loot SET state='PICKED',inventory_id=? WHERE id=? AND state='GROUND'")) {
      if (entries.isEmpty()) {
        updateMonsterGroundLoot.setNull(1, 4);
      } else {
        updateMonsterGroundLoot.setLong(
            1, ((FeatureDb.InventoryChange) entries.getFirst()).item().id());
      }

      updateMonsterGroundLoot.setLong(2, currentGround.id());
      if (updateMonsterGroundLoot.executeUpdate() != 1) {
        throw new IllegalStateException("Concurrent ground transfer");
      }
    }
  }
}

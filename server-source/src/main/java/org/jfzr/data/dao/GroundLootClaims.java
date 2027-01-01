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
  static final String PICKUP_RADIUS_PROPERTY = "jfzr.loot.pickupRadius";
  static final String PICKUP_VERTICAL_PROPERTY = "jfzr.loot.pickupVerticalTolerance";
  static final float DEFAULT_PICKUP_RADIUS = 450.0f;
  static final float DEFAULT_PICKUP_VERTICAL_TOLERANCE = 300.0f;

  static MonsterLootDao.Claim claim(MonsterLootDao owner,
      long character, String run, String sector, int serial) {
    return executeClaim(owner, character, run, sector, serial, null);
  }

  static MonsterLootDao.Claim claim(MonsterLootDao owner,
      long character, String run, String sector, int serial,
      float playerX, float playerY, float playerZ) {
    if (!Float.isFinite(playerX) || !Float.isFinite(playerY) || !Float.isFinite(playerZ)) {
      return new MonsterLootDao.Claim(2, false, null, List.of(), 0L, 0L);
    }
    return executeClaim(
        owner, character, run, sector, serial, new float[] {playerX, playerY, playerZ});
  }

  private static MonsterLootDao.Claim executeClaim(MonsterLootDao owner,
      long character, String run, String sector, int serial, float[] playerPos) {
    if (serial <= MonsterLootDao.SERIAL_BASE) {
      return new MonsterLootDao.Claim(2, false, null, List.of(), 0L, 0L);
    }
    try (var connection = owner.db.open(); var tx = WriteTxn.withFiveSecondWait(connection)) {
      MonsterLootDao.Claim claim =
          settleGroundClaim(connection, tx, character, run, sector, serial, playerPos);
      if (claim.result() == 0 && !claim.replay()) {
        long goldDelta = claim.afterGold() - claim.beforeGold();
        if (goldDelta != 0L) {
          org.jfzr.economy.EconomyTransaction.recordPostCommitCurrencyChange(
              owner.db,
              character,
              org.jfzr.fairplay.EconomyAndProtocolValidator.Source.LOOT,
              claim.beforeGold(),
              goldDelta,
              claim.afterGold());
        }
      }
      return claim;
    } catch (Exception failure) {
      throw new IllegalStateException("Claim monster ground loot failed", failure);
    }
  }

  private static MonsterLootDao.Claim settleGroundClaim(Connection connection, WriteTxn tx,
      long owner, String run, String sector, int serial, float[] playerPos) throws Exception {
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
    if (playerPos != null && !withinPickupRange(playerPos, ground)) {
      tx.commit();
      return new MonsterLootDao.Claim(2, false, ground, List.of(), gold, gold);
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
        entries = grantGroundItem(connection, owner, ground);
      } catch (RewardInventory.Full full) {
        return new MonsterLootDao.Claim(3, false, ground, List.of(), gold, gold);
      }
    }

    markGroundItemPicked(connection, ground, entries);
    Set<String> quests = entries.isEmpty() ? Set.of()
        : QuestRuntimeDao.refreshInventoryItem(connection, owner, ground.item().id());
    tx.commit();
    return new MonsterLootDao.Claim(0, false, ground, List.copyOf(entries), gold, afterGold, quests);
  }

  private static boolean withinPickupRange(float[] playerPos, MonsterLootDao.Ground ground) {
    if (!Float.isFinite(ground.x()) || !Float.isFinite(ground.y()) || !Float.isFinite(ground.z())) {
      return false;
    }
    double dx = (double) playerPos[0] - ground.x();
    double dy = Math.abs((double) playerPos[1] - ground.y());
    double dz = (double) playerPos[2] - ground.z();
    double maxHorizontal = configuredLimit(PICKUP_RADIUS_PROPERTY, DEFAULT_PICKUP_RADIUS);
    double maxVertical = configuredLimit(PICKUP_VERTICAL_PROPERTY, DEFAULT_PICKUP_VERTICAL_TOLERANCE);
    double horizontalSq = dx * dx + dz * dz;
    return Double.isFinite(horizontalSq) && Double.isFinite(dy)
        && horizontalSq <= maxHorizontal * maxHorizontal
        && dy <= maxVertical;
  }

  private static double configuredLimit(String property, float fallback) {
    String raw = System.getProperty(property);
    if (raw == null || raw.isBlank()) {
      return fallback;
    }
    try {
      double parsed = Double.parseDouble(raw.trim());
      return Double.isFinite(parsed) && parsed > 0.0 ? parsed : fallback;
    } catch (NumberFormatException invalid) {
      return fallback;
    }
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

  private static List<FeatureDb.InventoryChange> grantGroundItem(
      Connection connection, long owner, MonsterLootDao.Ground ground) throws Exception {
    var item = ground.item();
    var outcome = RewardInventory.giveWithOutcome(
        connection,
        owner,
        item.id(),
        item.count(),
        item.grade(),
        item.enhanceLevel(),
        item.status().isEmpty());
    if (!outcome.created().isEmpty()) {
      applyGroundItemMetadata(connection, owner, ground, outcome.created());
    }
    return outcome.all();
  }

  private static void applyGroundItemMetadata(Connection db, long owner, MonsterLootDao.Ground ground,
      List<FeatureDb.InventoryChange> created) throws SQLException {
    if (created.isEmpty()) {
      return;
    }
    var item = ground.item();
    if (item.grade() != null && !item.grade().isBlank()) {
      applyGrade(db, owner, item, created);
    } else if (item.enhanceLevel() != 0) {
      applyEnhanceLevel(db, owner, item.enhanceLevel(), created);
    }
    if (!item.status().isEmpty()) {
      applyStatus(db, owner, item, created);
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

  private static void applyEnhanceLevel(Connection db, long owner, int enhanceLevel,
      List<FeatureDb.InventoryChange> entries) throws SQLException {
    try (var update = db.prepareStatement(
        "UPDATE character_inventory SET enhance_level=? WHERE character_id=? AND id=?")) {
      update.setInt(1, enhanceLevel);
      update.setLong(2, owner);
      for (var change : entries) {
        update.setLong(3, change.item().id());
        if (update.executeUpdate() != 1) {
          throw new SQLException("Ground item enhance level was not persisted");
        }
      }
    }
  }

  private static void applyStatus(Connection db, long owner, MonsterLootDao.Item item,
      List<FeatureDb.InventoryChange> entries) throws SQLException {
    boolean hasIdentifySource = false;
    try (var insert = db.prepareStatement(
        "INSERT OR REPLACE INTO equipment_instance_status(instance_id,kind,status_key,value,source)"
            + " VALUES(?,'STATUS',?,?,?)")) {
      for (var change : entries) {
        hasIdentifySource |= insertGroundStatus(insert, change.item().id(), item);
      }
    }
    if (hasIdentifySource) {
      markIdentifiedOptionChoice(db, owner, entries);
    }
  }

  private static boolean insertGroundStatus(java.sql.PreparedStatement insert, long instance,
      MonsterLootDao.Item item) throws SQLException {
    boolean hasIdentifySource = false;
    insert.setLong(1, instance);
    for (var field : item.status().entrySet()) {
      String source = item.statusSource(field.getKey());
      insert.setString(2, field.getKey());
      insert.setDouble(3, field.getValue());
      insert.setString(4, source);
      if (insert.executeUpdate() != 1) {
        throw new SQLException("Ground item status was not persisted");
      }
      if (MonsterLootEquipment.IDENTIFY_STATUS_SOURCE.equals(source)) {
        hasIdentifySource = true;
      }
    }
    return hasIdentifySource;
  }

  private static void markIdentifiedOptionChoice(
      Connection db, long owner, List<FeatureDb.InventoryChange> entries) throws SQLException {
    try (var update = db.prepareStatement(
        "UPDATE character_inventory SET option_choice=? WHERE character_id=? AND id=?")) {
      update.setString(1, MonsterLootEquipment.IDENTIFY_STATUS_SOURCE);
      update.setLong(2, owner);
      for (var change : entries) {
        update.setLong(3, change.item().id());
        if (update.executeUpdate() != 1) {
          throw new SQLException("Ground item identify option_choice was not persisted");
        }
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

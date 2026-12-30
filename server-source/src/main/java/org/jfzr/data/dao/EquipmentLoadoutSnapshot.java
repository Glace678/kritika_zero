// 【模块职责】在原有同步入口装配并缓存角色自己的完整装备视图。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.jfzr.protocol.ItemHash;

final class EquipmentLoadoutSnapshot {
  static EquipmentSnapshot snapshot(EquipmentDao owner, long snapshotId) {
    try {
      EquipmentSnapshot equipmentSnapshot;
      var stamp = org.jfzr.feature.SoloGuildProgress.catalog(owner.db) == null
          ? null
          : org.jfzr.feature.Phase3Gear.revision(owner.db, snapshotId);
      var cached = owner.snapshots.get(snapshotId);
      if (stamp != null && cached != null && cached.revision() == stamp.sequence()) {
        return cached.snapshot();
      }

      try (Connection connection = owner.db.open()) {
        normalizeIfNeeded(owner, connection, snapshotId);
        // This is a read-only WAL snapshot. No mutation follows setAutoCommit(false).
        connection.setAutoCommit(false);
        if (!EquipmentDefinitionStatus.hasTable(connection, "ItemInfo")) {
          return snapshotWithoutDefinitions(owner, connection, snapshotId);
        }

        EquipmentSnapshot emptySnapshot = snapshotWithoutEquipment(owner, connection, snapshotId);
        if (emptySnapshot != null) {
          return emptySnapshot;
        }

        ArrayList currentEntries = new ArrayList();
        Map lookup = EquipmentSlots.readSlotIndices(connection);
        StringBuilder textBuilder = new StringBuilder().append(snapshotId);

        readEquippedSnapshotRows(owner, connection, snapshotId, currentEntries, textBuilder);
        connection.commit();
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(
            textBuilder.toString().getBytes(StandardCharsets.UTF_8));
        equipmentSnapshot = new EquipmentSnapshot(
            snapshotId, currentEntries, HexFormat.of().formatHex(digest), lookup);
      }

      if (stamp != null && stamp.equals(org.jfzr.feature.Phase3Gear.revision(owner.db, snapshotId))) {
        owner.snapshots.put(
            snapshotId, new EquipmentDao.CachedGear(stamp.sequence(), equipmentSnapshot));
        if (owner.snapshots.size() > 256) {
          owner.snapshots.remove(owner.snapshots.keySet().iterator().next());
        }
      }
      return equipmentSnapshot;
    } catch (Exception failure) {
      throw new IllegalStateException("Read equipment snapshot failed: " + snapshotId, failure);
    }
  }

  static void normalizeIfNeeded(EquipmentDao owner, Connection connection, long who)
      throws Exception {
    // The shared case (a previously prepared character) never reserves a writer.
    // 跨边界协同项：若同一角色同时存在待归一化的普通装备槽位（命中下方第一段 EXISTS），
    // 将进入 EquipmentInstances.prepareInstances() -> EquipmentInstances.clearStaleEquipped()
    // （server-source/src/main/java/org/jfzr/data/dao/EquipmentInstances.java:L73-L102），
    // 后者位于本次独占边界之外且尚缺 p8_imprinting_slot 过滤条件，需另行协同审批排期补齐。
    String p3WornFilter = EquipmentDefinitionStatus.hasTable(connection, "p3_worn")
        ? " AND NOT EXISTS(SELECT 1 FROM p3_worn f WHERE f.character_id=i.character_id AND"
            + " f.instance=i.id)"
        : "";
    String imprintingFilter = EquipmentDefinitionStatus.hasTable(connection, "p8_imprinting_slot")
        ? " AND NOT EXISTS(SELECT 1 FROM p8_imprinting_slot p WHERE p.character_id=i.character_id"
            + " AND p.instance_id=i.id)"
        : "";
    String sql =
        "SELECT EXISTS(SELECT 1 FROM character_equipment e LEFT JOIN character_inventory i ON"
        + " i.id=e.instance_id AND i.character_id=e.character_id WHERE e.character_id=? AND"
        + " (i.id IS NULL OR i.equipped=0 OR i.item_row_id<>e.equip_id OR (i.item_serial=0 AND"
        + " i.item_serial_hi=0))) OR EXISTS(SELECT 1 FROM character_inventory i WHERE"
        + " i.character_id=? AND i.equipped<>0 AND NOT EXISTS(SELECT 1 FROM character_equipment"
        + " e WHERE e.character_id=i.character_id AND e.instance_id=i.id)"
        + p3WornFilter
        + imprintingFilter
        + ")";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setLong(1, who);
      statement.setLong(2, who);
      try (ResultSet rows = statement.executeQuery()) {
        if (rows.next() && rows.getInt(1) == 0) {
          return;
        }
      }
    }
    try (org.jfzr.feature.WriteTxn tx = new org.jfzr.feature.WriteTxn(connection)) {
      if (EquipmentDefinitionStatus.hasTable(connection, "ItemInfo")) {
        EquipmentInstances.prepareInstances(owner, connection, who);
      } else {
        EquipmentInstances.clearStaleEquipped(connection, who);
      }

      tx.commit();
    }
  }

  static void readEquippedSnapshotRows(EquipmentDao owner, Connection connection, long snapshotId,
      List<EquipmentSnapshot.Item> currentEntries, StringBuilder textBuilder) throws Exception {
    try (PreparedStatement statement = connection.prepareStatement(
             "SELECT e.slot,e.equip_id,e.instance_id,d.item_def_id,d.item_level,d.grade AS"
             + " definition_grade,d.attack_power,w.panel_attack_power,COALESCE(i.src_file,d.src_file)"
             + (" AS src_file,i.EquipInfo_Status_key,i.EquipInfo_Status_value,i.EquipInf"
                 + "o_BaseStatusId,i.EquipInfo_MaxDurability,v.item_serial,v.item_serial_hi"
                 + ",v.grade,v.durability,v.stack_count,v.enhance_level")
             + " FROM character_equipment e JOIN item_detail d ON d.equip_id=e.equip_id LEFT"
             + " JOIN weapon_display_config w ON w.equip_id=e.equip_id JOIN ItemInfo i ON"
             + " i.row_id=(SELECT MIN(j.row_id) FROM ItemInfo j WHERE j.Id=d.item_def_id)"
             + " JOIN character_inventory v ON v.id=e.instance_id WHERE e.character_id=?"
             + " ORDER BY e.slot")) {
      statement.setLong(1, snapshotId);

      try (ResultSet localRows = statement.executeQuery()) {
        while (localRows.next()) {
          recordEquippedSnapshotRow(owner, connection, localRows, currentEntries, textBuilder);
        }
      }
    }
  }

  static void recordEquippedSnapshotRow(EquipmentDao owner, Connection connection,
      ResultSet localRows, List<EquipmentSnapshot.Item> currentEntries, StringBuilder textBuilder)
      throws Exception {
    String currentItemDefId = localRows.getString("item_def_id");
    EquipmentDao.DefinitionStatus definitionStatus = EquipmentDefinitionStatus.readXmlStatus(
        owner, localRows.getString("src_file"), currentItemDefId);
    TreeMap sortedLookup = new TreeMap<>(definitionStatus.values());
    EquipmentDefinitionStatus.mergePairs(sortedLookup, localRows.getString("EquipInfo_Status_key"),
        localRows.getString("EquipInfo_Status_value"));
    if (localRows.getObject("attack_power") instanceof Number number) {
      sortedLookup.put("AttackPower", number.floatValue());
    }

    int currentItemLevel = Math.max(1, localRows.getInt("item_level"));
    EquipmentDefinitionStatus.scaleStatus(connection, currentItemLevel, sortedLookup);
    TreeMap currentSortedLookup = new TreeMap<>(
        EquipmentDefinitionStatus.readBaseStatus(owner, localRows.getString("EquipInfo_BaseStatusId"))
            .values());
    TreeMap localSortedLookup = new TreeMap();
    long instanceId = localRows.getLong("instance_id");
    EquipmentDefinitionStatus.readInstanceStatus(
        connection, instanceId, sortedLookup, currentSortedLookup, localSortedLookup);
    long itemSerialHi =
        localRows.getLong("item_serial_hi") << 32 | localRows.getLong("item_serial") & 4294967295L;
    String currentGrade = localRows.getString("grade");
    EquipmentSnapshot.Item currentItem = new EquipmentSnapshot.Item(localRows.getString("slot"),
        localRows.getLong("equip_id"), instanceId, currentItemDefId,
        localRows.getObject("panel_attack_power") == null ? null
                                                          : localRows.getDouble("panel_attack_power"),
        ItemHash.of(currentItemDefId), itemSerialHi, currentItemLevel,
        currentGrade == null ? localRows.getString("definition_grade") : currentGrade,
        localRows.getFloat("durability"), localRows.getInt("stack_count"), sortedLookup,
        currentSortedLookup,
        EquipmentDefinitionStatus.parseFloat(
            localRows.getString("EquipInfo_MaxDurability"), localRows.getFloat("durability")),
        localRows.getInt("enhance_level"), localSortedLookup);
    currentEntries.add(currentItem);
    textBuilder.append('|').append(currentItem).append('|').append(definitionStatus.stamp());
  }

  static EquipmentSnapshot snapshotWithoutDefinitions(
      EquipmentDao owner, Connection connection, long snapshotId) throws Exception {
    try (PreparedStatement findCharacterEquipment = connection.prepareStatement(
             "SELECT 1 FROM character_equipment WHERE character_id=? LIMIT 1")) {
      findCharacterEquipment.setLong(1, snapshotId);

      try (ResultSet rows = findCharacterEquipment.executeQuery()) {
        if (rows.next()) {
          throw new IllegalStateException("Equipped items require imported ItemInfo definitions");
        }
      }
    }

    connection.commit();
    return new EquipmentSnapshot(
        snapshotId, List.of(), "empty:" + snapshotId, EquipmentSlots.readSlotIndices(connection));
  }

  static EquipmentSnapshot snapshotWithoutEquipment(
      EquipmentDao owner, Connection connection, long snapshotId) throws Exception {
    try (PreparedStatement currentFindCharacterEquipment = connection.prepareStatement(
             "SELECT 1 FROM character_equipment WHERE character_id=? LIMIT 1")) {
      currentFindCharacterEquipment.setLong(1, snapshotId);

      try (ResultSet currentRows = currentFindCharacterEquipment.executeQuery()) {
        if (!currentRows.next()) {
          connection.commit();
          return new EquipmentSnapshot(snapshotId, List.of(), "empty:" + snapshotId,
              EquipmentSlots.readSlotIndices(connection));
        }
      }
    }
    return null;
  }
}

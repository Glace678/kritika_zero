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
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jfzr.economy.TradeModels;
import org.jfzr.protocol.ItemHash;

final class EquipmentLoadoutSnapshot {
  private static final Pattern LEVEL_RANGE = Pattern.compile("\\(\\s*(\\d+)\\s*,\\s*(\\d+)\\s*\\)");
  private static final Pattern PLAIN_LEVEL = Pattern.compile("\\d+");

  private record SnapshotSchema(
      boolean hasExpire,
      boolean hasSlotMap,
      boolean hasEquipUnlock,
      boolean hasCharClass,
      boolean hasEquipCategory,
      boolean hasLimitLevel) {}

  static EquipmentSnapshot snapshot(EquipmentDao owner, long snapshotId) {
    try {
      EquipmentSnapshot equipmentSnapshot;
      long nowMs = System.currentTimeMillis();
      var stamp = org.jfzr.feature.SoloGuildProgress.catalog(owner.db) == null
          ? null
          : org.jfzr.feature.Phase3Gear.revision(owner.db, snapshotId);
      var cached = owner.snapshots.get(snapshotId);
      if (stamp != null && cached != null
          && cached.revision() == stamp.sequence()
          && nowMs < cached.nextExpireEpochMs()) {
        return cached.snapshot();
      }

      long nextExpireEpochMs;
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

        nextExpireEpochMs =
            readEquippedSnapshotRows(owner, connection, snapshotId, currentEntries, textBuilder);
        connection.commit();
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(
            textBuilder.toString().getBytes(StandardCharsets.UTF_8));
        equipmentSnapshot = new EquipmentSnapshot(
            snapshotId, currentEntries, HexFormat.of().formatHex(digest), lookup);
      }

      if (stamp != null && stamp.equals(org.jfzr.feature.Phase3Gear.revision(owner.db, snapshotId))) {
        owner.snapshots.put(
            snapshotId,
            new EquipmentDao.CachedGear(stamp.sequence(), equipmentSnapshot, nextExpireEpochMs));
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
    String sql =
        "SELECT EXISTS(SELECT 1 FROM character_equipment e LEFT JOIN character_inventory i ON"
        + " i.id=e.instance_id AND i.character_id=e.character_id WHERE e.character_id=? AND"
        + " (i.id IS NULL OR i.equipped=0 OR i.item_row_id<>e.equip_id OR (i.item_serial=0 AND"
        + " i.item_serial_hi=0))) OR EXISTS(SELECT 1 FROM character_inventory i WHERE"
        + " i.character_id=? AND i.equipped<>0 AND NOT EXISTS(SELECT 1 FROM character_equipment"
        + " e WHERE e.character_id=i.character_id AND e.instance_id=i.id)"
        + (EquipmentDefinitionStatus.hasTable(connection, "p3_worn")
                ? " AND NOT EXISTS(SELECT 1 FROM p3_worn f WHERE f.character_id=i.character_id AND"
                    + " f.instance=i.id)"
                : "")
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

  static long readEquippedSnapshotRows(EquipmentDao owner, Connection connection, long snapshotId,
      List<EquipmentSnapshot.Item> currentEntries, StringBuilder textBuilder) throws Exception {
    SnapshotSchema schema = detectSchema(connection);
    Set<Long> seenInstanceIds = new HashSet<>();
    Set<Long> seenSerials = new HashSet<>();
    long nextExpireEpochMs = Long.MAX_VALUE;
    try (PreparedStatement statement = connection.prepareStatement(buildSnapshotSql(schema))) {
      statement.setLong(1, snapshotId);
      try (ResultSet localRows = statement.executeQuery()) {
        while (localRows.next()) {
          if (!isRowAdmissible(schema, localRows, snapshotId)) {
            continue;
          }
          long instanceId = localRows.getLong("instance_id");
          long itemSerial =
              (localRows.getLong("item_serial_hi") << 32)
                  | (localRows.getLong("item_serial") & 4294967295L);
          if (isDuplicateInstance(
              snapshotId, localRows.getString("slot"), instanceId, itemSerial,
              seenInstanceIds, seenSerials)) {
            continue;
          }
          recordEquippedSnapshotRow(owner, connection, localRows, currentEntries, textBuilder);
          nextExpireEpochMs = minExpireEpochMs(nextExpireEpochMs, localRows, schema.hasExpire());
        }
      }
    }
    return nextExpireEpochMs;
  }

  private static SnapshotSchema detectSchema(Connection connection) throws Exception {
    boolean hasExpire = TradeModels.columnExists(connection, "character_inventory", "expire_time");
    boolean hasSlotMap = EquipmentDefinitionStatus.hasTable(connection, "equipment_slot_map");
    boolean hasEquipUnlock =
        EquipmentDefinitionStatus.hasTable(connection, "character_quest_equip_unlock");
    boolean hasCharClass =
        EquipmentDefinitionStatus.hasTable(connection, "game_character")
            && EquipmentDefinitionStatus.hasTable(connection, "ClassInfo")
            && TradeModels.columnExists(connection, "game_character", "class_id")
            && TradeModels.columnExists(connection, "game_character", "level")
            && TradeModels.columnExists(connection, "ClassInfo", "ClassType")
            && TradeModels.columnExists(connection, "ClassInfo", "EquipCategories");
    boolean hasEquipCategory =
        TradeModels.columnExists(connection, "ItemInfo", "EquipInfo_EquipCategory");
    boolean hasLimitLevel =
        TradeModels.columnExists(connection, "ItemInfo", "EquipInfo_LimitLevel");
    return new SnapshotSchema(
        hasExpire, hasSlotMap, hasEquipUnlock, hasCharClass, hasEquipCategory, hasLimitLevel);
  }

  private static String buildSnapshotSql(SnapshotSchema schema) {
    StringBuilder sql = new StringBuilder();
    sql.append(
        "SELECT e.slot,e.equip_id,e.instance_id,d.item_def_id,d.item_level,d.grade AS"
            + " definition_grade,d.attack_power,w.panel_attack_power,COALESCE(i.src_file,d.src_file)"
            + " AS src_file,i.EquipInfo_Status_key,i.EquipInfo_Status_value,i.EquipInfo_BaseStatusId,"
            + "i.EquipInfo_MaxDurability,v.item_serial,v.item_serial_hi,v.grade,v.durability,"
            + "v.stack_count,v.enhance_level");
    sql.append(
        schema.hasExpire()
            ? ",CASE WHEN coalesce(v.expire_time,'')='' THEN NULL ELSE"
                + " CAST((julianday(v.expire_time)-2440587.5)*86400000.0 AS INTEGER) END AS expire_epoch_ms"
            : ",NULL AS expire_epoch_ms");
    sql.append(schema.hasEquipCategory() ? ",i.EquipInfo_EquipCategory AS equip_category" : ",NULL AS equip_category");
    sql.append(schema.hasLimitLevel() ? ",i.EquipInfo_LimitLevel AS limit_level" : ",NULL AS limit_level");
    sql.append(schema.hasCharClass() ? ",ch.level AS ch_level,ci.EquipCategories AS allowed_categories" : ",NULL AS ch_level,NULL AS allowed_categories");
    sql.append(
        " FROM character_equipment e JOIN item_detail d ON d.equip_id=e.equip_id LEFT JOIN"
            + " weapon_display_config w ON w.equip_id=e.equip_id JOIN ItemInfo i ON"
            + " i.row_id=(SELECT MIN(j.row_id) FROM ItemInfo j WHERE j.Id=d.item_def_id)"
            + " JOIN character_inventory v ON v.id=e.instance_id"
            + " AND v.character_id=e.character_id AND v.equipped=1");
    if (schema.hasSlotMap()) {
      sql.append(" JOIN equipment_slot_map m ON m.slot=e.slot AND m.enabled=1");
    }
    if (schema.hasCharClass()) {
      sql.append(
          " LEFT JOIN game_character ch ON ch.id=e.character_id"
              + " LEFT JOIN ClassInfo ci ON CAST(ci.ClassType AS INTEGER)=ch.class_id");
    }
    sql.append(" WHERE e.character_id=?");
    if (schema.hasExpire()) {
      sql.append(" AND (coalesce(v.expire_time,'')='' OR julianday(v.expire_time)>julianday('now'))");
    }
    if (schema.hasSlotMap() && schema.hasEquipUnlock()) {
      sql.append(
          " AND (coalesce(m.required_unlock,'')='' OR EXISTS(SELECT 1 FROM"
              + " character_quest_equip_unlock u WHERE u.character_id=e.character_id"
              + " AND u.equip_part=m.required_unlock))");
    }
    sql.append(" ORDER BY e.slot");
    return sql.toString();
  }

  private static boolean isRowAdmissible(SnapshotSchema schema, ResultSet rows, long characterId)
      throws Exception {
    if (!schema.hasCharClass()) {
      return true;
    }
    Object levelObj = rows.getObject("ch_level");
    if (levelObj == null) {
      return true;
    }
    String category = rows.getString("equip_category");
    String allowed = rows.getString("allowed_categories");
    if (!categoryAllowed(category, allowed)) {
      EquipmentDao.log.warn(
          "Skipping incompatible equipment category {} on character {} slot {}",
          category, characterId, rows.getString("slot"));
      return false;
    }
    int characterLevel = ((Number) levelObj).intValue();
    String limitLevel = rows.getString("limit_level");
    if (!levelAllowed(limitLevel, characterLevel)) {
      EquipmentDao.log.warn(
          "Skipping equipment exceeding level limit {} for character {} (level {}) slot {}",
          limitLevel, characterId, characterLevel, rows.getString("slot"));
      return false;
    }
    return true;
  }

  private static boolean categoryAllowed(String category, String allowed) {
    if (category == null || category.isBlank()) {
      return true;
    }
    if (allowed == null || allowed.isBlank()) {
      return false;
    }
    return Arrays.asList(allowed.split("\\|")).contains(category);
  }

  private static boolean levelAllowed(String limitLevel, int characterLevel) {
    if (limitLevel == null || limitLevel.isBlank()) {
      return true;
    }
    String trimmed = limitLevel.trim();
    Matcher range = LEVEL_RANGE.matcher(trimmed);
    if (range.matches()) {
      int min = Integer.parseInt(range.group(1));
      int max = Integer.parseInt(range.group(2));
      return characterLevel >= min && characterLevel <= max;
    }
    if (PLAIN_LEVEL.matcher(trimmed).matches()) {
      return characterLevel >= Integer.parseInt(trimmed);
    }
    return false;
  }

  private static boolean isDuplicateInstance(
      long characterId,
      String slot,
      long instanceId,
      long itemSerial,
      Set<Long> seenInstanceIds,
      Set<Long> seenSerials) {
    if (!seenInstanceIds.add(instanceId)) {
      EquipmentDao.log.warn(
          "Skipping duplicate equipped instance_id={} on character {} slot {}",
          instanceId, characterId, slot);
      return true;
    }
    if (itemSerial != 0L && !seenSerials.add(itemSerial)) {
      EquipmentDao.log.warn(
          "Skipping duplicate equipped itemSerial={} (instance_id={}) on character {} slot {}",
          itemSerial, instanceId, characterId, slot);
      return true;
    }
    return false;
  }

  private static long minExpireEpochMs(long currentMin, ResultSet rows, boolean hasExpire)
      throws Exception {
    if (!hasExpire) {
      return currentMin;
    }
    long epochMs = rows.getLong("expire_epoch_ms");
    return rows.wasNull() ? currentMin : Math.min(currentMin, epochMs);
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

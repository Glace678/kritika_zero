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
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.WeakHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels;
import org.jfzr.protocol.ItemHash;

final class EquipmentLoadoutSnapshot {
  private static final Pattern LEVEL_RANGE = Pattern.compile("\\(\\s*(\\d+)\\s*,\\s*(\\d+)\\s*\\)");
  private static final Pattern LEVEL_MIN = Pattern.compile("\\d+");
  private static final Map<EquipmentDao, Map<Long, String>> CONTEXT_FINGERPRINTS =
      Collections.synchronizedMap(new WeakHashMap<>());

  private record CharacterClassInfo(int level, Set<String> allowedCategories) {}

  static EquipmentSnapshot snapshot(EquipmentDao owner, long snapshotId) {
    try {
      EquipmentSnapshot equipmentSnapshot;
      long nextExpireEpochMs = Long.MAX_VALUE;
      var stamp = org.jfzr.feature.SoloGuildProgress.catalog(owner.db) == null
          ? null
          : org.jfzr.feature.Phase3Gear.revision(owner.db, snapshotId);
      var cached = owner.snapshots.get(snapshotId);
      var fingerprints = CONTEXT_FINGERPRINTS.computeIfAbsent(owner, ignored -> new HashMap<>());
      String currentFingerprint = stamp == null ? null : readContextFingerprint(owner.db, snapshotId);
      if (stamp != null
          && cached != null
          && cached.revision() == stamp.sequence()
          && System.currentTimeMillis() < cached.nextExpireEpochMs()
          && Objects.equals(fingerprints.get(snapshotId), currentFingerprint)) {
        return cached.snapshot();
      }

      String rebuiltFingerprint = null;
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

        rebuiltFingerprint = stamp == null ? null : readContextFingerprint(connection, snapshotId);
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

      storeCachedSnapshot(
          owner, fingerprints, snapshotId, stamp, equipmentSnapshot, nextExpireEpochMs, rebuiltFingerprint);
      return equipmentSnapshot;
    } catch (Exception failure) {
      throw new IllegalStateException("Read equipment snapshot failed: " + snapshotId, failure);
    }
  }

  private static void storeCachedSnapshot(
      EquipmentDao owner,
      Map<Long, String> fingerprints,
      long snapshotId,
      org.jfzr.feature.Phase3Gear.Revision stamp,
      EquipmentSnapshot equipmentSnapshot,
      long nextExpireEpochMs,
      String fingerprint) throws Exception {
    if (stamp == null || !stamp.equals(org.jfzr.feature.Phase3Gear.revision(owner.db, snapshotId))) {
      return;
    }
    owner.snapshots.put(
        snapshotId,
        new EquipmentDao.CachedGear(stamp.sequence(), equipmentSnapshot, nextExpireEpochMs));
    fingerprints.put(snapshotId, fingerprint);
    if (owner.snapshots.size() > 256) {
      Long evicted = owner.snapshots.keySet().iterator().next();
      owner.snapshots.remove(evicted);
      fingerprints.remove(evicted);
    }
  }

  private static String readContextFingerprint(Database db, long characterId) throws Exception {
    try (Connection connection = db.open()) {
      return readContextFingerprint(connection, characterId);
    }
  }

  private static String readContextFingerprint(Connection connection, long characterId)
      throws Exception {
    boolean hasChar = EquipmentDefinitionStatus.hasTable(connection, "game_character")
        && TradeModels.columnExists(connection, "game_character", "level")
        && TradeModels.columnExists(connection, "game_character", "class_id");
    boolean hasUnlock = EquipmentDefinitionStatus.hasTable(connection, "character_quest_equip_unlock")
        && TradeModels.columnExists(connection, "character_quest_equip_unlock", "equip_part");
    if (!hasChar && !hasUnlock) {
      return "none|";
    }
    String charExpr = hasChar
        ? "COALESCE((SELECT COALESCE(level,-1)||':'||COALESCE(class_id,-1)"
            + " FROM game_character WHERE id=?),'none')"
        : "'none'";
    String unlockExpr = hasUnlock
        ? "COALESCE((SELECT GROUP_CONCAT(equip_part,'|') FROM"
            + " (SELECT DISTINCT equip_part FROM character_quest_equip_unlock"
            + " WHERE character_id=? ORDER BY equip_part)),'')"
        : "''";
    try (PreparedStatement ps = connection.prepareStatement("SELECT " + charExpr + "," + unlockExpr)) {
      int idx = 1;
      if (hasChar) {
        ps.setLong(idx++, characterId);
      }
      if (hasUnlock) {
        ps.setLong(idx, characterId);
      }
      try (ResultSet rows = ps.executeQuery()) {
        if (!rows.next()) {
          return "none|";
        }
        return rows.getString(1) + "|" + rows.getString(2);
      }
    }
  }

  static void normalizeIfNeeded(EquipmentDao owner, Connection connection, long who)
      throws Exception {
    // The shared case (a previously prepared character) never reserves a writer.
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

  static long readEquippedSnapshotRows(EquipmentDao owner, Connection connection, long snapshotId,
      List<EquipmentSnapshot.Item> currentEntries, StringBuilder textBuilder) throws Exception {
    boolean hasExpireTime = TradeModels.columnExists(connection, "character_inventory", "expire_time");
    boolean hasSlotMap = EquipmentDefinitionStatus.hasTable(connection, "equipment_slot_map");
    boolean hasUnlockCheck = hasSlotMap
        && TradeModels.columnExists(connection, "equipment_slot_map", "required_unlock")
        && EquipmentDefinitionStatus.hasTable(connection, "character_quest_equip_unlock");
    boolean hasCategoryCol =
        TradeModels.columnExists(connection, "ItemInfo", "EquipInfo_EquipCategory");
    boolean hasLimitLevelCol =
        TradeModels.columnExists(connection, "ItemInfo", "EquipInfo_LimitLevel");
    CharacterClassInfo classInfo = readCharacterClassInfo(connection, snapshotId);
    String sql = buildSnapshotSql(
        hasExpireTime, hasSlotMap, hasUnlockCheck, hasCategoryCol, hasLimitLevelCol);

    long nextExpireEpochMs = Long.MAX_VALUE;
    Set<Long> seenInstanceIds = new HashSet<>();
    Set<Long> seenSerials = new HashSet<>();
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setLong(1, snapshotId);
      try (ResultSet localRows = statement.executeQuery()) {
        while (localRows.next()) {
          long rowExpiry = acceptSnapshotRow(owner, connection, snapshotId, localRows, classInfo,
              hasExpireTime, seenInstanceIds, seenSerials, currentEntries, textBuilder);
          if (rowExpiry < nextExpireEpochMs) {
            nextExpireEpochMs = rowExpiry;
          }
        }
      }
    }
    return nextExpireEpochMs;
  }

  private static long acceptSnapshotRow(EquipmentDao owner, Connection connection, long snapshotId,
      ResultSet localRows, CharacterClassInfo classInfo, boolean hasExpireTime,
      Set<Long> seenInstanceIds, Set<Long> seenSerials,
      List<EquipmentSnapshot.Item> currentEntries, StringBuilder textBuilder) throws Exception {
    String slot = localRows.getString("slot");
    long instanceId = localRows.getLong("instance_id");
    if (!isCompatible(localRows, classInfo)) {
      EquipmentDao.log.warn(
          "Skipping incompatible equipped item: character={} slot={} instance={}",
          snapshotId, slot, instanceId);
      return Long.MAX_VALUE;
    }
    long itemSerial =
        localRows.getLong("item_serial_hi") << 32 | localRows.getLong("item_serial") & 4294967295L;
    if (!seenInstanceIds.add(instanceId)) {
      EquipmentDao.log.warn(
          "Skipping duplicate equipped instance_id: character={} slot={} instance={}",
          snapshotId, slot, instanceId);
      return Long.MAX_VALUE;
    }
    if (itemSerial != 0L && !seenSerials.add(itemSerial)) {
      EquipmentDao.log.warn(
          "Skipping duplicate equipped itemSerial: character={} slot={} instance={} serial={}",
          snapshotId, slot, instanceId, itemSerial);
      return Long.MAX_VALUE;
    }
    recordEquippedSnapshotRow(owner, connection, localRows, currentEntries, textBuilder);
    if (!hasExpireTime || localRows.getObject("expire_epoch_ms") == null) {
      return Long.MAX_VALUE;
    }
    return localRows.getLong("expire_epoch_ms");
  }

  private static String buildSnapshotSql(boolean hasExpireTime, boolean hasSlotMap,
      boolean hasUnlockCheck, boolean hasCategoryCol, boolean hasLimitLevelCol) {
    StringBuilder sql = new StringBuilder();
    sql.append("SELECT e.slot,e.equip_id,e.instance_id,d.item_def_id,d.item_level,d.grade AS ")
        .append("definition_grade,d.attack_power,w.panel_attack_power,")
        .append("COALESCE(i.src_file,d.src_file) AS src_file,i.EquipInfo_Status_key,")
        .append("i.EquipInfo_Status_value,i.EquipInfo_BaseStatusId,i.EquipInfo_MaxDurability,")
        .append("v.item_serial,v.item_serial_hi,v.grade,v.durability,v.stack_count,v.enhance_level");
    sql.append(hasCategoryCol
        ? ",i.EquipInfo_EquipCategory AS equip_category"
        : ",NULL AS equip_category");
    sql.append(hasLimitLevelCol
        ? ",i.EquipInfo_LimitLevel AS limit_level"
        : ",NULL AS limit_level");
    sql.append(hasExpireTime
        ? ",CASE WHEN coalesce(v.expire_time,'')='' THEN NULL ELSE CAST((julianday(v.expire_time)"
            + " - 2440587.5) * 86400000.0 AS INTEGER) END AS expire_epoch_ms"
        : ",NULL AS expire_epoch_ms");
    sql.append(" FROM character_equipment e JOIN item_detail d ON d.equip_id=e.equip_id")
        .append(" LEFT JOIN weapon_display_config w ON w.equip_id=e.equip_id")
        .append(" JOIN ItemInfo i ON i.row_id=(SELECT MIN(j.row_id) FROM ItemInfo j WHERE")
        .append(" j.Id=d.item_def_id)")
        .append(" JOIN character_inventory v ON v.id=e.instance_id AND v.character_id=e.character_id")
        .append(" AND v.equipped=1");
    if (hasSlotMap) {
      sql.append(" JOIN equipment_slot_map m ON m.slot=e.slot AND m.enabled=1");
    }
    sql.append(" WHERE e.character_id=?");
    if (hasExpireTime) {
      sql.append(" AND (coalesce(v.expire_time,'')='' OR julianday(v.expire_time)>julianday('now'))");
    }
    if (hasUnlockCheck) {
      sql.append(" AND (coalesce(m.required_unlock,'')='' OR EXISTS(SELECT 1 FROM")
          .append(" character_quest_equip_unlock u WHERE u.character_id=e.character_id")
          .append(" AND u.equip_part=m.required_unlock))");
    }
    sql.append(" ORDER BY e.slot");
    return sql.toString();
  }

  private static CharacterClassInfo readCharacterClassInfo(Connection connection, long characterId)
      throws Exception {
    if (!EquipmentDefinitionStatus.hasTable(connection, "game_character")
        || !EquipmentDefinitionStatus.hasTable(connection, "ClassInfo")) {
      return null;
    }
    if (!TradeModels.columnExists(connection, "game_character", "class_id")
        || !TradeModels.columnExists(connection, "game_character", "level")
        || !TradeModels.columnExists(connection, "ClassInfo", "ClassType")
        || !TradeModels.columnExists(connection, "ClassInfo", "EquipCategories")) {
      return null;
    }
    String sql = "SELECT ch.level,ci.EquipCategories FROM game_character ch"
        + " LEFT JOIN ClassInfo ci ON CAST(ci.ClassType AS INTEGER)=ch.class_id WHERE ch.id=?";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rows = ps.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return new CharacterClassInfo(rows.getInt(1), parseAllowedCategories(rows.getString(2)));
      }
    }
  }

  private static Set<String> parseAllowedCategories(String raw) {
    if (raw == null || raw.isBlank()) {
      return Set.of();
    }
    Set<String> allowed = new HashSet<>();
    for (String token : raw.split("\\|")) {
      String trimmed = token.trim();
      if (!trimmed.isEmpty()) {
        allowed.add(trimmed);
      }
    }
    return allowed;
  }

  private static boolean isCompatible(ResultSet rows, CharacterClassInfo classInfo)
      throws Exception {
    if (classInfo == null) {
      return true;
    }
    String category = rows.getString("equip_category");
    if (category != null && !category.isBlank()
        && !classInfo.allowedCategories().contains(category.trim())) {
      return false;
    }
    String limitLevel = rows.getString("limit_level");
    return matchesLevelLimit(limitLevel, classInfo.level());
  }

  private static boolean matchesLevelLimit(String rawLimit, int characterLevel) {
    if (rawLimit == null || rawLimit.isBlank()) {
      return true;
    }
    String trimmed = rawLimit.trim();
    Matcher range = LEVEL_RANGE.matcher(trimmed);
    if (range.matches()) {
      int min = Integer.parseInt(range.group(1));
      int max = Integer.parseInt(range.group(2));
      return characterLevel >= min && characterLevel <= max;
    }
    if (LEVEL_MIN.matcher(trimmed).matches()) {
      return characterLevel >= Integer.parseInt(trimmed);
    }
    return false;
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

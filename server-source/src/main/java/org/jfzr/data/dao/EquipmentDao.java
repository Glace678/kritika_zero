// 【模块职责】管理拥有者装备实例与状态快照，初始武器与角色模板使用相同定义。
// 【上游入口与下游输出】角色创建时校验等级、职业和主武器，再落库并准备对应实例。
// 【线程模型与不变量】一次写事务内只补空槽，不给既有装备换武器，保留原始玩家数据。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 ZenithStarterWeaponRegression 与真实选角双人协议测试。
package org.jfzr.data.dao;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamReader;
import org.jfzr.data.Database;
import org.jfzr.protocol.ItemHash;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

public final class EquipmentDao {
  private static final Logger log = LoggerFactory.getLogger(EquipmentDao.class);
  private final Database db;
  private final Path resourceDatabase;
  private final Map<String, EquipmentDao.DefinitionStatus> xmlCache = new ConcurrentHashMap<>();

  public EquipmentDao(Database inputDb) {
    this(inputDb, null);
  }

  public EquipmentDao(Database inputDb, String text) {
    this.db = inputDb;
    Path path =
        text != null && !text.isBlank()
            ? Path.of(text).toAbsolutePath().normalize()
            : inputDb.file().getParent().resolve("../../Resource").normalize();
    this.resourceDatabase = path.resolve("Common/Database");
  }

  public Long equipIdOf(long equipIdOfId, String equipIdOfKey) {
    try {
      Long identifier;
      try (Connection connection = this.db.open();
          PreparedStatement findCharacterEquipment =
              connection.prepareStatement(
                  "SELECT equip_id FROM character_equipment WHERE character_id = ? AND slot = ?"
                      + " LIMIT 1"); ) {
        findCharacterEquipment.setLong(1, equipIdOfId);
        findCharacterEquipment.setString(2, equipIdOfKey);

        try (ResultSet rows = findCharacterEquipment.executeQuery()) {
          identifier = rows.next() ? rows.getLong(1) : null;
        }
      }

      return identifier;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u8bfb character_equipment \u5931\u8d25: " + equipIdOfId + "/" + equipIdOfKey, failure);
    }
  }

  public Long mainWeaponId(long mainWeaponIdId) {
    return this.equipIdOf(mainWeaponIdId, "MAIN_WEAPON");
  }

  public List<Integer> equipIds(long equipIdsId) {
    ArrayList currentEntries = new ArrayList();

    try {
      try (Connection connection = this.db.open();
          PreparedStatement findCharacterEquipment =
              connection.prepareStatement(
                  "SELECT equip_id FROM character_equipment WHERE character_id = ? ORDER BY CASE"
                      + " slot WHEN 'MAIN_WEAPON' THEN 0 WHEN 'EVENT_WEAPON' THEN 1 ELSE 2 END,"
                      + " slot"); ) {
        findCharacterEquipment.setLong(1, equipIdsId);

        try (ResultSet rows = findCharacterEquipment.executeQuery()) {
          while (rows.next()) {
            currentEntries.add((int) rows.getLong(1));
          }
        }
      }

      return currentEntries;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u8bfb\u89d2\u8272\u88c5\u5907\u5217\u8868\u5931\u8d25: " + equipIdsId, failure);
    }
  }

  public EquipmentDao.Detail detail(long detailId) {
    try {
      EquipmentDao.Detail currentDetail;
      try (Connection connection = this.db.open();
          PreparedStatement findItemDetail =
              connection.prepareStatement(
                  "SELECT equip_id, item_def_id, name_key, name_cn, icon_path, mesh_path,"
                      + " item_level, grade, equip_category, equip_part, drop_model_category,"
                      + " attack_power, uid_lo, uid_mid, uid_hi FROM item_detail WHERE equip_id = ?"
                      + " LIMIT 1"); ) {
        findItemDetail.setLong(1, detailId);

        try (ResultSet rows = findItemDetail.executeQuery()) {
          if (!rows.next()) {
            return null;
          }

          currentDetail =
              new EquipmentDao.Detail(
                  rows.getLong(1),
                  rows.getString(2),
                  rows.getString(3),
                  rows.getString(4),
                  rows.getString(5),
                  rows.getString(6),
                  (Integer) rows.getObject(7),
                  rows.getString(8),
                  rows.getString(9),
                  rows.getString(10),
                  rows.getString(11),
                  (Double) rows.getObject(12),
                  (Integer) rows.getObject(13),
                  (Integer) rows.getObject(14),
                  (Integer) rows.getObject(15));
        }
      }

      return currentDetail;
    } catch (Exception failure) {
      throw new IllegalStateException("\u8bfb item_detail \u5931\u8d25: " + detailId, failure);
    }
  }

  public EquipmentDao.Detail mainWeaponDetail(long mainWeaponDetailId) {
    Long currentMainWeaponId = this.mainWeaponId(mainWeaponDetailId);
    return currentMainWeaponId == null ? null : this.detail(currentMainWeaponId);
  }

  public String defaultEquipment(int defaultEquipmentIndex, String defaultEquipmentKey) {
    if ("MAIN_WEAPON".equals(defaultEquipmentKey)) {
      try (Connection connection = this.db.open()) {
        StarterWeapon weapon = StarterWeapon.byType(connection, defaultEquipmentIndex);
        return weapon == null ? null : weapon.itemId();
      } catch (java.sql.SQLException failure) {
        throw new IllegalStateException("Read starting weapon failed", failure);
      }
    }
    try {
      String text;
      try (Connection connection = this.db.open();
          PreparedStatement findClassDefaultEquipment =
              connection.prepareStatement(
                  "SELECT item_id FROM class_default_equipment WHERE class_type = ? AND slot = ?"
                      + " LIMIT 1"); ) {
        findClassDefaultEquipment.setInt(1, defaultEquipmentIndex);
        findClassDefaultEquipment.setString(2, defaultEquipmentKey);

        try (ResultSet rows = findClassDefaultEquipment.executeQuery()) {
          text = rows.next() ? rows.getString(1) : null;
        }
      }

      return text;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u8bfb class_default_equipment \u5931\u8d25: "
              + defaultEquipmentIndex
              + "/"
              + defaultEquipmentKey,
          failure);
    }
  }

  public String mainWeapon(int mainWeaponIndex) {
    return this.defaultEquipment(mainWeaponIndex, "MAIN_WEAPON");
  }

  public void ensureDefaults(long ensureDefaultsId, int ensureDefaultsIndex) {
    try (Connection connection = this.db.open();
        org.jfzr.feature.WriteTxn tx = new org.jfzr.feature.WriteTxn(connection)) {

      StarterWeapon weapon = StarterWeapon.byType(connection, ensureDefaultsIndex);
      if (weapon != null) {
        String grant = "INSERT OR IGNORE INTO character_equipment(character_id,slot,equip_id,source)"
            + " SELECT id,'MAIN_WEAPON',?,'new-character' FROM game_character"
            + " WHERE id=? AND class_id=? AND level=1";
        try (var statement = connection.prepareStatement(grant)) {
          statement.setInt(1, weapon.itemRow());
          statement.setLong(2, ensureDefaultsId);
          statement.setInt(3, ensureDefaultsIndex);
          statement.executeUpdate();
        }
      }

      this.prepareInstances(connection, ensureDefaultsId);
      tx.commit();
    } catch (Exception failure) {
      throw new IllegalStateException(
          "Create default equipment failed: " + ensureDefaultsId, failure);
    }
  }

  private record CachedGear(long revision, EquipmentSnapshot snapshot) {}

  private final java.util.LinkedHashMap<Long, CachedGear> snapshots =
      new java.util.LinkedHashMap<>(32, .75f, true);

  public synchronized EquipmentSnapshot snapshot(long snapshotId) {
    try {
      EquipmentSnapshot equipmentSnapshot;
      var stamp =
          org.jfzr.feature.SoloGuildProgress.catalog(db) == null
              ? null
              : org.jfzr.feature.Phase3Gear.revision(db, snapshotId);
      var cached = snapshots.get(snapshotId);
      if (stamp != null && cached != null && cached.revision == stamp.sequence()) {
        return cached.snapshot;
      }

      try (Connection connection = this.db.open()) {
        normalizeIfNeeded(connection, snapshotId);
        // This is a read-only WAL snapshot. No mutation follows setAutoCommit(false).
        connection.setAutoCommit(false);
        if (!hasTable(connection, "ItemInfo")) {
          return snapshotWithoutDefinitions(connection, snapshotId);
        }

        EquipmentSnapshot emptySnapshot = snapshotWithoutEquipment(connection, snapshotId);
        if (emptySnapshot != null) {
          return emptySnapshot;
        }

        ArrayList currentEntries = new ArrayList();
        Map lookup = readSlotIndices(connection);
        StringBuilder textBuilder = new StringBuilder().append(snapshotId);

        readEquippedSnapshotRows(connection, snapshotId, currentEntries, textBuilder);
        connection.commit();
        byte[] digest =
            MessageDigest.getInstance("SHA-256")
                .digest(textBuilder.toString().getBytes(StandardCharsets.UTF_8));
        equipmentSnapshot =
            new EquipmentSnapshot(
                snapshotId, currentEntries, HexFormat.of().formatHex(digest), lookup);
      }

      if (stamp != null && stamp.equals(org.jfzr.feature.Phase3Gear.revision(db, snapshotId))) {
        snapshots.put(snapshotId, new CachedGear(stamp.sequence(), equipmentSnapshot));
        if (snapshots.size() > 256) {
          snapshots.remove(snapshots.keySet().iterator().next());
        }
      }
      return equipmentSnapshot;
    } catch (Exception failure) {
      throw new IllegalStateException("Read equipment snapshot failed: " + snapshotId, failure);
    }
  }

  private void normalizeIfNeeded(Connection connection, long who) throws Exception {
    // The shared case (a previously prepared character) never reserves a writer.
    String sql =
        "SELECT EXISTS(SELECT 1 FROM character_equipment e LEFT JOIN character_inventory i ON"
            + " i.id=e.instance_id AND i.character_id=e.character_id WHERE e.character_id=? AND"
            + " (i.id IS NULL OR i.equipped=0 OR i.item_row_id<>e.equip_id OR (i.item_serial=0 AND"
            + " i.item_serial_hi=0))) OR EXISTS(SELECT 1 FROM character_inventory i WHERE"
            + " i.character_id=? AND i.equipped<>0 AND NOT EXISTS(SELECT 1 FROM character_equipment"
            + " e WHERE e.character_id=i.character_id AND e.instance_id=i.id)"
            + (hasTable(connection, "p3_worn")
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
      if (hasTable(connection, "ItemInfo")) {
        prepareInstances(connection, who);
      } else {
        clearStaleEquipped(connection, who);
      }

      tx.commit();
    }
  }

  private static Map<String, Integer> readSlotIndices(Connection connection) throws Exception {
    TreeMap sortedLookup = new TreeMap();
    if (hasTable(connection, "equipment_slot_map")) {
      try (Statement statement = connection.createStatement();
          ResultSet rows =
              statement.executeQuery(
                  "SELECT slot,slot_index FROM equipment_slot_map WHERE equip_tab='BASIC' AND"
                      + " tab_index=0"); ) {
        while (rows.next()) {
          sortedLookup.put(rows.getString(1), rows.getInt(2));
        }
      }
    } else {
      sortedLookup.put("MAIN_WEAPON", 0);
    }

    return sortedLookup;
  }

  public Map<String, Float> inventoryBaseStatus(
      long inventoryBaseStatusId, long inputInventoryBaseStatusId, int inventoryBaseStatusIndex) {
    try {
      Map lookup;
      try (Connection connection = this.db.open();
          PreparedStatement findCharacterInventory =
              connection.prepareStatement(
                  "SELECT i.EquipInfo_BaseStatusId FROM character_inventory v JOIN ItemInfo i ON"
                      + " i.row_id=v.item_row_id AND i.Id=v.item_id WHERE v.character_id=? AND"
                      + " v.id=? AND v.tab=?"); ) {
        findCharacterInventory.setLong(1, inventoryBaseStatusId);
        findCharacterInventory.setLong(2, inputInventoryBaseStatusId);
        findCharacterInventory.setInt(3, inventoryBaseStatusIndex);

        try (ResultSet rows = findCharacterInventory.executeQuery()) {
          lookup =
              rows.next() ? Map.copyOf(this.readBaseStatus(rows.getString(1)).values()) : Map.of();
        }
      }

      return lookup;
    } catch (Exception failure) {
      throw new IllegalStateException("Read package item BaseStatus failed", failure);
    }
  }

  public List<EquipmentDao.IncreaseStatus> inventoryBaseStatusEntries(
      long inventoryBaseStatusEntriesId,
      long inputInventoryBaseStatusEntriesId,
      int inventoryBaseStatusEntriesIndex) {
    try (Connection connection = this.db.open();
        PreparedStatement findCharacterInventory =
            connection.prepareStatement(
                "SELECT i.EquipInfo_BaseStatusId FROM character_inventory v JOIN ItemInfo i ON"
                    + " i.row_id=v.item_row_id AND i.Id=v.item_id WHERE v.character_id=? AND"
                    + " v.id=? AND v.tab=?"); ) {
      List currentEntries;

      findCharacterInventory.setLong(1, inventoryBaseStatusEntriesId);
      findCharacterInventory.setLong(2, inputInventoryBaseStatusEntriesId);
      findCharacterInventory.setInt(3, inventoryBaseStatusEntriesIndex);

      String text;
      try (ResultSet rows = findCharacterInventory.executeQuery()) {
        if (!rows.next()) {
          return List.of();
        }

        text = rows.getString(1);
      }

      if (text != null && !text.isBlank()) {
        NodeList nodeList =
            QuestRulesDao.document(this.resourceDatabase.resolve("Item/BaseStatusOptionInfo.xml"))
                .getElementsByTagName("item");

        for (int index = 0; index < nodeList.getLength(); index++) {
          Element element = (Element) nodeList.item(index);
          if (!(element.getAttribute("type").equals("Apple::Sdb::BaseStatusOptionDetail"))) {
            continue;
          }

          QuestRulesDao.Value currentValue = QuestRulesDao.read(element);
          if (currentValue.value("Id").equals(text)) {
            return parsePackageBaseStatuses(currentValue);
          }
        }

        return List.of();
      }

      currentEntries = List.of();

      return currentEntries;
    } catch (Exception failure) {
      throw new IllegalStateException("Read package IncreaseStatus entries failed", failure);
    }
  }

  public EquipmentDao.InventoryMetadata inventoryMetadata(
      long inventoryMetadataId,
      long inputInventoryMetadataId,
      int inventoryMetadataIndex,
      int inputInventoryMetadataIndex) {
    try {
      EquipmentDao.InventoryMetadata currentInventoryMetadata;
      try (Connection connection = this.db.open()) {
        currentInventoryMetadata =
            this.inventoryMetadata(
                connection,
                inventoryMetadataId,
                inputInventoryMetadataId,
                inventoryMetadataIndex,
                inputInventoryMetadataIndex);
      }

      return currentInventoryMetadata;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "Read inventory metadata failed: " + inputInventoryMetadataId, failure);
    }
  }

  public EquipmentDao.InventoryMetadata inventoryMetadata(
      Connection connection,
      long inventoryMetadataId,
      long inputInventoryMetadataId,
      int inventoryMetadataIndex,
      int inputInventoryMetadataIndex) {
    try {
      Object currentValue;
      try (PreparedStatement findCharacterInventory =
          connection.prepareStatement(
              "SELECT"
                  + (" v.grade,v.durability,v.item_id,i.ItemLevel,i.EquipInfo_EquipPart,i.src"
                      + "_file,i.EquipInfo_Status_key,i.EquipInfo_Status_value,d.attack_power,v."
                      + "enhance_level")
                  + " FROM character_inventory v LEFT JOIN ItemInfo i ON i.row_id=(SELECT"
                  + " MIN(j.row_id) FROM ItemInfo j WHERE j.Id=v.item_id) LEFT JOIN item_detail d"
                  + " ON d.equip_id=i.row_id WHERE v.character_id=? AND v.id=? AND v.tab=? AND"
                  + " v.equipped=0")) {
        findCharacterInventory.setLong(1, inventoryMetadataId);
        findCharacterInventory.setLong(2, inputInventoryMetadataId);
        findCharacterInventory.setInt(3, inventoryMetadataIndex);

        try (ResultSet rows = findCharacterInventory.executeQuery()) {
          if (rows.next()
              && ItemHash.of(rows.getString("item_id")) == inputInventoryMetadataIndex) {
            return mapInventoryMetadata(connection, inputInventoryMetadataId, rows);
          }

          currentValue = null;
        }
      }

      return (EquipmentDao.InventoryMetadata) currentValue;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "Read inventory metadata failed: " + inputInventoryMetadataId, failure);
    }
  }

  private static long replacementInstance(
      Connection connection, long owner, String item, String slot) throws Exception {
    String sql =
        "SELECT i.id FROM character_inventory i WHERE i.character_id=? AND i.item_id=? AND i.id NOT"
            + " IN (SELECT instance_id FROM character_equipment WHERE instance_id IS NOT NULL AND"
            + " NOT(character_id=? AND slot=?))"
            + (hasTable(connection, "p3_worn")
                ? " AND NOT EXISTS(SELECT 1 FROM p3_worn w WHERE w.character_id=i.character_id AND"
                    + " w.instance=i.id)"
                : "")
            + " ORDER BY i.equipped DESC,i.id LIMIT 1";
    try (var statement = connection.prepareStatement(sql)) {
      statement.setLong(1, owner);
      statement.setString(2, item);
      statement.setLong(3, owner);
      statement.setString(4, slot);
      try (var row = statement.executeQuery()) {
        return row.next() ? row.getLong(1) : 0;
      }
    }
  }

  private void prepareInstances(Connection connection, long prepareInstancesId) throws Exception {
    ArrayList currentEntries = new ArrayList();

    try (PreparedStatement findCharacterEquipment =
        connection.prepareStatement(
            "SELECT"
                + " e.slot,e.equip_id,e.instance_id,d.item_def_id,d.grade,i.EquipInfo_MaxDurability,i.row_id"
                + " FROM character_equipment e LEFT JOIN item_detail d ON d.equip_id=e.equip_id"
                + " LEFT JOIN ItemInfo i ON i.row_id=(SELECT MIN(j.row_id) FROM ItemInfo j WHERE"
                + " j.Id=d.item_def_id) WHERE e.character_id=? ORDER BY e.slot")) {
      findCharacterEquipment.setLong(1, prepareInstancesId);

      try (ResultSet rows = findCharacterEquipment.executeQuery()) {
        while (rows.next()) {
          currentEntries.add(
              new Object[] {
                rows.getString(1),
                rows.getLong(2),
                rows.getObject(3),
                rows.getString(4),
                rows.getString(5),
                rows.getString(6),
                rows.getObject(7)
              });
        }
      }
    }

    for (Object[] arguments :
        (java.lang.Iterable<Object[]>) (java.lang.Iterable<?>) (currentEntries)) {
      prepareEquipmentInstance(connection, prepareInstancesId, arguments);
    }

    clearStaleEquipped(connection, prepareInstancesId);
  }

  private static void clearStaleEquipped(Connection connection, long clearStaleEquippedId)
      throws Exception {
    ArrayList currentEntries = new ArrayList();

    try (PreparedStatement findCharacterInventory =
        connection.prepareStatement(
            "SELECT id FROM character_inventory WHERE character_id=? AND equipped<>0 AND id NOT IN"
                + " (SELECT instance_id FROM character_equipment WHERE character_id=? AND"
                + " instance_id IS NOT NULL)"
                + (hasTable(connection, "p3_worn")
                    ? " AND id NOT IN (SELECT instance FROM p3_worn)"
                    : ""))) {
      findCharacterInventory.setLong(1, clearStaleEquippedId);
      findCharacterInventory.setLong(2, clearStaleEquippedId);

      try (ResultSet rows = findCharacterInventory.executeQuery()) {
        while (rows.next()) {
          currentEntries.add(rows.getLong(1));
        }
      }
    }

    for (long identifier : (java.lang.Iterable<Long>) (java.lang.Iterable<?>) (currentEntries)) {
      try (PreparedStatement updateCharacterInventory =
          connection.prepareStatement("UPDATE character_inventory SET equipped=0 WHERE id=?")) {
        updateCharacterInventory.setLong(1, identifier);
        updateCharacterInventory.executeUpdate();
      }
    }
  }

  private static void ensureSerial(Connection connection, long ensureSerialId) throws Exception {
    boolean enabled;
    try (PreparedStatement findCharacterInventory =
        connection.prepareStatement(
            "SELECT item_serial,item_serial_hi FROM character_inventory WHERE id=?")) {
      findCharacterInventory.setLong(1, ensureSerialId);

      try (ResultSet rows = findCharacterInventory.executeQuery()) {
        enabled = rows.next() && rows.getLong(1) == 0L && rows.getLong(2) == 0L;
      }
    }

    if (enabled) {
      if (ensureSerialId > 4294967295L) {
        throw new IllegalStateException("Equipment serial namespace exhausted");
      }

      try (PreparedStatement updateCharacterInventory =
          connection.prepareStatement(
              "UPDATE character_inventory SET item_serial=?,item_serial_hi=? WHERE id=?")) {
        updateCharacterInventory.setLong(1, ensureSerialId);
        updateCharacterInventory.setLong(2, 1246124626L);
        updateCharacterInventory.setLong(3, ensureSerialId);
        updateCharacterInventory.executeUpdate();
      }
    }
  }

  private static void scaleStatus(
      Connection connection, int scaleStatusIndex, Map<String, Float> lookup) throws Exception {
    HashMap currentLookup = new HashMap();

    try (PreparedStatement findEquipmentLevelStatus =
        connection.prepareStatement(
            "SELECT status_key,factor FROM equipment_level_status WHERE level=?")) {
      findEquipmentLevelStatus.setInt(1, scaleStatusIndex);

      try (ResultSet rows = findEquipmentLevelStatus.executeQuery()) {
        while (rows.next()) {
          currentLookup.put(rows.getString(1), rows.getFloat(2));
        }
      }
    }

    if (!currentLookup.containsKey("AttackPower")) {
      try (PreparedStatement findItemStatusByLevel =
          connection.prepareStatement(
              "SELECT attack_power FROM item_status_by_level WHERE level=?")) {
        findItemStatusByLevel.setInt(1, scaleStatusIndex);

        try (ResultSet currentRows = findItemStatusByLevel.executeQuery()) {
          if (currentRows.next()) {
            currentLookup.put("AttackPower", currentRows.getFloat(1));
          }
        }
      }
    }

    for (Entry entry : lookup.entrySet()) {
      Float floatValue = (Float) currentLookup.get(entry.getKey());
      if (floatValue != null) {
        entry.setValue((Float) entry.getValue() * floatValue);
      } else {
        log.debug(
            "No level factor for {}; keeping definition value {}",
            entry.getKey(),
            entry.getValue());
      }
    }
  }

  private static void readInstanceStatus(
      Connection connection,
      long instanceStatusId,
      Map<String, Float> lookup,
      Map<String, Float> inputLookup,
      Map<String, Float> localLookup)
      throws Exception {
    try (PreparedStatement findEquipmentInstanceStatus =
        connection.prepareStatement(
            "SELECT kind,status_key,value FROM equipment_instance_status WHERE instance_id=? ORDER"
                + " BY kind,status_key")) {
      findEquipmentInstanceStatus.setLong(1, instanceStatusId);

      try (ResultSet rows = findEquipmentInstanceStatus.executeQuery()) {
        while (rows.next()) {
          String text = rows.getString(1);

          Map currentLookup =
              switch (text) {
                case "BASE" ->
                    throw new IllegalStateException(
                        "BASE deltas are not a full Apple::Item field; persist the resolved final"
                            + " value as STATUS for instance "
                            + instanceStatusId);
                case "ENHANCE" -> localLookup;
                default -> lookup;
              };
          currentLookup.put(rows.getString(2), rows.getFloat(3));
        }
      }
    }
  }

  private static void mergePairs(
      Map<String, Float> lookup, String mergePairsKey, String inputMergePairsKey) {
    if (mergePairsKey != null && inputMergePairsKey != null) {
      String[] split = mergePairsKey.split("\\|");
      String[] currentSplit = inputMergePairsKey.split("\\|");
      if (split.length != currentSplit.length) {
        throw new IllegalStateException("Mismatched item status keys/values");
      } else {
        for (int index = 0; index < split.length; index++) {
          lookup.put(split[index].trim(), Float.parseFloat(currentSplit[index].trim()));
        }
      }
    }
  }

  private EquipmentDao.DefinitionStatus readBaseStatus(String baseStatusKey) throws Exception {
    if (!(baseStatusKey != null && !baseStatusKey.isBlank())) {
      return new EquipmentDao.DefinitionStatus("no-base", Map.of());
    }

    Path path = this.resourceDatabase.resolve("Item/BaseStatusOptionInfo.xml").normalize();
    if (!Files.isRegularFile(path)) {
      return new EquipmentDao.DefinitionStatus("missing-base", Map.of());
    }

    String toMillis = Files.getLastModifiedTime(path).toMillis() + ":" + Files.size(path);
    String text = path + "|base|" + baseStatusKey;
    EquipmentDao.DefinitionStatus definitionStatus = this.xmlCache.get(text);
    if (definitionStatus != null && definitionStatus.stamp().equals(toMillis)) {
      return definitionStatus;
    } else {
      LinkedHashMap orderedLookup = new LinkedHashMap();
      XMLInputFactory xmlInputFactory = XMLInputFactory.newFactory();
      xmlInputFactory.setProperty("javax.xml.stream.supportDTD", false);
      xmlInputFactory.setProperty("javax.xml.stream.isSupportingExternalEntities", false);

      try (InputStream input = Files.newInputStream(path)) {
        XMLStreamReader reader = xmlInputFactory.createXMLStreamReader(input);
        readBaseStatusEntries(reader, baseStatusKey, orderedLookup);
        reader.close();
      }

      EquipmentDao.DefinitionStatus currentDefinitionStatus =
          new EquipmentDao.DefinitionStatus(toMillis, Map.copyOf(orderedLookup));
      this.xmlCache.put(text, currentDefinitionStatus);
      return currentDefinitionStatus;
    }
  }

  private EquipmentDao.DefinitionStatus readXmlStatus(String xmlStatusKey, String inputXmlStatusKey)
      throws Exception {
    if (!(xmlStatusKey != null && !xmlStatusKey.isBlank())) {
      return new EquipmentDao.DefinitionStatus("no-xml", Map.of());
    }

    Path path = this.resourceDatabase.resolve(xmlStatusKey).normalize();
    if (!(path.startsWith(this.resourceDatabase) && Files.isRegularFile(path))) {
      return new EquipmentDao.DefinitionStatus("missing:" + path, Map.of());
    }

    String toMillis = Files.getLastModifiedTime(path).toMillis() + ":" + Files.size(path);
    String text = path + "|" + inputXmlStatusKey;
    EquipmentDao.DefinitionStatus definitionStatus = this.xmlCache.get(text);
    if (definitionStatus != null && definitionStatus.stamp().equals(toMillis)) {
      return definitionStatus;
    } else {
      LinkedHashMap orderedLookup = new LinkedHashMap();
      XMLInputFactory xmlInputFactory = XMLInputFactory.newFactory();
      xmlInputFactory.setProperty("javax.xml.stream.supportDTD", false);
      xmlInputFactory.setProperty("javax.xml.stream.isSupportingExternalEntities", false);

      try (InputStream input = Files.newInputStream(path)) {
        XMLStreamReader reader = xmlInputFactory.createXMLStreamReader(input);
        readEquipmentStatusEntries(reader, inputXmlStatusKey, orderedLookup);
        reader.close();
      }

      EquipmentDao.DefinitionStatus currentDefinitionStatus =
          new EquipmentDao.DefinitionStatus(toMillis, Map.copyOf(orderedLookup));
      this.xmlCache.put(text, currentDefinitionStatus);
      return currentDefinitionStatus;
    }
  }

  private static float parseFloat(String text, float amount) {
    return text != null && !text.isBlank() ? Float.parseFloat(text) : amount;
  }

  private static boolean hasTable(Connection connection, String hasTableKey) throws Exception {
    boolean enabled;
    try (PreparedStatement findSqliteMaster =
        connection.prepareStatement("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?")) {
      findSqliteMaster.setString(1, hasTableKey);

      try (ResultSet rows = findSqliteMaster.executeQuery()) {
        enabled = rows.next();
      }
    }

    return enabled;
  }

  private static record DefinitionStatus(String stamp, Map<String, Float> values) {}

  public static record Detail(
      long equipId,
      String itemDefId,
      String nameKey,
      String nameCn,
      String iconPath,
      String meshPath,
      Integer itemLevel,
      String grade,
      String equipCategory,
      String equipPart,
      String dropModelCategory,
      Double attackPower,
      Integer uidLo,
      Integer uidMid,
      Integer uidHi) {
    public int[] uid() {
      if (this.itemDefId != null && !this.itemDefId.isBlank()) {
        int number = ItemHash.of(this.itemDefId);
        return new int[] {number & 65535, number >>> 16 & 65535, 0};
      } else {
        return null;
      }
    }
  }

  public static record IncreaseStatus(
      String id, String increaseType, float value, float relativeRate) {}

  public static record InventoryMetadata(
      String grade, Float durability, Map<String, Float> status, int enhanceLevel) {
    public InventoryMetadata(String text, Float floatValue, Map<String, Float> lookup) {
      this(text, floatValue, lookup, 0);
    }
  }

  private void readEquippedSnapshotRows(
      Connection connection,
      long snapshotId,
      List<EquipmentSnapshot.Item> currentEntries,
      StringBuilder textBuilder)
      throws Exception {
    try (PreparedStatement statement =
        connection.prepareStatement(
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
          recordEquippedSnapshotRow(connection, localRows, currentEntries, textBuilder);
        }
      }
    }
  }

  private void recordEquippedSnapshotRow(
      Connection connection,
      ResultSet localRows,
      List<EquipmentSnapshot.Item> currentEntries,
      StringBuilder textBuilder)
      throws Exception {
    String currentItemDefId = localRows.getString("item_def_id");
    EquipmentDao.DefinitionStatus definitionStatus =
        this.readXmlStatus(localRows.getString("src_file"), currentItemDefId);
    TreeMap sortedLookup = new TreeMap<>(definitionStatus.values());
    mergePairs(
        sortedLookup,
        localRows.getString("EquipInfo_Status_key"),
        localRows.getString("EquipInfo_Status_value"));
    if (localRows.getObject("attack_power") instanceof Number number) {
      sortedLookup.put("AttackPower", number.floatValue());
    }

    int currentItemLevel = Math.max(1, localRows.getInt("item_level"));
    scaleStatus(connection, currentItemLevel, sortedLookup);
    TreeMap currentSortedLookup =
        new TreeMap<>(this.readBaseStatus(localRows.getString("EquipInfo_BaseStatusId")).values());
    TreeMap localSortedLookup = new TreeMap();
    long instanceId = localRows.getLong("instance_id");
    readInstanceStatus(
        connection, instanceId, sortedLookup, currentSortedLookup, localSortedLookup);
    long itemSerialHi =
        localRows.getLong("item_serial_hi") << 32 | localRows.getLong("item_serial") & 4294967295L;
    String currentGrade = localRows.getString("grade");
    EquipmentSnapshot.Item currentItem =
        new EquipmentSnapshot.Item(
            localRows.getString("slot"),
            localRows.getLong("equip_id"),
            instanceId,
            currentItemDefId,
            localRows.getObject("panel_attack_power") == null
                ? null
                : localRows.getDouble("panel_attack_power"),
            ItemHash.of(currentItemDefId),
            itemSerialHi,
            currentItemLevel,
            currentGrade == null ? localRows.getString("definition_grade") : currentGrade,
            localRows.getFloat("durability"),
            localRows.getInt("stack_count"),
            sortedLookup,
            currentSortedLookup,
            parseFloat(
                localRows.getString("EquipInfo_MaxDurability"), localRows.getFloat("durability")),
            localRows.getInt("enhance_level"),
            localSortedLookup);
    currentEntries.add(currentItem);
    textBuilder.append('|').append(currentItem).append('|').append(definitionStatus.stamp());
  }

  private EquipmentSnapshot snapshotWithoutDefinitions(Connection connection, long snapshotId)
      throws Exception {
    try (PreparedStatement findCharacterEquipment =
        connection.prepareStatement(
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
        snapshotId, List.of(), "empty:" + snapshotId, readSlotIndices(connection));
  }

  private EquipmentSnapshot snapshotWithoutEquipment(Connection connection, long snapshotId)
      throws Exception {
    try (PreparedStatement currentFindCharacterEquipment =
        connection.prepareStatement(
            "SELECT 1 FROM character_equipment WHERE character_id=? LIMIT 1")) {
      currentFindCharacterEquipment.setLong(1, snapshotId);

      try (ResultSet currentRows = currentFindCharacterEquipment.executeQuery()) {
        if (!currentRows.next()) {
          connection.commit();
          return new EquipmentSnapshot(
              snapshotId, List.of(), "empty:" + snapshotId, readSlotIndices(connection));
        }
      }
    }
    return null;
  }

  private static List<EquipmentDao.IncreaseStatus> parsePackageBaseStatuses(
      QuestRulesDao.Value currentValue) {
    ArrayList localEntries = new ArrayList();

    for (QuestRulesDao.Value localValue : currentValue.child("Statuses").children()) {
      String[] parts = localValue.value("ValueRange").replace("(", "").replace(")", "").split(",");
      if (parts.length != 2) {
        throw new IllegalArgumentException("Invalid package BaseStatus range");
      }

      float floatValue = Float.parseFloat(parts[0].trim());
      float currentFloatValue = Float.parseFloat(parts[1].trim());
      if (floatValue == currentFloatValue) {
        String value2 = localValue.value("IncreaseType");
        if (value2.isBlank()) {
          throw new IllegalArgumentException("Missing package IncreaseType");
        }

        String value3 = localValue.value("RelativeRate");
        localEntries.add(
            new EquipmentDao.IncreaseStatus(
                localValue.value("Id"),
                value2,
                floatValue,
                value3.isBlank() ? 1.0F : Float.parseFloat(value3)));
      }
    }

    return List.copyOf(localEntries);
  }

  private EquipmentDao.InventoryMetadata mapInventoryMetadata(
      Connection connection, long inputInventoryMetadataId, ResultSet rows) throws Exception {
    String currentGrade = rows.getString("grade");
    if (currentGrade != null && !currentGrade.isBlank()) {
      String equipInfoEquipPart = rows.getString("EquipInfo_EquipPart");
      if (equipInfoEquipPart != null
          && !equipInfoEquipPart.isBlank()
          && !equipInfoEquipPart.equals("NONE")) {
        TreeMap sortedLookup =
            new TreeMap<>(
                this.readXmlStatus(rows.getString("src_file"), rows.getString("item_id")).values());
        mergePairs(
            sortedLookup,
            rows.getString("EquipInfo_Status_key"),
            rows.getString("EquipInfo_Status_value"));
        if (sortedLookup.containsKey("AttackPower")
            && rows.getObject("attack_power") instanceof Number number) {
          sortedLookup.put("AttackPower", number.floatValue());
        }

        scaleStatus(connection, Math.max(1, rows.getInt("ItemLevel")), sortedLookup);
        readInstanceStatus(
            connection, inputInventoryMetadataId, sortedLookup, new TreeMap<>(), new TreeMap<>());
        // This locally owned map also feeds the later ED8C metadata rewrite. Keep both
        // projections deterministic without publishing mutable state or making a second copy.
        return new EquipmentDao.InventoryMetadata(
            currentGrade,
            rows.getFloat("durability"),
            java.util.Collections.unmodifiableMap(sortedLookup),
            rows.getInt("enhance_level"));
      }

      return new EquipmentDao.InventoryMetadata(currentGrade, null, null);
    }

    return null;
  }

  private static void readBaseStatusEntries(
      XMLStreamReader reader, String baseStatusKey, Map<String, Float> orderedLookup)
      throws javax.xml.stream.XMLStreamException {
    ArrayDeque arrayDeque = new ArrayDeque();
    int number = -1;
    boolean enabled = false;
    String currentText = null;

    while (reader.hasNext()) {
      int currentNumber = reader.next();
      if (currentNumber == 1) {
        String localName = reader.getLocalName();
        arrayDeque.addLast(localName);
        if ("item".equals(localName)
            && "Apple::Sdb::BaseStatusOptionDetail"
                .equals(reader.getAttributeValue(null, "type"))) {
          number = arrayDeque.size();
          enabled = false;
        }

        String attributeValue = reader.getAttributeValue(null, "value");
        if ("Id".equals(localName) && arrayDeque.size() == number + 1) {
          enabled = baseStatusKey.equals(attributeValue);
        }

        if (enabled && "Id".equals(localName) && arrayDeque.size() > number + 1) {
          currentText = attributeValue;
        }

        if (enabled
            && "ValueRange".equals(localName)
            && currentText != null
            && attributeValue != null) {
          String[] parts = attributeValue.replace("(", "").replace(")", "").split(",");
          if (parts.length == 2 && parts[0].trim().equals(parts[1].trim())) {
            orderedLookup.put(currentText, Float.parseFloat(parts[0].trim()));
          }
        }
      } else if (currentNumber == 2) {
        if (arrayDeque.size() == number) {
          if (enabled) {
            break;
          }

          number = -1;
        }

        if (!arrayDeque.isEmpty()) {
          arrayDeque.removeLast();
        }
      }
    }
  }

  private static void readEquipmentStatusEntries(
      XMLStreamReader reader, String inputXmlStatusKey, Map<String, Float> orderedLookup)
      throws javax.xml.stream.XMLStreamException {
    ArrayDeque arrayDeque = new ArrayDeque();
    int number = -1;
    boolean enabled = false;
    String currentText = null;

    while (reader.hasNext()) {
      int currentNumber = reader.next();
      if (currentNumber == 1) {
        String localName = reader.getLocalName();
        arrayDeque.addLast(localName);
        if ("item".equals(localName)
            && "Apple::ItemInfo".equals(reader.getAttributeValue(null, "type"))) {
          number = arrayDeque.size();
          enabled = false;
        }

        String attributeValue = reader.getAttributeValue(null, "value");
        if ("Id".equals(localName) && arrayDeque.size() == number + 1) {
          enabled = inputXmlStatusKey.equals(attributeValue);
        }

        if (enabled && arrayDeque.contains("EquipInfo") && arrayDeque.contains("Status")) {
          if ("key".equals(localName)) {
            currentText = attributeValue;
          }

          if ("value".equals(localName) && attributeValue != null && currentText != null) {
            orderedLookup.put(currentText, Float.parseFloat(attributeValue));
          }
        }
      } else if (currentNumber == 2) {
        if (arrayDeque.size() == number) {
          if (enabled) {
            break;
          }

          number = -1;
        }

        if (!arrayDeque.isEmpty()) {
          arrayDeque.removeLast();
        }
      }
    }
  }

  private static void prepareEquipmentInstance(
      Connection connection, long prepareInstancesId, Object[] arguments) throws Exception {
    String text = (String) arguments[3];
    if (text == null || text.isBlank() || arguments[6] == null) {
      throw new IllegalStateException(
          "Unknown equipped definition: "
              + prepareInstancesId
              + "/"
              + arguments[0]
              + "="
              + arguments[1]);
    }

    long identifier = arguments[2] instanceof Number number ? number.longValue() : 0L;
    boolean enabled = false;
    if (identifier > 0L) {
      try (PreparedStatement findCharacterInventory =
          connection.prepareStatement(
              "SELECT 1 FROM character_inventory WHERE id=? AND character_id=? AND item_id=?")) {
        findCharacterInventory.setLong(1, identifier);
        findCharacterInventory.setLong(2, prepareInstancesId);
        findCharacterInventory.setString(3, text);

        try (ResultSet currentRows = findCharacterInventory.executeQuery()) {
          enabled = currentRows.next();
        }
      }
    }

    if (enabled) {
      ensureSerial(connection, identifier);
      try (var fix =
          connection.prepareStatement(
              "UPDATE character_inventory SET equipped=1 WHERE id=? AND equipped=0")) {
        fix.setLong(1, identifier);
        fix.executeUpdate();
      }
    } else {
      long currentIdentifier = identifier;
      identifier = 0L;

      identifier = replacementInstance(connection, prepareInstancesId, text, (String) arguments[0]);

      if (identifier == 0L) {
        identifier = createReplacementInstance(connection, prepareInstancesId, arguments, text);
      }

      ensureSerial(connection, identifier);
      if (identifier > 0L) {
        try (PreparedStatement updateCharacterInventory =
            connection.prepareStatement(
                "UPDATE character_inventory SET equipped=0 WHERE id=? AND character_id=?")) {
          updateCharacterInventory.setLong(1, currentIdentifier);
          updateCharacterInventory.setLong(2, prepareInstancesId);
          updateCharacterInventory.executeUpdate();
        }
      }

      try (PreparedStatement updateCharacterEquipment =
          connection.prepareStatement(
              "UPDATE character_equipment SET instance_id=? WHERE character_id=? AND slot=?")) {
        updateCharacterEquipment.setLong(1, identifier);
        updateCharacterEquipment.setLong(2, prepareInstancesId);
        updateCharacterEquipment.setString(3, (String) arguments[0]);
        updateCharacterEquipment.executeUpdate();
      }

      try (PreparedStatement currentUpdateCharacterInventory =
          connection.prepareStatement("UPDATE character_inventory SET equipped=1 WHERE id=?")) {
        currentUpdateCharacterInventory.setLong(1, identifier);
        currentUpdateCharacterInventory.executeUpdate();
      }
    }
  }

  private static long createReplacementInstance(
      Connection connection, long prepareInstancesId, Object[] arguments, String text)
      throws java.sql.SQLException {
    try (PreparedStatement insertCharacterInventory =
        connection.prepareStatement(
            "INSERT INTO"
                + (" character_inventory(character_id,slot_key,slot_index,item_serial,item_"
                    + "serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped)")
                + " VALUES(?,0,-1,0,0,?,?,?,?,1,1)")) {
      insertCharacterInventory.setLong(1, prepareInstancesId);
      insertCharacterInventory.setString(2, text);
      insertCharacterInventory.setLong(3, (Long) arguments[1]);
      insertCharacterInventory.setString(4, (String) arguments[4]);
      insertCharacterInventory.setDouble(5, (double) parseFloat((String) arguments[5], 100.0F));
      insertCharacterInventory.executeUpdate();
    }

    try (Statement statement = connection.createStatement();
        ResultSet localRows = statement.executeQuery("SELECT last_insert_rowid()"); ) {
      localRows.next();
      return localRows.getLong(1);
    }
  }
}

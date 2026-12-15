/*
 * 【模块职责】初始化装备实例数据结构并同步历史物品别名与等级属性。
 * 【上游入口与下游输出】GameContext 启动调用 apply，结合原物品表、职业默认装备和 ItemStatusByLevel.xml。
 * 【线程模型与不变量】同一连接事务写入装备结构、投影和迁移来源记录。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用合成装备库测试同一旧别名及缺等级来源，禁止直接在真实存档运行。
 */
package org.jfzr.data;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map.Entry;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamReader;
import org.jfzr.data.dao.EquipmentDao;

public final class EquipmentMigration {
  private EquipmentMigration() {}

  public static void apply(Database database) {
    apply(database, null);
  }

  public static void apply(Database database, String resourceRoot) {
    ArrayList entries = new ArrayList();

    try (Connection connection = database.open()) {
      connection.setAutoCommit(false);
      boolean currentExists = exists(connection, "character_equipment");

      prepareEquipmentSchema(connection);
      if (exists(connection, "ItemInfo")) {
        synchronizeItemDefinitions(connection);
      }

      Path path =
          resourceRoot != null && !resourceRoot.isBlank()
              ? Path.of(resourceRoot).toAbsolutePath().normalize()
              : database.file().getParent().resolve("../../Resource").normalize();
      importLevelFactors(connection, path.resolve("Common/Database/ItemStatusByLevel.xml"));
      if (exists(connection, "ClassInfo")
          && hasColumn(connection, "ClassInfo", "DefaultEquipment_key")) {
        boolean needClassDefaults = true;
        try (Statement cdChk = connection.createStatement();
            ResultSet cdRs = cdChk.executeQuery("SELECT 1 FROM class_default_equipment LIMIT 1")) {
          if (cdRs.next()) {
            needClassDefaults = false;
          }
        }
        if (needClassDefaults) {
          importClassDefaults(connection);
        }
      }

      if (exists(connection, "ItemInfo")) {
        try (Statement statement5 = connection.createStatement();
            ResultSet currentRows =
                statement5.executeQuery(
                    "SELECT DISTINCT ce.character_id FROM character_equipment ce "
                        + "WHERE ce.instance_id IS NULL OR NOT EXISTS (SELECT 1 FROM equipment_instance_status eis WHERE eis.instance_id=ce.instance_id) "
                        + "ORDER BY ce.character_id"); ) {
          while (currentRows.next()) {
            entries.add(currentRows.getLong(1));
          }
        }
      }

      connection.commit();
    } catch (Exception failure) {
      throw new IllegalStateException("Equipment schema migration failed", failure);
    }

    if (!entries.isEmpty()) {
      EquipmentDao equipmentDao = new EquipmentDao(database, resourceRoot);

      for (long identifier : (java.lang.Iterable<Long>) (java.lang.Iterable<?>) (entries)) {
        equipmentDao.snapshot(identifier);
      }
    }
  }

  private static void importClassDefaults(Connection connection) throws Exception {
    try (Statement statement = connection.createStatement();
        ResultSet rows =
            statement.executeQuery(
                "SELECT ClassType,Id,DefaultEquipment_key,DefaultEquipment_value_key,DefaultEquipment_value_value FROM ClassInfo");
        PreparedStatement insertClassDefaultEquipment =
            connection.prepareStatement(
                "INSERT INTO class_default_equipment(class_type,class_code,slot,item_id,grade) SELECT ?,?,?,?,? WHERE NOT EXISTS(SELECT 1 FROM class_default_equipment WHERE class_type=? AND slot=?)"); ) {
      while (rows.next()) {
        String slotList = rows.getString(3);
        String itemList = rows.getString(4);
        String gradeList = rows.getString(5);
        if (!(slotList != null && itemList != null && gradeList != null)) {
          continue;
        }

        String[] slots = slotList.split("\\|");
        String[] items = itemList.split("\\|");
        String[] grades = gradeList.split("\\|");
        if (slots.length == items.length && slots.length == grades.length) {
          for (int index = 0; index < slots.length; index++) {
            insertClassDefaultEquipment.setInt(1, rows.getInt(1));
            insertClassDefaultEquipment.setString(2, rows.getString(2));
            insertClassDefaultEquipment.setString(3, slots[index]);
            insertClassDefaultEquipment.setString(4, items[index]);
            insertClassDefaultEquipment.setString(5, grades[index]);
            insertClassDefaultEquipment.setInt(6, rows.getInt(1));
            insertClassDefaultEquipment.setString(7, slots[index]);
            insertClassDefaultEquipment.executeUpdate();
          }
        }
      }
    }
  }

  private static void importLevelFactors(Connection connection, Path sourcePath) throws Exception {
    if (Files.isRegularFile(sourcePath)) {
      String toAbsolutePath =
          sourcePath.toAbsolutePath()
              + ":"
              + Files.getLastModifiedTime(sourcePath).toMillis()
              + ":"
              + Files.size(sourcePath);

      try (PreparedStatement findEquipmentMeta =
              connection.prepareStatement(
                  "SELECT value FROM equipment_meta WHERE key='level-factor-source'");
          ResultSet rows = findEquipmentMeta.executeQuery(); ) {
        if (rows.next() && toAbsolutePath.equals(rows.getString(1))) {
          return;
        }
      }

      XMLInputFactory xmlInputFactory = XMLInputFactory.newFactory();
      xmlInputFactory.setProperty("javax.xml.stream.supportDTD", false);
      xmlInputFactory.setProperty("javax.xml.stream.isSupportingExternalEntities", false);

      try (InputStream input = Files.newInputStream(sourcePath);
          PreparedStatement insertEquipmentLevelStatus =
              connection.prepareStatement(
                  "INSERT INTO equipment_level_status(level,status_key,factor,source) VALUES(?,?,?,'ItemStatusByLevel.xml') ON CONFLICT(level,status_key) DO UPDATE SET factor=excluded.factor,source=excluded.source"); ) {
        XMLStreamReader reader = xmlInputFactory.createXMLStreamReader(input);
        int equipmentLevel = 0;
        String statusKey = null;

        while (reader.hasNext()) {
          if (!(reader.next() == 1)) {
            continue;
          }

          String localName = reader.getLocalName();
          String xmlType = reader.getAttributeValue(null, "type");
          String xmlValue = reader.getAttributeValue(null, "value");
          if ("key".equals(localName) && "int".equals(xmlType)) {
            equipmentLevel = Integer.parseInt(xmlValue);
          } else if ("key".equals(localName) && "wstring".equals(xmlType)) {
            statusKey = xmlValue;
          } else if ("value".equals(localName)
              && "float".equals(xmlType)
              && equipmentLevel > 0
              && statusKey != null) {
            insertEquipmentLevelStatus.setInt(1, equipmentLevel);
            insertEquipmentLevelStatus.setString(2, statusKey);
            insertEquipmentLevelStatus.setDouble(3, Double.parseDouble(xmlValue));
            insertEquipmentLevelStatus.addBatch();
          }
        }

        reader.close();
        insertEquipmentLevelStatus.executeBatch();
      }

      try (PreparedStatement insertEquipmentMeta =
          connection.prepareStatement(
              "INSERT INTO equipment_meta(key,value) VALUES('level-factor-source',?) ON CONFLICT(key) DO UPDATE SET value=excluded.value")) {
        insertEquipmentMeta.setString(1, toAbsolutePath);
        insertEquipmentMeta.executeUpdate();
      }
    }
  }

  private static boolean exists(Connection connection, String tableName) throws Exception {
    boolean tableExists;
    try (PreparedStatement findSqliteMaster =
        connection.prepareStatement("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?")) {
      findSqliteMaster.setString(1, tableName);

      try (ResultSet rows = findSqliteMaster.executeQuery()) {
        tableExists = rows.next();
      }
    }

    return tableExists;
  }

  private static java.util.HashSet<String> tableColumns(Connection connection, String tableName)
      throws Exception {
    java.util.HashSet<String> cols = new java.util.HashSet<>();
    try (Statement statement = connection.createStatement();
        ResultSet rows = statement.executeQuery("PRAGMA table_info(" + tableName + ")"); ) {
      while (rows.next()) {
        cols.add(rows.getString("name"));
      }
    }
    return cols;
  }

  private static boolean hasColumn(Connection connection, String tableName, String columnName)
      throws Exception {
    return tableColumns(connection, tableName).contains(columnName);
  }

  private static void synchronizeItemDefinitions(Connection connection) throws Exception {
    String[] parts =
        new String[] {
          "row_id",
          "Id",
          "Name",
          "Name_cn",
          "IconPath",
          "EquipInfo_MeshPaths",
          "ItemLevel",
          "Grade",
          "EquipInfo_EquipCategory",
          "EquipInfo_EquipPart",
          "EquipInfo_BaseStatusId",
          "DropModelCategory",
          "EquipInfo_Status_key",
          "EquipInfo_Status_value",
          "src_file"
        };
    HashMap lookup = new HashMap();
    java.util.HashSet<String> itemInfoCols = tableColumns(connection, "ItemInfo");
    if (itemInfoCols.contains("EquipInfo_EquipPart")
        && itemInfoCols.contains("Grade")
        && itemInfoCols.contains("src_file")) {
      try (Statement idxStmt = connection.createStatement()) {
        idxStmt.execute(
            ("CREATE INDEX IF NOT EXISTS idx_iteminfo_part_grade_src ON "
                + "ItemInfo(EquipInfo_EquipPart,Grade,src_file)"));
        idxStmt.execute(
            "CREATE INDEX IF NOT EXISTS idx_iteminfo_src_part ON ItemInfo(src_file,EquipInfo_EquipPart)");
      }
    }

    for (String currentText : parts) {
      lookup.put(
          currentText, itemInfoCols.contains(currentText) ? "\"" + currentText + "\"" : "NULL");
    }

    synchronizeItemDetails(connection, lookup);

    rewriteLegacyEquipmentAliases(connection);
  }

  private static void prepareEquipmentSchema(Connection connection) throws Exception {
    try (Statement statement = connection.createStatement()) {
      statement.execute("PRAGMA busy_timeout=5000");
      statement.execute(
          "CREATE TABLE IF NOT EXISTS equipment_meta(key TEXT PRIMARY KEY,value TEXT NOT NULL)");
      statement.execute(
          "CREATE TABLE IF NOT EXISTS character_equipment (character_id INTEGER NOT NULL,slot TEXT NOT NULL,equip_id INTEGER NOT NULL,source TEXT,note TEXT,updated_at TEXT DEFAULT CURRENT_TIMESTAMP,instance_id INTEGER,PRIMARY KEY(character_id,slot))");
      statement.execute(
          "CREATE TABLE IF NOT EXISTS item_detail (equip_id INTEGER PRIMARY KEY,item_def_id TEXT NOT NULL,name_key TEXT,name_cn TEXT,icon_path TEXT,mesh_path TEXT,item_level INTEGER,grade TEXT,equip_category TEXT,equip_part TEXT,base_status_id TEXT,drop_model_category TEXT,attack_power REAL,uid_lo INTEGER,uid_mid INTEGER,uid_hi INTEGER,src_file TEXT,note TEXT,updated_at TEXT DEFAULT CURRENT_TIMESTAMP)");
      statement.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,item_serial INTEGER NOT NULL,item_serial_hi INTEGER DEFAULT 0,item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,grade TEXT DEFAULT 'LOW',durability REAL DEFAULT 100,stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,enhance_level INTEGER NOT NULL DEFAULT 0,created_at TEXT DEFAULT CURRENT_TIMESTAMP)");
      statement.execute(
          "CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INTEGER NOT NULL,kind TEXT NOT NULL CHECK(kind IN ('STATUS','BASE','ENHANCE')),status_key TEXT NOT NULL,value REAL NOT NULL,source TEXT NOT NULL,PRIMARY KEY(instance_id,kind,status_key))");
      statement.execute(
          "CREATE TABLE IF NOT EXISTS equipment_level_status(level INTEGER NOT NULL,status_key TEXT NOT NULL,factor REAL NOT NULL,source TEXT NOT NULL,PRIMARY KEY(level,status_key))");
      statement.execute(
          "CREATE TABLE IF NOT EXISTS item_status_by_level(level INTEGER PRIMARY KEY,attack_power REAL)");
      statement.execute(
          "CREATE TABLE IF NOT EXISTS class_default_equipment(class_type INTEGER,class_code TEXT,slot TEXT,item_id TEXT,grade TEXT)");
      statement.execute(
          "CREATE TABLE IF NOT EXISTS weapon_display_config(equip_id INTEGER PRIMARY KEY,panel_attack_power REAL NOT NULL,source TEXT NOT NULL,updated_at TEXT DEFAULT CURRENT_TIMESTAMP)");

      try (InputStream input =
          EquipmentMigration.class.getResourceAsStream("/equipment_defaults.sql")) {
        if (input == null) {
          throw new IllegalStateException("Missing equipment_defaults.sql");
        }

        String schemaSql = new String(input.readAllBytes(), StandardCharsets.UTF_8);

        for (String text : Database.splitStatements(schemaSql)) {
          statement.execute(text);
        }
      }
    }

    if (!hasColumn(connection, "character_equipment", "instance_id")) {
      try (Statement instanceDdl = connection.createStatement()) {
        instanceDdl.execute("ALTER TABLE character_equipment ADD COLUMN instance_id INTEGER");
      }
    }

    if (!hasColumn(connection, "character_inventory", "enhance_level")) {
      try (Statement enhanceDdl = connection.createStatement()) {
        enhanceDdl.execute(
            "ALTER TABLE character_inventory ADD COLUMN enhance_level INTEGER NOT NULL DEFAULT 0");
      }
    }

    try (Statement statement2 = connection.createStatement()) {
      statement2.execute(
          ("CREATE INDEX IF NOT EXISTS idx_inventory_equipment_definition ON "
              + "character_inventory(character_id,item_id)"));
      statement2.execute(
          "CREATE INDEX IF NOT EXISTS idx_equipment_instance ON character_equipment(instance_id)");
      statement2.execute(
          "CREATE INDEX IF NOT EXISTS idx_item_detail_definition ON item_detail(item_def_id)");
    }
  }

  private static void synchronizeItemDetails(Connection connection, HashMap lookup)
      throws Exception {
    try (Statement statement3 = connection.createStatement()) {
      String itemInfoSig = "";
      try (ResultSet sigRs =
          statement3.executeQuery(
              "SELECT COALESCE(MAX(_rowid_),0)||':'||COALESCE(MIN(_rowid_),0) FROM ItemInfo")) {
        if (sigRs.next()) {
          itemInfoSig = sigRs.getString(1);
        }

      } catch (Exception ignored) {
      }
      boolean needDetailSync = needsItemDetailSync(connection, statement3, itemInfoSig);
      if (needDetailSync) {
        insertMissingItemDetails(statement3, lookup);
        if (!itemInfoSig.isEmpty()) {
          try (PreparedStatement ups =
              connection.prepareStatement(
                  "INSERT INTO equipment_meta(key,value) VALUES('item-detail-sync-sig',?) ON CONFLICT(key) DO UPDATE SET value=excluded.value")) {
            ups.setString(1, itemInfoSig);
            ups.executeUpdate();
          }
        }
      }
    }
  }

  private static boolean needsItemDetailSync(
      Connection connection, Statement statement3, String itemInfoSig) throws Exception {
    boolean needDetailSync = true;
    if (itemInfoSig.isEmpty()) {
      return true;
    }
    {
      try (PreparedStatement mps =
              connection.prepareStatement(
                  "SELECT value FROM equipment_meta WHERE key='item-detail-sync-sig'");
          ResultSet mrs = mps.executeQuery()) {
        if (mrs.next() && itemInfoSig.equals(mrs.getString(1))) {
          try (ResultSet hasDetail = statement3.executeQuery("SELECT 1 FROM item_detail LIMIT 1")) {
            if (hasDetail.next()) {
              needDetailSync = false;
            }
          }
        }
      } catch (Exception ignored) {
      }
    }
    return needDetailSync;
  }

  private static void insertMissingItemDetails(Statement statement3, HashMap lookup)
      throws Exception {
    statement3.execute(
        "INSERT OR IGNORE INTO item_detail(equip_id,item_def_id,name_key,name_cn,icon_path,mesh_path,item_level,grade,equip_category,equip_part,base_status_id,drop_model_category,attack_power,src_file) SELECT "
            + (String) lookup.get("row_id")
            + ","
            + (String) lookup.get("Id")
            + ","
            + (String) lookup.get("Name")
            + ","
            + (String) lookup.get("Name_cn")
            + ","
            + (String) lookup.get("IconPath")
            + ","
            + (String) lookup.get("EquipInfo_MeshPaths")
            + ",CAST("
            + (String) lookup.get("ItemLevel")
            + " AS INTEGER),"
            + (String) lookup.get("Grade")
            + ","
            + (String) lookup.get("EquipInfo_EquipCategory")
            + ","
            + (String) lookup.get("EquipInfo_EquipPart")
            + ","
            + (String) lookup.get("EquipInfo_BaseStatusId")
            + ","
            + (String) lookup.get("DropModelCategory")
            + ",CASE WHEN "
            + (String) lookup.get("EquipInfo_Status_key")
            + "='AttackPower' THEN CAST("
            + (String) lookup.get("EquipInfo_Status_value")
            + " AS REAL) END,"
            + (String) lookup.get("src_file")
            + " FROM ItemInfo WHERE Id IS NOT NULL AND Id<>'' AND "
            + (String) lookup.get("EquipInfo_EquipPart")
            + " IS NOT NULL");
  }

  private static void rewriteLegacyEquipmentAliases(Connection connection) throws Exception {
    boolean hasLegacyAlias = false;
    try (Statement chk = connection.createStatement();
        ResultSet chkRs =
            chk.executeQuery(
                "SELECT 1 FROM character_equipment ce JOIN legacy_equipment_alias la ON ce.equip_id=la.legacy_id LIMIT 1"); ) {
      hasLegacyAlias = chkRs.next();
    }
    if (hasLegacyAlias) {
      LinkedHashMap orderedLookup = new LinkedHashMap();

      try (Statement statement4 = connection.createStatement();
          ResultSet rows =
              statement4.executeQuery("SELECT legacy_id,item_id FROM legacy_equipment_alias"); ) {
        while (rows.next()) {
          orderedLookup.put(rows.getLong(1), rows.getString(2));
        }
      }

      try (PreparedStatement updateCharacterEquipment =
          connection.prepareStatement(
              "UPDATE character_equipment SET equip_id=(SELECT MIN(row_id) FROM ItemInfo WHERE Id=?),instance_id=NULL WHERE equip_id=? AND EXISTS(SELECT 1 FROM ItemInfo WHERE Id=?)")) {
        for (Entry entry :
            (java.lang.Iterable<Entry>) (java.lang.Iterable<?>) (orderedLookup.entrySet())) {
          updateCharacterEquipment.setString(1, (String) entry.getValue());
          updateCharacterEquipment.setLong(2, (Long) entry.getKey());
          updateCharacterEquipment.setString(3, (String) entry.getValue());
          updateCharacterEquipment.addBatch();
        }
        updateCharacterEquipment.executeBatch();
      }
    }
  }
}

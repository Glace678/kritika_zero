/* 【模块职责】初始化装备实例数据结构并同步历史物品别名与等级属性。
 * 【上游入口与下游输出】GameContext 启动调用 apply，结合原物品表、职业默认装备和 ItemStatusByLevel.xml。
 * 【线程模型与不变量】同一连接事务仅补有可靠行号的缺失装备投影；不重写现有装备或本地修正。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用合成装备库测试同一旧别名及缺等级来源，禁止直接在真实存档运行。
 */

package org.jfzr.data;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.data.dao.InventorySerialAllocator;

public final class EquipmentMigration {
  private EquipmentMigration() {}

  public static void apply(Database database) {
    apply(database, null);
  }

  public static void apply(Database database, String resourceRoot) {
    List<Long> charactersToRefresh;

    try (Connection connection = database.open()) {
      connection.setAutoCommit(false);
      prepareEquipmentSchema(connection);
      boolean hasItems = exists(connection, "ItemInfo");
      if (hasItems) {
        synchronizeItemDefinitions(connection);
      }

      Path path =
          resourceRoot != null && !resourceRoot.isBlank()
              ? Path.of(resourceRoot).toAbsolutePath().normalize()
              : database.file().getParent().resolve("../../Resource").normalize();
      EquipmentLevelFactors.apply(connection, path.resolve("Common/Database/ItemStatusByLevel.xml"));
      if (hasColumn(connection, "ClassInfo", "DefaultEquipment_key")) {
        importClassDefaults(connection);
      }
      charactersToRefresh = hasItems ? missingInstanceOwners(connection) : List.of();
      connection.commit();
    } catch (Exception failure) {
      throw new IllegalStateException("Equipment schema migration failed", failure);
    }

    if (charactersToRefresh.isEmpty()) {
      return;
    }
    EquipmentDao equipment = new EquipmentDao(database, resourceRoot);
    for (long characterId : charactersToRefresh) {
      equipment.snapshot(characterId);
    }
  }

  private static List<Long> missingInstanceOwners(Connection connection) throws Exception {
    String missing = "SELECT DISTINCT ce.character_id FROM character_equipment ce "
        + "WHERE ce.instance_id IS NULL OR NOT EXISTS (SELECT 1 FROM equipment_instance_status eis "
        + "WHERE eis.instance_id=ce.instance_id) ORDER BY ce.character_id";
    var owners = new ArrayList<Long>();
    try (var query = connection.createStatement(); var rows = query.executeQuery(missing)) {
      while (rows.next()) {
        owners.add(rows.getLong(1));
      }
    }
    return owners;
  }

  private record ClassSlot(long classType, String slot) {}
  private record ClassDefault(ClassSlot slot, String code, String item, String grade) {}

  private static List<ClassDefault> installedClassDefaults(Connection connection) throws Exception {
    var installed = new ArrayList<ClassDefault>();
    // The original untyped table stores whole class IDs as REAL; SQLite treats 1.0 and 1 as the same key.
    String sql = "SELECT class_type,slot,class_code,item_id,grade FROM class_default_equipment "
        + "WHERE typeof(class_type) IN ('integer','real') AND class_type=CAST(class_type AS INTEGER)";
    try (var query = connection.createStatement(); var rows = query.executeQuery(sql)) {
      while (rows.next()) {
        var key = new ClassSlot(rows.getLong(1), rows.getString(2));
        installed.add(new ClassDefault(key, rows.getString(3), rows.getString(4), rows.getString(5)));
      }
    }
    return installed;
  }

  private static void importClassDefaults(Connection connection) throws Exception {
    var existing = installedClassDefaults(connection);
    var installed = new java.util.HashSet<ClassSlot>();
    for (var row : existing) {
      installed.add(row.slot());
    }
    var missing = missingClassDefaults(connection, installed);
    if (missing.isEmpty()) {
      return;
    }
    insertClassDefaults(connection, missing);
    // All authored additions and pre-existing local rows must survive the same transaction.
    existing.addAll(missing);
    if (!classDefaultCounts(existing).equals(classDefaultCounts(installedClassDefaults(connection)))) {
      throw new java.sql.SQLException("Class equipment defaults differ after import");
    }
  }

  private static List<ClassDefault> missingClassDefaults(Connection connection,
      java.util.Set<ClassSlot> installed) throws Exception {
    var missing = new ArrayList<ClassDefault>();
    String source = "SELECT ClassType,Id,DefaultEquipment_key,DefaultEquipment_value_key,"
        + "DefaultEquipment_value_value FROM ClassInfo";
    try (var query = connection.createStatement(); var rows = query.executeQuery(source)) {
      while (rows.next()) {
        addMissingClassSlots(rows, installed, missing);
      }
    }
    return missing;
  }

  private static void insertClassDefaults(Connection connection, List<ClassDefault> missing)
      throws Exception {
    String insert = "INSERT INTO class_default_equipment(class_type,class_code,slot,item_id,grade) "
        + "SELECT ?,?,?,?,? WHERE NOT EXISTS(SELECT 1 FROM class_default_equipment WHERE class_type=? AND slot=?)";
    try (var append = connection.prepareStatement(insert)) {
      for (var row : missing) {
        append.setLong(1, row.slot().classType());
        append.setString(2, row.code());
        append.setString(3, row.slot().slot());
        append.setString(4, row.item());
        append.setString(5, row.grade());
        append.setLong(6, row.slot().classType());
        append.setString(7, row.slot().slot());
        append.addBatch();
      }
      append.executeBatch();
    }
  }

  private static Map<ClassDefault, Integer> classDefaultCounts(List<ClassDefault> rows) {
    var counts = new HashMap<ClassDefault, Integer>();
    for (var row : rows) {
      counts.merge(row, 1, Integer::sum);
    }
    return counts;
  }

  private static void addMissingClassSlots(ResultSet row, java.util.Set<ClassSlot> installed,
      List<ClassDefault> missing) throws Exception {
    String slotList = row.getString(3);
    String itemList = row.getString(4);
    String gradeList = row.getString(5);
    if (slotList == null || itemList == null || gradeList == null) {
      return;
    }
    String[] slots = slotList.split("\\|");
    String[] items = itemList.split("\\|");
    String[] grades = gradeList.split("\\|");
    if (slots.length != items.length || slots.length != grades.length) {
      return;
    }
    int classType = row.getInt(1);
    for (int index = 0; index < slots.length; index++) {
      if (slots[index].isBlank() || items[index].isBlank() || grades[index].isBlank()) {
        continue;
      }
      var key = new ClassSlot(classType, slots[index]);
      if (installed.add(key)) {
        missing.add(new ClassDefault(key, row.getString(2), items[index], grades[index]));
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
    var catalogColumns = new HashMap<String, String>();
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

    for (String column : parts) {
      catalogColumns.put(column, itemInfoCols.contains(column) ? "\"" + column + "\"" : "NULL");
    }
    EquipmentDetailCatalog.synchronize(connection, catalogColumns);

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
          "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,item_serial INTEGER NOT NULL,item_serial_hi INTEGER DEFAULT 0,item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,grade TEXT DEFAULT 'LOW',durability REAL DEFAULT 100,stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,enhance_level INTEGER NOT NULL DEFAULT 0,created_at TEXT DEFAULT CURRENT_TIMESTAMP,option_choice TEXT,expire_time TEXT,tab INTEGER NOT NULL DEFAULT 0)");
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

    var inventoryColumns = tableColumns(connection, "character_inventory");
    if (!inventoryColumns.contains("enhance_level")) {
      try (Statement enhanceDdl = connection.createStatement()) {
        enhanceDdl.execute(
            "ALTER TABLE character_inventory ADD COLUMN enhance_level INTEGER NOT NULL DEFAULT 0");
      }
    }

    try (Statement statement2 = connection.createStatement()) {
      ensureBagSlotsIndex(statement2, inventoryColumns);
      statement2.execute(
          ("CREATE INDEX IF NOT EXISTS idx_inventory_equipment_definition ON "
              + "character_inventory(character_id,item_id)"));
      statement2.execute(
          "CREATE INDEX IF NOT EXISTS idx_equipment_instance ON character_equipment(instance_id)");
      statement2.execute(
          "CREATE INDEX IF NOT EXISTS idx_item_detail_definition ON item_detail(item_def_id)");
    }

    InventorySerialAllocator.ensureSchema(connection);
  }

  // Character inventory gains tab in the feature migration on legacy saves.
  public static void ensureBagSlotsIndex(Statement ddl, java.util.Set<String> columns)
      throws java.sql.SQLException {
    if (columns.containsAll(java.util.Set.of("character_id", "tab", "equipped", "slot_index"))) {
      ddl.execute("CREATE INDEX IF NOT EXISTS idx_inventory_bag_slots"
          + " ON character_inventory(character_id,tab,equipped,slot_index)");
    }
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
      var itemByLegacyId = new LinkedHashMap<Long, String>();

      try (Statement statement4 = connection.createStatement();
          ResultSet rows =
              statement4.executeQuery("SELECT legacy_id,item_id FROM legacy_equipment_alias"); ) {
        while (rows.next()) {
          itemByLegacyId.put(rows.getLong(1), rows.getString(2));
        }
      }

      try (PreparedStatement updateCharacterEquipment =
          connection.prepareStatement(
              "UPDATE character_equipment SET equip_id=(SELECT MIN(row_id) FROM ItemInfo WHERE Id=?),instance_id=NULL WHERE equip_id=? AND EXISTS(SELECT 1 FROM ItemInfo WHERE Id=?)")) {
        for (var entry : itemByLegacyId.entrySet()) {
          updateCharacterEquipment.setString(1, entry.getValue());
          updateCharacterEquipment.setLong(2, entry.getKey());
          updateCharacterEquipment.setString(3, entry.getValue());
          updateCharacterEquipment.addBatch();
        }
        updateCharacterEquipment.executeBatch();
      }
    }
  }
}

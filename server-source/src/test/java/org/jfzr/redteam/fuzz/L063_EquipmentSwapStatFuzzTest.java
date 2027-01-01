/* 【模块职责】红队实弹回归验证 L063 未鉴定装备穿戴拦截与快照防御性过滤胶囊。
 * 【上游入口与下游输出】直接驱动 L063_EquipmentIdentificationGuard 与独立临时 SQLite 数据库夹具。
 * 【线程模型与不变量】覆盖 UnidLegendSword(+5000.0) 未鉴定硬拒、鉴定后放行、无需鉴定放行、缺列兼容与随机 Fuzz 矩阵。
 * 【修改后的验证入口】以 java -ea org.jfzr.redteam.fuzz.L063_EquipmentSwapStatFuzzTest 运行。
 */
package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.Random;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentActionDao;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.protocol.EquipmentActionCodec;
import org.jfzr.redteam.guards.L063_EquipmentIdentificationGuard;

public final class L063_EquipmentSwapStatFuzzTest {
  private static final String MARKER = L063_EquipmentIdentificationGuard.IDENTIFIED_MARKER;
  private static final String EXPECTED_MSG =
      L063_EquipmentIdentificationGuard.UNIDENTIFIED_ERROR_MESSAGE;

  private L063_EquipmentSwapStatFuzzTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-l063-equip-id-fuzz-");
    try {
      verifyPurePredicateMatrix();
      verifyFullSchemaGuard(tempDir.resolve("full.db"));
      verifyMinimalSchemaCompatibility(tempDir.resolve("minimal_no_flag.db"), false);
      verifyMinimalSchemaCompatibility(tempDir.resolve("minimal_no_option.db"), true);
      verifyDeterministicFuzzMatrix(tempDir.resolve("fuzz.db"));
      verifyEndToEndEquipDaoAndSnapshot(
          tempDir.resolve("e2e_full.db"), tempDir.resolve("e2e_res"));
      verifyMinimalSchemaEndToEndEquipDao(tempDir.resolve("e2e_minimal_no_flag.db"));
      System.out.println("PASS L063_EquipmentSwapStatFuzzTest");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyPurePredicateMatrix() {
    require(!L063_EquipmentIdentificationGuard.isIdentified("False", ""), "False+empty must reject");
    require(!L063_EquipmentIdentificationGuard.isIdentified("false", null), "false+null must reject");
    require(!L063_EquipmentIdentificationGuard.isIdentified(" FALSE ", "   "), "FALSE+blank must reject");
    require(!L063_EquipmentIdentificationGuard.isIdentified("False", "p3:SDB-identif"), "prefix spoof must reject");
    require(!L063_EquipmentIdentificationGuard.isIdentified("False", "other"), "unrelated option must reject");
    require(L063_EquipmentIdentificationGuard.isIdentified("False", MARKER), "False+marker must pass");
    require(L063_EquipmentIdentificationGuard.isIdentified("false", "tag|" + MARKER), "False+compound marker must pass");
    require(L063_EquipmentIdentificationGuard.isIdentified("True", ""), "True+empty must pass");
    require(L063_EquipmentIdentificationGuard.isIdentified("true", null), "true+null must pass");
    require(L063_EquipmentIdentificationGuard.isIdentified("", ""), "blank flag must pass");
    require(L063_EquipmentIdentificationGuard.isIdentified(null, null), "null flag must pass");
  }

  private static void verifyFullSchemaGuard(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString());
        Connection conn = db.open()) {
      seedFullSchema(conn);
      verifyUnidentifiedLegendSwordBlocked(conn);
      verifyIdentifiedAndExemptAllowed(conn);
      verifyMissingOrForeignInventoryRejected(conn);
    }
  }

  private static void seedFullSchema(Connection conn) throws Exception {
    exec(conn,
        "CREATE TABLE ItemInfo("
            + "row_id INTEGER PRIMARY KEY,"
            + "Id TEXT NOT NULL,"
            + "EquipInfo_EquipPart TEXT,"
            + "EquipInfo_Identified TEXT,"
            + "attack_power REAL DEFAULT 0.0)",
        "CREATE TABLE character_inventory("
            + "id INTEGER PRIMARY KEY,"
            + "character_id INTEGER NOT NULL,"
            + "item_row_id INTEGER NOT NULL,"
            + "item_id TEXT NOT NULL,"
            + "equipped INTEGER NOT NULL DEFAULT 0,"
            + "option_choice TEXT)",
        "INSERT INTO ItemInfo VALUES(101,'UnidLegendSword','MAIN_WEAPON','False',5000.0)",
        "INSERT INTO ItemInfo VALUES(102,'IdedLegendSword','MAIN_WEAPON','True',1200.0)",
        "INSERT INTO ItemInfo VALUES(103,'StarterBlade','MAIN_WEAPON','',150.0)",
        "INSERT INTO ItemInfo VALUES(104,'NullFlagBlade','MAIN_WEAPON',NULL,150.0)",
        "INSERT INTO character_inventory VALUES(1001,1,101,'UnidLegendSword',0,'')",
        "INSERT INTO character_inventory VALUES(1002,1,101,'UnidLegendSword',0,NULL)",
        "INSERT INTO character_inventory VALUES(1003,1,102,'IdedLegendSword',0,'')",
        "INSERT INTO character_inventory VALUES(1004,1,103,'StarterBlade',0,'')",
        "INSERT INTO character_inventory VALUES(1005,1,104,'NullFlagBlade',0,NULL)");
  }

  private static void verifyUnidentifiedLegendSwordBlocked(Connection conn) throws Exception {
    assertEquipRejected(conn, 1L, 1001L, "UnidLegendSword empty option_choice");
    assertEquipRejected(conn, 1L, 1002L, "UnidLegendSword NULL option_choice");
    require(
        !L063_EquipmentIdentificationGuard.isSnapshotItemIdentified(conn, 1001L),
        "snapshot must filter unidentified UnidLegendSword (empty option_choice)");
    require(
        !L063_EquipmentIdentificationGuard.isSnapshotItemIdentified(conn, 1002L),
        "snapshot must filter unidentified UnidLegendSword (NULL option_choice)");
  }

  private static void verifyIdentifiedAndExemptAllowed(Connection conn) throws Exception {
    exec(conn, "UPDATE character_inventory SET option_choice='" + MARKER + "' WHERE id=1001");
    L063_EquipmentIdentificationGuard.requireIdentifiedForEquip(conn, 1L, 1001L);
    require(
        L063_EquipmentIdentificationGuard.isSnapshotItemIdentified(conn, 1001L),
        "identified UnidLegendSword must pass snapshot filter");

    L063_EquipmentIdentificationGuard.requireIdentifiedForEquip(conn, 1L, 1003L);
    require(
        L063_EquipmentIdentificationGuard.isSnapshotItemIdentified(conn, 1003L),
        "EquipInfo_Identified=True must pass snapshot filter");

    L063_EquipmentIdentificationGuard.requireIdentifiedForEquip(conn, 1L, 1004L);
    L063_EquipmentIdentificationGuard.requireIdentifiedForEquip(conn, 1L, 1005L);
    require(
        L063_EquipmentIdentificationGuard.isSnapshotItemIdentified(conn, 1004L),
        "blank EquipInfo_Identified must pass snapshot filter");
    require(
        L063_EquipmentIdentificationGuard.isSnapshotItemIdentified(conn, 1005L),
        "NULL EquipInfo_Identified must pass snapshot filter");
  }

  private static void verifyMissingOrForeignInventoryRejected(Connection conn) throws Exception {
    assertEquipRejected(conn, 2L, 1001L, "foreign character_id must fail closed");
    assertEquipRejected(conn, 1L, 9999L, "non-existent inventory_id must fail closed");
    require(
        !L063_EquipmentIdentificationGuard.isSnapshotItemIdentified(conn, 9999L),
        "non-existent snapshot inventory_id must fail closed");
  }

  private static void verifyMinimalSchemaCompatibility(Path dbPath, boolean includeFlagColumn)
      throws Exception {
    try (Database db = new Database(dbPath.toString());
        Connection conn = db.open()) {
      String itemTable = includeFlagColumn
          ? "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,EquipInfo_Identified TEXT)"
          : "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT)";
      String invTable = includeFlagColumn
          ? "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id INTEGER,item_row_id INTEGER,item_id TEXT)"
          : "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id INTEGER,item_row_id INTEGER,item_id TEXT,option_choice TEXT)";
      exec(conn, itemTable, invTable);
      if (includeFlagColumn) {
        exec(conn,
            "INSERT INTO ItemInfo VALUES(1,'LegacySword','False')",
            "INSERT INTO character_inventory VALUES(10,1,1,'LegacySword')");
      } else {
        exec(conn,
            "INSERT INTO ItemInfo VALUES(1,'LegacySword')",
            "INSERT INTO character_inventory VALUES(10,1,1,'LegacySword','')");
      }
      L063_EquipmentIdentificationGuard.requireIdentifiedForEquip(conn, 1L, 10L);
      require(
          L063_EquipmentIdentificationGuard.isSnapshotItemIdentified(conn, 10L),
          "minimal test schema missing identification columns must default-allow");
    }
  }

  private static void verifyDeterministicFuzzMatrix(Path dbPath) throws Exception {
    String[] flags = {"False", "false", "FALSE", " fAlSe ", "True", "true", "", null};
    String[] choices = {"", null, "   ", "p3:SDB-identif", "junk", MARKER, "k=1|" + MARKER};
    Random rng = new Random(63063L);
    int totalUnidentified = 0;
    int blockedUnidentified = 0;
    int totalAllowed = 0;

    try (Database db = new Database(dbPath.toString());
        Connection conn = db.open()) {
      exec(conn,
          "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,EquipInfo_Identified TEXT)",
          "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id INTEGER,item_row_id INTEGER,item_id TEXT,option_choice TEXT)");
      for (int i = 1; i <= 200; i++) {
        String flag = flags[rng.nextInt(flags.length)];
        String choice = choices[rng.nextInt(choices.length)];
        insertFuzzRow(conn, i, flag, choice);
        boolean shouldPass = isExpectedPass(flag, choice);
        if (shouldPass) {
          L063_EquipmentIdentificationGuard.requireIdentifiedForEquip(conn, 7L, i);
          require(
              L063_EquipmentIdentificationGuard.isSnapshotItemIdentified(conn, i),
              "fuzz allowed case rejected by snapshot: id=" + i);
          totalAllowed++;
        } else {
          totalUnidentified++;
          assertEquipRejected(conn, 7L, i, "fuzz unidentified case id=" + i);
          require(
              !L063_EquipmentIdentificationGuard.isSnapshotItemIdentified(conn, i),
              "fuzz unidentified case leaked into snapshot: id=" + i);
          blockedUnidentified++;
        }
      }
    }
    require(totalUnidentified > 0 && blockedUnidentified == totalUnidentified,
        "fuzz matrix must block 100% of unidentified items");
    require(totalAllowed > 0, "fuzz matrix must cover allowed cases");
  }

  private static void insertFuzzRow(Connection conn, int id, String flag, String choice)
      throws Exception {
    try (PreparedStatement itemStmt =
            conn.prepareStatement("INSERT INTO ItemInfo VALUES(?,?,?)");
        PreparedStatement invStmt =
            conn.prepareStatement("INSERT INTO character_inventory VALUES(?,?,?,?,?)")) {
      itemStmt.setInt(1, id);
      itemStmt.setString(2, "FuzzWeapon_" + id);
      itemStmt.setString(3, flag);
      itemStmt.executeUpdate();
      invStmt.setInt(1, id);
      invStmt.setLong(2, 7L);
      invStmt.setInt(3, id);
      invStmt.setString(4, "FuzzWeapon_" + id);
      invStmt.setString(5, choice);
      invStmt.executeUpdate();
    }
  }

  private static boolean isExpectedPass(String flag, String choice) {
    if (flag == null || !"false".equalsIgnoreCase(flag.trim())) {
      return true;
    }
    return choice != null && choice.contains(MARKER);
  }

  private static void assertEquipRejected(
      Connection conn, long characterId, long inventoryId, String label) throws Exception {
    try {
      L063_EquipmentIdentificationGuard.requireIdentifiedForEquip(conn, characterId, inventoryId);
    } catch (IllegalArgumentException expected) {
      require(
          EXPECTED_MSG.equals(expected.getMessage()),
          label + " wrong error message: " + expected.getMessage());
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException for: " + label);
  }

  private static void verifyEndToEndEquipDaoAndSnapshot(Path dbPath, Path resourceRoot)
      throws Exception {
    Files.createDirectories(resourceRoot);
    try (Database db = new Database(dbPath.toString())) {
      seedEndToEndSchema(db, true);
      EquipmentActionDao actionDao = new EquipmentActionDao(db);
      EquipmentDao equipmentDao = new EquipmentDao(db, resourceRoot.toString());
      verifyEndToEndEquipRejectionAndExempts(db, actionDao);
      verifyEndToEndIdentifiedAndDirtySnapshot(db, actionDao, equipmentDao);
    }
  }

  private static void verifyEndToEndEquipRejectionAndExempts(
      Database db, EquipmentActionDao actionDao) throws Exception {
    assertDaoEquipRejected(actionDao, 0, "E2E unidentified empty option_choice");
    assertDaoEquipRejected(actionDao, 1, "E2E unidentified NULL option_choice");
    require(scalar(db, "SELECT count(*) FROM character_equipment") == 0,
        "rejected unidentified equip must not insert character_equipment");
    require(scalar(db, "SELECT equipped FROM character_inventory WHERE id=1001") == 0
            && scalar(db, "SELECT equipped FROM character_inventory WHERE id=1002") == 0,
        "rejected unidentified equip must keep equipped=0");

    actionDao.change(1L, new EquipmentActionCodec.Request("BASIC", 0, "EQUIPMENT_TAB", 2), true);
    require(scalar(db, "SELECT instance_id FROM character_equipment WHERE slot='MAIN_WEAPON'") == 1003L,
        "EquipInfo_Identified=True must equip normally");
    assertDaoEquipRejected(actionDao, 0, "E2E swap with unidentified must reject atomically");
    require(scalar(db, "SELECT instance_id FROM character_equipment WHERE slot='MAIN_WEAPON'") == 1003L
            && scalar(db, "SELECT equipped FROM character_inventory WHERE id=1003") == 1
            && scalar(db, "SELECT equipped FROM character_inventory WHERE id=1001") == 0,
        "failed unidentified swap must leave previous equipped item intact");

    actionDao.change(1L, new EquipmentActionCodec.Request("BASIC", 0, "EQUIPMENT_TAB", 3), true);
    require(scalar(db, "SELECT instance_id FROM character_equipment WHERE slot='MAIN_WEAPON'") == 1004L,
        "blank EquipInfo_Identified must equip normally");
    actionDao.change(1L, new EquipmentActionCodec.Request("BASIC", 0, "EQUIPMENT_TAB", 4), true);
    require(scalar(db, "SELECT instance_id FROM character_equipment WHERE slot='MAIN_WEAPON'") == 1005L,
        "NULL EquipInfo_Identified must equip normally");
  }

  private static void verifyEndToEndIdentifiedAndDirtySnapshot(
      Database db, EquipmentActionDao actionDao, EquipmentDao equipmentDao) throws Exception {
    execDb(db, "UPDATE character_inventory SET option_choice='" + MARKER + "' WHERE id=1001");
    actionDao.change(1L, new EquipmentActionCodec.Request("BASIC", 0, "EQUIPMENT_TAB", 0), true);
    require(scalar(db, "SELECT instance_id FROM character_equipment WHERE slot='MAIN_WEAPON'") == 1001L
            && scalar(db, "SELECT equipped FROM character_inventory WHERE id=1001") == 1,
        "identified item must equip cleanly");
    EquipmentSnapshot identifiedSnap = equipmentDao.snapshot(1L);
    require(identifiedSnap.items().size() == 1
            && identifiedSnap.items().get(0).inventoryId() == 1001L,
        "snapshot must include identified equipped item 1001");

    execDb(db,
        "UPDATE character_inventory SET equipped=0,slot_index=0 WHERE id=1001",
        "UPDATE character_inventory SET equipped=1,slot_index=-1 WHERE id=1002",
        "UPDATE character_equipment SET equip_id=101,instance_id=1002 WHERE character_id=1 AND slot='MAIN_WEAPON'");
    EquipmentSnapshot dirtySnap = equipmentDao.snapshot(1L);
    require(dirtySnap.items().isEmpty(),
        "snapshot layer must defensively filter legacy unidentified equipped item 1002");
  }

  private static void verifyMinimalSchemaEndToEndEquipDao(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedEndToEndSchema(db, false);
      EquipmentActionDao actionDao = new EquipmentActionDao(db);
      var change = actionDao.change(
          1L, new EquipmentActionCodec.Request("BASIC", 0, "EQUIPMENT_TAB", 0), true);
      require(change.equippedInstance() == 1001L,
          "minimal schema missing EquipInfo_Identified must allow equip via EquipmentActionDao");
      require(scalar(db, "SELECT instance_id FROM character_equipment WHERE slot='MAIN_WEAPON'") == 1001L
              && scalar(db, "SELECT equipped FROM character_inventory WHERE id=1001") == 1,
          "minimal schema equip must persist equipped state");
    }
  }

  private static void seedEndToEndSchema(Database db, boolean includeIdentifiedColumn)
      throws Exception {
    String idCol = includeIdentifiedColumn ? ",EquipInfo_Identified TEXT" : "";
    execDb(db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY,class_id INTEGER,level INTEGER)",
        "CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY,Id TEXT,ClassType INTEGER,EquipCategories TEXT)",
        "CREATE TABLE character_inventory_expansion(character_id INTEGER,paid_expand_level INTEGER)",
        "CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INTEGER,SlotSize INTEGER,CashInventoryNumber INTEGER,src_file TEXT)",
        "CREATE TABLE inventory_tab_map(code TEXT,scope TEXT,tab_value INTEGER)",
        "CREATE TABLE equipment_slot_map(slot TEXT PRIMARY KEY,required_unlock TEXT,inventory_tab TEXT,equip_tab TEXT,slot_index INTEGER,tab_index INTEGER,enabled INTEGER)",
        "CREATE TABLE character_quest_equip_unlock(character_id INTEGER,equip_part TEXT,PRIMARY KEY(character_id,equip_part))",
        "CREATE TABLE equipment_level_status(level INTEGER,status_key TEXT,factor REAL)",
        "CREATE TABLE item_status_by_level(level INTEGER PRIMARY KEY,attack_power REAL)",
        "CREATE TABLE weapon_display_config(equip_id INTEGER PRIMARY KEY,panel_attack_power REAL)",
        "CREATE TABLE equipment_instance_status(instance_id INTEGER,kind TEXT,status_key TEXT,value REAL,source TEXT)",
        "CREATE TABLE item_detail(equip_id INTEGER PRIMARY KEY,item_def_id TEXT,item_level INTEGER,grade TEXT,attack_power REAL,src_file TEXT)",
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,src_file TEXT,BindType TEXT,"
            + "EquipInfo_EquipPart TEXT,EquipInfo_EquipCategory TEXT,EquipInfo_LimitLevel TEXT,"
            + "StatusCondition_key TEXT,EquipInfo_Status_key TEXT,EquipInfo_Status_value TEXT,"
            + "EquipInfo_BaseStatusId TEXT,EquipInfo_MaxDurability REAL" + idCol + ")",
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id INTEGER,tab INTEGER,"
            + "slot_index INTEGER,slot_key INTEGER,item_serial INTEGER,item_serial_hi INTEGER DEFAULT 0,"
            + "item_id TEXT,item_row_id INTEGER,grade TEXT DEFAULT 'LEGEND',durability REAL DEFAULT 100.0,"
            + "stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,enhance_level INTEGER DEFAULT 0,"
            + "option_choice TEXT)",
        "CREATE TABLE character_equipment(character_id INTEGER,slot TEXT,equip_id INTEGER,"
            + "instance_id INTEGER,source TEXT,updated_at TEXT DEFAULT CURRENT_TIMESTAMP,"
            + "PRIMARY KEY(character_id,slot))");
    seedEndToEndRows(db, includeIdentifiedColumn);
  }

  private static void seedEndToEndRows(Database db, boolean includeIdentifiedColumn)
      throws Exception {
    execDb(db,
        "INSERT INTO game_character VALUES(1,1,60)",
        "INSERT INTO ClassInfo VALUES(1,'WARRIOR',1,'SWORD')",
        "INSERT INTO InventoryExtendLevelInfo VALUES(1,32,0,'GeneralInfo_CN.xml')",
        "INSERT INTO inventory_tab_map VALUES('EQUIPMENT_TAB','ROLE',4)",
        "INSERT INTO equipment_slot_map VALUES('MAIN_WEAPON','','EQUIPMENT_TAB','BASIC',0,0,1)",
        "INSERT INTO item_detail VALUES"
            + "(101,'UnidLegendSword',60,'LEGEND',5000.0,NULL),"
            + "(102,'IdedLegendSword',60,'LEGEND',1200.0,NULL),"
            + "(103,'StarterBlade',60,'RARE',150.0,NULL),"
            + "(104,'NullFlagBlade',60,'RARE',150.0,NULL)");
    if (includeIdentifiedColumn) {
      execDb(db,
          "INSERT INTO ItemInfo VALUES"
              + "(101,'UnidLegendSword',NULL,'NONE','MAIN_WEAPON','SWORD','(1,70)','','AttackPower','5000.0',NULL,100.0,'False'),"
              + "(102,'IdedLegendSword',NULL,'NONE','MAIN_WEAPON','SWORD','(1,70)','','AttackPower','1200.0',NULL,100.0,'True'),"
              + "(103,'StarterBlade',NULL,'NONE','MAIN_WEAPON','SWORD','(1,70)','','AttackPower','150.0',NULL,100.0,''),"
              + "(104,'NullFlagBlade',NULL,'NONE','MAIN_WEAPON','SWORD','(1,70)','','AttackPower','150.0',NULL,100.0,NULL)");
    } else {
      execDb(db,
          "INSERT INTO ItemInfo VALUES"
              + "(101,'UnidLegendSword',NULL,'NONE','MAIN_WEAPON','SWORD','(1,70)','','AttackPower','5000.0',NULL,100.0)");
    }
    execDb(db,
        "INSERT INTO character_inventory(id,character_id,tab,slot_index,slot_key,item_serial,item_id,item_row_id,option_choice) VALUES"
            + "(1001,1,4,0,0,5001,'UnidLegendSword',101,''),"
            + "(1002,1,4,1,1,5002,'UnidLegendSword',101,NULL),"
            + "(1003,1,4,2,2,5003,'IdedLegendSword',102,''),"
            + "(1004,1,4,3,3,5004,'StarterBlade',103,''),"
            + "(1005,1,4,4,4,5005,'NullFlagBlade',104,NULL)");
  }

  private static void assertDaoEquipRejected(
      EquipmentActionDao actionDao, int bagSlot, String label) {
    try {
      actionDao.change(1L, new EquipmentActionCodec.Request("BASIC", 0, "EQUIPMENT_TAB", bagSlot), true);
    } catch (IllegalStateException failure) {
      Throwable cause = failure.getCause();
      require(cause instanceof IllegalArgumentException && EXPECTED_MSG.equals(cause.getMessage()),
          label + " unexpected cause: " + cause);
      return;
    }
    throw new AssertionError("Expected EquipmentActionDao rejection for: " + label);
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement();
        var rs = stmt.executeQuery(sql)) {
      require(rs.next(), "empty scalar query: " + sql);
      return rs.getLong(1);
    }
  }

  private static void execDb(Database db, String... statements) throws Exception {
    try (Connection conn = db.open()) {
      exec(conn, statements);
    }
  }

  private static void exec(Connection conn, String... statements) throws Exception {
    try (Statement stmt = conn.createStatement()) {
      for (String sql : statements) {
        stmt.execute(sql);
      }
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          throw new IllegalStateException("Failed to delete temp path: " + path, ignored);
        }
      });
    }
  }
}

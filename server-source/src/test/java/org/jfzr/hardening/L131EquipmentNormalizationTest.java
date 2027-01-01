// 【模块职责】回归验证装备归一化卸下分配空闲槽位、恢复分支槽位与定义行号同步及单次收敛契约。
// 【上游入口与下游输出】独立运行于临时 SQLite 测试库，驱动 EquipmentDao.snapshot 与 normalizeIfNeeded。
// 【线程模型与不变量】单线程隔离库执行；不修改真实存档，不依赖外部资源目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后编译并运行本类确认全部 5 项场景通过。
package org.jfzr.hardening;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Comparator;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.util.SlotKey;

public final class L131EquipmentNormalizationTest {
  private static final long CHAR_ID = 101L;
  private static final int EQUIP_TAB = 4;

  private L131EquipmentNormalizationTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l131-equipment-normalization-");
    try {
      verifyClearStaleEquippedAllocatesFreeBagSlots(tempDir.resolve("s1-stale-slots.db"));
      verifyReplacementUnequipsOldInstanceAndRejectsFullBag(tempDir.resolve("s2-replace.db"));
      verifyEnabledBranchSyncsSlotAndItemRowId(tempDir.resolve("s3-enabled-sync.db"));
      verifyNormalizationConvergesWithoutRepeatedWriteTxn(tempDir.resolve("s4-converge.db"));
      verifyMinimalSchemaWithoutTabMapAndItemInfo(tempDir.resolve("s5-minimal.db"));
      System.out.println("PASS: L131EquipmentNormalizationTest (all 5 scenarios passed)");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyClearStaleEquippedAllocatesFreeBagSlots(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedFullSchema(db, 6);
      execSql(
          db,
          "CREATE TABLE p3_worn(character_id INTEGER, instance INTEGER)",
          "CREATE TABLE p8_imprinting_slot(character_id INTEGER, slot_type INTEGER,"
              + " imprinting_id TEXT, imprinting_grade INTEGER, instance_id INTEGER)",
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
              + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,"
              + "enhance_level) VALUES"
              + "(101,101," + SlotKey.of(0) + ",0,1001,1,'Bag_A',10,'LOW',100.0,1,0,4,0),"
              + "(102,101," + SlotKey.of(2) + ",2,1002,1,'Bag_B',10,'LOW',100.0,1,0,4,0),"
              + "(201,101,0,-1,2001,1,'Orphan_NegSlot',10,'LOW',100.0,1,1,4,0),"
              + "(202,101,0,-1,2002,1,'Orphan_UnregTab',10,'LOW',100.0,1,1,0,0),"
              + "(203,101,0,5,2003,1,'Orphan_ValidPosSlot',10,'LOW',100.0,1,1,4,0),"
              + "(204,101,0,2,2004,1,'Orphan_ConflictPosSlot',10,'LOW',100.0,1,1,4,0),"
              + "(205,101,0,-1,2005,1,'Worn_Fashion',10,'LOW',100.0,1,1,4,0),"
              + "(206,101,0,-1,2006,1,'Worn_Imprint',10,'LOW',100.0,1,1,4,0)",
          "INSERT INTO p3_worn(character_id,instance) VALUES(101,205)",
          "INSERT INTO p8_imprinting_slot(character_id,slot_type,imprinting_id,imprinting_grade,"
              + "instance_id) VALUES(101,0,'Worn_Imprint',0,206)");

      new EquipmentDao(db, "").snapshot(CHAR_ID);

      assertBagRow(db, 201L, 0, EQUIP_TAB, 1, "S1: 首个负槽孤立行应落入空闲槽位 1");
      assertBagRow(db, 202L, 0, EQUIP_TAB, 3, "S1: 未注册页签孤立行应落入 EQUIPMENT_TAB 空闲槽位 3");
      assertBagRow(db, 203L, 0, EQUIP_TAB, 5, "S1: 合法且无冲突正槽孤立行应保留原槽位 5 并同步 slot_key");
      assertBagRow(db, 204L, 0, EQUIP_TAB, 4, "S1: 与现有背包冲突的正槽孤立行应重分配至空闲槽位 4");
      require(
          queryInt(db, "SELECT equipped FROM character_inventory WHERE id=205") == 1,
          "S1: p3_worn 时装行应保持 equipped=1");
      require(
          queryInt(db, "SELECT equipped FROM character_inventory WHERE id=206") == 1,
          "S1: p8_imprinting_slot 刻印行应保持 equipped=1");
      require(
          queryInt(
                  db,
                  "SELECT COUNT(*) FROM character_inventory"
                      + " WHERE character_id=101 AND equipped=0 AND slot_index<0")
              == 0,
          "S1: 归一化后不得存在任何 equipped=0 且 slot_index<0 的幽灵行");
    }
  }

  private static void verifyReplacementUnequipsOldInstanceAndRejectsFullBag(Path dbPath)
      throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedFullSchema(db, 4);
      execSql(
          db,
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
              + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,"
              + "enhance_level) VALUES"
              + "(300,101," + SlotKey.of(0) + ",0,3000,1,'Bag_Occupied',10,'LOW',100.0,1,0,4,0),"
              + "(301,101,0,-1,3001,1,'Old_Dagger',99,'LOW',100.0,1,1,4,0)",
          "INSERT INTO character_equipment(character_id,slot,equip_id,instance_id,source)"
              + " VALUES(101,'MAIN_WEAPON',10,301,'legacy')");

      new EquipmentDao(db, "").snapshot(CHAR_ID);

      long newInstanceId =
          queryLong(
              db,
              "SELECT instance_id FROM character_equipment"
                  + " WHERE character_id=101 AND slot='MAIN_WEAPON'");
      require(newInstanceId > 0L && newInstanceId != 301L, "S2A: 应替换失效旧实例并绑定新实例");
      assertEquippedRow(db, newInstanceId, 10L, "S2A: 新替换实例应处于穿戴态且 item_row_id=10");
      assertBagRow(db, 301L, 0, EQUIP_TAB, 1, "S2A: 被替换旧实例应获得空闲槽位 1 而非负槽幽灵行");
    }

    Path fullBagDb = dbPath.resolveSibling("s2-full-bag.db");
    try (Database db = new Database(fullBagDb.toString())) {
      seedFullSchema(db, 2);
      execSql(
          db,
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
              + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,"
              + "enhance_level) VALUES"
              + "(310,101," + SlotKey.of(0) + ",0,3100,1,'Bag_Slot0',10,'LOW',100.0,1,0,4,0),"
              + "(311,101," + SlotKey.of(1) + ",1,3101,1,'Bag_Slot1',10,'LOW',100.0,1,0,4,0),"
              + "(312,101,0,-1,3102,1,'Old_Dagger',99,'LOW',100.0,1,1,4,0)",
          "INSERT INTO character_equipment(character_id,slot,equip_id,instance_id,source)"
              + " VALUES(101,'MAIN_WEAPON',10,312,'legacy')");

      boolean threwExpected = false;
      try {
        new EquipmentDao(db, "").snapshot(CHAR_ID);
      } catch (IllegalStateException ex) {
        Throwable cause = ex.getCause();
        threwExpected =
            cause instanceof IllegalStateException
                && "Equipment bag has no free slot for stale equipped item"
                    .equals(cause.getMessage());
      }
      require(threwExpected, "S2B: 背包满时替换旧实例必须抛出预期 IllegalStateException");
      require(
          queryLong(
                  db,
                  "SELECT instance_id FROM character_equipment"
                      + " WHERE character_id=101 AND slot='MAIN_WEAPON'")
              == 312L,
          "S2B: 事务回滚后 character_equipment.instance_id 必须保持原值 312");
      require(
          queryInt(db, "SELECT equipped FROM character_inventory WHERE id=312") == 1
              && queryInt(db, "SELECT slot_index FROM character_inventory WHERE id=312") == -1,
          "S2B: 事务回滚后旧实例 312 应保持原穿戴状态");
      require(
          queryInt(
                  db,
                  "SELECT COUNT(*) FROM character_inventory"
                      + " WHERE character_id=101 AND equipped=0 AND slot_index<0")
              == 0,
          "S2B: 背包满回滚后严禁产出 equipped=0, slot_index=-1 幽灵行");
    }
  }

  private static void verifyEnabledBranchSyncsSlotAndItemRowId(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedFullSchema(db, 8);
      execSql(
          db,
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
              + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,"
              + "enhance_level) VALUES"
              + "(401,101," + SlotKey.of(2) + ",2,0,0,'Starter_Blade',999,'LOW',100.0,1,0,4,0)",
          "INSERT INTO character_equipment(character_id,slot,equip_id,instance_id,source)"
              + " VALUES(101,'MAIN_WEAPON',10,401,'legacy')");

      new EquipmentDao(db, "").snapshot(CHAR_ID);

      assertEquippedRow(db, 401L, 10L, "S3: if(enabled) 恢复分支必须同步归位 slot_index=-1, slot_key=0 并校准 item_row_id=10");
      require(
          queryLong(db, "SELECT item_serial FROM character_inventory WHERE id=401") != 0L,
          "S3: 恢复分支仍须补齐非零 item_serial");
    }
  }

  private static void verifyNormalizationConvergesWithoutRepeatedWriteTxn(Path dbPath)
      throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedFullSchema(db, 8);
      execSql(
          db,
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
              + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,"
              + "enhance_level) VALUES"
              + "(501,101," + SlotKey.of(1) + ",1,5001,1,'Starter_Blade',777,'LOW',100.0,1,1,4,0)",
          "INSERT INTO character_equipment(character_id,slot,equip_id,instance_id,source)"
              + " VALUES(101,'MAIN_WEAPON',10,501,'legacy')");

      EquipmentDao firstDao = new EquipmentDao(db, "");
      firstDao.snapshot(CHAR_ID);
      assertEquippedRow(db, 501L, 10L, "S4: 首次 snapshot 应完成 item_row_id 与槽位归位");

      // 安装防写触发器，确保第二次冷缓存 snapshot 不触发任何表写入。
      execSql(
          db,
          "CREATE TRIGGER no_inv_update BEFORE UPDATE ON character_inventory"
              + " BEGIN SELECT RAISE(ABORT, 'UNEXPECTED_INV_UPDATE'); END",
          "CREATE TRIGGER no_eq_update BEFORE UPDATE ON character_equipment"
              + " BEGIN SELECT RAISE(ABORT, 'UNEXPECTED_EQ_UPDATE'); END");

      EquipmentDao secondDao = new EquipmentDao(db, "");
      secondDao.snapshot(CHAR_ID);

      // 直接在拦截 BEGIN IMMEDIATE 的代理连接上调用 normalizeIfNeeded，验证零 WriteTxn 开启。
      Method normalize =
          Class.forName("org.jfzr.data.dao.EquipmentLoadoutSnapshot")
              .getDeclaredMethod("normalizeIfNeeded", EquipmentDao.class, Connection.class, long.class);
      normalize.setAccessible(true);
      try (Connection raw = db.open()) {
        Connection noWriteTxnConn = guardAgainstWriteTxn(raw);
        normalize.invoke(null, secondDao, noWriteTxnConn, CHAR_ID);
      }
    }
  }

  private static void verifyMinimalSchemaWithoutTabMapAndItemInfo(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      execSql(
          db,
          "CREATE TABLE character_equipment(character_id INTEGER NOT NULL, slot TEXT NOT NULL,"
              + " equip_id INTEGER NOT NULL, instance_id INTEGER, source TEXT,"
              + " PRIMARY KEY(character_id, slot))",
          "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + " character_id INTEGER NOT NULL, slot_key INTEGER NOT NULL DEFAULT 0,"
              + " slot_index INTEGER NOT NULL DEFAULT 0, item_serial INTEGER NOT NULL DEFAULT 0,"
              + " item_serial_hi INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL,"
              + " item_row_id INTEGER NOT NULL DEFAULT 0, grade TEXT,"
              + " durability REAL NOT NULL DEFAULT 100.0, stack_count INTEGER NOT NULL DEFAULT 1,"
              + " equipped INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL DEFAULT 0,"
              + " enhance_level INTEGER NOT NULL DEFAULT 0)",
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
              + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,"
              + "enhance_level) VALUES"
              + "(601,101,0,-1,6001,1,'Minimal_Orphan',0,'LOW',100.0,1,1,0,0)");

      new EquipmentDao(db, "").snapshot(CHAR_ID);

      assertBagRow(db, 601L, 0, 0, 0, "S5: 无配置表的精简库应回退默认容量并分配合法槽位 0");
    }
  }

  private static Connection guardAgainstWriteTxn(Connection delegate) {
    return (Connection)
        Proxy.newProxyInstance(
            Connection.class.getClassLoader(),
            new Class<?>[] {Connection.class},
            (proxy, method, args) -> {
              Object result = method.invoke(delegate, args);
              if ("createStatement".equals(method.getName()) && result instanceof Statement st) {
                return wrapStatementNoWriteTxn(st);
              }
              return result;
            });
  }

  private static Statement wrapStatementNoWriteTxn(Statement delegate) {
    return (Statement)
        Proxy.newProxyInstance(
            Statement.class.getClassLoader(),
            new Class<?>[] {Statement.class},
            (proxy, method, args) -> {
              if (args != null
                  && args.length > 0
                  && args[0] instanceof String sql
                  && sql.toUpperCase().contains("BEGIN IMMEDIATE")) {
                throw new AssertionError("第二次 normalizeIfNeeded 不应开启 WriteTxn: " + sql);
              }
              return method.invoke(delegate, args);
            });
  }

  private static void seedFullSchema(Database db, int bagCapacity) throws Exception {
    execSql(
        db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY,class_id INTEGER DEFAULT 1,"
            + "level INTEGER DEFAULT 1,delete_at TEXT)",
        "INSERT INTO game_character(id,class_id,level,delete_at) VALUES(101,1,1,NULL)",
        "CREATE TABLE character_inventory_expansion(character_id INTEGER,paid_expand_level INTEGER)",
        "CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INTEGER,SlotSize INTEGER,"
            + "CashInventoryNumber INTEGER,src_file TEXT)",
        "INSERT INTO InventoryExtendLevelInfo VALUES(1," + bagCapacity + ",0,'GeneralInfo_CN.xml')",
        "CREATE TABLE inventory_tab_map(code TEXT,scope TEXT,tab_value INTEGER)",
        "INSERT INTO inventory_tab_map VALUES('EQUIPMENT_TAB','ROLE'," + EQUIP_TAB + ")",
        "CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY,Id TEXT,ClassType INTEGER,"
            + "ActionListId TEXT,DefaultEquipment_key TEXT,DefaultEquipment_value_key TEXT,"
            + "EquipCategories TEXT)",
        "INSERT INTO ClassInfo(row_id,Id,ClassType,ActionListId,DefaultEquipment_key,"
            + "DefaultEquipment_value_key,EquipCategories) VALUES"
            + "(1,'WARRIOR',1,'WARRIOR','MAIN_WEAPON','Starter_Blade','WEAPON')",
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,src_file TEXT,"
            + "MaxStackCount INTEGER DEFAULT 1,EquipInfo_Status_key TEXT,"
            + "EquipInfo_Status_value TEXT,EquipInfo_BaseStatusId TEXT,"
            + "EquipInfo_MaxDurability TEXT,EquipInfo_EquipPart TEXT,"
            + "EquipInfo_EquipCategory TEXT,EquipInfo_LimitLevel TEXT)",
        "INSERT INTO ItemInfo(row_id,Id,src_file,EquipInfo_MaxDurability,EquipInfo_EquipPart,"
            + "EquipInfo_EquipCategory,EquipInfo_LimitLevel) VALUES"
            + "(10,'Starter_Blade','','100','MAIN_WEAPON','WEAPON','(1,99)')",
        "CREATE TABLE item_detail(equip_id INTEGER PRIMARY KEY,item_def_id TEXT,"
            + "item_level INTEGER,grade TEXT,attack_power REAL,src_file TEXT)",
        "INSERT INTO item_detail(equip_id,item_def_id,item_level,grade,attack_power,src_file)"
            + " VALUES(10,'Starter_Blade',1,'LOW',50.0,'')",
        "CREATE TABLE weapon_display_config(equip_id INTEGER PRIMARY KEY,panel_attack_power REAL)",
        "CREATE TABLE equipment_level_status(level INTEGER,status_key TEXT,factor REAL)",
        "CREATE TABLE item_status_by_level(level INTEGER,attack_power REAL)",
        "CREATE TABLE equipment_instance_status(instance_id INTEGER,kind TEXT,status_key TEXT,"
            + "value REAL,source TEXT)",
        "CREATE TABLE character_equipment(character_id INTEGER NOT NULL,slot TEXT NOT NULL,"
            + "equip_id INTEGER NOT NULL,instance_id INTEGER,source TEXT,"
            + "PRIMARY KEY(character_id, slot))",
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "character_id INTEGER NOT NULL,slot_key INTEGER NOT NULL DEFAULT 0,"
            + "slot_index INTEGER NOT NULL DEFAULT 0,item_serial INTEGER NOT NULL DEFAULT 0,"
            + "item_serial_hi INTEGER NOT NULL DEFAULT 0,item_id TEXT NOT NULL,"
            + "item_row_id INTEGER NOT NULL DEFAULT 0,grade TEXT,"
            + "durability REAL NOT NULL DEFAULT 100.0,stack_count INTEGER NOT NULL DEFAULT 1,"
            + "equipped INTEGER NOT NULL DEFAULT 0,tab INTEGER NOT NULL DEFAULT 0,"
            + "enhance_level INTEGER NOT NULL DEFAULT 0)");
  }

  private static void assertBagRow(
      Database db, long id, int expectedEquipped, int expectedTab, int expectedSlot, String msg)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT equipped, tab, slot_index, slot_key FROM character_inventory WHERE id=?")) {
      ps.setLong(1, id);
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), msg + " (missing row id=" + id + ")");
        int equipped = rs.getInt(1);
        int tab = rs.getInt(2);
        int slot = rs.getInt(3);
        int slotKey = rs.getInt(4);
        int expectedSlotKey = SlotKey.of(expectedSlot);
        require(
            equipped == expectedEquipped
                && tab == expectedTab
                && slot == expectedSlot
                && slotKey == expectedSlotKey,
            msg
                + " expected=(equipped="
                + expectedEquipped
                + ",tab="
                + expectedTab
                + ",slot="
                + expectedSlot
                + ",key="
                + expectedSlotKey
                + ") actual=(equipped="
                + equipped
                + ",tab="
                + tab
                + ",slot="
                + slot
                + ",key="
                + slotKey
                + ")");
      }
    }
  }

  private static void assertEquippedRow(
      Database db, long id, long expectedItemRowId, String msg) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT equipped, slot_index, slot_key, item_row_id"
                    + " FROM character_inventory WHERE id=?")) {
      ps.setLong(1, id);
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), msg + " (missing row id=" + id + ")");
        int equipped = rs.getInt(1);
        int slot = rs.getInt(2);
        int slotKey = rs.getInt(3);
        long itemRowId = rs.getLong(4);
        require(
            equipped == 1 && slot == -1 && slotKey == 0 && itemRowId == expectedItemRowId,
            msg
                + " expected=(equipped=1,slot=-1,key=0,item_row_id="
                + expectedItemRowId
                + ") actual=(equipped="
                + equipped
                + ",slot="
                + slot
                + ",key="
                + slotKey
                + ",item_row_id="
                + itemRowId
                + ")");
      }
    }
  }

  private static void execSql(Database db, String... statements) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      for (String sql : statements) {
        st.execute(sql);
      }
    }
  }

  private static int queryInt(Database db, String sql) throws Exception {
    return (int) queryLong(db, sql);
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      require(rs.next(), "查询无结果: " + sql);
      return rs.getLong(1);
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
    try (var walk = Files.walk(root)) {
      for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}

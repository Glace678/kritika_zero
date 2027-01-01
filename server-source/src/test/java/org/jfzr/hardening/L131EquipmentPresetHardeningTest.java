// 【模块职责】回归验证普通装备预设分阶段卸下过期装备、离线预览过滤对齐与只读快照入口。
// 【上游入口与下游输出】独立运行于临时 SQLite 测试库，覆盖 EquipmentPresetDao、EquipmentDao 与 EquipmentPresetPreview。
// 【线程模型与不变量】单线程隔离库执行；不修改真实存档，只读测试路径验证不开启写事务且文件无改动。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改普通装备预设或快照读取后须运行本测试确认全部场景通过。
package org.jfzr.hardening;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.data.dao.EquipmentPresetDao;
import org.jfzr.data.dao.EquipmentPresetPreview;
import org.jfzr.data.dao.EquipmentSnapshot;

public final class L131EquipmentPresetHardeningTest {
  private static final long ACCOUNT_ID = 7L;
  private static final long CHAR_ID = 101L;
  private static final String PRESET_FEATURE = "jfzr.p14.ordinaryEquipmentPresets";
  private static final SoloBalance SOLO_ON = new SoloBalance(true, 0, 0, 0, 1, 12, 0);

  private L131EquipmentPresetHardeningTest() {}

  public static void main(String[] args) throws Exception {
    String previousFeature = System.getProperty(PRESET_FEATURE);
    System.setProperty(PRESET_FEATURE, "true");
    Path tempDir = Files.createTempDirectory("l131-equipment-preset-");
    try {
      verifyFullBagExpiredUnequipAfterEquip(tempDir.resolve("s1-full-bag-staged.db"));
      verifyFullBagAllExpiredStillRollsBack(tempDir.resolve("s1b-full-bag-rollback.db"));
      verifyPreviewFiltersCrossTabAndNegativeSlot(tempDir.resolve("s2-preview-filter.db"));
      verifyReadOnlySnapshotAndPreviewPanel(
          tempDir.resolve("s3-readonly-snapshot.db"), tempDir.resolve("res"));
      System.out.println("PASS: L131EquipmentPresetHardeningTest (all 4 scenarios passed)");
    } finally {
      restoreProperty(PRESET_FEATURE, previousFeature);
      deleteRecursively(tempDir);
    }
  }

  private static void verifyFullBagExpiredUnequipAfterEquip(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString(), SOLO_ON)) {
      seedPresetSchema(db, 1);
      execSql(
          db,
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
              + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,"
              + "enhance_level,expire_time) VALUES"
              + "(101,101,0,-1,1001,0,'Blade_A',10,'LOW',100.0,1,1,0,0,'2099-12-31 23:59:59'),"
              + "(102,101,0,-1,2002,0,'Armor_B',11,'LOW',100.0,1,1,0,0,'2099-12-31 23:59:59')",
          "INSERT INTO character_equipment(character_id,slot,equip_id,instance_id,source) VALUES"
              + "(101,'MAIN_WEAPON',10,101,'seed'),"
              + "(101,'UPPER',11,102,'seed')");

      var owner = new EquipmentPresetDao.Owner(ACCOUNT_ID, CHAR_ID);
      var presetDao = new EquipmentPresetDao(db);
      presetDao.save(owner, 1);

      // 构造满包（容量=1，0 空位）：低编号槽位 0 的武器已过期，高编号槽位 1 的上衣已卸入背包 0 号格。
      execSql(
          db,
          "UPDATE character_inventory SET expire_time='2000-01-01 00:00:00' WHERE id=101",
          "DELETE FROM character_equipment WHERE character_id=101 AND slot='UPPER'",
          "UPDATE character_inventory SET equipped=0,slot_index=0,slot_key=0 WHERE id=102");

      var changes = presetDao.apply(owner, 1);
      require(changes.size() == 2, "S1: 预期先穿戴新装备再卸下过期装备共 2 次变更，实际=" + changes.size());
      require(
          queryInt(
                  db,
                  "SELECT COUNT(*) FROM character_equipment WHERE character_id=101"
                      + " AND slot='MAIN_WEAPON'")
              == 0,
          "S1: 过期主武器应被卸下");
      require(
          queryLong(
                  db,
                  "SELECT instance_id FROM character_equipment WHERE character_id=101"
                      + " AND slot='UPPER'")
              == 102L,
          "S1: 上衣应从背包穿戴到位");
      require(
          queryInt(db, "SELECT equipped FROM character_inventory WHERE id=101") == 0
              && queryInt(db, "SELECT slot_index FROM character_inventory WHERE id=101") == 0,
          "S1: 过期主武器应落入新腾出的背包 0 号槽位");
      require(
          queryInt(db, "SELECT equipped FROM character_inventory WHERE id=102") == 1
              && queryInt(db, "SELECT slot_index FROM character_inventory WHERE id=102") == -1,
          "S1: 新穿戴上衣应标记 equipped=1 且 slot_index=-1");
    }
  }

  private static void verifyFullBagAllExpiredStillRollsBack(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString(), SOLO_ON)) {
      seedPresetSchema(db, 1);
      execSql(
          db,
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
              + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,"
              + "enhance_level,expire_time) VALUES"
              + "(201,101,0,-1,3001,0,'Blade_A',10,'LOW',100.0,1,1,0,0,'2099-12-31 23:59:59'),"
              + "(202,101,0,0,3002,0,'Armor_B',11,'LOW',100.0,1,0,0,0,'2099-12-31 23:59:59')",
          "INSERT INTO character_equipment(character_id,slot,equip_id,instance_id,source) VALUES"
              + "(101,'MAIN_WEAPON',10,201,'seed')");

      var owner = new EquipmentPresetDao.Owner(ACCOUNT_ID, CHAR_ID);
      var presetDao = new EquipmentPresetDao(db);
      presetDao.save(owner, 1);
      execSql(db, "UPDATE character_inventory SET expire_time='2000-01-01 00:00:00' WHERE id=201");

      expectIllegalArgument(
          () -> presetDao.apply(owner, 1),
          "Equipment bag has no room for the saved layout",
          "S1b: 无新腾出背包格时卸下过期装备必须报空间不足并回滚");
      require(
          queryLong(
                  db,
                  "SELECT instance_id FROM character_equipment WHERE character_id=101"
                      + " AND slot='MAIN_WEAPON'")
              == 201L,
          "S1b: 空间不足回滚后原装备槽位必须保持不变");
    }
  }

  private static void verifyPreviewFiltersCrossTabAndNegativeSlot(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString(), SOLO_ON)) {
      seedPresetSchema(db, 4);
      execSql(
          db,
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
              + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,"
              + "enhance_level,expire_time) VALUES"
              + "(301,101,0,-1,5555,9,'Blade_A',10,'LOW',100.0,1,1,0,0,'2099-12-31 23:59:59')",
          "INSERT INTO character_equipment(character_id,slot,equip_id,instance_id,source) VALUES"
              + "(101,'MAIN_WEAPON',10,301,'seed')");

      var owner = new EquipmentPresetDao.Owner(ACCOUNT_ID, CHAR_ID);
      new EquipmentPresetDao(db).save(owner, 1);

      // 将目标装备放回 EQUIPMENT_TAB(0) 合法格，同时在其他页签(tab=1)、负槽(slot_index=-1)及多堆叠行塞入同序列残留行。
      execSql(
          db,
          "DELETE FROM character_equipment WHERE character_id=101 AND slot='MAIN_WEAPON'",
          "UPDATE character_inventory SET equipped=0,slot_index=1,slot_key=1 WHERE id=301",
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
              + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,"
              + "enhance_level,expire_time) VALUES"
              + "(302,101,0,0,5555,9,'Ghost_OtherTab',10,'LOW',100.0,1,0,1,0,NULL),"
              + "(303,101,0,-1,5555,9,'Ghost_NegSlot',10,'LOW',100.0,1,0,0,0,NULL),"
              + "(304,101,2,2,5555,9,'Ghost_Stack2',10,'LOW',100.0,2,0,0,0,NULL)");

      try (Connection connection = db.open()) {
        List<?> rows = invokePreviewOffline(connection, owner, 1);
        Object weaponRow = findPreviewRow(rows, "MAIN_WEAPON");
        String action = invokeRecordMethod(weaponRow, "action").toString();
        String desired = (String) invokeRecordMethod(weaponRow, "desired");
        require("EQUIP".equals(action), "S2: 跨页签/负槽/多堆叠同序列残留不得误判为 MISSING，实际=" + action);
        require("Blade_A".equals(desired), "S2: 预览应命中合法 EQUIPMENT_TAB 目标装备 Blade_A，实际=" + desired);
      }
    }
  }

  private static void verifyReadOnlySnapshotAndPreviewPanel(Path dbPath, Path resourceDir)
      throws Exception {
    seedFormulaFiles(resourceDir);
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedPresetSchema(db, 4);
      // 构造待归一化状态：i.item_row_id(999) <> e.equip_id(10) 且存在孤立 equipped=1 行(id=402)。
      execSql(
          db,
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
              + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,"
              + "enhance_level,expire_time) VALUES"
              + "(401,101,0,-1,8001,0,'Blade_A',999,'LOW',100.0,1,1,0,0,'2099-12-31 23:59:59'),"
              + "(402,101,0,-1,8002,0,'Orphan_Item',0,'LOW',100.0,1,1,0,0,NULL)",
          "INSERT INTO character_equipment(character_id,slot,equip_id,instance_id,source) VALUES"
              + "(101,'MAIN_WEAPON',10,401,'legacy')",
          "PRAGMA wal_checkpoint(TRUNCATE)",
          "PRAGMA journal_mode=DELETE");
    }
    Files.deleteIfExists(dbPath.resolveSibling(dbPath.getFileName() + "-wal"));
    Files.deleteIfExists(dbPath.resolveSibling(dbPath.getFileName() + "-shm"));
    Files.deleteIfExists(dbPath.resolveSibling(dbPath.getFileName() + "-journal"));

    BasicFileAttributes before = Files.readAttributes(dbPath, BasicFileAttributes.class);
    try (Database roDb = Database.readOnlySnapshot(dbPath, SoloBalance.VANILLA)) {
      EquipmentDao dao = new EquipmentDao(roDb, resourceDir.toString());
      expectIllegalState(
          () -> dao.snapshot(CHAR_ID), "S3: 对照验证普通 snapshot 在只读库遇到待归一化行会触发写事务异常");

      EquipmentSnapshot roSnapshot = invokeSnapshotReadOnly(dao, CHAR_ID);
      require(
          roSnapshot.items().size() == 1
              && "Blade_A".equals(roSnapshot.items().get(0).definitionId()),
          "S3: snapshotReadOnly 应跳过归一化并正常返回已穿戴装备 Blade_A");
    }

    ServerConfig config = minimalConfig(dbPath, resourceDir);
    var owner = new EquipmentPresetDao.Owner(ACCOUNT_ID, CHAR_ID);
    Object panel = invokeReadPanel(dbPath, owner, config);
    require(panel != null, "S3: EquipmentPresetPreview.readPanel 在只读快照库上应正常返回面板");

    BasicFileAttributes after = Files.readAttributes(dbPath, BasicFileAttributes.class);
    require(
        before.size() == after.size() && before.lastModifiedTime().equals(after.lastModifiedTime()),
        "S3: 只读快照与预览路径不得修改磁盘 SQLite 文件");
  }

  private static void seedPresetSchema(Database db, int bagCapacity) throws Exception {
    execSql(
        db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY,account_id INTEGER NOT NULL,"
            + "class_id INTEGER NOT NULL,level INTEGER NOT NULL,delete_at TEXT)",
        "INSERT INTO game_character(id,account_id,class_id,level,delete_at) VALUES(101,7,1,60,NULL)",
        "CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY,Id TEXT,ClassType TEXT,"
            + "EquipCategories TEXT)",
        "INSERT INTO ClassInfo(row_id,Id,ClassType,EquipCategories) VALUES"
            + "(1,'WARRIOR','1','WEAPON|ARMOR')",
        "CREATE TABLE inventory_tab_map(tab_value INTEGER PRIMARY KEY,scope TEXT NOT NULL,"
            + "code TEXT NOT NULL)",
        "INSERT INTO inventory_tab_map(tab_value,scope,code) VALUES"
            + "(0,'ROLE','EQUIPMENT_TAB'),(1,'ROLE','CONSUMABLE_TAB')",
        "CREATE TABLE equipment_slot_map(slot TEXT PRIMARY KEY,equip_tab TEXT NOT NULL,"
            + "slot_index INTEGER NOT NULL,tab_index INTEGER NOT NULL,"
            + "inventory_tab TEXT NOT NULL,enabled INTEGER NOT NULL,required_unlock TEXT)",
        "INSERT INTO equipment_slot_map(slot,equip_tab,slot_index,tab_index,inventory_tab,"
            + "enabled,required_unlock) VALUES"
            + "('MAIN_WEAPON','BASIC',0,0,'EQUIPMENT_TAB',1,''),"
            + "('UPPER','BASIC',1,0,'EQUIPMENT_TAB',1,'')",
        "CREATE TABLE character_inventory_expansion(character_id INTEGER PRIMARY KEY,"
            + "paid_expand_level INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE InventoryExtendLevelInfo(src_file TEXT NOT NULL,ExpandLevel INTEGER NOT NULL,"
            + "SlotSize INTEGER NOT NULL,CashInventoryNumber INTEGER NOT NULL)",
        "INSERT INTO InventoryExtendLevelInfo(src_file,ExpandLevel,SlotSize,CashInventoryNumber)"
            + " VALUES('GeneralInfo_CN.xml',1,"
            + bagCapacity
            + ",0)");
    seedItemAndInventoryTables(db);
  }

  private static void seedItemAndInventoryTables(Database db) throws Exception {
    execSql(
        db,
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,src_file TEXT,"
            + "MaxStackCount INTEGER DEFAULT 1,EquipInfo_Status_key TEXT,"
            + "EquipInfo_Status_value TEXT,EquipInfo_BaseStatusId TEXT,"
            + "EquipInfo_MaxDurability TEXT,EquipInfo_EquipPart TEXT,"
            + "EquipInfo_EquipCategory TEXT,EquipInfo_LimitLevel TEXT,"
            + "StatusCondition_key TEXT DEFAULT '')",
        "INSERT INTO ItemInfo(row_id,Id,src_file,EquipInfo_MaxDurability,EquipInfo_EquipPart,"
            + "EquipInfo_EquipCategory,EquipInfo_LimitLevel) VALUES"
            + "(10,'Blade_A','','100','MAIN_WEAPON','WEAPON','(1,99)'),"
            + "(11,'Armor_B','','100','UPPER','ARMOR','(1,99)')",
        "CREATE TABLE item_detail(equip_id INTEGER PRIMARY KEY,item_def_id TEXT,"
            + "item_level INTEGER,grade TEXT,attack_power REAL,src_file TEXT)",
        "INSERT INTO item_detail(equip_id,item_def_id,item_level,grade,attack_power,src_file)"
            + " VALUES(10,'Blade_A',60,'LOW',120.0,''),(11,'Armor_B',60,'LOW',40.0,'')",
        "CREATE TABLE weapon_display_config(equip_id INTEGER PRIMARY KEY,panel_attack_power REAL)",
        "CREATE TABLE DefaultStatusData(row_id INTEGER PRIMARY KEY,Key TEXT,StatusType TEXT,"
            + "Range TEXT)",
        "INSERT INTO DefaultStatusData(row_id,Key,StatusType,Range) VALUES"
            + "(1,'AttackPower','FLOAT','')",
        "CREATE TABLE character_quest_permanent_stat(character_id INTEGER,status_key TEXT,"
            + "value REAL)",
        "CREATE TABLE equipment_level_status(level INTEGER,status_key TEXT,factor REAL)",
        "CREATE TABLE item_status_by_level(level INTEGER,attack_power REAL)",
        "CREATE TABLE equipment_instance_status(instance_id INTEGER,kind TEXT,status_key TEXT,"
            + "value REAL,source TEXT)",
        "CREATE TABLE character_equipment(character_id INTEGER NOT NULL,slot TEXT NOT NULL,"
            + "equip_id INTEGER NOT NULL,instance_id INTEGER,source TEXT,"
            + "updated_at TEXT DEFAULT CURRENT_TIMESTAMP,PRIMARY KEY(character_id,slot))",
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "character_id INTEGER NOT NULL,slot_key INTEGER NOT NULL DEFAULT 0,"
            + "slot_index INTEGER NOT NULL DEFAULT 0,item_serial INTEGER NOT NULL DEFAULT 0,"
            + "item_serial_hi INTEGER NOT NULL DEFAULT 0,item_id TEXT NOT NULL,"
            + "item_row_id INTEGER NOT NULL DEFAULT 0,grade TEXT,"
            + "durability REAL NOT NULL DEFAULT 100.0,stack_count INTEGER NOT NULL DEFAULT 1,"
            + "equipped INTEGER NOT NULL DEFAULT 0,tab INTEGER NOT NULL DEFAULT 0,"
            + "enhance_level INTEGER NOT NULL DEFAULT 0,option_choice TEXT DEFAULT '',"
            + "expire_time TEXT)");
  }

  private static void seedFormulaFiles(Path resourceDir) throws Exception {
    Files.createDirectories(resourceDir.resolve("Common/Database"));
    Path formulaDir = resourceDir.resolve("Common/Script/Formula");
    Files.createDirectories(formulaDir);
    Files.writeString(
        formulaDir.resolve("PlayerStatus.lua"),
        "PlayerStatus[\"WARRIOR\"][\"AttackPower\"].Basis = 100;\n"
            + "PlayerStatus[\"WARRIOR\"][\"AttackPower\"].Increment = 5;\n");
    Files.writeString(
        formulaDir.resolve("UpdateStatus.lua"),
        "local hasFloatStatusList = { \"AttackPower\" }\n"
            + "function CommonStatusInit(actor)\n"
            + "  actor:SetFloat(\"AttackPower\", 10);\n"
            + "end\n"
            + "function CalculatePlayerStatus(actor)\n"
            + "  actor:SetFloat(\"AttackPower\", 10);\n"
            + "end\n");
  }

  private static ServerConfig minimalConfig(Path dbPath, Path resourceDir) {
    return new ServerConfig(
        "127.0.0.1", 10001, 10002, 10003, dbPath.toString(), resourceDir.toString(),
        ServerConfig.FrameMode.FRAMED, 64, "TestWorld", "OK", "127.0.0.1", "INFO",
        false, 0, false, false, "", false, 60, 1, 1, 30, false, "", SoloBalance.VANILLA);
  }

  private static List<?> invokePreviewOffline(
      Connection connection, EquipmentPresetDao.Owner owner, int preset) throws Exception {
    return (List<?>) invokeDeclared(
        EquipmentPresetDao.class, null, "previewOffline",
        new Class<?>[] {Connection.class, EquipmentPresetDao.Owner.class, int.class},
        connection, owner, preset);
  }

  private static EquipmentSnapshot invokeSnapshotReadOnly(EquipmentDao dao, long characterId)
      throws Exception {
    return (EquipmentSnapshot) invokeDeclared(
        EquipmentDao.class, dao, "snapshotReadOnly", new Class<?>[] {long.class}, characterId);
  }

  private static Object invokeReadPanel(
      Path dbPath, EquipmentPresetDao.Owner owner, ServerConfig config) throws Exception {
    return invokeDeclared(
        EquipmentPresetPreview.class, null, "readPanel",
        new Class<?>[] {Path.class, EquipmentPresetDao.Owner.class, ServerConfig.class},
        dbPath, owner, config);
  }

  private static Object invokeDeclared(
      Class<?> owner, Object target, String name, Class<?>[] types, Object... args)
      throws Exception {
    Method method = owner.getDeclaredMethod(name, types);
    method.setAccessible(true);
    try {
      return method.invoke(target, args);
    } catch (InvocationTargetException wrapped) {
      Throwable cause = wrapped.getCause();
      if (cause instanceof Exception exception) {
        throw exception;
      }
      if (cause instanceof Error error) {
        throw error;
      }
      throw new RuntimeException(cause);
    }
  }

  private static Object findPreviewRow(List<?> rows, String expectedSlot) throws Exception {
    for (Object row : rows) {
      if (expectedSlot.equals(invokeDeclared(row.getClass(), row, "slot", new Class<?>[0]))) {
        return row;
      }
    }
    throw new AssertionError("未找到预览槽位: " + expectedSlot);
  }

  private static Object invokeRecordMethod(Object target, String name) throws Exception {
    return invokeDeclared(target.getClass(), target, name, new Class<?>[0]);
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

  private static void expectIllegalArgument(
      ThrowingRunnable action, String expectedMessage, String failureMessage) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      require(
          expectedMessage.equals(expected.getMessage()),
          failureMessage + "，实际异常=" + expected.getMessage());
      return;
    }
    throw new AssertionError("预期抛出 IllegalArgumentException: " + failureMessage);
  }

  private static void expectIllegalState(ThrowingRunnable action, String failureMessage)
      throws Exception {
    try {
      action.run();
    } catch (IllegalStateException expected) {
      return;
    }
    throw new AssertionError("预期抛出 IllegalStateException: " + failureMessage);
  }

  private static void restoreProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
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
      for (Path path : stream.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }
}

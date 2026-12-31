// 【模块职责】回归验证 EquipmentInstances 的 p8_imprinting_slot 排除与替换实例槽位契约。
// 【上游入口与下游输出】独立运行于临时 SQLite 测试库，覆盖 snapshot/ensureDefaults 归一化、孤立清理与替换筛选。
// 【线程模型与不变量】单线程隔离库执行；不修改真实存档，不依赖外部资产目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 EquipmentInstances.java 后须运行本测试确认全部 6 项场景通过。
package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.feature.Phase8GameplayRouter;

public final class L131ImprintingNormalizationTest {
  private static final long CHAR_ID = 101L;

  private L131ImprintingNormalizationTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l131-imprinting-normalization-");
    try {
      verifyImprintingPreservedDuringEquipmentNormalization(tempDir.resolve("s1-norm.db"));
      verifyImprintingPreservedWithOrphanCleanup(tempDir.resolve("s2-orphan.db"));
      verifyEnsureDefaultsPreservesImprinting(tempDir.resolve("s3-defaults.db"));
      verifyLegacyNullImprintingRowStillClearsOrphan(tempDir.resolve("s4-legacy-null.db"));
      verifyMinimalDbWithoutImprintingTable(tempDir.resolve("s5-minimal.db"));
      verifyReplacementFiltersAndClearsBagSlot(tempDir.resolve("s6-replacement.db"));
      System.out.println("PASS: L131ImprintingNormalizationTest (all 6 scenarios passed)");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyImprintingPreservedDuringEquipmentNormalization(Path dbPath)
      throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedFullEquipmentSchema(db, true);
      execSql(
          db,
          "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
              + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,"
              + "enhance_level) VALUES"
              + "(101,0,0,1001,0,'Imp_Small_A',0,'LOW',100.0,1,0,3,0),"
              + "(101,1,1,1002,0,'Imp_Small_B',0,'LOW',100.0,1,0,3,0)",
          "INSERT INTO character_equipment(character_id,slot,equip_id,instance_id,source)"
              + " VALUES(101,'MAIN_WEAPON',10,NULL,'legacy')");

      int slot = Phase8GameplayRouter.equipImprinting(db, CHAR_ID, 0, "Imp_Small_A", 0);
      require(slot == 0, "S1: 穿戴小印记 Imp_Small_A 应落入 0 号槽位");
      long impId =
          queryLong(
              db,
              "SELECT instance_id FROM p8_imprinting_slot WHERE character_id=101 AND slot_type=0");

      EquipmentDao dao = new EquipmentDao(db, "");
      dao.snapshot(CHAR_ID);

      long weaponInstance =
          queryLong(
              db,
              "SELECT instance_id FROM character_equipment WHERE character_id=101 AND"
                  + " slot='MAIN_WEAPON'");
      require(weaponInstance > 0L, "S1: 普通装备槽位应完成归一化并绑定实例");
      require(
          queryInt(db, "SELECT equipped FROM character_inventory WHERE id=" + impId) == 1,
          "S1: 并发普通装备归一化后已穿戴印记 equipped 必须保持为 1");

      verifyDisassembleComposeRejected(db);
      verifyReplaceAndUnequipWorks(db, impId);
    }
  }

  private static void verifyDisassembleComposeRejected(Database db) throws Exception {
    Phase8GameplayRouter.updateImprintingCoins(db, CHAR_ID, 100);
    expectIllegalArgument(
        () -> Phase8GameplayRouter.disassembleImprinting(db, CHAR_ID, "Imp_Small_A", 0, 1),
        "S1: 已穿戴印记不得被分解消耗");
    expectIllegalArgument(
        () -> Phase8GameplayRouter.composeImprinting(db, CHAR_ID, "Imp_Small_A", 1, 1),
        "S1: 已穿戴印记不得被合成消耗");
  }

  private static void verifyReplaceAndUnequipWorks(Database db, long firstImpId) throws Exception {
    int replacedSlot = Phase8GameplayRouter.equipImprinting(db, CHAR_ID, 0, "Imp_Small_B", 0);
    require(replacedSlot == 0, "S1: 归一化后印记槽位应可正常替换为 Imp_Small_B");
    require(
        queryInt(db, "SELECT equipped FROM character_inventory WHERE id=" + firstImpId) == 0,
        "S1: 替换后旧印记应归还背包且 equipped=0");

    long secondImpId =
        queryLong(
            db,
            "SELECT instance_id FROM p8_imprinting_slot WHERE character_id=101 AND slot_type=0");
    require(secondImpId > 0L && secondImpId != firstImpId, "S1: 替换后应绑定新印记实例");

    Phase8GameplayRouter.unequipImprinting(db, CHAR_ID, 0);
    require(
        queryInt(db, "SELECT COUNT(*) FROM p8_imprinting_slot WHERE character_id=101") == 0,
        "S1: 卸下后 p8_imprinting_slot 应清空");
    require(
        queryInt(db, "SELECT equipped FROM character_inventory WHERE id=" + secondImpId) == 0,
        "S1: 卸下后印记实例 equipped 应为 0");
  }

  private static void verifyImprintingPreservedWithOrphanCleanup(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseSchema(db, false);
      execSql(
          db,
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
              + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,"
              + "enhance_level) VALUES"
              + "(201,101,0,0,1001,0,'Imp_Small_A',0,'LOW',100.0,1,0,3,0),"
              + "(202,101,0,-1,2001,0,'Orphan_Item',0,'LOW',100.0,1,1,0,0)");

      Phase8GameplayRouter.equipImprinting(db, CHAR_ID, 0, "Imp_Small_A", 0);
      long impId =
          queryLong(
              db,
              "SELECT instance_id FROM p8_imprinting_slot WHERE character_id=101 AND slot_type=0");

      new EquipmentDao(db, "").snapshot(CHAR_ID);

      require(
          queryInt(db, "SELECT equipped FROM character_inventory WHERE id=202") == 0,
          "S2: 孤立 equipped=1 行应被清零为 0");
      require(
          queryInt(db, "SELECT equipped FROM character_inventory WHERE id=" + impId) == 1,
          "S2: 清理孤立行时已穿戴印记 equipped 必须保留为 1");
    }
  }

  private static void verifyEnsureDefaultsPreservesImprinting(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedFullEquipmentSchema(db, true);
      execSql(
          db,
          "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
              + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,"
              + "enhance_level) VALUES"
              + "(101,0,0,1001,0,'Imp_Small_A',0,'LOW',100.0,1,0,3,0)");

      Phase8GameplayRouter.equipImprinting(db, CHAR_ID, 0, "Imp_Small_A", 0);
      long impId =
          queryLong(
              db,
              "SELECT instance_id FROM p8_imprinting_slot WHERE character_id=101 AND slot_type=0");

      new EquipmentDao(db, "").ensureDefaults(CHAR_ID, 1);

      require(
          queryInt(db, "SELECT equipped FROM character_inventory WHERE id=" + impId) == 1,
          "S3: EquipmentSlots.ensureDefaults 路径必须保留已穿戴印记 equipped=1");
      long starterInstance =
          queryLong(
              db,
              "SELECT instance_id FROM character_equipment WHERE character_id=101 AND"
                  + " slot='MAIN_WEAPON'");
      require(starterInstance > 0L, "S3: ensureDefaults 应补齐默认主武器实例");
    }
  }

  private static void verifyLegacyNullImprintingRowStillClearsOrphan(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseSchema(db, false);
      execSql(
          db,
          "CREATE TABLE IF NOT EXISTS p8_imprinting_slot("
              + "character_id INTEGER NOT NULL,"
              + "slot_type INTEGER NOT NULL,"
              + "imprinting_id TEXT NOT NULL,"
              + "imprinting_grade INTEGER NOT NULL,"
              + "instance_id INTEGER,"
              + "PRIMARY KEY(character_id, slot_type))",
          "INSERT INTO p8_imprinting_slot(character_id,slot_type,imprinting_id,imprinting_grade,"
              + "instance_id) VALUES(101,1,'Imp_Legacy',0,NULL),(101,0,'Imp_Small_A',0,401)",
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
              + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,"
              + "enhance_level) VALUES"
              + "(401,101,0,-1,4001,0,'Imp_Small_A',0,'LOW',100.0,1,1,3,0),"
              + "(402,101,0,-1,4002,0,'Orphan_Item',0,'LOW',100.0,1,1,0,0)");

      new EquipmentDao(db, "").snapshot(CHAR_ID);

      require(
          queryInt(db, "SELECT equipped FROM character_inventory WHERE id=402") == 0,
          "S4: 存在 instance_id IS NULL 历史行时孤立 equipped=1 行仍须被清理");
      require(
          queryInt(db, "SELECT equipped FROM character_inventory WHERE id=401") == 1,
          "S4: 有效绑定的已穿戴印记仍须保持 equipped=1");
    }
  }

  private static void verifyMinimalDbWithoutImprintingTable(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseSchema(db, false);
      execSql(
          db,
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
              + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,"
              + "enhance_level) VALUES"
              + "(501,101,0,-1,5001,0,'Minimal_Orphan',0,'LOW',100.0,1,1,0,0)");

      new EquipmentDao(db, "").snapshot(CHAR_ID);

      require(
          queryInt(db, "SELECT equipped FROM character_inventory WHERE id=501") == 0,
          "S5: 无 p8_imprinting_slot 表的精简库应兼容并清理孤立行");
    }
  }

  private static void verifyReplacementFiltersAndClearsBagSlot(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedFullEquipmentSchema(db, true);
      execSql(
          db,
          "CREATE TABLE IF NOT EXISTS p8_imprinting_slot("
              + "character_id INTEGER NOT NULL,"
              + "slot_type INTEGER NOT NULL,"
              + "imprinting_id TEXT NOT NULL,"
              + "imprinting_grade INTEGER NOT NULL,"
              + "instance_id INTEGER,"
              + "PRIMARY KEY(character_id, slot_type))",
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
              + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,"
              + "enhance_level,expire_time) VALUES"
              + "(701,101,0,-1,7001,0,'Starter_Blade',10,'LOW',100.0,1,1,3,0,NULL),"
              + "(702,101,2,2,7002,0,'Starter_Blade',10,'LOW',100.0,2,0,0,0,NULL),"
              + "(703,101,3,3,7003,0,'Starter_Blade',10,'LOW',100.0,1,0,0,0,'2000-01-01 00:00:00'),"
              + "(704,101,4,4,7004,0,'Starter_Blade',10,'LOW',100.0,1,0,0,0,'2099-12-31 23:59:59')",
          "INSERT INTO p8_imprinting_slot(character_id,slot_type,imprinting_id,imprinting_grade,"
              + "instance_id) VALUES(101,0,'Starter_Blade',0,701)",
          "INSERT INTO character_equipment(character_id,slot,equip_id,instance_id,source)"
              + " VALUES(101,'MAIN_WEAPON',10,NULL,'legacy')");

      new EquipmentDao(db, "").snapshot(CHAR_ID);

      long chosen =
          queryLong(
              db,
              "SELECT instance_id FROM character_equipment WHERE character_id=101 AND"
                  + " slot='MAIN_WEAPON'");
      require(chosen == 704L, "S6: replacementInstance 必须跳过印记行/多堆叠行/过期行并选中 704，实际=" + chosen);
      require(
          queryInt(db, "SELECT equipped FROM character_inventory WHERE id=704") == 1,
          "S6: 选中的替换实例 equipped 应置为 1");
      require(
          queryInt(db, "SELECT slot_index FROM character_inventory WHERE id=704") == -1,
          "S6: 选中的替换实例 slot_index 应清空为 -1");
      require(
          queryInt(db, "SELECT slot_key FROM character_inventory WHERE id=704") == 0,
          "S6: 选中的替换实例 slot_key 应清空为 0");
      require(
          queryInt(db, "SELECT equipped FROM character_inventory WHERE id=701") == 1,
          "S6: 印记绑定行 701 应保持 equipped=1");
      require(
          queryInt(db, "SELECT equipped FROM character_inventory WHERE id=702") == 0,
          "S6: 多堆叠行 702 应保持 equipped=0");
      require(
          queryInt(db, "SELECT equipped FROM character_inventory WHERE id=703") == 0,
          "S6: 已过期行 703 应保持 equipped=0");
    }
  }

  private static void seedBaseSchema(Database db, boolean withExpireTime) throws Exception {
    String expireCol = withExpireTime ? ",expire_time TEXT" : "";
    execSql(
        db,
        "CREATE TABLE IF NOT EXISTS game_character("
            + "id INTEGER PRIMARY KEY,class_id INTEGER DEFAULT 1,level INTEGER DEFAULT 1,"
            + "delete_at TEXT)",
        "INSERT INTO game_character(id,class_id,level,delete_at) VALUES(101,1,1,NULL)",
        "CREATE TABLE IF NOT EXISTS character_equipment("
            + "character_id INTEGER NOT NULL,"
            + "slot TEXT NOT NULL,"
            + "equip_id INTEGER NOT NULL,"
            + "instance_id INTEGER,"
            + "source TEXT,"
            + "PRIMARY KEY(character_id, slot))",
        "CREATE TABLE IF NOT EXISTS character_inventory("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "character_id INTEGER NOT NULL,"
            + "slot_key INTEGER NOT NULL DEFAULT 0,"
            + "slot_index INTEGER NOT NULL DEFAULT 0,"
            + "item_serial INTEGER NOT NULL DEFAULT 0,"
            + "item_serial_hi INTEGER NOT NULL DEFAULT 0,"
            + "item_id TEXT NOT NULL,"
            + "item_row_id INTEGER NOT NULL DEFAULT 0,"
            + "grade TEXT,"
            + "durability REAL NOT NULL DEFAULT 100.0,"
            + "stack_count INTEGER NOT NULL DEFAULT 1,"
            + "equipped INTEGER NOT NULL DEFAULT 0,"
            + "tab INTEGER NOT NULL DEFAULT 0,"
            + "enhance_level INTEGER NOT NULL DEFAULT 0"
            + expireCol
            + ")",
        "CREATE TABLE IF NOT EXISTS ImprintingInfo("
            + "Id TEXT PRIMARY KEY, BigImprintingTag TEXT)",
        "INSERT INTO ImprintingInfo(Id, BigImprintingTag) VALUES"
            + "('Imp_Small_A', ''), ('Imp_Small_B', '')");
  }

  private static void seedFullEquipmentSchema(Database db, boolean withExpireTime)
      throws Exception {
    seedBaseSchema(db, withExpireTime);
    execSql(
        db,
        "CREATE TABLE IF NOT EXISTS ClassInfo("
            + "row_id INTEGER PRIMARY KEY,Id TEXT,ClassType INTEGER,ActionListId TEXT,"
            + "DefaultEquipment_key TEXT,DefaultEquipment_value_key TEXT,EquipCategories TEXT)",
        "INSERT INTO ClassInfo(row_id,Id,ClassType,ActionListId,DefaultEquipment_key,"
            + "DefaultEquipment_value_key,EquipCategories) VALUES"
            + "(1,'WARRIOR',1,'WARRIOR','MAIN_WEAPON','Starter_Blade','WEAPON')",
        "CREATE TABLE IF NOT EXISTS ItemInfo("
            + "row_id INTEGER PRIMARY KEY,Id TEXT,src_file TEXT,MaxStackCount INTEGER DEFAULT 1,"
            + "EquipInfo_Status_key TEXT,EquipInfo_Status_value TEXT,EquipInfo_BaseStatusId TEXT,"
            + "EquipInfo_MaxDurability TEXT,EquipInfo_EquipPart TEXT,"
            + "EquipInfo_EquipCategory TEXT,EquipInfo_LimitLevel TEXT)",
        "INSERT INTO ItemInfo(row_id,Id,src_file,EquipInfo_MaxDurability,EquipInfo_EquipPart,"
            + "EquipInfo_EquipCategory,EquipInfo_LimitLevel) VALUES"
            + "(10,'Starter_Blade','','100','MAIN_WEAPON','WEAPON','(1,99)')",
        "CREATE TABLE IF NOT EXISTS item_detail("
            + "equip_id INTEGER PRIMARY KEY,item_def_id TEXT,item_level INTEGER,grade TEXT,"
            + "attack_power REAL,src_file TEXT)",
        "INSERT INTO item_detail(equip_id,item_def_id,item_level,grade,attack_power,src_file)"
            + " VALUES(10,'Starter_Blade',1,'LOW',50.0,'')",
        "CREATE TABLE IF NOT EXISTS weapon_display_config("
            + "equip_id INTEGER PRIMARY KEY,panel_attack_power REAL)",
        "CREATE TABLE IF NOT EXISTS equipment_level_status("
            + "level INTEGER,status_key TEXT,factor REAL)",
        "CREATE TABLE IF NOT EXISTS item_status_by_level("
            + "level INTEGER,attack_power REAL)",
        "CREATE TABLE IF NOT EXISTS equipment_instance_status("
            + "instance_id INTEGER,kind TEXT,status_key TEXT,value REAL,source TEXT)");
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

  private static void expectIllegalArgument(ThrowingRunnable action, String message)
      throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("预期抛出 IllegalArgumentException: " + message);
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

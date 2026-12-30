// 【模块职责】回归验证 Loop 15 快照归一化保留已穿戴印记 equipped=1 标记与正常孤立行清理。
// 【上游入口与下游输出】独立运行于临时 SQLite 库，验证 EquipmentDao.snapshot() 与 Phase8GameplayRouter 印记穿脱/分解/合成链路。
// 【线程模型与不变量】单线程隔离临时库，不修改生产存档，结束后自动清理临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建后用 javac + java 直接执行，全项 PASS 方可交付。

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.feature.Phase8GameplayRouter;
import org.jfzr.util.SlotKey;

public final class Loop15ImprintingSnapshotRegression {
  private static void check(boolean condition, String detail) {
    if (!condition) {
      throw new AssertionError("FAILED: " + detail);
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rows = st.executeQuery(sql)) {
      return rows.next() ? rows.getLong(1) : -1L;
    }
  }

  private static Database openSeededDb(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString());
    db.applySchema();
    EquipmentMigration.apply(db);
    exec(db, "CREATE TABLE IF NOT EXISTS ImprintingInfo(Id TEXT PRIMARY KEY, BigImprintingTag TEXT)");
    exec(
        db,
        "INSERT INTO ImprintingInfo VALUES('Imp_Alpha',''),('Imp_Beta',''),('Imp_Big','BIG')");
    exec(db, "INSERT INTO account(id,login,password_hash) VALUES(1,'loop15','')");
    exec(
        db,
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
            + "VALUES(101,1,0,'ImprintHero',1,60,1000),(102,1,1,'OrphanHero',1,60,1000)");
    return db;
  }

  private static void insertImprintingRow(
      Database db, long id, long charId, int slotIndex, String itemId, int stack, int grade)
      throws Exception {
    exec(
        db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
            + "item_serial_hi,item_row_id,item_id,tab,stack_count,equipped,enhance_level,"
            + "grade,durability,option_choice) VALUES("
            + id + "," + charId + "," + SlotKey.of(slotIndex) + "," + slotIndex + ","
            + (1000 + id) + ",0,0,'" + itemId + "',3," + stack + ",0," + grade
            + ",'LOW',100.0,'')");
  }

  private static void verifySnapshotPreservesImprintingAndLifecycle(Path tmpDir) throws Exception {
    try (Database db = openSeededDb(tmpDir.resolve("imprint-lifecycle.db"))) {
      insertImprintingRow(db, 40, 101, 0, "Imp_Alpha", 1, 0);
      insertImprintingRow(db, 41, 101, 1, "Imp_Beta", 1, 0);

      int slot = Phase8GameplayRouter.equipImprinting(db, 101, 0, "Imp_Alpha", 0);
      check(slot == 0, "expected slot 0 for Imp_Alpha");
      check(
          queryLong(db, "SELECT equipped FROM character_inventory WHERE id=40") == 1L,
          "equipped must be 1 right after equipImprinting");

      // Repeated snapshot() calls including a fresh EquipmentDao (bypassing any in-memory cache).
      EquipmentDao dao = new EquipmentDao(db);
      dao.snapshot(101);
      dao.snapshot(101);
      new EquipmentDao(db).snapshot(101);

      check(
          queryLong(db, "SELECT equipped FROM character_inventory WHERE id=40") == 1L,
          "imprinting inst 40 equipped must remain 1 after repeated snapshot() calls");

      // Equipped imprinting must not be selectable by consumeUnequippedItems() (disassemble/compose).
      assertRejected(
          () -> Phase8GameplayRouter.disassembleImprinting(db, 101, "Imp_Alpha", 0, 1),
          "disassemble must reject equipped imprinting");
      assertRejected(
          () -> Phase8GameplayRouter.composeImprinting(db, 101, "Imp_Alpha", 1, 1),
          "compose must reject equipped imprinting");
      check(
          queryLong(db, "SELECT equipped FROM character_inventory WHERE id=40") == 1L,
          "equipped imprinting must remain intact after rejected disassemble/compose");

      // Replace equipped imprinting with Imp_Beta after snapshot() must succeed.
      Phase8GameplayRouter.equipImprinting(db, 101, 0, "Imp_Beta", 0);
      check(
          queryLong(db, "SELECT equipped FROM character_inventory WHERE id=40") == 0L,
          "replaced Imp_Alpha must return to bag with equipped=0");
      check(
          queryLong(db, "SELECT equipped FROM character_inventory WHERE id=41") == 1L,
          "replacement Imp_Beta must have equipped=1");

      new EquipmentDao(db).snapshot(101);
      check(
          queryLong(db, "SELECT equipped FROM character_inventory WHERE id=41") == 1L,
          "replacement Imp_Beta must remain equipped=1 after snapshot()");

      // Unequip after snapshot() must succeed and return instance to bag.
      Phase8GameplayRouter.unequipImprinting(db, 101, 0);
      check(
          queryLong(db, "SELECT equipped FROM character_inventory WHERE id=41") == 0L,
          "unequipped Imp_Beta must return to bag with equipped=0");
      check(
          queryLong(db, "SELECT COUNT(*) FROM p8_imprinting_slot WHERE character_id=101") == 0L,
          "p8_imprinting_slot must be empty after unequip");
    }
    System.out.println("PASS: Snapshot preserves equipped imprinting, replace/unequip, and blocks consumption");
  }

  private static void verifyOrphanEquippedStillCleared(Path tmpDir) throws Exception {
    try (Database db = openSeededDb(tmpDir.resolve("orphan-cleanup.db"))) {
      // Trigger p8_imprinting_slot creation via a valid equip + unequip on character 101.
      insertImprintingRow(db, 50, 101, 0, "Imp_Alpha", 1, 0);
      Phase8GameplayRouter.equipImprinting(db, 101, 0, "Imp_Alpha", 0);
      Phase8GameplayRouter.unequipImprinting(db, 101, 0);

      // Insert a genuine orphan equipped=1 row on character 102 and a legacy NULL instance_id row.
      exec(
          db,
          "INSERT INTO p8_imprinting_slot(character_id,slot_type,imprinting_id,imprinting_grade,instance_id) "
              + "VALUES(102,0,'Imp_Alpha',0,NULL)");
      exec(
          db,
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
              + "item_serial_hi,item_row_id,item_id,tab,stack_count,equipped,enhance_level,"
              + "grade,durability,option_choice) VALUES(60,102,0,-1,1060,0,0,'Orphan_Item',0,1,1,0,'LOW',100.0,'')");

      new EquipmentDao(db).snapshot(102);
      check(
          queryLong(db, "SELECT equipped FROM character_inventory WHERE id=60") == 0L,
          "genuine orphan equipped=1 must be cleared to 0 even with legacy NULL instance_id row");
    }
    System.out.println("PASS: Genuine orphan equipped=1 is still cleared by snapshot()");
  }

  private static void verifyWithoutImprintingTable(Path tmpDir) throws Exception {
    try (Database db = openSeededDb(tmpDir.resolve("no-imprint-table.db"))) {
      check(
          queryLong(
                  db,
                  "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='p8_imprinting_slot'")
              == 0L,
          "p8_imprinting_slot must not exist in minimal DB");
      exec(
          db,
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
              + "item_serial_hi,item_row_id,item_id,tab,stack_count,equipped,enhance_level,"
              + "grade,durability,option_choice) VALUES(70,102,0,-1,1070,0,0,'Orphan_Minimal',0,1,1,0,'LOW',100.0,'')");

      new EquipmentDao(db).snapshot(102);
      check(
          queryLong(db, "SELECT equipped FROM character_inventory WHERE id=70") == 0L,
          "orphan equipped=1 must be cleared when p8_imprinting_slot table is absent");
    }
    System.out.println("PASS: Snapshot succeeds via hasTable guard when p8_imprinting_slot is absent");
  }

  private static void verifyWithNormalizedEquipmentAndItemInfo(Path tmpDir) throws Exception {
    try (Database db = openSeededDb(tmpDir.resolve("with-iteminfo.db"))) {
      exec(
          db,
          "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT,"
              + " EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT,"
              + " EquipInfo_BaseStatusId TEXT, EquipInfo_MaxDurability TEXT,"
              + " MaxStackCount INTEGER DEFAULT 1, Grade TEXT DEFAULT 'RARE')");
      exec(
          db,
          "INSERT INTO ItemInfo VALUES(1001,'Weapon_Test_01','','AttackPower','100','','100',1,'RARE'),"
              + "(1002,'Imp_Alpha','','','','','100',99,'LOW')");
      exec(
          db,
          "INSERT OR REPLACE INTO item_detail(equip_id,item_def_id,item_level,grade,attack_power,src_file) "
              + "VALUES(2001,'Weapon_Test_01',60,'RARE',150.0,'')");
      exec(
          db,
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
              + "item_serial_hi,item_row_id,item_id,tab,stack_count,equipped,enhance_level,"
              + "grade,durability,option_choice) VALUES(80,101,0,-1,1080,1246124626,2001,'Weapon_Test_01',0,1,1,0,'RARE',100.0,'')");
      exec(
          db,
          "INSERT INTO character_equipment(character_id,slot,equip_id,instance_id) "
              + "VALUES(101,'MAIN_WEAPON',2001,80)");
      insertImprintingRow(db, 81, 101, 0, "Imp_Alpha", 1, 0);

      Phase8GameplayRouter.equipImprinting(db, 101, 0, "Imp_Alpha", 0);
      var snapshot = new EquipmentDao(db).snapshot(101);
      check(snapshot.items().size() == 1, "expected 1 equipped weapon in snapshot");
      check(
          queryLong(db, "SELECT equipped FROM character_inventory WHERE id=80") == 1L,
          "equipped weapon must stay equipped=1");
      check(
          queryLong(db, "SELECT equipped FROM character_inventory WHERE id=81") == 1L,
          "equipped imprinting must stay equipped=1 alongside normalized equipment + ItemInfo");
    }
    System.out.println("PASS: Snapshot with ItemInfo and normalized equipment preserves equipped imprinting");
  }

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }

  private static void assertRejected(ThrowingAction action, String detail) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("FAILED: " + detail);
  }

  private static void deleteTree(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      for (Path p : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("loop15-imprinting-snapshot-");
    try {
      verifySnapshotPreservesImprintingAndLifecycle(tmpDir);
      verifyOrphanEquippedStillCleared(tmpDir);
      verifyWithoutImprintingTable(tmpDir);
      verifyWithNormalizedEquipmentAndItemInfo(tmpDir);
      System.out.println("ALL LOOP 15 IMPRINTING SNAPSHOT REGRESSION CHECKS PASSED!");
    } finally {
      deleteTree(tmpDir);
    }
  }
}

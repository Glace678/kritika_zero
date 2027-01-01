/* 【模块职责】契约测试验证 EquipmentActionDao 穿戴 BIND_ON_EQUIP 装备时原子持久化 is_bound 状态。
 * 【上游入口与下游输出】直接驱动 EquipmentActionDao.change 与 equipPair 操作含/缺 is_bound 列的隔离 SQLite 库。
 * 【线程模型与不变量】覆盖装绑置 1、卸下与替换维持 1、非装绑维持原值、失败回滚原子性及缺列向后兼容。
 * 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后以 javac + java 运行 org.jfzr.hardening.L131BoeBindingPersistenceTest。
 */
package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentActionDao;
import org.jfzr.protocol.EquipmentActionCodec;

public final class L131BoeBindingPersistenceTest {
  private static final String PAST = "2000-01-01 00:00:00";

  private L131BoeBindingPersistenceTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-l131-boe-binding-");
    try {
      verifyWithIsBoundColumn(tempDir.resolve("with-is-bound.db"));
      verifyWithoutIsBoundColumn(tempDir.resolve("legacy-no-is-bound.db"));
      System.out.println("PASS L131BoeBindingPersistenceTest");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyWithIsBoundColumn(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedSchema(db, true);
      var dao = new EquipmentActionDao(db);
      verifyBoeEquipUnequipAndSwap(db, dao);
      verifyNonBoePreservesIsBound(db, dao);
      verifyFailedEquipRollsBackIsBound(db, dao);
      verifyEquipPairRollback(db, dao);
    }
  }

  private static void verifyBoeEquipUnequipAndSwap(Database db, EquipmentActionDao dao)
      throws Exception {
    exec(
        db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id,item_row_id,stack_count,equipped,tab,expire_time,is_bound) VALUES"
            + "(101,1,0,0,101,'BOE_HELM',1,1,0,4,'',0),"
            + "(102,1,1,1,102,'BOE_HELM_LOWER',2,1,0,4,'',0)");

    var equipped = dao.change(1, new EquipmentActionCodec.Request("BASIC", 0, "EQUIPMENT_TAB", 0), true);
    require(equipped.equippedInstance() == 101L, "BOE helm should equip");
    assertEquippedAndBound(db, 101L, 1, 1, "BOE equip must set equipped=1 and is_bound=1");

    dao.change(1, new EquipmentActionCodec.Request("BASIC", 0, "EQUIPMENT_TAB", 0), false);
    assertEquippedAndBound(db, 101L, 0, 1, "BOE unequip must preserve is_bound=1");

    // Re-equip 101 and swap with 102 (lowercase bind_on_equip) to verify moveToBag preserves is_bound=1.
    dao.change(1, new EquipmentActionCodec.Request("BASIC", 0, "EQUIPMENT_TAB", 0), true);
    dao.change(1, new EquipmentActionCodec.Request("BASIC", 0, "EQUIPMENT_TAB", 1), true);
    assertEquippedAndBound(db, 101L, 0, 1, "displaced BOE helm must keep is_bound=1");
    assertEquippedAndBound(db, 102L, 1, 1, "case-insensitive bind_on_equip must set is_bound=1");

    dao.change(1, new EquipmentActionCodec.Request("BASIC", 0, "EQUIPMENT_TAB", 2), false);
    assertEquippedAndBound(db, 102L, 0, 1, "unequipped swapped BOE helm must keep is_bound=1");
  }

  private static void verifyNonBoePreservesIsBound(Database db, EquipmentActionDao dao)
      throws Exception {
    exec(
        db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id,item_row_id,stack_count,equipped,tab,expire_time,is_bound) VALUES"
            + "(201,1,3,3,201,'NONE_HELM',3,1,0,4,'',0),"
            + "(202,1,4,4,202,'BOP_CHEST',4,1,0,4,'',0)");

    dao.change(1, new EquipmentActionCodec.Request("BASIC", 0, "EQUIPMENT_TAB", 3), true);
    assertEquippedAndBound(db, 201L, 1, 0, "NONE equip must keep is_bound=0");

    dao.change(1, new EquipmentActionCodec.Request("BASIC", 1, "EQUIPMENT_TAB", 4), true);
    assertEquippedAndBound(db, 202L, 1, 0, "non-BOE equip must not modify is_bound");

    dao.change(1, new EquipmentActionCodec.Request("BASIC", 0, "EQUIPMENT_TAB", 3), false);
    dao.change(1, new EquipmentActionCodec.Request("BASIC", 1, "EQUIPMENT_TAB", 4), false);
  }

  private static void verifyFailedEquipRollsBackIsBound(Database db, EquipmentActionDao dao)
      throws Exception {
    exec(
        db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id,item_row_id,stack_count,equipped,tab,expire_time,is_bound) VALUES"
            + "(301,1,5,5,301,'HIGH_LVL_BOE_HELM',5,1,0,4,'',0),"
            + "(302,1,6,6,302,'BOE_CHEST',6,1,0,4,'',0),"
            + "(303,1,7,7,303,'BOE_HELM',1,1,0,4,'" + PAST + "',0),"
            + "(304,1,8,8,304,'LOCKED_BOE_RING',7,1,0,4,'',0)");

    expectIllegalArgument(
        () -> dao.change(1, new EquipmentActionCodec.Request("BASIC", 0, "EQUIPMENT_TAB", 5), true),
        "level-mismatch BOE equip must fail");
    assertEquippedAndBound(db, 301L, 0, 0, "level-mismatch rollback must keep (0,0)");

    expectIllegalArgument(
        () -> dao.change(1, new EquipmentActionCodec.Request("BASIC", 0, "EQUIPMENT_TAB", 6), true),
        "part-mismatch BOE equip must fail");
    assertEquippedAndBound(db, 302L, 0, 0, "part-mismatch rollback must keep (0,0)");

    expectIllegalArgument(
        () -> dao.change(1, new EquipmentActionCodec.Request("BASIC", 0, "EQUIPMENT_TAB", 7), true),
        "expired BOE equip must fail");
    assertEquippedAndBound(db, 303L, 0, 0, "expired BOE rollback must keep (0,0)");

    expectIllegalArgument(
        () -> dao.change(1, new EquipmentActionCodec.Request("BASIC", 2, "EQUIPMENT_TAB", 8), true),
        "locked-slot BOE equip must fail");
    assertEquippedAndBound(db, 304L, 0, 0, "locked-slot BOE rollback must keep (0,0)");
  }

  private static void verifyEquipPairRollback(Database db, EquipmentActionDao dao)
      throws Exception {
    exec(
        db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id,item_row_id,stack_count,equipped,tab,expire_time,is_bound) VALUES"
            + "(401,1,9,9,401,'BOE_HELM',1,1,0,4,'',0),"
            + "(402,1,10,10,402,'HIGH_LVL_BOE_HELM',5,1,0,4,'',0)");

    expectIllegalArgument(
        () ->
            dao.equipPair(
                1L,
                new EquipmentActionDao.PairSlot(0, 401L),
                new EquipmentActionDao.PairSlot(1, 402L)),
        "equipPair with invalid second item must fail");
    assertEquippedAndBound(db, 401L, 0, 0, "equipPair rollback must revert first BOE item to (0,0)");
    assertEquippedAndBound(db, 402L, 0, 0, "equipPair rollback must keep second item at (0,0)");
  }

  private static void verifyWithoutIsBoundColumn(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedSchema(db, false);
      try (Connection conn = db.open()) {
        require(
            !org.jfzr.economy.TradeModels.columnExists(conn, "character_inventory", "is_bound"),
            "legacy schema should initially lack is_bound column");
      }
      var dao = new EquipmentActionDao(db);
      exec(
          db,
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id,item_row_id,stack_count,equipped,tab,expire_time) VALUES"
              + "(501,1,0,0,501,'BOE_HELM',1,1,0,4,''),"
              + "(502,1,1,1,502,'BOE_CHEST',6,1,0,4,'')");

      var equipped = dao.change(1, new EquipmentActionCodec.Request("BASIC", 0, "EQUIPMENT_TAB", 0), true);
      require(equipped.equippedInstance() == 501L, "legacy schema BOE equip must succeed");
      try (Connection conn = db.open()) {
        require(
            org.jfzr.economy.TradeModels.columnExists(conn, "character_inventory", "is_bound"),
            "legacy schema BOE equip must auto-add is_bound column");
      }
      assertEquippedAndBound(
          db, 501L, 1, 1, "legacy schema BOE equip must persist equipped=1 and is_bound=1");
      assertEquippedAndBound(
          db, 502L, 0, 0, "unequipped legacy row must default is_bound=0");

      dao.change(1, new EquipmentActionCodec.Request("BASIC", 0, "EQUIPMENT_TAB", 0), false);
      assertEquippedAndBound(
          db, 501L, 0, 1, "legacy schema BOE unequip must preserve is_bound=1");

      var pair =
          dao.equipPair(
              1L,
              new EquipmentActionDao.PairSlot(0, 501L),
              new EquipmentActionDao.PairSlot(1, 502L));
      require(pair.size() == 2, "legacy schema equipPair must succeed");
      assertEquippedAndBound(
          db, 501L, 1, 1, "legacy schema equipPair must keep first BOE item (1,1)");
      assertEquippedAndBound(
          db, 502L, 1, 1, "legacy schema equipPair must mark second BOE item (1,1)");
    }
  }

  private static void seedSchema(Database db, boolean withIsBound) throws Exception {
    String isBoundDef = withIsBound ? ",is_bound INTEGER DEFAULT 0" : "";
    exec(
        db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY,class_id INTEGER,level INTEGER)",
        "CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY,Id TEXT,ClassType INTEGER,EquipCategories TEXT)",
        "CREATE TABLE character_inventory_expansion(character_id INTEGER,paid_expand_level INTEGER)",
        "CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INTEGER,SlotSize INTEGER,CashInventoryNumber INTEGER,src_file TEXT)",
        "CREATE TABLE inventory_tab_map(code TEXT,scope TEXT,tab_value INTEGER)",
        "CREATE TABLE equipment_slot_map(slot TEXT,required_unlock TEXT,inventory_tab TEXT,equip_tab TEXT,slot_index INTEGER,tab_index INTEGER,enabled INTEGER)",
        "CREATE TABLE character_quest_equip_unlock(character_id INTEGER,equip_part TEXT,PRIMARY KEY(character_id,equip_part))",
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,BindType TEXT,EquipInfo_EquipPart TEXT,EquipInfo_EquipCategory TEXT,EquipInfo_LimitLevel TEXT,StatusCondition_key TEXT)",
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER,slot_key INTEGER,slot_index INTEGER,item_serial INTEGER,item_serial_hi INTEGER DEFAULT 0,item_id TEXT,item_row_id INTEGER,grade TEXT DEFAULT 'NORMAL',durability REAL DEFAULT 100,stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,tab INTEGER,option_choice TEXT DEFAULT '',expire_time TEXT"
            + isBoundDef
            + ")",
        "CREATE TABLE character_equipment(character_id INTEGER,slot TEXT,equip_id INTEGER,instance_id INTEGER,source TEXT,updated_at TEXT DEFAULT CURRENT_TIMESTAMP,PRIMARY KEY(character_id,slot))",
        "INSERT INTO game_character VALUES(1,1,20)",
        "INSERT INTO ClassInfo VALUES(1,'WARRIOR',1,'ARMOR|ACCESSORY')",
        "INSERT INTO InventoryExtendLevelInfo VALUES(1,32,0,'GeneralInfo_CN.xml')",
        "INSERT INTO inventory_tab_map VALUES('EQUIPMENT_TAB','ROLE',4)",
        "INSERT INTO equipment_slot_map VALUES('HEAD','','EQUIPMENT_TAB','BASIC',0,0,1),('CHEST','','EQUIPMENT_TAB','BASIC',1,0,1),('RING','RING_UNLOCK','EQUIPMENT_TAB','BASIC',2,0,1)",
        "INSERT INTO ItemInfo VALUES(1,'BOE_HELM','BIND_ON_EQUIP','HEAD','ARMOR','(1,99)','')",
        "INSERT INTO ItemInfo VALUES(2,'BOE_HELM_LOWER',' bind_on_equip ','HEAD','ARMOR','(1,99)','')",
        "INSERT INTO ItemInfo VALUES(3,'NONE_HELM','NONE','HEAD','ARMOR','(1,99)','')",
        "INSERT INTO ItemInfo VALUES(4,'BOP_CHEST','BIND_ON_PICKUP','CHEST','ARMOR','(1,99)','')",
        "INSERT INTO ItemInfo VALUES(5,'HIGH_LVL_BOE_HELM','BIND_ON_EQUIP','HEAD','ARMOR','(50,99)','')",
        "INSERT INTO ItemInfo VALUES(6,'BOE_CHEST','BIND_ON_EQUIP','CHEST','ARMOR','(1,99)','')",
        "INSERT INTO ItemInfo VALUES(7,'LOCKED_BOE_RING','BIND_ON_EQUIP','RING','ACCESSORY','(1,99)','')");
  }

  private static void assertEquippedAndBound(
      Database db, long id, long expectedEquipped, long expectedBound, String message)
      throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rs = st.executeQuery("SELECT equipped, is_bound FROM character_inventory WHERE id=" + id)) {
      require(rs.next(), message + " (missing row id=" + id + ")");
      long equipped = rs.getLong(1);
      long isBound = rs.getLong(2);
      require(
          equipped == expectedEquipped && isBound == expectedBound,
          message
              + " (expected=("
              + expectedEquipped
              + ","
              + expectedBound
              + "), actual=("
              + equipped
              + ","
              + isBound
              + "))");
    }
  }

  private static void expectIllegalArgument(Runnable action, String message) {
    try {
      action.run();
    } catch (IllegalStateException failure) {
      if (failure.getCause() instanceof IllegalArgumentException) {
        return;
      }
      throw new AssertionError(message + " (unexpected cause: " + failure.getCause() + ")", failure);
    }
    throw new AssertionError(message + " (succeeded unexpectedly)");
  }

  private static void exec(Database db, String... statements) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      for (String sql : statements) {
        st.execute(sql);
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
    try (var walk = Files.walk(root)) {
      for (Path p : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}

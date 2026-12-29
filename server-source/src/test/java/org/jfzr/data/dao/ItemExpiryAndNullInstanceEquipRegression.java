/* 【模块职责】离线回归验证消耗品、礼包、喇叭与基础装备的过期校验及迁移态空实例换装。
 * 【上游入口与下游输出】直接驱动 ConsumableUseDao 与 EquipmentActionDao 操作独立 SQLite 夹具。
 * 【线程模型与不变量】覆盖过期拒用、空槽防覆写、NULL 实例换装、并发双请求与失败回滚守恒。
 * 【安全修改指南（供人类与轻量 AI 阅读）】以 java -ea org.jfzr.data.dao.ItemExpiryAndNullInstanceEquipRegression 运行。
 */
package org.jfzr.data.dao;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.jfzr.data.Database;
import org.jfzr.protocol.EquipmentActionCodec;

public final class ItemExpiryAndNullInstanceEquipRegression {
  private static final String PAST = "2000-01-01 00:00:00";
  private static final String FUTURE = "2099-12-31 23:59:59";
  private static final String MALFORMED = "not-a-timestamp";

  private ItemExpiryAndNullInstanceEquipRegression() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-item-expiry-equip-");
    try (Database db = new Database(tempDir.resolve("regression.db").toString())) {
      seedSchema(db);
      verifyConsumablesAndPackages(db);
      verifyMegaphones(db);
      verifyBasicEquipmentExpiryAndBagOccupancy(db);
      verifyNullInstanceLegacyEquipAndUnequip(db);
      verifyConcurrencyAndRollback(db);
      System.out.println("PASS ItemExpiryAndNullInstanceEquipRegression");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void seedSchema(Database db) throws Exception {
    exec(db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY,class_id INTEGER,level INTEGER,gold INTEGER)",
        "CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY,Id TEXT,ClassType INTEGER,EquipCategories TEXT)",
        "CREATE TABLE character_inventory_expansion(character_id INTEGER,paid_expand_level INTEGER)",
        "CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INTEGER,SlotSize INTEGER,CashInventoryNumber INTEGER,src_file TEXT)",
        "CREATE TABLE inventory_tab_map(code TEXT,scope TEXT,tab_value INTEGER)",
        "CREATE TABLE equipment_slot_map(slot TEXT,required_unlock TEXT,inventory_tab TEXT,equip_tab TEXT,slot_index INTEGER,tab_index INTEGER,enabled INTEGER)",
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,InventoryTab TEXT,MaxStackCount INTEGER,MaxPossessionLimit INTEGER,Grade TEXT,EquipInfo_MaxDurability REAL,EquipInfo_EquipPart TEXT,EquipInfo_EquipCategory TEXT,EquipInfo_LimitLevel TEXT,StatusCondition_key TEXT)",
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER,slot_key INTEGER,slot_index INTEGER,item_serial INTEGER,item_serial_hi INTEGER DEFAULT 0,item_id TEXT,item_row_id INTEGER,grade TEXT DEFAULT 'NORMAL',durability REAL DEFAULT 100,stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,tab INTEGER,option_choice TEXT DEFAULT '',expire_time TEXT)",
        "CREATE TABLE character_equipment(character_id INTEGER,slot TEXT,equip_id INTEGER,instance_id INTEGER,source TEXT,updated_at TEXT DEFAULT CURRENT_TIMESTAMP,PRIMARY KEY(character_id,slot))",
        "CREATE TABLE gameplay_setting(key TEXT,value TEXT)",
        "CREATE TABLE consumable_item_definition(item_id TEXT PRIMARY KEY,definition_xml TEXT)",
        "CREATE TABLE consumable_package_definition(package_id TEXT PRIMARY KEY,definition_xml TEXT)",
        "CREATE TABLE character_item_cooldown(character_id INTEGER,category TEXT,expires_ms INTEGER)",
        "CREATE TABLE character_item_use_event(event_id TEXT,character_id INTEGER,item_id TEXT,inventory_id INTEGER,effect TEXT,result_detail TEXT)",
        "CREATE TABLE quest_title_definition(title_id TEXT PRIMARY KEY,definition_xml TEXT)",
        "CREATE TABLE character_quest_title(character_id INTEGER,title_id TEXT,source_quest TEXT,PRIMARY KEY(character_id,title_id))",
        "INSERT INTO game_character VALUES(1,1,20,1000)",
        "INSERT INTO ClassInfo VALUES(1,'WARRIOR',1,'ARMOR')",
        "INSERT INTO InventoryExtendLevelInfo VALUES(1,32,0,'GeneralInfo_CN.xml')",
        "INSERT INTO gameplay_setting VALUES('consumable.max_package_open','10')",
        "INSERT INTO inventory_tab_map VALUES('CONSUME_TAB','ROLE',1),('EQUIPMENT_TAB','ROLE',4)",
        "INSERT INTO equipment_slot_map VALUES('HEAD','','EQUIPMENT_TAB','BASIC',0,0,1),('CHEST','','EQUIPMENT_TAB','BASIC',1,0,1)",
        "INSERT INTO ItemInfo VALUES(1,'TITLE_SCROLL','CONSUME_TAB',10,0,'NORMAL',0,'NONE','','','')",
        "INSERT INTO ItemInfo VALUES(2,'GOLD_BOX','CONSUME_TAB',10,0,'NORMAL',0,'NONE','','','')",
        "INSERT INTO ItemInfo VALUES(3,'REWARD_GEM','CONSUME_TAB',20,0,'NORMAL',0,'NONE','','','')",
        "INSERT INTO ItemInfo VALUES(4,'MEGA_HORN','CONSUME_TAB',10,0,'NORMAL',0,'NONE','','','')",
        "INSERT INTO ItemInfo VALUES(5,'IRON_HELM','EQUIPMENT_TAB',1,0,'NORMAL',100,'HEAD','ARMOR','(1,99)','')",
        "INSERT INTO ItemInfo VALUES(6,'IRON_ARMOR','EQUIPMENT_TAB',1,0,'NORMAL',100,'CHEST','ARMOR','(1,99)','')",
        "INSERT INTO quest_title_definition VALUES('T_VALID_1','<t/>'),('T_VALID_2','<t/>'),('T_EXPIRED','<t/>')",
        "INSERT INTO consumable_item_definition VALUES('TITLE_SCROLL','<item><UsableInfo><UseEffect value=\"ACTIVE_TITLE\"/><CanUseInVillage value=\"true\"/><CooldownCategory value=\"NONE\"/><Params><item type=\"pair\"><key value=\"TitleId\"/><value value=\"T_VALID_1\"/></item></Params></UsableInfo></item>')",
        "INSERT INTO consumable_item_definition VALUES('GOLD_BOX','<item><UsableInfo><UseEffect value=\"OPEN_ITEMPACKAGE\"/><CanUseInVillage value=\"true\"/><CooldownCategory value=\"NONE\"/><Params><item type=\"pair\"><key value=\"ItemPackageId\"/><value value=\"GOLD_BOX\"/></item></Params></UsableInfo></item>')",
        "INSERT INTO consumable_item_definition VALUES('MEGA_HORN','<item><UsableInfo><UseEffect value=\"USE_MEGAPHONE\"/><CanUseInVillage value=\"true\"/><CooldownCategory value=\"NONE\"/></UsableInfo></item>')",
        "INSERT INTO consumable_package_definition VALUES('GOLD_BOX','<pkg><ItemPackageType value=\"NORMAL\"/><ItemPackageOpenType value=\"NORMAL\"/><PackageLists><item><RequiredGold value=\"100\"/><ContainedItems><item><Probability value=\"1\"/><InfoType value=\"DEFAULT\"/><ItemList><item><Id value=\"REWARD_GEM\"/><Count value=\"1\"/></item></ItemList></item></ContainedItems></item></PackageLists></pkg>')");
  }

  private static void verifyConsumablesAndPackages(Database db) throws Exception {
    var dao = new ConsumableUseDao(db);
    exec(db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id,item_row_id,stack_count,equipped,tab,expire_time) VALUES"
            + "(10,1,0,0,10,'TITLE_SCROLL',1,1,0,1,'" + PAST + "'),"
            + "(11,1,1,1,11,'TITLE_SCROLL',1,1,0,1,'" + MALFORMED + "'),"
            + "(12,1,2,2,12,'TITLE_SCROLL',1,1,0,1,'" + FUTURE + "'),"
            + "(13,1,3,3,13,'GOLD_BOX',2,2,0,1,'" + PAST + "'),"
            + "(14,1,4,4,14,'GOLD_BOX',2,2,0,1,NULL),"
            + "(15,1,5,5,15,'GOLD_BOX',2,2,0,1,'')");

    var expiredTitle = dao.use(1, 1, 0, true, false);
    require("NO_USABLE_ITEM".equals(expiredTitle.code()), "expired consumable must be rejected");
    require(scalar(db, "SELECT stack_count FROM character_inventory WHERE id=10") == 1, "expired consumable debited");
    require(scalar(db, "SELECT count(*) FROM character_quest_title") == 0, "expired title granted");

    var badTsTitle = dao.use(1, 1, 1, true, false);
    require("NO_USABLE_ITEM".equals(badTsTitle.code()), "malformed expire_time must fail closed");
    require(scalar(db, "SELECT stack_count FROM character_inventory WHERE id=11") == 1, "malformed consumable debited");

    var validTitle = dao.use(1, 1, 2, true, false);
    require(validTitle.ok(), "future-expiry consumable must succeed: " + validTitle.code());
    require(scalar(db, "SELECT count(*) FROM character_quest_title WHERE title_id='T_VALID_1'") == 1, "title not granted");

    var expiredPkg = dao.open(1, 1, 3, true, false, "GOLD_BOX", 1, Map.of());
    require("NO_USABLE_ITEM".equals(expiredPkg.code()), "expired package must be rejected");
    require(scalar(db, "SELECT stack_count FROM character_inventory WHERE id=13") == 2, "expired package debited");
    require(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 1000, "expired package deducted gold");
    require(scalar(db, "SELECT count(*) FROM character_inventory WHERE item_id='REWARD_GEM'") == 0, "expired package granted reward");

    var nullPkg = dao.open(1, 1, 4, true, false, "GOLD_BOX", 1, Map.of());
    require(nullPkg.ok() && nullPkg.remaining() == 1, "NULL expire_time package must succeed");
    var emptyPkg = dao.open(1, 1, 5, true, false, "GOLD_BOX", 1, Map.of());
    require(emptyPkg.ok() && emptyPkg.remaining() == 1, "empty expire_time package must succeed");
    require(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 800, "valid package gold deduction");
  }

  private static void verifyMegaphones(Database db) throws Exception {
    var dao = new ConsumableUseDao(db);
    exec(db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id,item_row_id,stack_count,equipped,tab,expire_time) VALUES"
            + "(20,1,10,10,20,'MEGA_HORN',4,2,0,1,'" + PAST + "'),"
            + "(21,1,11,11,21,'MEGA_HORN',4,2,0,1,'" + FUTURE + "')");

    long eventsBefore = scalar(db, "SELECT count(*) FROM character_item_use_event");
    var expiredMega = dao.consumeMegaphone(1, 1, 10, true, false);
    require("NO_USABLE_ITEM".equals(expiredMega.code()), "expired megaphone must be rejected");
    require(scalar(db, "SELECT stack_count FROM character_inventory WHERE id=20") == 2, "expired megaphone debited");
    require(scalar(db, "SELECT count(*) FROM character_item_use_event") == eventsBefore, "expired megaphone logged event");

    var validMega = dao.consumeMegaphone(1, 1, 11, true, false);
    require(validMega.ok() && validMega.remaining() == 1, "future-expiry megaphone must succeed");
    require(scalar(db, "SELECT count(*) FROM character_item_use_event") == eventsBefore + 1, "valid megaphone event missing");
  }

  private static void verifyBasicEquipmentExpiryAndBagOccupancy(Database db) throws Exception {
    var dao = new EquipmentActionDao(db);
    exec(db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id,item_row_id,stack_count,equipped,tab,expire_time) VALUES"
            + "(30,1,0,0,30,'IRON_HELM',5,1,0,4,'" + PAST + "'),"
            + "(31,1,1,1,31,'IRON_HELM',5,1,0,4,'" + MALFORMED + "'),"
            + "(32,1,2,2,32,'IRON_HELM',5,1,0,4,'" + FUTURE + "')");

    expectIllegalArgument(() -> dao.change(1, new EquipmentActionCodec.Request("BASIC", 0, "EQUIPMENT_TAB", 0), true),
        "expired basic equipment must be rejected");
    require(scalar(db, "SELECT equipped FROM character_inventory WHERE id=30") == 0, "expired helm marked equipped");
    require(scalar(db, "SELECT count(*) FROM character_equipment WHERE character_id=1 AND slot='HEAD'") == 0,
        "expired helm wrote character_equipment");

    expectIllegalArgument(() -> dao.change(1, new EquipmentActionCodec.Request("BASIC", 0, "EQUIPMENT_TAB", 1), true),
        "malformed expire_time basic equipment must fail closed");

    var equipped = dao.change(1, new EquipmentActionCodec.Request("BASIC", 0, "EQUIPMENT_TAB", 2), true);
    require(equipped.equippedInstance() == 32L, "future-expiry basic equipment must equip");
    require(scalar(db, "SELECT instance_id FROM character_equipment WHERE character_id=1 AND slot='HEAD'") == 32L,
        "equipped helm not recorded");

    // Unequipping into slot 0 occupied by expired helm (id=30) must be rejected to prevent duplicate bag rows.
    expectIllegalArgument(() -> dao.change(1, new EquipmentActionCodec.Request("BASIC", 0, "EQUIPMENT_TAB", 0), false),
        "unequip into slot holding expired item must be rejected");
    require(scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=1 AND tab=4 AND slot_index=0 AND equipped=0") == 1,
        "duplicate bag slot created over expired item");
    require(scalar(db, "SELECT instance_id FROM character_equipment WHERE character_id=1 AND slot='HEAD'") == 32L,
        "failed unequip altered equipped slot");
  }

  private static void verifyNullInstanceLegacyEquipAndUnequip(Database db) throws Exception {
    var dao = new EquipmentActionDao(db);
    exec(db,
        "INSERT INTO character_equipment(character_id,slot,equip_id,instance_id,source) VALUES(1,'CHEST',6,NULL,'legacy-alias')",
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id,item_row_id,stack_count,equipped,tab,expire_time) VALUES"
            + "(40,1,4,4,40,'IRON_ARMOR',6,1,0,4,'')");

    // Unequipping a NULL-instance legacy slot must remain rejected and not invent a bag row.
    expectIllegalArgument(() -> dao.change(1, new EquipmentActionCodec.Request("BASIC", 1, "EQUIPMENT_TAB", 5), false),
        "unequip of NULL instance_id legacy slot must be rejected");
    require(scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=1 AND tab=4 AND slot_index=5 AND equipped=0") == 0,
        "unequip of NULL instance fabricated a bag row");

    // Equipping a valid item into the NULL-instance legacy slot must succeed and overwrite character_equipment.
    var change = dao.change(1, new EquipmentActionCodec.Request("BASIC", 1, "EQUIPMENT_TAB", 4), true);
    require(change.equippedInstance() == 40L, "equip over NULL instance_id must succeed");
    require(scalar(db, "SELECT instance_id FROM character_equipment WHERE character_id=1 AND slot='CHEST'") == 40L,
        "character_equipment.instance_id not updated from NULL");
    require(scalar(db, "SELECT equipped FROM character_inventory WHERE id=40") == 1,
        "new chest armor not marked equipped");
  }

  private static void verifyConcurrencyAndRollback(Database db) throws Exception {
    var consumeDao = new ConsumableUseDao(db);
    var equipDao = new EquipmentActionDao(db);
    exec(db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id,item_row_id,stack_count,equipped,tab,expire_time) VALUES"
            + "(50,1,12,12,50,'MEGA_HORN',4,1,0,1,'" + FUTURE + "'),"
            + "(51,1,6,6,51,'IRON_HELM',5,1,0,4,''),"
            + "(52,1,13,13,52,'GOLD_BOX',2,1,0,1,'')");

    long megaEventsBefore = scalar(db, "SELECT count(*) FROM character_item_use_event WHERE inventory_id=50");
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      CountDownLatch startMega = new CountDownLatch(1);
      Future<ConsumableUseDao.Outcome> m1 = pool.submit(() -> {
        startMega.await();
        return consumeDao.consumeMegaphone(1, 1, 12, true, false);
      });
      Future<ConsumableUseDao.Outcome> m2 = pool.submit(() -> {
        startMega.await();
        return consumeDao.consumeMegaphone(1, 1, 12, true, false);
      });
      startMega.countDown();
      int megaOk = (m1.get().ok() ? 1 : 0) + (m2.get().ok() ? 1 : 0);
      require(megaOk == 1, "concurrent megaphone must succeed exactly once, got " + megaOk);
      require(scalar(db, "SELECT count(*) FROM character_inventory WHERE id=50") == 0, "consumed megaphone row remains");
      require(scalar(db, "SELECT count(*) FROM character_item_use_event WHERE inventory_id=50") == megaEventsBefore + 1,
          "concurrent megaphone event count mismatch");

      equipDao.change(1, new EquipmentActionCodec.Request("BASIC", 0, "EQUIPMENT_TAB", 7), false);
      CountDownLatch startEquip = new CountDownLatch(1);
      var req = new EquipmentActionCodec.Request("BASIC", 0, "EQUIPMENT_TAB", 6);
      Future<Boolean> e1 = pool.submit(() -> {
        startEquip.await();
        try {
          equipDao.change(1, req, true);
          return true;
        } catch (IllegalStateException ignored) {
          return false;
        }
      });
      Future<Boolean> e2 = pool.submit(() -> {
        startEquip.await();
        try {
          equipDao.change(1, req, true);
          return true;
        } catch (IllegalStateException ignored) {
          return false;
        }
      });
      startEquip.countDown();
      int equipOk = (e1.get() ? 1 : 0) + (e2.get() ? 1 : 0);
      require(equipOk == 1, "concurrent equip must succeed exactly once, got " + equipOk);
      require(scalar(db, "SELECT instance_id FROM character_equipment WHERE character_id=1 AND slot='HEAD'") == 51L,
          "concurrent equip final head instance mismatch");
    } finally {
      pool.shutdownNow();
    }

    // Trigger rollback on package open preserves gold and stack count.
    long goldBefore = scalar(db, "SELECT gold FROM game_character WHERE id=1");
    exec(db, "CREATE TRIGGER abort_use_event BEFORE INSERT ON character_item_use_event BEGIN SELECT RAISE(ABORT,'forced rollback'); END");
    boolean rolledBack = false;
    try {
      consumeDao.open(1, 1, 13, true, false, "GOLD_BOX", 1, Map.of());
    } catch (IllegalStateException expected) {
      rolledBack = expected.getCause() != null && expected.getCause().getMessage().contains("forced rollback");
    } finally {
      exec(db, "DROP TRIGGER abort_use_event");
    }
    require(rolledBack, "package rollback did not trigger");
    require(scalar(db, "SELECT gold FROM game_character WHERE id=1") == goldBefore, "gold changed after rollback");
    require(scalar(db, "SELECT stack_count FROM character_inventory WHERE id=52") == 1, "package stack changed after rollback");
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

  private static long scalar(Database db, String query) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); var rs = st.executeQuery(query)) {
      require(rs.next(), "missing scalar row for: " + query);
      return rs.getLong(1);
    }
  }

  private static void exec(Database db, String... statements) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      for (String s : statements) {
        st.execute(s);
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

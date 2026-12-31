/* 【模块职责】离线对抗与并发回归验证带冷却礼包禁批量开启及喇叭/礼包负冷却事务回滚。
 * 【上游入口与下游输出】直接驱动 ConsumableUseDao 与独立 SQLite 夹具验证库存、冷却与事件账本。
 * 【线程模型与不变量】覆盖单线程拒批、并发单开守恒、无冷却批量不变、负冷却与溢出回滚后连接可复用。
 * 【安全修改指南（供人类与轻量 AI 阅读）】以 java -ea org.jfzr.data.dao.ConsumableCooldownBatchAndRollbackRegression 运行。
 */
package org.jfzr.data.dao;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.jfzr.data.Database;
import org.jfzr.protocol.ConsumableUseCodec;
import org.jfzr.protocol.PackageUseCodec;

public final class ConsumableCooldownBatchAndRollbackRegression {
  private ConsumableCooldownBatchAndRollbackRegression() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-consumable-cooldown-");
    try (Database db = new Database(tempDir.resolve("regression.db").toString())) {
      seedSchema(db);
      verifyCooldownPackageRejectsBatchOpen(db);
      verifyCooldownPackageSingleOpen(db);
      verifyConcurrentSingleOpenConservation(db);
      verifyZeroAndNoCooldownPackagesStillAllowBatchOpen(db);
      verifyNegativeCooldownRollsBackAndReusesConnection(db);
      verifyOverflowCooldownRollsBackAndReusesConnection(db);
      verifyNullEmptyAndNonNumericCooldownsFailClosedAndReuseConnection(db);
      verifyFractionalCooldownEnforcesBatchRejectAndPersistsMillis(db);
      verifyPositiveCooldownMegaphoneEnforcesInterval(db);
      System.out.println("PASS ConsumableCooldownBatchAndRollbackRegression");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void seedSchema(Database db) throws Exception {
    exec(db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY,class_id INTEGER,level INTEGER,gold INTEGER)",
        "CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY,Id TEXT,ClassType INTEGER)",
        "CREATE TABLE character_inventory_expansion(character_id INTEGER,paid_expand_level INTEGER)",
        "CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INTEGER,SlotSize INTEGER,CashInventoryNumber INTEGER,src_file TEXT)",
        "CREATE TABLE inventory_tab_map(code TEXT,scope TEXT,tab_value INTEGER)",
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,InventoryTab TEXT,MaxStackCount INTEGER,MaxPossessionLimit INTEGER,Grade TEXT,EquipInfo_MaxDurability REAL)",
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER,slot_key INTEGER,slot_index INTEGER,item_serial INTEGER,item_serial_hi INTEGER DEFAULT 0,item_id TEXT,item_row_id INTEGER,grade TEXT DEFAULT 'NORMAL',durability REAL DEFAULT 100,stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,tab INTEGER,option_choice TEXT DEFAULT '',expire_time TEXT,UNIQUE(character_id,tab,slot_index))",
        "CREATE TABLE gameplay_setting(key TEXT,value TEXT)",
        "CREATE TABLE ItemCooldownInfo(row_id INTEGER PRIMARY KEY,Id TEXT,Cooldown INTEGER,src_file TEXT)",
        "CREATE TABLE consumable_item_definition(item_id TEXT PRIMARY KEY,definition_xml TEXT)",
        "CREATE TABLE consumable_package_definition(package_id TEXT PRIMARY KEY,definition_xml TEXT)",
        "CREATE TABLE character_item_cooldown(character_id INTEGER,category TEXT,expires_ms INTEGER,PRIMARY KEY(character_id,category))",
        "CREATE TABLE character_item_use_event(event_id TEXT,character_id INTEGER,item_id TEXT,inventory_id INTEGER,effect TEXT,result_detail TEXT)",
        "INSERT INTO game_character VALUES(1,1,20,1000),(2,1,20,1000),(3,1,20,1000)",
        "INSERT INTO ClassInfo VALUES(1,'WARRIOR',1)",
        "INSERT INTO InventoryExtendLevelInfo VALUES(1,32,0,'GeneralInfo_CN.xml')",
        "INSERT INTO gameplay_setting VALUES('consumable.max_package_open','10')",
        "INSERT INTO inventory_tab_map VALUES('CONSUME_TAB','ROLE',1),('REWARD_TAB','ROLE',2)",
        "INSERT INTO ItemCooldownInfo VALUES(1,'CD_60S',60,'Item/ItemCooldown_CN.xml'),(2,'CD_ZERO',0,'Item/ItemCooldown_CN.xml'),(3,'CD_NEG',-5,'Item/ItemCooldown_CN.xml'),(4,'CD_MIN',-9223372036854775808,'Item/ItemCooldown_CN.xml'),(5,'CD_OVERFLOW',9223372036854775807,'Item/ItemCooldown_CN.xml'),(6,'CD_ADD_OVERFLOW',9223372036854775,'Item/ItemCooldown_CN.xml'),(7,'CD_NULL',NULL,'Item/ItemCooldown_CN.xml'),(8,'CD_EMPTY','','Item/ItemCooldown_CN.xml'),(9,'CD_TEXT','abc','Item/ItemCooldown_CN.xml'),(10,'CD_INF','Infinity','Item/ItemCooldown_CN.xml'),(11,'CD_FRAC_HALF','0.5','Item/ItemCooldown_CN.xml'),(12,'CD_FRAC_TINY','0.0001','Item/ItemCooldown_CN.xml')",
        "INSERT INTO ItemInfo VALUES(1,'BOX_CD_60','CONSUME_TAB',20,0,'NORMAL',0),(2,'BOX_NO_CD','CONSUME_TAB',20,0,'NORMAL',0),(3,'BOX_BLANK_CD','CONSUME_TAB',20,0,'NORMAL',0),(4,'BOX_ZERO_CD','CONSUME_TAB',20,0,'NORMAL',0),(5,'BOX_NEG_CD','CONSUME_TAB',20,0,'NORMAL',0),(6,'BOX_OVERFLOW_CD','CONSUME_TAB',20,0,'NORMAL',0),(7,'MEGA_NEG','CONSUME_TAB',20,0,'NORMAL',0),(8,'MEGA_MIN','CONSUME_TAB',20,0,'NORMAL',0),(9,'MEGA_NONE','CONSUME_TAB',20,0,'NORMAL',0),(10,'MEGA_60S','CONSUME_TAB',20,0,'NORMAL',0),(11,'MEGA_OVERFLOW','CONSUME_TAB',20,0,'NORMAL',0),(12,'REWARD_GEM','REWARD_TAB',100,0,'NORMAL',0),(13,'BOX_ADD_OVERFLOW_CD','CONSUME_TAB',20,0,'NORMAL',0),(14,'BOX_NULL_CD','CONSUME_TAB',20,0,'NORMAL',0),(15,'BOX_EMPTY_CD','CONSUME_TAB',20,0,'NORMAL',0),(16,'BOX_TEXT_CD','CONSUME_TAB',20,0,'NORMAL',0),(17,'BOX_INF_CD','CONSUME_TAB',20,0,'NORMAL',0),(18,'MEGA_NULL','CONSUME_TAB',20,0,'NORMAL',0),(19,'BOX_FRAC_HALF','CONSUME_TAB',20,0,'NORMAL',0),(20,'BOX_FRAC_TINY','CONSUME_TAB',20,0,'NORMAL',0)");
    seedDefinitions(db);
  }

  private static void seedDefinitions(Database db) throws Exception {
    exec(db,
        pkgItemSql("BOX_CD_60", "CD_60S"),
        pkgItemSql("BOX_NO_CD", "NONE"),
        pkgItemSql("BOX_BLANK_CD", ""),
        pkgItemSql("BOX_ZERO_CD", "CD_ZERO"),
        pkgItemSql("BOX_NEG_CD", "CD_NEG"),
        pkgItemSql("BOX_OVERFLOW_CD", "CD_OVERFLOW"),
        pkgItemSql("BOX_ADD_OVERFLOW_CD", "CD_ADD_OVERFLOW"),
        pkgItemSql("BOX_NULL_CD", "CD_NULL"),
        pkgItemSql("BOX_EMPTY_CD", "CD_EMPTY"),
        pkgItemSql("BOX_TEXT_CD", "CD_TEXT"),
        pkgItemSql("BOX_INF_CD", "CD_INF"),
        pkgItemSql("BOX_FRAC_HALF", "CD_FRAC_HALF"),
        pkgItemSql("BOX_FRAC_TINY", "CD_FRAC_TINY"),
        megaItemSql("MEGA_NEG", "CD_NEG"),
        megaItemSql("MEGA_MIN", "CD_MIN"),
        megaItemSql("MEGA_NONE", "NONE"),
        megaItemSql("MEGA_60S", "CD_60S"),
        megaItemSql("MEGA_OVERFLOW", "CD_OVERFLOW"),
        megaItemSql("MEGA_NULL", "CD_NULL"),
        pkgRuleSql("BOX_CD_60"),
        pkgRuleSql("BOX_NO_CD"),
        pkgRuleSql("BOX_BLANK_CD"),
        pkgRuleSql("BOX_ZERO_CD"),
        pkgRuleSql("BOX_NEG_CD"),
        pkgRuleSql("BOX_OVERFLOW_CD"),
        pkgRuleSql("BOX_ADD_OVERFLOW_CD"),
        pkgRuleSql("BOX_NULL_CD"),
        pkgRuleSql("BOX_EMPTY_CD"),
        pkgRuleSql("BOX_TEXT_CD"),
        pkgRuleSql("BOX_INF_CD"),
        pkgRuleSql("BOX_FRAC_HALF"),
        pkgRuleSql("BOX_FRAC_TINY"));
  }

  private static String pkgItemSql(String id, String category) {
    String xml =
        "<item><UsableInfo><UseEffect value=\"OPEN_ITEMPACKAGE\"/><CanUseInVillage value=\"true\"/>"
            + "<CooldownCategory value=\"" + category + "\"/>"
            + "<Params><item type=\"pair\"><key value=\"ItemPackageId\"/><value value=\"" + id
            + "\"/></item></Params></UsableInfo></item>";
    return "INSERT INTO consumable_item_definition VALUES('" + id + "','" + xml + "')";
  }

  private static String megaItemSql(String id, String category) {
    String xml =
        "<item><UsableInfo><UseEffect value=\"USE_MEGAPHONE\"/><CanUseInVillage value=\"true\"/>"
            + "<CooldownCategory value=\"" + category + "\"/></UsableInfo></item>";
    return "INSERT INTO consumable_item_definition VALUES('" + id + "','" + xml + "')";
  }

  private static String pkgRuleSql(String id) {
    String xml =
        "<pkg><ItemPackageType value=\"NORMAL\"/><ItemPackageOpenType value=\"NORMAL\"/>"
            + "<PackageLists><item><ContainedItems><item><Probability value=\"1\"/>"
            + "<InfoType value=\"DEFAULT\"/><ItemList><item><Id value=\"REWARD_GEM\"/>"
            + "<Count value=\"1\"/></item></ItemList></item></ContainedItems></item>"
            + "</PackageLists></pkg>";
    return "INSERT INTO consumable_package_definition VALUES('" + id + "','" + xml + "')";
  }

  private static void verifyCooldownPackageRejectsBatchOpen(Database db) throws Exception {
    var dao = new ConsumableUseDao(db);
    exec(db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id,item_row_id,stack_count,equipped,tab) "
            + "VALUES(100,1,0,0,100,'BOX_CD_60',1,5,0,1)");

    var batch5 = dao.open(1, 1, 0, true, false, "BOX_CD_60", 5, Map.of());
    require("INVALID_OPEN_COUNT".equals(batch5.code()), "batch 5 with cooldown must reject: " + batch5.code());
    require(PackageUseCodec.result(batch5.code()) == 19, "INVALID_OPEN_COUNT wire code must stay 19");
    var batch2 = dao.open(1, 1, 0, true, false, "BOX_CD_60", 2, Map.of());
    require("INVALID_OPEN_COUNT".equals(batch2.code()), "batch 2 with cooldown must reject: " + batch2.code());

    require(scalar(db, "SELECT stack_count FROM character_inventory WHERE id=100") == 5,
        "rejected batch open must not debit stack");
    require(scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=1 AND item_id='REWARD_GEM'") == 0,
        "rejected batch open must not grant reward");
    require(scalar(db, "SELECT count(*) FROM character_item_cooldown WHERE character_id=1") == 0,
        "rejected batch open must not write cooldown");
    require(scalar(db, "SELECT count(*) FROM character_item_use_event WHERE character_id=1") == 0,
        "rejected batch open must not log event");
  }

  private static void verifyCooldownPackageSingleOpen(Database db) throws Exception {
    var dao = new ConsumableUseDao(db);
    long beforeMs = System.currentTimeMillis();
    var first = dao.open(1, 1, 0, true, false, "BOX_CD_60", 1, Map.of());
    require(first.ok() && first.remaining() == 4, "first single open must succeed: " + first.code());
    long expiresMs = scalar(db, "SELECT expires_ms FROM character_item_cooldown WHERE character_id=1 AND category='CD_60S'");
    require(expiresMs >= beforeMs + 59_000L && expiresMs <= System.currentTimeMillis() + 65_000L,
        "cooldown duration must be ~60s, got " + (expiresMs - beforeMs));

    var second = dao.open(1, 1, 0, true, false, "BOX_CD_60", 1, Map.of());
    require("COOLDOWN_NOT_FINISHED".equals(second.code()), "immediate second open must fail cooldown: " + second.code());
    require(scalar(db, "SELECT stack_count FROM character_inventory WHERE id=100") == 4, "stack must stay 4");
    require(scalar(db, "SELECT sum(stack_count) FROM character_inventory WHERE character_id=1 AND item_id='REWARD_GEM'") == 1,
        "reward count must stay 1");
  }

  private static void verifyConcurrentSingleOpenConservation(Database db) throws Exception {
    var dao = new ConsumableUseDao(db);
    // 独立角色多线程并发同时单开，必须恰好 1 成功、其余返回 COOLDOWN_NOT_FINISHED，总量 100% 守恒。
    exec(db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id,item_row_id,stack_count,equipped,tab) "
            + "VALUES(200,2,0,0,200,'BOX_CD_60',1,5,0,1)");
    int threads = 6;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CountDownLatch gate = new CountDownLatch(1);
    List<Future<ConsumableUseDao.Outcome>> futures = new ArrayList<>();
    try {
      for (int i = 0; i < threads; i++) {
        futures.add(pool.submit(() -> {
          gate.await();
          return dao.open(2, 1, 0, true, false, "BOX_CD_60", 1, Map.of());
        }));
      }
      gate.countDown();
      int okCount = 0;
      int cooldownCount = 0;
      for (var future : futures) {
        var outcome = future.get();
        if (outcome.ok()) {
          okCount++;
        } else if ("COOLDOWN_NOT_FINISHED".equals(outcome.code())) {
          cooldownCount++;
        } else {
          throw new AssertionError("unexpected concurrent outcome: " + outcome.code());
        }
      }
      require(okCount == 1 && cooldownCount == threads - 1,
          "expected 1 ok and " + (threads - 1) + " cooldown rejects, got ok=" + okCount + " cd=" + cooldownCount);
    } finally {
      pool.shutdownNow();
    }
    require(scalar(db, "SELECT stack_count FROM character_inventory WHERE id=200") == 4,
        "concurrent stack conservation failed");
    require(scalar(db, "SELECT sum(stack_count) FROM character_inventory WHERE character_id=2 AND item_id='REWARD_GEM'") == 1,
        "concurrent reward conservation failed");
    require(scalar(db, "SELECT count(*) FROM character_item_use_event WHERE character_id=2") == 1,
        "concurrent event count must be 1");
  }

  private static void verifyZeroAndNoCooldownPackagesStillAllowBatchOpen(Database db) throws Exception {
    var dao = new ConsumableUseDao(db);
    exec(db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id,item_row_id,stack_count,equipped,tab) VALUES"
            + "(300,3,0,0,300,'BOX_NO_CD',2,5,0,1),"
            + "(301,3,1,1,301,'BOX_BLANK_CD',3,5,0,1),"
            + "(302,3,2,2,302,'BOX_ZERO_CD',4,5,0,1)");

    var noneBatch = dao.open(3, 1, 0, true, false, "BOX_NO_CD", 5, Map.of());
    require(noneBatch.ok() && noneBatch.remaining() == 0, "NONE cooldown batch must succeed: " + noneBatch.code());
    var blankBatch = dao.open(3, 1, 1, true, false, "BOX_BLANK_CD", 5, Map.of());
    require(blankBatch.ok() && blankBatch.remaining() == 0, "blank cooldown batch must succeed: " + blankBatch.code());
    var zeroBatch = dao.open(3, 1, 2, true, false, "BOX_ZERO_CD", 5, Map.of());
    require(zeroBatch.ok() && zeroBatch.remaining() == 0, "zero cooldown batch must succeed: " + zeroBatch.code());

    require(scalar(db, "SELECT sum(stack_count) FROM character_inventory WHERE character_id=3 AND item_id='REWARD_GEM'") == 15,
        "batch rewards must total 15");
    require(scalar(db, "SELECT count(*) FROM character_item_cooldown WHERE character_id=3") == 0,
        "zero/no-cooldown packages must not write cooldown rows");
  }

  private static void verifyNegativeCooldownRollsBackAndReusesConnection(Database db) throws Exception {
    var dao = new ConsumableUseDao(db);
    exec(db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id,item_row_id,stack_count,equipped,tab) VALUES"
            + "(400,3,5,5,400,'BOX_NEG_CD',5,3,0,1),"
            + "(401,3,6,6,401,'MEGA_NEG',7,3,0,1),"
            + "(402,3,7,7,402,'MEGA_MIN',8,3,0,1),"
            + "(403,3,8,8,403,'MEGA_NONE',9,3,0,1)");

    var negPkg = dao.open(3, 1, 5, true, false, "BOX_NEG_CD", 1, Map.of());
    require("UNKNOWN_COOLDOWN".equals(negPkg.code()), "negative cooldown package must fail closed: " + negPkg.code());
    var negMega = dao.consumeMegaphone(3, 1, 6, true, false);
    require("UNKNOWN_COOLDOWN".equals(negMega.code()), "negative cooldown megaphone must fail closed: " + negMega.code());
    require(ConsumableUseCodec.result(negMega.code()) == 17, "UNKNOWN_COOLDOWN wire code must stay 17");
    var minMega = dao.consumeMegaphone(3, 1, 7, true, false);
    require("UNKNOWN_COOLDOWN".equals(minMega.code()), "Long.MIN_VALUE cooldown megaphone must fail closed: " + minMega.code());

    require(scalar(db, "SELECT stack_count FROM character_inventory WHERE id=400") == 3, "neg pkg debited");
    require(scalar(db, "SELECT stack_count FROM character_inventory WHERE id=401") == 3, "neg mega debited");
    require(scalar(db, "SELECT stack_count FROM character_inventory WHERE id=402") == 3, "min mega debited");

    // 验证事务已正确 ROLLBACK，同一 Database 的后续写事务立即可用无 SQLITE_BUSY/锁残留。
    var followup = dao.consumeMegaphone(3, 1, 8, true, false);
    require(followup.ok() && followup.remaining() == 2, "connection must be reusable after negative cooldown rollback");
  }

  private static void verifyOverflowCooldownRollsBackAndReusesConnection(Database db) throws Exception {
    var dao = new ConsumableUseDao(db);
    exec(db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id,item_row_id,stack_count,equipped,tab) VALUES"
            + "(500,3,9,9,500,'BOX_OVERFLOW_CD',6,2,0,1),"
            + "(501,3,10,10,501,'MEGA_OVERFLOW',11,2,0,1),"
            + "(502,3,12,12,502,'BOX_ADD_OVERFLOW_CD',13,2,0,1)");

    var mulPkg = dao.open(3, 1, 9, true, false, "BOX_OVERFLOW_CD", 1, Map.of());
    require("UNKNOWN_COOLDOWN".equals(mulPkg.code()), "multiply overflow pkg must fail closed: " + mulPkg.code());
    var mulMega = dao.consumeMegaphone(3, 1, 10, true, false);
    require("UNKNOWN_COOLDOWN".equals(mulMega.code()), "multiply overflow mega must fail closed: " + mulMega.code());
    var addPkg = dao.open(3, 1, 12, true, false, "BOX_ADD_OVERFLOW_CD", 1, Map.of());
    require("UNKNOWN_COOLDOWN".equals(addPkg.code()), "addExact overflow pkg must fail closed: " + addPkg.code());

    require(scalar(db, "SELECT stack_count FROM character_inventory WHERE id=500") == 2, "overflow pkg debited");
    require(scalar(db, "SELECT stack_count FROM character_inventory WHERE id=501") == 2, "overflow mega debited");
    require(scalar(db, "SELECT stack_count FROM character_inventory WHERE id=502") == 2, "add overflow pkg debited");

    var followup = dao.consumeMegaphone(3, 1, 8, true, false);
    require(followup.ok() && followup.remaining() == 1, "database must remain writable after overflow rollback");
  }

  private static void verifyNullEmptyAndNonNumericCooldownsFailClosedAndReuseConnection(Database db)
      throws Exception {
    var dao = new ConsumableUseDao(db);
    exec(db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id,item_row_id,stack_count,equipped,tab) VALUES"
            + "(700,3,13,13,700,'BOX_NULL_CD',14,5,0,1),"
            + "(701,3,14,14,701,'BOX_EMPTY_CD',15,5,0,1),"
            + "(702,3,15,15,702,'BOX_TEXT_CD',16,5,0,1),"
            + "(703,3,16,16,703,'BOX_INF_CD',17,5,0,1),"
            + "(704,3,17,17,704,'MEGA_NULL',18,2,0,1)");

    require("UNKNOWN_COOLDOWN".equals(dao.open(3, 1, 13, true, false, "BOX_NULL_CD", 5, Map.of()).code()),
        "NULL cooldown must return UNKNOWN_COOLDOWN");
    require("UNKNOWN_COOLDOWN".equals(dao.open(3, 1, 14, true, false, "BOX_EMPTY_CD", 5, Map.of()).code()),
        "empty cooldown must return UNKNOWN_COOLDOWN");
    require("UNKNOWN_COOLDOWN".equals(dao.open(3, 1, 15, true, false, "BOX_TEXT_CD", 5, Map.of()).code()),
        "non-numeric cooldown must return UNKNOWN_COOLDOWN");
    require("UNKNOWN_COOLDOWN".equals(dao.open(3, 1, 16, true, false, "BOX_INF_CD", 1, Map.of()).code()),
        "non-finite Infinity cooldown must return UNKNOWN_COOLDOWN");
    require("UNKNOWN_COOLDOWN".equals(dao.consumeMegaphone(3, 1, 17, true, false).code()),
        "NULL cooldown megaphone must return UNKNOWN_COOLDOWN");

    require(scalar(db, "SELECT stack_count FROM character_inventory WHERE id=700") == 5, "null pkg debited");
    require(scalar(db, "SELECT stack_count FROM character_inventory WHERE id=701") == 5, "empty pkg debited");
    require(scalar(db, "SELECT stack_count FROM character_inventory WHERE id=702") == 5, "text pkg debited");
    require(scalar(db, "SELECT stack_count FROM character_inventory WHERE id=703") == 5, "inf pkg debited");
    require(scalar(db, "SELECT stack_count FROM character_inventory WHERE id=704") == 2, "null mega debited");

    var followup = dao.consumeMegaphone(3, 1, 8, true, false);
    require(followup.ok() && followup.remaining() == 0,
        "connection must remain reusable after NULL/empty/text cooldown rollbacks");
  }

  private static void verifyFractionalCooldownEnforcesBatchRejectAndPersistsMillis(Database db)
      throws Exception {
    var dao = new ConsumableUseDao(db);
    exec(db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id,item_row_id,stack_count,equipped,tab) VALUES"
            + "(800,3,18,18,800,'BOX_FRAC_HALF',19,5,0,1),"
            + "(801,3,19,19,801,'BOX_FRAC_TINY',20,5,0,1)");

    var halfBatch = dao.open(3, 1, 18, true, false, "BOX_FRAC_HALF", 5, Map.of());
    require("INVALID_OPEN_COUNT".equals(halfBatch.code()),
        "0.5s cooldown batch open must be rejected: " + halfBatch.code());
    require(scalar(db, "SELECT stack_count FROM character_inventory WHERE id=800") == 5,
        "rejected 0.5s batch must not debit stack");
    require(scalar(db, "SELECT count(*) FROM character_item_cooldown WHERE character_id=3 AND category='CD_FRAC_HALF'") == 0,
        "rejected 0.5s batch must not write cooldown");

    long beforeHalf = System.currentTimeMillis();
    var halfSingle = dao.open(3, 1, 18, true, false, "BOX_FRAC_HALF", 1, Map.of());
    long afterHalf = System.currentTimeMillis();
    require(halfSingle.ok() && halfSingle.remaining() == 4, "0.5s single open must succeed: " + halfSingle.code());
    long halfExpires = scalar(db,
        "SELECT expires_ms FROM character_item_cooldown WHERE character_id=3 AND category='CD_FRAC_HALF'");
    require(halfExpires >= beforeHalf + 500L && halfExpires <= afterHalf + 500L,
        "0.5s cooldown expires_ms must equal startedAt + 500, got delta=" + (halfExpires - beforeHalf));

    var tinyBatch = dao.open(3, 1, 19, true, false, "BOX_FRAC_TINY", 5, Map.of());
    require("INVALID_OPEN_COUNT".equals(tinyBatch.code()),
        "sub-ms positive cooldown batch open must be rejected: " + tinyBatch.code());
    long beforeTiny = System.currentTimeMillis();
    var tinySingle = dao.open(3, 1, 19, true, false, "BOX_FRAC_TINY", 1, Map.of());
    long afterTiny = System.currentTimeMillis();
    require(tinySingle.ok() && tinySingle.remaining() == 4, "0.0001s single open must succeed: " + tinySingle.code());
    long tinyExpires = scalar(db,
        "SELECT expires_ms FROM character_item_cooldown WHERE character_id=3 AND category='CD_FRAC_TINY'");
    require(tinyExpires >= beforeTiny + 1L && tinyExpires <= afterTiny + 1L,
        "0.0001s cooldown must round up to 1ms, got delta=" + (tinyExpires - beforeTiny));
  }

  private static void verifyPositiveCooldownMegaphoneEnforcesInterval(Database db) throws Exception {
    var dao = new ConsumableUseDao(db);
    exec(db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id,item_row_id,stack_count,equipped,tab) "
            + "VALUES(600,3,11,11,600,'MEGA_60S',10,2,0,1)");

    var first = dao.consumeMegaphone(3, 1, 11, true, false);
    require(first.ok() && first.remaining() == 1, "first cooldown megaphone must succeed: " + first.code());
    var second = dao.consumeMegaphone(3, 1, 11, true, false);
    require("COOLDOWN_NOT_FINISHED".equals(second.code()), "second cooldown megaphone must fail: " + second.code());
    require(scalar(db, "SELECT stack_count FROM character_inventory WHERE id=600") == 1, "megaphone stack must stay 1");
  }

  private static void exec(Database db, String... sqls) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      for (String sql : sqls) {
        st.execute(sql);
      }
    }
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); var rs = st.executeQuery(sql)) {
      require(rs.next(), "missing scalar result for: " + sql);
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
      for (Path path : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}

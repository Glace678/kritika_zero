// 【模块职责】验证空奖励面板只读、钱包写失败整笔回滚与重复申领奖励只发一次。
// 【上游入口与下游输出】由常规 PhaseDProgressionRegression 在其自有临时 SQLite 库运行。
// 【线程模型与不变量】事务外的独立连接核对账本、库存及金币；不使用真实玩家存档。
// 【安全修改指南（供人类与轻量 AI 阅读）】保留第一次读取前后的 schema_version 和失败后重试。
package org.jfzr.feature;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;
import org.jfzr.data.dao.InventoryActionDao;
import org.jfzr.util.SlotKey;

public final class ProgressionReaderRegression {
  private static final String CLAIMS = "SELECT count(*) FROM sqlite_master WHERE name='progression_reward_claim'";

  private ProgressionReaderRegression() {}

  public static void main(String[] args) throws Exception {
    var folder = java.nio.file.Files.createDirectory(java.nio.file.Path.of(args[0]));
    try (var db = new Database(folder.resolve("owned-imprint.db").toString());
        var connection = db.open();
        var sql = connection.createStatement()) {
      seedImprint(connection, args[1]);
      String mode = args[1];
      sql.execute("CREATE TRIGGER ignored_imprint " + imprintTrigger(mode) + " BEGIN SELECT RAISE(IGNORE); END");
      boolean refused = false;
      try {
        performImprint(db, mode);
      } catch (SQLException failure) {
        refused = failure.getMessage().contains("Imprinting ");
      }
      String state = imprintState(connection);
      String initial = "100/2/" + (mode.equals("topup") ? "3/1" : "0/0") + "/0";
      System.out.printf("imprint %s refused=%s initial=%s actual=%s%n", mode, refused, initial, state);
      require(refused && initial.equals(state), "ignored imprint write committed a partial operation");
      sql.execute("DROP TRIGGER ignored_imprint");
      performImprint(db, mode);
      require(imprintState(connection).equals(imprintExpected(mode)), "normal imprint retry did not settle");
      require(number(connection, "SELECT stack_count FROM character_inventory WHERE character_id=22") == 9,
          "other role's imprint changed");
      System.out.println("PASS imprint wallet/material/result/slot rollback and ordinary retry");
    }
    verifyImprintingGuardrails(folder);
    verifyImprintingExpiryGuards(folder);
    verifyImprintingTradeEscrowGuards(folder);
    if (args[1].equals("equip")) {
      verifyImprintingSlotAndStockGuards(folder);
      verifyEquippedInstanceBindingAndGuards(folder);
    }
  }

  private static void verifyImprintingGuardrails(java.nio.file.Path folder) throws Exception {
    try (var db = new Database(folder.resolve("imprint-guardrails.db").toString());
        var connection = db.open();
        var sql = connection.createStatement()) {
      seedImprint(connection, "equip");
      sql.execute(
          "INSERT INTO character_inventory(id,character_id,slot_key,item_serial,item_row_id,item_id,tab,slot_index,stack_count,equipped,enhance_level) VALUES"
          + "(10,11,0,9010,0,'CheapPotion',1,0,20,0,0),"
          + "(11,11,2,9011,0,'NotInCatalog',3,2,5,0,0),"
          + "(12,11,1,9012,0,'OwnedImp',1,1,4,0,0)");
      long coinsBefore = number(connection, "SELECT coin_count FROM p8_imprinting_wallet WHERE character_id=11");
      long totalBefore = number(connection, "SELECT coalesce(sum(stack_count),0) FROM character_inventory WHERE character_id=11");
      expectIllegalArgument(() -> ImprintingStore.disassembleImprinting(db, 11, "CheapPotion", 0, 5),
          "non-catalog tab=1 item disassembly rejected");
      expectIllegalArgument(() -> ImprintingStore.disassembleImprinting(db, 11, "NotInCatalog", 0, 1),
          "non-catalog tab=3 item disassembly rejected");
      expectIllegalArgument(() -> ImprintingStore.disassembleImprinting(db, 11, "OwnedImp", 0, 3),
          "tab=1 copy of catalog item must not be consumed");
      expectIllegalArgument(() -> ImprintingStore.composeImprinting(db, 11, "OwnedImp", 0, 1),
          "grade=0 zero-material compose rejected");
      require(number(connection, "SELECT coin_count FROM p8_imprinting_wallet WHERE character_id=11") == coinsBefore,
          "rejected imprinting operations mutated wallet");
      require(number(connection, "SELECT coalesce(sum(stack_count),0) FROM character_inventory WHERE character_id=11") == totalBefore,
          "rejected imprinting operations mutated inventory");
    }
    verifyMissingCatalogFailClosed(folder);
    System.out.println("PASS imprinting fail-closed catalog, tab=3 isolation, and upgrade-only compose");
  }

  private static void verifyMissingCatalogFailClosed(java.nio.file.Path folder) throws Exception {
    try (var db = new Database(folder.resolve("imprint-missing-catalog.db").toString());
        var connection = db.open();
        var sql = connection.createStatement()) {
      seedImprint(connection, "equip");
      sql.execute("DROP TABLE ImprintingInfo");
      long coinsBefore = number(connection, "SELECT coin_count FROM p8_imprinting_wallet WHERE character_id=11");
      long totalBefore = number(connection, "SELECT coalesce(sum(stack_count),0) FROM character_inventory WHERE character_id=11");
      expectIllegalArgument(() -> ImprintingStore.equipImprinting(db, 11, 0, "OwnedImp", 0),
          "missing ImprintingInfo rejects equip");
      expectIllegalArgument(() -> ImprintingStore.disassembleImprinting(db, 11, "OwnedImp", 0, 1),
          "missing ImprintingInfo rejects disassemble");
      expectIllegalArgument(() -> ImprintingStore.composeImprinting(db, 11, "OwnedImp", 1, 1),
          "missing ImprintingInfo rejects compose");
      require(number(connection, "SELECT coin_count FROM p8_imprinting_wallet WHERE character_id=11") == coinsBefore,
          "missing catalog mutated wallet");
      require(number(connection, "SELECT coalesce(sum(stack_count),0) FROM character_inventory WHERE character_id=11") == totalBefore,
          "missing catalog mutated inventory");
    }
  }

  public static void verifyImprintingExpiryGuards(Path folder) throws Exception {
    try (var db = new Database(folder.resolve("imprint-expiry.db").toString());
        var connection = db.open();
        var sql = connection.createStatement()) {
      ProgressionSchema.ensureSchema(connection);
      sql.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY,delete_at INTEGER)");
      sql.execute("CREATE TABLE character_inventory("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,"
          + "slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,item_serial INTEGER NOT NULL,"
          + "item_serial_hi INTEGER DEFAULT 0,item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,"
          + "grade TEXT DEFAULT 'LOW',durability REAL DEFAULT 100,stack_count INTEGER DEFAULT 1,"
          + "equipped INTEGER DEFAULT 0,enhance_level INTEGER NOT NULL DEFAULT 0,"
          + "expire_time TEXT,tab INTEGER NOT NULL DEFAULT 0)");
      sql.execute("CREATE TABLE ImprintingInfo(Id TEXT PRIMARY KEY,BigImprintingTag TEXT)");
      sql.execute("INSERT INTO ImprintingInfo VALUES('TimedImp','')");
      sql.execute("INSERT INTO game_character VALUES(11,NULL)");
      sql.execute("INSERT INTO p8_imprinting_wallet VALUES(11,200)");
      sql.execute("INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
          + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,expire_time,tab) VALUES"
          + "(1,11," + SlotKey.of(0) + ",0,1,0,'TimedImp',0,'LOW',100,4,0,0,'2020-01-01 00:00:00',3),"
          + "(2,11," + SlotKey.of(1) + ",1,2,0,'TimedImp',0,'LOW',100,1,0,1,'2020-01-01 00:00:00',3)");
      long coinsBefore = number(connection, "SELECT coin_count FROM p8_imprinting_wallet WHERE character_id=11");
      expectIllegalArgument(() -> ImprintingStore.equipImprinting(db, 11, 0, "TimedImp", 0),
          "expired imprinting must not equip");
      expectIllegalArgument(() -> ImprintingStore.composeImprinting(db, 11, "TimedImp", 1, 1),
          "expired imprinting must not compose");
      expectIllegalArgument(() -> ImprintingStore.disassembleImprinting(db, 11, "TimedImp", 0, 1),
          "expired imprinting must not disassemble");
      require(number(connection, "SELECT coin_count FROM p8_imprinting_wallet WHERE character_id=11") == coinsBefore
          && number(connection, "SELECT stack_count FROM character_inventory WHERE id=1") == 4
          && number(connection, "SELECT count(*) FROM p8_imprinting_slot WHERE character_id=11") == 0,
          "expired imprinting rejections must not mutate wallet, inventory, or slots");
      sql.execute("INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
          + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,expire_time,tab) VALUES"
          + "(3,11," + SlotKey.of(2) + ",2,3,0,'TimedImp',0,'LOW',100,4,0,0,'2099-01-01 00:00:00',3)");
      require(ImprintingStore.equipImprinting(db, 11, 0, "TimedImp", 0) == 0,
          "unexpired timed imprinting must equip");
      long splitEquippedId = number(connection,
          "SELECT instance_id FROM p8_imprinting_slot WHERE character_id=11 AND slot_type=0");
      require("2099-01-01 00:00:00".equals(text(connection,
          "SELECT expire_time FROM character_inventory WHERE id=" + splitEquippedId)),
          "timed multi-stack equip split must preserve expire_time on equipped instance");
      sql.execute("DELETE FROM p8_imprinting_slot WHERE character_id=11");
      long coinsBeforeTimedDisasm = number(connection,
          "SELECT coin_count FROM p8_imprinting_wallet WHERE character_id=11");
      expectIllegalArgument(() -> ImprintingStore.disassembleImprinting(db, 11, "TimedImp", 0, 1),
          "未过期限时刻印不得被分解为永久刻印币");
      require(number(connection, "SELECT coin_count FROM p8_imprinting_wallet WHERE character_id=11")
              == coinsBeforeTimedDisasm
          && number(connection, "SELECT stack_count FROM character_inventory WHERE id=3") == 3
          && number(connection, "SELECT stack_count FROM character_inventory WHERE id=1") == 4,
          "拒绝限时刻印分解后钱包与库存堆叠必须保持不变");
      long coinsBeforeTimedCompose = number(connection,
          "SELECT coin_count FROM p8_imprinting_wallet WHERE character_id=11");
      expectIllegalArgument(() -> ImprintingStore.composeImprinting(db, 11, "TimedImp", 1, 1),
          "timed-only grade-0 imprinting must not compose into permanent grade-1");
      require(number(connection, "SELECT coin_count FROM p8_imprinting_wallet WHERE character_id=11")
              == coinsBeforeTimedCompose
          && number(connection, "SELECT stack_count FROM character_inventory WHERE id=3") == 3
          && number(connection, "SELECT count(*) FROM character_inventory WHERE character_id=11"
              + " AND enhance_level=1 AND COALESCE(expire_time,'')=''") == 0,
          "rejected timed compose must not mutate wallet or inventory");
      sql.execute("INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
          + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,expire_time,tab) VALUES"
          + "(10,11," + SlotKey.of(3) + ",3,10,0,'TimedImp',0,'LOW',100,2,0,0,NULL,3)");
      ImprintingStore.composeImprinting(db, 11, "TimedImp", 1, 1);
      require(number(connection, "SELECT count(*) FROM character_inventory WHERE id=10") == 0
          && number(connection, "SELECT stack_count FROM character_inventory WHERE id=3") == 3
          && number(connection, "SELECT stack_count FROM character_inventory WHERE id=1") == 4
          && number(connection, "SELECT stack_count FROM character_inventory WHERE id=2") == 1
          && number(connection, "SELECT count(*) FROM character_inventory WHERE character_id=11 AND enhance_level=1 AND COALESCE(expire_time,'')=''") == 1,
          "compose must consume permanent grade-0 and allocate permanent grade-1 without touching timed/expired stacks");
    }
    verifyTimedDisassemblePermanentOnlyGuards(folder);
    verifyTimedLifecycleAndCoinGuards(folder);
    System.out.println("PASS imprinting expire_time enforcement across equip, compose, and disassemble");
  }

  private static void verifyTimedDisassemblePermanentOnlyGuards(Path folder) throws Exception {
    try (var db = new Database(folder.resolve("imprint-timed-disasm.db").toString());
        var conn = db.open();
        var sql = conn.createStatement()) {
      ProgressionSchema.ensureSchema(conn);
      sql.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY,delete_at INTEGER)");
      sql.execute("CREATE TABLE character_inventory("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,"
          + "slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,item_serial INTEGER NOT NULL,"
          + "item_serial_hi INTEGER DEFAULT 0,item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,"
          + "grade TEXT DEFAULT 'LOW',durability REAL DEFAULT 100,stack_count INTEGER DEFAULT 1,"
          + "equipped INTEGER DEFAULT 0,enhance_level INTEGER NOT NULL DEFAULT 0,"
          + "expire_time TEXT,tab INTEGER NOT NULL DEFAULT 0)");
      sql.execute("CREATE TABLE ImprintingInfo(Id TEXT PRIMARY KEY,BigImprintingTag TEXT)");
      sql.execute("INSERT INTO ImprintingInfo VALUES('TimedImp','')");
      sql.execute("INSERT INTO game_character VALUES(11,NULL)");
      sql.execute("INSERT INTO p8_imprinting_wallet VALUES(11,50)");
      sql.execute("INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
          + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,expire_time,tab) VALUES"
          + "(1,11," + SlotKey.of(0) + ",0,1,0,'TimedImp',0,'LOW',100,3,0,0,'2099-12-31 23:59:59',3)");
      expectIllegalArgument(() -> ImprintingStore.disassembleImprinting(db, 11, "TimedImp", 0, 1),
          "仅持有未过期限时刻印时分解必须抛出 IllegalArgumentException");
      require(number(conn, "SELECT stack_count FROM character_inventory WHERE id=1") == 3
          && number(conn, "SELECT coin_count FROM p8_imprinting_wallet WHERE character_id=11") == 50,
          "未过期限时刻印分解被拒后库存与钱包必须完全不变");
      sql.execute("INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
          + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,expire_time,tab) VALUES"
          + "(2,11," + SlotKey.of(1) + ",1,2,0,'TimedImp',0,'LOW',100,1,0,0,NULL,3),"
          + "(3,11," + SlotKey.of(2) + ",2,3,0,'TimedImp',0,'LOW',100,1,0,0,'',3)");
      expectIllegalArgument(() -> ImprintingStore.disassembleImprinting(db, 11, "TimedImp", 0, 3),
          "永久堆叠不足 count 时不得混扣限时堆叠");
      require(number(conn, "SELECT stack_count FROM character_inventory WHERE id=1") == 3
          && number(conn, "SELECT stack_count FROM character_inventory WHERE id=2") == 1
          && number(conn, "SELECT stack_count FROM character_inventory WHERE id=3") == 1
          && number(conn, "SELECT coin_count FROM p8_imprinting_wallet WHERE character_id=11") == 50,
          "永久堆叠不足分解回滚后永久堆叠、限时堆叠与钱包均应保持不变");
      int coinsAfter = ImprintingStore.disassembleImprinting(db, 11, "TimedImp", 0, 2);
      require(coinsAfter == 52
          && number(conn, "SELECT coin_count FROM p8_imprinting_wallet WHERE character_id=11") == 52
          && number(conn, "SELECT count(*) FROM character_inventory WHERE id IN (2,3)") == 0
          && number(conn, "SELECT stack_count FROM character_inventory WHERE id=1") == 3,
          "永久刻印分解应仅消耗永久堆叠并正常发放刻印币，限时堆叠保持不变");
    }
  }

  private static void verifyTimedLifecycleAndCoinGuards(Path folder) throws Exception {
    try (var db = new Database(folder.resolve("imprint-timed-lifecycle.db").toString());
        var conn = db.open();
        var sql = conn.createStatement()) {
      ProgressionSchema.ensureSchema(conn);
      sql.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, level INTEGER NOT NULL DEFAULT 1, delete_at INTEGER)");
      sql.execute("CREATE TABLE character_inventory_expansion(character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER DEFAULT 0)");
      sql.execute("CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      sql.execute("CREATE TABLE inventory_tab_map(code TEXT, tab_value INTEGER, scope TEXT)");
      sql.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, MaxStackCount INTEGER, Grade TEXT, EquipInfo_MaxDurability REAL)");
      sql.execute("CREATE TABLE ImprintingInfo(Id TEXT PRIMARY KEY, BigImprintingTag TEXT)");
      sql.execute("CREATE TABLE character_inventory("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,"
          + "slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,item_serial INTEGER NOT NULL,"
          + "item_serial_hi INTEGER DEFAULT 0,item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,"
          + "grade TEXT DEFAULT 'LOW',durability REAL DEFAULT 100,stack_count INTEGER DEFAULT 1,"
          + "equipped INTEGER DEFAULT 0,enhance_level INTEGER NOT NULL DEFAULT 0,"
          + "expire_time TEXT,tab INTEGER NOT NULL DEFAULT 0)");
      sql.execute("INSERT INTO game_character VALUES(11,1,NULL)");
      sql.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,3,0,'GeneralInfo_CN.xml')");
      sql.execute("INSERT INTO inventory_tab_map VALUES('MATERIAL_TAB',3,'ROLE')");
      sql.execute("INSERT INTO ItemInfo VALUES(101,'TimedA','MATERIAL_TAB',10,'RARE',100.0),"
          + "(102,'PermB','MATERIAL_TAB',10,'RARE',100.0),(103,'Filler','MATERIAL_TAB',1,'LOW',100.0)");
      sql.execute("INSERT INTO ImprintingInfo VALUES('TimedA',''),('PermB','')");
      sql.execute("INSERT INTO p8_imprinting_wallet VALUES(11,100)");

      // 1. Timed single-stack equip & unequip must NOT merge into existing permanent stack of same item.
      sql.execute("INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
          + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,expire_time,tab) VALUES"
          + "(1,11," + SlotKey.of(0) + ",0,1,0,'TimedA',101,'RARE',100,1,0,0,'2099-01-01 00:00:00',3),"
          + "(2,11," + SlotKey.of(1) + ",1,2,0,'TimedA',101,'RARE',100,2,0,0,NULL,3)");
      require(ImprintingStore.equipImprinting(db, 11, 0, "TimedA", 0) == 0, "equip timed single stack");
      long timedEquippedId = number(conn, "SELECT instance_id FROM p8_imprinting_slot WHERE character_id=11 AND slot_type=0");
      require(timedEquippedId == 1L && "2099-01-01 00:00:00".equals(
          text(conn, "SELECT expire_time FROM character_inventory WHERE id=1")),
          "equipped timed single stack keeps expire_time");
      // Fill all 3 bag slots (slot 0, 1, 2) -> unequipping unexpired timed item must fail & roll back.
      sql.execute("INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
          + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,expire_time,tab) VALUES"
          + "(3,11," + SlotKey.of(0) + ",0,3,0,'Filler',103,'LOW',100,1,0,0,NULL,3),"
          + "(4,11," + SlotKey.of(2) + ",2,4,0,'Filler',103,'LOW',100,1,0,0,NULL,3)");
      expectIllegalArgument(() -> ImprintingStore.unequipImprinting(db, 11, 0),
          "unexpired timed unequip on full bag must not merge into permanent stack");
      require(number(conn, "SELECT stack_count FROM character_inventory WHERE id=2") == 2
          && number(conn, "SELECT count(*) FROM p8_imprinting_slot WHERE character_id=11 AND slot_type=0") == 1,
          "full-bag timed unequip rollback preserved permanent stack and slot");
      // Free slot 2 -> unequip returns timed item to slot 2 with expire_time intact, permanent stack stays 2.
      sql.execute("DELETE FROM character_inventory WHERE id=4");
      ImprintingStore.unequipImprinting(db, 11, 0);
      require(number(conn, "SELECT stack_count FROM character_inventory WHERE id=2") == 2
          && number(conn, "SELECT equipped FROM character_inventory WHERE id=1") == 0
          && "2099-01-01 00:00:00".equals(text(conn, "SELECT expire_time FROM character_inventory WHERE id=1")),
          "timed unequip returned to separate bag slot with expire_time intact and did not merge into permanent stack");

      // 2. Equipped timed imprinting expires -> unequip succeeds even on full bag, deleting expired row.
      require(ImprintingStore.equipImprinting(db, 11, 0, "TimedA", 0) == 0, "re-equip timed item");
      sql.execute("INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
          + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,expire_time,tab) VALUES"
          + "(5,11," + SlotKey.of(2) + ",2,5,0,'Filler',103,'LOW',100,1,0,0,NULL,3)");
      sql.execute("UPDATE character_inventory SET expire_time='2020-01-01 00:00:00' WHERE id=1");
      ImprintingStore.unequipImprinting(db, 11, 0);
      require(number(conn, "SELECT count(*) FROM p8_imprinting_slot WHERE character_id=11 AND slot_type=0") == 0
          && number(conn, "SELECT count(*) FROM character_inventory WHERE id=1") == 0,
          "expired equipped unequip on full bag must clear slot and delete expired row");

      // 3. Equipped timed imprinting expires -> equipImprinting with same (id, grade) replaces and deletes expired row.
      sql.execute("DELETE FROM character_inventory WHERE id=5");
      sql.execute("INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
          + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,expire_time,tab) VALUES"
          + "(6,11," + SlotKey.of(2) + ",2,6,0,'TimedA',101,'RARE',100,1,1,0,'2020-01-01 00:00:00',3)");
      sql.execute("UPDATE character_inventory SET slot_index=-1, slot_key=0 WHERE id=6");
      sql.execute("INSERT INTO p8_imprinting_slot(character_id,slot_type,imprinting_id,imprinting_grade,instance_id)"
          + " VALUES(11,0,'TimedA',0,6)");
      require(ImprintingStore.equipImprinting(db, 11, 0, "TimedA", 0) == 0,
          "equipping same id/grade over expired equipped instance must succeed");
      long replacedId = number(conn, "SELECT instance_id FROM p8_imprinting_slot WHERE character_id=11 AND slot_type=0");
      require(replacedId != 6L && number(conn, "SELECT count(*) FROM character_inventory WHERE id=6") == 0
          && number(conn, "SELECT count(*) FROM character_inventory WHERE id=" + replacedId + " AND equipped=1") == 1,
          "re-equipping over expired instance must delete expired row and bind fresh instance");

      // 4. ImprintingCoins.deductImprintingCoinsInTx rejects 0 and -500 without mutating wallet.
      long coinsBefore = number(conn, "SELECT coin_count FROM p8_imprinting_wallet WHERE character_id=11");
      expectIllegalArgument(() -> ImprintingCoins.deductImprintingCoinsInTx(conn, 11, 0),
          "deductImprintingCoinsInTx must reject 0");
      expectIllegalArgument(() -> ImprintingCoins.deductImprintingCoinsInTx(conn, 11, -500),
          "deductImprintingCoinsInTx must reject negative cost");
      require(number(conn, "SELECT coin_count FROM p8_imprinting_wallet WHERE character_id=11") == coinsBefore,
          "rejected non-positive deduct must not mutate wallet");
    }
    System.out.println("PASS imprinting timed split/unequip/expired-cleanup and coin deduct non-positive guards");
  }

  private static void seedImprint(Connection db, String mode) throws Exception {
    ProgressionSchema.ensureSchema(db);
    try (var sql = db.createStatement()) {
      sql.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY,delete_at INTEGER)");
      sql.execute("CREATE TABLE character_inventory("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,"
          + "slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,item_serial INTEGER NOT NULL,"
          + "item_serial_hi INTEGER DEFAULT 0,item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,"
          + "grade TEXT DEFAULT 'LOW',durability REAL DEFAULT 100,stack_count INTEGER DEFAULT 1,"
          + "equipped INTEGER DEFAULT 0,enhance_level INTEGER NOT NULL DEFAULT 0,"
          + "tab INTEGER NOT NULL DEFAULT 0)");
      sql.execute("CREATE TABLE ImprintingInfo(Id TEXT PRIMARY KEY,BigImprintingTag TEXT)");
      sql.execute("INSERT INTO ImprintingInfo VALUES('OwnedImp',''),('BigImp','BIG')");
      sql.execute("INSERT INTO game_character VALUES(11,NULL),(22,NULL)");
      sql.execute("INSERT INTO p8_imprinting_wallet VALUES(11,100)");
      sql.execute("INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
          + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,tab)"
          + " VALUES(1,11," + SlotKey.of(0) + ",0,1,0,'OwnedImp',0,'LOW',100,2,0,0,3),"
          + "(2,22," + SlotKey.of(0) + ",0,2,0,'OwnedImp',0,'LOW',100,9,0,0,3)");
      if (mode.equals("topup")) {
        sql.execute("INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
            + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,tab)"
            + " VALUES(3,11," + SlotKey.of(1) + ",1,3,0,'OwnedImp',0,'LOW',100,3,0,1,3)");
      }
    }
  }

  private static void verifyProductionCompose(Path folder) throws Exception {
    try (var db = new Database(folder.resolve("prod-imprint.db").toString())) {
      EquipmentMigration.apply(db);
      try (var connection = db.open(); var sql = connection.createStatement()) {
        seedProductionImprintSchema(connection, sql);
        // 1. First compose writes non-null slot_key, incrementing item_serial, and real item_row_id.
        ImprintingStore.composeImprinting(db, 11, "ProdImp", 0, 1);
        assertInventoryRow(connection, 0, 1, 0, 42L, "RARE", 55.5, 1L);
        // 2. Compose 3 more with MaxStackCount=2: tops up slot 0 to 2 and splits 2 into slot 1.
        ImprintingStore.composeImprinting(db, 11, "ProdImp", 0, 3);
        assertInventoryRow(connection, 0, 2, 0, 42L, "RARE", 55.5, 1L);
        assertInventoryRow(connection, 1, 2, 0, 42L, "RARE", 55.5, 2L);
        // 3. Grade-1 compose consumes 2x grade-0 from slot 0 and reuses the freed slot 0.
        ImprintingStore.composeImprinting(db, 11, "ProdImp", 1, 1);
        assertInventoryRow(connection, 0, 1, 1, 42L, "RARE", 55.5, 3L);
        require(number(connection, "SELECT stack_count FROM character_inventory WHERE character_id=11 AND slot_index=1") == 2,
            "slot 1 grade-0 stack should remain untouched");
        // 4. Fill remaining slot 2 so all 3 slots are occupied, then verify full-bag rollback.
        ImprintingStore.composeImprinting(db, 11, "ProdImp", 0, 2);
        assertInventoryRow(connection, 2, 2, 0, 42L, "RARE", 55.5, 4L);
        assertFullBagComposeRollsBack(db, connection, 0, 1);
        // 5. Full-bag upgrade compose must also roll back consumed grade-0 materials and coins.
        sql.execute("UPDATE character_inventory SET stack_count=2 WHERE character_id=11 AND slot_index=0");
        sql.execute("UPDATE character_inventory SET stack_count=3 WHERE character_id=11 AND slot_index IN (1,2)");
        assertFullBagComposeRollsBack(db, connection, 1, 1);
      }
    }
    System.out.println("PASS production-schema imprint compose slot_key/serial/maxStack/reuse/capacity rollback");
  }

  private static void assertFullBagComposeRollsBack(
      Database db, Connection connection, int grade, int count) throws Exception {
    long coinsBefore = number(connection, "SELECT coin_count FROM p8_imprinting_wallet WHERE character_id=11");
    long g0Before = number(connection, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=11 AND enhance_level=0");
    long g1Before = number(connection, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=11 AND enhance_level=1");
    boolean rejected = false;
    try {
      ImprintingStore.composeImprinting(db, 11, "ProdImp", grade, count);
    } catch (IllegalArgumentException expected) {
      rejected = expected.getMessage().contains("capacity");
    }
    require(rejected, "full-bag compose must throw IllegalArgumentException");
    require(number(connection, "SELECT coin_count FROM p8_imprinting_wallet WHERE character_id=11") == coinsBefore,
        "full-bag compose leaked coins");
    require(number(connection, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=11 AND enhance_level=0") == g0Before,
        "full-bag compose changed grade-0 stacks");
    require(number(connection, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=11 AND enhance_level=1") == g1Before,
        "full-bag compose changed grade-1 stacks");
  }

  private static void seedProductionImprintSchema(Connection connection, java.sql.Statement sql)
      throws SQLException {
    ProgressionSchema.ensureSchema(connection);
    sql.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, level INTEGER NOT NULL DEFAULT 1, delete_at INTEGER)");
    sql.execute("CREATE TABLE character_inventory_expansion(character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER DEFAULT 0)");
    sql.execute("CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
    sql.execute("CREATE TABLE inventory_tab_map(code TEXT, tab_value INTEGER, scope TEXT)");
    sql.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, MaxStackCount INTEGER, Grade TEXT, EquipInfo_MaxDurability REAL)");
    sql.execute("INSERT INTO game_character VALUES(11, 1, NULL)");
    sql.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, 3, 0, 'GeneralInfo_CN.xml')");
    sql.execute("INSERT INTO inventory_tab_map VALUES('MATERIAL_TAB', 3, 'ROLE')");
    sql.execute("INSERT INTO ItemInfo VALUES(42, 'ProdImp', 'MATERIAL_TAB', 2, 'RARE', 55.5)");
    sql.execute("INSERT INTO p8_imprinting_wallet VALUES(11, 500)");
  }

  private static void assertInventoryRow(
      Connection connection,
      int slotIndex,
      int expectedStack,
      int expectedEnhance,
      long expectedRowId,
      String expectedGrade,
      double expectedDurability,
      long expectedSerial)
      throws SQLException {
    String sql = "SELECT slot_key, item_serial, item_serial_hi, item_row_id, grade, durability,"
        + " stack_count, enhance_level FROM character_inventory"
        + " WHERE character_id=11 AND tab=3 AND equipped=0 AND slot_index=?";
    try (var query = connection.prepareStatement(sql)) {
      query.setInt(1, slotIndex);
      try (var rows = query.executeQuery()) {
        require(rows.next(), "missing inventory row at slot " + slotIndex);
        require(rows.getInt(1) == SlotKey.of(slotIndex), "slot_key mismatch at slot " + slotIndex);
        require(rows.getLong(2) == expectedSerial, "item_serial mismatch at slot " + slotIndex);
        require(rows.getLong(3) == 0L, "item_serial_hi must be 0");
        require(rows.getLong(4) == expectedRowId, "item_row_id mismatch at slot " + slotIndex);
        require(expectedGrade.equals(rows.getString(5)), "grade mismatch at slot " + slotIndex);
        require(Double.compare(rows.getDouble(6), expectedDurability) == 0,
            "durability mismatch at slot " + slotIndex);
        require(rows.getInt(7) == expectedStack, "stack_count mismatch at slot " + slotIndex);
        require(rows.getInt(8) == expectedEnhance, "enhance_level mismatch at slot " + slotIndex);
      }
    }
  }

  private static String imprintTrigger(String mode) {
    return switch (mode) {
      case "equip" -> "BEFORE INSERT ON p8_imprinting_slot";
      case "delete" -> "BEFORE DELETE ON character_inventory WHEN OLD.id=1";
      case "update" -> "BEFORE UPDATE OF stack_count ON character_inventory WHEN OLD.id=1";
      case "insert" -> "BEFORE INSERT ON character_inventory WHEN NEW.enhance_level=1";
      case "topup" -> "BEFORE UPDATE OF stack_count ON character_inventory WHEN OLD.enhance_level=1";
      case "credit" -> "BEFORE UPDATE OF coin_count ON p8_imprinting_wallet";
      default -> throw new IllegalArgumentException("Unknown imprinting fixture");
    };
  }

  private static void performImprint(Database db, String mode) throws Exception {
    switch (mode) {
      case "equip" -> ImprintingStore.equipImprinting(db, 11, 0, "OwnedImp", 0);
      case "delete", "credit" -> ImprintingStore.disassembleImprinting(db, 11, "OwnedImp", 0, 2);
      case "update" -> ImprintingStore.disassembleImprinting(db, 11, "OwnedImp", 0, 1);
      case "insert", "topup" -> ImprintingStore.composeImprinting(db, 11, "OwnedImp", 1, 1);
      default -> throw new IllegalArgumentException("Unknown imprinting fixture");
    }
  }

  private static String imprintState(Connection db) throws SQLException {
    String amount = "SELECT coalesce(sum(stack_count),0) FROM character_inventory WHERE character_id=11";
    return number(db, "SELECT coin_count FROM p8_imprinting_wallet WHERE character_id=11") + "/"
        + number(db, amount + " AND enhance_level=0") + "/"
        + number(db, amount + " AND enhance_level=1") + "/"
        + number(db, "SELECT count(*) FROM character_inventory WHERE character_id=11 AND enhance_level=1") + "/"
        + number(db, "SELECT count(*) FROM p8_imprinting_slot WHERE character_id=11");
  }

  private static String imprintExpected(String mode) {
    return switch (mode) {
      case "equip" -> "100/2/0/0/1";
      case "delete", "credit" -> "102/0/0/0/0";
      case "update" -> "101/1/0/0/0";
      case "insert" -> "80/0/1/1/0";
      case "topup" -> "80/0/4/1/0";
      default -> throw new IllegalArgumentException("Unknown imprinting fixture");
    };
  }

  public static void emptyReads(Database db) throws Exception {
    try (Connection observer = db.open()) {
      long version = number(observer, "PRAGMA schema_version");
      require(number(observer, CLAIMS) == 0, "fresh character already owns a ledger");
      require(ProgressionRewardGrantor.claimedLevelRewards(db, 1).isEmpty(), "expected no levels");
      require(!claimed(db, 15), "unexpected level claim");
      require(number(observer, CLAIMS) == 0 && number(observer, "PRAGMA schema_version") == version,
          "opening an empty reward panel wrote schema");
    }
    System.out.println("PASS opening empty level-reward panel preserves schema and returns no claims");
  }

  public static void walletFailureAndRetry(Database db) throws Exception {
    String wallet = "SELECT gold FROM game_character WHERE id=1";
    String stones = "SELECT coalesce(sum(stack_count),0) FROM character_inventory "
        + "WHERE character_id=1 AND item_id='Event_Bind_EnhanceStone'";
    try (Connection observer = db.open(); var statement = observer.createStatement()) {
      require(claimed(db, 15) && !claimed(db, 14), "expected independent existing/missing levels");
      long gold = number(observer, wallet);
      long count = number(observer, stones);
      statement.execute("CREATE TRIGGER test_reward_wallet BEFORE UPDATE OF gold ON game_character "
          + "WHEN OLD.id=1 BEGIN SELECT RAISE(ABORT,'normal wallet failure'); END");
      try {
        ProgressionRewardGrantor.grantLevelReward(db, 1, 14);
        throw new AssertionError("wallet failure unexpectedly accepted");
      } catch (SQLException failure) {
        require(failure.getMessage().contains("normal wallet failure"), "wrong SQL failure");
      } finally {
        statement.execute("DROP TRIGGER test_reward_wallet");
      }
      require(!claimed(db, 14) && number(observer, wallet) == gold && number(observer, stones) == count,
          "wallet failure leaked item, claim or gold");
      var granted = ProgressionRewardGrantor.grantLevelReward(db, 1, 14);
      var duplicate = ProgressionRewardGrantor.grantLevelReward(db, 1, 14);
      require(granted.newlyClaimed() && !duplicate.newlyClaimed() && duplicate.items().isEmpty(),
          "retry or duplicate ownership incorrect");
      require(number(observer, wallet) == gold + 14000 && number(observer, stones) == count + 1,
          "retry did not deposit exactly one item and one gold reward");
      require(ProgressionRewardGrantor.claimedLevelRewards(db, 1).equals(List.of(14, 15)),
          "persisted level order or duplicates incorrect");
    }
    System.out.println("PASS wallet failure rolled back item/claim/gold; retry and replay granted exactly once");
  }

  private static void verifyImprintingSlotAndStockGuards(java.nio.file.Path folder) throws Exception {
    try (var db = new Database(folder.resolve("imprint-guards.db").toString());
        var conn = db.open();
        var sql = conn.createStatement()) {
      ProgressionSchema.ensureSchema(conn);
      sql.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY,delete_at INTEGER)");
      sql.execute("CREATE TABLE character_inventory("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,"
          + "slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,item_serial INTEGER NOT NULL,"
          + "item_serial_hi INTEGER DEFAULT 0,item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,"
          + "grade TEXT DEFAULT 'LOW',durability REAL DEFAULT 100,stack_count INTEGER DEFAULT 1,"
          + "equipped INTEGER DEFAULT 0,enhance_level INTEGER NOT NULL DEFAULT 0,"
          + "tab INTEGER NOT NULL DEFAULT 0)");
      sql.execute("INSERT INTO game_character VALUES(11,NULL)");
      sql.execute("INSERT INTO p8_imprinting_wallet VALUES(11,100)");
      sql.execute("INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
          + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,tab) VALUES"
          + "(1,11," + SlotKey.of(0) + ",0,1,0,'SmallImp',0,'LOW',100,1,0,0,3),"
          + "(2,11," + SlotKey.of(1) + ",1,2,0,'BigImp',0,'LOW',100,1,0,0,3)");
      expectIllegalArg(() -> ImprintingStore.equipImprinting(db, 11, 0, "SmallImp", 0),
          "missing ImprintingInfo table must fail closed");
      sql.execute("CREATE TABLE ImprintingInfo(Id TEXT PRIMARY KEY,BigImprintingTag TEXT)");
      sql.execute("INSERT INTO ImprintingInfo VALUES('SmallImp',''),('BigImp','BIG')");
      verifySlotClassificationGuards(db, conn);
      verifyEquipStockGuards(db, conn, sql);
      verifyConsumeReservationGuards(db, conn, sql);
      System.out.println("PASS imprint slot classification fail-closed and equipped stock reservation");
    }
  }

  private static void verifySlotClassificationGuards(Database db, Connection conn) throws Exception {
    expectIllegalArg(() -> ImprintingStore.equipImprinting(db, 11, 0, "UnknownImp", 0),
        "unknown imprinting id must fail closed");
    expectIllegalArg(() -> ImprintingStore.equipImprinting(db, 11, 1, "SmallImp", 0),
        "small imprinting into big slot must be rejected");
    expectIllegalArg(() -> ImprintingStore.equipImprinting(db, 11, 0, "BigImp", 0),
        "big imprinting into small slot must be rejected");
    require(number(conn, "SELECT count(*) FROM p8_imprinting_slot WHERE character_id=11") == 0,
        "rejected cross-category equip must not mutate p8_imprinting_slot");
  }

  private static void verifyEquipStockGuards(
      Database db, Connection conn, java.sql.Statement sql) throws Exception {
    require(ImprintingStore.equipImprinting(db, 11, -1, "SmallImp", 0) == 0,
        "small imprinting derived slot must be 0");
    require(number(conn, "SELECT count(*) FROM p8_imprinting_slot WHERE character_id=11") == 1,
        "first equip must occupy 1 slot");
    expectIllegalArg(() -> ImprintingStore.equipImprinting(db, 11, 2, "SmallImp", 0),
        "equipping single copy to second slot must be rejected");
    require(number(conn, "SELECT count(*) FROM p8_imprinting_slot WHERE character_id=11") == 1,
        "rejected second-slot equip must keep slotCount=1");
    require(ImprintingStore.equipImprinting(db, 11, 0, "SmallImp", 0) == 0,
        "same-slot overwrite must succeed without double counting");
    sql.execute("INSERT INTO p8_imprinting_slot(character_id,slot_type,imprinting_id,imprinting_grade)"
        + " VALUES(11,2,'BigImp',0)");
    expectIllegalArg(() -> ImprintingStore.equipImprinting(db, 11, 1, "BigImp", 0),
        "equipping when another slot already occupies sole copy must be rejected");
    ImprintingStore.unequipImprinting(db, 11, 2);
    require(ImprintingStore.equipImprinting(db, 11, -1, "BigImp", 0) == 1,
        "big imprinting equip succeeds once other slot is freed");
    ImprintingStore.unequipImprinting(db, 11, 1);
  }

  private static void verifyConsumeReservationGuards(
      Database db, Connection conn, java.sql.Statement sql) throws Exception {
    String smallInv = "SELECT coalesce(sum(stack_count),0) FROM character_inventory "
        + "WHERE character_id=11 AND item_id='SmallImp' AND enhance_level=0";
    String smallSlots = "SELECT count(*) FROM p8_imprinting_slot "
        + "WHERE character_id=11 AND imprinting_id='SmallImp' AND imprinting_grade=0";
    expectIllegalArg(() -> ImprintingStore.disassembleImprinting(db, 11, "SmallImp", 0, 1),
        "disassemble of equipped sole copy must be rejected");
    expectIllegalArg(() -> ImprintingStore.composeImprinting(db, 11, "SmallImp", 1, 1),
        "compose consuming equipped sole copy must be rejected");
    require(number(conn, smallInv) == 1 && number(conn, smallSlots) == 1,
        "rejected disassemble/compose must preserve invCount=1 and slotCount=1");
    sql.execute("INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
        + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,tab)"
        + " VALUES(10,11," + SlotKey.of(2) + ",2,10,0,'SmallImp',0,'LOW',100,1,0,0,3)");
    expectIllegalArg(() -> ImprintingStore.composeImprinting(db, 11, "SmallImp", 1, 1),
        "compose needing 2 copies with 1 equipped must be rejected");
    ImprintingStore.disassembleImprinting(db, 11, "SmallImp", 0, 1);
    require(number(conn, smallInv) == 1 && number(conn, smallSlots) == 1,
        "disassembling unequipped surplus copy must leave equipped copy intact");
    ImprintingStore.unequipImprinting(db, 11, 0);
    ImprintingStore.disassembleImprinting(db, 11, "SmallImp", 0, 1);
    require(number(conn, smallInv) == 0 && number(conn, smallSlots) == 0,
        "disassemble after unequip must succeed with invCount=0 and slotCount=0");
    sql.execute("INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
        + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,tab)"
        + " VALUES(11,11," + SlotKey.of(2) + ",2,11,0,'SmallImp',0,'LOW',100,2,0,0,3)");
    ImprintingStore.equipImprinting(db, 11, 0, "SmallImp", 0);
    ImprintingStore.unequipImprinting(db, 11, 0);
    ImprintingStore.composeImprinting(db, 11, "SmallImp", 1, 1);
    require(number(conn, smallInv) == 0
        && number(conn, "SELECT coalesce(sum(stack_count),0) FROM character_inventory "
            + "WHERE character_id=11 AND item_id='SmallImp' AND enhance_level=1") == 1,
        "compose after unequip must consume 2 grade-0 copies and grant 1 grade-1 copy");
  }

  private static void verifyEquippedInstanceBindingAndGuards(Path folder) throws Exception {
    try (var db = new Database(folder.resolve("imprint-instance-binding.db").toString());
        var conn = db.open();
        var sql = conn.createStatement()) {
      seedInstanceBindingFixture(conn, sql);
      var actions = new InventoryActionDao(db);

      // 1. Equip from stack of 2 -> splits into 1 equipped=1, stack_count=1 + 1 unequipped in slot 0.
      require(ImprintingStore.equipImprinting(db, 11, 0, "ImpA", 0) == 0, "equip ImpA into slot 0");
      long boundId = number(conn, "SELECT instance_id FROM p8_imprinting_slot WHERE character_id=11 AND slot_type=0");
      require(boundId > 0, "p8_imprinting_slot must bind instance_id");
      require(number(conn, "SELECT count(*) FROM character_inventory WHERE id=" + boundId
          + " AND character_id=11 AND equipped=1 AND stack_count=1 AND slot_index=-1 AND tab=3") == 1,
          "bound row must be equipped=1, stack_count=1, slot_index=-1");
      require(number(conn, "SELECT stack_count FROM character_inventory WHERE id=1") == 1,
          "unequipped stack must decrement 2->1");

      // 2. SEC-08 discard probe: can only discard unequipped copy; second discard rejected, no ghost slot.
      var firstDiscard = actions.remove(11L, "MATERIAL_TAB", 0, 1);
      require(firstDiscard.ok() && firstDiscard.remaining() == 0, "discarding unequipped surplus succeeds");
      var ghostDiscard = actions.remove(11L, "MATERIAL_TAB", 0, 1);
      require(!ghostDiscard.ok() && "NO_ITEM".equals(ghostDiscard.code()),
          "discarding sole equipped imprinting must be rejected with NO_ITEM");
      require(number(conn, "SELECT count(*) FROM character_inventory WHERE id=" + boundId + " AND equipped=1") == 1,
          "equipped imprinting instance must survive discard attempt");
      expectIllegalArg(() -> ImprintingStore.composeImprinting(db, 11, "ImpA", 1, 1),
          "compose cannot consume equipped imprinting");

      // 3. Same-slot replacement atomically returns old ImpA to bag and equips ImpB.
      require(ImprintingStore.equipImprinting(db, 11, 0, "ImpB", 0) == 0, "replace slot 0 with ImpB");
      long impBId = number(conn, "SELECT instance_id FROM p8_imprinting_slot WHERE character_id=11 AND slot_type=0");
      require(impBId != boundId && number(conn, "SELECT count(*) FROM character_inventory WHERE id=" + impBId
          + " AND item_id='ImpB' AND equipped=1 AND stack_count=1") == 1, "ImpB bound as equipped=1");
      require(number(conn, "SELECT coalesce(sum(stack_count),0) FROM character_inventory WHERE character_id=11"
          + " AND item_id='ImpA' AND equipped=0") == 1, "replaced ImpA returned to unequipped bag");

      // 4. Full-bag unequip rejects and rolls back atomically; freeing a slot allows unequip; repeat unequip is idempotent.
      sql.execute("INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
          + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,tab) VALUES"
          + "(20,11," + SlotKey.of(1) + ",1,20,0,'Filler',103,'LOW',100,1,0,0,3),"
          + "(21,11," + SlotKey.of(2) + ",2,21,0,'Filler',103,'LOW',100,1,0,0,3)");
      expectIllegalArg(() -> ImprintingStore.unequipImprinting(db, 11, 0),
          "unequip on full bag with no mergeable stack must fail and roll back");
      require(number(conn, "SELECT count(*) FROM p8_imprinting_slot WHERE character_id=11 AND slot_type=0") == 1
          && number(conn, "SELECT count(*) FROM character_inventory WHERE id=" + impBId + " AND equipped=1") == 1,
          "full-bag unequip failure must roll back both slot and equipped instance");
      sql.execute("DELETE FROM character_inventory WHERE id=21");
      ImprintingStore.unequipImprinting(db, 11, 0);
      ImprintingStore.unequipImprinting(db, 11, 0); // idempotent repeat
      require(number(conn, "SELECT count(*) FROM p8_imprinting_slot WHERE character_id=11") == 0
          && number(conn, "SELECT count(*) FROM character_inventory WHERE character_id=11 AND equipped=1") == 0
          && number(conn, "SELECT coalesce(sum(stack_count),0) FROM character_inventory WHERE character_id=11"
              + " AND item_id='ImpB' AND equipped=0") == 1,
          "unequip returned ImpB and repeat unequip stayed idempotent");

      // 5. Legacy soft-reservation rows (instance_id IS NULL): existing stock binds, orphan is cleaned.
      sql.execute("INSERT INTO p8_imprinting_slot(character_id,slot_type,imprinting_id,imprinting_grade,instance_id) VALUES"
          + "(11,0,'ImpA',0,NULL),(11,1,'GhostBig',0,NULL)");
      ImprintingStore.unequipImprinting(db, 11, 1);
      require(number(conn, "SELECT count(*) FROM p8_imprinting_slot WHERE character_id=11 AND slot_type=1") == 0,
          "orphan legacy slot must be cleaned up");
      long migratedId = number(conn, "SELECT instance_id FROM p8_imprinting_slot WHERE character_id=11 AND slot_type=0");
      require(migratedId > 0 && number(conn, "SELECT count(*) FROM character_inventory WHERE id=" + migratedId
          + " AND item_id='ImpA' AND equipped=1 AND stack_count=1") == 1,
          "legacy slot with stock must smoothly bind to equipped=1 instance");
      System.out.println("PASS imprinting equipped=1 binding, SEC-08 discard block, replace, full-bag rollback, legacy migration");
    }
  }

  private static void seedInstanceBindingFixture(Connection conn, java.sql.Statement sql) throws SQLException {
    ProgressionSchema.ensureSchema(conn);
    sql.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, level INTEGER NOT NULL DEFAULT 1, delete_at INTEGER)");
    sql.execute("CREATE TABLE character_inventory_expansion(character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER DEFAULT 0)");
    sql.execute("CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
    sql.execute("CREATE TABLE inventory_tab_map(code TEXT, tab_value INTEGER, scope TEXT)");
    sql.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, MaxStackCount INTEGER, Grade TEXT, EquipInfo_MaxDurability REAL, Discardable TEXT)");
    sql.execute("CREATE TABLE ImprintingInfo(Id TEXT PRIMARY KEY, BigImprintingTag TEXT)");
    sql.execute("CREATE TABLE character_inventory("
        + "id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,"
        + "slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,item_serial INTEGER NOT NULL,"
        + "item_serial_hi INTEGER DEFAULT 0,item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,"
        + "grade TEXT DEFAULT 'LOW',durability REAL DEFAULT 100,stack_count INTEGER DEFAULT 1,"
        + "equipped INTEGER DEFAULT 0,enhance_level INTEGER NOT NULL DEFAULT 0,"
        + "option_choice TEXT DEFAULT '',tab INTEGER NOT NULL DEFAULT 0)");
    sql.execute("INSERT INTO game_character VALUES(11,1,NULL)");
    sql.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,3,0,'GeneralInfo_CN.xml')");
    sql.execute("INSERT INTO inventory_tab_map VALUES('MATERIAL_TAB',3,'ROLE')");
    sql.execute("INSERT INTO ItemInfo VALUES"
        + "(101,'ImpA','MATERIAL_TAB',10,'RARE',100.0,'true'),"
        + "(102,'ImpB','MATERIAL_TAB',10,'RARE',100.0,'true'),"
        + "(103,'Filler','MATERIAL_TAB',1,'LOW',100.0,'true')");
    sql.execute("INSERT INTO ImprintingInfo VALUES('ImpA',''),('ImpB',''),('GhostBig','BIG')");
    sql.execute("INSERT INTO p8_imprinting_wallet VALUES(11,100)");
    sql.execute("INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
        + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,tab) VALUES"
        + "(1,11," + SlotKey.of(0) + ",0,1,0,'ImpA',101,'RARE',100,2,0,0,3),"
        + "(2,11," + SlotKey.of(1) + ",1,2,0,'ImpB',102,'RARE',100,1,0,0,3)");
  }

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }

  private static void expectIllegalArg(ThrowingAction action, String message) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError(message);
  }

  private static boolean claimed(Database db, int level) throws SQLException {
    return ProgressionRewardGrantor.hasClaimed(db, 1, ProgressionRewardGrantor.SCOPE_LEVEL_UP, "lv_" + level);
  }

  private static long number(Connection conn, String sql) throws SQLException {
    try (var statement = conn.createStatement(); var rows = statement.executeQuery(sql)) {
      rows.next();
      return rows.getLong(1);
    }
  }

  private static String text(Connection conn, String sql) throws SQLException {
    try (var statement = conn.createStatement(); var rows = statement.executeQuery(sql)) {
      rows.next();
      return rows.getString(1);
    }
  }

  private static void require(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }


  private static void verifyImprintingTradeEscrowGuards(Path folder) throws Exception {
    try (var db = new Database(folder.resolve("imprint-trade-escrow.db").toString());
        var conn = db.open();
        var sql = conn.createStatement()) {
      ProgressionSchema.ensureSchema(conn);
      sql.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, delete_at INTEGER)");
      sql.execute("CREATE TABLE character_inventory("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,"
          + "slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,item_serial INTEGER NOT NULL,"
          + "item_serial_hi INTEGER DEFAULT 0,item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,"
          + "grade TEXT DEFAULT 'LOW',durability REAL DEFAULT 100,stack_count INTEGER DEFAULT 1,"
          + "equipped INTEGER DEFAULT 0,enhance_level INTEGER NOT NULL DEFAULT 0,"
          + "tab INTEGER NOT NULL DEFAULT 0)");
      sql.execute("CREATE TABLE ImprintingInfo(Id TEXT PRIMARY KEY, BigImprintingTag TEXT)");
      sql.execute("CREATE TABLE p12_trade_escrow("
          + "trade_id TEXT PRIMARY KEY, initiator_id INTEGER NOT NULL, partner_id INTEGER NOT NULL,"
          + "gold_a INTEGER NOT NULL DEFAULT 0, gold_b INTEGER NOT NULL DEFAULT 0,"
          + "dia_a INTEGER NOT NULL DEFAULT 0, dia_b INTEGER NOT NULL DEFAULT 0,"
          + "items_a TEXT NOT NULL DEFAULT '', items_b TEXT NOT NULL DEFAULT '',"
          + "state TEXT NOT NULL, updated_at INTEGER NOT NULL)");
      sql.execute("INSERT INTO ImprintingInfo VALUES('OwnedImp',''),('BigImp','BIG')");
      sql.execute("INSERT INTO game_character VALUES(11,NULL),(22,NULL),(33,NULL)");
      sql.execute("INSERT INTO p8_imprinting_wallet VALUES(11,200),(22,200),(33,200)");
      sql.execute("INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
          + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,tab) VALUES"
          + "(1,11," + SlotKey.of(0) + ",0,1,0,'OwnedImp',0,'LOW',100,4,0,0,3),"
          + "(2,11,0,-1,2,0,'OwnedImp',0,'LOW',100,1,1,0,3),"
          + "(6,11," + SlotKey.of(1) + ",1,6,0,'BigImp',0,'LOW',100,1,0,0,3),"
          + "(3,22," + SlotKey.of(0) + ",0,3,0,'OwnedImp',0,'LOW',100,4,0,0,3),"
          + "(4,22,0,-1,4,0,'OwnedImp',0,'LOW',100,1,1,0,3),"
          + "(7,22," + SlotKey.of(1) + ",1,7,0,'BigImp',0,'LOW',100,1,0,0,3),"
          + "(5,33," + SlotKey.of(0) + ",0,5,0,'OwnedImp',0,'LOW',100,2,0,0,3)");
      sql.execute("INSERT INTO p8_imprinting_slot(character_id,slot_type,imprinting_id,imprinting_grade,instance_id)"
          + " VALUES(11,0,'OwnedImp',0,2),(22,0,'OwnedImp',0,4)");

      // 1. OPEN initiator (char 11) blocked on all four imprinting write operations.
      sql.execute("INSERT INTO p12_trade_escrow(trade_id,initiator_id,partner_id,state,updated_at)"
          + " VALUES('imp-trade-1',11,22,'OPEN',1000)");
      assertImprintingBlockedByEscrow(db, conn, 11L, "OPEN initiator");

      // 2. LOCKED partner (char 22) blocked on all four imprinting write operations; char 33 unaffected.
      sql.execute("UPDATE p12_trade_escrow SET state='LOCKED' WHERE trade_id='imp-trade-1'");
      assertImprintingBlockedByEscrow(db, conn, 22L, "LOCKED partner");
      require(ImprintingStore.disassembleImprinting(db, 33L, "OwnedImp", 0, 1) == 201,
          "unrelated character must disassemble imprinting during another active trade");

      // 3. ROLLED_BACK allows all four operations for char 11.
      sql.execute("UPDATE p12_trade_escrow SET state='ROLLED_BACK' WHERE trade_id='imp-trade-1'");
      require(ImprintingStore.equipImprinting(db, 11L, 1, "BigImp", 0) == 1,
          "ROLLED_BACK must allow equipImprinting");
      ImprintingStore.unequipImprinting(db, 11L, 0);
      require(ImprintingStore.composeImprinting(db, 11L, "OwnedImp", 1, 1) == 180,
          "ROLLED_BACK must allow composeImprinting");
      require(ImprintingStore.disassembleImprinting(db, 11L, "OwnedImp", 0, 1) == 181,
          "ROLLED_BACK must allow disassembleImprinting");

      // 4. Legacy DB without p12_trade_escrow table allows all four operations for char 22.
      sql.execute("DROP TABLE p12_trade_escrow");
      require(ImprintingStore.equipImprinting(db, 22L, 1, "BigImp", 0) == 1,
          "missing p12_trade_escrow must allow equipImprinting");
      ImprintingStore.unequipImprinting(db, 22L, 0);
      require(ImprintingStore.composeImprinting(db, 22L, "OwnedImp", 1, 1) == 180,
          "missing p12_trade_escrow must allow composeImprinting");
      require(ImprintingStore.disassembleImprinting(db, 22L, "OwnedImp", 0, 1) == 181,
          "missing p12_trade_escrow must allow disassembleImprinting");
    }
    System.out.println("PASS imprinting trade escrow guard across equip/unequip/compose/disassemble and legacy DB");
  }

  private static void assertImprintingBlockedByEscrow(
      Database db, Connection conn, long charId, String label) throws Exception {
    long coinsBefore = number(conn, "SELECT coin_count FROM p8_imprinting_wallet WHERE character_id=" + charId);
    long slotsBefore = number(conn, "SELECT count(*) FROM p8_imprinting_slot WHERE character_id=" + charId);
    long invBefore = number(conn, "SELECT coalesce(sum(stack_count),0) FROM character_inventory WHERE character_id=" + charId);
    expectIllegalArgMessage(() -> ImprintingStore.equipImprinting(db, charId, 1, "BigImp", 0),
        "Active trade escrow blocks imprinting", label + " equipImprinting");
    expectIllegalArgMessage(() -> ImprintingStore.unequipImprinting(db, charId, 0),
        "Active trade escrow blocks imprinting", label + " unequipImprinting");
    expectIllegalArgMessage(() -> ImprintingStore.composeImprinting(db, charId, "OwnedImp", 1, 1),
        "Active trade escrow blocks imprinting", label + " composeImprinting");
    expectIllegalArgMessage(() -> ImprintingStore.disassembleImprinting(db, charId, "OwnedImp", 0, 1),
        "Active trade escrow blocks imprinting", label + " disassembleImprinting");
    require(number(conn, "SELECT coin_count FROM p8_imprinting_wallet WHERE character_id=" + charId) == coinsBefore
        && number(conn, "SELECT count(*) FROM p8_imprinting_slot WHERE character_id=" + charId) == slotsBefore
        && number(conn, "SELECT coalesce(sum(stack_count),0) FROM character_inventory WHERE character_id=" + charId) == invBefore,
        label + " rejected imprinting ops must not mutate slot, wallet, or inventory");
  }

  private static void expectIllegalArgMessage(
      ThrowingAction action, String expectedSubstring, String message) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      require(expected.getMessage() != null && expected.getMessage().contains(expectedSubstring),
          message + " (actual: " + expected.getMessage() + ")");
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException: " + message);
  }

  private static void expectIllegalArgument(ThrowingAction action, String message) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException: " + message);
  }
}

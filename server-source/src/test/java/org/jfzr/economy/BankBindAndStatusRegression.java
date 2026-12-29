// 【模块职责】验证仓库绑定/限时/分页准入校验及装备实例属性伴生表全链路持久化。
// 【上游入口与下游输出】直接调用 BankService，在独立临时 SQLite 库中核对存入、交换、跨仓移动与取出。
// 【线程模型与不变量】单测独立临时库；拒绝不改背包与仓库，属性快照与原孤立行严格一致。
// 【安全修改指南】运行 python3 server-source/build.py 后编译并执行本类，确保全部断言通过。
package org.jfzr.economy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;

public final class BankBindAndStatusRegression {
  private static final long CHAR_A = 101L;
  private static final long CHAR_B = 102L;

  private BankBindAndStatusRegression() {}

  public static void main(String[] args) throws Exception {
    verifyFullSchemaLifecycle();
    verifyLegacyWithoutStatusTable();
    System.out.println("BANK_BIND_AND_STATUS_REGRESSION PASS");
  }

  private static void verifyFullSchemaLifecycle() throws Exception {
    Path tmpDir = Files.createTempDirectory("bank-bind-status-full-");
    Path dbPath = tmpDir.resolve("bank-full.db");
    try (Database db = openSoloDb(dbPath)) {
      setupSchema(db, true);
      seedBaseFixtures(db);
      var bank = new BankService(db);
      verifyBindAndMoveIsolation(db, bank);
      verifyExpireAndTabRejection(db, bank);
      verifyEquipmentStatusLifecycle(db, bank);
      verifyPityRejection(db, bank);
      verifyZeroRowIdFallbackLifecycle(db, bank);
    } finally {
      deleteTempDb(tmpDir, dbPath);
    }
  }

  private static void verifyLegacyWithoutStatusTable() throws Exception {
    Path tmpDir = Files.createTempDirectory("bank-bind-status-legacy-");
    Path dbPath = tmpDir.resolve("bank-legacy.db");
    try (Database db = openSoloDb(dbPath)) {
      setupSchema(db, false);
      seedBaseFixtures(db);
      var bank = new BankService(db);
      var dep = bank.putItem(CHAR_A, 3, 1, 1, 1, 0, 0);
      require(dep.bagAfter() == null && dep.bankAfter().slot() == 0, "legacy deposit failed");
      var wd = bank.takeItem(CHAR_B, 1, 0, 0, 1, 3, 5);
      require(wd.bankAfter() == null && wd.bagAfter().count() == 1, "legacy withdraw failed");
    } finally {
      deleteTempDb(tmpDir, dbPath);
    }
  }

  private static void verifyBindAndMoveIsolation(Database db, BankService bank) throws Exception {
    // Slot 2 has BIND_ON_PICKUP sword; shared bank (category 1) must reject it.
    expectReject(() -> bank.putItem(CHAR_A, 0, 2, 1, 1, 0, 0), "bound item entered shared bank");
    // Personal bank (category 0) accepts non-quest, non-timed bound item.
    var personal = bank.putItem(CHAR_A, 0, 2, 1, 0, 0, 0);
    require(personal.bagAfter() == null && personal.bankAfter() != null, "personal deposit failed");
    // Moving personal -> shared (empty slot) must be rejected.
    expectReject(() -> bank.moveItem(CHAR_A, 0, 0, 0, 1, 1, 0, 0), "bound move to shared allowed");
    // Deposit tradable item into shared bank slot 0, then verify both swap directions are rejected.
    var shared = bank.putItem(CHAR_A, 3, 1, 1, 1, 0, 0);
    require(shared.bankAfter() != null, "tradable deposit into shared bank failed");
    expectReject(() -> bank.moveItem(CHAR_A, 0, 0, 0, 1, 1, 0, 0), "bound swap 0->1 allowed");
    expectReject(() -> bank.moveItem(CHAR_A, 1, 0, 0, 1, 0, 0, 0), "bound swap 1->0 allowed");
    // Clean up both bank slots for subsequent checks.
    bank.takeItem(CHAR_A, 0, 0, 0, 1, 0, 2);
    bank.takeItem(CHAR_A, 1, 0, 0, 1, 3, 1);
    require(countRows(db, "p8_bank_item") == 0, "cleanup left bank rows");
  }

  private static void verifyExpireAndTabRejection(Database db, BankService bank) throws Exception {
    // Slot 3: timed item (expire_time non-blank) rejected in personal and shared bank.
    expectReject(() -> bank.putItem(CHAR_A, 1, 3, 1, 0, 0, 0), "timed item entered personal bank");
    expectReject(() -> bank.putItem(CHAR_A, 1, 3, 1, 1, 0, 0), "timed item entered shared bank");
    // Slot 4: QUEST_TAB item rejected in personal and shared bank.
    expectReject(() -> bank.putItem(CHAR_A, 2, 4, 1, 0, 0, 0), "quest item entered personal bank");
    expectReject(() -> bank.putItem(CHAR_A, 2, 4, 1, 1, 0, 0), "quest item entered shared bank");
    // Slot 5: PENDING item rejected in personal and shared bank.
    expectReject(() -> bank.putItem(CHAR_A, 2, 5, 1, 0, 0, 0), "pending item entered personal bank");
    expectReject(() -> bank.putItem(CHAR_A, 2, 5, 1, 1, 0, 0), "pending item entered shared bank");
    require(countRows(db, "p8_bank_item") == 0, "rejected deposits modified bank");
  }

  private static void verifyEquipmentStatusLifecycle(Database db, BankService bank)
      throws Exception {
    // Slot 10 (id=1010) and Slot 11 (id=1011) are same itemId with distinct status rows.
    // Slot 12 (id=1012) is same itemId with NO status rows.
    List<String> expectedA = readEquipStatus(db, 1010L);
    List<String> expectedB = readEquipStatus(db, 1011L);
    require(expectedA.size() == 3 && expectedB.size() == 2, "seed equipment status missing");

    // Deposit plain item (1012) first, then ensure status-bearing item (1010) cannot merge onto it.
    var plainBank = bank.putItem(CHAR_A, 0, 12, 1, 1, 0, 4);
    expectReject(() -> bank.putItem(CHAR_A, 0, 10, 1, 1, 0, 4), "status item merged onto plain");
    bank.takeItem(CHAR_A, 1, 0, 4, 1, 0, 12);
    require(plainBank.bankAfter() != null, "plain deposit failed");

    // Deposit status-bearing items 1010 -> slot 0 and 1011 -> slot 1.
    var depA = bank.putItem(CHAR_A, 0, 10, 1, 1, 0, 0);
    var depB = bank.putItem(CHAR_A, 0, 11, 1, 1, 0, 1);
    require(readEquipStatus(db, 1010L).isEmpty(), "orphan equipment_instance_status not cleaned A");
    require(readEquipStatus(db, 1011L).isEmpty(), "orphan equipment_instance_status not cleaned B");
    require(readBankStatus(db, depA.bankAfter().id()).equals(expectedA), "bank status A mismatch");
    require(readBankStatus(db, depB.bankAfter().id()).equals(expectedB), "bank status B mismatch");

    // Plain item (1012) must not merge onto status-bearing banked item at slot 0.
    expectReject(() -> bank.putItem(CHAR_A, 0, 12, 1, 1, 0, 0), "plain item merged onto status");

    // Swap slot 0 (A) and slot 1 (B); both status sets must follow their items to new bank IDs.
    var swap = bank.moveItem(CHAR_A, 1, 0, 0, 1, 1, 0, 1);
    long newBankIdA = swap.toAfter().id();
    long newBankIdB = swap.fromAfter().id();
    require(readBankStatus(db, newBankIdA).equals(expectedA), "post-swap bank status A lost");
    require(readBankStatus(db, newBankIdB).equals(expectedB), "post-swap bank status B lost");
    require(countRows(db, "p8_bank_item_status") == 5, "swap leaked bank status rows");

    // Withdrawing status-bearing item onto occupied plain bag slot 12 must be rejected.
    expectReject(() -> bank.takeItem(CHAR_A, 1, 0, 1, 1, 0, 12), "withdraw merged status onto bag");

    // Withdraw A (now at slot 1) to CHAR_B empty bag slot 20, and B (slot 0) to CHAR_A slot 21.
    var wdA = bank.takeItem(CHAR_B, 1, 0, 1, 1, 0, 20);
    var wdB = bank.takeItem(CHAR_A, 1, 0, 0, 1, 0, 21);
    require(readEquipStatus(db, wdA.bagAfter().id()).equals(expectedA), "restored status A wrong");
    require(readEquipStatus(db, wdB.bagAfter().id()).equals(expectedB), "restored status B wrong");
    require(countRows(db, "p8_bank_item_status") == 0, "cascade did not clean p8_bank_item_status");
  }

  private static void verifyPityRejection(Database db, BankService bank) throws Exception {
    // Slot 13 (id=1013) has solo_enhance_blessing misses=4; Slot 14 (id=1014) has economy_enhance_pity misses=3.
    expectReject(() -> bank.putItem(CHAR_A, 0, 13, 1, 0, 0, 0), "solo blessing pity bypassed");
    expectReject(() -> bank.putItem(CHAR_A, 0, 14, 1, 0, 0, 0), "economy pity bypassed");
    require(countRows(db, "p8_bank_item") == 0, "pity rejection modified bank");
    require(countRows(db, "solo_enhance_blessing") == 1, "solo blessing row lost");
    require(countRows(db, "economy_enhance_pity") == 1, "economy pity row lost");
  }

  private static void verifyZeroRowIdFallbackLifecycle(Database db, BankService bank)
      throws Exception {
    try (Connection conn = db.open();
        var st = conn.createStatement()) {
      st.execute(
          """
          INSERT INTO character_inventory(id,character_id,item_row_id,item_id,tab,slot_index,
              stack_count,equipped,enhance_level,grade,durability,option_choice,expire_time) VALUES
            (2001,101,0,'Mat_Tradable',3,30,2,0,0,'COMMON',0,'',NULL),
            (2002,101,0,'Eq_Bound_Sword',0,31,1,0,0,'RARE',80.0,'',NULL),
            (2003,101,0,'Quest_Relic',2,32,1,0,0,'COMMON',0,'',NULL),
            (2004,101,0,'Pending_Parcel',2,33,1,0,0,'COMMON',0,'',NULL),
            (2005,101,0,'Unknown_Item_Zero',3,34,1,0,0,'COMMON',0,'',NULL)
          """);
    }

    // QUEST_TAB, PENDING, and unknown item_id with item_row_id=0 must be rejected in both banks.
    expectReject(() -> bank.putItem(CHAR_A, 2, 32, 1, 0, 0, 0), "zero-row-id quest entered personal");
    expectReject(() -> bank.putItem(CHAR_A, 2, 32, 1, 1, 0, 0), "zero-row-id quest entered shared");
    expectReject(() -> bank.putItem(CHAR_A, 2, 33, 1, 0, 0, 0), "zero-row-id pending entered personal");
    expectReject(() -> bank.putItem(CHAR_A, 2, 33, 1, 1, 0, 0), "zero-row-id pending entered shared");
    expectReject(() -> bank.putItem(CHAR_A, 3, 34, 1, 0, 0, 0), "zero-row-id unknown entered personal");
    expectReject(() -> bank.putItem(CHAR_A, 3, 34, 1, 1, 0, 0), "zero-row-id unknown entered shared");
    require(countRows(db, "p8_bank_item") == 0, "rejected zero-row-id deposits modified bank");

    // Bound item with item_row_id=0: rejected in shared bank, allowed in personal, rejected on personal->shared move.
    expectReject(() -> bank.putItem(CHAR_A, 0, 31, 1, 1, 0, 0), "zero-row-id bound entered shared");
    var boundDep = bank.putItem(CHAR_A, 0, 31, 1, 0, 0, 0);
    require(boundDep.bankAfter().itemRowId() == 2L, "bound zero-row-id normalized on deposit");
    expectReject(() -> bank.moveItem(CHAR_A, 0, 0, 0, 1, 1, 0, 0), "bound zero-row-id moved to shared");
    var boundWd = bank.takeItem(CHAR_A, 0, 0, 0, 1, 0, 31);
    require(boundWd.bankAfter() == null && boundWd.bagAfter().itemRowId() == 2L, "bound withdraw failed");

    // Tradable item with item_row_id=0: allowed in personal, shared, and withdraw.
    var tradablePersonal = bank.putItem(CHAR_A, 3, 30, 1, 0, 0, 1);
    require(tradablePersonal.bankAfter().itemRowId() == 1L, "tradable zero-row-id personal failed");
    var tradableShared = bank.putItem(CHAR_A, 3, 30, 1, 1, 0, 1);
    require(tradableShared.bankAfter().itemRowId() == 1L, "tradable zero-row-id shared failed");
    var movedToShared = bank.moveItem(CHAR_A, 0, 0, 1, 1, 1, 0, 2);
    require(movedToShared.toAfter() != null, "tradable zero-row-id personal->shared move failed");
    bank.takeItem(CHAR_A, 1, 0, 1, 1, 3, 35);
    bank.takeItem(CHAR_A, 1, 0, 2, 1, 3, 36);
    require(countRows(db, "p8_bank_item") == 0, "cleanup after tradable zero-row-id failed");

    // Historical p8_bank_item rows with item_row_id=0: tradable can move to shared, bound/unknown cannot.
    try (Connection conn = db.open();
        var st = conn.createStatement()) {
      st.execute(
          """
          INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,
              stack_count,enhance_level,grade,durability,option_choice) VALUES
            (101,0,0,5,0,'Mat_Tradable',1,0,'COMMON',0,''),
            (101,0,0,6,0,'Eq_Bound_Sword',1,0,'RARE',80.0,''),
            (101,0,0,7,0,'Unknown_Item_Zero',1,0,'COMMON',0,'')
          """);
    }
    var histMove = bank.moveItem(CHAR_A, 0, 0, 5, 1, 1, 0, 5);
    require(histMove.toAfter() != null, "historical zero-row-id tradable move to shared failed");
    expectReject(() -> bank.moveItem(CHAR_A, 0, 0, 6, 1, 1, 0, 6), "historical zero-row-id bound moved");
    expectReject(() -> bank.moveItem(CHAR_A, 0, 0, 7, 1, 1, 0, 7), "historical zero-row-id unknown moved");
  }

  private static Database openSoloDb(Path dbPath) {
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    return new Database(dbPath.toString(), SoloBalance.from(props));
  }

  private static void setupSchema(Database db, boolean includeStatusTable) throws Exception {
    db.applySchema();
    try (Connection conn = db.open(); var st = conn.createStatement()) {
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS character_inventory (
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              character_id INTEGER NOT NULL,
              slot_key INTEGER NOT NULL DEFAULT 0,
              slot_index INTEGER NOT NULL,
              item_serial INTEGER NOT NULL DEFAULT 0,
              item_serial_hi INTEGER DEFAULT 0,
              item_id TEXT NOT NULL,
              item_row_id INTEGER NOT NULL,
              grade TEXT DEFAULT 'LOW',
              durability REAL DEFAULT 100,
              stack_count INTEGER NOT NULL DEFAULT 1,
              equipped INTEGER NOT NULL DEFAULT 0,
              enhance_level INTEGER NOT NULL DEFAULT 0,
              option_choice TEXT DEFAULT '',
              expire_time TEXT,
              tab INTEGER NOT NULL DEFAULT 0
          )
          """);
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS ItemInfo (
              row_id INTEGER NOT NULL,
              Id TEXT NOT NULL,
              BindType TEXT NOT NULL,
              InventoryTab TEXT NOT NULL,
              PRIMARY KEY (row_id, Id)
          )
          """);
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS economy_enhance_pity (
              instance_id INTEGER PRIMARY KEY,
              item_uid INTEGER NOT NULL,
              level INTEGER NOT NULL,
              misses INTEGER NOT NULL
          )
          """);
      if (includeStatusTable) {
        st.execute(
            """
            CREATE TABLE IF NOT EXISTS equipment_instance_status (
                instance_id INTEGER NOT NULL,
                kind TEXT NOT NULL CHECK(kind IN ('STATUS','BASE','ENHANCE')),
                status_key TEXT NOT NULL,
                value REAL NOT NULL,
                source TEXT NOT NULL,
                PRIMARY KEY (instance_id, kind, status_key)
            )
            """);
      }
    }
  }

  private static void seedBaseFixtures(Database db) throws Exception {
    try (Connection conn = db.open(); var st = conn.createStatement()) {
      st.execute("INSERT INTO account(id,login,password_hash) VALUES(10,'bank_test','')");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
              + "VALUES(101,10,0,'Alpha',1,70,50000),(102,10,1,'Beta',2,70,50000)");
      st.execute(
          """
          INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab) VALUES
            (1,'Mat_Tradable','NONE','MATERIAL_TAB'),
            (2,'Eq_Bound_Sword','BIND_ON_PICKUP','EQUIPMENT_TAB'),
            (3,'Consume_Timed_Potion','NONE','CONSUME_TAB'),
            (4,'Quest_Relic','NONE','QUEST_TAB'),
            (5,'Pending_Parcel','NONE','PENDING'),
            (6,'Eq_Boe_Blade','BIND_ON_EQUIP','EQUIPMENT_TAB')
          """);
      st.execute(
          """
          INSERT INTO character_inventory(id,character_id,item_row_id,item_id,tab,slot_index,
              stack_count,equipped,enhance_level,grade,durability,option_choice,expire_time) VALUES
            (1001,101,1,'Mat_Tradable',3,1,1,0,0,'COMMON',0,'',''),
            (1002,101,2,'Eq_Bound_Sword',0,2,1,0,5,'RARE',80.0,'',NULL),
            (1003,101,3,'Consume_Timed_Potion',1,3,1,0,0,'COMMON',0,'','2026-12-31 23:59:59'),
            (1004,101,4,'Quest_Relic',2,4,1,0,0,'COMMON',0,'',NULL),
            (1005,101,5,'Pending_Parcel',2,5,1,0,0,'COMMON',0,'',NULL),
            (1010,101,6,'Eq_Boe_Blade',0,10,1,0,0,'EPIC',95.5,'optA',NULL),
            (1011,101,6,'Eq_Boe_Blade',0,11,1,0,0,'EPIC',88.0,'optB',NULL),
            (1012,101,6,'Eq_Boe_Blade',0,12,1,0,0,'EPIC',100.0,'',NULL),
            (1013,101,6,'Eq_Boe_Blade',0,13,1,0,9,'EPIC',70.0,'',NULL),
            (1014,101,6,'Eq_Boe_Blade',0,14,1,0,11,'EPIC',65.0,'',NULL)
          """);
      st.execute(
          "INSERT INTO solo_enhance_blessing(instance_id,character_id,misses) VALUES(1013,101,4)");
      st.execute(
          "INSERT INTO economy_enhance_pity(instance_id,item_uid,level,misses) VALUES(1014,1014,11,3)");
      if (TradeModels.tableExists(conn, "equipment_instance_status")) {
        st.execute(
            """
            INSERT INTO equipment_instance_status(instance_id,kind,status_key,value,source) VALUES
              (1010,'BASE','AttackPower',420.5,'catalog'),
              (1010,'STATUS','CriticalRate',0.125,'identify'),
              (1010,'ENHANCE','AttackPower',85.0,'enhance'),
              (1011,'BASE','AttackPower',390.0,'catalog'),
              (1011,'STATUS','AttackSpeed',0.08,'identify')
            """);
      }
    }
  }

  private static List<String> readEquipStatus(Database db, long instanceId) throws SQLException {
    return readStatusRows(
        db,
        "SELECT kind,status_key,value,source FROM equipment_instance_status "
            + "WHERE instance_id=? ORDER BY kind,status_key",
        instanceId);
  }

  private static List<String> readBankStatus(Database db, long bankItemId) throws SQLException {
    return readStatusRows(
        db,
        "SELECT kind,status_key,value,source FROM p8_bank_item_status "
            + "WHERE bank_item_id=? ORDER BY kind,status_key",
        bankItemId);
  }

  private static List<String> readStatusRows(Database db, String sql, long id)
      throws SQLException {
    var out = new ArrayList<String>();
    try (Connection conn = db.open(); var query = conn.prepareStatement(sql)) {
      query.setLong(1, id);
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          out.add(
              rows.getString(1) + "|" + rows.getString(2) + "|" + rows.getDouble(3) + "|"
                  + rows.getString(4));
        }
      }
    }
    return out;
  }

  private static int countRows(Database db, String table) throws SQLException {
    try (Connection conn = db.open();
        var st = conn.createStatement();
        var rows = st.executeQuery("SELECT COUNT(*) FROM " + table)) {
      return rows.next() ? rows.getInt(1) : 0;
    }
  }

  private static void deleteTempDb(Path tmpDir, Path dbPath) throws Exception {
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(tmpDir);
  }

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }

  private static void expectReject(ThrowingAction action, String message) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException: " + message);
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}

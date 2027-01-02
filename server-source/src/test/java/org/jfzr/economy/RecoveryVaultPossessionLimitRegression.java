// 【模块职责】隔离验证回收库还原路径复用 RewardInventory.totalCount 与 Math.addExact 的持有上限校验。
// 【上游入口与下游输出】独立临时 SQLite 库调用 SalvageVaultSnapshot.checkDestination、BuyBackService 与 RewardInventory，核对个人仓、共享仓、精简库、回滚与并发守恒。
// 【线程模型与不变量】每组用例独立建库；写操作均在 EconomyTransaction.write 即时写锁内执行，拒绝时业务表逐行零变更，并发总量不超过 MaxPossessionLimit。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 SalvageVaultSnapshot.checkDestination 或持有上限统计时，运行本类验证 5 组核心回归。

package org.jfzr.economy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.feature.FeatureDb;

public final class RecoveryVaultPossessionLimitRegression {
  private static final String EXPECTED_EXACT_MSG = "Original item definition is no longer exact";
  private static final String BUYBACK_LIMIT_MSG = "Item definition or quantity limit changed";

  private RecoveryVaultPossessionLimitRegression() {}

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("recovery-vault-limit-");
    try {
      verifyPersonalBankBlocksRestore(tmpDir.resolve("case1_personal_bank.sqlite"));
      verifyIsolationEquippedUnlimitedAndOverflow(tmpDir.resolve("case2_boundaries.sqlite"));
      verifyMinimalDbWithoutBankTable(tmpDir.resolve("case3_minimal_no_bank.sqlite"));
      verifyTransactionRollbackAtomicity(tmpDir.resolve("case4_txn_rollback.sqlite"));
      verifyConcurrentRestoreConservation(tmpDir.resolve("case5a_concurrent_restore.sqlite"));
      verifyConcurrentRestoreAndGiveConservation(tmpDir.resolve("case5b_concurrent_give.sqlite"));
      System.out.println("PASS RecoveryVaultPossessionLimitRegression all checks passed");
    } finally {
      deleteRecursively(tmpDir);
    }
  }

  private static void verifyPersonalBankBlocksRestore(Path dbFile) throws Exception {
    try (Database db = openDb(dbFile)) {
      seedBase(db, true);
      exec(db,
          "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count)"
              + " VALUES(101,0,0,0,201,'UniqueRelic',1)",
          "INSERT INTO track2_merchant_sale(id,owner,vendor,sold_for,original_instance,was_full,"
              + "original_tab,original_slot,item_id,item_row_id,serial_lo,serial_hi,grade,"
              + "durability,enhance_level,amount,option_choice,expire_time,created_at,misses)"
              + " VALUES(7001,101,'npc_smith',500,5001,1,3,0,'UniqueRelic',201,9001,0,'EPIC',100,0,1,'','','2026-01-01',0)");

      var ticket = sampleTicket(1L, 101L, 9002L, 5002L, 0, 3, 201L, "UniqueRelic");
      expectIllegalArgument(
          () -> checkDestinationInTxn(db, ticket),
          EXPECTED_EXACT_MSG,
          "personal bank at cap=1 must block SalvageVaultSnapshot.checkDestination");

      var buyBack = new BuyBackService(db);
      expectIllegalArgument(
          () -> buyBack.restore(101L, "npc_smith", 7001L),
          BUYBACK_LIMIT_MSG,
          "BuyBackService.checkLimits must also reject when personal bank is at cap=1");

      var mismatchedDef = sampleTicket(2L, 101L, 9003L, 5003L, 1, 3, 999L, "UniqueRelic");
      expectIllegalArgument(
          () -> checkDestinationInTxn(db, mismatchedDef),
          EXPECTED_EXACT_MSG,
          "mismatched ItemInfo row_id must be rejected");
      System.out.println("  [OK] Case 1: personal bank cap blocks restore consistently with BuyBackService");
    }
  }

  private static void verifyIsolationEquippedUnlimitedAndOverflow(Path dbFile) throws Exception {
    try (Database db = openDb(dbFile)) {
      seedBase(db, true);
      exec(db,
          "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count)"
              + " VALUES"
              + "(1,1,0,0,201,'UniqueRelic',5),"
              + "(102,0,0,0,201,'UniqueRelic',5),"
              + "(101,0,0,0,202,'UnlimitedItem',50),"
              + "(101,0,0,1,203,'NullLimitItem',50),"
              + "(101,0,0,2,204,'NegativeLimitItem',50)");

      checkDestinationInTxn(db, sampleTicket(1L, 101L, 9101L, 5101L, 0, 3, 201L, "UniqueRelic"));
      checkDestinationInTxn(db, sampleTicket(2L, 101L, 9102L, 5102L, 1, 3, 202L, "UnlimitedItem"));
      checkDestinationInTxn(db, sampleTicket(3L, 101L, 9103L, 5103L, 2, 3, 203L, "NullLimitItem"));
      checkDestinationInTxn(db, sampleTicket(4L, 101L, 9104L, 5104L, 3, 3, 204L, "NegativeLimitItem"));

      exec(db,
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
              + "item_serial_hi,item_row_id,item_id,tab,stack_count,equipped)"
              + " VALUES(6001,101,0,0,7001,0,201,'UniqueRelic',3,1,1)");
      expectIllegalArgument(
          () -> checkDestinationInTxn(db, sampleTicket(5L, 101L, 9105L, 5105L, 4, 3, 201L, "UniqueRelic")),
          EXPECTED_EXACT_MSG,
          "equipped item must count toward MaxPossessionLimit");

      exec(db,
          "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count)"
              + " VALUES(101,0,0,3,205,'OverflowItem',9223372036854775807)");
      expectArithmeticException(
          () -> checkDestinationInTxn(db, sampleTicket(6L, 101L, 9106L, 5106L, 5, 3, 205L, "OverflowItem")),
          "Math.addExact overflow must fail closed with ArithmeticException");
      System.out.println("  [OK] Case 2: shared/other bank isolation, equipped cap, unlimited & overflow pass");
    }
  }

  private static void verifyMinimalDbWithoutBankTable(Path dbFile) throws Exception {
    try (Database db = openDb(dbFile)) {
      seedBase(db, false);
      var ticket = sampleTicket(1L, 101L, 9201L, 5201L, 0, 3, 201L, "UniqueRelic");
      checkDestinationInTxn(db, ticket);

      exec(db,
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
              + "item_serial_hi,item_row_id,item_id,tab,stack_count,equipped)"
              + " VALUES(6101,101,1,1,7101,0,201,'UniqueRelic',3,1,0)");
      expectIllegalArgument(
          () -> checkDestinationInTxn(db, ticket),
          EXPECTED_EXACT_MSG,
          "minimal DB without p8_bank_item must still enforce bag MaxPossessionLimit");
      System.out.println("  [OK] Case 3: minimal DB without p8_bank_item degrades cleanly");
    }
  }

  private static void verifyTransactionRollbackAtomicity(Path dbFile) throws Exception {
    try (Database db = openDb(dbFile)) {
      seedBase(db, true);
      exec(db,
          "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count)"
              + " VALUES(101,0,0,0,201,'UniqueRelic',1)",
          "INSERT INTO p14_salvage_recovery(ticket,uid,fee,native_bytes,id,character_id,slot_key,"
              + "slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,"
              + "stack_count,equipped,enhance_level,created_at,option_choice,expire_time,tab)"
              + " VALUES(10,9301,100,X'01',5301,101,0,0,0,0,'UniqueRelic',201,'EPIC',100,1,0,0,'','','',3)",
          "INSERT INTO track2_merchant_sale(id,owner,vendor,sold_for,original_instance,was_full,"
              + "original_tab,original_slot,item_id,item_row_id,serial_lo,serial_hi,grade,"
              + "durability,enhance_level,amount,option_choice,expire_time,created_at,misses)"
              + " VALUES(7101,101,'npc_smith',500,5301,1,3,0,'UniqueRelic',201,0,0,'EPIC',100,0,1,'','','2026-01-01',0)");

      List<String> before = snapshot(db, List.of(
          "game_character", "character_inventory", "p14_salvage_recovery",
          "track2_merchant_sale", "p8_bank_item"));
      var ticket = sampleTicket(10L, 101L, 9301L, 5301L, 0, 3, 201L, "UniqueRelic");
      expectIllegalArgument(
          () -> EconomyTransaction.write(db, conn -> {
            EconomyTransaction.change(conn,
                "DELETE FROM track2_merchant_sale WHERE id=? AND owner=? AND vendor=?",
                7101L, 101L, "npc_smith");
            EconomyTransaction.gold(conn, 101L, -500L);
            SalvageVaultSnapshot.checkDestination(conn, ticket);
            return null;
          }),
          EXPECTED_EXACT_MSG,
          "rejected merchant restore transaction must fail with exact definition message");
      List<String> after = snapshot(db, List.of(
          "game_character", "character_inventory", "p14_salvage_recovery",
          "track2_merchant_sale", "p8_bank_item"));
      require(before.equals(after), "rolled back restore transaction must leave all tables unchanged");
      System.out.println("  [OK] Case 4: failed restore rolls back gold, projection, vault ticket & bank");
    }
  }

  private static void verifyConcurrentRestoreConservation(Path dbFile) throws Exception {
    try (Database db = openDb(dbFile)) {
      seedBase(db, true);
      var ticketA = sampleTicket(11L, 101L, 9401L, 5401L, 0, 3, 201L, "UniqueRelic");
      var ticketB = sampleTicket(12L, 101L, 9402L, 5402L, 1, 3, 201L, "UniqueRelic");

      List<String> outcomes = runTwoConcurrent(
          (ready, go) -> runConcurrentRestoreWrite(db, ticketA, ready, go),
          (ready, go) -> runConcurrentRestoreWrite(db, ticketB, ready, go));
      long okCount = countOutcome(outcomes, "OK");
      long limitCount = countOutcome(outcomes, "LIMIT");
      require(okCount == 1 && limitCount == 1, "expected 1 OK + 1 LIMIT, got " + outcomes);
      require(totalHeld(db, 101L, "UniqueRelic") == 1L, "concurrent restore total held must == 1");
      System.out.println("  [OK] Case 5a: concurrent dual restore conserves MaxPossessionLimit == 1");
    }
  }

  private static void verifyConcurrentRestoreAndGiveConservation(Path dbFile) throws Exception {
    try (Database db = openDb(dbFile)) {
      seedBase(db, true);
      var ticket = sampleTicket(13L, 101L, 9501L, 5501L, 2, 3, 201L, "UniqueRelic");

      List<String> outcomes = runTwoConcurrent(
          (ready, go) -> runConcurrentRestoreWrite(db, ticket, ready, go),
          (ready, go) -> runConcurrentGive(db, 101L, "UniqueRelic", ready, go));
      long okCount = countOutcome(outcomes, "OK");
      long rejectedCount = countOutcome(outcomes, "LIMIT") + countOutcome(outcomes, "FULL");
      require(okCount == 1 && rejectedCount == 1,
          "expected 1 OK + 1 LIMIT/FULL, got " + outcomes);
      require(totalHeld(db, 101L, "UniqueRelic") == 1L,
          "concurrent restore + give total held must == 1");
      System.out.println("  [OK] Case 5b: concurrent restore + RewardInventory.give conserves limit == 1");
    }
  }

  private static String runConcurrentRestoreWrite(
      Database db, SalvageVaultSnapshot.Ticket ticket, CountDownLatch ready, CountDownLatch go)
      throws Exception {
    ready.countDown();
    go.await();
    try {
      EconomyTransaction.write(db, conn -> {
        SalvageVaultSnapshot.checkDestination(conn, ticket);
        var item = ticket.item();
        EconomyTransaction.change(conn,
            "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
                + "item_serial_hi,item_row_id,item_id,tab,stack_count,equipped)"
                + " VALUES(?,?,?,?,?,0,?,?,?,1,0)",
            item.id(), ticket.owner(), item.slot(), item.slot(), ticket.uid(),
            item.itemRowId(), item.itemId(), item.tab());
        return null;
      });
      return "OK";
    } catch (IllegalArgumentException ex) {
      if (EXPECTED_EXACT_MSG.equals(ex.getMessage())) {
        return "LIMIT";
      }
      throw ex;
    }
  }

  private static String runConcurrentGive(
      Database db, long charId, String itemId, CountDownLatch ready, CountDownLatch go)
      throws Exception {
    ready.countDown();
    go.await();
    try {
      EconomyTransaction.write(db, conn -> {
        RewardInventory.give(conn, charId, itemId, 1);
        return null;
      });
      return "OK";
    } catch (RewardInventory.Full full) {
      return "FULL";
    }
  }

  private static void checkDestinationInTxn(Database db, SalvageVaultSnapshot.Ticket ticket)
      throws Exception {
    EconomyTransaction.write(db, conn -> {
      SalvageVaultSnapshot.checkDestination(conn, ticket);
      return null;
    });
  }

  private static SalvageVaultSnapshot.Ticket sampleTicket(
      long ticketId, long owner, long uid, long instanceId, int slot, int tab,
      long itemRowId, String itemId) {
    var inv = new FeatureDb.InvRow(instanceId, slot, tab, itemRowId, itemId, 1, false, "");
    return new SalvageVaultSnapshot.Ticket(ticketId, owner, uid, 0, inv, new byte[] {1});
  }

  private static Database openDb(Path dbFile) {
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "false");
    return new Database(dbFile.toString(), SoloBalance.from(props));
  }

  private static void seedBase(Database db, boolean withBankTable) throws Exception {
    db.applySchema();
    exec(db,
        """
        CREATE TABLE IF NOT EXISTS character_inventory(
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            character_id INTEGER NOT NULL,
            slot_key INTEGER NOT NULL DEFAULT 0,
            slot_index INTEGER NOT NULL DEFAULT 0,
            item_serial INTEGER NOT NULL DEFAULT 0,
            item_serial_hi INTEGER NOT NULL DEFAULT 0,
            item_row_id INTEGER NOT NULL,
            item_id TEXT NOT NULL,
            tab INTEGER NOT NULL DEFAULT 0,
            stack_count INTEGER NOT NULL DEFAULT 1,
            equipped INTEGER NOT NULL DEFAULT 0,
            enhance_level INTEGER NOT NULL DEFAULT 0,
            grade TEXT NOT NULL DEFAULT '',
            durability REAL NOT NULL DEFAULT 0,
            option_choice TEXT NOT NULL DEFAULT '',
            expire_time TEXT NOT NULL DEFAULT '',
            created_at TEXT NOT NULL DEFAULT ''
        )
        """,
        "CREATE TABLE IF NOT EXISTS character_equipment(instance_id INTEGER)",
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,MaxStackCount INTEGER,"
            + "MaxPossessionLimit INTEGER,Grade TEXT,InventoryTab TEXT,BindType TEXT,"
            + "EquipInfo_MaxDurability REAL)",
        "CREATE TABLE inventory_tab_map(tab_value INTEGER PRIMARY KEY,scope TEXT NOT NULL,code TEXT NOT NULL)",
        "CREATE TABLE character_inventory_expansion("
            + "character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE InventoryExtendLevelInfo("
            + "ExpandLevel INTEGER,SlotSize INTEGER,CashInventoryNumber INTEGER,src_file TEXT)",
        "INSERT INTO InventoryExtendLevelInfo(ExpandLevel,SlotSize,CashInventoryNumber,src_file)"
            + " VALUES(1,24,0,'GeneralInfo_CN.xml')",
        "INSERT INTO account(id,login,password_hash) VALUES(1,'vault_tester','')",
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES"
            + "(101,1,0,'HeroA',1,10,12345),(102,1,1,'HeroB',1,10,5000)",
        "INSERT INTO inventory_tab_map(tab_value,scope,code) VALUES(3,'ROLE','MATERIAL_TAB')",
        "INSERT INTO ItemInfo(row_id,Id,MaxStackCount,MaxPossessionLimit,Grade,InventoryTab,BindType,EquipInfo_MaxDurability) VALUES"
            + "(201,'UniqueRelic',1,1,'EPIC','MATERIAL_TAB','NONE',100),"
            + "(202,'UnlimitedItem',1,0,'RARE','MATERIAL_TAB','NONE',100),"
            + "(203,'NullLimitItem',1,NULL,'RARE','MATERIAL_TAB','NONE',100),"
            + "(204,'NegativeLimitItem',1,-1,'RARE','MATERIAL_TAB','NONE',100),"
            + "(205,'OverflowItem',1,10,'EPIC','MATERIAL_TAB','NONE',100)");
    if (withBankTable) {
      new BankService(db).initialize(101L, 0);
      try (Connection conn = db.open()) {
        SalvageVaultSnapshot.makeTables(conn);
      }
    } else {
      exec(db, "DROP TABLE IF EXISTS p8_bank_item");
    }
  }

  @FunctionalInterface
  private interface ConcurrentTask {
    String run(CountDownLatch ready, CountDownLatch go) throws Exception;
  }

  @FunctionalInterface
  private interface ThrowingCall {
    void run() throws Exception;
  }

  private static List<String> runTwoConcurrent(ConcurrentTask task1, ConcurrentTask task2)
      throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      CountDownLatch ready = new CountDownLatch(2);
      CountDownLatch go = new CountDownLatch(1);
      Future<String> f1 = pool.submit(() -> task1.run(ready, go));
      Future<String> f2 = pool.submit(() -> task2.run(ready, go));
      ready.await();
      go.countDown();
      return List.of(f1.get(), f2.get());
    } finally {
      pool.shutdownNow();
    }
  }

  private static long countOutcome(List<String> outcomes, String target) {
    return outcomes.stream().filter(target::equals).count();
  }

  private static long totalHeld(Database db, long charId, String itemId) throws Exception {
    try (Connection conn = db.open()) {
      return RewardInventory.totalCount(conn, charId, itemId);
    }
  }

  private static void exec(Database db, String... statements) throws Exception {
    try (Connection conn = db.open(); var st = conn.createStatement()) {
      for (String sql : statements) {
        st.execute(sql);
      }
    }
  }

  private static List<String> snapshot(Database db, List<String> tables) throws Exception {
    var rowsOut = new ArrayList<String>();
    try (Connection conn = db.open(); var st = conn.createStatement()) {
      for (String table : tables) {
        appendTableRows(st, table, rowsOut);
      }
    }
    return rowsOut;
  }

  private static void appendTableRows(
      java.sql.Statement st, String table, List<String> rowsOut) throws Exception {
    try (var rs = st.executeQuery("SELECT * FROM " + table + " ORDER BY rowid")) {
      int cols = rs.getMetaData().getColumnCount();
      while (rs.next()) {
        var line = new StringBuilder(table).append(':');
        for (int i = 1; i <= cols; i++) {
          line.append(rs.getString(i)).append('|');
        }
        rowsOut.add(line.toString());
      }
    }
  }

  private static void expectIllegalArgument(ThrowingCall call, String expectedMsg, String reason)
      throws Exception {
    try {
      call.run();
      throw new AssertionError("Expected IllegalArgumentException: " + reason);
    } catch (IllegalArgumentException ex) {
      require(expectedMsg.equals(ex.getMessage()),
          reason + " (unexpected message: " + ex.getMessage() + ")");
    }
  }

  private static void expectArithmeticException(ThrowingCall call, String reason) throws Exception {
    try {
      call.run();
      throw new AssertionError("Expected ArithmeticException: " + reason);
    } catch (ArithmeticException expected) {
      require(expected.getMessage() != null, reason);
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
      walk.sorted((a, b) -> b.compareTo(a)).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ex) {
          throw new RuntimeException("Failed to clean temp file: " + path, ex);
        }
      });
    }
  }
}

// 【模块职责】复现 L081 背包交易托管绕过（POC3A 存仓、POC3C 丢弃）与丢弃孤儿重鉴定残留（POC3B），并验证防线胶囊在 32 线程并发下的 100% 拦截与零孤儿。
// 【上游入口与下游输出】独立驱动 BankService、InventoryActionDao 与 L081_BagTradeEscrowAndCleanupGuard，使用隔离临时 SQLite 库。
// 【线程模型与不变量】并发压测使用 32 线程齐射；断言托管装备 100% 拒绝、非托管装备 100% 放行、丢弃后 pending_reidentify_options 严格为 0。
// 【安全修改指南（供人类与轻量 AI 阅读）】接线 BankService/InventoryActionDao 前后均可运行本类，验证基线漏洞复现与防线不变量。

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryActionDao;
import org.jfzr.economy.BankService;
import org.jfzr.feature.WriteTxn;
import org.jfzr.protocol.InventoryActionCodec;
import org.jfzr.redteam.guards.L081_BagTradeEscrowAndCleanupGuard;

public final class L081_BagTradeBypassTest {
  private static final int SELLER_ID = 101;
  private static final int BUYER_ID = 102;
  private static final int ACCOUNT_ID = 10;
  private static final int PERSONAL_CAT = 0;
  private static final int EQUIP_TAB = 0;
  private static final String EQUIP_TAB_CODE = "EQUIPMENT_TAB";

  private L081_BagTradeBypassTest() {}

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("l081-bag-trade-bypass-");
    try {
      verifyPoc3aDepositBypassAndGuard(workDir.resolve("poc3a.db"));
      verifyPoc3bPendingReidentifyOrphanAndCleanup(workDir.resolve("poc3b.db"));
      verifyPoc3cDiscardAndSortBypassAndGuard(workDir.resolve("poc3c.db"));
      verify32ThreadConcurrentInterleaving(workDir.resolve("race32.db"));
      System.out.println("PASS: L081_BagTradeBypassTest (all 4 checks passed)");
    } finally {
      deleteTempTree(workDir);
    }
  }

  private static void verifyPoc3aDepositBypassAndGuard(Path dbPath) throws Exception {
    try (Database db = openIsolatedDb(dbPath)) {
      BankService bank = new BankService(db);
      bank.initialize(SELLER_ID, PERSONAL_CAT);
      seedWeapon(db, 701L, SELLER_ID, 0, 900701L, "EQ_Plus15_Weapon");
      seedWeapon(db, 702L, SELLER_ID, 1, 900702L, "EQ_Free_Weapon");
      seedWeapon(db, 801L, BUYER_ID, 0, 900801L, "EQ_Buyer_Weapon");
      seedP12Escrow(db, "tr-poc3a-locked", SELLER_ID, BUYER_ID, "701", "801", "LOCKED");

      // Baseline POC3A: BankService.putItem succeeds despite LOCKED trade escrow.
      bank.putItem(SELLER_ID, EQUIP_TAB, 0, 1, PERSONAL_CAT, 0, 0);
      int inBagAfterDeposit = countRows(db, "SELECT COUNT(*) FROM character_inventory WHERE id=701");
      int inBankAfterDeposit = countRows(db, "SELECT COUNT(*) FROM p8_bank_item WHERE owner_id=101");
      require(inBagAfterDeposit == 0 && inBankAfterDeposit == 1,
          "POC3A baseline expected inBagAfterDeposit=0 inBankAfterDeposit=1, got "
              + inBagAfterDeposit + "/" + inBankAfterDeposit);
    }

    Path guardedDb = dbPath.resolveSibling("poc3a_guarded.db");
    try (Database db = openIsolatedDb(guardedDb)) {
      BankService bank = new BankService(db);
      bank.initialize(SELLER_ID, PERSONAL_CAT);
      seedWeapon(db, 701L, SELLER_ID, 0, 900701L, "EQ_Plus15_Weapon");
      seedWeapon(db, 702L, SELLER_ID, 1, 900702L, "EQ_Free_Weapon");
      seedWeapon(db, 710L, SELLER_ID, 2, 900710L, "EQ_Serial_Weapon");
      seedWeapon(db, 801L, BUYER_ID, 0, 900801L, "EQ_Buyer_Weapon");

      for (String state : List.of("OPEN", "ESCROW", "LOCKED")) {
        exec(db, "DELETE FROM p12_trade_escrow");
        seedP12Escrow(db, "tr-p12-" + state, SELLER_ID, BUYER_ID, "701,900710", "801", state);
        try (Connection conn = db.open()) {
          assertRejected(
              () -> L081_BagTradeEscrowAndCleanupGuard.assertNotInActiveTrade(conn, SELLER_ID, 701L),
              "p12 " + state + " must block initiator inventoryId 701");
          assertRejected(
              () -> L081_BagTradeEscrowAndCleanupGuard.assertNotInActiveTrade(conn, SELLER_ID, 710L),
              "p12 " + state + " must block initiator canonicalUid 900710");
          assertRejected(
              () -> L081_BagTradeEscrowAndCleanupGuard.assertNotInActiveTrade(conn, BUYER_ID, 801L),
              "p12 " + state + " must block partner inventoryId 801");
          // Uninvolved item in same seller's bag must pass.
          L081_BagTradeEscrowAndCleanupGuard.assertNotInActiveTrade(conn, SELLER_ID, 702L);
          // Buyer's item ID must not block seller if unrelated.
          L081_BagTradeEscrowAndCleanupGuard.assertNotInActiveTrade(conn, SELLER_ID, 801L);
        }
      }

      // Uninvolved item 702 actually deposits cleanly while 701 stays LOCKED in bag.
      try (Connection conn = db.open()) {
        L081_BagTradeEscrowAndCleanupGuard.assertNotInActiveTrade(conn, SELLER_ID, 702L);
      }
      bank.putItem(SELLER_ID, EQUIP_TAB, 1, 1, PERSONAL_CAT, 0, 1);
      require(countRows(db, "SELECT COUNT(*) FROM character_inventory WHERE id=701") == 1,
          "Locked item 701 must remain in bag");
      require(countRows(db, "SELECT COUNT(*) FROM p8_bank_item WHERE owner_id=101 AND slot=1") == 1,
          "Uninvolved item 702 must deposit cleanly");

      // Terminal states must allow.
      for (String terminal : List.of("PENDING", "COMMITTED", "ROLLED_BACK")) {
        exec(db, "DELETE FROM p12_trade_escrow");
        seedP12Escrow(db, "tr-term-" + terminal, SELLER_ID, BUYER_ID, "701", "801", terminal);
        try (Connection conn = db.open()) {
          L081_BagTradeEscrowAndCleanupGuard.assertNotInActiveTrade(conn, SELLER_ID, 701L);
        }
      }

      // Live trade_sessions + trade_escrow_items check.
      exec(db, "DELETE FROM p12_trade_escrow");
      seedLiveTradeEscrow(db, "tr-live-1", SELLER_ID, BUYER_ID, "FIRST_CONFIRMED", 701L, 900701L, "HELD");
      try (Connection conn = db.open()) {
        assertRejected(
            () -> L081_BagTradeEscrowAndCleanupGuard.assertNotInActiveTrade(conn, SELLER_ID, 701L),
            "trade_sessions FIRST_CONFIRMED + HELD must block 701");
        L081_BagTradeEscrowAndCleanupGuard.assertNotInActiveTrade(conn, SELLER_ID, 710L);
      }
      exec(db, "UPDATE trade_sessions SET status='COMMITTED' WHERE trade_id='tr-live-1'");
      try (Connection conn = db.open()) {
        L081_BagTradeEscrowAndCleanupGuard.assertNotInActiveTrade(conn, SELLER_ID, 701L);
      }
      System.out.println("PASS [1/4] POC3A baseline reproduced & guard blocks p12/live escrows 100%");
    }
  }

  private static void verifyPoc3bPendingReidentifyOrphanAndCleanup(Path dbPath) throws Exception {
    try (Database db = openIsolatedDb(dbPath)) {
      InventoryActionDao dao = new InventoryActionDao(db);
      seedWeapon(db, 705L, SELLER_ID, 0, 900705L, "EQ_Pending_Weapon");
      seedPendingReidentify(db, SELLER_ID, 705L);
      int pendingBefore = countRows(
          db, "SELECT COUNT(*) FROM pending_reidentify_options WHERE character_id=101 AND instance_id=705");
      var removal = dao.remove(SELLER_ID, EQUIP_TAB_CODE, 0, 1);
      require(removal.ok(), "POC3B baseline remove should succeed");
      int pendingAfter = countRows(
          db, "SELECT COUNT(*) FROM pending_reidentify_options WHERE character_id=101 AND instance_id=705");
      require(pendingBefore == 1 && pendingAfter == 1,
          "POC3B baseline expected pendingBefore=1 pendingAfter=1, got "
              + pendingBefore + "/" + pendingAfter);
    }

    Path guardedDb = dbPath.resolveSibling("poc3b_guarded.db");
    try (Database db = openIsolatedDb(guardedDb)) {
      seedWeapon(db, 705L, SELLER_ID, 0, 900705L, "EQ_Pending_Weapon");
      seedWeapon(db, 706L, SELLER_ID, 1, 900706L, "EQ_Other_Pending");
      seedPendingReidentify(db, SELLER_ID, 705L);
      seedPendingReidentify(db, SELLER_ID, 706L);

      try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
        L081_BagTradeEscrowAndCleanupGuard.assertNotInActiveTrade(conn, SELLER_ID, 705L);
        int cleaned =
            L081_BagTradeEscrowAndCleanupGuard.cleanupPendingReidentifyOnDiscard(conn, SELLER_ID, 705L);
        require(cleaned == 1, "Expected 1 cleaned pending row, got " + cleaned);
        execInTx(conn, "DELETE FROM character_inventory WHERE id=705 AND character_id=101");
        tx.commit();
      }
      require(
          countRows(db, "SELECT COUNT(*) FROM pending_reidentify_options WHERE character_id=101 AND instance_id=705") == 0,
          "Discarded item 705 must have 0 pending_reidentify_options rows");
      require(
          countRows(db, "SELECT COUNT(*) FROM pending_reidentify_options WHERE character_id=101 AND instance_id=706") == 1,
          "Uninvolved item 706 pending row must stay intact");

      // Idempotency & missing-table safety.
      try (Connection conn = db.open()) {
        int secondClean =
            L081_BagTradeEscrowAndCleanupGuard.cleanupPendingReidentifyOnDiscard(conn, SELLER_ID, 705L);
        require(secondClean == 0, "Idempotent second cleanup must return 0");
      }
      exec(db, "DROP TABLE pending_reidentify_options");
      try (Connection conn = db.open()) {
        int missingClean =
            L081_BagTradeEscrowAndCleanupGuard.cleanupPendingReidentifyOnDiscard(conn, SELLER_ID, 705L);
        require(missingClean == 0, "Cleanup without pending_reidentify_options table must return 0");
      }
      System.out.println("PASS [2/4] POC3B baseline reproduced & guard yields pendingAfter=0");
    }
  }

  private static void verifyPoc3cDiscardAndSortBypassAndGuard(Path dbPath) throws Exception {
    try (Database db = openIsolatedDb(dbPath)) {
      InventoryActionDao dao = new InventoryActionDao(db);
      seedWeapon(db, 703L, SELLER_ID, 0, 900703L, "EQ_Trade_Locked");
      seedP12Escrow(db, "tr-poc3c-locked", SELLER_ID, BUYER_ID, "703", "", "LOCKED");

      // Baseline POC3C: InventoryActionDao.remove destroys LOCKED trade weapon.
      var removal = dao.remove(SELLER_ID, EQUIP_TAB_CODE, 0, 1);
      require(removal.ok(), "POC3C baseline discard should succeed");
      int inBag703AfterDiscard =
          countRows(db, "SELECT COUNT(*) FROM character_inventory WHERE id=703");
      require(inBag703AfterDiscard == 0,
          "POC3C baseline expected inBag703AfterDiscard=0, got " + inBag703AfterDiscard);
    }

    Path guardedDb = dbPath.resolveSibling("poc3c_guarded.db");
    try (Database db = openIsolatedDb(guardedDb)) {
      InventoryActionDao dao = new InventoryActionDao(db);
      seedWeapon(db, 703L, SELLER_ID, 0, 900703L, "EQ_Trade_Locked");
      seedWeapon(db, 704L, SELLER_ID, 1, 900704L, "EQ_Free_Discard");
      seedP12Escrow(db, "tr-poc3c-locked", SELLER_ID, BUYER_ID, "703", "", "LOCKED");

      // Guarded discard and sort on 703 must both reject and keep 703 at slot 0.
      assertThrowsIllegalState(
          () -> guardedDiscardInTx(db, SELLER_ID, 703L),
          "Guarded discard must reject LOCKED trade item 703");
      assertThrowsIllegalState(
          () -> guardedSortSwapInTx(db, SELLER_ID, 703L, 5),
          "Guarded sort/rearrange must reject LOCKED trade item 703");
      require(countRows(db, "SELECT COUNT(*) FROM character_inventory WHERE id=703 AND slot_index=0") == 1,
          "Locked item 703 must remain untouched at slot 0");

      // Uninvolved item 704 can be sorted and discarded cleanly.
      try (Connection conn = db.open()) {
        L081_BagTradeEscrowAndCleanupGuard.assertNotInActiveTrade(conn, SELLER_ID, 704L);
      }
      dao.rearrange(SELLER_ID, EQUIP_TAB, List.of(new InventoryActionCodec.Swap(1, 2)));
      require(countRows(db, "SELECT COUNT(*) FROM character_inventory WHERE id=704 AND slot_index=2") == 1,
          "Uninvolved item 704 should sort to slot 2");
      require(dao.remove(SELLER_ID, EQUIP_TAB_CODE, 2, 1).ok(),
          "Uninvolved item 704 should discard cleanly");
      System.out.println("PASS [3/4] POC3C baseline reproduced & guard blocks discard/sort 100%");
    }
  }

  private static void verify32ThreadConcurrentInterleaving(Path dbPath) throws Exception {
    try (Database db = openIsolatedDb(dbPath)) {
      BankService bank = new BankService(db);
      bank.initialize(SELLER_ID, PERSONAL_CAT);

      // 4 escrowed items across p12_trade_escrow (LOCKED/ESCROW/OPEN) and trade_sessions (HELD).
      seedWeapon(db, 701L, SELLER_ID, 0, 900701L, "EQ_Locked_Deposit");
      seedWeapon(db, 703L, SELLER_ID, 1, 900703L, "EQ_Escrow_Discard");
      seedWeapon(db, 708L, SELLER_ID, 2, 900708L, "EQ_Open_Sort");
      seedWeapon(db, 709L, SELLER_ID, 3, 900709L, "EQ_Live_Held");
      seedP12Escrow(db, "tr-race-locked", SELLER_ID, BUYER_ID, "701", "", "LOCKED");
      seedP12Escrow(db, "tr-race-escrow", SELLER_ID, BUYER_ID, "703", "", "ESCROW");
      seedP12Escrow(db, "tr-race-open", SELLER_ID, BUYER_ID, "708", "", "OPEN");
      seedLiveTradeEscrow(db, "tr-race-live", SELLER_ID, BUYER_ID, "OPEN", 709L, 900709L, "HELD");

      // 8 non-escrowed items with pending_reidentify_options for guarded discard.
      for (int i = 0; i < 8; i++) {
        long id = 800L + i;
        seedWeapon(db, id, SELLER_ID, 10 + i, 900800L + i, "EQ_Discard_Pending_" + i);
        seedPendingReidentify(db, SELLER_ID, id);
      }
      // 8 non-escrowed items for guarded deposit.
      for (int i = 0; i < 8; i++) {
        long id = 820L + i;
        seedWeapon(db, id, SELLER_ID, 20 + i, 900820L + i, "EQ_Free_Deposit_" + i);
      }

      int threads = 32;
      ExecutorService pool = Executors.newFixedThreadPool(threads);
      CountDownLatch ready = new CountDownLatch(threads);
      CountDownLatch start = new CountDownLatch(1);
      AtomicInteger rejectedAttacks = new AtomicInteger();
      AtomicInteger bypassedAttacks = new AtomicInteger();
      AtomicInteger freeDiscards = new AtomicInteger();
      AtomicInteger freeDeposits = new AtomicInteger();
      List<Future<?>> futures = new ArrayList<>(threads);

      try {
        for (int t = 0; t < threads; t++) {
          final int worker = t;
          futures.add(
              pool.submit(
                  () -> {
                    ready.countDown();
                    start.await();
                    if (worker < 16) {
                      runEscrowAttackWorker(db, worker, rejectedAttacks, bypassedAttacks);
                    } else if (worker < 24) {
                      long itemId = 800L + (worker - 16);
                      guardedDiscardInTx(db, SELLER_ID, itemId);
                      freeDiscards.incrementAndGet();
                    } else {
                      int idx = worker - 24;
                      long itemId = 820L + idx;
                      guardedDepositCheckAndPut(db, bank, SELLER_ID, itemId, 20 + idx, idx);
                      freeDeposits.incrementAndGet();
                    }
                    return null;
                  }));
        }
        ready.await();
        start.countDown();
        for (Future<?> f : futures) {
          f.get();
        }
      } finally {
        pool.shutdownNow();
      }

      require(rejectedAttacks.get() == 16 && bypassedAttacks.get() == 0,
          "Expected 16/16 attacks rejected and 0 bypassed, got rejected="
              + rejectedAttacks.get() + " bypassed=" + bypassedAttacks.get());
      require(freeDiscards.get() == 8 && freeDeposits.get() == 8,
          "Expected 8 free discards and 8 free deposits, got "
              + freeDiscards.get() + "/" + freeDeposits.get());
      require(countRows(db, "SELECT COUNT(*) FROM character_inventory WHERE id IN (701,703,708,709)") == 4,
          "All 4 escrowed items must remain intact in character_inventory");
      require(countRows(db, "SELECT COUNT(*) FROM pending_reidentify_options") == 0,
          "All 8 discarded pending_reidentify_options rows must be atomically cleaned (0 orphans)");
      require(countRows(db, "SELECT COUNT(*) FROM p8_bank_item WHERE owner_id=101") == 8,
          "All 8 non-escrowed items must be deposited cleanly into bank");
      System.out.println(
          "PASS [4/4] 32-thread race: 16/16 escrow attacks blocked, 0 orphans, 16/16 uninvolved ops succeeded");
    }
  }

  private static void runEscrowAttackWorker(
      Database db, int worker, AtomicInteger rejected, AtomicInteger bypassed) throws Exception {
    long[] targets = {701L, 703L, 708L, 709L};
    long targetId = targets[worker % targets.length];
    try {
      if (worker % 3 == 0) {
        guardedDepositInTx(db, SELLER_ID, targetId);
      } else if (worker % 3 == 1) {
        guardedDiscardInTx(db, SELLER_ID, targetId);
      } else {
        guardedSortSwapInTx(db, SELLER_ID, targetId, 40 + (worker % 4));
      }
      bypassed.incrementAndGet();
    } catch (IllegalStateException expected) {
      rejected.incrementAndGet();
    }
  }

  private static void guardedDepositInTx(Database db, long charId, long invId) throws Exception {
    try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      L081_BagTradeEscrowAndCleanupGuard.assertNotInActiveTrade(conn, charId, invId);
      execInTx(conn, "DELETE FROM character_inventory WHERE id=" + invId);
      tx.commit();
    }
  }

  private static void guardedDepositCheckAndPut(
      Database db, BankService bank, long charId, long invId, int bagSlot, int bankSlot)
      throws Exception {
    try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      L081_BagTradeEscrowAndCleanupGuard.assertNotInActiveTrade(conn, charId, invId);
      tx.commit();
    }
    bank.putItem(charId, EQUIP_TAB, bagSlot, 1, PERSONAL_CAT, 0, bankSlot);
  }

  private static void guardedDiscardInTx(Database db, long charId, long invId) throws Exception {
    try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      L081_BagTradeEscrowAndCleanupGuard.assertNotInActiveTrade(conn, charId, invId);
      L081_BagTradeEscrowAndCleanupGuard.cleanupPendingReidentifyOnDiscard(conn, charId, invId);
      execInTx(conn, "DELETE FROM character_inventory WHERE id=" + invId + " AND character_id=" + charId);
      tx.commit();
    }
  }

  private static void guardedSortSwapInTx(
      Database db, long charId, long invId, int targetSlot) throws Exception {
    try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      L081_BagTradeEscrowAndCleanupGuard.assertNotInActiveTrade(conn, charId, invId);
      execInTx(conn, "UPDATE character_inventory SET slot_index=" + targetSlot + " WHERE id=" + invId);
      tx.commit();
    }
  }

  private static Database openIsolatedDb(Path dbPath) throws Exception {
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    Database db = new Database(dbPath.toString(), SoloBalance.from(props));
    db.applySchema();
    exec(
        db,
        """
        CREATE TABLE IF NOT EXISTS character_inventory(
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            character_id INTEGER NOT NULL,
            slot_key INTEGER NOT NULL,
            slot_index INTEGER NOT NULL,
            item_serial INTEGER NOT NULL,
            item_serial_hi INTEGER DEFAULT 0,
            item_id TEXT NOT NULL,
            item_row_id INTEGER DEFAULT 0,
            grade TEXT DEFAULT 'LEGEND',
            durability REAL DEFAULT 100,
            stack_count INTEGER DEFAULT 1,
            equipped INTEGER DEFAULT 0,
            enhance_level INTEGER NOT NULL DEFAULT 15,
            created_at TEXT DEFAULT CURRENT_TIMESTAMP,
            option_choice TEXT,
            expire_time TEXT,
            is_bound INTEGER DEFAULT 0,
            tab INTEGER NOT NULL DEFAULT 0
        )
        """);
    exec(
        db,
        """
        CREATE TABLE IF NOT EXISTS ItemInfo(
            row_id INTEGER PRIMARY KEY,
            Id TEXT NOT NULL,
            BindType TEXT DEFAULT 'NONE',
            InventoryTab TEXT DEFAULT 'EQUIPMENT_TAB',
            Discardable TEXT DEFAULT 'true'
        )
        """);
    exec(
        db,
        """
        CREATE TABLE IF NOT EXISTS inventory_tab_map(
            code TEXT PRIMARY KEY,
            tab_value INTEGER NOT NULL,
            scope TEXT NOT NULL DEFAULT 'COMMON'
        )
        """);
    exec(
        db,
        """
        CREATE TABLE IF NOT EXISTS p12_trade_escrow(
            trade_id TEXT PRIMARY KEY,
            initiator_id INTEGER NOT NULL,
            partner_id INTEGER NOT NULL,
            gold_a INTEGER NOT NULL DEFAULT 0,
            gold_b INTEGER NOT NULL DEFAULT 0,
            dia_a INTEGER NOT NULL DEFAULT 0,
            dia_b INTEGER NOT NULL DEFAULT 0,
            items_a TEXT NOT NULL DEFAULT '',
            items_b TEXT NOT NULL DEFAULT '',
            state TEXT NOT NULL,
            updated_at INTEGER NOT NULL
        )
        """);
    exec(
        db,
        """
        CREATE TABLE IF NOT EXISTS trade_sessions(
            trade_id TEXT PRIMARY KEY,
            initiator_id INTEGER NOT NULL,
            partner_id INTEGER NOT NULL DEFAULT 0,
            target_name TEXT NOT NULL,
            status TEXT NOT NULL,
            first_confirmer_id INTEGER NOT NULL DEFAULT 0,
            version INTEGER NOT NULL DEFAULT 0,
            created_at INTEGER NOT NULL,
            updated_at INTEGER NOT NULL,
            offer_updated_ms INTEGER NOT NULL DEFAULT 0
        )
        """);
    exec(
        db,
        """
        CREATE TABLE IF NOT EXISTS trade_escrow_items(
            escrow_id INTEGER PRIMARY KEY AUTOINCREMENT,
            trade_id TEXT NOT NULL,
            owner_id INTEGER NOT NULL,
            item_uid INTEGER NOT NULL,
            origin_uid INTEGER NOT NULL,
            item_id TEXT NOT NULL,
            item_row_id INTEGER NOT NULL,
            grade TEXT NOT NULL,
            durability REAL NOT NULL,
            stack_count INTEGER NOT NULL,
            enhance_level INTEGER NOT NULL DEFAULT 0,
            option_choice TEXT,
            tab INTEGER NOT NULL,
            origin_slot INTEGER NOT NULL,
            state TEXT NOT NULL
        )
        """);
    exec(
        db,
        """
        CREATE TABLE IF NOT EXISTS pending_reidentify_options(
            character_id INTEGER NOT NULL,
            instance_id INTEGER NOT NULL,
            candidate_options_json TEXT NOT NULL,
            baseline_options_json TEXT NOT NULL DEFAULT '',
            locked_indices_json TEXT NOT NULL,
            protector_item_id TEXT NOT NULL DEFAULT '',
            evaluation_item_id TEXT NOT NULL DEFAULT '',
            catalyst_item_id TEXT NOT NULL DEFAULT '',
            created_at_ms INTEGER NOT NULL,
            PRIMARY KEY(character_id, instance_id)
        )
        """);
    exec(db, "INSERT OR IGNORE INTO inventory_tab_map(code,tab_value,scope) VALUES('EQUIPMENT_TAB',0,'COMMON')");
    exec(db, "INSERT INTO account(id,login,password_hash) VALUES(" + ACCOUNT_ID + ",'l081','')");
    exec(db, "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES(101,10,0,'Seller',1,70,50000)");
    exec(db, "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES(102,10,1,'Buyer',1,70,50000)");
    return db;
  }

  private static void seedWeapon(
      Database db, long id, long charId, int slot, long serial, String itemId) throws Exception {
    String itemSql =
        "INSERT OR IGNORE INTO ItemInfo(row_id,Id,BindType,InventoryTab,Discardable) "
            + "VALUES(?, ?, 'NONE', 'EQUIPMENT_TAB', 'true')";
    String invSql =
        "INSERT INTO character_inventory("
            + "id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,"
            + "grade,durability,stack_count,equipped,enhance_level,tab) "
            + "VALUES(?,?,?,?,?,0,?,?,'LEGEND',100,1,0,15,0)";
    try (Connection conn = db.open();
        PreparedStatement itemPs = conn.prepareStatement(itemSql);
        PreparedStatement invPs = conn.prepareStatement(invSql)) {
      itemPs.setLong(1, id);
      itemPs.setString(2, itemId);
      itemPs.executeUpdate();
      invPs.setLong(1, id);
      invPs.setLong(2, charId);
      invPs.setInt(3, 1000 + slot);
      invPs.setInt(4, slot);
      invPs.setLong(5, serial);
      invPs.setString(6, itemId);
      invPs.setLong(7, id);
      invPs.executeUpdate();
    }
  }

  private static void seedP12Escrow(
      Database db,
      String tradeId,
      long initiatorId,
      long partnerId,
      String itemsA,
      String itemsB,
      String state)
      throws Exception {
    String sql =
        "INSERT INTO p12_trade_escrow("
            + "trade_id,initiator_id,partner_id,gold_a,gold_b,dia_a,dia_b,items_a,items_b,state,updated_at) "
            + "VALUES(?,?,?,0,0,0,0,?,?,?,1700000000000)";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tradeId);
      ps.setLong(2, initiatorId);
      ps.setLong(3, partnerId);
      ps.setString(4, itemsA);
      ps.setString(5, itemsB);
      ps.setString(6, state);
      ps.executeUpdate();
    }
  }

  private static void seedLiveTradeEscrow(
      Database db,
      String tradeId,
      long initiatorId,
      long partnerId,
      String sessionStatus,
      long itemUid,
      long originUid,
      String escrowState)
      throws Exception {
    try (Connection conn = db.open()) {
      try (PreparedStatement s =
          conn.prepareStatement(
              "INSERT INTO trade_sessions(trade_id,initiator_id,partner_id,target_name,status,"
                  + "first_confirmer_id,version,created_at,updated_at,offer_updated_ms) "
                  + "VALUES(?,?,?,'Buyer',?,0,1,1700000000,1700000000,1700000000000)")) {
        s.setString(1, tradeId);
        s.setLong(2, initiatorId);
        s.setLong(3, partnerId);
        s.setString(4, sessionStatus);
        s.executeUpdate();
      }
      try (PreparedStatement e =
          conn.prepareStatement(
              "INSERT INTO trade_escrow_items(trade_id,owner_id,item_uid,origin_uid,item_id,"
                  + "item_row_id,grade,durability,stack_count,enhance_level,tab,origin_slot,state) "
                  + "VALUES(?,?,?,?,'EQ_Live',701,'LEGEND',100,1,15,0,0,?)")) {
        e.setString(1, tradeId);
        e.setLong(2, initiatorId);
        e.setLong(3, itemUid);
        e.setLong(4, originUid);
        e.setString(5, escrowState);
        e.executeUpdate();
      }
    }
  }

  private static void seedPendingReidentify(Database db, long charId, long instanceId)
      throws Exception {
    String sql =
        "INSERT INTO pending_reidentify_options("
            + "character_id,instance_id,candidate_options_json,baseline_options_json,"
            + "locked_indices_json,created_at_ms) VALUES(?,?,'[{\"k\":\"Atk\",\"v\":10}]','','[]',1700000000000)";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, charId);
      ps.setLong(2, instanceId);
      ps.executeUpdate();
    }
  }

  private static int countRows(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      rs.next();
      return rs.getInt(1);
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void execInTx(Connection conn, String sql) throws Exception {
    try (Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void assertRejected(ThrowingRunnable action, String message) throws Exception {
    assertThrowsIllegalState(action, message);
  }

  private static void assertThrowsIllegalState(ThrowingRunnable action, String message)
      throws Exception {
    try {
      action.run();
    } catch (IllegalStateException expected) {
      return;
    }
    throw new AssertionError("Expected IllegalStateException: " + message);
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteTempTree(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var stream = Files.walk(dir)) {
      var paths = stream.sorted((a, b) -> b.compareTo(a)).toList();
      for (Path p : paths) {
        Files.deleteIfExists(p);
      }
    }
  }
}

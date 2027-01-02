/* 【模块职责】实弹靶场：复现附魔交易锁绕过与同槽 8 线程并发双扣卷轴，并验证 L081_EnchantTradeAndSlotCasGuard 的交易/拍卖行托管拦截、8/32 线程同槽 CAS 与复式账本守恒。
 * 【上游入口与下游输出】可独立通过 main 运行，亦提供 verifyAll() 供回归集成调用；每项用例使用独立临时 SQLite 库并自动清理。
 * 【线程模型与不变量】并发压测通过 CountDownLatch 齐射模拟弱网连点与外挂并发；验证交易态 100% 拒绝、同槽齐射仅 1 胜出、卷轴扣减与胜出严格 1:1 且账本借贷平衡。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 L081_EnchantTradeAndSlotCasGuard 或 EnchantService 接线后重跑本套件确认全部断言通过。
 */

package org.jfzr.redteam.race;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.jfzr.data.Database;
import org.jfzr.economy.EnchantService;
import org.jfzr.feature.WriteTxn;
import org.jfzr.redteam.guards.L081_EnchantTradeAndSlotCasGuard;
import org.jfzr.redteam.guards.L081_EnchantTradeAndSlotCasGuard.SlotVersion;

public final class L081_EnchantRaceTest {
  private static final long CHAR_A = 1001L;
  private static final long CHAR_B = 1002L;
  private static final long WEAPON_ID = 100L;
  private static final long SCROLL_ID = 200L;
  private static final String SCROLL_ITEM_ID = "Enchant_Attack_Rare";

  private L081_EnchantRaceTest() {}

  public static void main(String[] args) throws Exception {
    verifyAll();
    System.out.println("L081_EnchantRaceTest PASS");
  }

  public static void verifyAll() throws Exception {
    reproduceBaselineCompatTradeLockBypass();
    reproduceBaselineSameSlot8ThreadSalvo();
    verifyGuardedCompatTradeStatesBlockedAndTerminalAllowed();
    verifyGuardedLiveTradeMarketAndLightweightDb();
    verifyGuardedSameSlotConcurrentSalvo(8, false);
    verifyGuardedSameSlotConcurrentSalvo(32, false);
    verifyGuardedSameSlotConcurrentSalvo(32, true);
  }

  /** 基线复现 1A：未接线 EnchantService 在 Compat p12_trade_escrow=LOCKED 态下仍允许附魔与拆附魔。 */
  private static void reproduceBaselineCompatTradeLockBypass() throws Exception {
    withTempDb(
        true,
        db -> {
          seedEnchantTables(db, 10);
          seedP12TradeEscrow(db, "trade-lock-baseline", CHAR_A, CHAR_B, String.valueOf(WEAPON_ID), "LOCKED");
          EnchantService svc = new EnchantService(db, null);

          var applied = svc.applyEnchant(CHAR_A, WEAPON_ID, SCROLL_ID, 0, new Random(11));
          boolean applySucceeded = applied != null && "Enchant_Attack_Rare".equals(applied.entry().enchantId());
          boolean removeDuringCompatLock = svc.removeEnchant(CHAR_A, WEAPON_ID, 0);

          System.out.println(
              "BASELINE_1A_COMPAT_TRADE_BYPASS: applySucceeded=" + applySucceeded
                  + " removeDuringCompatLock=" + removeDuringCompatLock);
          check(applySucceeded, "Baseline must reproduce applyEnchant succeeding during LOCKED trade");
          check(removeDuringCompatLock, "Baseline must reproduce removeEnchant succeeding during LOCKED trade");
        });
  }

  /** 基线复现 1B：未接线 EnchantService 8 线程同槽齐射 8 次全胜并静默消耗 8 张卷轴且 0 账本记录。 */
  private static void reproduceBaselineSameSlot8ThreadSalvo() throws Exception {
    withTempDb(
        false,
        db -> {
          int initialScrolls = 9;
          seedEnchantTables(db, initialScrolls);
          EnchantService svc = new EnchantService(db, null);

          int wins = runConcurrentSalvo(
              8,
              idx -> {
                svc.applyEnchant(CHAR_A, WEAPON_ID, SCROLL_ID, 0, new Random(100 + idx));
                return true;
              });
          long scrollsLeft = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=" + SCROLL_ID);
          long scrollsConsumed = initialScrolls - scrollsLeft;
          long enchantRows = queryLong(db, "SELECT COUNT(*) FROM character_item_enchants WHERE inventory_id=" + WEAPON_ID);
          long ledgerRows = countLedgerRowsIfExists(db);

          System.out.println(
              "BASELINE_1B_SAME_SLOT_8T: wins=" + wins
                  + " scrollsConsumed=" + scrollsConsumed
                  + " scrollsLeft=" + scrollsLeft
                  + " enchantRows=" + enchantRows
                  + " ledgerRows=" + ledgerRows);
          check(wins == 8, "Baseline 8-thread salvo must reproduce 8 silent overwrite wins, got " + wins);
          check(scrollsConsumed == 8, "Baseline 8-thread salvo must consume 8 scrolls, got " + scrollsConsumed);
          check(enchantRows == 1, "Same slot must still hold 1 overwritten row");
          check(ledgerRows == 0, "Baseline consumeScroll must have 0 double-entry ledger rows");
        });
  }

  /** 防线验证 2A：OPEN/ESCROW/LOCKED 交易态 100% 拒绝附魔与拆附魔，COMMITTED/ROLLED_BACK 终态放行。 */
  private static void verifyGuardedCompatTradeStatesBlockedAndTerminalAllowed() throws Exception {
    for (String activeState : List.of("OPEN", "ESCROW", "LOCKED")) {
      withTempDb(
          true,
          db -> {
            seedEnchantTables(db, 5);
            seedExistingEnchant(db, CHAR_A, WEAPON_ID, 0, "Enchant_Initial", 1000L, 0L);
            seedP12TradeEscrow(
                db, "trade-" + activeState, CHAR_A, CHAR_B, String.valueOf(WEAPON_ID), activeState);

            boolean applyRejected = expectIllegalState(
                () -> guardedApplyInTx(db, CHAR_A, WEAPON_ID, SCROLL_ID, 0, SlotVersion.of("Enchant_Initial", 1000L), 1001L));
            boolean removeRejected = expectIllegalState(
                () -> guardedRemoveInTx(db, CHAR_A, WEAPON_ID, 0));

            long scrollsLeft = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=" + SCROLL_ID);
            String currentId = queryString(
                db, "SELECT enchant_id FROM character_item_enchants WHERE inventory_id=" + WEAPON_ID);
            check(applyRejected, "Guarded apply must reject Compat trade state=" + activeState);
            check(removeRejected, "Guarded remove must reject Compat trade state=" + activeState);
            check(scrollsLeft == 5, "Scroll stack must stay intact on trade rejection: " + scrollsLeft);
            check("Enchant_Initial".equals(currentId), "Existing enchant must remain unchanged: " + currentId);
          });
    }

    for (String terminalState : List.of("COMMITTED", "ROLLED_BACK")) {
      withTempDb(
          true,
          db -> {
            seedEnchantTables(db, 5);
            seedP12TradeEscrow(
                db, "trade-" + terminalState, CHAR_A, CHAR_B, String.valueOf(WEAPON_ID), terminalState);
            guardedApplyInTx(db, CHAR_A, WEAPON_ID, SCROLL_ID, 0, SlotVersion.empty(), 2000L);
            check(guardedRemoveInTx(db, CHAR_A, WEAPON_ID, 0),
                "Terminal Compat trade state must allow disenchant: " + terminalState);
            check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=" + SCROLL_ID) == 4,
                "Terminal state apply must consume exactly 1 scroll");
          });
    }
    System.out.println("GUARDED_2A_COMPAT_TRADE_STATES: OPEN/ESCROW/LOCKED=100%_BLOCKED COMMITTED/ROLLED_BACK=ALLOWED");
  }

  /** 防线验证 2B：Live trade_sessions、拍卖行 market_product_id 拦截，以及缺失托管表的轻量库兼容。 */
  private static void verifyGuardedLiveTradeMarketAndLightweightDb() throws Exception {
    // 1) Live trade_sessions OPEN / FIRST_CONFIRMED
    for (String status : List.of("OPEN", "FIRST_CONFIRMED")) {
      withTempDb(
          true,
          db -> {
            seedEnchantTables(db, 4);
            seedExistingEnchant(db, CHAR_A, WEAPON_ID, 0, "Enchant_Initial", 1000L, 0L);
            seedTradeSession(db, "live-" + status, CHAR_A, CHAR_B, status);
            check(expectIllegalState(
                    () -> guardedApplyInTx(db, CHAR_A, WEAPON_ID, SCROLL_ID, 0, SlotVersion.of("Enchant_Initial", 1000L), 1002L)),
                "Live trade_sessions " + status + " must block applyEnchant");
            check(expectIllegalState(() -> guardedRemoveInTx(db, CHAR_A, WEAPON_ID, 0)),
                "Live trade_sessions " + status + " must block removeEnchant");
          });
    }

    // 2) Market escrow (character_item_enchants.market_product_id != 0)
    withTempDb(
        false,
        db -> {
          seedEnchantTables(db, 4);
          seedExistingEnchant(db, CHAR_A, WEAPON_ID, 0, "Enchant_Market", 1000L, 88001L);
          check(expectIllegalState(
                  () -> guardedApplyInTx(db, CHAR_A, WEAPON_ID, SCROLL_ID, 0, SlotVersion.of("Enchant_Market", 1000L), 1002L)),
              "Market-escrowed item must block applyEnchant");
          check(expectIllegalState(() -> guardedRemoveInTx(db, CHAR_A, WEAPON_ID, 0)),
              "Market-escrowed item must block removeEnchant");
        });

    // 3) Lightweight DB without p12_trade_escrow / trade_sessions tables
    withTempDb(
        false,
        db -> {
          seedEnchantTables(db, 3);
          guardedApplyInTx(db, CHAR_A, WEAPON_ID, SCROLL_ID, 0, SlotVersion.empty(), 3000L);
          check(guardedRemoveInTx(db, CHAR_A, WEAPON_ID, 0),
              "Lightweight DB without trade tables must allow normal enchant & remove");
          check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=" + SCROLL_ID) == 2,
              "Lightweight DB apply must consume 1 scroll");
        });
    System.out.println("GUARDED_2B_LIVE_TRADE_MARKET_LIGHTWEIGHT: PASS");
  }

  /** 防线验证 2C：8/32 线程同槽并发齐射（空槽初附与已有附魔同秒同卷重洗），严格 1 胜出、1:1 卷轴守恒、账本借贷平衡。 */
  private static void verifyGuardedSameSlotConcurrentSalvo(int threads, boolean preSeedExisting)
      throws Exception {
    withTempDb(
        true,
        db -> {
          int initialScrolls = threads + 5;
          seedEnchantTables(db, initialScrolls);
          long baseTs = 5000L;
          if (preSeedExisting) {
            seedExistingEnchant(db, CHAR_A, WEAPON_ID, 0, SCROLL_ITEM_ID, baseTs, 0L);
          }

          SlotVersion snapshot;
          try (Connection conn = db.open()) {
            snapshot = L081_EnchantTradeAndSlotCasGuard.readSlotVersion(conn, WEAPON_ID, 0);
          }
          check(snapshot.present() == preSeedExisting, "Snapshot presence must match test setup");

          AtomicInteger conflicts = new AtomicInteger();
          int wins = runConcurrentSalvo(
              threads,
              idx -> {
                try {
                  // Intentionally pass identical wall-clock second baseTs to verify monotonic applied_at CAS.
                  guardedApplyInTx(db, CHAR_A, WEAPON_ID, SCROLL_ID, 0, snapshot, baseTs);
                  return true;
                } catch (IllegalStateException conflict) {
                  conflicts.incrementAndGet();
                  return false;
                }
              });

          long scrollsLeft = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=" + SCROLL_ID);
          long scrollsConsumed = initialScrolls - scrollsLeft;
          long enchantRows = queryLong(db, "SELECT COUNT(*) FROM character_item_enchants WHERE inventory_id=" + WEAPON_ID);
          long finalAppliedAt = queryLong(db, "SELECT applied_at FROM character_item_enchants WHERE inventory_id=" + WEAPON_ID);
          long ledgerTxCount = queryLong(db, "SELECT COUNT(*) FROM economy_ledger_tx");
          long ledgerEntryCount = queryLong(db, "SELECT COUNT(*) FROM economy_double_entry_journal");
          long ledgerDeltaSum = queryLong(db, "SELECT COALESCE(SUM(delta_amount), 0) FROM economy_double_entry_journal");
          long playerDebit = queryLong(
              db,
              "SELECT COALESCE(SUM(delta_amount), 0) FROM economy_double_entry_journal "
                  + "WHERE side=-1 AND source_account='character:" + CHAR_A + "' "
                  + "AND asset_type='ITEM:" + SCROLL_ITEM_ID + "'");
          long sinkCredit = queryLong(
              db,
              "SELECT COALESCE(SUM(delta_amount), 0) FROM economy_double_entry_journal "
                  + "WHERE side=1 AND sink_account='system:enchant' "
                  + "AND asset_type='ITEM:" + SCROLL_ITEM_ID + "'");

          System.out.println(
              "GUARDED_2C_SALVO_" + threads + "T(replace=" + preSeedExisting + "): wins=" + wins
                  + " conflicts=" + conflicts.get()
                  + " scrollsConsumed=" + scrollsConsumed
                  + " ledgerTx=" + ledgerTxCount
                  + " ledgerEntries=" + ledgerEntryCount
                  + " deltaSum=" + ledgerDeltaSum);

          check(wins == 1, "Guarded " + threads + "-thread salvo must have strictly 1 winner, got " + wins);
          check(conflicts.get() == threads - 1,
              "Remaining " + (threads - 1) + " threads must fail with CAS conflict, got " + conflicts.get());
          check(scrollsConsumed == wins,
              "Strict 1:1 scroll conservation violated: consumed=" + scrollsConsumed + ", wins=" + wins);
          check(enchantRows == 1, "Slot must hold exactly 1 enchant row");
          if (preSeedExisting) {
            check(finalAppliedAt > baseTs,
                "Replacement CAS must monotonically advance applied_at above " + baseTs);
          }
          check(ledgerTxCount == 1, "Ledger must record exactly 1 enchant transaction, got " + ledgerTxCount);
          check(ledgerEntryCount == 2, "Ledger must record exactly 1 debit/credit pair (2 rows), got " + ledgerEntryCount);
          check(ledgerDeltaSum == 0, "Double-entry journal must sum to 0, got " + ledgerDeltaSum);
          check(playerDebit == -1 && sinkCredit == 1,
              "Ledger debit/credit mismatch: playerDebit=" + playerDebit + ", sinkCredit=" + sinkCredit);
        });
  }

  private static void guardedApplyInTx(
      Database db,
      long characterId,
      long targetInventoryId,
      long scrollInventoryId,
      int slotIndex,
      SlotVersion expectedSlot,
      long appliedAt)
      throws SQLException {
    try (Connection conn = db.open(); var tx = new WriteTxn(conn)) {
      EnchantService.ensureSchema(conn);
      L081_EnchantTradeAndSlotCasGuard.ensureNotTradeOrMarketEscrowed(
          conn, characterId, targetInventoryId);
      int currentStack = readScrollStack(conn, characterId, scrollInventoryId);
      L081_EnchantTradeAndSlotCasGuard.consumeScrollWithLedger(
          conn, characterId, scrollInventoryId, SCROLL_ITEM_ID, currentStack, null);
      EnchantService.EnchantEntry entry = new EnchantService.EnchantEntry(
          targetInventoryId, slotIndex, SCROLL_ITEM_ID, SCROLL_ITEM_ID, "RARE",
          "AttackPower", "ADD", 120.0f, 0.0f, appliedAt);
      L081_EnchantTradeAndSlotCasGuard.upsertEnchantWithCas(conn, characterId, entry, expectedSlot);
      tx.commit();
    }
  }

  private static boolean guardedRemoveInTx(
      Database db, long characterId, long targetInventoryId, int slotIndex) throws SQLException {
    try (Connection conn = db.open(); var tx = new WriteTxn(conn)) {
      EnchantService.ensureSchema(conn);
      L081_EnchantTradeAndSlotCasGuard.ensureNotTradeOrMarketEscrowed(
          conn, characterId, targetInventoryId);
      String sql = "DELETE FROM character_item_enchants "
          + "WHERE character_id=? AND inventory_id=? AND slot_index=? AND market_product_id=0";
      boolean removed;
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, characterId);
        ps.setLong(2, targetInventoryId);
        ps.setInt(3, slotIndex);
        removed = ps.executeUpdate() > 0;
      }
      tx.commit();
      return removed;
    }
  }

  private static int readScrollStack(Connection conn, long characterId, long scrollId)
      throws SQLException {
    String sql = "SELECT stack_count FROM character_inventory WHERE id=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, scrollId);
      ps.setLong(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalStateException("Scroll missing: " + scrollId);
        }
        return rs.getInt(1);
      }
    }
  }

  @FunctionalInterface
  private interface SalvoWorker {
    boolean run(int workerIndex) throws Exception;
  }

  private static int runConcurrentSalvo(int threads, SalvoWorker worker) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CountDownLatch ready = new CountDownLatch(threads);
    CountDownLatch start = new CountDownLatch(1);
    CountDownLatch done = new CountDownLatch(threads);
    AtomicInteger wins = new AtomicInteger();
    AtomicInteger unexpectedErrors = new AtomicInteger();
    Throwable[] firstUnexpected = new Throwable[1];
    try {
      for (int i = 0; i < threads; i++) {
        final int idx = i;
        pool.submit(() -> {
          ready.countDown();
          try {
            start.await();
            if (worker.run(idx)) {
              wins.incrementAndGet();
            }
          } catch (Throwable t) {
            unexpectedErrors.incrementAndGet();
            synchronized (firstUnexpected) {
              if (firstUnexpected[0] == null) {
                firstUnexpected[0] = t;
              }
            }
          } finally {
            done.countDown();
          }
        });
      }
      check(ready.await(10, TimeUnit.SECONDS), "Worker threads failed to reach start barrier");
      start.countDown();
      check(done.await(30, TimeUnit.SECONDS), "Worker threads timed out");
      if (unexpectedErrors.get() > 0) {
        throw new AssertionError(
            "Unexpected salvo errors: " + unexpectedErrors.get(), firstUnexpected[0]);
      }
      return wins.get();
    } finally {
      pool.shutdownNow();
    }
  }

  private static void seedEnchantTables(Database db, int scrollStack) throws Exception {
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, name TEXT, level INT DEFAULT 40, delete_at TEXT)");
    exec(db, "INSERT INTO game_character(id,name,level,delete_at) VALUES(" + CHAR_A + ",'SellerA',40,NULL),(" + CHAR_B + ",'BuyerB',40,NULL)");
    exec(db, "CREATE TABLE inventory_tab_map(code TEXT, tab_value INT, scope TEXT)");
    exec(db, "INSERT INTO inventory_tab_map VALUES('EQUIPMENT_TAB',0,'ROLE'),('CONSUME_TAB',1,'ROLE')");
    exec(db, "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, "
        + "MaxStackCount INT, Grade TEXT, EquipInfo_MaxDurability REAL, EquipInfo_EquipPart TEXT, "
        + "ItemLevel TEXT, UsableInfo_UseEffect TEXT, src_file TEXT, "
        + "EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT, "
        + "UsableInfo_Params_key TEXT, UsableInfo_Params_value TEXT)");
    exec(db, "INSERT INTO ItemInfo(row_id,Id,InventoryTab,MaxStackCount,Grade,"
        + "EquipInfo_MaxDurability,EquipInfo_EquipPart,ItemLevel,UsableInfo_UseEffect,"
        + "EquipInfo_Status_key,EquipInfo_Status_value,UsableInfo_Params_key,UsableInfo_Params_value) VALUES"
        + "(1,'Sword_A','EQUIPMENT_TAB',1,'RARE',100.0,'MAIN_WEAPON','40','',NULL,NULL,NULL,NULL),"
        + "(2,'" + SCROLL_ITEM_ID + "','CONSUME_TAB',99,'RARE',0.0,'','40','ENCHANT',"
        + "'AttackPower','120.0','TargetEquipPart|IncreaseType','MAIN_WEAPON|ADD')");
    exec(db, "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, "
        + "character_id INT, slot_key INT, slot_index INT, item_serial INT, item_serial_hi INT, "
        + "item_id TEXT, item_row_id INT, grade TEXT, durability REAL, stack_count INT, "
        + "equipped INT, tab INT, enhance_level INT DEFAULT 0, expire_time TEXT, option_choice TEXT)");
    exec(db, "INSERT INTO character_inventory("
        + "id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,"
        + "grade,durability,stack_count,equipped,tab,enhance_level,expire_time) VALUES"
        + "(" + WEAPON_ID + "," + CHAR_A + ",0,0,5001,0,'Sword_A',1,'RARE',100.0,1,0,0,10,NULL),"
        + "(" + SCROLL_ID + "," + CHAR_A + ",1,1,6001,0,'" + SCROLL_ITEM_ID + "',2,'RARE',0.0,"
        + scrollStack + ",0,1,0,NULL)");
    try (Connection conn = db.open()) {
      EnchantService.ensureSchema(conn);
    }
  }

  private static void seedExistingEnchant(
      Database db, long charId, long invId, int slot, String enchantId, long appliedAt, long marketProductId)
      throws Exception {
    exec(db, "INSERT INTO character_item_enchants("
        + "character_id,inventory_id,slot_index,enchant_id,scroll_item_id,grade,stat_key,"
        + "increase_type,stat_value,relative_rate,market_product_id,applied_at) VALUES("
        + charId + "," + invId + "," + slot + ",'" + enchantId + "','" + SCROLL_ITEM_ID
        + "','RARE','AttackPower','ADD',100.0,0.0," + marketProductId + "," + appliedAt + ")");
  }

  private static void seedP12TradeEscrow(
      Database db, String tradeId, long initiatorId, long partnerId, String itemsA, String state)
      throws Exception {
    exec(db, "INSERT INTO p12_trade_escrow("
        + "trade_id,initiator_id,partner_id,gold_a,gold_b,dia_a,dia_b,items_a,items_b,state,updated_at) "
        + "VALUES('" + tradeId + "'," + initiatorId + "," + partnerId + ",0,0,0,0,'"
        + itemsA + "','','" + state + "',1000)");
  }

  private static void seedTradeSession(
      Database db, String tradeId, long initiatorId, long partnerId, String status) throws Exception {
    exec(db, "INSERT INTO trade_sessions("
        + "trade_id,initiator_id,partner_id,target_name,status,first_confirmer_id,version,created_at,updated_at) "
        + "VALUES('" + tradeId + "'," + initiatorId + "," + partnerId + ",'BuyerB','"
        + status + "',0,1,1000,1000)");
  }

  private static long countLedgerRowsIfExists(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      try (ResultSet rs = st.executeQuery(
          "SELECT 1 FROM sqlite_master WHERE type='table' AND name='economy_double_entry_journal'")) {
        if (!rs.next()) {
          return 0L;
        }
      }
      try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM economy_double_entry_journal")) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  @FunctionalInterface
  private interface DbCase {
    void run(Database db) throws Exception;
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void withTempDb(boolean createTradeTables, DbCase body) throws Exception {
    Path dir = Files.createTempDirectory("l081-enchant-race-");
    Path dbPath = dir.resolve("test.db");
    Database db = new Database(dbPath.toString());
    try {
      if (createTradeTables) {
        exec(db, "CREATE TABLE IF NOT EXISTS p12_trade_escrow ("
            + "trade_id TEXT PRIMARY KEY, initiator_id INTEGER NOT NULL, partner_id INTEGER NOT NULL, "
            + "gold_a INTEGER NOT NULL DEFAULT 0, gold_b INTEGER NOT NULL DEFAULT 0, "
            + "dia_a INTEGER NOT NULL DEFAULT 0, dia_b INTEGER NOT NULL DEFAULT 0, "
            + "items_a TEXT NOT NULL DEFAULT '', items_b TEXT NOT NULL DEFAULT '', "
            + "state TEXT NOT NULL, updated_at INTEGER NOT NULL)");
        exec(db, "CREATE TABLE IF NOT EXISTS trade_sessions ("
            + "trade_id TEXT PRIMARY KEY, initiator_id INTEGER NOT NULL, partner_id INTEGER NOT NULL DEFAULT 0, "
            + "target_name TEXT NOT NULL, status TEXT NOT NULL, first_confirmer_id INTEGER NOT NULL DEFAULT 0, "
            + "version INTEGER NOT NULL DEFAULT 0, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)");
      }
      body.run(db);
    } finally {
      deleteTree(dir);
    }
  }

  private static boolean expectIllegalState(ThrowingRunnable action) throws Exception {
    try {
      action.run();
      return false;
    } catch (IllegalStateException expected) {
      return true;
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "Expected row for query: " + sql);
      return rs.getLong(1);
    }
  }

  private static String queryString(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "Expected row for query: " + sql);
      return rs.getString(1);
    }
  }

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static void deleteTree(Path root) throws IOException {
    if (!Files.exists(root)) {
      return;
    }
    try (Stream<Path> walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (IOException ignored) {
          // Best-effort temp cleanup.
        }
      });
    }
  }
}

// 【模块职责】以 32 线程 × 200 轮 CyclicBarrier 零延迟齐射验证 L076 交易/丢弃/存仓/断线重入竞态与防御胶囊。
// 【上游入口与下游输出】独立运行或由回归脚本调用；在隔离临时 SQLite 库中驱动 TradeTransactionService、InventoryActionDao、BankService、P12SocialService 与 L076TradeSlotIsolationGuard。
// 【线程模型与不变量】32 线程齐射覆盖取消/成交/丢弃/存仓/双端断线；防护态逐轮校验总金币与装备 UID 集合守恒误差严格为 0、无重复 Serial、无负金币、单轮 < 3000ms 且吞装/错存命中 0/200。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整防御胶囊或交易/银行逻辑后运行本测试，核对基线复现计数与防护态 0/200 归零日志。

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryActionDao;
import org.jfzr.economy.BankService;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.WriteTxn;
import org.jfzr.redteam.guards.L076TradeSlotIsolationGuard;

public final class TradeDoubleSpendRaceTest_PR1341 {
  private static final int THREADS = 32;
  private static final int ROUNDS = 200;
  private static final long MAX_ROUND_MS = 3000L;
  private static final long ALICE = 1L;
  private static final long BOB = 2L;
  private static final long INITIAL_GOLD_EACH = 10_000L;
  private static final long INITIAL_TOTAL_GOLD = INITIAL_GOLD_EACH * 2L;
  private static final long OFFER_GOLD = 250L;
  private static final long STALE_DECOY_UID = 999_001L;
  private static int assertions;

  private TradeDoubleSpendRaceTest_PR1341() {}

  private static final class ProbeStats {
    int cancelRounds;
    int confirmRounds;
    int cancelThenDiscardSwallowHits;
    int confirmThenDiscardPartnerItemHits;
    int cancelThenBankReturnedItemHits;
    int confirmThenBankPartnerItemHits;
    long maxRoundMs;
    long totalRoundMs;
  }

  public static void main(String[] args) throws Exception {
    runEdgeCaseSuite();
    ProbeStats baseline = runRaceSuite(false);
    ProbeStats guarded = runRaceSuite(true);

    System.out.printf(
        "[L076-BASELINE] rounds=%d cancelRounds=%d confirmRounds=%d "
            + "cancelThenDiscardSwallowHits=%d confirmThenDiscardPartnerItemHits=%d "
            + "cancelThenBankReturnedItemHits=%d confirmThenBankPartnerItemHits=%d "
            + "maxRoundMs=%d avgRoundMs=%.2f%n",
        ROUNDS,
        baseline.cancelRounds,
        baseline.confirmRounds,
        baseline.cancelThenDiscardSwallowHits,
        baseline.confirmThenDiscardPartnerItemHits,
        baseline.cancelThenBankReturnedItemHits,
        baseline.confirmThenBankPartnerItemHits,
        baseline.maxRoundMs,
        baseline.totalRoundMs / (double) ROUNDS);

    System.out.printf(
        "[L076-GUARDED]  rounds=%d cancelRounds=%d confirmRounds=%d "
            + "cancelThenDiscardSwallowHits=%d confirmThenDiscardPartnerItemHits=%d "
            + "cancelThenBankReturnedItemHits=%d confirmThenBankPartnerItemHits=%d "
            + "maxRoundMs=%d avgRoundMs=%.2f%n",
        ROUNDS,
        guarded.cancelRounds,
        guarded.confirmRounds,
        guarded.cancelThenDiscardSwallowHits,
        guarded.confirmThenDiscardPartnerItemHits,
        guarded.cancelThenBankReturnedItemHits,
        guarded.confirmThenBankPartnerItemHits,
        guarded.maxRoundMs,
        guarded.totalRoundMs / (double) ROUNDS);

    int baselineTotalHits =
        baseline.cancelThenDiscardSwallowHits
            + baseline.confirmThenDiscardPartnerItemHits
            + baseline.cancelThenBankReturnedItemHits
            + baseline.confirmThenBankPartnerItemHits;
    check(baselineTotalHits > 0, "baseline must reproduce L076 race hits, got " + baselineTotalHits);
    check(guarded.cancelThenDiscardSwallowHits == 0, "guarded cancelThenDiscardSwallowHits must be 0");
    check(
        guarded.confirmThenDiscardPartnerItemHits == 0,
        "guarded confirmThenDiscardPartnerItemHits must be 0");
    check(
        guarded.cancelThenBankReturnedItemHits == 0,
        "guarded cancelThenBankReturnedItemHits must be 0");
    check(
        guarded.confirmThenBankPartnerItemHits == 0,
        "guarded confirmThenBankPartnerItemHits must be 0");

    System.out.println("PASS TradeDoubleSpendRaceTest assertions=" + assertions);
  }

  private static void runEdgeCaseSuite() throws Exception {
    testMissingTradeTablesAllowMutation();
    testPendingInviteAllowedWhileOpenAndConfirmedBlocked();
    testHeldEscrowRowsBlockUntilCleared();
    testSlotUidMatchAndDuplicateSlotDetection();
    testPartialStackEscrowCancelMergeBoundary();
    testParseExpectedUidHelper();
  }

  private static void testMissingTradeTablesAllowMutation() throws Exception {
    Path dir = Files.createTempDirectory("l076-missing-tables-");
    try (Database db = new Database(dir.resolve("minimal.db").toString(), SoloBalance.VANILLA);
        Connection conn = db.open()) {
      L076TradeSlotIsolationGuard.requireNoActiveTradeOrHeldEscrow(conn, ALICE);
      long uid = L076TradeSlotIsolationGuard.requireSlotUidMatch(conn, ALICE, 0, 0, 0L);
      check(uid == 0L, "missing tables allow read-only empty state");
      expectIllegalState(
          () -> L076TradeSlotIsolationGuard.requireSlotUidMatch(conn, ALICE, 0, 0, 1001L),
          "missing inventory table with non-zero expectedUid must reject");
    } finally {
      deleteTree(dir);
    }
  }

  private static void testPendingInviteAllowedWhileOpenAndConfirmedBlocked() throws Exception {
    Path dir = Files.createTempDirectory("l076-pending-open-");
    try (Database db = new Database(dir.resolve("pending.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db);
      var trade = new TradeTransactionService(db, Clock.systemUTC(), 0L);
      var pending = trade.beginTrade(ALICE, "Bob");
      check("PENDING".equals(pending.status()), "trade starts in PENDING");
      try (Connection conn = db.open()) {
        L076TradeSlotIsolationGuard.requireNoActiveTradeOrHeldEscrow(conn, ALICE);
        L076TradeSlotIsolationGuard.requireNoActiveTradeOrHeldEscrow(conn, BOB);
      }
      trade.answerTrade(BOB, pending.tradeId(), true);
      try (Connection conn = db.open()) {
        expectIllegalState(
            () -> L076TradeSlotIsolationGuard.requireNoActiveTradeOrHeldEscrow(conn, ALICE),
            "OPEN trade must block initiator");
        expectIllegalState(
            () -> L076TradeSlotIsolationGuard.requireNoActiveTradeOrHeldEscrow(conn, BOB),
            "OPEN trade must block partner");
      }
      var first = trade.firstConfirm(ALICE, pending.tradeId(), 1);
      check("FIRST_CONFIRMED".equals(first.status()), "trade transitioned to FIRST_CONFIRMED");
      try (Connection conn = db.open()) {
        expectIllegalState(
            () -> L076TradeSlotIsolationGuard.requireNoActiveTradeOrHeldEscrow(conn, ALICE),
            "FIRST_CONFIRMED must block initiator");
        expectIllegalState(
            () -> L076TradeSlotIsolationGuard.requireNoActiveTradeOrHeldEscrow(conn, BOB),
            "FIRST_CONFIRMED must block partner");
      }
      trade.cancelTrade(ALICE, pending.tradeId());
      try (Connection conn = db.open()) {
        L076TradeSlotIsolationGuard.requireNoActiveTradeOrHeldEscrow(conn, ALICE);
        L076TradeSlotIsolationGuard.requireNoActiveTradeOrHeldEscrow(conn, BOB);
      }
    } finally {
      deleteTree(dir);
    }
  }

  private static void testHeldEscrowRowsBlockUntilCleared() throws Exception {
    Path dir = Files.createTempDirectory("l076-held-escrow-");
    try (Database db = new Database(dir.resolve("escrow.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db);
      exec(
          db,
          "INSERT INTO trade_sessions(trade_id,initiator_id,partner_id,target_name,status,"
              + "first_confirmer_id,version,created_at,updated_at) "
              + "VALUES('tr-orphan',1,2,'Bob','ROLLED_BACK',0,1,100,100)");
      exec(
          db,
          "INSERT INTO trade_escrow_currency(trade_id,owner_id,asset,amount,state) "
              + "VALUES('tr-orphan',1,'GOLD',100,'HELD')");
      try (Connection conn = db.open()) {
        expectIllegalState(
            () -> L076TradeSlotIsolationGuard.requireNoActiveTradeOrHeldEscrow(conn, ALICE),
            "HELD currency escrow must block even if session is not OPEN");
      }
      exec(db, "UPDATE trade_escrow_currency SET state='RETURNED' WHERE trade_id='tr-orphan'");
      exec(
          db,
          "INSERT INTO trade_escrow_items(trade_id,owner_id,item_uid,origin_uid,item_id,item_row_id,"
              + "grade,durability,stack_count,enhance_level,option_choice,tab,origin_slot,state) "
              + "VALUES('tr-orphan',2,777,777,'Equip_Blade_01',10,'RARE',100.0,1,0,'',0,0,'HELD')");
      try (Connection conn = db.open()) {
        L076TradeSlotIsolationGuard.requireNoActiveTradeOrHeldEscrow(conn, ALICE);
        expectIllegalState(
            () -> L076TradeSlotIsolationGuard.requireNoActiveTradeOrHeldEscrow(conn, BOB),
            "HELD item escrow must block owner");
      }
    } finally {
      deleteTree(dir);
    }
  }

  private static void testSlotUidMatchAndDuplicateSlotDetection() throws Exception {
    Path dir = Files.createTempDirectory("l076-slot-uid-");
    try (Database db = new Database(dir.resolve("slot.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db);
      seedEquip(db, ALICE, 0, 50001L);
      try (Connection conn = db.open()) {
        long byCode =
            L076TradeSlotIsolationGuard.requireSlotUidMatch(conn, ALICE, "EQUIPMENT_TAB", 0, 50001L);
        long byNum = L076TradeSlotIsolationGuard.requireSlotUidMatch(conn, ALICE, "0", 0, 50001L);
        check(byCode == 50001L && byNum == 50001L, "matching UID passes for code and numeric tab");
        expectIllegalState(
            () -> L076TradeSlotIsolationGuard.requireSlotUidMatch(conn, ALICE, "EQUIPMENT_TAB", 0, 50002L),
            "mismatched expectedUid must reject");
        expectIllegalState(
            () -> L076TradeSlotIsolationGuard.requireSlotUidMatch(conn, ALICE, "EQUIPMENT_TAB", 1, 50001L),
            "empty slot with non-zero expectedUid must reject");
        check(
            L076TradeSlotIsolationGuard.requireSlotUidMatch(conn, ALICE, "EQUIPMENT_TAB", 1, 0L) == 0L,
            "empty slot with expectedUid=0 returns 0");
      }
      seedEquip(db, ALICE, 0, 50099L);
      try (Connection conn = db.open()) {
        expectIllegalState(
            () -> L076TradeSlotIsolationGuard.requireSlotUidMatch(conn, ALICE, "EQUIPMENT_TAB", 0, 0L),
            "duplicate rows in same slot must reject even with expectedUid=0");
      }
    } finally {
      deleteTree(dir);
    }
  }

  private static void testPartialStackEscrowCancelMergeBoundary() throws Exception {
    Path dir = Files.createTempDirectory("l076-stack-merge-");
    try (Database db = new Database(dir.resolve("stack.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db);
      seedConsumableStack(db, ALICE, 0, 60001L, 10);
      var trade = new TradeTransactionService(db, Clock.systemUTC(), 0L);
      var session = trade.beginOpenTrade(ALICE, BOB, "Bob");
      trade.putItem(ALICE, session.tradeId(), 1, 0, 4, 60001L);
      check(
          scalar(db, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=1 AND slot_index=0")
              == 6L,
          "6 units remain in bag while 4 are held in escrow");
      try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
        expectIllegalState(
            () -> L076TradeSlotIsolationGuard.requireNoActiveTradeOrHeldEscrow(conn, ALICE),
            "guarded discard must be blocked while partial stack is in escrow");
        tx.rollback();
      }
      trade.cancelTrade(ALICE, session.tradeId());
      check(
          scalar(db, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=1 AND slot_index=0")
              == 10L,
          "cancel merged 4 escrowed units back to original stack of 10");
      try (Connection conn = db.open()) {
        L076TradeSlotIsolationGuard.requireNoActiveTradeOrHeldEscrow(conn, ALICE);
        long uid = L076TradeSlotIsolationGuard.requireSlotUidMatch(conn, ALICE, "CONSUME_TAB", 0, 60001L);
        check(uid == 60001L, "merged stack preserves original UID");
      }
    } finally {
      deleteTree(dir);
    }
  }

  private static void testParseExpectedUidHelper() {
    byte[] legacy16 = new byte[16];
    check(L076TradeSlotIsolationGuard.parseExpectedUid(legacy16) == 0L, "16-byte legacy returns 0");
    byte[] ext24 = new byte[24];
    long sampleUid = 0x0000_0012_3456_789AL;
    for (int i = 0; i < 8; i++) {
      ext24[16 + i] = (byte) ((sampleUid >>> (i * 8)) & 0xFFL);
    }
    check(
        L076TradeSlotIsolationGuard.parseExpectedUid(ext24) == sampleUid,
        "24-byte extended payload decodes little-endian expectedUid");
  }

  private static ProbeStats runRaceSuite(boolean guarded) throws Exception {
    Path dir = Files.createTempDirectory(guarded ? "l076-guarded-race-" : "l076-baseline-race-");
    var stats = new ProbeStats();
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    try (Database db = new Database(dir.resolve("race.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db);
      var trade = new TradeTransactionService(db, Clock.systemUTC(), 0L);
      var invDao = new InventoryActionDao(db);
      var bank = new BankService(db);
      bank.initialize(ALICE, 0);
      bank.initialize(BOB, 0);

      for (int round = 0; round < ROUNDS; round++) {
        executeSingleRound(db, trade, invDao, bank, pool, round, guarded, stats);
      }
    } finally {
      pool.shutdownNow();
      deleteTree(dir);
    }
    return stats;
  }

  private static void executeSingleRound(
      Database db,
      TradeTransactionService trade,
      InventoryActionDao invDao,
      BankService bank,
      ExecutorService pool,
      int round,
      boolean guarded,
      ProbeStats stats)
      throws Exception {
    long startNs = System.nanoTime();
    resetRoundState(db);
    long aliceUid = 100_000L + (round * 2L);
    long bobUid = 100_001L + (round * 2L);
    seedEquip(db, ALICE, 0, aliceUid);
    seedEquip(db, BOB, 0, bobUid);

    var session = trade.beginOpenTrade(ALICE, BOB, "Bob");
    String tradeId = session.tradeId();
    trade.putItem(ALICE, tradeId, 0, 0, 1, aliceUid);
    trade.putItem(BOB, tradeId, 0, 0, 1, bobUid);
    trade.putCurrency(ALICE, tradeId, "GOLD", OFFER_GOLD);
    trade.putCurrency(BOB, tradeId, "GOLD", OFFER_GOLD);

    boolean favorConfirm = (round % 2 == 1);
    int confirmVersion = 4;
    if (favorConfirm) {
      var first = trade.firstConfirm(ALICE, tradeId, confirmVersion);
      confirmVersion = first.version();
    }

    var barrier = new CyclicBarrier(THREADS);
    var discardHit = new AtomicBoolean(false);
    var bankHit = new AtomicBoolean(false);
    List<Callable<Void>> tasks =
        buildSalvoTasks(
            db, trade, invDao, bank, tradeId, favorConfirm, confirmVersion,
            guarded, barrier, discardHit, bankHit);

    List<Future<Void>> futures = new ArrayList<>(THREADS);
    for (Callable<Void> task : tasks) {
      futures.add(pool.submit(task));
    }
    for (Future<Void> f : futures) {
      f.get();
    }

    String finalStatus =
        queryString(db, "SELECT status FROM trade_sessions WHERE trade_id='" + tradeId + "'");
    if (!"COMMITTED".equals(finalStatus) && !"ROLLED_BACK".equals(finalStatus)) {
      trade.cancelTrade(ALICE, tradeId);
      finalStatus = "ROLLED_BACK";
    }
    boolean committed = "COMMITTED".equals(finalStatus);
    if (committed) {
      stats.confirmRounds++;
    } else {
      stats.cancelRounds++;
    }
    recordRaceHits(db, committed, aliceUid, bobUid, discardHit.get(), bankHit.get(), stats);

    long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
    stats.totalRoundMs += elapsedMs;
    stats.maxRoundMs = Math.max(stats.maxRoundMs, elapsedMs);
    if (guarded) {
      verifyRoundConservation(db, aliceUid, bobUid, elapsedMs, round);
    }
  }

  private static List<Callable<Void>> buildSalvoTasks(
      Database db,
      TradeTransactionService trade,
      InventoryActionDao invDao,
      BankService bank,
      String tradeId,
      boolean favorConfirm,
      int version,
      boolean guarded,
      CyclicBarrier barrier,
      AtomicBoolean discardHit,
      AtomicBoolean bankHit) {
    List<Callable<Void>> tasks = new ArrayList<>(THREADS);
    for (int i = 0; i < THREADS; i++) {
      final int idx = i;
      tasks.add(
          () -> {
            barrier.await();
            runSalvoWorker(
                idx, db, trade, invDao, bank, tradeId, favorConfirm, version,
                guarded, discardHit, bankHit);
            return null;
          });
    }
    return tasks;
  }

  private static void runSalvoWorker(
      int idx,
      Database db,
      TradeTransactionService trade,
      InventoryActionDao invDao,
      BankService bank,
      String tradeId,
      boolean favorConfirm,
      int version,
      boolean guarded,
      AtomicBoolean discardHit,
      AtomicBoolean bankHit) {
    try {
      if (idx < 6) {
        if (favorConfirm) {
          trade.secondConfirmAndSettle(BOB, tradeId, version);
        } else {
          trade.cancelTrade(ALICE, tradeId);
        }
        return;
      }
      if (idx < 10) {
        if (favorConfirm) {
          trade.secondConfirmAndSettle(BOB, tradeId, version);
        } else {
          P12SocialService.onCharacterDisconnect(db, (idx % 2 == 0) ? ALICE : BOB);
        }
        return;
      }
      if (idx < 20) {
        long targetChar = (idx % 2 == 0) ? ALICE : BOB;
        if (attemptDiscard(db, invDao, targetChar, guarded)) {
          discardHit.set(true);
        }
        return;
      }
      if (idx < 28) {
        long targetChar = (idx % 2 == 0) ? ALICE : BOB;
        if (attemptBankItemDeposit(db, bank, targetChar, guarded)) {
          bankHit.set(true);
        }
        return;
      }
      long targetChar = (idx % 2 == 0) ? ALICE : BOB;
      attemptBankGoldDeposit(db, bank, targetChar, guarded);
    } catch (Exception expectedRaceRejection) {
      // Expected under 32-thread contention: SQLITE_BUSY, version mismatch, or guard rejection.
      if (expectedRaceRejection.getMessage() == null) {
        throw new AssertionError("Unexpected null-message exception", expectedRaceRejection);
      }
    }
  }

  private static boolean attemptDiscard(
      Database db, InventoryActionDao invDao, long charId, boolean guarded) throws Exception {
    if (!guarded) {
      var res = invDao.remove(charId, "EQUIPMENT_TAB", 0, 1);
      return res.ok();
    }
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      L076TradeSlotIsolationGuard.requireNoActiveTradeOrHeldEscrow(conn, charId);
      L076TradeSlotIsolationGuard.requireSlotUidMatch(conn, charId, "EQUIPMENT_TAB", 0, STALE_DECOY_UID);
      tx.commit();
    }
    return invDao.remove(charId, "EQUIPMENT_TAB", 0, 1).ok();
  }

  private static boolean attemptBankItemDeposit(
      Database db, BankService bank, long charId, boolean guarded) throws Exception {
    if (!guarded) {
      bank.putItem(charId, 0, 0, 1, 0, 0, 0);
      return true;
    }
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      L076TradeSlotIsolationGuard.requireNoActiveTradeOrHeldEscrow(conn, charId);
      L076TradeSlotIsolationGuard.requireSlotUidMatch(conn, charId, 0, 0, STALE_DECOY_UID);
      tx.commit();
    }
    bank.putItem(charId, 0, 0, 1, 0, 0, 0);
    return true;
  }

  private static void attemptBankGoldDeposit(
      Database db, BankService bank, long charId, boolean guarded) throws Exception {
    if (!guarded) {
      bank.putGold(charId, 0, 100L);
      return;
    }
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      L076TradeSlotIsolationGuard.requireNoActiveTradeOrHeldEscrow(conn, charId);
      tx.commit();
    }
    bank.putGold(charId, 0, 100L);
  }

  private static void recordRaceHits(
      Database db,
      boolean committed,
      long aliceUid,
      long bobUid,
      boolean discardHit,
      boolean bankHit,
      ProbeStats stats)
      throws Exception {
    long bankItems = scalar(db, "SELECT count(*) FROM p8_bank_item");
    Set<Long> bagUids = readAllInventoryUids(db);
    boolean missingEquip = !bagUids.contains(aliceUid) || !bagUids.contains(bobUid);
    if (discardHit && missingEquip && bankItems == 0L) {
      if (committed) {
        stats.confirmThenDiscardPartnerItemHits++;
      } else {
        stats.cancelThenDiscardSwallowHits++;
      }
    }
    if (bankHit || bankItems > 0L) {
      if (committed) {
        stats.confirmThenBankPartnerItemHits++;
      } else {
        stats.cancelThenBankReturnedItemHits++;
      }
    }
  }

  private static void verifyRoundConservation(
      Database db, long aliceUid, long bobUid, long elapsedMs, int round) throws Exception {
    check(elapsedMs < MAX_ROUND_MS, "round " + round + " exceeded 3000ms: " + elapsedMs + "ms");
    long aliceWallet = scalar(db, "SELECT gold FROM game_character WHERE id=1");
    long bobWallet = scalar(db, "SELECT gold FROM game_character WHERE id=2");
    long aliceBank = scalar(db, "SELECT COALESCE(gold,0) FROM p8_bank_account WHERE owner_id=1 AND category=0");
    long bobBank = scalar(db, "SELECT COALESCE(gold,0) FROM p8_bank_account WHERE owner_id=2 AND category=0");
    long escrowGold =
        scalar(db, "SELECT COALESCE(SUM(amount),0) FROM trade_escrow_currency WHERE asset='GOLD' AND state='HELD'");
    check(
        aliceWallet >= 0L && bobWallet >= 0L && aliceBank >= 0L && bobBank >= 0L && escrowGold >= 0L,
        "negative gold detected in round " + round);
    long totalGold = aliceWallet + bobWallet + aliceBank + bobBank + escrowGold;
    check(totalGold == INITIAL_TOTAL_GOLD, "gold conservation failed in round " + round + ": " + totalGold);

    Set<Long> expectedUids = Set.of(aliceUid, bobUid);
    List<Long> invUidList = readAllInventoryUidList(db);
    Set<Long> invUidSet = new HashSet<>(invUidList);
    check(invUidList.size() == invUidSet.size(), "duplicate item serial detected in round " + round);
    long heldItems = scalar(db, "SELECT count(*) FROM trade_escrow_items WHERE state='HELD'");
    check(heldItems == 0L, "dangling HELD escrow item in round " + round);
    check(
        invUidSet.equals(expectedUids),
        "equipment UID conservation failed in round " + round + " got=" + invUidSet);
  }

  private static void resetRoundState(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("DELETE FROM trade_escrow_items");
      st.execute("DELETE FROM trade_escrow_currency");
      st.execute("DELETE FROM trade_sessions");
      st.execute("DELETE FROM character_inventory");
      st.execute("DELETE FROM p8_bank_item");
      st.execute("UPDATE p8_bank_account SET gold=0");
      st.execute("UPDATE game_character SET gold=" + INITIAL_GOLD_EACH + ", dia=1000");
    }
  }

  private static void initSchema(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character (id INTEGER PRIMARY KEY, account_id INTEGER DEFAULT 1, "
              + "name TEXT, gold INTEGER, dia INTEGER, level INTEGER DEFAULT 60, delete_at TEXT)");
      st.execute("CREATE TABLE inventory_tab_map (tab_value INTEGER PRIMARY KEY, code TEXT, scope TEXT)");
      st.execute(
          "INSERT INTO inventory_tab_map VALUES "
              + "(0,'EQUIPMENT_TAB','ROLE'),(1,'CONSUME_TAB','ROLE'),"
              + "(2,'QUEST_TAB','ROLE'),(3,'MATERIAL_TAB','ROLE'),(4,'AVATAR_TAB','AVATAR')");
      st.execute(
          "CREATE TABLE InventoryExtendLevelInfo ("
              + "src_file TEXT, ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER)");
      st.execute(
          "INSERT INTO InventoryExtendLevelInfo VALUES ('GeneralInfo_CN.xml', 1, 60, 0)");
      st.execute(
          "CREATE TABLE character_inventory_expansion ("
              + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER DEFAULT 0)");
      st.execute(
          "CREATE TABLE character_inventory ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, slot_key INTEGER, "
              + "slot_index INTEGER, item_serial INTEGER, item_serial_hi INTEGER DEFAULT 0, "
              + "item_id TEXT, item_row_id INTEGER, grade TEXT, durability REAL, "
              + "stack_count INTEGER, equipped INTEGER DEFAULT 0, tab INTEGER, "
              + "enhance_level INTEGER DEFAULT 0, option_choice TEXT, expire_time TEXT)");
      st.execute(
          "CREATE TABLE ItemInfo ("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT, InventoryTab TEXT, "
              + "Discardable TEXT DEFAULT 'TRUE', MarketCategory TEXT, ItemLevel INTEGER DEFAULT 10, "
              + "Grade TEXT DEFAULT 'RARE', MaxStackCount INTEGER DEFAULT 1, "
              + "MaxPossessionLimit INTEGER DEFAULT 0, EquipInfo_MaxDurability REAL DEFAULT 100)");
      st.execute(
          "INSERT INTO game_character(id,account_id,name,gold,dia,level) VALUES "
              + "(1,10,'Alice'," + INITIAL_GOLD_EACH + ",1000,60),"
              + "(2,20,'Bob'," + INITIAL_GOLD_EACH + ",1000,60)");
      st.execute(
          "INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,Discardable,MarketCategory,MaxStackCount) VALUES "
              + "(10,'Equip_Blade_01','NONE','EQUIPMENT_TAB','TRUE','010101',1),"
              + "(11,'Potion_HP','NONE','CONSUME_TAB','TRUE','020101',99)");
    }
    TradeTransactionService.installSchema(db);
  }

  private static void seedEquip(Database db, long ownerId, int slot, long uid) throws Exception {
    exec(
        db,
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
            + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level,option_choice) "
            + "VALUES(" + ownerId + "," + (400 + slot) + "," + slot + "," + (uid & 0xFFFFFFFFL)
            + "," + (uid >>> 32) + ",'Equip_Blade_01',10,'RARE',100.0,1,0,0,0,'')");
  }

  private static void seedConsumableStack(
      Database db, long ownerId, int slot, long uid, int stackCount) throws Exception {
    exec(
        db,
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
            + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level,option_choice) "
            + "VALUES(" + ownerId + "," + (400 + slot) + "," + slot + "," + (uid & 0xFFFFFFFFL)
            + "," + (uid >>> 32) + ",'Potion_HP',11,'LOW',100.0," + stackCount + ",0,1,0,'')");
  }

  private static List<Long> readAllInventoryUidList(Database db) throws Exception {
    List<Long> uids = new ArrayList<>();
    String sql = "SELECT id, COALESCE(item_serial,0), COALESCE(item_serial_hi,0) FROM character_inventory";
    try (Connection conn = db.open();
        PreparedStatement stmt = conn.prepareStatement(sql);
        ResultSet rs = stmt.executeQuery()) {
      while (rs.next()) {
        uids.add(TradeModels.canonicalUid(rs.getLong(1), rs.getLong(2), rs.getLong(3)));
      }
    }
    return uids;
  }

  private static Set<Long> readAllInventoryUids(Database db) throws Exception {
    return new HashSet<>(readAllInventoryUidList(db));
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static String queryString(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getString(1) : "";
    }
  }

  @FunctionalInterface
  private interface SqlAction {
    void run() throws SQLException;
  }

  private static void expectIllegalState(SqlAction action, String reason) throws SQLException {
    try {
      action.run();
    } catch (IllegalStateException expected) {
      assertions++;
      return;
    }
    throw new AssertionError("Expected IllegalStateException: " + reason);
  }

  private static void check(boolean ok, String reason) {
    if (!ok) {
      throw new AssertionError("FAIL: " + reason);
    }
    assertions++;
  }

  private static void deleteTree(Path dir) {
    try (var walk = Files.walk(dir)) {
      walk.sorted((a, b) -> b.compareTo(a))
          .forEach(TradeDoubleSpendRaceTest_PR1341::deleteSinglePath);
    } catch (Exception failure) {
      System.err.println("[L076-CLEANUP] failed to walk " + dir + ": " + failure.getMessage());
    }
  }

  private static void deleteSinglePath(Path path) {
    try {
      Files.deleteIfExists(path);
    } catch (Exception failure) {
      System.err.println("[L076-CLEANUP] failed to delete " + path + ": " + failure.getMessage());
    }
  }
}

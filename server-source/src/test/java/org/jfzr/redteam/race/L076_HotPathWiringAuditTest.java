// 【模块职责】端到端复测 L076 生产热路径接线审计、32 线程×200 轮槽位 TOCTOU 双模式对照、断线瞬时写失败围栏与 SQLite 扩展忙码/单次 DDL 缓存。
// 【上游入口与下游输出】独立运行或由 CI 门禁调用；在隔离临时 SQLite 库中驱动既有生产类与 L076_WiringAuditGuard，输出清晰区分“胶囊已就绪待接线”与“主路径已生效”的核验报告。
// 【线程模型与不变量】32 线程 CyclicBarrier 零延迟齐射；防护态资产守恒误差严格为 0、无重复 Serial、无负金币、单轮 < 3000ms 且槽位 TOCTOU 与断线强成交均为 0。
// 【安全修改指南（供人类与轻量 AI 阅读）】接线窗口合入 1 行补丁后复跑本测试，确认 wiring audit 转为 HOT_PATH_WIRED 且所有断言通过。

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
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
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryActionDao;
import org.jfzr.economy.BankService;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.WriteTxn;
import org.jfzr.redteam.guards.L076DisconnectCancelGuard;
import org.jfzr.redteam.guards.L076_WiringAuditGuard;

public final class L076_HotPathWiringAuditTest {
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

  private L076_HotPathWiringAuditTest() {}

  private static final class SalvoStats {
    int cancelRounds;
    int confirmRounds;
    int cancelThenDiscardSwallowHits;
    int confirmThenDiscardPartnerItemHits;
    int cancelThenBankReturnedItemHits;
    int confirmThenBankPartnerItemHits;
    long maxRoundMs;
    long totalRoundMs;
    long conservationErrors;
    int duplicateSerials;
    int negativeGolds;

    int totalHits() {
      return cancelThenDiscardSwallowHits
          + confirmThenDiscardPartnerItemHits
          + cancelThenBankReturnedItemHits
          + confirmThenBankPartnerItemHits;
    }
  }

  public static void main(String[] args) throws Exception {
    Path repoRoot = resolveRepoRoot();
    L076_WiringAuditGuard.WiringAuditReport auditReport = runWiringAuditCheck(repoRoot);
    runSqliteExtendedBusyAndSingleDdlCheck();

    int baselineDisconnectViolations = runDisconnectWriteLockScenario(false);
    int guardedDisconnectViolations = runDisconnectWriteLockScenario(true);
    runDisconnectMultiTradeDrainCheck();

    SalvoStats baselineSalvo = runSlotToctouSalvo(false);
    SalvoStats guardedSalvo = runSlotToctouSalvo(true);

    printSalvoSummary("BASELINE", baselineSalvo);
    printSalvoSummary("GUARDED ", guardedSalvo);

    var metrics =
        new L076_WiringAuditGuard.DualModeMetrics(
            ROUNDS,
            baselineSalvo.totalHits(),
            guardedSalvo.totalHits(),
            baselineDisconnectViolations,
            guardedDisconnectViolations,
            guardedSalvo.maxRoundMs,
            guardedSalvo.totalRoundMs / (double) ROUNDS,
            guardedSalvo.conservationErrors,
            guardedSalvo.duplicateSerials,
            guardedSalvo.negativeGolds);

    System.out.println(metrics.formatSummary(auditReport));
    L076_WiringAuditGuard.assertDualModeParity(metrics, auditReport, MAX_ROUND_MS);
    assertions++;
    System.out.println("PASS L076_HotPathWiringAuditTest assertions=" + assertions);
  }

  private static L076_WiringAuditGuard.WiringAuditReport runWiringAuditCheck(Path repoRoot) {
    L076_WiringAuditGuard.WiringAuditReport report =
        L076_WiringAuditGuard.auditHotPathWiring(repoRoot);
    System.out.println(report.formatSummary());
    check(report.totalHotPaths() == 5, "must audit all 5 production hot-path hook points");
    check(report.capsulesReady(), "L076 defense capsules must be present and ready");
    for (L076_WiringAuditGuard.HotPathHookStatus hook : report.hooks()) {
      check(hook.fileExists(), "hot-path file must exist: " + hook.spec().filePath());
      System.out.printf(
          "  - %s [%s] %s:%d-%d (%s) -> %s%n",
          hook.spec().id(),
          hook.wired() ? "WIRED" : "PENDING",
          hook.spec().filePath(),
          hook.spec().startLine(),
          hook.spec().endLine(),
          hook.spec().symbol(),
          hook.diagnostic());
    }
    return report;
  }

  private static void runSqliteExtendedBusyAndSingleDdlCheck() throws Exception {
    check(
        L076_WiringAuditGuard.isSqliteBusyOrLocked(new SQLException("busy", "HY000", 5)),
        "SQLITE_BUSY (5) must be recognized");
    check(
        L076_WiringAuditGuard.isSqliteBusyOrLocked(new SQLException("locked", "HY000", 6)),
        "SQLITE_LOCKED (6) must be recognized");
    check(
        L076_WiringAuditGuard.isSqliteBusyOrLocked(new SQLException("recovery", "HY000", 261)),
        "SQLITE_BUSY_RECOVERY (261) must be recognized");
    check(
        L076_WiringAuditGuard.isSqliteBusyOrLocked(new SQLException("snapshot", "HY000", 517)),
        "SQLITE_BUSY_SNAPSHOT (517) must be recognized");
    check(
        L076_WiringAuditGuard.isSqliteBusyOrLocked(new SQLException("sharedcache", "HY000", 262)),
        "SQLITE_LOCKED_SHAREDCACHE (262) must be recognized");
    SQLException chained = new SQLException("wrapper", "HY000", 1);
    chained.setNextException(new SQLException("snapshot", "HY000", 517));
    check(
        L076_WiringAuditGuard.isSqliteBusyOrLocked(new IllegalStateException("outer", chained)),
        "wrapped nextException 517 must be recognized");
    check(
        !L076_WiringAuditGuard.isSqliteBusyOrLocked(new SQLException("constraint", "23000", 19)),
        "SQLITE_CONSTRAINT (19) must not be treated as busy");

    AtomicInteger attempts = new AtomicInteger(0);
    String retryResult =
        L076_WiringAuditGuard.runWithBusyRetry(
            5,
            1L,
            5L,
            () -> {
              int n = attempts.incrementAndGet();
              if (n == 1) {
                throw new SQLException("busy recovery", "HY000", 261);
              }
              if (n == 2) {
                throw new IllegalStateException(
                    "wrapped snapshot", new SQLException("busy snapshot", "HY000", 517));
              }
              return "RECOVERED";
            });
    check("RECOVERED".equals(retryResult) && attempts.get() == 3, "busy retry recovers 261/517");

    Path dir = Files.createTempDirectory("l076-ddl-cache-");
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    try (Database db = new Database(dir.resolve("ddl.db").toString(), SoloBalance.VANILLA)) {
      AtomicInteger ddlCalls = new AtomicInteger(0);
      try {
        L076_WiringAuditGuard.ensureSchemaOnce(
            db,
            ignored -> {
              ddlCalls.incrementAndGet();
              throw new SQLException("transient ddl failure", "HY000", 517);
            });
        throw new AssertionError("expected transient ddl failure");
      } catch (SQLException expected) {
        assertions++;
      }
      check(!L076_WiringAuditGuard.isSchemaInitialized(db), "failed DDL must not cache");

      var barrier = new CyclicBarrier(THREADS);
      List<Future<Void>> futures = new ArrayList<>(THREADS);
      for (int i = 0; i < THREADS; i++) {
        futures.add(
            pool.submit(
                () -> {
                  barrier.await();
                  L076_WiringAuditGuard.ensureSchemaOnce(
                      db,
                      targetDb -> {
                        ddlCalls.incrementAndGet();
                        TradeTransactionService.installSchema(targetDb);
                      });
                  return null;
                }));
      }
      for (Future<Void> f : futures) {
        f.get();
      }
      check(ddlCalls.get() == 2, "DDL runs once after transient failure under 32 threads");
      check(L076_WiringAuditGuard.isSchemaInitialized(db), "Database marked initialized");
    } finally {
      pool.shutdownNow();
      deleteTree(dir);
    }
  }

  private static int runDisconnectWriteLockScenario(boolean guarded) throws Exception {
    Path dir = Files.createTempDirectory(guarded ? "l076-disc-guard-" : "l076-disc-base-");
    Path dbPath = dir.resolve("disconnect.db");
    L076DisconnectCancelGuard.resetForTesting();
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      initSchema(db);
      long aliceUid = 700_001L;
      seedEquip(db, ALICE, 0, aliceUid);
      var trade = new TradeTransactionService(db, Clock.systemUTC(), 0L);
      var session = trade.beginOpenTrade(ALICE, BOB, "Bob");
      trade.putItem(ALICE, session.tradeId(), 0, 0, 1, aliceUid);
      var first = trade.firstConfirm(ALICE, session.tradeId(), 1);

      if (!guarded) {
        Database transientFailureDb = new Database(dbPath.toString(), SoloBalance.VANILLA);
        transientFailureDb.close();
        P12SocialService.onCharacterDisconnect(transientFailureDb, ALICE);
        var settled = trade.secondConfirmAndSettle(BOB, session.tradeId(), first.version());
        long bobHasAliceItem =
            scalar(
                db,
                "SELECT count(*) FROM character_inventory WHERE character_id=2 AND item_serial="
                    + aliceUid);
        System.out.printf(
            "[L076-DISCONNECT-BASELINE] bobForceSettleStatus=%s bobHasAliceItem=%d%n",
            settled.status(), bobHasAliceItem);
        return ("COMMITTED".equals(settled.status()) && bobHasAliceItem == 1L) ? 1 : 0;
      }

      boolean initialOk;
      try (Connection lockConn = openWriteLock(dbPath)) {
        try {
          initialOk =
              L076_WiringAuditGuard.onDisconnectWithCompensation(
                  db, ALICE, fastBusyAwareCancel(dbPath, trade));
          check(!initialOk, "guarded disconnect must report initial lock failure and keep fence");
          check(L076_WiringAuditGuard.isDisconnectFenced(ALICE), "Alice must remain fenced");

          boolean blocked = false;
          try {
            L076_WiringAuditGuard.requireBothParticipantsOnline(ALICE, BOB);
          } catch (IllegalStateException expectedFence) {
            blocked = true;
            assertions++;
          }
          check(blocked, "guarded disconnect fence must block Bob secondConfirm");
        } finally {
          releaseWriteLock(lockConn);
        }
      }

      boolean cleared = L076_WiringAuditGuard.onReconnectClearFence(ALICE);
      check(cleared, "reconnect must drain compensation and clear fence once lock released");
      String status =
          queryString(
              db, "SELECT status FROM trade_sessions WHERE trade_id='" + session.tradeId() + "'");
      long aliceHasItem =
          scalar(
              db,
              "SELECT count(*) FROM character_inventory WHERE character_id=1 AND item_serial="
                  + aliceUid);
      long bobHasItem =
          scalar(
              db,
              "SELECT count(*) FROM character_inventory WHERE character_id=2 AND item_serial="
                  + aliceUid);
      System.out.printf(
          "[L076-DISCONNECT-GUARDED]  statusAfterDrain=%s aliceHasItem=%d bobHasAliceItem=%d%n",
          status, aliceHasItem, bobHasItem);
      check("ROLLED_BACK".equals(status) && aliceHasItem == 1L && bobHasItem == 0L,
          "compensated disconnect must roll back trade and return Alice's item");
      return bobHasItem == 0L ? 0 : 1;
    } finally {
      L076DisconnectCancelGuard.resetForTesting();
      deleteTree(dir);
    }
  }

  private static L076DisconnectCancelGuard.CancelAction fastBusyAwareCancel(
      Path dbPath, TradeTransactionService trade) {
    return (database, characterId) -> {
      try (Connection probe = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
          Statement st = probe.createStatement()) {
        st.execute("PRAGMA busy_timeout=1");
        st.execute("BEGIN IMMEDIATE");
        st.execute("ROLLBACK");
      }
      return trade.cancelActiveTradeForCharacter(characterId);
    };
  }

  private static Connection openWriteLock(Path dbPath) throws SQLException {
    Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
    try (Statement st = conn.createStatement()) {
      st.execute("BEGIN IMMEDIATE");
    }
    return conn;
  }

  private static void releaseWriteLock(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute("ROLLBACK");
    }
  }

  private static void runDisconnectMultiTradeDrainCheck() throws Exception {
    Path dir = Files.createTempDirectory("l076-disc-drain-");
    L076DisconnectCancelGuard.resetForTesting();
    try (Database db = new Database(dir.resolve("drain.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db);
      var trade = new TradeTransactionService(db, Clock.systemUTC(), 0L);
      var openTrade = trade.beginOpenTrade(ALICE, BOB, "Bob");
      exec(
          db,
          "INSERT INTO trade_sessions(trade_id,initiator_id,partner_id,target_name,status,"
              + "first_confirmer_id,version,created_at,updated_at) "
              + "VALUES('tr-pending-extra',1,0,'Bob','PENDING',0,0,100,100)");
      boolean ok = L076_WiringAuditGuard.onDisconnectWithCompensation(db, ALICE);
      check(ok, "disconnect compensation must drain multiple active/PENDING trades");
      long remainingActive =
          scalar(
              db,
              "SELECT count(*) FROM trade_sessions WHERE (initiator_id=1 OR partner_id=1) "
                  + "AND status IN ('PENDING','OPEN','FIRST_CONFIRMED')");
      check(remainingActive == 0L, "all active/PENDING trades drained beyond LIMIT 1: " + openTrade.tradeId());
    } finally {
      L076DisconnectCancelGuard.resetForTesting();
      deleteTree(dir);
    }
  }

  private static SalvoStats runSlotToctouSalvo(boolean guarded) throws Exception {
    Path dir = Files.createTempDirectory(guarded ? "l076-audit-guarded-" : "l076-audit-baseline-");
    var stats = new SalvoStats();
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    try (Database db = new Database(dir.resolve("salvo.db").toString(), SoloBalance.VANILLA)) {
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
      SalvoStats stats)
      throws Exception {
    long startNs = System.nanoTime();
    resetRoundState(db);
    long aliceUid = 200_000L + (round * 2L);
    long bobUid = 200_001L + (round * 2L);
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
      confirmVersion = trade.firstConfirm(ALICE, tradeId, confirmVersion).version();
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
      verifyRoundConservation(db, aliceUid, bobUid, elapsedMs, round, stats);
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
      long targetChar = (idx % 2 == 0) ? ALICE : BOB;
      if (idx < 20) {
        if (attemptDiscard(db, invDao, targetChar, guarded)) {
          discardHit.set(true);
        }
        return;
      }
      if (idx < 28) {
        if (attemptBankItemDeposit(db, bank, targetChar, guarded)) {
          bankHit.set(true);
        }
        return;
      }
      attemptBankGoldDeposit(db, bank, targetChar, guarded);
    } catch (Exception expectedRaceRejection) {
      if (expectedRaceRejection.getMessage() == null) {
        throw new AssertionError("Unexpected null-message exception", expectedRaceRejection);
      }
    }
  }

  private static boolean attemptDiscard(
      Database db, InventoryActionDao invDao, long charId, boolean guarded) throws Exception {
    if (!guarded) {
      return invDao.remove(charId, "EQUIPMENT_TAB", 0, 1).ok();
    }
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      L076_WiringAuditGuard.guardSlotMutation(conn, charId, "EQUIPMENT_TAB", 0, STALE_DECOY_UID);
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
      L076_WiringAuditGuard.guardSlotMutation(conn, charId, 0, 0, STALE_DECOY_UID);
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
      L076_WiringAuditGuard.requireNoActiveTradeOrHeldEscrow(conn, charId);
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
      SalvoStats stats)
      throws Exception {
    long bankItems = scalar(db, "SELECT count(*) FROM p8_bank_item");
    Set<Long> bagUids = new HashSet<>(readAllInventoryUidList(db));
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
      Database db, long aliceUid, long bobUid, long elapsedMs, int round, SalvoStats stats)
      throws Exception {
    check(elapsedMs < MAX_ROUND_MS, "round " + round + " exceeded 3000ms: " + elapsedMs + "ms");
    long aliceWallet = scalar(db, "SELECT gold FROM game_character WHERE id=1");
    long bobWallet = scalar(db, "SELECT gold FROM game_character WHERE id=2");
    long aliceBank =
        scalar(db, "SELECT COALESCE(gold,0) FROM p8_bank_account WHERE owner_id=1 AND category=0");
    long bobBank =
        scalar(db, "SELECT COALESCE(gold,0) FROM p8_bank_account WHERE owner_id=2 AND category=0");
    long escrowGold =
        scalar(
            db,
            "SELECT COALESCE(SUM(amount),0) FROM trade_escrow_currency WHERE asset='GOLD' AND state='HELD'");
    if (aliceWallet < 0L || bobWallet < 0L || aliceBank < 0L || bobBank < 0L || escrowGold < 0L) {
      stats.negativeGolds++;
    }
    long totalGold = aliceWallet + bobWallet + aliceBank + bobBank + escrowGold;
    if (totalGold != INITIAL_TOTAL_GOLD) {
      stats.conservationErrors++;
    }
    List<Long> uidList = readAllInventoryUidList(db);
    Set<Long> uidSet = new HashSet<>(uidList);
    if (uidList.size() != uidSet.size()) {
      stats.duplicateSerials++;
    }
    long heldItems = scalar(db, "SELECT count(*) FROM trade_escrow_items WHERE state='HELD'");
    if (heldItems != 0L || !uidSet.equals(Set.of(aliceUid, bobUid))) {
      stats.conservationErrors++;
    }
  }

  private static void printSalvoSummary(String label, SalvoStats s) {
    System.out.printf(
        "[L076-AUDIT-%s] rounds=%d cancelRounds=%d confirmRounds=%d "
            + "cancelDiscard=%d confirmDiscard=%d cancelBank=%d confirmBank=%d "
            + "maxRoundMs=%d avgRoundMs=%.2f%n",
        label,
        ROUNDS,
        s.cancelRounds,
        s.confirmRounds,
        s.cancelThenDiscardSwallowHits,
        s.confirmThenDiscardPartnerItemHits,
        s.cancelThenBankReturnedItemHits,
        s.confirmThenBankPartnerItemHits,
        s.maxRoundMs,
        s.totalRoundMs / (double) ROUNDS);
  }

  private static Path resolveRepoRoot() {
    Path cwd = Path.of("").toAbsolutePath().normalize();
    if (Files.isDirectory(cwd.resolve("server-source/src/main/java"))) {
      return cwd;
    }
    Path parent = cwd.getParent();
    if (parent != null && Files.isDirectory(parent.resolve("server-source/src/main/java"))) {
      return parent;
    }
    return cwd;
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
      st.execute(
          "CREATE TABLE inventory_tab_map (tab_value INTEGER PRIMARY KEY, code TEXT, scope TEXT)");
      st.execute(
          "INSERT INTO inventory_tab_map VALUES "
              + "(0,'EQUIPMENT_TAB','ROLE'),(1,'CONSUME_TAB','ROLE'),"
              + "(2,'QUEST_TAB','ROLE'),(3,'MATERIAL_TAB','ROLE'),(4,'AVATAR_TAB','AVATAR')");
      st.execute(
          "CREATE TABLE InventoryExtendLevelInfo ("
              + "src_file TEXT, ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER)");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES ('GeneralInfo_CN.xml', 1, 60, 0)");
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

  private static List<Long> readAllInventoryUidList(Database db) throws Exception {
    List<Long> uids = new ArrayList<>();
    String sql =
        "SELECT id, COALESCE(item_serial,0), COALESCE(item_serial_hi,0) FROM character_inventory";
    try (Connection conn = db.open();
        PreparedStatement stmt = conn.prepareStatement(sql);
        ResultSet rs = stmt.executeQuery()) {
      while (rs.next()) {
        uids.add(TradeModels.canonicalUid(rs.getLong(1), rs.getLong(2), rs.getLong(3)));
      }
    }
    return uids;
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static String queryString(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getString(1) : "";
    }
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
          .forEach(
              p -> {
                try {
                  Files.deleteIfExists(p);
                } catch (Exception failure) {
                  System.err.println("[L076-CLEANUP] failed to delete " + p + ": " + failure.getMessage());
                }
              });
    } catch (Exception failure) {
      System.err.println("[L076-CLEANUP] failed to walk " + dir + ": " + failure.getMessage());
    }
  }
}

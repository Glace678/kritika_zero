// 【模块职责】L077 钱包原子快照与严格扣款实弹并发与回归测试：复现主干缺陷并验证防线胶囊不变量。
// 【上游入口与下游输出】独立 main 入口在临时 SQLite WAL 库运行主干 FeatureDb 与 L077_WalletSnapshotAndDeductGuard 对比断言。
// 【线程模型与不变量】并发读写使用独立连接与同步栅栏；验证防线撕裂读为 0、超 32 位上限不回绕为负、封禁与 TEXT 脏值拒绝且复式账守恒。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 L077_WalletSnapshotAndDeductGuard 或次日接线后运行本测试，禁止修改基线断言掩盖回归。

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.WriteTxn;
import org.jfzr.redteam.guards.L077_WalletSnapshotAndDeductGuard;
import org.jfzr.redteam.guards.L077_WalletSnapshotAndDeductGuard.CashSnapshot;

/**
 * Live concurrency and consistency test suite for L077 wallet snapshot and strict deduction.
 */
public final class L077_WalletConsistencyTest {
  private static int assertions;

  private L077_WalletConsistencyTest() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l077-wallet-consistency-");
    try (Database db = new Database(dir.resolve("wallet.db").toString())) {
      seedAccountTable(db, true);
      FeatureDb featureDb = new FeatureDb(db);
      verifyBaselineAndGuardedTornRead(db, featureDb);
      verifyOverflowWrapAndClamping(db, featureDb);
      verifyNegativeAndDirtySnapshotValidation(db);
      verifyTextDirtyValueBaselineAndGuard(db, featureDb);
      verifyBannedAndEdgeDeductRejections(db);
      verifyTransactionRequirementAndBothTxModes(db);
      verifyConcurrentStrictDeductConservation(db);
    }
    try (Database legacyDb = new Database(dir.resolve("legacy_wallet.db").toString())) {
      seedAccountTable(legacyDb, false);
      verifyLegacyMissingBoundColumnFallback(legacyDb);
    }
    try (Database brokenDb = new Database(dir.resolve("broken_wallet.db").toString())) {
      verifyUnrelatedSqlErrorNotSwallowed(brokenDb);
    }
    System.out.println("PASS: L077_WalletConsistencyTest assertions=" + assertions);
  }

  private static void verifyBaselineAndGuardedTornRead(Database db, FeatureDb featureDb)
      throws Exception {
    long accountId = insertAccount(db, "torn_user", 0, 1000L, 0L);
    AtomicBoolean running = new AtomicBoolean(true);
    CountDownLatch writerStarted = new CountDownLatch(1);
    Thread writer = new Thread(() -> runAtomicBalanceFlipper(db, accountId, running, writerStarted));
    writer.start();
    writerStarted.await();
    try {
      int baselineTorn = countBaselineTornReads(featureDb, accountId, 400);
      int guardedTorn = countGuardedTornReads(db, accountId, 1200);
      System.out.println(
          "INFO: tornReadProbe baselineTorn=" + baselineTorn + "/400 guardedTorn=" + guardedTorn + "/1200");
      check(guardedTorn == 0, "guarded readCashSnapshot must observe 0 torn reads");
    } finally {
      running.set(false);
      writer.join(5000L);
      check(!writer.isAlive(), "flipper thread stopped cleanly");
    }
  }

  private static void runAtomicBalanceFlipper(
      Database db, long accountId, AtomicBoolean running, CountDownLatch started) {
    boolean state = false;
    try (Connection conn = db.open();
        PreparedStatement update =
            conn.prepareStatement(
                "UPDATE account SET cash_point = ?, bound_cash_point = ? WHERE id = ?")) {
      started.countDown();
      while (running.get()) {
        try (WriteTxn txn = new WriteTxn(conn)) {
          update.setLong(1, state ? 1000L : 0L);
          update.setLong(2, state ? 0L : 1000L);
          update.setLong(3, accountId);
          update.executeUpdate();
          txn.commit();
        }
        state = !state;
      }
    } catch (Exception failure) {
      throw new AssertionError("Flipper writer failed", failure);
    }
  }

  private static int countBaselineTornReads(FeatureDb featureDb, long accountId, int samples) {
    int torn = 0;
    for (int i = 0; i < samples; i++) {
      int cash = featureDb.cashPoint(accountId);
      int bound = featureDb.boundCashPoint(accountId);
      if (cash + bound != 1000) {
        torn++;
      }
    }
    return torn;
  }

  private static int countGuardedTornReads(Database db, long accountId, int samples) {
    int torn = 0;
    for (int i = 0; i < samples; i++) {
      CashSnapshot snap = L077_WalletSnapshotAndDeductGuard.readCashSnapshot(db, accountId);
      boolean validPair =
          (snap.cashPoint() == 1000 && snap.boundCashPoint() == 0)
              || (snap.cashPoint() == 0 && snap.boundCashPoint() == 1000);
      if (!validPair) {
        torn++;
      }
    }
    return torn;
  }

  private static void verifyOverflowWrapAndClamping(Database db, FeatureDb featureDb)
      throws SQLException {
    long overflowVal = (long) Integer.MAX_VALUE + 1L;
    long hugeBound = (long) Integer.MAX_VALUE + 500_000L;
    long accountId = insertAccount(db, "overflow_user", 0, overflowVal, hugeBound);

    int baselineWrapped = featureDb.cashPoint(accountId);
    check(baselineWrapped < 0, "baseline cashPoint wraps 2^31 silently to negative");

    CashSnapshot snap = L077_WalletSnapshotAndDeductGuard.readCashSnapshot(db, accountId);
    check(snap.cashPoint() == Integer.MAX_VALUE, "guarded cashPoint clamps to Integer.MAX_VALUE");
    check(snap.boundCashPoint() == Integer.MAX_VALUE, "guarded boundCashPoint clamps to Integer.MAX_VALUE");
    check(snap.rawCashPoint() == overflowVal, "rawCashPoint preserves 64-bit value");
    check(snap.rawBoundCashPoint() == hugeBound, "rawBoundCashPoint preserves 64-bit value");
    check(snap.cashClamped() && snap.boundCashClamped(), "clamped flags accurately set");
  }

  private static void verifyNegativeAndDirtySnapshotValidation(Database db) throws SQLException {
    long negAcc = insertAccount(db, "neg_user", 0, -5L, 0L);
    expectIllegalState(
        () -> L077_WalletSnapshotAndDeductGuard.readCashSnapshot(db, negAcc),
        "negative cash_point must be rejected by readCashSnapshot");

    long textAcc = insertAccount(db, "text_snap_user", 0, 0L, 0L);
    exec(db, "UPDATE account SET cash_point = 'corrupt_text' WHERE id = " + textAcc);
    expectIllegalState(
        () -> L077_WalletSnapshotAndDeductGuard.readCashSnapshot(db, textAcc),
        "non-integer TEXT cash_point must be rejected by readCashSnapshot");
  }

  private static void verifyTextDirtyValueBaselineAndGuard(Database db, FeatureDb featureDb)
      throws Exception {
    long baselineAcc = insertAccount(db, "text_baseline", 0, 0L, 0L);
    exec(db, "UPDATE account SET cash_point = 'dirty_text' WHERE id = " + baselineAcc);
    boolean baselineOk = featureDb.deductCash(baselineAcc, 10);
    check(baselineOk, "baseline deductCash erroneously succeeds on TEXT dirty value");
    long baselineAfter = scalarLong(db, "SELECT cash_point FROM account WHERE id = " + baselineAcc);
    check(baselineAfter == -10L, "baseline deductCash writes -10 negative balance on TEXT value");

    long guardedAcc = insertAccount(db, "text_guarded", 0, 0L, 0L);
    exec(db, "UPDATE account SET cash_point = 'dirty_text' WHERE id = " + guardedAcc);
    long ledgerBefore = countLedgerRows(db);
    boolean guardedOk =
        TradeModels.runImmediate(
            db, conn -> L077_WalletSnapshotAndDeductGuard.deductCashStrict(conn, guardedAcc, 10));
    check(!guardedOk, "guarded deductCashStrict must reject TEXT dirty value");
    String stillText = scalarText(db, "SELECT cash_point FROM account WHERE id = " + guardedAcc);
    check("dirty_text".equals(stillText), "TEXT dirty value remains untouched after rejection");
    check(countLedgerRows(db) == ledgerBefore, "no ledger rows written on TEXT rejection");
  }

  private static void verifyBannedAndEdgeDeductRejections(Database db) throws Exception {
    long bannedAcc = insertAccount(db, "banned_user", 1, 5000L, 0L);
    long ledgerBefore = countLedgerRows(db);
    boolean bannedDeducted =
        TradeModels.runImmediate(
            db, conn -> L077_WalletSnapshotAndDeductGuard.deductCashStrict(conn, bannedAcc, 100));
    check(!bannedDeducted, "banned account must be rejected by deductCashStrict");
    check(
        scalarLong(db, "SELECT cash_point FROM account WHERE id = " + bannedAcc) == 5000L,
        "banned account balance remains unchanged");

    long poorAcc = insertAccount(db, "poor_user", 0, 50L, 0L);
    boolean overDeduct =
        TradeModels.runImmediate(
            db, conn -> L077_WalletSnapshotAndDeductGuard.deductCashStrict(conn, poorAcc, 100));
    check(!overDeduct, "insufficient balance must be rejected");
    boolean zeroDeduct =
        TradeModels.runImmediate(
            db, conn -> L077_WalletSnapshotAndDeductGuard.deductCashStrict(conn, poorAcc, 0));
    check(!zeroDeduct, "zero amount must be rejected");
    boolean negDeduct =
        TradeModels.runImmediate(
            db, conn -> L077_WalletSnapshotAndDeductGuard.deductCashStrict(conn, poorAcc, -10));
    check(!negDeduct, "negative amount must be rejected");
    check(countLedgerRows(db) == ledgerBefore, "no ledger rows written on rejected deductions");
  }

  private static void verifyTransactionRequirementAndBothTxModes(Database db) throws Exception {
    long acc = insertAccount(db, "tx_mode_user", 0, 1000L, 0L);
    try (Connection autoConn = db.open()) {
      expectIllegalState(
          () -> {
            try {
              L077_WalletSnapshotAndDeductGuard.deductCashStrict(autoConn, acc, 100);
            } catch (SQLException ex) {
              throw new AssertionError("Expected IllegalStateException, got SQLException", ex);
            }
          },
          "auto-commit connection must be rejected by deductCashStrict");
    }
    check(
        scalarLong(db, "SELECT cash_point FROM account WHERE id = " + acc) == 1000L,
        "rejected auto-commit call leaves balance untouched");

    try (Connection jdbcTxConn = db.open()) {
      jdbcTxConn.setAutoCommit(false);
      boolean ok = L077_WalletSnapshotAndDeductGuard.deductCashStrict(jdbcTxConn, acc, 250);
      jdbcTxConn.commit();
      check(ok, "setAutoCommit(false) transaction succeeds");
    }
    check(
        scalarLong(db, "SELECT cash_point FROM account WHERE id = " + acc) == 750L,
        "balance updated after JDBC transaction commit");

    boolean wrapperOk = L077_WalletSnapshotAndDeductGuard.deductCashStrictInNewTxn(db, acc, 250);
    check(wrapperOk, "deductCashStrictInNewTxn succeeds");
    check(
        scalarLong(db, "SELECT cash_point FROM account WHERE id = " + acc) == 500L,
        "balance updated after deductCashStrictInNewTxn");
  }

  private static void verifyConcurrentStrictDeductConservation(Database db) throws Exception {
    long acc = insertAccount(db, "race_deduct_user", 0, 500L, 0L);
    long sysBefore = querySystemCashSink(db);
    int threads = 16;
    CyclicBarrier barrier = new CyclicBarrier(threads);
    AtomicInteger wins = new AtomicInteger();
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    List<Future<?>> futures = new ArrayList<>();
    for (int i = 0; i < threads; i++) {
      futures.add(
          pool.submit(
              () -> {
                try {
                  barrier.await();
                  boolean ok =
                      L077_WalletSnapshotAndDeductGuard.deductCashStrictInNewTxn(db, acc, 100);
                  if (ok) {
                    wins.incrementAndGet();
                  }
                } catch (Exception ex) {
                  throw new RuntimeException(ex);
                }
              }));
    }
    for (Future<?> future : futures) {
      future.get();
    }
    pool.shutdown();

    check(wins.get() == 5, "exactly 5 of 16 concurrent 100-cash deductions succeed from 500");
    check(
        scalarLong(db, "SELECT cash_point FROM account WHERE id = " + acc) == 0L,
        "final cash_point is exactly 0");
    long sysDelta = querySystemCashSink(db) - sysBefore;
    check(sysDelta == 500L, "economy_system_account CASH_POINT delta equals 500");
    long journalSum =
        scalarLong(db, "SELECT COALESCE(SUM(delta_amount), 0) FROM economy_double_entry_journal");
    check(journalSum == 0L, "double-entry journal net sum is strictly 0");
  }

  private static void verifyLegacyMissingBoundColumnFallback(Database legacyDb) throws SQLException {
    long acc = insertLegacyAccount(legacyDb, "legacy_user", 777L);
    CashSnapshot snap = L077_WalletSnapshotAndDeductGuard.readCashSnapshot(legacyDb, acc);
    check(snap.cashPoint() == 777, "legacy fallback preserves cash_point");
    check(snap.boundCashPoint() == 0, "legacy fallback returns boundCashPoint=0");
    check(!snap.boundColumnPresent(), "legacy fallback marks boundColumnPresent=false");
  }

  private static void verifyUnrelatedSqlErrorNotSwallowed(Database brokenDb) {
    expectIllegalState(
        () -> L077_WalletSnapshotAndDeductGuard.readCashSnapshot(brokenDb, 1L),
        "missing account table SQL error must not be swallowed");
  }

  private static void seedAccountTable(Database db, boolean withBoundColumn) throws SQLException {
    String boundDef = withBoundColumn ? ", bound_cash_point INTEGER NOT NULL DEFAULT 0" : "";
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS account ("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
            + "login TEXT NOT NULL UNIQUE, "
            + "banned INTEGER NOT NULL DEFAULT 0, "
            + "cash_point INTEGER NOT NULL DEFAULT 0"
            + boundDef
            + ")");
  }

  private static long insertAccount(
      Database db, String login, int banned, long cashPoint, long boundCashPoint)
      throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement stmt =
            conn.prepareStatement(
                "INSERT INTO account(login, banned, cash_point, bound_cash_point) VALUES(?,?,?,?)",
                Statement.RETURN_GENERATED_KEYS)) {
      stmt.setString(1, login);
      stmt.setInt(2, banned);
      stmt.setLong(3, cashPoint);
      stmt.setLong(4, boundCashPoint);
      stmt.executeUpdate();
      try (ResultSet keys = stmt.getGeneratedKeys()) {
        keys.next();
        return keys.getLong(1);
      }
    }
  }

  private static long insertLegacyAccount(Database db, String login, long cashPoint)
      throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement stmt =
            conn.prepareStatement(
                "INSERT INTO account(login, banned, cash_point) VALUES(?,0,?)",
                Statement.RETURN_GENERATED_KEYS)) {
      stmt.setString(1, login);
      stmt.setLong(2, cashPoint);
      stmt.executeUpdate();
      try (ResultSet keys = stmt.getGeneratedKeys()) {
        keys.next();
        return keys.getLong(1);
      }
    }
  }

  private static long countLedgerRows(Database db) throws SQLException {
    if (!tableExists(db, "economy_double_entry_journal")) {
      return 0L;
    }
    return scalarLong(db, "SELECT COUNT(*) FROM economy_double_entry_journal");
  }

  private static long querySystemCashSink(Database db) throws SQLException {
    if (!tableExists(db, "economy_system_account")) {
      return 0L;
    }
    return scalarLong(
        db,
        "SELECT COALESCE(SUM(balance), 0) FROM economy_system_account"
            + " WHERE account = 'system:wallet_deduct' AND asset = 'CASH_POINT'");
  }

  private static boolean tableExists(Database db, String tableName) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement stmt =
            conn.prepareStatement(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      stmt.setString(1, tableName);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static void exec(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      stmt.execute(sql);
    }
  }

  private static long scalarLong(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement();
        ResultSet rows = stmt.executeQuery(sql)) {
      check(rows.next(), "expected scalar long row for: " + sql);
      return rows.getLong(1);
    }
  }

  private static String scalarText(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement();
        ResultSet rows = stmt.executeQuery(sql)) {
      check(rows.next(), "expected scalar text row for: " + sql);
      return rows.getString(1);
    }
  }

  private static void expectIllegalState(Runnable action, String message) {
    try {
      action.run();
    } catch (IllegalStateException expected) {
      assertions++;
      return;
    }
    throw new AssertionError("Expected IllegalStateException: " + message);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
    assertions++;
  }
}

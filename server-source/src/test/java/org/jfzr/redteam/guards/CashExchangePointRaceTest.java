/* 【模块职责】并发靶场回归测试，验证 L078_CashWalletAtomicGuard 的 Probe 7A/7B 守卫不变量与边界约束。
 * 【上游入口与下游输出】创建临时 SQLite 夹具库，32 线程齐射调用 L078_CashWalletAtomicGuard 并校验账户、复式账与返点账本。
 * 【线程模型与不变量】32 线程经 CountDownLatch 齐射，每个写事务使用 BEGIN IMMEDIATE，验证零静默夹零、零负余额与零脱账。
 * 【安全修改指南（供人类与轻量 AI 阅读）】独立运行 main 入口即可复测；禁止连接真实存档库。
 */

package org.jfzr.redteam.guards;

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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.WriteTxn;
import org.jfzr.redteam.guards.L078_CashWalletAtomicGuard.DebitResult;
import org.jfzr.redteam.guards.L078_CashWalletAtomicGuard.DebitStatus;

public final class CashExchangePointRaceTest {
  private static final int CONCURRENCY = 32;

  private CashExchangePointRaceTest() {}

  public static void main(String[] args) throws Exception {
    Path root =
        args.length > 0
            ? Files.createDirectories(Path.of(args[0]))
            : Files.createTempDirectory("cash-exchange-point-race-");
    verifyInputValidation(root.resolve("validation.sqlite"));
    verifyProbe7AOverdraftBarrage(root.resolve("probe7a.sqlite"));
    verifyProbe7BGachaResetBarrage(root.resolve("probe7b.sqlite"));
    verifyIdempotencyAndRebateToggle(root.resolve("idempotency.sqlite"));
    System.out.println(
        "PASS CashExchangePointRaceTest Probe 7A/7B guard assertions, validation, and idempotency");
  }

  private static void verifyInputValidation(Path dbPath) throws Exception {
    try (Database db = openFixtureDb(dbPath, 1L, 100)) {
      try (Connection conn = db.open();
          WriteTxn tx = new WriteTxn(conn)) {
        expectIllegalArg(
            () -> L078_CashWalletAtomicGuard.debitCashAtomicInTx(conn, 1L, 0, "shop", "k0"),
            "cost == 0");
        expectIllegalArg(
            () -> L078_CashWalletAtomicGuard.debitCashAtomicInTx(conn, 1L, -500, "shop", "k1"),
            "cost < 0");
        expectIllegalArg(
            () -> L078_CashWalletAtomicGuard.debitCashAtomicInTx(conn, 0L, 10, "shop", "k2"),
            "accountId <= 0");
        expectIllegalArg(
            () -> L078_CashWalletAtomicGuard.debitCashAtomicInTx(conn, 1L, 10, "   ", "k3"),
            "blank reason");
        expectIllegalArg(
            () -> L078_CashWalletAtomicGuard.debitGachaResetInTx(conn, 1L, 500, " "),
            "blank resetTxId");
        tx.commit();
      }
      require(queryLong(db, "SELECT cash_point FROM account WHERE id = 1") == 100L,
          "validation rejections must not alter balance");
    }
  }

  private static void verifyProbe7AOverdraftBarrage(Path dbPath) throws Exception {
    final long accountId = 7001L;
    final int initialBalance = 100;
    final int debitCost = 500;
    try (Database db = openFixtureDb(dbPath, accountId, initialBalance)) {
      AtomicInteger okCount = new AtomicInteger();
      AtomicInteger failCount = new AtomicInteger();
      runConcurrentBarrage(
          CONCURRENCY,
          idx -> {
            DebitResult result =
                runWriteTx(
                    db,
                    conn ->
                        L078_CashWalletAtomicGuard.debitCashAtomicInTx(
                            conn,
                            accountId,
                            debitCost,
                            "probe7a_overdraft",
                            "probe7a-" + idx));
            if (result.isOk()) {
              okCount.incrementAndGet();
            } else if (result.isInsufficientFunds()) {
              failCount.incrementAndGet();
            } else {
              throw new AssertionError("Unexpected debit status: " + result.status());
            }
          });

      long balanceAfter = queryLong(db, "SELECT cash_point FROM account WHERE id = " + accountId);
      long silentLoss = initialBalance - balanceAfter;
      long journalRows = countAccountDebitJournalRows(db, accountId);
      long journalSum = sumAccountDebitJournal(db, accountId);

      require(okCount.get() == 0, "Probe 7A expected ok == 0, got " + okCount.get());
      require(failCount.get() == CONCURRENCY, "Probe 7A expected fail == 32, got " + failCount.get());
      require(balanceAfter == 100L, "Probe 7A expected balanceAfter == 100, got " + balanceAfter);
      require(silentLoss == 0L, "Probe 7A expected silentLoss == 0, got " + silentLoss);
      require(journalRows == 0L, "Probe 7A expected journalRows == 0, got " + journalRows);
      require(journalSum == 0L, "Probe 7A expected journalSum == 0, got " + journalSum);
      System.out.printf(
          "PASS Probe 7A: ok=%d fail=%d balanceAfter=%d silentLoss=%d journalRows=%d%n",
          okCount.get(), failCount.get(), balanceAfter, silentLoss, journalRows);
    }
  }

  private static void verifyProbe7BGachaResetBarrage(Path dbPath) throws Exception {
    final long accountId = 7002L;
    final int initialBalance = 1000;
    final int resetCost = 500;
    try (Database db = openFixtureDb(dbPath, accountId, initialBalance)) {
      AtomicInteger okCount = new AtomicInteger();
      AtomicInteger failCount = new AtomicInteger();
      runConcurrentBarrage(
          CONCURRENCY,
          idx -> {
            DebitResult result =
                runWriteTx(
                    db,
                    conn ->
                        L078_CashWalletAtomicGuard.debitGachaResetInTx(
                            conn, accountId, resetCost, "probe7b-reset-" + idx));
            if (result.isOk()) {
              require(result.rebatePoints() == 25L, "Expected 5% rebate of 500 == 25");
              okCount.incrementAndGet();
            } else if (result.isInsufficientFunds()) {
              require(result.rebatePoints() == 0L, "Rejected reset must not grant rebate");
              failCount.incrementAndGet();
            } else {
              throw new AssertionError("Unexpected debit status: " + result.status());
            }
          });

      long balanceAfter = queryLong(db, "SELECT cash_point FROM account WHERE id = " + accountId);
      long journalRows = countAccountDebitJournalRows(db, accountId);
      long journalSum = sumAccountDebitJournal(db, accountId);
      long totalDoubleEntryRows = queryLong(db, "SELECT COUNT(*) FROM economy_cash_double_entry_journal");
      long netDoubleEntrySum = queryLong(db, "SELECT COALESCE(SUM(delta_amount), 0) FROM economy_cash_double_entry_journal");
      long rebateRows =
          queryLong(db, "SELECT COUNT(*) FROM p12_cashshop_point_ledger WHERE account_id = " + accountId);
      long rebateSum =
          queryLong(
              db,
              "SELECT COALESCE(SUM(rebate_points), 0) FROM p12_cashshop_point_ledger WHERE account_id = "
                  + accountId);

      require(okCount.get() == 2, "Probe 7B expected ok == 2, got " + okCount.get());
      require(failCount.get() == 30, "Probe 7B expected fail == 30, got " + failCount.get());
      require(balanceAfter == 0L, "Probe 7B expected balanceAfter == 0, got " + balanceAfter);
      require(journalRows == 2L, "Probe 7B expected journalRows == 2, got " + journalRows);
      require(journalSum == -1000L, "Probe 7B expected journalSum == -1000, got " + journalSum);
      require(totalDoubleEntryRows == 4L, "Probe 7B expected 4 balanced double-entry rows");
      require(netDoubleEntrySum == 0L, "Probe 7B double-entry net sum must be 0");
      require(rebateRows == 2L, "Probe 7B expected rebateRows == 2, got " + rebateRows);
      require(rebateSum == 50L, "Probe 7B expected rebateSum == 50, got " + rebateSum);
      System.out.printf(
          "PASS Probe 7B: ok=%d fail=%d balanceAfter=%d journalRows=%d journalSum=%d rebateRows=%d rebateSum=%d%n",
          okCount.get(), failCount.get(), balanceAfter, journalRows, journalSum, rebateRows, rebateSum);
    }
  }

  private static void verifyIdempotencyAndRebateToggle(Path dbPath) throws Exception {
    final long accountId = 7003L;
    try (Database db = openFixtureDb(dbPath, accountId, 1500)) {
      DebitResult first =
          runWriteTx(
              db,
              conn ->
                  L078_CashWalletAtomicGuard.debitGachaResetInTx(
                      conn, accountId, 500, "dup-reset-1", true));
      require(first.status() == DebitStatus.OK && first.balanceAfter() == 1000,
          "first gacha reset should succeed with balance 1000");

      boolean duplicateRejected = false;
      try {
        runWriteTx(
            db,
            conn ->
                L078_CashWalletAtomicGuard.debitGachaResetInTx(
                    conn, accountId, 500, "dup-reset-1", true));
      } catch (BusinessRejectionException expected) {
        duplicateRejected = true;
      }
      require(duplicateRejected, "duplicate resetTxId must be rejected by CashPointJournal");
      require(queryLong(db, "SELECT cash_point FROM account WHERE id = " + accountId) == 1000L,
          "rolled-back duplicate debit must restore balance to 1000");

      DebitResult noRebate =
          runWriteTx(
              db,
              conn ->
                  L078_CashWalletAtomicGuard.debitGachaResetInTx(
                      conn, accountId, 500, "no-rebate-reset-2", false));
      require(noRebate.isOk() && noRebate.rebatePoints() == 0L && noRebate.balanceAfter() == 500,
          "non-rebate reset should debit 500 with 0 rebate");
      require(
          queryLong(db, "SELECT COUNT(*) FROM p12_cashshop_point_ledger WHERE account_id = " + accountId)
              == 1L,
          "non-rebate reset must not insert rebate row");
    }
  }

  private static Database openFixtureDb(Path dbPath, long accountId, int initialCash)
      throws SQLException {
    Database db = new Database(dbPath.toString());
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE account("
              + "id INTEGER PRIMARY KEY,"
              + "login TEXT NOT NULL UNIQUE,"
              + "cash_point INTEGER NOT NULL DEFAULT 0,"
              + "bound_cash_point INTEGER NOT NULL DEFAULT 0)");
      try (PreparedStatement insert =
          conn.prepareStatement("INSERT INTO account(id, login, cash_point) VALUES(?, ?, ?)")) {
        insert.setLong(1, accountId);
        insert.setString(2, "acct_" + accountId);
        insert.setInt(3, initialCash);
        insert.executeUpdate();
      }
    }
    return db;
  }

  @FunctionalInterface
  private interface TxWork<T> {
    T run(Connection conn) throws SQLException;
  }

  @FunctionalInterface
  private interface IndexedAction {
    void run(int index) throws Exception;
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static <T> T runWriteTx(Database db, TxWork<T> work) throws SQLException {
    try (Connection conn = db.open();
        Statement pragma = conn.createStatement()) {
      pragma.execute("PRAGMA busy_timeout=15000");
      try (WriteTxn tx = new WriteTxn(conn)) {
        T result = work.run(conn);
        tx.commit();
        return result;
      }
    }
  }

  private static void runConcurrentBarrage(int threads, IndexedAction action) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CountDownLatch ready = new CountDownLatch(threads);
    CountDownLatch go = new CountDownLatch(1);
    List<Future<?>> futures = new ArrayList<>(threads);
    try {
      for (int i = 0; i < threads; i++) {
        final int idx = i;
        futures.add(
            pool.submit(
                () -> {
                  ready.countDown();
                  go.await();
                  action.run(idx);
                  return null;
                }));
      }
      ready.await();
      go.countDown();
      for (Future<?> future : futures) {
        future.get();
      }
    } finally {
      pool.shutdownNow();
    }
  }

  private static long countAccountDebitJournalRows(Database db, long accountId)
      throws SQLException {
    if (!tableExists(db, "economy_cash_double_entry_journal")) {
      return 0L;
    }
    return queryLong(
        db,
        "SELECT COUNT(*) FROM economy_cash_double_entry_journal"
            + " WHERE source_account = 'account:"
            + accountId
            + "' AND side = -1");
  }

  private static long sumAccountDebitJournal(Database db, long accountId) throws SQLException {
    if (!tableExists(db, "economy_cash_double_entry_journal")) {
      return 0L;
    }
    return queryLong(
        db,
        "SELECT COALESCE(SUM(delta_amount), 0) FROM economy_cash_double_entry_journal"
            + " WHERE source_account = 'account:"
            + accountId
            + "' AND side = -1");
  }

  private static boolean tableExists(Database db, String tableName) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement stmt =
            conn.prepareStatement(
                "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name=?")) {
      stmt.setString(1, tableName);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() && rows.getLong(1) > 0L;
      }
    }
  }

  private static long queryLong(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rows = st.executeQuery(sql)) {
      return rows.next() ? rows.getLong(1) : 0L;
    }
  }

  private static void expectIllegalArg(ThrowingRunnable action, String scenario) throws Exception {
    try {
      action.run();
      throw new AssertionError("Expected IllegalArgumentException for " + scenario);
    } catch (IllegalArgumentException expected) {
      require(
          expected.getMessage() != null && !expected.getMessage().isBlank(),
          "Expected non-blank message for " + scenario);
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}

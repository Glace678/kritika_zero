// 【模块职责】复现 ReproC1/ReproC2 存量回滚僵尸事务缺陷，并验证 L093_TxnRollbackGuard 守卫修复效果。
// 【上游入口与下游输出】独立 main 测试入口；在临时目录创建 SQLite 库与故障注入代理，验证零僵尸残留与零主异常覆盖。
// 【线程模型与不变量】单进程隔离临时 SQLite 库，退出前彻底清理临时目录，不触碰真实存档或存量源码。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 L093_TxnRollbackGuard 后编译并运行本类，要求退出码为 0。

package org.jfzr.loadlab;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Comparator;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.dao.TransactionRollback;
import org.jfzr.feature.WriteTxn;
import org.jfzr.redteam.guards.L093_TxnRollbackGuard;
import org.jfzr.redteam.guards.L093_TxnRollbackGuard.SafeWriteTxn;

/** Automated chaos recovery test suite covering ReproC1 and ReproC2 for Loop L093. */
public final class L093_ChaosMidTxCrashRecoveryTest {
  private static int assertions;

  private L093_ChaosMidTxCrashRecoveryTest() {}

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("l093-chaos-midtx-");
    try {
      reproC1LegacyWriteTxnZombie(workDir.resolve("c1-legacy.db"));
      reproC1GuardTransientBusyRecovery(workDir.resolve("c1-guard-busy.db"));
      reproC1GuardPersistentIoErrPoisonClose(workDir.resolve("c1-guard-ioerr.db"));
      reproC1SafeWriteTxnBusyAndIoErr(workDir.resolve("c1-safe-txn.db"));

      reproC2LegacyTransactionRollbackAutoCommitTrap(workDir.resolve("c2-legacy.db"));
      reproC2GuardRawBeginImmediateExceptionAndError(workDir.resolve("c2-guard-raw.db"));
      reproC2GuardJdbcAutoCommitFalseAndTriggerNoTx(workDir.resolve("c2-guard-jdbc.db"));

      System.out.println(
          "PASS L093_ChaosMidTxCrashRecoveryTest (" + assertions + " assertions)");
    } finally {
      deleteTree(workDir);
    }
  }

  /** ReproC1 (Legacy): WriteTxn clears active in finally even when ROLLBACK throws SQLITE_BUSY. */
  private static void reproC1LegacyWriteTxnZombie(Path dbFile) throws Exception {
    String url = jdbcUrl(dbFile);
    initTable(url);
    AtomicInteger rollbackAttempts = new AtomicInteger(0);
    SQLException busyErr =
        new SQLException("[SQLITE_BUSY] The database file is locked", "HY000", 5);

    try (Connection realConn = DriverManager.getConnection(url)) {
      Connection faultyProxy =
          rollbackFaultProxy(realConn, rollbackAttempts, 1, busyErr);
      SQLException explicitRollbackErr = null;
      try (WriteTxn tx = new WriteTxn(faultyProxy)) {
        exec(faultyProxy, "INSERT INTO items(v) VALUES (101)");
        try {
          tx.rollback();
          fail("legacy WriteTxn.rollback() should throw injected SQLITE_BUSY");
        } catch (SQLException ex) {
          explicitRollbackErr = ex;
        }
      }

      check(explicitRollbackErr == busyErr, "ReproC1 legacy must observe injected SQLITE_BUSY");
      check(
          rollbackAttempts.get() == 1,
          "ReproC1 legacy close() skipped retry because finally unconditionally cleared active");
      check(
          L093_TxnRollbackGuard.isTransactionActive(realConn),
          "ReproC1 legacy must reproduce zombie=true on reused connection");
      checkNestedBeginFails(realConn, "ReproC1 legacy reused connection");
      exec(realConn, "ROLLBACK");
    }
  }

  /** ReproC1 (Guard): transient SQLITE_BUSY on 1st ROLLBACK recovers on retry and reuses cleanly. */
  private static void reproC1GuardTransientBusyRecovery(Path dbFile) throws Exception {
    String url = jdbcUrl(dbFile);
    initTable(url);
    AtomicInteger rollbackAttempts = new AtomicInteger(0);
    SQLException busyErr =
        new SQLException("[SQLITE_BUSY] The database file is locked", "HY000", 5);

    try (Connection realConn = DriverManager.getConnection(url)) {
      Connection faultyProxy = rollbackFaultProxy(realConn, rollbackAttempts, 1, busyErr);
      exec(faultyProxy, "BEGIN IMMEDIATE");
      exec(faultyProxy, "INSERT INTO items(v) VALUES (202)");

      boolean rolledBack =
          L093_TxnRollbackGuard.rollbackOrPoisonClose(faultyProxy, null, 3, 5L);

      check(rolledBack, "ReproC1 guard must succeed after transient SQLITE_BUSY retry");
      check(rollbackAttempts.get() == 2, "ReproC1 guard must retry ROLLBACK once after 1st BUSY");
      check(!realConn.isClosed(), "ReproC1 guard must keep healthy connection open after recovery");
      check(
          !L093_TxnRollbackGuard.isTransactionActive(realConn),
          "ReproC1 guard must leave zero zombie transaction");
      checkFreshBeginImmediateSucceeds(realConn, "ReproC1 guard transient BUSY reuse");
    }
  }

  /** ReproC1 (Guard): persistent SQLITE_IOERR triggers poison-close so zombie cannot be reused. */
  private static void reproC1GuardPersistentIoErrPoisonClose(Path dbFile) throws Exception {
    String url = jdbcUrl(dbFile);
    initTable(url);
    SQLException ioErr =
        new SQLException("[SQLITE_IOERR] disk I/O error", "HY000", 10);

    // Case A: primaryFailure == null (explicit rollback) must poison-close AND rethrow.
    AtomicInteger attemptsA = new AtomicInteger(0);
    try (Connection realConn = DriverManager.getConnection(url)) {
      Connection faultyProxy = rollbackFaultProxy(realConn, attemptsA, Integer.MAX_VALUE, ioErr);
      exec(faultyProxy, "BEGIN IMMEDIATE");
      exec(faultyProxy, "INSERT INTO items(v) VALUES (301)");

      SQLException caught = null;
      try {
        L093_TxnRollbackGuard.rollbackOrPoisonClose(faultyProxy, null, 3, 5L);
        fail("expected SQLException when primaryFailure == null and IOERR persists");
      } catch (SQLException ex) {
        caught = ex;
      }

      check(caught == ioErr, "ReproC1 IOERR with null primary must rethrow rollback failure");
      check(attemptsA.get() == 1, "ReproC1 non-BUSY IOERR must not waste retries");
      check(realConn.isClosed(), "ReproC1 IOERR must poison-close connection (isClosed==true)");
    }

    // Case B: primaryFailure != null must poison-close AND preserve primaryFailure with suppressed.
    AtomicInteger attemptsB = new AtomicInteger(0);
    try (Connection realConn = DriverManager.getConnection(url)) {
      Connection faultyProxy = rollbackFaultProxy(realConn, attemptsB, Integer.MAX_VALUE, ioErr);
      exec(faultyProxy, "BEGIN IMMEDIATE");
      exec(faultyProxy, "INSERT INTO items(v) VALUES (302)");

      RuntimeException primary = new IllegalStateException("business write failed");
      boolean rolledBack =
          L093_TxnRollbackGuard.rollbackOrPoisonClose(faultyProxy, primary, 3, 5L);

      check(!rolledBack, "ReproC1 IOERR with primaryFailure must report poison-closed (false)");
      check(realConn.isClosed(), "ReproC1 IOERR with primaryFailure must poison-close connection");
      check(
          hasSuppressed(primary, ioErr),
          "ReproC1 IOERR must attach rollback failure as suppressed on primaryFailure");
    }
  }

  /** ReproC1 (SafeWriteTxn): verifies retry recovery and poison-close lifecycle on SafeWriteTxn. */
  private static void reproC1SafeWriteTxnBusyAndIoErr(Path dbFile) throws Exception {
    String url = jdbcUrl(dbFile);
    initTable(url);
    SQLException busyErr =
        new SQLException("[SQLITE_BUSY] The database file is locked", "HY000", 5);
    SQLException ioErr =
        new SQLException("[SQLITE_IOERR] disk I/O error", "HY000", 10);

    // Transient BUSY recovered via SafeWriteTxn.close()
    AtomicInteger busyAttempts = new AtomicInteger(0);
    try (Connection realConn = DriverManager.getConnection(url)) {
      Connection proxy = rollbackFaultProxy(realConn, busyAttempts, 1, busyErr);
      SafeWriteTxn txnRef;
      try (SafeWriteTxn tx = new SafeWriteTxn(proxy, 3, 5L)) {
        txnRef = tx;
        exec(proxy, "INSERT INTO items(v) VALUES (401)");
      }
      check(!txnRef.isActive(), "SafeWriteTxn clears active after successful retried ROLLBACK");
      check(!txnRef.isPoisoned(), "SafeWriteTxn is not poisoned when retry succeeds");
      check(busyAttempts.get() == 2, "SafeWriteTxn retried ROLLBACK after transient BUSY");
      checkFreshBeginImmediateSucceeds(realConn, "SafeWriteTxn recovered connection");
    }

    // Persistent IOERR poison-closes via SafeWriteTxn.rollback() and keeps active != false
    AtomicInteger ioAttempts = new AtomicInteger(0);
    try (Connection realConn = DriverManager.getConnection(url)) {
      Connection proxy = rollbackFaultProxy(realConn, ioAttempts, Integer.MAX_VALUE, ioErr);
      SafeWriteTxn txnRef = null;
      SQLException caught = null;
      try (SafeWriteTxn tx = new SafeWriteTxn(proxy, 3, 5L)) {
        txnRef = tx;
        exec(proxy, "INSERT INTO items(v) VALUES (402)");
        try {
          tx.rollback();
          fail("SafeWriteTxn.rollback() must rethrow persistent IOERR");
        } catch (SQLException ex) {
          caught = ex;
        }
      }
      check(caught == ioErr, "SafeWriteTxn.rollback() propagated IOERR");
      check(txnRef.isActive(), "SafeWriteTxn must NOT clear active when ROLLBACK failed");
      check(txnRef.isPoisoned(), "SafeWriteTxn must mark poisoned when ROLLBACK failed");
      check(realConn.isClosed(), "SafeWriteTxn must poison-close connection on persistent IOERR");
    }
  }

  /** ReproC2 (Legacy): TransactionRollback.connection fails with auto-commit mode and leaks tx. */
  private static void reproC2LegacyTransactionRollbackAutoCommitTrap(Path dbFile)
      throws Exception {
    String url = jdbcUrl(dbFile);
    initTable(url);
    try (Connection conn = DriverManager.getConnection(url)) {
      check(conn.getAutoCommit(), "SQLite connection starts with autoCommit=true");
      exec(conn, "BEGIN IMMEDIATE");
      exec(conn, "INSERT INTO items(v) VALUES (501)");

      SQLException primary = new SQLException("simulated mid-tx failure");
      TransactionRollback.connection(conn, primary);

      check(
          hasSuppressedMessage(primary, "auto-commit mode"),
          "ReproC2 legacy must reproduce suppressed 'database in auto-commit mode'");
      check(
          L093_TxnRollbackGuard.isTransactionActive(conn),
          "ReproC2 legacy must reproduce txStillOpen=true on raw BEGIN IMMEDIATE");
      checkNestedBeginFails(conn, "ReproC2 legacy leaked transaction");
      exec(conn, "ROLLBACK");
    }
  }

  /** ReproC2 (Guard): native BEGIN IMMEDIATE (autoCommit=true) rolls back for Exception & Error. */
  private static void reproC2GuardRawBeginImmediateExceptionAndError(Path dbFile)
      throws Exception {
    String url = jdbcUrl(dbFile);
    initTable(url);
    try (Connection conn = DriverManager.getConnection(url)) {
      // Subcase 1: SQLException
      exec(conn, "BEGIN IMMEDIATE");
      exec(conn, "INSERT INTO items(v) VALUES (601)");
      SQLException sqlPrimary = new SQLException("primary sql failure");
      boolean okSql = L093_TxnRollbackGuard.rollbackQuietly(conn, sqlPrimary);

      check(okSql, "ReproC2 guard must roll back raw BEGIN IMMEDIATE on Exception");
      check(
          sqlPrimary.getSuppressed().length == 0,
          "ReproC2 guard must not attach auto-commit error on Exception");
      check(
          !L093_TxnRollbackGuard.isTransactionActive(conn),
          "ReproC2 guard must leave no active transaction after Exception rollback");
      checkFreshBeginImmediateSucceeds(conn, "ReproC2 guard post-Exception BEGIN IMMEDIATE");

      // Subcase 2: AssertionError (Throwable / Error coverage)
      exec(conn, "BEGIN IMMEDIATE");
      exec(conn, "INSERT INTO items(v) VALUES (602)");
      AssertionError errorPrimary = new AssertionError("invariant violation");
      boolean okErr = L093_TxnRollbackGuard.rollbackOrPoisonClose(conn, errorPrimary, 3, 5L);

      check(okErr, "ReproC2 guard must roll back raw BEGIN IMMEDIATE on AssertionError");
      check(
          errorPrimary.getSuppressed().length == 0,
          "ReproC2 guard must not attach auto-commit error on AssertionError");
      check(
          !L093_TxnRollbackGuard.isTransactionActive(conn),
          "ReproC2 guard must leave no active transaction after AssertionError rollback");
      checkFreshBeginImmediateSucceeds(conn, "ReproC2 guard post-Error BEGIN IMMEDIATE");
    }
  }

  /** Verifies JDBC autoCommit=false rollback and trigger RAISE(ROLLBACK) no-active-tx handling. */
  private static void reproC2GuardJdbcAutoCommitFalseAndTriggerNoTx(Path dbFile) throws Exception {
    String url = jdbcUrl(dbFile);
    initTable(url);
    try (Connection conn = DriverManager.getConnection(url)) {
      conn.setAutoCommit(false);
      exec(conn, "INSERT INTO items(v) VALUES (701)");
      SQLException primary = new SQLException("jdbc tx failure");
      boolean ok = L093_TxnRollbackGuard.rollbackOrPoisonClose(conn, primary, 3, 5L);
      check(ok, "Guard must succeed via JDBC conn.rollback() when autoCommit=false");
      check(primary.getSuppressed().length == 0, "JDBC rollback should leave 0 suppressed errors");
      check(!conn.isClosed(), "JDBC rollback should keep connection open");
    }

    // Trigger RAISE(ROLLBACK) leaves no active transaction: must NOT poison-close connection.
    try (Connection conn = DriverManager.getConnection(url)) {
      exec(
          conn,
          "CREATE TRIGGER tr_rb BEFORE INSERT ON items "
              + "WHEN NEW.v = 999 BEGIN SELECT RAISE(ROLLBACK, 'auto rb'); END");
      exec(conn, "BEGIN IMMEDIATE");
      SQLException triggerErr = null;
      try {
        exec(conn, "INSERT INTO items(v) VALUES (999)");
        fail("expected trigger RAISE(ROLLBACK)");
      } catch (SQLException ex) {
        triggerErr = ex;
      }
      boolean ok = L093_TxnRollbackGuard.rollbackOrPoisonClose(conn, triggerErr, 3, 5L);
      check(ok, "No-active-transaction after trigger RAISE(ROLLBACK) should not poison-close");
      check(!conn.isClosed(), "Connection remains reusable after trigger auto-rollback");
      check(
          hasSuppressedMessage(triggerErr, "no transaction is active"),
          "Trigger rollback error should be preserved as suppressed on triggerErr");
      checkFreshBeginImmediateSucceeds(conn, "Post-trigger reused connection");
    }
  }

  private static Connection rollbackFaultProxy(
      Connection delegate,
      AtomicInteger rollbackAttempts,
      int failFirstN,
      SQLException fault) {
    return (Connection)
        Proxy.newProxyInstance(
            Connection.class.getClassLoader(),
            new Class<?>[] {Connection.class},
            (proxy, method, args) -> {
              if ("createStatement".equals(method.getName())) {
                Statement realStmt = (Statement) invoke(delegate, method, args);
                return wrapStatement(realStmt, rollbackAttempts, failFirstN, fault);
              }
              return invoke(delegate, method, args);
            });
  }

  private static Statement wrapStatement(
      Statement delegate,
      AtomicInteger rollbackAttempts,
      int failFirstN,
      SQLException fault) {
    return (Statement)
        Proxy.newProxyInstance(
            Statement.class.getClassLoader(),
            new Class<?>[] {Statement.class},
            (proxy, method, args) -> {
              if ("execute".equals(method.getName())
                  && args != null
                  && args.length >= 1
                  && args[0] instanceof String sql
                  && "ROLLBACK".equalsIgnoreCase(sql.trim())) {
                if (rollbackAttempts.incrementAndGet() <= failFirstN) {
                  throw fault;
                }
              }
              return invoke(delegate, method, args);
            });
  }

  private static Object invoke(Object target, java.lang.reflect.Method method, Object[] args)
      throws Throwable {
    try {
      return method.invoke(target, args);
    } catch (InvocationTargetException ex) {
      throw ex.getTargetException();
    }
  }

  private static void checkNestedBeginFails(Connection conn, String label) {
    try {
      exec(conn, "BEGIN IMMEDIATE");
      fail(label + ": expected nested BEGIN IMMEDIATE to fail on active transaction");
    } catch (SQLException ex) {
      String msg = ex.getMessage() == null ? "" : ex.getMessage().toLowerCase(Locale.ROOT);
      check(
          msg.contains("cannot start a transaction within a transaction"),
          label + ": expected nested transaction error, got: " + ex.getMessage());
    }
  }

  private static void checkFreshBeginImmediateSucceeds(Connection conn, String label)
      throws SQLException {
    exec(conn, "BEGIN IMMEDIATE");
    exec(conn, "ROLLBACK");
    check(
        !L093_TxnRollbackGuard.isTransactionActive(conn),
        label + ": fresh BEGIN IMMEDIATE + ROLLBACK must succeed");
  }

  private static boolean hasSuppressed(Throwable primary, Throwable expected) {
    for (Throwable s : primary.getSuppressed()) {
      if (s == expected) {
        return true;
      }
    }
    return false;
  }

  private static boolean hasSuppressedMessage(Throwable primary, String needle) {
    String lowerNeedle = needle.toLowerCase(Locale.ROOT);
    for (Throwable s : primary.getSuppressed()) {
      String msg = s.getMessage();
      if (msg != null && msg.toLowerCase(Locale.ROOT).contains(lowerNeedle)) {
        return true;
      }
    }
    return false;
  }

  private static void initTable(String url) throws SQLException {
    try (Connection conn = DriverManager.getConnection(url)) {
      exec(conn, "CREATE TABLE items(v INTEGER)");
    }
  }

  private static void exec(Connection conn, String sql) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static String jdbcUrl(Path dbFile) {
    return "jdbc:sqlite:" + dbFile.toAbsolutePath();
  }

  private static void check(boolean condition, String message) {
    assertions++;
    if (!condition) {
      throw new AssertionError("ASSERTION FAILED: " + message);
    }
  }

  private static void fail(String message) {
    throw new AssertionError("FAIL: " + message);
  }

  private static void deleteTree(Path root) {
    try (var walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder())
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (Exception ignored) {
                  // Best-effort temp cleanup at test exit.
                }
              });
    } catch (Exception ignored) {
      // Best-effort temp cleanup at test exit.
    }
  }
}

/* 【模块职责】验证 L099_SqliteRetryTxGuard 的锁争用有界重试、非锁异常快失败、Schema 缓存与 2000 笔账本持锁耗时优势。
 * 【上游入口与下游输出】独立 main 入口在临时 SQLite 库上运行；输出结构化实测指标，失败时抛异常非零退出。
 * 【线程模型与不变量】所有测试数据库均位于独立临时目录并在 finally 彻底清理；不触碰任何生产存档或存量代码。
 * 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后以 javac+java 直接执行本类 main 验证全部断言。
 */

package org.jfzr.loadlab;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.WriteTxn;
import org.jfzr.redteam.guards.L099_SqliteRetryTxGuard;
import org.jfzr.redteam.guards.L099_SqliteRetryTxGuard.RetryPolicy;

public final class L099_SqliteRetryTxGuardTest {
  private static final int BENCH_TX_COUNT = 2000;
  private static final String DOUBLE_ENTRY_SQL =
      "INSERT INTO economy_double_entry_journal "
          + "(tx_id,timestamp_ms,source_account,sink_account,asset_type,item_uid,"
          + "delta_amount,reason_opcode,balance_after,pair_no,side) "
          + "VALUES (?1,?2,?3,?4,?5,?6,-?7,?8,?9,?10,-1),"
          + "(?1,?2,?3,?4,?5,?6, ?7,?8,?11,?10,1)";

  private L099_SqliteRetryTxGuardTest() {}

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("l099-sqlite-retry-guard-");
    try {
      verifyBusyContentionZeroDrops(workDir);
      verifyConcurrentBurstZeroDrops(workDir);
      verifyFailFastOnNonLockErrors(workDir);
      verifySchemaOnceAndIdempotentSemantics(workDir);
      testSchemaCacheNotVisibleBeforeCommit(workDir);
      testExternalWriteTxnRollbackDoesNotPoisonCache(workDir);
      long[] bench = verify2000LedgerWriteLatency(workDir);
      double improvementPct = (bench[0] - bench[1]) * 100.0 / Math.max(1L, bench[0]);
      System.out.printf(
          "PASS L099_SqliteRetryTxGuardTest | busyDrops=0 | baseline2000Ms=%d | "
              + "guard2000Ms=%d | reductionPct=%.2f%%%n",
          bench[0], bench[1], improvementPct);
    } finally {
      deleteRecursively(workDir);
    }
  }

  private static void verifyBusyContentionZeroDrops(Path workDir) throws Exception {
    Path dbFile = workDir.resolve("busy-contention.db");
    try (Database db = new Database(dbFile.toString())) {
      initProbeTable(db);
      verifyBaselineWriteTxnFailsOnBusy(db);
      verifyGuardRetriesAndCommits(db);
    }
  }

  private static void verifyBaselineWriteTxnFailsOnBusy(Database db) throws Exception {
    CountDownLatch lockAcquired = new CountDownLatch(1);
    CountDownLatch releaseLock = new CountDownLatch(1);
    Thread holder = startExternalLockHolder(db, lockAcquired, releaseLock, 300L);
    try {
      check(lockAcquired.await(5, TimeUnit.SECONDS), "外部写锁未按预期获取");
      boolean baselineFailedWithBusy = false;
      try (Connection conn = db.open();
          Statement pragma = conn.createStatement()) {
        pragma.execute("PRAGMA busy_timeout=40");
        try (WriteTxn tx = new WriteTxn(conn)) {
          insertProbeRow(conn, "baseline-should-fail");
          tx.commit();
        }
      } catch (SQLException ex) {
        baselineFailedWithBusy = L099_SqliteRetryTxGuard.isBusyOrLocked(ex);
      }
      check(baselineFailedWithBusy, "对照原版 WriteTxn 在超过 busy_timeout 时应触发 SQLITE_BUSY");
    } finally {
      releaseLock.countDown();
      holder.join(5_000L);
    }
  }

  private static void verifyGuardRetriesAndCommits(Database db) throws Exception {
    CountDownLatch lockAcquired = new CountDownLatch(1);
    CountDownLatch releaseLock = new CountDownLatch(1);
    Thread holder = startExternalLockHolder(db, lockAcquired, releaseLock, 200L);
    try {
      check(lockAcquired.await(5, TimeUnit.SECONDS), "外部写锁未按预期获取");
      RetryPolicy policy = RetryPolicy.bounded(12, 20L, 120L, 8_000L)
          .withPerAttemptBusyTimeoutMs(40);
      AtomicInteger attempts = new AtomicInteger();
      String committed = L099_SqliteRetryTxGuard.runWriteWithRetry(
          db,
          conn -> {
            attempts.incrementAndGet();
            insertProbeRow(conn, "guard-recovered");
            return "ok";
          },
          policy);
      check("ok".equals(committed), "防线胶囊应在锁释放后成功提交");
      check(attempts.get() >= 1, "防线胶囊应执行至少一次业务回调");
      check(queryLong(db, "SELECT COUNT(*) FROM probe_orders WHERE order_key='guard-recovered'") == 1L,
          "防线胶囊提交记录必须持久化且丢单为 0");
    } finally {
      releaseLock.countDown();
      holder.join(5_000L);
    }
  }

  private static void verifyConcurrentBurstZeroDrops(Path workDir) throws Exception {
    Path dbFile = workDir.resolve("concurrent-burst.db");
    int workers = 16;
    int perWorker = 10;
    try (Database db = new Database(dbFile.toString())) {
      initProbeTable(db);
      ExecutorService pool = Executors.newFixedThreadPool(workers);
      try {
        List<Callable<Integer>> tasks = buildConcurrentTasks(db, workers, perWorker);
        List<Future<Integer>> futures = pool.invokeAll(tasks);
        int okCount = 0;
        for (Future<Integer> future : futures) {
          okCount += future.get(30, TimeUnit.SECONDS);
        }
        long total = workers * (long) perWorker;
        check(okCount == total, "并发写入返回成功数应等于总订单数");
        check(queryLong(db, "SELECT COUNT(*) FROM probe_orders") == total,
            "并发锁争用下防线胶囊最终落盘应严格 0 丢单");
      } finally {
        pool.shutdownNow();
      }
    }
  }

  private static List<Callable<Integer>> buildConcurrentTasks(
      Database db, int workers, int perWorker) {
    RetryPolicy policy = RetryPolicy.bounded(16, 5L, 80L, 10_000L)
        .withPerAttemptBusyTimeoutMs(25);
    List<Callable<Integer>> tasks = new ArrayList<>(workers);
    for (int w = 0; w < workers; w++) {
      int workerId = w;
      tasks.add(() -> runWorkerOrders(db, workerId, perWorker, policy));
    }
    return tasks;
  }

  private static int runWorkerOrders(
      Database db, int workerId, int perWorker, RetryPolicy policy) throws SQLException {
    int written = 0;
    for (int i = 0; i < perWorker; i++) {
      String key = "burst-" + workerId + "-" + i;
      L099_SqliteRetryTxGuard.runWriteWithRetry(
          db,
          conn -> {
            insertProbeRow(conn, key);
            return Boolean.TRUE;
          },
          policy);
      written++;
    }
    return written;
  }

  private static void verifyFailFastOnNonLockErrors(Path workDir) throws Exception {
    Path dbFile = workDir.resolve("fail-fast.db");
    try (Database db = new Database(dbFile.toString())) {
      initProbeTable(db);
      L099_SqliteRetryTxGuard.runWriteWithRetry(
          db,
          conn -> {
            insertProbeRow(conn, "existing-key");
            return null;
          });
      verifyBusinessRejectionNoRetry(db);
      verifyConstraintViolationNoRetry(db);
    }
  }

  private static void verifyBusinessRejectionNoRetry(Database db) throws SQLException {
    AtomicInteger attempts = new AtomicInteger();
    boolean rejected = false;
    try {
      L099_SqliteRetryTxGuard.runWriteWithRetry(
          db,
          conn -> {
            attempts.incrementAndGet();
            throw new BusinessRejectionException("Insufficient balance");
          });
    } catch (BusinessRejectionException ex) {
      rejected = "Insufficient balance".equals(ex.getMessage());
      check(!L099_SqliteRetryTxGuard.isBusyOrLocked(ex), "BusinessRejectionException 不得判定为锁异常");
    }
    check(rejected, "BusinessRejectionException 应原样透传");
    check(attempts.get() == 1, "BusinessRejectionException 不得触发重试，实际次数=" + attempts.get());
  }

  private static void verifyConstraintViolationNoRetry(Database db) {
    AtomicInteger attempts = new AtomicInteger();
    boolean failedConstraint = false;
    try {
      L099_SqliteRetryTxGuard.runWriteWithRetry(
          db,
          conn -> {
            attempts.incrementAndGet();
            insertProbeRow(conn, "existing-key");
            return null;
          });
    } catch (SQLException ex) {
      failedConstraint = L099_SqliteRetryTxGuard.isConstraintViolation(ex)
          && !L099_SqliteRetryTxGuard.isBusyOrLocked(ex);
    }
    check(failedConstraint, "UNIQUE 冲突必须被分类为 SQLITE_CONSTRAINT 而非锁争用");
    check(attempts.get() == 1, "SQLITE_CONSTRAINT 不得触发重试，实际次数=" + attempts.get());
  }

  private static void verifySchemaOnceAndIdempotentSemantics(Path workDir) throws Exception {
    Path dbFile = workDir.resolve("ledger-semantics.db");
    try (Database db = new Database(dbFile.toString())) {
      L099_SqliteRetryTxGuard.invalidateLedgerSchemaCache(db);
      verifyFirstInstallRollbackInvalidatesCache(db);
      verifyIdempotentDuplicateAndDoubleEntry(db);
      verifyUnbalancedDoubleEntryRejected(db);
    }
  }

  private static void verifyFirstInstallRollbackInvalidatesCache(Database db) throws SQLException {
    boolean rolledBack = false;
    try {
      L099_SqliteRetryTxGuard.runWriteWithRetry(
          db,
          conn -> {
            L099_SqliteRetryTxGuard.ensureLedgerSchemaOnce(db, conn);
            throw new BusinessRejectionException("Abort first install");
          });
    } catch (BusinessRejectionException ex) {
      rolledBack = true;
    }
    check(rolledBack, "首次安装回滚用例应按预期抛出业务拒单");
    check(!L099_SqliteRetryTxGuard.isLedgerSchemaCached(db),
        "首次 DDL 所在事务回滚后必须撤销 Schema 缓存，防止悬挂空表");
  }

  private static void verifyIdempotentDuplicateAndDoubleEntry(Database db) throws SQLException {
    long firstTx = L099_SqliteRetryTxGuard.runWriteWithRetry(
        db,
        conn -> {
          L099_SqliteRetryTxGuard.ensureLedgerSchemaOnce(db, conn);
          long now = System.currentTimeMillis();
          long txId = L099_SqliteRetryTxGuard.insertLedgerTxIdempotent(conn, now, 0x1001, "req-dup-1");
          insertBalancedPair(conn, txId, now, 0x1001, 100L, 900L, 1100L);
          return txId;
        });
    check(firstTx > 0L, "首笔幂等账本插入应返回有效 tx_id");
    check(L099_SqliteRetryTxGuard.isLedgerSchemaCached(db), "提交后 Schema 缓存应生效");

    boolean duplicateRejected = false;
    try {
      L099_SqliteRetryTxGuard.runWriteWithRetry(
          db,
          conn -> {
            L099_SqliteRetryTxGuard.ensureLedgerSchemaOnce(db, conn);
            return L099_SqliteRetryTxGuard.insertLedgerTxIdempotent(
                conn, System.currentTimeMillis(), 0x1001, "req-dup-1");
          });
    } catch (BusinessRejectionException ex) {
      duplicateRejected = "Duplicate settlement".equals(ex.getMessage());
    }
    check(duplicateRejected, "重复 request_key 必须严格抛出 BusinessRejectionException(\"Duplicate settlement\")");

    long nullKeyTx1 = insertNullKeyLedgerTx(db);
    long nullKeyTx2 = insertNullKeyLedgerTx(db);
    check(nullKeyTx2 > nullKeyTx1, "null request_key 应允许连续写入多笔账本流水");
  }

  private static long insertNullKeyLedgerTx(Database db) throws SQLException {
    return L099_SqliteRetryTxGuard.runWriteWithRetry(
        db,
        conn -> {
          L099_SqliteRetryTxGuard.ensureLedgerSchemaOnce(db, conn);
          long now = System.currentTimeMillis();
          long txId = L099_SqliteRetryTxGuard.insertLedgerTxIdempotent(conn, now, 0x1002, null);
          insertBalancedPair(conn, txId, now, 0x1002, 10L, 890L, 1110L);
          return txId;
        });
  }

  private static void verifyUnbalancedDoubleEntryRejected(Database db) {
    boolean constraintFailed = false;
    try {
      L099_SqliteRetryTxGuard.runWriteWithRetry(
          db,
          conn -> {
            L099_SqliteRetryTxGuard.ensureLedgerSchemaOnce(db, conn);
            long now = System.currentTimeMillis();
            long txId = L099_SqliteRetryTxGuard.insertLedgerTxIdempotent(conn, now, 0x1003, "req-unbal");
            String singleSideSql =
                "INSERT INTO economy_double_entry_journal "
                    + "(tx_id,timestamp_ms,source_account,sink_account,asset_type,item_uid,"
                    + "delta_amount,reason_opcode,balance_after,pair_no,side) "
                    + "VALUES (?,?,?,?,?,?,?,?,?,?,?)";
            try (PreparedStatement ps = conn.prepareStatement(singleSideSql)) {
              ps.setLong(1, txId);
              ps.setLong(2, now);
              ps.setString(3, "character:1");
              ps.setString(4, "character:2");
              ps.setString(5, "GOLD");
              ps.setLong(6, 0L);
              ps.setLong(7, -50L);
              ps.setInt(8, 0x1003);
              ps.setLong(9, 850L);
              ps.setInt(10, 1);
              ps.setInt(11, -1);
              ps.executeUpdate();
            }
            return txId;
          });
    } catch (SQLException ex) {
      constraintFailed = L099_SqliteRetryTxGuard.isConstraintViolation(ex);
    }
    check(constraintFailed, "单边不平衡分录必须在提交时被双录外键约束拒绝");
  }

  private static void testSchemaCacheNotVisibleBeforeCommit(Path workDir) throws Exception {
    Path dbFile = workDir.resolve("schema-before-commit.db");
    try (Database db = new Database(dbFile.toString())) {
      L099_SqliteRetryTxGuard.invalidateLedgerSchemaCache(db);
      CountDownLatch ddlInstalled = new CountDownLatch(1);
      CountDownLatch allowCommit = new CountDownLatch(1);
      ExecutorService pool = Executors.newFixedThreadPool(2);
      try {
        Future<Long> firstFuture = pool.submit(
            () -> runDeferredCommitInstallTx(db, ddlInstalled, allowCommit));
        check(ddlInstalled.await(5, TimeUnit.SECONDS), "线程 1 未按预期完成建表并挂起提交");
        check(!L099_SqliteRetryTxGuard.isLedgerSchemaCached(db),
            "事务尚未 COMMIT 前不得提前将路径写入 INSTALLED_LEDGER_DBS");

        Future<Long> secondFuture = pool.submit(() -> runConcurrentLedgerInsertTx(db));
        Thread.sleep(60L);
        check(!L099_SqliteRetryTxGuard.isLedgerSchemaCached(db),
            "线程 1 提交前并发线程不应命中假阳性缓存");

        allowCommit.countDown();
        long tx1 = firstFuture.get(10, TimeUnit.SECONDS);
        long tx2 = secondFuture.get(10, TimeUnit.SECONDS);
        check(tx1 > 0L && tx2 > 0L, "并发建表与写入的两笔事务均应成功提交");
        check(L099_SqliteRetryTxGuard.isLedgerSchemaCached(db),
            "线程 1 COMMIT 后应晋升 INSTALLED_LEDGER_DBS 缓存");
        check(queryLong(db, "SELECT COUNT(*) FROM economy_ledger_tx") == 2L,
            "两笔并发账本流水应全部持久化");
      } finally {
        allowCommit.countDown();
        pool.shutdownNow();
      }
    }
  }

  private static long runDeferredCommitInstallTx(
      Database db, CountDownLatch ddlInstalled, CountDownLatch allowCommit) throws SQLException {
    return L099_SqliteRetryTxGuard.runWriteWithRetry(
        db,
        conn -> {
          L099_SqliteRetryTxGuard.ensureLedgerSchemaOnce(db, conn);
          ddlInstalled.countDown();
          awaitLatchOrThrow(allowCommit, "等待放行提交时被中断");
          long now = System.currentTimeMillis();
          long txId = L099_SqliteRetryTxGuard.insertLedgerTxIdempotent(conn, now, 0x1011, "req-c1");
          insertBalancedPair(conn, txId, now, 0x1011, 50L, 950L, 1050L);
          return txId;
        });
  }

  private static long runConcurrentLedgerInsertTx(Database db) throws SQLException {
    RetryPolicy policy = RetryPolicy.bounded(16, 10L, 80L, 8_000L).withPerAttemptBusyTimeoutMs(40);
    return L099_SqliteRetryTxGuard.runWriteWithRetry(
        db,
        conn -> {
          L099_SqliteRetryTxGuard.ensureLedgerSchemaOnce(db, conn);
          long now = System.currentTimeMillis();
          long txId = L099_SqliteRetryTxGuard.insertLedgerTxIdempotent(conn, now, 0x1012, "req-c2");
          insertBalancedPair(conn, txId, now, 0x1012, 30L, 920L, 1080L);
          return txId;
        },
        policy);
  }

  private static void testExternalWriteTxnRollbackDoesNotPoisonCache(Path workDir)
      throws Exception {
    Path dbFile = workDir.resolve("external-rollback.db");
    try (Database db = new Database(dbFile.toString())) {
      L099_SqliteRetryTxGuard.invalidateLedgerSchemaCache(db);
      verifyExternalWriteTxnRollbackLeavesCacheUncached(db);
      verifyJdbcManualTxnRollbackLeavesCacheUncached(db);
      verifySubsequentManagedWriteRecoversAndCaches(db);
    }
    verifyPrewarmAndAutoCommitCachePromotion(workDir);
  }

  private static void verifyExternalWriteTxnRollbackLeavesCacheUncached(Database db)
      throws SQLException {
    try (Connection conn = db.open();
        WriteTxn tx = new WriteTxn(conn)) {
      L099_SqliteRetryTxGuard.ensureLedgerSchemaOnce(db, conn);
      check(!L099_SqliteRetryTxGuard.isLedgerSchemaCached(db),
          "外部 WriteTxn 未提交时不得写入全局 Schema 缓存");
      tx.rollback();
    }
    check(!L099_SqliteRetryTxGuard.isLedgerSchemaCached(db),
        "外部 WriteTxn 回滚后全局 Schema 缓存必须保持未命中");
  }

  private static void verifyJdbcManualTxnRollbackLeavesCacheUncached(Database db)
      throws SQLException {
    try (Connection conn = db.open()) {
      conn.setAutoCommit(false);
      L099_SqliteRetryTxGuard.ensureLedgerSchemaOnce(db, conn);
      check(!L099_SqliteRetryTxGuard.isLedgerSchemaCached(db),
          "JDBC setAutoCommit(false) 外部事务未提交时不得写入缓存");
      conn.rollback();
    }
    check(!L099_SqliteRetryTxGuard.isLedgerSchemaCached(db),
        "JDBC setAutoCommit(false) 回滚后全局 Schema 缓存必须保持未命中");
  }

  private static void verifySubsequentManagedWriteRecoversAndCaches(Database db)
      throws SQLException {
    AtomicInteger attempts = new AtomicInteger();
    long txId = L099_SqliteRetryTxGuard.runWriteWithRetry(
        db,
        conn -> {
          attempts.incrementAndGet();
          L099_SqliteRetryTxGuard.ensureLedgerSchemaOnce(db, conn);
          long now = System.currentTimeMillis();
          long id = L099_SqliteRetryTxGuard.insertLedgerTxIdempotent(conn, now, 0x1013, "req-ext-1");
          insertBalancedPair(conn, id, now, 0x1013, 25L, 975L, 1025L);
          return id;
        });
    check(txId > 0L, "外部事务回滚后的后续 runWriteWithRetry 应成功落盘");
    check(attempts.get() == 1, "后续首次托管写入应一次成功，实际尝试次数=" + attempts.get());
    check(L099_SqliteRetryTxGuard.isLedgerSchemaCached(db),
        "后续托管事务提交后应晋升全局 Schema 缓存");
    check(queryLong(db, "SELECT COUNT(*) FROM economy_ledger_tx") == 1L,
        "后续托管写入流水应持久化 1 条记录");
  }

  private static void verifyPrewarmAndAutoCommitCachePromotion(Path workDir) throws Exception {
    Path prewarmDbFile = workDir.resolve("schema-prewarm.db");
    try (Database db = new Database(prewarmDbFile.toString())) {
      L099_SqliteRetryTxGuard.invalidateLedgerSchemaCache(db);
      L099_SqliteRetryTxGuard.ensureLedgerSchemaOnce(db);
      check(L099_SqliteRetryTxGuard.isLedgerSchemaCached(db),
          "ensureLedgerSchemaOnce(Database) 预热提交后应写入缓存");
    }
    Path autoCommitDbFile = workDir.resolve("schema-autocommit.db");
    try (Database db = new Database(autoCommitDbFile.toString());
        Connection conn = db.open()) {
      L099_SqliteRetryTxGuard.invalidateLedgerSchemaCache(db);
      L099_SqliteRetryTxGuard.ensureLedgerSchemaOnce(db, conn);
      check(L099_SqliteRetryTxGuard.isLedgerSchemaCached(db),
          "真实自动提交连接执行 ensureLedgerSchemaOnce 后应立即写入缓存");
    }
  }

  private static void awaitLatchOrThrow(CountDownLatch latch, String message) throws SQLException {
    try {
      check(latch.await(5, TimeUnit.SECONDS), message);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new SQLException(message, interrupted);
    }
  }

  private static long[] verify2000LedgerWriteLatency(Path workDir) throws Exception {
    runBenchmarkWarmup(workDir);
    long baselineMs = runBaselineLedgerBenchmark(workDir.resolve("bench-baseline.db"), BENCH_TX_COUNT);
    long guardMs = runGuardLedgerBenchmark(workDir.resolve("bench-guard.db"), BENCH_TX_COUNT);
    check(guardMs < baselineMs,
        "2000 笔账本写入防线热路径耗时(" + guardMs + "ms)应显著低于原版基线(" + baselineMs + "ms)");
    return new long[] {baselineMs, guardMs};
  }

  private static void runBenchmarkWarmup(Path workDir) throws Exception {
    runBaselineLedgerBenchmark(workDir.resolve("warmup-baseline.db"), 150);
    runGuardLedgerBenchmark(workDir.resolve("warmup-guard.db"), 150);
  }

  private static long runBaselineLedgerBenchmark(Path dbFile, int count) throws Exception {
    try (Database db = new Database(dbFile.toString());
        Connection conn = db.open()) {
      long start = System.nanoTime();
      for (int i = 0; i < count; i++) {
        String key = "base-" + i;
        try (WriteTxn tx = new WriteTxn(conn)) {
          var ledger = new UnifiedGameLedgerRepository(conn, 0x2001, key);
          ledger.transfer("character:1", "character:2", "GOLD", 0L, 10L, 1000L, 2000L);
          tx.commit();
        }
      }
      long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
      check(queryLong(db, "SELECT COUNT(*) FROM economy_ledger_tx") == count, "基线账本流水行数不匹配");
      check(queryLong(db, "SELECT COUNT(*) FROM economy_double_entry_journal") == count * 2L,
          "基线复式分录行数不匹配");
      return elapsedMs;
    }
  }

  private static long runGuardLedgerBenchmark(Path dbFile, int count) throws Exception {
    try (Database db = new Database(dbFile.toString());
        Connection conn = db.open()) {
      L099_SqliteRetryTxGuard.invalidateLedgerSchemaCache(db);
      long start = System.nanoTime();
      for (int i = 0; i < count; i++) {
        String key = "fast-" + i;
        L099_SqliteRetryTxGuard.runWriteWithRetry(
            conn,
            c -> {
              L099_SqliteRetryTxGuard.ensureLedgerSchemaOnce(db, c);
              long now = System.currentTimeMillis();
              long txId = L099_SqliteRetryTxGuard.insertLedgerTxIdempotent(c, now, 0x2001, key);
              insertBalancedPair(c, txId, now, 0x2001, 10L, 1000L, 2000L);
              return txId;
            },
            RetryPolicy.DEFAULT);
      }
      long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
      check(queryLong(db, "SELECT COUNT(*) FROM economy_ledger_tx") == count, "防线账本流水行数不匹配");
      check(queryLong(db, "SELECT COUNT(*) FROM economy_double_entry_journal") == count * 2L,
          "防线复式分录行数不匹配");
      return elapsedMs;
    }
  }

  private static void insertBalancedPair(
      Connection conn,
      long txId,
      long timestampMs,
      int opcode,
      long units,
      long sourceAfter,
      long sinkAfter)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(DOUBLE_ENTRY_SQL)) {
      ps.setLong(1, txId);
      ps.setLong(2, timestampMs);
      ps.setString(3, "character:1");
      ps.setString(4, "character:2");
      ps.setString(5, "GOLD");
      ps.setLong(6, 0L);
      ps.setLong(7, units);
      ps.setInt(8, opcode);
      ps.setLong(9, sourceAfter);
      ps.setInt(10, 1);
      ps.setLong(11, sinkAfter);
      int changes = ps.executeUpdate();
      check(changes == 2, "复式分录写入行数必须为 2");
    }
  }

  private static void initProbeTable(Database db) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS probe_orders ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, order_key TEXT NOT NULL UNIQUE)");
    }
  }

  private static void insertProbeRow(Connection conn, String orderKey) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement("INSERT INTO probe_orders(order_key) VALUES(?)")) {
      ps.setString(1, orderKey);
      ps.executeUpdate();
    }
  }

  private static Thread startExternalLockHolder(
      Database db, CountDownLatch lockAcquired, CountDownLatch releaseLock, long maxHoldMs) {
    Thread holder = new Thread(
        () -> holdExternalWriteLock(db, lockAcquired, releaseLock, maxHoldMs),
        "l099-lock-holder");
    holder.start();
    return holder;
  }

  private static void holdExternalWriteLock(
      Database db, CountDownLatch lockAcquired, CountDownLatch releaseLock, long maxHoldMs) {
    try (Connection conn = db.open();
        WriteTxn tx = new WriteTxn(conn)) {
      insertProbeRow(conn, "holder-" + System.nanoTime());
      lockAcquired.countDown();
      releaseLock.await(maxHoldMs, TimeUnit.MILLISECONDS);
      tx.commit();
    } catch (Exception ex) {
      throw new IllegalStateException("外部写锁持锁线程异常退出", ex);
    }
  }

  private static long queryLong(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "标量查询未返回结果: " + sql);
      return rs.getLong(1);
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteRecursively(Path root) throws IOException {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      List<Path> paths = stream.sorted((a, b) -> b.compareTo(a)).toList();
      for (Path path : paths) {
        Files.deleteIfExists(path);
      }
    }
  }
}

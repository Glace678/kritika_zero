// 【模块职责】回归验证 L084_G12AtomicProgressGuard 的 [VULN-5] 单调档位并发与 [VULN-6] 单事务故障注入回滚/重试语义。
// 【上游入口与下游输出】独立 main 回归入口；使用隔离临时 SQLite WAL 库校验 g12_clear_sync_cursor 与 p12_progression_state 一致性。
// 【线程模型与不变量】多线程通过 CountDownLatch 同步并发竞争；不触碰真实存档，退出前完整释放线程池、数据库连接与临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L084_G12AtomicProgressGuard 或 G12 接线逻辑后先编译 server.jar，再运行本回归测试。

package org.jfzr.redteam.race;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.redteam.guards.L084_G12AtomicProgressGuard;

public final class StageEntryClearLootRaceTest_PR1279 {
  private static final int VULN5_ROUNDS = 20;
  private static final int[] OUT_OF_ORDER_TIERS = {5, 2, 4, 1, 3};
  private static final int MAX_TIER = 5;

  private StageEntryClearLootRaceTest_PR1279() {}

  public static void main(String[] args) throws Exception {
    Path root = Files.createTempDirectory("l084-g12-atomic-progress-");
    try {
      verifyVuln5MonotonicTierOutOfOrderConcurrency(root.resolve("vuln5.db"));
      verifyVuln5TransactionRollbackIsolation(root.resolve("vuln5-rollback.db"));
      verifyVuln6FaultInjectionRollbackAndRetry(root.resolve("vuln6-fault.db"));
      verifyIdempotentDuplicateSyncAndEdges(root.resolve("vuln6-idem.db"));
      System.out.println(
          "StageEntryClearLootRaceTest passed: [VULN-5] 20/20 rounds 0 regressions, "
              + "[VULN-6] fault rollback & retry arena_clear_count == 1");
    } finally {
      deleteTree(root);
    }
  }

  private static void verifyVuln5MonotonicTierOutOfOrderConcurrency(Path dbPath) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(OUT_OF_ORDER_TIERS.length);
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      L084_G12AtomicProgressGuard.ensureSchemaCommitted(dao);
      int regressions = 0;
      for (int round = 1; round <= VULN5_ROUNDS; round++) {
        int charId = 10_000 + round;
        if (!runSingleVuln5Round(pool, dao, charId, round)) {
          regressions++;
        }
      }
      check(regressions == 0, "[VULN-5] expected 0 regressions in 20 rounds, got " + regressions);
    } finally {
      shutdownPool(pool);
    }
  }

  private static boolean runSingleVuln5Round(
      ExecutorService pool, P12WaveStateDao dao, int charId, int round) throws Exception {
    CountDownLatch ready = new CountDownLatch(OUT_OF_ORDER_TIERS.length);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<Integer>> futures = new ArrayList<>();
    for (int tier : OUT_OF_ORDER_TIERS) {
      String stageLabel = "ARENA_GRADED_T" + tier;
      Callable<Integer> task =
          () -> {
            ready.countDown();
            start.await();
            if (tier < MAX_TIER) {
              Thread.sleep(1L);
            }
            return dao.runAtomic(
                true,
                conn ->
                    L084_G12AtomicProgressGuard.upsertMonotonicTierInTx(
                        conn, charId, stageLabel, tier));
          };
      futures.add(pool.submit(task));
    }
    check(ready.await(5, TimeUnit.SECONDS), "round " + round + " workers ready timeout");
    start.countDown();
    for (Future<Integer> f : futures) {
      int observed = f.get(10, TimeUnit.SECONDS);
      check(observed >= 1 && observed <= MAX_TIER, "unexpected tier returned: " + observed);
    }
    int afterStaleWrite =
        dao.runAtomic(
            true,
            conn ->
                L084_G12AtomicProgressGuard.upsertMonotonicTierInTx(
                    conn, charId, "ARENA_GRADED_T1", 1));
    int persistedTier =
        dao.loadProgressionLevel(
            charId, L084_G12AtomicProgressGuard.STATE_KEY_GRADED_REWARD_LAST_TIER, 0);
    String persistedStage =
        dao.loadProgressionValue(
            charId, L084_G12AtomicProgressGuard.STATE_KEY_GRADED_REWARD_LAST_TIER, "");
    return afterStaleWrite == MAX_TIER
        && persistedTier == MAX_TIER
        && "ARENA_GRADED_T5".equals(persistedStage);
  }

  private static void verifyVuln5TransactionRollbackIsolation(Path dbPath) {
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      L084_G12AtomicProgressGuard.ensureSchemaCommitted(dao);
      int charId = 20_001;
      dao.runAtomic(
          true,
          conn ->
              L084_G12AtomicProgressGuard.upsertMonotonicTierInTx(conn, charId, "ARENA_GRADED", 2));
      boolean rejected = false;
      try {
        dao.runAtomic(
            true,
            conn -> {
              L084_G12AtomicProgressGuard.upsertMonotonicTierInTx(conn, charId, "ARENA_GRADED", 5);
              throw new BusinessRejectionException("simulated claim rollback");
            });
      } catch (BusinessRejectionException expected) {
        rejected = true;
      }
      check(rejected, "[VULN-5] rollback test must observe BusinessRejectionException");
      int persistedTier =
          dao.loadProgressionLevel(
              charId, L084_G12AtomicProgressGuard.STATE_KEY_GRADED_REWARD_LAST_TIER, 0);
      check(persistedTier == 2, "[VULN-5] rolled-back tier must not leak, got " + persistedTier);
    }
  }

  private static void verifyVuln6FaultInjectionRollbackAndRetry(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      L084_G12AtomicProgressGuard.ensureSchemaCommitted(dao);
      int charId = 30_001;
      String runId = "run-vuln6-fault-001";
      String stageId = "ARENA_CHAOS_01";
      long nowMs = 1_700_000_000_000L;

      installFaultTrigger(db);
      boolean threw = false;
      try {
        L084_G12AtomicProgressGuard.claimCursorAndIncrement(dao, charId, runId, stageId, nowMs);
      } catch (IllegalStateException expected) {
        threw = true;
      }
      check(threw, "[VULN-6] injected fault must propagate and not be swallowed");

      int cursorRowsAfterFault = countCursorRows(db, charId, runId);
      int clearCountAfterFault =
          dao.loadProgressionLevel(
              charId, L084_G12AtomicProgressGuard.STATE_KEY_ARENA_CLEAR_COUNT, 0);
      check(
          cursorRowsAfterFault == 0,
          "[VULN-6] cursor must roll back on increment fault, got cursorRows=" + cursorRowsAfterFault);
      check(
          clearCountAfterFault == 0,
          "[VULN-6] arena_clear_count must stay 0 after fault, got " + clearCountAfterFault);

      dropFaultTrigger(db);
      boolean retried =
          L084_G12AtomicProgressGuard.claimCursorAndIncrement(
              dao, charId, runId, stageId, nowMs + 1000L);
      check(retried, "[VULN-6] retry after fault recovery must succeed");

      int cursorRowsAfterRetry = countCursorRows(db, charId, runId);
      int clearCountAfterRetry =
          dao.loadProgressionLevel(
              charId, L084_G12AtomicProgressGuard.STATE_KEY_ARENA_CLEAR_COUNT, 0);
      check(cursorRowsAfterRetry == 1, "[VULN-6] expected cursorRows == 1, got " + cursorRowsAfterRetry);
      check(
          clearCountAfterRetry == 1,
          "[VULN-6] expected arena_clear_count == 1 after retry, got " + clearCountAfterRetry);
    }
  }

  private static void verifyIdempotentDuplicateSyncAndEdges(Path dbPath) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(8);
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      L084_G12AtomicProgressGuard.ensureSchemaCommitted(dao);
      int charId = 40_001;
      String runId1 = "run-idem-001";
      long nowMs = 1_700_000_010_000L;

      check(
          !L084_G12AtomicProgressGuard.claimCursorAndIncrement(dao, 0, runId1, "ARENA_01", nowMs),
          "invalid charId must return false");
      check(
          !L084_G12AtomicProgressGuard.claimCursorAndIncrement(dao, charId, "  ", "ARENA_01", nowMs),
          "blank runId must return false");
      check(
          L084_G12AtomicProgressGuard.claimCursorAndIncrement(dao, charId, runId1, "ARENA_01", nowMs),
          "first claim must return true");
      check(
          !L084_G12AtomicProgressGuard.claimCursorAndIncrement(
              dao, charId, runId1, "ARENA_01", nowMs + 500L),
          "duplicate sequential claim must return false");

      int concurrentWinners = runConcurrentDuplicateClaims(pool, dao, charId, "run-idem-002", nowMs);
      check(concurrentWinners == 1, "expected exactly 1 concurrent winner, got " + concurrentWinners);

      int totalCursors = countAllCursorRows(db, charId);
      int finalClearCount =
          dao.loadProgressionLevel(
              charId, L084_G12AtomicProgressGuard.STATE_KEY_ARENA_CLEAR_COUNT, 0);
      check(totalCursors == 2, "expected 2 cursor rows total, got " + totalCursors);
      check(finalClearCount == 2, "expected arena_clear_count == 2, got " + finalClearCount);
    } finally {
      shutdownPool(pool);
    }
  }

  private static int runConcurrentDuplicateClaims(
      ExecutorService pool, P12WaveStateDao dao, int charId, String runId, long nowMs)
      throws Exception {
    int threads = 8;
    CountDownLatch ready = new CountDownLatch(threads);
    CountDownLatch start = new CountDownLatch(1);
    AtomicInteger winners = new AtomicInteger(0);
    List<Future<?>> futures = new ArrayList<>();
    for (int i = 0; i < threads; i++) {
      futures.add(
          pool.submit(
              () -> {
                ready.countDown();
                try {
                  start.await();
                } catch (InterruptedException interrupted) {
                  Thread.currentThread().interrupt();
                  return;
                }
                if (L084_G12AtomicProgressGuard.claimCursorAndIncrement(
                    dao, charId, runId, "ARENA_02", nowMs)) {
                  winners.incrementAndGet();
                }
              }));
    }
    check(ready.await(5, TimeUnit.SECONDS), "concurrent duplicate claim workers ready timeout");
    start.countDown();
    for (Future<?> f : futures) {
      f.get(10, TimeUnit.SECONDS);
    }
    return winners.get();
  }

  private static void installFaultTrigger(Database db) throws SQLException {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TRIGGER tr_fault_vuln6 BEFORE INSERT ON p12_progression_state "
              + "WHEN NEW.state_key = 'arena_clear_count' "
              + "BEGIN SELECT RAISE(ABORT, 'injected_vuln6_fault'); END");
    }
  }

  private static void dropFaultTrigger(Database db) throws SQLException {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      stmt.execute("DROP TRIGGER IF EXISTS tr_fault_vuln6");
    }
  }

  private static int countCursorRows(Database db, int charId, String runId) throws SQLException {
    String sql =
        "SELECT COUNT(*) FROM g12_clear_sync_cursor WHERE character_id = ? AND run_id = ?";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, charId);
      ps.setString(2, runId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int countAllCursorRows(Database db, int charId) throws SQLException {
    String sql = "SELECT COUNT(*) FROM g12_clear_sync_cursor WHERE character_id = ?";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void shutdownPool(ExecutorService pool) {
    pool.shutdownNow();
    try {
      pool.awaitTermination(5, TimeUnit.SECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteTree(Path root) throws IOException {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder())
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (IOException ioEx) {
                  System.err.println("Failed to delete temp path " + path + ": " + ioEx.getMessage());
                }
              });
    }
  }
}

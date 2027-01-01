// 【模块职责】L084 G12 双事务故障注入与 32 线程乱序档位单调性回归套件，量化验收 VULN-5 与 VULN-6。
// 【上游入口与下游输出】独立 main 入口；在隔离临时 SQLite WAL 库中驱动 L084_G12AtomicProgressGuard 校验 g12_clear_sync_cursor 与 p12_progression_state。
// 【线程模型与不变量】32 线程 CyclicBarrier 齐射；不触碰存量业务文件与真实存档，退出前完整回收线程池与临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L084_G12AtomicProgressGuard 或 G12 接线后先构建 server.jar，再编译运行本类确认退出码为 0。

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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.redteam.guards.L084_G12AtomicProgressGuard;

public final class L084_G12AtomicProgressRegressionTest {
  private static final int THREADS = 32;
  private static final int ROUNDS = 20;
  private static final int[] MULTI_TIERS = {5, 2, 4, 1, 3};
  private static final int MAX_MULTI_TIER = 5;

  private static int passedChecks;
  private static int failedChecks;

  private L084_G12AtomicProgressRegressionTest() {}

  public static void main(String[] args) throws Exception {
    Path root = Files.createTempDirectory("l084-g12-reg-");
    try {
      verifyVuln6FaultInjectionInsertAndUpdate(root.resolve("vuln6-fault.db"));
      verifyVuln6Concurrent32ThreadClaim(root.resolve("vuln6-32t.db"));
      verifyVuln5Tier2ThenTier1TwentyRounds(root.resolve("vuln5-2-1.db"));
      verifyVuln5Concurrent32ThreadTier2Vs1(root.resolve("vuln5-32t-21.db"));
      verifyVuln5Concurrent32ThreadMultiTier(root.resolve("vuln5-32t-multi.db"));
      verifyVuln5RollbackIsolationAndEdges(root.resolve("vuln5-edges.db"));
      System.out.println(
          "PASS L084_G12AtomicProgressRegressionTest: passed="
              + passedChecks
              + ", failed="
              + failedChecks
              + " [VULN-6 fault+retry arena_clear_count==1][VULN-5 20/20 tier==2 & 32T 0 regressions]");
    } finally {
      deleteTree(root);
    }
  }

  private static void verifyVuln6FaultInjectionInsertAndUpdate(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      L084_G12AtomicProgressGuard.ensureSchemaCommitted(dao);
      int charId = 60_001;
      long nowMs = 1_700_100_000_000L;

      execSql(
          db,
          "CREATE TRIGGER tr_l084_fault_ins BEFORE INSERT ON p12_progression_state "
              + "WHEN NEW.state_key = 'arena_clear_count' "
              + "BEGIN SELECT RAISE(ABORT, 'injected_vuln6_insert_fault'); END");
      expectFault(
          () -> L084_G12AtomicProgressGuard.claimCursorAndIncrement(
              dao, charId, "run-fault-1", "ARENA_CHAOS_01", nowMs),
          "[VULN-6-INS] injected insert fault must propagate");
      check(countCursorRows(db, charId, "run-fault-1") == 0,
          "[VULN-6-INS] cursor must roll back on insert fault");
      check(loadArenaClearCount(dao, charId) == 0,
          "[VULN-6-INS] arena_clear_count must stay 0 after insert fault");

      execSql(db, "DROP TRIGGER IF EXISTS tr_l084_fault_ins");
      boolean retry1 = L084_G12AtomicProgressGuard.claimCursorAndIncrement(
          dao, charId, "run-fault-1", "ARENA_CHAOS_01", nowMs + 1000L);
      check(retry1, "[VULN-6-INS] retry after fault recovery must succeed");
      check(countCursorRows(db, charId, "run-fault-1") == 1,
          "[VULN-6-INS] cursor row must be 1 after retry");
      check(loadArenaClearCount(dao, charId) == 1,
          "[VULN-6-INS] arena_clear_count must be 1 after retry");

      execSql(
          db,
          "CREATE TRIGGER tr_l084_fault_upd BEFORE UPDATE ON p12_progression_state "
              + "WHEN NEW.state_key = 'arena_clear_count' "
              + "BEGIN SELECT RAISE(ABORT, 'injected_vuln6_update_fault'); END");
      expectFault(
          () -> L084_G12AtomicProgressGuard.claimCursorAndIncrement(
              dao, charId, "run-fault-2", "ARENA_CHAOS_01", nowMs + 2000L),
          "[VULN-6-UPD] injected update fault must propagate");
      check(countCursorRows(db, charId, "run-fault-2") == 0,
          "[VULN-6-UPD] second cursor must roll back on update fault");
      check(loadArenaClearCount(dao, charId) == 1,
          "[VULN-6-UPD] arena_clear_count must remain 1 after update fault");

      execSql(db, "DROP TRIGGER IF EXISTS tr_l084_fault_upd");
      boolean retry2 = L084_G12AtomicProgressGuard.claimCursorAndIncrement(
          dao, charId, "run-fault-2", "ARENA_CHAOS_01", nowMs + 3000L);
      check(retry2, "[VULN-6-UPD] second retry after update fault must succeed");
      check(loadArenaClearCount(dao, charId) == 2,
          "[VULN-6-UPD] arena_clear_count must advance to 2 after second retry");
      System.out.println("[VULN-6-FAULT] PASS insert+update fault rollback & retry (count=1 -> 2)");
    }
  }

  private static void verifyVuln6Concurrent32ThreadClaim(Path dbPath) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      L084_G12AtomicProgressGuard.ensureSchemaCommitted(dao);
      int charId = 60_002;
      String runId = "run-32t-race-001";
      AtomicInteger winners = new AtomicInteger();
      AtomicInteger skipped = new AtomicInteger();
      List<Throwable> errors = new CopyOnWriteArrayList<>();

      runBarrierTasks(
          pool,
          THREADS,
          idx -> {
            boolean ok = L084_G12AtomicProgressGuard.claimCursorAndIncrement(
                dao, charId, runId, "ARENA_CHAOS_02", 1_700_100_010_000L + idx);
            if (ok) {
              winners.incrementAndGet();
            } else {
              skipped.incrementAndGet();
            }
          },
          errors);

      check(errors.isEmpty(), "[VULN-6-32T] zero exceptions expected, got " + errors);
      check(winners.get() == 1, "[VULN-6-32T] exactly 1 winner expected, got " + winners.get());
      check(skipped.get() == THREADS - 1,
          "[VULN-6-32T] 31 duplicates expected, got " + skipped.get());
      check(countCursorRows(db, charId, runId) == 1, "[VULN-6-32T] cursor rows must be 1");
      check(loadArenaClearCount(dao, charId) == 1, "[VULN-6-32T] arena_clear_count must be 1");
      System.out.println("[VULN-6-32T] PASS 32-thread duplicate claim (winners=1, skipped=31)");
    } finally {
      shutdownPool(pool);
    }
  }

  private static void verifyVuln5Tier2ThenTier1TwentyRounds(Path dbPath) {
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      L084_G12AtomicProgressGuard.ensureSchemaCommitted(dao);
      int okRounds = 0;
      long baseMs = 1_700_200_000_000L;

      for (int round = 1; round <= ROUNDS; round++) {
        int charId = 70_000 + round;
        int first = upsertTierAtomic(dao, charId, "ARENA_GRADED_T2", 2, baseMs + round);
        int second = upsertTierAtomic(dao, charId, "ARENA_GRADED_T1", 1, baseMs + round + 100L);
        int persisted = loadGradedTier(dao, charId);
        String stage = loadGradedStage(dao, charId);
        if (first == 2 && second == 2 && persisted == 2 && "ARENA_GRADED_T2".equals(stage)) {
          okRounds++;
        }
      }
      check(okRounds == ROUNDS,
          "[VULN-5-2-1] expected 20/20 rounds keeping tier==2, got " + okRounds + "/" + ROUNDS);
      System.out.println("[VULN-5-2-1] PASS " + okRounds + "/" + ROUNDS + " rounds tier==2");
    }
  }

  private static void verifyVuln5Concurrent32ThreadTier2Vs1(Path dbPath) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      L084_G12AtomicProgressGuard.ensureSchemaCommitted(dao);
      int okRounds = 0;
      for (int round = 1; round <= ROUNDS; round++) {
        if (runTier2Vs1Round(pool, dao, 71_000 + round, round)) {
          okRounds++;
        }
      }
      check(okRounds == ROUNDS,
          "[VULN-5-32T-21] expected 20/20 rounds keeping tier==2, got " + okRounds + "/" + ROUNDS);
      System.out.println("[VULN-5-32T-21] PASS " + okRounds + "/" + ROUNDS + " rounds (32T tier 2 vs 1)");
    } finally {
      shutdownPool(pool);
    }
  }

  private static boolean runTier2Vs1Round(
      ExecutorService pool, P12WaveStateDao dao, int charId, int round) throws Exception {
    List<Throwable> errors = new CopyOnWriteArrayList<>();
    long baseMs = 1_700_300_000_000L + (round * 100L);
    runBarrierTasks(
        pool,
        THREADS,
        idx -> {
          int tier = (idx % 2 == 0) ? 2 : 1;
          if (tier == 1) {
            sleepQuietly(1L);
          }
          int observed = upsertTierAtomic(dao, charId, "ARENA_GRADED_T" + tier, tier, baseMs + idx);
          if (observed != 1 && observed != 2) {
            throw new AssertionError("unexpected tier=" + observed);
          }
        },
        errors);
    check(errors.isEmpty(), "[VULN-5-32T-21] round " + round + " errors: " + errors);
    int staleAfter = upsertTierAtomic(dao, charId, "ARENA_GRADED_T1", 1, baseMs + 999L);
    int persisted = loadGradedTier(dao, charId);
    String stage = loadGradedStage(dao, charId);
    return staleAfter == 2 && persisted == 2 && "ARENA_GRADED_T2".equals(stage);
  }

  private static void verifyVuln5Concurrent32ThreadMultiTier(Path dbPath) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      L084_G12AtomicProgressGuard.ensureSchemaCommitted(dao);
      int okRounds = 0;
      for (int round = 1; round <= ROUNDS; round++) {
        if (runMultiTierRound(pool, dao, 72_000 + round, round)) {
          okRounds++;
        }
      }
      check(okRounds == ROUNDS,
          "[VULN-5-32T-MULTI] expected 20/20 rounds keeping tier==5, got " + okRounds + "/" + ROUNDS);
      System.out.println("[VULN-5-32T-MULTI] PASS " + okRounds + "/" + ROUNDS + " rounds (32T tiers 1..5)");
    } finally {
      shutdownPool(pool);
    }
  }

  private static boolean runMultiTierRound(
      ExecutorService pool, P12WaveStateDao dao, int charId, int round) throws Exception {
    List<Throwable> errors = new CopyOnWriteArrayList<>();
    long baseMs = 1_700_400_000_000L + (round * 100L);
    runBarrierTasks(
        pool,
        THREADS,
        idx -> {
          int tier = MULTI_TIERS[idx % MULTI_TIERS.length];
          if (tier < MAX_MULTI_TIER) {
            sleepQuietly(1L);
          }
          int observed = upsertTierAtomic(dao, charId, "ARENA_GRADED_T" + tier, tier, baseMs + idx);
          if (observed < 1 || observed > MAX_MULTI_TIER) {
            throw new AssertionError("unexpected tier=" + observed);
          }
        },
        errors);
    check(errors.isEmpty(), "[VULN-5-32T-MULTI] round " + round + " errors: " + errors);
    int staleAfter = upsertTierAtomic(dao, charId, "ARENA_GRADED_T1", 1, baseMs + 999L);
    int persisted = loadGradedTier(dao, charId);
    String stage = loadGradedStage(dao, charId);
    return staleAfter == MAX_MULTI_TIER
        && persisted == MAX_MULTI_TIER
        && "ARENA_GRADED_T5".equals(stage);
  }

  private static void verifyVuln5RollbackIsolationAndEdges(Path dbPath) {
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      L084_G12AtomicProgressGuard.ensureSchemaCommitted(dao);
      int charId = 73_001;
      upsertTierAtomic(dao, charId, "ARENA_GRADED_T2", 2, 1_700_500_000_000L);

      boolean rejected = false;
      try {
        dao.runAtomic(
            true,
            conn -> {
              L084_G12AtomicProgressGuard.upsertMonotonicTierInTx(
                  conn, charId, "ARENA_GRADED_T5", 5, 1_700_500_001_000L);
              throw new BusinessRejectionException("simulated graded reward rollback");
            });
      } catch (BusinessRejectionException expected) {
        rejected = true;
      }
      check(rejected, "[VULN-5-EDGE] BusinessRejectionException must propagate");
      check(loadGradedTier(dao, charId) == 2,
          "[VULN-5-EDGE] rolled-back tier 5 must not leak over tier 2");
      check(!L084_G12AtomicProgressGuard.claimCursorAndIncrement(null, charId, "r1", "A", 1L),
          "[VULN-5-EDGE] null dao must return false");
      check(!L084_G12AtomicProgressGuard.claimCursorAndIncrement(dao, 0, "r1", "A", 1L),
          "[VULN-5-EDGE] charId<=0 must return false");
      check(!L084_G12AtomicProgressGuard.claimCursorAndIncrement(dao, charId, "  ", "A", 1L),
          "[VULN-5-EDGE] blank runId must return false");
      int zeroTier = upsertTierAtomic(dao, charId, "ARENA_GRADED_T0", 0, 1_700_500_002_000L);
      check(zeroTier == 0 && loadGradedTier(dao, charId) == 2,
          "[VULN-5-EDGE] non-positive tier must fail-closed without mutating persisted tier");
      System.out.println("[VULN-5-EDGES] PASS rollback isolation & fail-closed boundaries");
    }
  }

  @FunctionalInterface
  private interface IndexedTask {
    void run(int index) throws Exception;
  }

  private static void runBarrierTasks(
      ExecutorService pool, int threads, IndexedTask task, List<Throwable> errors)
      throws Exception {
    CyclicBarrier barrier = new CyclicBarrier(threads);
    List<Future<?>> futures = new ArrayList<>(threads);
    for (int i = 0; i < threads; i++) {
      final int idx = i;
      futures.add(
          pool.submit(
              () -> {
                try {
                  barrier.await(10, TimeUnit.SECONDS);
                  task.run(idx);
                } catch (Throwable failure) {
                  errors.add(failure);
                }
              }));
    }
    for (Future<?> future : futures) {
      future.get(30, TimeUnit.SECONDS);
    }
  }

  private static int upsertTierAtomic(
      P12WaveStateDao dao, int charId, String stage, int tier, long nowMs) {
    return dao.runAtomic(
        true, conn -> L084_G12AtomicProgressGuard.upsertMonotonicTierInTx(conn, charId, stage, tier, nowMs));
  }

  private static int loadArenaClearCount(P12WaveStateDao dao, int charId) {
    return dao.loadProgressionLevel(
        charId, L084_G12AtomicProgressGuard.STATE_KEY_ARENA_CLEAR_COUNT, 0);
  }

  private static int loadGradedTier(P12WaveStateDao dao, int charId) {
    return dao.loadProgressionLevel(
        charId, L084_G12AtomicProgressGuard.STATE_KEY_GRADED_REWARD_LAST_TIER, 0);
  }

  private static String loadGradedStage(P12WaveStateDao dao, int charId) {
    return dao.loadProgressionValue(
        charId, L084_G12AtomicProgressGuard.STATE_KEY_GRADED_REWARD_LAST_TIER, "");
  }

  private static void expectFault(Runnable action, String message) {
    boolean threw = false;
    try {
      action.run();
    } catch (IllegalStateException expected) {
      threw = true;
    }
    check(threw, message);
  }

  private static void execSql(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      stmt.execute(sql);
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

  private static void sleepQuietly(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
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
      failedChecks++;
      throw new AssertionError("FAIL (" + failedChecks + "): " + message);
    }
    passedChecks++;
  }

  private static void deleteTree(Path root) throws IOException {
    if (root == null || !Files.exists(root)) {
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

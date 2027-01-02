// 【模块职责】验证 L096_LootGuardLockFreeIndexGuard 8 线程×200 会话稳态查询尾延迟、状态切换语义、离房 evict 与 GC 自动回收。
// 【上游入口与下游输出】独立 Java 主入口压测与回归套件；直接对照 synchronized WeakHashMap 基线与无锁防线胶囊。
// 【线程模型与不变量】并发压测结束后清理默认实例状态；断言胶囊 p99 <= 5us、max <= 2ms、evict 零残留、GC 后零泄漏。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整弱键索引或清理阈值后须重跑本套件，确认尾延迟与 GC 回收全部通过。
package org.jfzr.loadlab;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.jfzr.redteam.guards.L096_LootGuardLockFreeIndexGuard;
import org.jfzr.redteam.guards.L096_LootGuardLockFreeIndexGuard.LootGuardState;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

/**
 * 200-session concurrent latency comparison, scope-transition regression, eviction, and GC
 * reclamation suite for {@link L096_LootGuardLockFreeIndexGuard}.
 */
public final class L096_LootGuardLockFreeIndexGuardTest {
  private static final int WORKER_THREADS = 8;
  private static final int SESSION_COUNT = 200;
  private static final int TOTAL_QUERIES = 400_000;
  private static final int QUERIES_PER_THREAD = TOTAL_QUERIES / WORKER_THREADS;
  private static final int WARMUP_QUERIES_PER_THREAD = 25_000;
  private static final long MAX_ALLOWED_P99_NANOS = 5_000L; // 5 us
  private static final long MAX_ALLOWED_MAX_NANOS = 2_000_000L; // 2 ms

  private L096_LootGuardLockFreeIndexGuardTest() {}

  public static void main(String[] args) throws Exception {
    L096_LootGuardLockFreeIndexGuard.clearDefault();
    try {
      verifyScopeTransitionSemantics();
      verifyIdentityKeyIsolationAndNoHashDrift();
      verifyConcurrentSingleCreation();
      verifyEvictZeroResidue();
      verifyGcReferenceQueueReclamation();
      LatencyReport baseline = benchmarkSyncWeakHashMap();
      LatencyReport guarded = benchmarkLockFreeGuard();
      printComparison(baseline, guarded);
      check(
          guarded.p99Nanos <= MAX_ALLOWED_P99_NANOS,
          String.format(
              "Guard p99 exceeded 5us threshold: %.3f us", guarded.p99Nanos / 1_000.0));
      check(
          guarded.maxNanos <= MAX_ALLOWED_MAX_NANOS,
          String.format(
              "Guard max exceeded 2ms threshold: %.3f ms", guarded.maxNanos / 1_000_000.0));
      System.out.println("PASS: L096_LootGuardLockFreeIndexGuardTest (all 6 checks passed)");
    } finally {
      L096_LootGuardLockFreeIndexGuard.clearDefault();
    }
  }

  private static void verifyScopeTransitionSemantics() {
    L096_LootGuardLockFreeIndexGuard<LootGuardState> index =
        L096_LootGuardLockFreeIndexGuard.create();
    Session session = newSession("scope-session");
    session.characterId(101);
    session.dungeonRunId("run-1");
    session.combatSector("sector-A");

    LootGuardState guard = index.getOrCreate(session, ignored -> new LootGuardState());
    check(
        L096_LootGuardLockFreeIndexGuard.syncSessionScope(session, guard),
        "initial scope sync must initialize state");
    guard.recordAnchor(7001, new float[] {10.0F, 0.0F, 20.0F});
    guard.updatePlayerMotion(new float[] {12.0F, 0.0F, 22.0F}, 123_456L, 120.0, 80.0);

    check(
        !L096_LootGuardLockFreeIndexGuard.syncSessionScope(session, guard),
        "unchanged scope must not reset state");
    check(guard.anchorCount() == 1, "anchors must remain intact when scope unchanged");
    check(guard.lastPlayerMs() == 123_456L, "lastPlayerMs must remain intact");
    check(guard.horizontalBudget() == 120.0, "horizontalBudget must remain intact");

    // 1. sectorId change resets anchors and movement budgets
    session.combatSector("sector-B");
    check(
        L096_LootGuardLockFreeIndexGuard.syncSessionScope(session, guard),
        "sectorId change must trigger reset");
    assertResetState(guard, 101, "run-1", "sector-B");

    // 2. runId change resets anchors and movement budgets
    guard.recordAnchor(7002, new float[] {30.0F, 0.0F, 40.0F});
    guard.updatePlayerMotion(new float[] {32.0F, 0.0F, 42.0F}, 234_567L, 50.0, 40.0);
    session.dungeonRunId("run-2");
    check(
        L096_LootGuardLockFreeIndexGuard.syncSessionScope(session, guard),
        "runId change must trigger reset");
    assertResetState(guard, 101, "run-2", "sector-B");

    // 3. characterId change resets anchors and movement budgets (Session also clears run/sector)
    guard.recordAnchor(7003, new float[] {50.0F, 0.0F, 60.0F});
    guard.updatePlayerMotion(new float[] {52.0F, 0.0F, 62.0F}, 345_678L, 10.0, 20.0);
    session.characterId(202);
    check(
        L096_LootGuardLockFreeIndexGuard.syncSessionScope(session, guard),
        "characterId change must trigger reset");
    assertResetState(guard, 202, session.dungeonRunId(), session.combatSector());

    // 4. Isolated characterId-only change with same runId/sectorId also resets state
    guard.syncScope(202, "run-3", "sector-C");
    guard.recordAnchor(7004, new float[] {70.0F, 0.0F, 80.0F});
    guard.updatePlayerMotion(new float[] {72.0F, 0.0F, 82.0F}, 456_789L, 5.0, 15.0);
    check(
        guard.syncScope(303, "run-3", "sector-C"),
        "isolated characterId change must trigger reset");
    assertResetState(guard, 303, "run-3", "sector-C");
  }

  private static void assertResetState(
      LootGuardState guard, int expectedChar, String expectedRun, String expectedSector) {
    check(guard.characterId() == expectedChar, "characterId mismatch after reset");
    check(Objects.equals(expectedRun, guard.runId()), "runId mismatch after reset");
    check(Objects.equals(expectedSector, guard.sectorId()), "sectorId mismatch after reset");
    check(guard.anchorCount() == 0, "spawnAnchors must clear on scope transition");
    check(guard.lastPlayerPos() == null, "lastPlayerPos must reset to null");
    check(guard.lastPlayerMs() == 0L, "lastPlayerMs must reset to 0");
    check(
        guard.horizontalBudget()
            == L096_LootGuardLockFreeIndexGuard.DEFAULT_MAX_PLAYER_BURST_HORIZONTAL,
        "horizontalBudget must reset to default burst");
    check(
        guard.verticalBudget()
            == L096_LootGuardLockFreeIndexGuard.DEFAULT_MAX_PLAYER_BURST_VERTICAL,
        "verticalBudget must reset to default burst");
  }

  private static void verifyIdentityKeyIsolationAndNoHashDrift() {
    L096_LootGuardLockFreeIndexGuard<LootGuardState> index =
        L096_LootGuardLockFreeIndexGuard.create();
    Session sessionA = newSession("identical-id");
    Session sessionB = newSession("identical-id");
    sessionA.characterId(500);
    sessionB.characterId(500);
    sessionA.dungeonRunId("same-run");
    sessionB.dungeonRunId("same-run");
    sessionA.combatSector("same-sector");
    sessionB.combatSector("same-sector");

    LootGuardState guardA = index.getOrCreate(sessionA, ignored -> new LootGuardState());
    LootGuardState guardB = index.getOrCreate(sessionB, ignored -> new LootGuardState());
    check(guardA != guardB, "distinct Session instances must never collide even with identical fields");
    check(index.size() == 2, "two distinct sessions must occupy two entries");

    // Mutate fields on sessionA; identity key must not drift.
    sessionA.characterId(999);
    sessionA.dungeonRunId("mutated-run");
    sessionA.combatSector("mutated-sector");
    sessionA.scenePosition(new float[] {100.0F, 5.0F, 200.0F});
    check(
        index.getOrCreate(sessionA, ignored -> new LootGuardState()) == guardA,
        "mutating session fields must not cause key hash drift");
    check(index.get(sessionA) == guardA, "read-only get must return same guard after field mutation");
    check(index.get(null) == null, "null session lookup must return null");
    check(!index.evict(null), "null session evict must return false");
  }

  private static void verifyConcurrentSingleCreation() throws Exception {
    L096_LootGuardLockFreeIndexGuard<LootGuardState> index =
        L096_LootGuardLockFreeIndexGuard.create();
    Session shared = newSession("concurrent-shared");
    AtomicInteger factoryCalls = new AtomicInteger();
    ExecutorService pool = Executors.newFixedThreadPool(WORKER_THREADS);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<LootGuardState>> futures = new ArrayList<>();
    try {
      for (int i = 0; i < WORKER_THREADS; i++) {
        futures.add(pool.submit(() -> awaitAndCreate(start, index, shared, factoryCalls)));
      }
      start.countDown();
      LootGuardState expected = futures.get(0).get(10, TimeUnit.SECONDS);
      for (Future<LootGuardState> future : futures) {
        check(future.get(10, TimeUnit.SECONDS) == expected, "all threads must observe same guard");
      }
    } finally {
      pool.shutdownNow();
      pool.awaitTermination(5, TimeUnit.SECONDS);
    }
    check(factoryCalls.get() == 1, "factory must run once per session, got " + factoryCalls.get());
  }

  private static LootGuardState awaitAndCreate(
      CountDownLatch start,
      L096_LootGuardLockFreeIndexGuard<LootGuardState> index,
      Session session,
      AtomicInteger factoryCalls) {
    awaitLatch(start);
    return index.getOrCreate(
        session,
        ignored -> {
          factoryCalls.incrementAndGet();
          return new LootGuardState();
        });
  }

  private static void verifyEvictZeroResidue() {
    L096_LootGuardLockFreeIndexGuard<LootGuardState> index =
        L096_LootGuardLockFreeIndexGuard.create();
    List<Session> sessions = createSessions(SESSION_COUNT);
    for (Session session : sessions) {
      index.getOrCreate(session, ignored -> new LootGuardState());
    }
    check(index.size() == SESSION_COUNT, "expected 200 active guard entries");
    for (Session session : sessions) {
      check(index.evict(session), "first evict must return true");
      check(!index.evict(session), "second evict must return false");
    }
    check(index.size() == 0, "size must be 0 after evicting all 200 sessions");
    check(index.trackedCount() == 0, "trackedCount must be 0 after evicting all 200 sessions");

    // Also verify default static facade eviction path.
    Session defaultSession = newSession("default-evict");
    LootGuardState state =
        L096_LootGuardLockFreeIndexGuard.getOrCreateDefault(
            defaultSession, ignored -> new LootGuardState());
    check(state != null, "default facade must create guard");
    check(L096_LootGuardLockFreeIndexGuard.evictDefault(defaultSession), "default evict must succeed");
    check(
        !L096_LootGuardLockFreeIndexGuard.evictDefault(defaultSession),
        "second default evict must return false");
  }

  private static void verifyGcReferenceQueueReclamation() throws Exception {
    L096_LootGuardLockFreeIndexGuard<LootGuardState> index =
        L096_LootGuardLockFreeIndexGuard.create();
    populateEphemeralSessions(index, SESSION_COUNT);
    check(index.size() == SESSION_COUNT, "expected 200 entries before GC");

    int remaining = index.size();
    for (int attempt = 0; attempt < 40 && remaining > 0; attempt++) {
      System.gc();
      Thread.sleep(25L);
      index.expungeAllStaleEntries();
      remaining = index.size();
    }
    check(
        remaining == 0,
        "ReferenceQueue must reclaim all GC'd sessions without explicit evict, remaining="
            + remaining);
    check(index.trackedCount() == 0, "trackedCount must be 0 after GC reclamation");
  }

  private static void populateEphemeralSessions(
      L096_LootGuardLockFreeIndexGuard<LootGuardState> index, int count) {
    for (int i = 0; i < count; i++) {
      Session ephemeral = newSession("ephemeral-" + i);
      index.getOrCreate(ephemeral, ignored -> new LootGuardState());
    }
  }

  private static LatencyReport benchmarkSyncWeakHashMap() throws Exception {
    Map<Session, LootGuardState> legacy = Collections.synchronizedMap(new WeakHashMap<>());
    List<Session> sessions = createSessions(SESSION_COUNT);
    for (Session session : sessions) {
      legacy.computeIfAbsent(session, ignored -> new LootGuardState());
    }
    Function<Session, LootGuardState> lookup =
        session -> legacy.computeIfAbsent(session, ignored -> new LootGuardState());
    return runConcurrentBenchmark("SYNC_WEAK_HASHMAP", sessions, lookup);
  }

  private static LatencyReport benchmarkLockFreeGuard() throws Exception {
    L096_LootGuardLockFreeIndexGuard<LootGuardState> guard =
        L096_LootGuardLockFreeIndexGuard.create(SESSION_COUNT * 2);
    List<Session> sessions = createSessions(SESSION_COUNT);
    for (Session session : sessions) {
      guard.getOrCreate(session, ignored -> new LootGuardState());
    }
    Function<Session, LootGuardState> lookup =
        session -> guard.getOrCreate(session, ignored -> new LootGuardState());
    return runConcurrentBenchmark("L096_LOCKFREE_INDEX", sessions, lookup);
  }

  private static LatencyReport runConcurrentBenchmark(
      String label, List<Session> sessions, Function<Session, LootGuardState> lookup)
      throws Exception {
    Session[] sessionArray = sessions.toArray(new Session[0]);
    ExecutorService pool = Executors.newFixedThreadPool(WORKER_THREADS);
    try {
      // Warm up JIT on the same worker threads before timing.
      executePhase(pool, sessionArray, lookup, WARMUP_QUERIES_PER_THREAD, false);
      long[] samples = executePhase(pool, sessionArray, lookup, QUERIES_PER_THREAD, true);
      Arrays.sort(samples);
      long p50 = percentile(samples, 0.50);
      long p95 = percentile(samples, 0.95);
      long p99 = percentile(samples, 0.99);
      long max = samples[samples.length - 1];
      return new LatencyReport(label, samples.length, p50, p95, p99, max);
    } finally {
      pool.shutdownNow();
      pool.awaitTermination(5, TimeUnit.SECONDS);
    }
  }

  private static long[] executePhase(
      ExecutorService pool,
      Session[] sessions,
      Function<Session, LootGuardState> lookup,
      int queriesPerThread,
      boolean recordLatencies)
      throws Exception {
    CountDownLatch ready = new CountDownLatch(WORKER_THREADS);
    CountDownLatch start = new CountDownLatch(1);
    long[][] buckets = recordLatencies ? new long[WORKER_THREADS][queriesPerThread] : null;
    List<Future<Integer>> futures = new ArrayList<>(WORKER_THREADS);
    for (int t = 0; t < WORKER_THREADS; t++) {
      int workerId = t;
      long[] workerSamples = recordLatencies ? buckets[t] : null;
      futures.add(
          pool.submit(
              () ->
                  runQueryWorker(
                      ready, start, sessions, lookup, workerId, queriesPerThread, workerSamples)));
    }
    ready.await(10, TimeUnit.SECONDS);
    start.countDown();
    int sink = 0;
    for (Future<Integer> future : futures) {
      sink ^= future.get(30, TimeUnit.SECONDS);
    }
    if (sink == Integer.MIN_VALUE) {
      System.out.print("");
    }
    if (!recordLatencies) {
      return new long[0];
    }
    long[] merged = new long[WORKER_THREADS * queriesPerThread];
    for (int t = 0; t < WORKER_THREADS; t++) {
      System.arraycopy(buckets[t], 0, merged, t * queriesPerThread, queriesPerThread);
    }
    return merged;
  }

  private static int runQueryWorker(
      CountDownLatch ready,
      CountDownLatch start,
      Session[] sessions,
      Function<Session, LootGuardState> lookup,
      int workerId,
      int queriesPerThread,
      long[] workerSamples) {
    ready.countDown();
    awaitLatch(start);
    int mask = sessions.length;
    int offset = (workerId * 29) % mask;
    int sink = 0;
    for (int i = 0; i < queriesPerThread; i++) {
      if ((i & 0xFF) == 0 && i > 0) {
        Thread.yield();
      }
      Session target = sessions[(offset + i) % mask];
      long t0 = System.nanoTime();
      LootGuardState state = lookup.apply(target);
      long elapsed = System.nanoTime() - t0;
      if (state == null) {
        throw new AssertionError("Guard lookup unexpectedly returned null");
      }
      sink += state.hashCode();
      if (workerSamples != null) {
        workerSamples[i] = elapsed;
      }
    }
    return sink;
  }

  private static void printComparison(LatencyReport baseline, LatencyReport guarded) {
    System.out.printf(
        "[L096_LootGuardLockFreeIndexGuardTest] %s (%d ops): p50=%.3fus p95=%.3fus p99=%.3fus max=%.3fus%n",
        baseline.label,
        baseline.count,
        baseline.p50Nanos / 1_000.0,
        baseline.p95Nanos / 1_000.0,
        baseline.p99Nanos / 1_000.0,
        baseline.maxNanos / 1_000.0);
    System.out.printf(
        "[L096_LootGuardLockFreeIndexGuardTest] %s (%d ops): p50=%.3fus p95=%.3fus p99=%.3fus max=%.3fus%n",
        guarded.label,
        guarded.count,
        guarded.p50Nanos / 1_000.0,
        guarded.p95Nanos / 1_000.0,
        guarded.p99Nanos / 1_000.0,
        guarded.maxNanos / 1_000.0);
  }

  private static List<Session> createSessions(int count) {
    List<Session> sessions = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      Session session = newSession("session-" + i);
      session.characterId(10_000 + i);
      session.dungeonRunId("run-" + i);
      session.combatSector("sector-1");
      sessions.add(session);
    }
    return sessions;
  }

  private static Session newSession(String id) {
    return new Session(id, null, Stage.GAME);
  }

  private static long percentile(long[] sorted, double p) {
    int idx = Math.min(sorted.length - 1, Math.max(0, (int) Math.ceil(sorted.length * p) - 1));
    return sorted[idx];
  }

  private static void awaitLatch(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Worker interrupted", interrupted);
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L096_LootGuardLockFreeIndexGuardTest failed: " + message);
    }
  }

  private record LatencyReport(
      String label, int count, long p50Nanos, long p95Nanos, long p99Nanos, long maxNanos) {}
}

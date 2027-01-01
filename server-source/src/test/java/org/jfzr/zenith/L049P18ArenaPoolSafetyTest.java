// 【职责】验证 P18 ArenaPacketPool 代次戳租约、归还清零、并发无泄漏、超时扫描与 RuntimeTelemetry 有界遥测。
// 【上下游】直接测试 org.jfzr.runtime.p18.ArenaPacketPool 与 RuntimeTelemetry，不依赖数据库或网络。
// 【不变量】测试结束后归还全部临时借出槽位，避免污染进程级活跃租借计数；稳态令牌借还 0 字节分配。
// 【修改指南】以 javac + java org.jfzr.zenith.L049P18ArenaPoolSafetyTest 独立运行验证。
package org.jfzr.zenith;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.runtime.p18.ArenaPacketPool;
import org.jfzr.runtime.p18.RuntimeTelemetry;

public final class L049P18ArenaPoolSafetyTest {
  private static final Set<String> EXPECTED_TELEMETRY_KEYS =
      Set.of(
          "source",
          "heap_used_bytes",
          "heap_committed_bytes",
          "gc_phase_samples_total",
          "gc_phase_window",
          "gc_stream_started",
          "gc_pause_p99_ms",
          "anonymous_pool_borrows",
          "anonymous_pool_misses",
          "pool_active_borrowed",
          "pool_double_release_rejected",
          "pool_lease_timeouts",
          "client_largest_virtual_gap");

  public static void main(String[] args) throws Exception {
    testAbaDelayedDoubleReleaseRejected();
    testZeroOnReleaseTokenAndLegacyPaths();
    testConcurrentStressZeroLeakAndZeroAliasing();
    testLeaseTimeoutScanAndDeduplication();
    testRuntimeTelemetryBoundedKeysAndCounters();
    testZeroAllocationTokenHotPath();
    testNullRowRecoveryWithoutSlotLeak();
    testNanoClockFailureRollsBackSlotWithoutExhaustion();
    testLeaseDoubleReleaseRecordsTelemetryWhileCloseStaysIdempotent();
    System.out.println("L049P18ArenaPoolSafetyTest PASS (9/9)");
  }

  private static void testAbaDelayedDoubleReleaseRejected() {
    var pool = new ArenaPacketPool(1, 2, 11);
    long rejectedBefore = ArenaPacketPool.doubleReleaseRejected();

    long tokenA = pool.tryBorrowToken();
    assertTrue(tokenA >= 0L, "tokenA must be non-negative");
    int[][] bufA = pool.bufferOf(tokenA);
    bufA[0][0] = 1111;
    assertTrue(pool.releaseToken(tokenA), "first release of tokenA must succeed");

    long tokenB = pool.tryBorrowToken();
    assertTrue(tokenB >= 0L && tokenB != tokenA, "tokenB must have incremented generation");
    int[][] bufB = pool.bufferOf(tokenB);
    assertTrue(bufB[0][0] == 0, "re-borrowed slot must be zeroed before use");
    bufB[0][0] = 7777;
    bufB[1][10] = 8888;

    assertTrue(!pool.releaseToken(tokenA), "stale tokenA release must be rejected");
    assertTrue(
        pool.rejectedDoubleReleases() == 1L,
        "instance doubleReleaseRejected must increment to 1");
    assertTrue(
        ArenaPacketPool.doubleReleaseRejected() == rejectedBefore + 1L,
        "global doubleReleaseRejected must increment by 1");
    assertTrue(pool.activeLeases() == 1, "active lease count must remain 1 for B");
    assertTrue(pool.tryBorrowToken() == -1L, "pool must remain exhausted while B holds slot");
    expectThrows(IllegalStateException.class, () -> pool.bufferOf(tokenA));

    int[][] stillB = pool.bufferOf(tokenB);
    assertTrue(stillB[0][0] == 7777 && stillB[1][10] == 8888, "B data must remain intact");
    assertTrue(pool.releaseToken(tokenB), "valid release of tokenB must succeed");
    assertTrue(pool.activeLeases() == 0, "active lease count must return to 0");
  }

  private static void testZeroOnReleaseTokenAndLegacyPaths() {
    var pool = new ArenaPacketPool(1, 3, 11);

    long token1 = pool.tryBorrowToken();
    int[][] b1 = pool.bufferOf(token1);
    fillSentinel(b1, 1111);
    assertTrue(pool.releaseToken(token1), "token1 release must succeed");

    long token2 = pool.tryBorrowToken();
    assertAllZero(pool.bufferOf(token2), "token path re-borrow must be all zero");
    assertTrue(pool.releaseToken(token2), "token2 release must succeed");

    int[][] legacy1 = pool.tryBorrow();
    assertTrue(legacy1 != null, "legacy borrow must succeed");
    fillSentinel(legacy1, 2222);
    pool.release(legacy1);

    int[][] legacy2 = pool.tryBorrow();
    assertTrue(legacy2 != null, "legacy re-borrow must succeed");
    assertAllZero(legacy2, "legacy path re-borrow must be all zero");
    pool.release(legacy2);
    assertTrue(pool.activeLeases() == 0, "active leases must be 0 after legacy release");
  }

  private static void testConcurrentStressZeroLeakAndZeroAliasing() throws Exception {
    int threads = 16;
    int iterationsPerThread = 10_000;
    var pool = new ArenaPacketPool(32, 2, 11);
    var startGate = new CountDownLatch(1);
    var totalBorrowed = new AtomicLong();
    var totalReturned = new AtomicLong();
    var staleRejected = new AtomicLong();

    try (ExecutorService exec = Executors.newFixedThreadPool(threads)) {
      List<Future<?>> futures = new ArrayList<>(threads);
      for (int t = 0; t < threads; t++) {
        int workerId = t + 1;
        futures.add(
            exec.submit(
                () ->
                    runStressWorker(
                        pool,
                        workerId,
                        iterationsPerThread,
                        startGate,
                        totalBorrowed,
                        totalReturned,
                        staleRejected)));
      }
      startGate.countDown();
      for (Future<?> f : futures) {
        f.get();
      }
    }

    assertTrue(
        totalBorrowed.get() == (long) threads * iterationsPerThread,
        "all borrow attempts must complete");
    assertTrue(
        totalReturned.get() == totalBorrowed.get(),
        "totalReturned must equal totalBorrowed");
    assertTrue(pool.activeLeases() == 0, "activeLeases must be 0 after stress test");
    assertTrue(staleRejected.get() > 0L, "stale double release rejections must be exercised");
    assertTrue(
        pool.rejectedDoubleReleases() == staleRejected.get(),
        "rejectedDoubleReleases counter must match rejected count");
  }

  private static void runStressWorker(
      ArenaPacketPool pool,
      int workerId,
      int iterations,
      CountDownLatch startGate,
      AtomicLong totalBorrowed,
      AtomicLong totalReturned,
      AtomicLong staleRejected) {
    try {
      startGate.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted", e);
    }
    long previousToken = -1L;
    for (int i = 0; i < iterations; i++) {
      long token = pool.tryBorrowToken();
      while (token < 0L) {
        Thread.onSpinWait();
        token = pool.tryBorrowToken();
      }
      totalBorrowed.incrementAndGet();
      int[][] buf = pool.bufferOf(token);
      if (buf[0][0] != 0 || buf[1][10] != 0) {
        throw new AssertionError("dirty buffer observed on borrow");
      }
      int marker = (workerId << 16) ^ i;
      buf[0][0] = marker;
      buf[1][10] = ~marker;
      if (previousToken >= 0L && (i & 31) == 0) {
        if (pool.releaseToken(previousToken)) {
          throw new AssertionError("stale token unexpectedly released");
        }
        staleRejected.incrementAndGet();
      }
      if (buf[0][0] != marker || buf[1][10] != ~marker) {
        throw new AssertionError("aliased buffer corruption detected");
      }
      if (!pool.releaseToken(token)) {
        throw new AssertionError("valid token release failed");
      }
      totalReturned.incrementAndGet();
      previousToken = token;
    }
  }

  private static void testLeaseTimeoutScanAndDeduplication() {
    var fakeClock = new AtomicLong(1_000_000L);
    var pool = new ArenaPacketPool(2, 2, 11, fakeClock::get);
    long globalTimeoutsBefore = ArenaPacketPool.leaseTimeouts();

    long token = pool.tryBorrowToken();
    try {
      assertTrue(token >= 0L, "borrow must succeed");
      assertTrue(pool.scanExpiredLeases(500L) == 0, "fresh lease must not be expired");

      fakeClock.addAndGet(500L);
      assertTrue(pool.scanExpiredLeases(500L) == 0, "boundary == timeout must not be expired");

      fakeClock.addAndGet(1L);
      assertTrue(pool.scanExpiredLeases(500L) == 1, "lease past timeout must be detected");
      assertTrue(pool.expiredLeaseCount() == 1L, "instance timeout count must be 1");
      assertTrue(
          ArenaPacketPool.leaseTimeouts() == globalTimeoutsBefore + 1L,
          "global leaseTimeouts must increment by 1");

      assertTrue(pool.scanExpiredLeases(500L) == 1, "second scan still sees 1 expired slot");
      assertTrue(pool.expiredLeaseCount() == 1L, "timeout counter must not double-count same lease");
      assertTrue(
          ArenaPacketPool.leaseTimeouts() == globalTimeoutsBefore + 1L,
          "global leaseTimeouts must not double-count same lease");
      assertTrue(pool.activeLeases() == 1, "scanner must not forcibly reclaim active lease");
    } finally {
      assertTrue(pool.releaseToken(token), "leaked slot must still release cleanly");
    }

    assertTrue(pool.scanExpiredLeases(500L) == 0, "no expired leases after release");
  }

  private static void testRuntimeTelemetryBoundedKeysAndCounters() {
    var before = RuntimeTelemetry.snapshot();
    assertTrue(
        before.keySet().equals(EXPECTED_TELEMETRY_KEYS),
        "telemetry keys must match exact bounded constant set: " + before.keySet());

    var fakeClock = new AtomicLong(10_000L);
    var pool = new ArenaPacketPool(2, 2, 11, fakeClock::get);
    long activeBefore = ((Number) before.get("pool_active_borrowed")).longValue();
    long rejectedBefore = ((Number) before.get("pool_double_release_rejected")).longValue();
    long timeoutsBefore = ((Number) before.get("pool_lease_timeouts")).longValue();

    long token = pool.tryBorrowToken();
    try {
      var during = RuntimeTelemetry.snapshot();
      assertTrue(
          ((Number) during.get("pool_active_borrowed")).longValue() == activeBefore + 1L,
          "telemetry pool_active_borrowed must reflect live borrow");
      fakeClock.addAndGet(1_000L);
      pool.scanExpiredLeases(100L);
      pool.releaseToken(-1L);
    } finally {
      pool.releaseToken(token);
    }

    var after = RuntimeTelemetry.snapshot();
    assertTrue(
        after.keySet().equals(EXPECTED_TELEMETRY_KEYS),
        "telemetry keys must stay strictly bounded after operations");
    assertTrue(
        ((Number) after.get("pool_active_borrowed")).longValue() == activeBefore,
        "telemetry pool_active_borrowed must return to baseline");
    assertTrue(
        ((Number) after.get("pool_double_release_rejected")).longValue() == rejectedBefore + 1L,
        "telemetry pool_double_release_rejected must increment");
    assertTrue(
        ((Number) after.get("pool_lease_timeouts")).longValue() == timeoutsBefore + 1L,
        "telemetry pool_lease_timeouts must increment");
  }

  private static void testZeroAllocationTokenHotPath() {
    var pool = new ArenaPacketPool(4, 2, 11);
    var bean = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    bean.setThreadAllocatedMemoryEnabled(true);
    long tid = Thread.currentThread().threadId();

    recycleTokens(pool, 15_000);
    bean.getThreadAllocatedBytes(tid);
    long before = bean.getThreadAllocatedBytes(tid);
    long sum = recycleTokens(pool, 1_000);
    long allocated = bean.getThreadAllocatedBytes(tid) - before;
    assertTrue(
        sum == 499_500L && allocated == 0L,
        "token hot path must allocate 0 bytes; sum=" + sum + " allocated=" + allocated);
  }

  private static void testNullRowRecoveryWithoutSlotLeak() {
    var pool = new ArenaPacketPool(1, 3, 11);
    long token1 = pool.tryBorrowToken();
    assertTrue(token1 >= 0L, "initial borrow must succeed");
    int[][] buf1 = pool.bufferOf(token1);
    buf1[0] = null;
    buf1[1][5] = 4242;
    buf1[2][10] = 9999;

    assertTrue(pool.releaseToken(token1), "release with null row must succeed without NPE");
    assertTrue(pool.activeLeases() == 0, "activeLeases must return to 0 after null-row release");

    long token2 = pool.tryBorrowToken();
    assertTrue(token2 >= 0L, "slot must remain borrowable after null-row release");
    try {
      int[][] buf2 = pool.bufferOf(token2);
      assertTrue(buf2.length == 3, "track count must be preserved");
      for (int i = 0; i < buf2.length; i++) {
        assertTrue(buf2[i] != null && buf2[i].length == 11, "rebuilt row must have 11 fields");
      }
      assertAllZero(buf2, "re-borrowed buffer after null-row recovery must be all zero");
    } finally {
      assertTrue(pool.releaseToken(token2), "re-borrowed slot must release cleanly");
    }
    assertTrue(pool.activeLeases() == 0, "activeLeases must be 0 after cleanup");
  }

  private static void testNanoClockFailureRollsBackSlotWithoutExhaustion() {
    var failClock = new AtomicBoolean(true);
    var tick = new AtomicLong(1_000L);
    var pool =
        new ArenaPacketPool(
            2,
            2,
            11,
            () -> {
              if (failClock.get()) {
                throw new IllegalStateException("clock unavailable");
              }
              return tick.addAndGet(10L);
            });

    for (int i = 0; i < 4; i++) {
      expectThrows(IllegalStateException.class, pool::tryBorrowToken);
      expectThrows(IllegalStateException.class, pool::tryBorrow);
      expectThrows(IllegalStateException.class, pool::tryBorrowLease);
    }
    assertTrue(pool.activeLeases() == 0, "activeLeases must stay 0 after clock failures");

    failClock.set(false);
    long token = pool.tryBorrowToken();
    ArenaPacketPool.Lease lease = pool.tryBorrowLease();
    assertTrue(token >= 0L && lease != null, "full pool capacity must remain available");
    assertTrue(pool.activeLeases() == 2, "both slots must be active after recovery");
    try {
      assertTrue(pool.tryBorrowToken() == -1L, "pool should now be at full capacity");
    } finally {
      pool.releaseToken(token);
      pool.release(lease);
    }
    assertTrue(pool.activeLeases() == 0, "activeLeases must return to 0 after release");
  }

  private static void testLeaseDoubleReleaseRecordsTelemetryWhileCloseStaysIdempotent() {
    var pool = new ArenaPacketPool(1, 2, 11);
    long globalBefore = ArenaPacketPool.doubleReleaseRejected();
    long telemetryBefore =
        ((Number) RuntimeTelemetry.snapshot().get("pool_double_release_rejected")).longValue();

    ArenaPacketPool.Lease lease = pool.tryBorrowLease();
    assertTrue(lease != null, "lease borrow must succeed");
    pool.release(lease);
    expectThrows(IllegalStateException.class, () -> pool.release(lease));

    long telemetryAfterRelease =
        ((Number) RuntimeTelemetry.snapshot().get("pool_double_release_rejected")).longValue();
    assertTrue(pool.rejectedDoubleReleases() == 1L, "instance rejected count must be 1");
    assertTrue(
        ArenaPacketPool.doubleReleaseRejected() == globalBefore + 1L,
        "global rejected count must increment by 1");
    assertTrue(
        telemetryAfterRelease == telemetryBefore + 1L,
        "telemetry pool_double_release_rejected must increment by 1");

    ArenaPacketPool.Lease closeable = pool.tryBorrowLease();
    assertTrue(closeable != null, "second lease borrow must succeed");
    closeable.close();
    closeable.close();

    long telemetryAfterClose =
        ((Number) RuntimeTelemetry.snapshot().get("pool_double_release_rejected")).longValue();
    assertTrue(
        pool.rejectedDoubleReleases() == 1L
            && ArenaPacketPool.doubleReleaseRejected() == globalBefore + 1L
            && telemetryAfterClose == telemetryBefore + 1L,
        "repeated Lease.close() must remain idempotent without incrementing rejection counters");
    assertTrue(pool.activeLeases() == 0, "activeLeases must be 0 after idempotent close");
  }

  private static long recycleTokens(ArenaPacketPool pool, int frames) {
    long sum = 0L;
    for (int i = 0; i < frames; i++) {
      long token = pool.tryBorrowToken();
      if (token < 0L) {
        throw new AssertionError("pool empty");
      }
      int[][] buf = pool.bufferOf(token);
      buf[0][5] = i;
      sum += buf[0][5];
      if (!pool.releaseToken(token)) {
        throw new AssertionError("token release failed");
      }
    }
    return sum;
  }

  private static void fillSentinel(int[][] block, int value) {
    for (int[] track : block) {
      for (int i = 0; i < track.length; i++) {
        track[i] = value;
      }
    }
  }

  private static void assertAllZero(int[][] block, String message) {
    for (int[] track : block) {
      for (int v : track) {
        if (v != 0) {
          throw new AssertionError(message + " (found " + v + ")");
        }
      }
    }
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void expectThrows(Class<? extends Throwable> type, Runnable action) {
    try {
      action.run();
    } catch (Throwable t) {
      if (type.isInstance(t)) {
        return;
      }
      throw new AssertionError("unexpected exception " + t, t);
    }
    throw new AssertionError("expected " + type.getSimpleName());
  }
}

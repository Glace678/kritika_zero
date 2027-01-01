// 【职责】实弹门禁验证 L098_ZeroAllocScrubbedEpochGuard 零分配、原地清零与拒收遥测，并记录主干 Lease 基线缺陷。
// 【上下游】测试 L098_ZeroAllocScrubbedEpochGuard、旧两套 L098 胶囊及主干 ArenaPacketPool，不触碰数据库与网络。
// 【线程/不变量】纯内存门禁；所有借出槽位测试后全量归还；断言失败即抛出 AssertionError 以非零退出码阻断。
// 【验证入口】python3 server-source/build.py 后执行 java -cp server-source/build/classes org.jfzr.loadlab.L098_ZeroAllocAndScrubContractTest。
package org.jfzr.loadlab;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.redteam.guards.L098_ArenaPacketPoolEpochGuard;
import org.jfzr.redteam.guards.L098_ArenaPacketPoolEpochGuard_PR1276;
import org.jfzr.redteam.guards.L098_ZeroAllocScrubbedEpochGuard;
import org.jfzr.runtime.p18.ArenaPacketPool;

public final class L098_ZeroAllocAndScrubContractTest {
  private static final int TRACKS = 2;
  private static final int FIELDS = 11;
  private static final int TOTAL_ELEMENTS = TRACKS * FIELDS;
  private static final int WARMUP_FRAMES = 20_000;
  private static final int MEASURE_FRAMES = 1_000;

  private L098_ZeroAllocAndScrubContractTest() {}

  public static void main(String[] args) throws Exception {
    int guardDirtyNonZero = verifyGuardZeroDirtyScrub();
    int legacyEpochDirty = measureLegacyEpochGuardDirty();
    int legacyPr1276Dirty = measureLegacyPr1276GuardDirty();

    long guardAllocCap8 = measureGuardSteadyAlloc(8);
    long guardAllocCap512 = measureGuardSteadyAlloc(512);
    long guardAllocBytes = guardAllocCap8 + guardAllocCap512;

    long[] rejectResult = verifyGuardInterceptionAndTelemetry();
    long guardRejectedDelta = rejectResult[0];
    long attackCount = rejectResult[1];

    verifyGuardConcurrentStress();
    verifyGuardFixedTelemetryBinding();

    long tokenAllocBytes = measureMainlineTokenSteadyAlloc();
    long leaseAllocBytes = measureMainlineLeaseSteadyAlloc();
    long[] leaseTelemetryDeltas = verifyMainlineLeaseDoubleReleaseBlindSpot();

    System.out.println(
        "L098_ZERO_ALLOC_SCRUB_CONTRACT_PASS"
            + " guardAllocBytes=" + guardAllocBytes
            + " guardAllocCap8=" + guardAllocCap8
            + " guardAllocCap512=" + guardAllocCap512
            + " guardDirtyNonZero=" + guardDirtyNonZero
            + " nonZeroAfterRelease=" + guardDirtyNonZero
            + " guardRejectedDelta=" + guardRejectedDelta
            + " attackCount=" + attackCount
            + " token_1000_bytes=" + tokenAllocBytes
            + " lease_1000_bytes=" + leaseAllocBytes
            + " leaseDoubleReleaseInstRejDelta=" + leaseTelemetryDeltas[0]
            + " leaseDoubleReleaseGlobalRejDelta=" + leaseTelemetryDeltas[1]
            + " legacyEpochGuardDirty=" + legacyEpochDirty + "/" + TOTAL_ELEMENTS
            + " legacyPr1276GuardDirty=" + legacyPr1276Dirty + "/" + TOTAL_ELEMENTS);
  }

  private static int verifyGuardZeroDirtyScrub() {
    var guard = new L098_ZeroAllocScrubbedEpochGuard(1, TRACKS, FIELDS);
    long token1 = guard.tryBorrowToken();
    assertTrue(token1 > L098_ZeroAllocScrubbedEpochGuard.INVALID_TOKEN, "initial borrow failed");
    int[][] buf1 = guard.bufferOf(token1);
    int[] row0Ref = buf1[0];
    fillNonZero(buf1, 0x1357_2468);
    assertTrue(countNonZero(buf1) == TOTAL_ELEMENTS, "expected all 22 elements non-zero");
    assertTrue(guard.releaseToken(token1), "valid release must succeed");

    long token2 = guard.tryBorrowToken();
    assertTrue(token2 > L098_ZeroAllocScrubbedEpochGuard.INVALID_TOKEN, "re-borrow failed");
    assertTrue(token2 != token1, "epoch must advance across generations");
    int[][] buf2 = guard.bufferOf(token2);
    assertTrue(buf2 == buf1 && buf2[0] == row0Ref, "in-place scrub must preserve array references");
    int nonZeroAfterRelease = countNonZero(buf2);
    assertTrue(nonZeroAfterRelease == 0, "dirty elements remained after release: " + nonZeroAfterRelease);
    assertTrue(guard.releaseToken(token2), "second release must succeed");
    assertTrue(guard.activeBorrowed() == 0L, "activeBorrowed must return to 0");
    return nonZeroAfterRelease;
  }

  private static int measureLegacyEpochGuardDirty() {
    var legacy = new L098_ArenaPacketPoolEpochGuard(1, TRACKS, FIELDS);
    long t1 = legacy.tryBorrowLease();
    fillNonZero(legacy.bufferOf(t1), 0x2468_1357);
    assertTrue(legacy.tryReleaseLease(t1), "legacy epoch guard release failed");
    long t2 = legacy.tryBorrowLease();
    int dirty = countNonZero(legacy.bufferOf(t2));
    assertTrue(legacy.tryReleaseLease(t2), "legacy epoch guard second release failed");
    assertTrue(dirty == TOTAL_ELEMENTS, "expected legacy epoch guard 22/22 dirty, got " + dirty);
    return dirty;
  }

  private static int measureLegacyPr1276GuardDirty() {
    var legacy = new L098_ArenaPacketPoolEpochGuard_PR1276(1, TRACKS, FIELDS);
    long t1 = legacy.tryBorrow();
    fillNonZero(legacy.bufferFor(t1), 0x3579_2468);
    assertTrue(legacy.release(t1), "legacy PR1276 guard release failed");
    long t2 = legacy.tryBorrow();
    int dirty = countNonZero(legacy.bufferFor(t2));
    assertTrue(legacy.release(t2), "legacy PR1276 guard second release failed");
    assertTrue(dirty == TOTAL_ELEMENTS, "expected legacy PR1276 guard 22/22 dirty, got " + dirty);
    return dirty;
  }

  private static long measureGuardSteadyAlloc(int capacity) {
    var guard = new L098_ZeroAllocScrubbedEpochGuard(capacity, TRACKS, FIELDS);
    var bean = allocatedMemoryBean();
    long tid = Thread.currentThread().threadId();

    recycleGuard(guard, WARMUP_FRAMES);
    bean.getThreadAllocatedBytes(tid);
    long before = bean.getThreadAllocatedBytes(tid);
    long sum = recycleGuard(guard, MEASURE_FRAMES);
    long allocated = bean.getThreadAllocatedBytes(tid) - before;

    assertTrue(sum == expectedFrameSum(MEASURE_FRAMES), "unexpected checksum: " + sum);
    assertTrue(
        allocated == 0L,
        "L098_ZeroAllocScrubbedEpochGuard allocated bytes=" + allocated + " for cap=" + capacity);
    assertTrue(guard.activeBorrowed() == 0L, "guard activeBorrowed leak after steady loop");
    return allocated;
  }

  private static long recycleGuard(L098_ZeroAllocScrubbedEpochGuard guard, int frames) {
    long sum = 0L;
    for (int i = 0; i < frames; i++) {
      long token = guard.tryBorrowToken();
      if (token == L098_ZeroAllocScrubbedEpochGuard.INVALID_TOKEN) {
        throw new AssertionError("guard pool unexpectedly exhausted");
      }
      int[][] buf = guard.bufferOf(token);
      buf[0][5] = i;
      sum += buf[0][5];
      if (!guard.releaseToken(token)) {
        throw new AssertionError("guard releaseToken failed");
      }
    }
    return sum;
  }

  private static long[] verifyGuardInterceptionAndTelemetry() {
    var guard = new L098_ZeroAllocScrubbedEpochGuard(1, TRACKS, FIELDS);
    long rejectedBefore = guard.rejectedReleases();
    long attacks = 0L;

    // 1. Invalid tokens: zero, negative, out-of-range slot, zero epoch.
    long[] invalidTokens = new long[] {0L, -1L, (1L << 16) | 99L, 1L};
    for (long bad : invalidTokens) {
      attacks++;
      assertTrue(!guard.releaseToken(bad), "invalid token must be rejected: " + bad);
    }

    // 2. Same-generation duplicate release (slot idle).
    long gen1 = guard.tryBorrowToken();
    assertTrue(guard.releaseToken(gen1), "gen1 initial release must succeed");
    attacks++;
    assertTrue(!guard.releaseToken(gen1), "same-gen double release must be rejected");

    // 3. Cross-generation ABA attack while gen2 holds the same slot.
    long gen2 = guard.tryBorrowToken();
    assertTrue(
        L098_ZeroAllocScrubbedEpochGuard.slotIndexOf(gen2)
                == L098_ZeroAllocScrubbedEpochGuard.slotIndexOf(gen1)
            && L098_ZeroAllocScrubbedEpochGuard.epochOf(gen2)
                == L098_ZeroAllocScrubbedEpochGuard.epochOf(gen1) + 1L,
        "gen2 must reuse gen1 slot with incremented epoch");
    int[][] activeBuf = guard.bufferOf(gen2);
    activeBuf[0][0] = 0x55AA_1234;
    activeBuf[1][10] = 0x77CC_9876;

    for (int i = 0; i < 5; i++) {
      attacks++;
      assertTrue(!guard.releaseToken(gen1), "cross-gen ABA release must be rejected");
    }
    assertTrue(
        guard.tryBorrowToken() == L098_ZeroAllocScrubbedEpochGuard.INVALID_TOKEN,
        "pool must remain exhausted while gen2 holds sole slot");
    assertTrue(activeBuf[0][0] == 0x55AA_1234 && activeBuf[1][10] == 0x77CC_9876, "active holder corrupted");
    expectIllegalState(() -> guard.bufferOf(gen1));
    assertTrue(guard.releaseToken(gen2), "legitimate gen2 release must succeed");

    // 4. Strict release path must also count rejections.
    attacks++;
    expectIllegalState(() -> guard.releaseTokenStrict(gen2));

    long rejectedDelta = guard.rejectedReleases() - rejectedBefore;
    assertTrue(
        rejectedDelta == attacks,
        "guardRejectedDelta=" + rejectedDelta + " must equal attackCount=" + attacks);
    assertTrue(
        guard.invalidTokenRejected() == invalidTokens.length
            && guard.doubleFreeRejected() == 2L
            && guard.abaRejected() == 5L,
        "rejection breakdown mismatch: invalid="
            + guard.invalidTokenRejected()
            + " doubleFree="
            + guard.doubleFreeRejected()
            + " aba="
            + guard.abaRejected());
    return new long[] {rejectedDelta, attacks};
  }

  private static void verifyGuardConcurrentStress() throws Exception {
    int threads = 16;
    int iterations = 4_000;
    int capacity = 32;
    var guard = new L098_ZeroAllocScrubbedEpochGuard(capacity, TRACKS, FIELDS);
    var gate = new CountDownLatch(1);
    var expectedRejected = new AtomicLong();

    try (ExecutorService exec = Executors.newFixedThreadPool(threads)) {
      List<Future<?>> futures = new ArrayList<>(threads);
      for (int t = 0; t < threads; t++) {
        int workerId = t + 1;
        futures.add(
            exec.submit(
                () -> runConcurrentWorker(guard, workerId, iterations, gate, expectedRejected)));
      }
      gate.countDown();
      for (Future<?> f : futures) {
        f.get();
      }
    }

    assertTrue(guard.activeBorrowed() == 0L, "concurrent stress leaked active slots");
    assertTrue(guard.available() == capacity, "concurrent stress capacity drift");
    assertTrue(
        guard.rejectedReleases() == expectedRejected.get(),
        "concurrent rejected count mismatch: actual="
            + guard.rejectedReleases()
            + " expected="
            + expectedRejected.get());
  }

  private static void runConcurrentWorker(
      L098_ZeroAllocScrubbedEpochGuard guard,
      int workerId,
      int iterations,
      CountDownLatch gate,
      AtomicLong expectedRejected) {
    awaitLatch(gate);
    long staleToken = L098_ZeroAllocScrubbedEpochGuard.INVALID_TOKEN;
    for (int i = 0; i < iterations; i++) {
      long token = guard.tryBorrowToken();
      while (token == L098_ZeroAllocScrubbedEpochGuard.INVALID_TOKEN) {
        Thread.onSpinWait();
        token = guard.tryBorrowToken();
      }
      int[][] buf = guard.bufferOf(token);
      assertTrue(countNonZero(buf) == 0, "dirty buffer observed under concurrency");
      int marker = (workerId << 16) ^ (i + 1);
      buf[0][0] = marker;
      buf[1][10] = ~marker;
      if (staleToken != L098_ZeroAllocScrubbedEpochGuard.INVALID_TOKEN && (i & 15) == 0) {
        assertTrue(!guard.releaseToken(staleToken), "stale token unexpectedly accepted");
        expectedRejected.incrementAndGet();
      }
      assertTrue(buf[0][0] == marker && buf[1][10] == ~marker, "aliasing corruption under concurrency");
      assertTrue(guard.releaseToken(token), "valid concurrent release failed");
      staleToken = token;
    }
  }

  private static void verifyGuardFixedTelemetryBinding() {
    Map<String, Object> unbound = new LinkedHashMap<>();
    L098_ZeroAllocScrubbedEpochGuard.bindTelemetrySource(null);
    L098_ZeroAllocScrubbedEpochGuard.appendFixedTelemetry(unbound);
    assertTrue(
        Long.valueOf(0L).equals(unbound.get(L098_ZeroAllocScrubbedEpochGuard.KEY_DOUBLE_RELEASE_REJECTED)),
        "unbound telemetry must default to 0");

    var guard = new L098_ZeroAllocScrubbedEpochGuard(4, TRACKS, FIELDS);
    L098_ZeroAllocScrubbedEpochGuard.bindTelemetrySource(guard);
    try {
      long t = guard.tryBorrowToken();
      assertTrue(guard.releaseToken(t), "telemetry test release failed");
      assertTrue(!guard.releaseToken(t), "telemetry test double release must fail");
      Map<String, Object> bound = new LinkedHashMap<>();
      L098_ZeroAllocScrubbedEpochGuard.appendFixedTelemetry(bound);
      assertTrue(
          Long.valueOf(4L).equals(bound.get(L098_ZeroAllocScrubbedEpochGuard.KEY_CAPACITY))
              && Long.valueOf(4L).equals(bound.get(L098_ZeroAllocScrubbedEpochGuard.KEY_AVAILABLE))
              && Long.valueOf(0L).equals(bound.get(L098_ZeroAllocScrubbedEpochGuard.KEY_IN_USE))
              && Long.valueOf(1L).equals(bound.get(L098_ZeroAllocScrubbedEpochGuard.KEY_BORROWS))
              && Long.valueOf(1L)
                  .equals(bound.get(L098_ZeroAllocScrubbedEpochGuard.KEY_DOUBLE_RELEASE_REJECTED)),
          "bound fixed telemetry snapshot mismatch: " + bound);
    } finally {
      L098_ZeroAllocScrubbedEpochGuard.bindTelemetrySource(null);
    }
  }

  private static long measureMainlineTokenSteadyAlloc() {
    var pool = new ArenaPacketPool(8, TRACKS, FIELDS);
    var bean = allocatedMemoryBean();
    long tid = Thread.currentThread().threadId();

    recycleMainlineTokens(pool, WARMUP_FRAMES);
    bean.getThreadAllocatedBytes(tid);
    long before = bean.getThreadAllocatedBytes(tid);
    long sum = recycleMainlineTokens(pool, MEASURE_FRAMES);
    long allocated = bean.getThreadAllocatedBytes(tid) - before;

    assertTrue(sum == expectedFrameSum(MEASURE_FRAMES), "mainline token checksum mismatch");
    assertTrue(allocated == 0L, "mainline tryBorrowToken must allocate 0 bytes, got " + allocated);
    return allocated;
  }

  private static long recycleMainlineTokens(ArenaPacketPool pool, int frames) {
    long sum = 0L;
    for (int i = 0; i < frames; i++) {
      long token = pool.tryBorrowToken();
      if (token < 0L) {
        throw new AssertionError("mainline pool empty on token path");
      }
      int[][] buf = pool.bufferOf(token);
      buf[0][5] = i;
      sum += buf[0][5];
      if (!pool.releaseToken(token)) {
        throw new AssertionError("mainline releaseToken failed");
      }
    }
    return sum;
  }

  private static long measureMainlineLeaseSteadyAlloc() {
    var pool = new ArenaPacketPool(8, TRACKS, FIELDS);
    var bean = allocatedMemoryBean();
    long tid = Thread.currentThread().threadId();

    recycleMainlineLeases(pool, WARMUP_FRAMES);
    bean.getThreadAllocatedBytes(tid);
    long before = bean.getThreadAllocatedBytes(tid);
    long sum = recycleMainlineLeases(pool, MEASURE_FRAMES);
    long allocated = bean.getThreadAllocatedBytes(tid) - before;

    assertTrue(sum == expectedFrameSum(MEASURE_FRAMES), "mainline lease checksum mismatch");
    assertTrue(
        allocated > 0L,
        "expected baseline tryBorrowLease() heap allocation defect (>0B), got " + allocated);
    return allocated;
  }

  private static long recycleMainlineLeases(ArenaPacketPool pool, int frames) {
    long sum = 0L;
    for (int i = 0; i < frames; i++) {
      ArenaPacketPool.Lease lease = pool.tryBorrowLease();
      if (lease == null) {
        throw new AssertionError("mainline pool empty on lease path");
      }
      int[][] buf = lease.buffer();
      buf[0][5] = i;
      sum += buf[0][5];
      pool.release(lease);
    }
    return sum;
  }

  private static long[] verifyMainlineLeaseDoubleReleaseBlindSpot() {
    var pool = new ArenaPacketPool(2, TRACKS, FIELDS);
    ArenaPacketPool.Lease lease = pool.tryBorrowLease();
    assertTrue(lease != null, "baseline lease borrow failed");
    pool.release(lease);

    long instBefore = pool.rejectedDoubleReleases();
    long globalBefore = ArenaPacketPool.doubleReleaseRejected();
    expectIllegalState(() -> pool.release(lease));
    long instDelta = pool.rejectedDoubleReleases() - instBefore;
    long globalDelta = ArenaPacketPool.doubleReleaseRejected() - globalBefore;

    assertTrue(
        instDelta == 0L && globalDelta == 0L,
        "expected baseline release(Lease) telemetry blind spot (delta=0), got inst="
            + instDelta
            + " global="
            + globalDelta);
    return new long[] {instDelta, globalDelta};
  }

  private static com.sun.management.ThreadMXBean allocatedMemoryBean() {
    var bean = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    bean.setThreadAllocatedMemoryEnabled(true);
    return bean;
  }

  private static long expectedFrameSum(int frames) {
    return (long) frames * (frames - 1) / 2L;
  }

  private static void fillNonZero(int[][] block, int seed) {
    for (int i = 0; i < block.length; i++) {
      int[] row = block[i];
      for (int j = 0; j < row.length; j++) {
        row[j] = seed + i * 31 + j + 1;
      }
    }
  }

  private static int countNonZero(int[][] block) {
    int nonZero = 0;
    for (int i = 0; i < block.length; i++) {
      int[] row = block[i];
      for (int j = 0; j < row.length; j++) {
        if (row[j] != 0) {
          nonZero++;
        }
      }
    }
    return nonZero;
  }

  private static void awaitLatch(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("worker interrupted", e);
    }
  }

  private static void expectIllegalState(Runnable action) {
    try {
      action.run();
    } catch (IllegalStateException expected) {
      if (expected.getMessage() == null) {
        throw new AssertionError("expected descriptive IllegalStateException message");
      }
      return;
    }
    throw new AssertionError("expected IllegalStateException");
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}

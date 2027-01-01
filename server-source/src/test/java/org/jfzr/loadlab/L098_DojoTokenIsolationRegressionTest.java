// 【职责】实弹回归验证主干 ArenaPacketPool 跨代 ABA 与跨模式劫持缺陷，以及 L098_DojoTokenBridgeGuard 隔离与零分配防线。
// 【上下游】依赖 org.jfzr.runtime.p18.ArenaPacketPool 与 org.jfzr.redteam.guards.L098_DojoTokenBridgeGuard。
// 【线程/不变量】纯内存并发验证，不依赖数据库或网络；所有断言失败直接抛 AssertionError，退出前确保 activeLeases() == 0。
// 【验证入口】编译后执行 java -cp server-source/build/classes org.jfzr.loadlab.L098_DojoTokenIsolationRegressionTest。
package org.jfzr.loadlab;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.redteam.guards.L098_DojoTokenBridgeGuard;
import org.jfzr.runtime.p18.ArenaPacketPool;

public final class L098_DojoTokenIsolationRegressionTest {
  private static final int ABA_ROUNDS = 200;
  private static final int LEASE_HIJACK_ROUNDS = 50;
  private static final int CONCURRENT_PRODUCERS = 32;
  private static final int CONCURRENT_CONSUMERS = 32;
  private static final int TOTAL_HANDOFF_OPS = 1_000_000;
  private static final int TRACKS = 4;
  private static final int FIELDS = 11;

  private L098_DojoTokenIsolationRegressionTest() {}

  private static int verifyBaselineRawCrossGenAba() {
    int bypasses = 0;
    for (int round = 0; round < ABA_ROUNDS; round++) {
      var pool = new ArenaPacketPool(1, TRACKS, FIELDS);
      int[][] staleRef = pool.tryBorrow();
      pool.release(staleRef);
      int[][] activeHolder = pool.tryBorrow();
      int expected = 0x2000_0000 | round;
      activeHolder[0][0] = expected;
      pool.release(staleRef);
      int[][] intruder = pool.tryBorrow();
      if (intruder == activeHolder) {
        intruder[0][0] = 0xDEAD_BEEF;
        if (activeHolder[0][0] != expected) {
          bypasses++;
        }
        pool.release(intruder);
      }
      assertThrowsIllegalState(() -> pool.release(activeHolder));
    }
    assertEquals(ABA_ROUNDS, bypasses, "baseline raw ABA bypass count");
    return bypasses;
  }

  private static int verifyBaselineCrossModeHijackToken() {
    int hijacks = 0;
    for (int round = 0; round < ABA_ROUNDS; round++) {
      var pool = new ArenaPacketPool(1, TRACKS, FIELDS);
      long token = pool.tryBorrowToken();
      int[][] activeBuf = pool.bufferOf(token);
      int magic = 0x3000_0000 | round;
      activeBuf[0][0] = magic;
      pool.release(activeBuf);
      int[][] intruder = pool.tryBorrow();
      if (intruder == activeBuf) {
        hijacks++;
        pool.release(intruder);
      }
      if (pool.releaseToken(token)) {
        throw new AssertionError("baseline token should fail after raw hijack");
      }
    }
    assertEquals(ABA_ROUNDS, hijacks, "baseline cross-mode Token hijack count");
    return hijacks;
  }

  private static int verifyBaselineCrossModeHijackLease() {
    int hijacks = 0;
    for (int round = 0; round < LEASE_HIJACK_ROUNDS; round++) {
      var pool = new ArenaPacketPool(1, TRACKS, FIELDS);
      var lease = pool.tryBorrowLease();
      int[][] activeBuf = lease.buffer();
      activeBuf[0][0] = 0x4000_0000 | round;
      pool.release(activeBuf);
      int[][] intruder = pool.tryBorrow();
      if (intruder == activeBuf) {
        hijacks++;
        pool.release(intruder);
      }
      lease.close();
    }
    assertEquals(LEASE_HIJACK_ROUNDS, hijacks, "baseline cross-mode Lease hijack count");
    return hijacks;
  }

  private static int verifyGuardedTokenChannelAba() {
    int bypasses = 0;
    var pool = new ArenaPacketPool(1, TRACKS, FIELDS);
    var guard = new L098_DojoTokenBridgeGuard(pool, 4);
    for (int round = 0; round < ABA_ROUNDS; round++) {
      long staleToken = guard.borrowGuardedToken();
      guard.bufferOf(staleToken)[0][0] = 0x1100_0000 | round;
      assertTrue(guard.releaseToken(staleToken), "first release of staleToken must succeed");

      long activeToken = guard.borrowGuardedToken();
      int expected = 0x2200_0000 | round;
      int[][] activeBuf = guard.bufferOf(activeToken);
      activeBuf[0][0] = expected;

      if (guard.releaseToken(staleToken)) {
        bypasses++;
      }
      assertEquals(L098_DojoTokenBridgeGuard.INVALID_TOKEN, guard.borrowGuardedToken(), "pool must stay full");
      assertEquals(expected, activeBuf[0][0], "active holder buffer must remain intact");
      assertTrue(guard.releaseToken(activeToken), "activeToken release must succeed");
    }
    assertEquals(0, bypasses, "guarded token channel ABA bypasses");
    assertEquals(0, pool.activeLeases(), "pool activeLeases after guarded token ABA test");
    return bypasses;
  }

  private static int verifyGuardedCrossModeHijackToken() {
    int intercepted = 0;
    var pool = new ArenaPacketPool(1, TRACKS, FIELDS);
    var guard = new L098_DojoTokenBridgeGuard(pool, 4);
    for (int round = 0; round < ABA_ROUNDS; round++) {
      int[][] staleRaw = guard.borrowRaw();
      assertTrue(guard.tryReleaseRaw(staleRaw), "legitimate raw release must succeed");

      long activeToken = guard.borrowGuardedToken();
      int[][] activeBuf = guard.bufferOf(activeToken);
      int expected = 0x5500_0000 | round;
      activeBuf[0][0] = expected;
      assertTrue(guard.isSlotGuarded(L098_DojoTokenBridgeGuard.slotIndexOf(activeToken)), "slot must be guarded");

      if (!guard.tryReleaseRaw(staleRaw)) {
        intercepted++;
      }
      assertThrowsIllegalState(() -> guard.releaseRaw(activeBuf));
      assertEquals(L098_DojoTokenBridgeGuard.INVALID_TOKEN, guard.borrowGuardedToken(), "intruder must be blocked");
      assertEquals(expected, activeBuf[0][0], "active token buffer must remain uncorrupted");
      assertTrue(guard.releaseToken(activeToken), "activeToken release must succeed");
    }
    assertEquals(ABA_ROUNDS, intercepted, "cross-mode Token hijack interceptions");
    assertEquals(0, pool.activeLeases(), "pool activeLeases after Token isolation test");
    return intercepted;
  }

  private static int verifyGuardedCrossModeHijackLease() {
    int intercepted = 0;
    var pool = new ArenaPacketPool(1, TRACKS, FIELDS);
    var guard = new L098_DojoTokenBridgeGuard(pool, 4);
    for (int round = 0; round < LEASE_HIJACK_ROUNDS; round++) {
      int[][] staleRaw = guard.borrowRaw();
      assertTrue(guard.tryReleaseRaw(staleRaw), "legitimate raw release before lease");

      var lease = guard.borrowGuardedLease();
      int[][] activeBuf = lease.buffer();
      int expected = 0x6600_0000 | round;
      activeBuf[0][0] = expected;

      if (!guard.tryReleaseRaw(staleRaw)) {
        intercepted++;
      }
      assertThrowsIllegalState(() -> guard.releaseRaw(activeBuf));
      assertTrue(guard.borrowGuardedLease() == null, "intruder lease must fail while slot held");
      assertEquals(expected, activeBuf[0][0], "active lease buffer must remain intact");
      guard.releaseGuardedLease(lease);
    }
    assertEquals(LEASE_HIJACK_ROUNDS, intercepted, "cross-mode Lease hijack interceptions");
    assertEquals(0, pool.activeLeases(), "pool activeLeases after Lease isolation test");
    return intercepted;
  }

  private static void verifyConcurrent64ThreadHandoff() throws Exception {
    var pool = new ArenaPacketPool(512, TRACKS, FIELDS);
    var guard = new L098_DojoTokenBridgeGuard(pool, 512);
    var produced = new AtomicInteger();
    var consumed = new AtomicInteger();
    var corruptions = new AtomicLong();
    var startGate = new CountDownLatch(1);
    int perProducer = TOTAL_HANDOFF_OPS / CONCURRENT_PRODUCERS;
    int totalExpected = perProducer * CONCURRENT_PRODUCERS;

    try (ExecutorService exec = Executors.newFixedThreadPool(CONCURRENT_PRODUCERS + CONCURRENT_CONSUMERS)) {
      var producers = new ArrayList<Future<?>>();
      var consumers = new ArrayList<Future<?>>();
      for (int p = 0; p < CONCURRENT_PRODUCERS; p++) {
        int pid = p;
        producers.add(exec.submit(() -> runProducer(guard, startGate, pid, perProducer, produced)));
      }
      for (int c = 0; c < CONCURRENT_CONSUMERS; c++) {
        consumers.add(exec.submit(() -> runConsumer(guard, startGate, consumed, corruptions)));
      }
      startGate.countDown();
      for (var f : producers) {
        f.get();
      }
      for (int c = 0; c < CONCURRENT_CONSUMERS; c++) {
        assertTrue(guard.offerToken(L098_DojoTokenBridgeGuard.END_TOKEN, 5, TimeUnit.SECONDS), "offer END_TOKEN");
      }
      for (var f : consumers) {
        f.get();
      }
    }
    assertEquals(totalExpected, produced.get(), "total produced handoffs");
    assertEquals(totalExpected, consumed.get(), "total consumed handoffs");
    assertEquals(0L, corruptions.get(), "64-thread handoff corruptions");
    assertEquals(0, guard.queuedCount(), "queue empty after concurrent handoff");
    assertEquals(0, pool.activeLeases(), "pool activeLeases after 64-thread handoff");
  }

  private static void runProducer(
      L098_DojoTokenBridgeGuard guard,
      CountDownLatch gate,
      int producerId,
      int count,
      AtomicInteger produced) {
    awaitLatch(gate);
    for (int i = 0; i < count; i++) {
      long token = borrowWithSpin(guard);
      int magic = ((producerId + 1) << 20) ^ (i + 1);
      int[][] buf = guard.bufferOf(token);
      buf[0][0] = magic;
      buf[0][1] = ~magic;
      while (!guard.offerToken(token)) {
        Thread.onSpinWait();
      }
      produced.incrementAndGet();
    }
  }

  private static void runConsumer(
      L098_DojoTokenBridgeGuard guard,
      CountDownLatch gate,
      AtomicInteger consumed,
      AtomicLong corruptions) {
    awaitLatch(gate);
    while (true) {
      long token = takeTokenUnchecked(guard);
      if (token == L098_DojoTokenBridgeGuard.END_TOKEN) {
        return;
      }
      int[][] buf = guard.bufferOf(token);
      int magic = buf[0][0];
      if (magic == 0 || buf[0][1] != ~magic) {
        corruptions.incrementAndGet();
      }
      if (!guard.releaseToken(token)) {
        corruptions.incrementAndGet();
      }
      consumed.incrementAndGet();
    }
  }

  private static long borrowWithSpin(L098_DojoTokenBridgeGuard guard) {
    long token = guard.borrowGuardedToken();
    while (token == L098_DojoTokenBridgeGuard.INVALID_TOKEN) {
      Thread.onSpinWait();
      token = guard.borrowGuardedToken();
    }
    return token;
  }

  private static long takeTokenUnchecked(L098_DojoTokenBridgeGuard guard) {
    try {
      return guard.takeToken();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("consumer interrupted", e);
    }
  }

  private static void verifyBackpressureAndAbortDrain() {
    var pool = new ArenaPacketPool(8, TRACKS, FIELDS);
    var guard = new L098_DojoTokenBridgeGuard(pool, 4);
    for (int i = 0; i < 4; i++) {
      long token = guard.borrowGuardedToken();
      assertTrue(token >= 0L, "borrow for queue fill");
      assertTrue(guard.offerToken(token), "offer into non-full queue");
    }
    long overflowToken = guard.borrowGuardedToken();
    assertTrue(!guard.offerToken(overflowToken), "full queue must reject non-blocking");
    assertTrue(guard.releaseToken(overflowToken), "release overflow token");
    assertEquals(1L, guard.queueFullDrops(), "queue full drop counter");

    int drained = guard.drainQueuedTokens();
    assertEquals(4, drained, "abort drain must release all queued tokens");
    assertEquals(0, guard.queuedCount(), "queue empty after drain");
    assertEquals(0, pool.activeLeases(), "activeLeases == 0 after abort drain");

    long[] held = new long[8];
    for (int i = 0; i < 8; i++) {
      held[i] = guard.borrowGuardedToken();
      assertTrue(held[i] >= 0L, "borrow slot " + i);
    }
    assertEquals(L098_DojoTokenBridgeGuard.INVALID_TOKEN, guard.borrowGuardedToken(), "full pool non-blocking");
    for (long token : held) {
      assertTrue(guard.releaseToken(token), "release held token");
    }
    assertEquals(0, pool.activeLeases(), "activeLeases == 0 after exhaustion recovery");
  }

  private static long verifySteadyStateZeroAlloc1000Frames() {
    var pool = new ArenaPacketPool(16, TRACKS, FIELDS);
    var guard = new L098_DojoTokenBridgeGuard(pool, 16);
    var bean = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    bean.setThreadAllocatedMemoryEnabled(true);
    long tid = Thread.currentThread().threadId();

    runSteadyBridgeLoop(guard, 20_000);
    bean.getThreadAllocatedBytes(tid);
    long before = bean.getThreadAllocatedBytes(tid);
    long checksum = runSteadyBridgeLoop(guard, 1_000);
    long allocated = bean.getThreadAllocatedBytes(tid) - before;

    assertTrue(checksum > 0L, "steady checksum must be positive");
    assertEquals(0L, allocated, "steady-state 1000-frame bridge heap allocation bytes");
    assertEquals(0, pool.activeLeases(), "activeLeases == 0 after zero-alloc test");
    return allocated;
  }

  private static long runSteadyBridgeLoop(L098_DojoTokenBridgeGuard guard, int frames) {
    long sum = 0L;
    for (int i = 0; i < frames; i++) {
      long token = guard.borrowGuardedToken();
      if (token == L098_DojoTokenBridgeGuard.INVALID_TOKEN) {
        throw new AssertionError("pool exhausted in steady loop");
      }
      int[][] buf = guard.bufferOf(token);
      buf[0][5] = i + 1;
      if (!guard.offerToken(token)) {
        throw new AssertionError("queue full in steady loop");
      }
      long polled = guard.pollToken();
      sum += guard.bufferOf(polled)[0][5];
      if (!guard.releaseToken(polled)) {
        throw new AssertionError("releaseToken failed in steady loop");
      }
    }
    return sum;
  }

  private static void awaitLatch(CountDownLatch latch) {
    try {
      if (!latch.await(10, TimeUnit.SECONDS)) {
        throw new AssertionError("latch timeout");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("latch interrupted", e);
    }
  }

  private static void assertThrowsIllegalState(Runnable action) {
    try {
      action.run();
    } catch (IllegalStateException expected) {
      return;
    }
    throw new AssertionError("expected IllegalStateException");
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void assertEquals(long expected, long actual, String message) {
    if (expected != actual) {
      throw new AssertionError(message + ": expected=" + expected + " actual=" + actual);
    }
  }

  public static void main(String[] args) throws Exception {
    long startMs = System.currentTimeMillis();
    int baselineRawAba = verifyBaselineRawCrossGenAba();
    int baselineTokenHijack = verifyBaselineCrossModeHijackToken();
    int baselineLeaseHijack = verifyBaselineCrossModeHijackLease();
    int guardedTokenAba = verifyGuardedTokenChannelAba();
    int guardedTokenIntercept = verifyGuardedCrossModeHijackToken();
    int guardedLeaseIntercept = verifyGuardedCrossModeHijackLease();
    verifyConcurrent64ThreadHandoff();
    verifyBackpressureAndAbortDrain();
    long steadyAllocBytes = verifySteadyStateZeroAlloc1000Frames();
    long elapsedMs = System.currentTimeMillis() - startMs;

    System.out.println(
        "L098_DOJO_TOKEN_ISOLATION_PASS"
            + " baselineRawAba=" + baselineRawAba + "/" + ABA_ROUNDS
            + " baselineTokenHijack=" + baselineTokenHijack + "/" + ABA_ROUNDS
            + " baselineLeaseHijack=" + baselineLeaseHijack + "/" + LEASE_HIJACK_ROUNDS
            + " guardedTokenAbaBypass=" + guardedTokenAba + "/" + ABA_ROUNDS
            + " guardedCrossModeTokenIntercept=" + guardedTokenIntercept + "/" + ABA_ROUNDS
            + " guardedCrossModeLeaseIntercept=" + guardedLeaseIntercept + "/" + LEASE_HIJACK_ROUNDS
            + " concurrent64THandoffOps=" + ((TOTAL_HANDOFF_OPS / CONCURRENT_PRODUCERS) * CONCURRENT_PRODUCERS)
            + " concurrentCorruptions=0"
            + " steady1000FramesAllocBytes=" + steadyAllocBytes
            + " activeLeasesAfterRecovery=0"
            + " elapsedMs=" + elapsedMs);
  }
}

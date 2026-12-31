// 【职责】64 线程实弹压测 L098_ArenaPacketPoolEpochGuard：串包、跨代 ABA、同代双释放、耗尽恢复与零分配。
// 【上下游】直接验证 org.jfzr.redteam.guards.L098_ArenaPacketPoolEpochGuard，不触碰任何存量业务或测试文件。
// 【线程/不变量】严格断言 0 串包、0 绕过、0 别名、0 容量漂移、0 字节稳态分配，无死锁超时退出。
// 【验证入口】javac 后运行 java -cp ... org.jfzr.loadlab.L098_ArenaPacketPoolChurnStressTest。
package org.jfzr.loadlab;

import java.lang.management.ManagementFactory;
import java.util.BitSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.redteam.guards.L098_ArenaPacketPoolEpochGuard;

public final class L098_ArenaPacketPoolChurnStressTest_PR1270 {
  private static final int STRESS_THREADS = 64;
  private static final int TOTAL_CHURN_OPS = 1_000_000;
  private static final int CROSS_GEN_ABA_ROUNDS = 200;
  private static final int SAME_GEN_DF_ROUNDS = 100;

  public static void main(String[] args) throws Exception {
    long t0 = System.nanoTime();
    verifyHighFreq64ThreadChurn();
    verifyCrossGenAba200Rounds();
    verifySameGen64ThreadDoubleRelease100Rounds();
    verifyExhaustionBackpressureAndRecovery();
    verifySteadyStateZeroAllocation();
    long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
    System.out.println("L098_STRESS_ALL_PASS elapsedMs=" + elapsedMs);
  }

  private static void verifyHighFreq64ThreadChurn() throws Exception {
    var guard = new L098_ArenaPacketPoolEpochGuard(32, 4, 11);
    int opsPerThread = TOTAL_CHURN_OPS / STRESS_THREADS;
    int remainder = TOTAL_CHURN_OPS % STRESS_THREADS;
    var startGate = new CountDownLatch(1);
    var corruptions = new AtomicLong();
    var completedOps = new AtomicLong();
    try (ExecutorService pool = Executors.newFixedThreadPool(STRESS_THREADS)) {
      Future<?>[] futures = new Future<?>[STRESS_THREADS];
      for (int t = 0; t < STRESS_THREADS; t++) {
        int tid = t + 1;
        int myOps = opsPerThread + (t < remainder ? 1 : 0);
        futures[t] = pool.submit(() -> runChurnWorker(guard, startGate, tid, myOps, corruptions, completedOps));
      }
      startGate.countDown();
      for (Future<?> f : futures) {
        f.get(60, TimeUnit.SECONDS);
      }
    }
    if (completedOps.get() != TOTAL_CHURN_OPS || corruptions.get() != 0L) {
      throw new AssertionError("churn failed: ops=" + completedOps.get() + " corruptions=" + corruptions.get());
    }
    if (guard.activeLeaseCount() != 0L || guard.availableCount() != guard.capacity()) {
      throw new AssertionError("capacity drift after churn: active=" + guard.activeLeaseCount());
    }
    System.out.println(
        "S1_64T_1M_CHURN=PASS ops=" + completedOps.get()
            + " corruptions=" + corruptions.get()
            + " misses=" + guard.misses());
  }

  private static void runChurnWorker(
      L098_ArenaPacketPoolEpochGuard guard,
      CountDownLatch startGate,
      int tid,
      int myOps,
      AtomicLong corruptions,
      AtomicLong completedOps) {
    awaitQuietly(startGate);
    for (int seq = 0; seq < myOps; seq++) {
      long lease = borrowWithSpin(guard);
      int[][] buf = guard.bufferOf(lease);
      int magicA = (tid << 20) ^ seq ^ 0x5A3C19E7;
      int magicB = ~magicA;
      buf[0][0] = magicA;
      buf[0][10] = magicB;
      buf[3][5] = tid;
      if ((seq & 63) == 0) {
        Thread.yield();
      }
      if (buf[0][0] != magicA || buf[0][10] != magicB || buf[3][5] != tid) {
        corruptions.incrementAndGet();
      }
      guard.releaseLease(lease);
      completedOps.incrementAndGet();
    }
  }

  private static long borrowWithSpin(L098_ArenaPacketPoolEpochGuard guard) {
    long lease = guard.tryBorrowLease();
    while (lease == L098_ArenaPacketPoolEpochGuard.INVALID_LEASE) {
      Thread.onSpinWait();
      lease = guard.tryBorrowLease();
    }
    return lease;
  }

  private static void verifyCrossGenAba200Rounds() {
    var guard = new L098_ArenaPacketPoolEpochGuard(1, 2, 11);
    int intercepted = 0;
    int bypasses = 0;
    int uafAliases = 0;
    for (int round = 0; round < CROSS_GEN_ABA_ROUNDS; round++) {
      long staleLease = guard.tryBorrowLease();
      if (staleLease == L098_ArenaPacketPoolEpochGuard.INVALID_LEASE) {
        throw new AssertionError("round " + round + " failed initial borrow");
      }
      guard.bufferOf(staleLease)[0][0] = 0x1000_0000 | round;
      guard.releaseLease(staleLease);

      long activeLease = guard.tryBorrowLease();
      int[][] activeBuf = guard.bufferOf(activeLease);
      int expectedMagic = 0x2000_0000 | round;
      activeBuf[0][0] = expectedMagic;

      if (guard.tryReleaseLease(staleLease)) {
        bypasses++;
      } else {
        intercepted++;
      }
      expectThrows(IllegalStateException.class, () -> guard.release(staleLease));
      expectThrows(IllegalStateException.class, () -> guard.bufferOf(staleLease));

      if (guard.tryBorrowLease() != L098_ArenaPacketPoolEpochGuard.INVALID_LEASE) {
        uafAliases++;
      }
      if (guard.bufferOf(activeLease)[0][0] != expectedMagic) {
        throw new AssertionError("active holder buffer corrupted at round " + round);
      }
      guard.releaseLease(activeLease);
    }
    if (intercepted != CROSS_GEN_ABA_ROUNDS || bypasses != 0 || uafAliases != 0) {
      throw new AssertionError("ABA guard breach: intercepted=" + intercepted + " bypasses=" + bypasses);
    }
    System.out.println(
        "S2_CROSS_GEN_ABA=PASS intercepted=" + intercepted + "/" + CROSS_GEN_ABA_ROUNDS
            + " bypasses=" + bypasses + " uafAliases=" + uafAliases
            + " rejectedReleases=" + guard.rejectedReleases());
  }

  private static void verifySameGen64ThreadDoubleRelease100Rounds() throws Exception {
    var guard = new L098_ArenaPacketPoolEpochGuard(8, 2, 11);
    long totalSucceeded = 0;
    long totalRejected = 0;
    try (ExecutorService pool = Executors.newFixedThreadPool(STRESS_THREADS)) {
      for (int round = 0; round < SAME_GEN_DF_ROUNDS; round++) {
        long lease = guard.tryBorrowLease();
        int[] counts = runDoubleReleaseRound(pool, guard, lease);
        if (counts[0] != 1 || counts[1] != STRESS_THREADS - 1) {
          throw new AssertionError("round " + round + " unexpected counts: " + counts[0] + "/" + counts[1]);
        }
        totalSucceeded += counts[0];
        totalRejected += counts[1];
      }
    }
    verifyNoDuplicateSlotsInQueue(guard);
    System.out.println(
        "S3_SAME_GEN_64T_DF=PASS rounds=" + SAME_GEN_DF_ROUNDS
            + " succeeded=" + totalSucceeded + " rejected=" + totalRejected);
  }

  private static int[] runDoubleReleaseRound(
      ExecutorService pool, L098_ArenaPacketPoolEpochGuard guard, long lease) throws Exception {
    var gate = new CountDownLatch(1);
    var succeeded = new AtomicInteger();
    var rejected = new AtomicInteger();
    Future<?>[] futures = new Future<?>[STRESS_THREADS];
    for (int t = 0; t < STRESS_THREADS; t++) {
      futures[t] = pool.submit(() -> attemptConcurrentRelease(guard, lease, gate, succeeded, rejected));
    }
    gate.countDown();
    for (Future<?> f : futures) {
      f.get(15, TimeUnit.SECONDS);
    }
    return new int[] {succeeded.get(), rejected.get()};
  }

  private static void attemptConcurrentRelease(
      L098_ArenaPacketPoolEpochGuard guard,
      long lease,
      CountDownLatch gate,
      AtomicInteger succeeded,
      AtomicInteger rejected) {
    awaitQuietly(gate);
    try {
      guard.releaseLease(lease);
      succeeded.incrementAndGet();
    } catch (IllegalStateException expected) {
      rejected.incrementAndGet();
    }
  }

  private static void verifyNoDuplicateSlotsInQueue(L098_ArenaPacketPoolEpochGuard guard) {
    int cap = guard.capacity();
    long[] leases = new long[cap];
    BitSet seen = new BitSet(cap);
    for (int i = 0; i < cap; i++) {
      long lease = guard.tryBorrowLease();
      if (lease == L098_ArenaPacketPoolEpochGuard.INVALID_LEASE) {
        throw new AssertionError("pool unexpectedly short at index " + i);
      }
      int slot = L098_ArenaPacketPoolEpochGuard.slotIndexOf(lease);
      if (seen.get(slot)) {
        throw new AssertionError("duplicate slot in free queue: " + slot);
      }
      seen.set(slot);
      leases[i] = lease;
    }
    if (guard.tryBorrowLease() != L098_ArenaPacketPoolEpochGuard.INVALID_LEASE) {
      throw new AssertionError("pool exceeded capacity after double-release stress");
    }
    for (long lease : leases) {
      guard.releaseLease(lease);
    }
  }

  private static void verifyExhaustionBackpressureAndRecovery() {
    int cap = 64;
    var guard = new L098_ArenaPacketPoolEpochGuard(cap, 4, 11);
    long[] round1 = new long[cap];
    for (int i = 0; i < cap; i++) {
      round1[i] = guard.tryBorrowLease();
      if (round1[i] == L098_ArenaPacketPoolEpochGuard.INVALID_LEASE) {
        throw new AssertionError("premature exhaustion at " + i);
      }
    }
    if (guard.activeLeaseCount() != cap || guard.availableCount() != 0) {
      throw new AssertionError("exhausted state mismatch");
    }
    long missesBefore = guard.misses();
    for (int i = 0; i < 128; i++) {
      if (guard.tryBorrowLease() != L098_ArenaPacketPoolEpochGuard.INVALID_LEASE) {
        throw new AssertionError("expected INVALID_LEASE while exhausted");
      }
    }
    if (guard.misses() - missesBefore != 128L) {
      throw new AssertionError("miss counter mismatch");
    }
    for (long lease : round1) {
      guard.releaseLease(lease);
    }
    int drift = guard.capacity() - guard.availableCount();
    if (drift != 0 || guard.activeLeaseCount() != 0L) {
      throw new AssertionError("capacity drift after recovery: " + drift);
    }
    long nextLease = guard.tryBorrowLease();
    if (L098_ArenaPacketPoolEpochGuard.epochOf(nextLease) < 2L) {
      throw new AssertionError("epoch did not advance monotonically after recovery");
    }
    guard.releaseLease(nextLease);
    System.out.println(
        "S4_EXHAUSTION_RECOVERY=PASS capacity=" + cap
            + " drift=" + drift + " missesObserved=128");
  }

  private static void verifySteadyStateZeroAllocation() {
    long bytes8 = measureZeroAllocForCapacity(8);
    long bytes512 = measureZeroAllocForCapacity(512);
    if (bytes8 != 0L || bytes512 != 0L) {
      throw new AssertionError("non-zero steady-state allocation: cap8=" + bytes8 + " cap512=" + bytes512);
    }
    System.out.println(
        "S5_ZERO_ALLOC=PASS bytes_1000_cap8=" + bytes8 + " bytes_1000_cap512=" + bytes512);
  }

  private static long measureZeroAllocForCapacity(int capacity) {
    var guard = new L098_ArenaPacketPoolEpochGuard(capacity, 4, 11);
    var bean = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    bean.setThreadAllocatedMemoryEnabled(true);
    long tid = Thread.currentThread().threadId();
    recycle(guard, 15_000);
    bean.getThreadAllocatedBytes(tid);
    long before = bean.getThreadAllocatedBytes(tid);
    long sum = recycle(guard, 1_000);
    long bytes = bean.getThreadAllocatedBytes(tid) - before;
    if (sum != 499_500L) {
      throw new AssertionError("unexpected recycle checksum: " + sum);
    }
    return bytes;
  }

  private static long recycle(L098_ArenaPacketPoolEpochGuard guard, int frames) {
    long sum = 0L;
    for (int i = 0; i < frames; i++) {
      long lease = guard.tryBorrowLease();
      if (lease == L098_ArenaPacketPoolEpochGuard.INVALID_LEASE) {
        throw new AssertionError("pool empty during recycle");
      }
      int[][] buf = guard.bufferOf(lease);
      buf[0][5] = i;
      sum += buf[0][5];
      guard.releaseLease(lease);
    }
    return sum;
  }

  private static void awaitQuietly(CountDownLatch gate) {
    try {
      gate.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("stress worker interrupted", e);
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

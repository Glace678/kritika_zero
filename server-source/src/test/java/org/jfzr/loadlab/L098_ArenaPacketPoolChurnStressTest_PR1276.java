// 【职责】验证 L098 无锁 O(1) 槽位池在 512 槽位 64 线程高压下的亚毫秒延迟、吞吐与固定键遥测不变量。
// 【上下游】直接测试 org.jfzr.redteam.guards.L098_ArenaPacketPoolEpochGuard_PR1276，不触碰存量网络与池实现。
// 【线程/不变量】64 线程固定执行 1,000,000 次借还并每 50 次采样；耗尽前后 available + in_use == capacity 恒成立。
// 【验证入口】先运行 server-source/build.py，再用 javac/java 执行本类 main 方法。
package org.jfzr.loadlab;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.redteam.guards.L098_ArenaPacketPoolEpochGuard_PR1276;

public final class L098_ArenaPacketPoolChurnStressTest_PR1276 {
  private static final int STRESS_SLOTS = 512;
  private static final int STRESS_TRACKS = 4;
  private static final int STRESS_FIELDS = 11;
  private static final int THREAD_COUNT = 64;
  private static final int TOTAL_OPS = 1_000_000;
  private static final int OPS_PER_THREAD = TOTAL_OPS / THREAD_COUNT;
  private static final int SAMPLE_STRIDE = 50;
  private static final long P99_SUB_MS_LIMIT_NS = 1_000_000L;
  private static final double MIN_THROUGHPUT_OPS_PER_SEC = 500_000.0;

  private static final List<String> EXPECTED_KEYS =
      List.of(
          L098_ArenaPacketPoolEpochGuard_PR1276.KEY_CAPACITY,
          L098_ArenaPacketPoolEpochGuard_PR1276.KEY_AVAILABLE,
          L098_ArenaPacketPoolEpochGuard_PR1276.KEY_IN_USE,
          L098_ArenaPacketPoolEpochGuard_PR1276.KEY_BORROWS,
          L098_ArenaPacketPoolEpochGuard_PR1276.KEY_MISSES,
          L098_ArenaPacketPoolEpochGuard_PR1276.KEY_DOUBLE_FREE_REJECTED,
          L098_ArenaPacketPoolEpochGuard_PR1276.KEY_ABA_REJECTED);

  private static void verifyNonPowerOfTwoCapacities() {
    int[] cases = {1, 3, 5, 300};
    int[] expectedRings = {1, 4, 8, 512};
    for (int i = 0; i < cases.length; i++) {
      int slots = cases[i];
      var guard = new L098_ArenaPacketPoolEpochGuard_PR1276(slots, 2, STRESS_FIELDS);
      assertEquals(slots, guard.capacity(), "logical capacity mismatch");
      assertEquals(expectedRings[i], guard.ringCapacity(), "ring capacity must be power of two");
      long[] tokens = new long[slots];
      for (int s = 0; s < slots; s++) {
        tokens[s] = guard.tryBorrow();
        assertTrue(tokens[s] != L098_ArenaPacketPoolEpochGuard_PR1276.INVALID_TOKEN, "borrow failed");
      }
      assertEquals(L098_ArenaPacketPoolEpochGuard_PR1276.INVALID_TOKEN, guard.tryBorrow(), "must return sentinel when full");
      assertCapacityInvariant(guard.snapshot(), slots, 0, slots);
      assertEquals(1L, guard.snapshot().get(L098_ArenaPacketPoolEpochGuard_PR1276.KEY_MISSES), "misses must increment");
      for (long token : tokens) {
        assertTrue(guard.release(token), "release failed");
      }
      assertCapacityInvariant(guard.snapshot(), slots, slots, 0);
    }
  }

  private static void verifyDoubleFreeAndAbaRejection() throws Exception {
    var guard = new L098_ArenaPacketPoolEpochGuard_PR1276(1, 2, STRESS_FIELDS);
    long t1 = guard.tryBorrow();
    int[][] buf1 = guard.bufferFor(t1);
    buf1[0][5] = 42;
    assertTrue(guard.release(t1), "first release must succeed");
    assertTrue(!guard.release(t1), "second release must be rejected as double free");
    assertEquals(1L, guard.snapshot().get(L098_ArenaPacketPoolEpochGuard_PR1276.KEY_DOUBLE_FREE_REJECTED), "double free count");
    assertEquals(0L, guard.snapshot().get(L098_ArenaPacketPoolEpochGuard_PR1276.KEY_ABA_REJECTED), "aba count before reuse");

    long t2 = guard.tryBorrow();
    assertEquals(L098_ArenaPacketPoolEpochGuard_PR1276.slotIndexOf(t1), L098_ArenaPacketPoolEpochGuard_PR1276.slotIndexOf(t2), "same slot");
    assertTrue(L098_ArenaPacketPoolEpochGuard_PR1276.epochOf(t2) != L098_ArenaPacketPoolEpochGuard_PR1276.epochOf(t1), "epoch must advance");
    assertTrue(!guard.release(t1), "stale token must be rejected as ABA");
    assertEquals(1L, guard.snapshot().get(L098_ArenaPacketPoolEpochGuard_PR1276.KEY_ABA_REJECTED), "aba count after reuse");
    assertEquals(42, guard.bufferFor(t2)[0][5], "active lease buffer must remain accessible");
    expectIllegalState(() -> guard.bufferFor(t1));
    assertTrue(guard.release(t2), "active lease release must succeed");
    verifyConcurrentDoubleRelease(guard);
  }

  private static void verifyConcurrentDoubleRelease(L098_ArenaPacketPoolEpochGuard_PR1276 guard) throws Exception {
    long token = guard.tryBorrow();
    var gate = new CountDownLatch(1);
    var ok = new AtomicInteger();
    var rejected = new AtomicInteger();
    try (ExecutorService exec = Executors.newFixedThreadPool(4)) {
      Runnable worker =
          () -> {
            awaitQuietly(gate);
            if (guard.release(token)) {
              ok.incrementAndGet();
            } else {
              rejected.incrementAndGet();
            }
          };
      Future<?>[] futures = new Future<?>[4];
      for (int i = 0; i < 4; i++) {
        futures[i] = exec.submit(worker);
      }
      gate.countDown();
      for (Future<?> f : futures) {
        f.get();
      }
    }
    assertEquals(1, ok.get(), "exactly one concurrent release must win");
    assertEquals(3, rejected.get(), "remaining concurrent releases must be rejected");
    assertCapacityInvariant(guard.snapshot(), 1, 1, 0);
  }

  private static void verifyExhaustionAndFixedKeyTelemetry() {
    var guard = new L098_ArenaPacketPoolEpochGuard_PR1276(STRESS_SLOTS, STRESS_TRACKS, STRESS_FIELDS);
    Map<String, Long> before = guard.snapshot();
    assertEquals(EXPECTED_KEYS, List.copyOf(before.keySet()), "fixed telemetry keys mismatch");
    assertCapacityInvariant(before, STRESS_SLOTS, STRESS_SLOTS, 0);
    expectUnsupported(() -> before.put("dynamic_tag", 1L));

    long[] held = new long[STRESS_SLOTS];
    for (int i = 0; i < STRESS_SLOTS; i++) {
      held[i] = guard.tryBorrow();
      assertTrue(held[i] != L098_ArenaPacketPoolEpochGuard_PR1276.INVALID_TOKEN, "slot borrow failed");
    }
    for (int i = 0; i < 64; i++) {
      assertEquals(L098_ArenaPacketPoolEpochGuard_PR1276.INVALID_TOKEN, guard.tryBorrow(), "exhausted pool must return sentinel");
    }
    Map<String, Long> exhausted = guard.snapshot();
    assertCapacityInvariant(exhausted, STRESS_SLOTS, 0, STRESS_SLOTS);
    assertEquals(64L, exhausted.get(L098_ArenaPacketPoolEpochGuard_PR1276.KEY_MISSES), "exhaustion misses mismatch");

    for (int i = 0; i < STRESS_SLOTS / 2; i++) {
      assertTrue(guard.release(held[i]), "half release failed");
    }
    assertCapacityInvariant(guard.snapshot(), STRESS_SLOTS, STRESS_SLOTS / 2, STRESS_SLOTS / 2);

    for (int i = STRESS_SLOTS / 2; i < STRESS_SLOTS; i++) {
      assertTrue(guard.release(held[i]), "rest release failed");
    }
    assertCapacityInvariant(guard.snapshot(), STRESS_SLOTS, STRESS_SLOTS, 0);

    var target = new LinkedHashMap<String, Object>();
    L098_ArenaPacketPoolEpochGuard_PR1276.bindTelemetrySource(guard);
    try {
      L098_ArenaPacketPoolEpochGuard_PR1276.appendFixedTelemetry(target);
      assertEquals(7, target.size(), "appended fixed telemetry key count");
      assertEquals((long) STRESS_SLOTS, target.get("anonymous_pool_available"), "appended available");
    } finally {
      L098_ArenaPacketPoolEpochGuard_PR1276.bindTelemetrySource(null);
    }
  }

  private static void runChurnStress512x64() throws Exception {
    runChurnRound(new L098_ArenaPacketPoolEpochGuard_PR1276(STRESS_SLOTS, STRESS_TRACKS, STRESS_FIELDS), 2_000);
    var guard = new L098_ArenaPacketPoolEpochGuard_PR1276(STRESS_SLOTS, STRESS_TRACKS, STRESS_FIELDS);
    long[] samples = runChurnRound(guard, OPS_PER_THREAD);
    Arrays.sort(samples);
    long p50Ns = percentile(samples, 50.0);
    long p99Ns = percentile(samples, 99.0);
    long p999Ns = percentile(samples, 99.9);
    Map<String, Long> snap = guard.snapshot();
    assertCapacityInvariant(snap, STRESS_SLOTS, STRESS_SLOTS, 0);
    assertEquals(0L, snap.get(L098_ArenaPacketPoolEpochGuard_PR1276.KEY_DOUBLE_FREE_REJECTED), "unexpected double free");
    assertEquals(0L, snap.get(L098_ArenaPacketPoolEpochGuard_PR1276.KEY_ABA_REJECTED), "unexpected aba");
    assertEquals(0L, snap.get(L098_ArenaPacketPoolEpochGuard_PR1276.KEY_MISSES), "512 slots with 64 threads must have zero spurious misses");
    assertEquals((long) TOTAL_OPS, snap.get(L098_ArenaPacketPoolEpochGuard_PR1276.KEY_BORROWS), "borrows must equal total ops");
    assertTrue(p99Ns < P99_SUB_MS_LIMIT_NS, "p99 exceeded sub-millisecond baseline: " + (p99Ns / 1000.0) + "us");
    System.out.printf(
        "L098_GUARD_512x64 samples=%d p50=%.2fus p99=%.2fus p999=%.2fus borrows=%d misses=%d available=%d in_use=%d%n",
        samples.length,
        p50Ns / 1000.0,
        p99Ns / 1000.0,
        p999Ns / 1000.0,
        snap.get(L098_ArenaPacketPoolEpochGuard_PR1276.KEY_BORROWS),
        snap.get(L098_ArenaPacketPoolEpochGuard_PR1276.KEY_MISSES),
        snap.get(L098_ArenaPacketPoolEpochGuard_PR1276.KEY_AVAILABLE),
        snap.get(L098_ArenaPacketPoolEpochGuard_PR1276.KEY_IN_USE));
  }

  private static long[] runChurnRound(L098_ArenaPacketPoolEpochGuard_PR1276 guard, int opsPerThread) throws Exception {
    int samplesPerThread = opsPerThread / SAMPLE_STRIDE;
    long[][] perThreadSamples = new long[THREAD_COUNT][samplesPerThread];
    var startGate = new CountDownLatch(1);
    long wallStart;
    try (ExecutorService exec = Executors.newFixedThreadPool(THREAD_COUNT)) {
      Future<?>[] futures = new Future<?>[THREAD_COUNT];
      for (int t = 0; t < THREAD_COUNT; t++) {
        int tid = t;
        futures[t] = exec.submit(() -> executeWorker(guard, startGate, opsPerThread, perThreadSamples[tid], tid));
      }
      wallStart = System.nanoTime();
      startGate.countDown();
      for (Future<?> f : futures) {
        f.get();
      }
    }
    long elapsedNs = Math.max(1L, System.nanoTime() - wallStart);
    double opsPerSec = ((long) THREAD_COUNT * opsPerThread) * 1_000_000_000.0 / elapsedNs;
    if (opsPerThread == OPS_PER_THREAD) {
      assertTrue(opsPerSec >= MIN_THROUGHPUT_OPS_PER_SEC, "throughput collapsed: " + opsPerSec);
      System.out.printf("L098_GUARD_512x64_THROUGHPUT ops=%d elapsedMs=%.2f opsPerSec=%.0f%n",
          TOTAL_OPS, elapsedNs / 1_000_000.0, opsPerSec);
    }
    return flattenSamples(perThreadSamples, samplesPerThread);
  }

  private static void executeWorker(
      L098_ArenaPacketPoolEpochGuard_PR1276 guard,
      CountDownLatch startGate,
      int opsPerThread,
      long[] samples,
      int tid) {
    awaitQuietly(startGate);
    int sampleIdx = 0;
    for (int i = 0; i < opsPerThread; i++) {
      boolean record = (i % SAMPLE_STRIDE == 0) && sampleIdx < samples.length;
      long t0 = record ? System.nanoTime() : 0L;
      long token = guard.tryBorrow();
      if (token != L098_ArenaPacketPoolEpochGuard_PR1276.INVALID_TOKEN) {
        int[][] buf = guard.bufferFor(token);
        buf[0][5] = tid ^ i;
        if (!guard.release(token)) {
          throw new AssertionError("valid token release rejected");
        }
      }
      if (record) {
        samples[sampleIdx++] = System.nanoTime() - t0;
      }
    }
  }

  private static long[] flattenSamples(long[][] perThread, int samplesPerThread) {
    long[] all = new long[perThread.length * samplesPerThread];
    int offset = 0;
    for (long[] row : perThread) {
      System.arraycopy(row, 0, all, offset, samplesPerThread);
      offset += samplesPerThread;
    }
    return all;
  }

  private static long percentile(long[] sorted, double pct) {
    int idx = (int) Math.ceil((pct / 100.0) * sorted.length) - 1;
    return sorted[Math.max(0, Math.min(sorted.length - 1, idx))];
  }

  private static void assertCapacityInvariant(Map<String, Long> snap, long cap, long avail, long inUse) {
    assertEquals(cap, snap.get(L098_ArenaPacketPoolEpochGuard_PR1276.KEY_CAPACITY), "capacity mismatch");
    assertEquals(avail, snap.get(L098_ArenaPacketPoolEpochGuard_PR1276.KEY_AVAILABLE), "available mismatch");
    assertEquals(inUse, snap.get(L098_ArenaPacketPoolEpochGuard_PR1276.KEY_IN_USE), "in_use mismatch");
    assertEquals(cap, avail + inUse, "available + in_use must equal capacity");
  }

  private static void awaitQuietly(CountDownLatch gate) {
    try {
      gate.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("worker interrupted", e);
    }
  }

  private static void expectIllegalState(Runnable action) {
    try {
      action.run();
    } catch (IllegalStateException expected) {
      return;
    }
    throw new AssertionError("expected IllegalStateException");
  }

  private static void expectUnsupported(Runnable action) {
    try {
      action.run();
    } catch (UnsupportedOperationException expected) {
      return;
    }
    throw new AssertionError("expected UnsupportedOperationException");
  }

  private static void assertTrue(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError(msg);
    }
  }

  private static void assertEquals(Object expected, Object actual, String msg) {
    if (expected == null ? actual != null : !expected.equals(actual)) {
      throw new AssertionError(msg + ": expected=" + expected + " actual=" + actual);
    }
  }

  public static void main(String[] args) throws Exception {
    verifyNonPowerOfTwoCapacities();
    verifyDoubleFreeAndAbaRejection();
    verifyExhaustionAndFixedKeyTelemetry();
    runChurnStress512x64();
    System.out.println("L098_ArenaPacketPoolChurnStressTest_PR1276: PASS");
  }
}

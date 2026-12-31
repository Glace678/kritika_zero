// 【职责】针对 L051_ArenaPoolLeakGuard 执行 1,000 轮随机借出中止排空、并发取消竞态与清零回归验证。
// 【上下游】直接测试 L051_ArenaPoolLeakGuard 与 ArenaPacketPool 交互；独立 JVM 入口，不依赖外部数据库或网络。
// 【线程与不变量】并发压测线程在退出前必须全部 join；每轮结束后池内 100% 槽位可重借、activeBorrowed()==0 且元素全为 0。
// 【验证入口】先编译 server.jar，再用 javac --release 21 编译本类并执行 java org.jfzr.redteam.guards.CryptoFrameFuzzTest。
package org.jfzr.redteam.guards;

import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.runtime.p18.ArenaPacketPool;

public final class CryptoFrameFuzzTest {
  private static final int FUZZ_ROUNDS = 1_000;
  private static final int TRACKS = 4;
  private static final int FIELDS = 11;
  private static final int[][] END_SENTINEL = new int[0][];

  public static void main(String[] args) throws Exception {
    verifyProbe7BaselineContrast();
    verifyThousandRoundRandomAbortFuzz();
    verifyConcurrentCancelAndDoubleReleaseRace();
    verifyStaticWiringHelperAndLeakAssertion();
    verifyEdgeCases();
    System.out.println(
        "L051 CryptoFrameFuzzTest PASS: rounds="
            + FUZZ_ROUNDS
            + ", zeroLeak=true, zeroedSlots=true, concurrentRaceSafe=true");
  }

  private static void verifyProbe7BaselineContrast() {
    ArenaPacketPool leakedPool = new ArenaPacketPool(4, 2, FIELDS);
    ArrayBlockingQueue<int[][]> leakedQueue = new ArrayBlockingQueue<>(8);
    for (int i = 0; i < 4; i++) {
      int[][] slot = leakedPool.tryBorrow();
      if (slot == null) {
        throw new AssertionError("expected baseline slot borrow to succeed");
      }
      leakedQueue.offer(slot);
    }
    leakedQueue.clear();
    if (leakedPool.tryBorrow() != null) {
      throw new AssertionError("PROBE-7 baseline should exhaust pool after queue.clear()");
    }

    ArenaPacketPool guardedPool = new ArenaPacketPool(4, 2, FIELDS);
    L051_ArenaPoolLeakGuard guard = new L051_ArenaPoolLeakGuard(guardedPool);
    ArrayBlockingQueue<int[][]> guardedQueue = new ArrayBlockingQueue<>(8);
    for (int i = 0; i < 4; i++) {
      int[][] slot = guard.borrowTracked();
      fillNonZero(slot, 100 + i);
      guardedQueue.offer(slot);
    }
    guardedQueue.offer(END_SENTINEL);
    int recovered = guard.drainAndRelease(guardedQueue, END_SENTINEL);
    if (recovered != 4 || !guardedQueue.isEmpty()) {
      throw new AssertionError("expected 4 recovered slots, got " + recovered);
    }
    guard.assertZeroLeak();
    verifyFullCapacityReborrowAndZeroed(guardedPool, 4);
  }

  private static void verifyThousandRoundRandomAbortFuzz() {
    int capacity = 16;
    ArenaPacketPool pool = new ArenaPacketPool(capacity, TRACKS, FIELDS);
    L051_ArenaPoolLeakGuard guard = new L051_ArenaPoolLeakGuard(pool);
    ArrayBlockingQueue<int[][]> queue = new ArrayBlockingQueue<>(capacity + 4);
    SplittableRandom rng = new SplittableRandom(0x51A7_0051L);

    for (int round = 0; round < FUZZ_ROUNDS; round++) {
      int borrowCount = 1 + rng.nextInt(capacity);
      int sentinelPos = rng.nextInt(borrowCount + 1);
      for (int i = 0; i < borrowCount; i++) {
        if (i == sentinelPos) {
          queue.offer(END_SENTINEL);
        }
        int[][] slot = guard.borrowTracked();
        if (slot == null) {
          throw new AssertionError("unexpected pool exhaustion at round=" + round);
        }
        fillNonZero(slot, round * 31 + i + 1);
        queue.offer(slot);
      }
      if (sentinelPos == borrowCount) {
        queue.offer(END_SENTINEL);
      }
      if (guard.activeBorrowed() != borrowCount) {
        throw new AssertionError("activeBorrowed mismatch at round=" + round);
      }

      int released = guard.drainAndRelease(queue, END_SENTINEL);
      if (released != borrowCount || !queue.isEmpty()) {
        throw new AssertionError(
            "drain mismatch at round=" + round + ": expected=" + borrowCount + " got=" + released);
      }
      if (guard.activeBorrowed() != 0) {
        throw new AssertionError("activeBorrowed not zero after drain at round=" + round);
      }
      guard.assertZeroLeak();
    }

    verifyFullCapacityReborrowAndZeroed(pool, capacity);
  }

  private static void verifyConcurrentCancelAndDoubleReleaseRace() throws Exception {
    int capacity = 16;
    ArenaPacketPool pool = new ArenaPacketPool(capacity, TRACKS, FIELDS);
    L051_ArenaPoolLeakGuard guard = new L051_ArenaPoolLeakGuard(pool);
    ArrayBlockingQueue<int[][]> queue = new ArrayBlockingQueue<>(capacity + 8);
    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      for (int iter = 0; iter < 100; iter++) {
        runSingleConcurrentCancelIteration(guard, queue, executor, capacity, iter);
      }
    } finally {
      executor.shutdownNow();
    }

    // 显式注入重复槽位引用，验证并发二次归还异常不会阻断后续槽位排空。
    int[][] s1 = guard.borrowTracked();
    int[][] s2 = guard.borrowTracked();
    fillNonZero(s1, 777);
    fillNonZero(s2, 888);
    queue.offer(s1);
    queue.offer(s1);
    queue.offer(END_SENTINEL);
    queue.offer(s2);

    long suppressedBefore = guard.suppressedDoubleReleases();
    int released = guard.drainAndRelease(queue, END_SENTINEL);
    if (released != 2) {
      throw new AssertionError("expected 2 unique slots released despite duplicate, got " + released);
    }
    if (guard.suppressedDoubleReleases() != suppressedBefore + 1) {
      throw new AssertionError("expected exactly 1 suppressed double release");
    }
    guard.assertZeroLeak();
    verifyFullCapacityReborrowAndZeroed(pool, capacity);
  }

  private static void runSingleConcurrentCancelIteration(
      L051_ArenaPoolLeakGuard guard,
      ArrayBlockingQueue<int[][]> queue,
      ExecutorService executor,
      int capacity,
      int iter)
      throws Exception {
    AtomicBoolean cancel = new AtomicBoolean(false);
    AtomicReference<Throwable> workerError = new AtomicReference<>();
    CountDownLatch startGate = new CountDownLatch(1);

    for (int i = 0; i < capacity; i++) {
      int[][] slot = guard.borrowTracked();
      fillNonZero(slot, iter * 17 + i + 1);
      queue.offer(slot);
    }

    Future<?> worker =
        executor.submit(
            () -> {
              try {
                startGate.await();
                while (!cancel.get()) {
                  int[][] q = queue.poll();
                  if (q == null || q == END_SENTINEL) {
                    break;
                  }
                  guard.zeroAndRelease(q);
                }
              } catch (Throwable t) {
                workerError.compareAndSet(null, t);
              }
            });

    Future<?> aborter =
        executor.submit(
            () -> {
              try {
                startGate.await();
                cancel.set(true);
                guard.drainAndRelease(queue, END_SENTINEL);
                queue.offer(END_SENTINEL);
              } catch (Throwable t) {
                workerError.compareAndSet(null, t);
              }
            });

    startGate.countDown();
    worker.get();
    aborter.get();
    guard.drainAndRelease(queue, END_SENTINEL);

    if (workerError.get() != null) {
      throw new AssertionError("unexpected concurrent error", workerError.get());
    }
    guard.assertZeroLeak();
  }

  private static void verifyStaticWiringHelperAndLeakAssertion() {
    ArenaPacketPool pool = new ArenaPacketPool(8, TRACKS, FIELDS);
    ArrayBlockingQueue<int[][]> queue = new ArrayBlockingQueue<>(12);
    for (int i = 0; i < 8; i++) {
      int[][] slot = pool.tryBorrow();
      fillNonZero(slot, 900 + i);
      queue.offer(slot);
    }
    queue.offer(END_SENTINEL);

    int released = L051_ArenaPoolLeakGuard.drainAndRelease(pool, queue, END_SENTINEL);
    if (released != 8 || !queue.isEmpty()) {
      throw new AssertionError("static drainAndRelease expected 8, got " + released);
    }
    verifyFullCapacityReborrowAndZeroed(pool, 8);

    L051_ArenaPoolLeakGuard guard = new L051_ArenaPoolLeakGuard(pool);
    int[][] leaked = guard.borrowTracked();
    expectThrows(IllegalStateException.class, guard::assertZeroLeak);
    guard.zeroAndRelease(leaked);
    guard.assertZeroLeak();
  }

  private static void verifyEdgeCases() {
    ArenaPacketPool pool = new ArenaPacketPool(4, 2, FIELDS);
    L051_ArenaPoolLeakGuard guard = new L051_ArenaPoolLeakGuard(pool);
    ArrayBlockingQueue<int[][]> emptyQueue = new ArrayBlockingQueue<>(4);

    if (guard.drainAndRelease(null, END_SENTINEL) != 0) {
      throw new AssertionError("null queue must return 0");
    }
    if (guard.drainAndRelease(emptyQueue, END_SENTINEL) != 0) {
      throw new AssertionError("empty queue must return 0");
    }
    emptyQueue.offer(END_SENTINEL);
    if (guard.drainAndRelease(emptyQueue, END_SENTINEL) != 0) {
      throw new AssertionError("sentinel-only queue must return 0");
    }
    if (L051_ArenaPoolLeakGuard.drainAndRelease(pool, null, END_SENTINEL) != 0) {
      throw new AssertionError("static null queue must return 0");
    }
    expectThrows(IllegalArgumentException.class, () -> guard.zeroAndRelease(null));
    expectThrows(NullPointerException.class, () -> new L051_ArenaPoolLeakGuard(null));
    guard.assertZeroLeak();
  }

  private static void fillNonZero(int[][] block, int seed) {
    for (int r = 0; r < block.length; r++) {
      for (int c = 0; c < block[r].length; c++) {
        int val = (seed + r * 13 + c * 7) | 1;
        block[r][c] = val;
      }
    }
  }

  private static void verifyFullCapacityReborrowAndZeroed(ArenaPacketPool pool, int capacity) {
    List<int[][]> reborrowed = new ArrayList<>(capacity);
    for (int i = 0; i < capacity; i++) {
      int[][] slot = pool.tryBorrow();
      if (slot == null) {
        throw new AssertionError("pool failed full-capacity reborrow at index=" + i);
      }
      assertAllZero(slot);
      reborrowed.add(slot);
    }
    if (pool.tryBorrow() != null) {
      throw new AssertionError("pool should be exhausted after borrowing full capacity");
    }
    for (int[][] slot : reborrowed) {
      pool.release(slot);
    }
  }

  private static void assertAllZero(int[][] block) {
    for (int r = 0; r < block.length; r++) {
      for (int c = 0; c < block[r].length; c++) {
        if (block[r][c] != 0) {
          throw new AssertionError(
              "stale non-zero data found at [" + r + "][" + c + "]=" + block[r][c]);
        }
      }
    }
  }

  private static void expectThrows(Class<? extends Throwable> expected, Runnable action) {
    try {
      action.run();
    } catch (Throwable t) {
      if (expected.isInstance(t)) {
        return;
      }
      throw new AssertionError("unexpected exception: " + t, t);
    }
    throw new AssertionError("expected exception: " + expected.getSimpleName());
  }
}

// 【职责】复现主干无保护排空单槽异常泄漏 9/9 槽位基线，并验证 L098_AbortSafeDrainGuard 零泄漏与 32 线程并发中止压测。
// 【上下游】依赖 org.jfzr.runtime.p18.ArenaPacketPool 与 org.jfzr.redteam.guards.L098_AbortSafeDrainGuard。
// 【线程与不变量】纯内存独立测试，不触碰数据库、网络或真实存档；所有断言失败直接抛出 AssertionError。
// 【验证入口】编译后直接执行 java -ea -cp <classes>:server.jar org.jfzr.loadlab.L098_AbortDrainZeroLeakTest。
package org.jfzr.loadlab;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.redteam.guards.L098_AbortSafeDrainGuard;
import org.jfzr.redteam.guards.L098_AbortSafeDrainGuard.DrainSummary;
import org.jfzr.runtime.p18.ArenaPacketPool;

public final class L098_AbortDrainZeroLeakTest {
  private static final int TRACKS = 4;
  private static final int FIELDS = 11;
  private static final int[][] END_FRAME = new int[0][];
  private static final int CONCURRENT_THREADS = 32;

  private L098_AbortDrainZeroLeakTest() {}

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void dirtyFrame(int[][] block, int seed) {
    block[0][0] = 10_000 + seed;
    block[0][5] = 20_000 + seed;
    block[1][0] = -3_000 - seed;
  }

  private static void verifyBlockZeroed(int[][] slot) {
    for (int[] row : slot) {
      for (int value : row) {
        assertTrue(value == 0, "归还槽位未清零，残留非零值=" + value);
      }
    }
  }

  private static void verifyAllSlotsCleanAndReborrowable(ArenaPacketPool pool) {
    assertTrue(pool.activeLeases() == 0, "期望 activeLeases==0，实际=" + pool.activeLeases());
    List<int[][]> borrowed = new ArrayList<>(pool.capacity());
    for (int i = 0; i < pool.capacity(); i++) {
      int[][] slot = pool.tryBorrow();
      assertTrue(slot != null, "槽位未能全量重借，已借出=" + i + "/" + pool.capacity());
      verifyBlockZeroed(slot);
      borrowed.add(slot);
    }
    assertTrue(pool.tryBorrow() == null, "池已满时不应继续借出");
    for (int[][] slot : borrowed) {
      pool.release(slot);
    }
    assertTrue(pool.activeLeases() == 0, "验证归还后 activeLeases 必须归零");
  }

  private static String verifyS1BaselineUnguardedLeak() {
    var pool = new ArenaPacketPool(16, TRACKS, FIELDS);
    var queue = new ArrayBlockingQueue<int[][]>(16);
    int[][] first = null;
    for (int i = 0; i < 10; i++) {
      int[][] frame = pool.tryBorrow();
      dirtyFrame(frame, i);
      if (i == 0) {
        first = frame;
      }
      queue.offer(frame);
    }
    pool.release(first);
    boolean drainAborted = false;
    try {
      for (int[][] q = queue.poll(); q != null; q = queue.poll()) {
        if (q != END_FRAME) {
          pool.release(q);
        }
      }
    } catch (IllegalStateException ex) {
      drainAborted = true;
    }
    int leaked = pool.activeLeases();
    int remaining = queue.size();
    assertTrue(drainAborted, "基线无保护排空应当因首槽重复释放抛出 IllegalStateException");
    assertTrue(leaked == 9 && remaining == 9, "基线应泄漏 9/9 槽位，实际 leaked=" + leaked + " rem=" + remaining);
    DrainSummary recovered = L098_AbortSafeDrainGuard.drainFrameQueue(queue, END_FRAME, pool);
    assertTrue(recovered.released() == 9 && recovered.rejected() == 0, "胶囊补救应全量回收 9 槽位");
    verifyAllSlotsCleanAndReborrowable(pool);
    return "S1_BASELINE_LEAK=PASS drainAborted=" + drainAborted
        + " leaked=" + leaked + " remaining=" + remaining + " recovered=" + recovered.released();
  }

  private static void runFramePositionCase(String label, int preReleaseIndex) {
    var pool = new ArenaPacketPool(16, TRACKS, FIELDS);
    var queue = new ArrayBlockingQueue<int[][]>(16);
    int[][] target = null;
    queue.offer(END_FRAME);
    for (int i = 0; i < 10; i++) {
      int[][] frame = pool.tryBorrow();
      dirtyFrame(frame, i);
      if (i == preReleaseIndex) {
        target = frame;
      }
      queue.offer(frame);
      if (i == 4) {
        queue.offer(END_FRAME);
      }
    }
    queue.offer(END_FRAME);
    pool.release(target);
    long rejectedBefore = pool.rejectedDoubleReleases();
    DrainSummary summary = L098_AbortSafeDrainGuard.drainFrameQueue(queue, END_FRAME, pool);
    assertTrue(summary.polled() == 13, label + " polled 应为 13，实际=" + summary.polled());
    assertTrue(summary.released() == 9, label + " released 应为 9，实际=" + summary.released());
    assertTrue(summary.skippedSentinels() == 3, label + " skippedSentinels 应为 3");
    assertTrue(summary.rejected() == 1, label + " rejected 应为 1");
    assertTrue(
        pool.rejectedDoubleReleases() - rejectedBefore == 1L,
        label + " 哨兵不得误传给 pool.release，池拒收计数应仅增加 1");
    verifyAllSlotsCleanAndReborrowable(pool);
  }

  private static String verifyS2FramePreReleaseAndSentinels() {
    runFramePositionCase("HEAD", 0);
    runFramePositionCase("MID", 5);
    runFramePositionCase("TAIL", 9);
    return "S2_FRAME_PRE_RELEASE=PASS positions=HEAD,MID,TAIL sentinelsSkipped=3/case activeLeases=0";
  }

  private static void runTokenChannelCase(String label, int preReleaseIndex) {
    var pool = new ArenaPacketPool(16, TRACKS, FIELDS);
    long[] ring = new long[13];
    int write = 0;
    ring[write++] = L098_AbortSafeDrainGuard.END_TOKEN;
    long preReleaseToken = -1L;
    for (int i = 0; i < 10; i++) {
      long token = pool.tryBorrowToken();
      dirtyFrame(pool.bufferOf(token), i);
      if (i == preReleaseIndex) {
        preReleaseToken = token;
      }
      ring[write++] = token;
      if (i == 4) {
        ring[write++] = L098_AbortSafeDrainGuard.END_TOKEN;
      }
    }
    ring[write++] = L098_AbortSafeDrainGuard.END_TOKEN;
    assertTrue(pool.releaseToken(preReleaseToken), label + " 提前释放应成功");
    long rejectedBefore = pool.rejectedDoubleReleases();
    int[] cursor = new int[] {0};
    int limit = write;
    DrainSummary summary =
        L098_AbortSafeDrainGuard.drainTokenChannel(
            () -> cursor[0] < limit ? ring[cursor[0]++] : L098_AbortSafeDrainGuard.EMPTY_TOKEN,
            pool);
    assertTrue(summary.polled() == 13, label + " token polled 应为 13");
    assertTrue(summary.released() == 9, label + " token released 应为 9");
    assertTrue(summary.skippedSentinels() == 3, label + " token skippedSentinels 应为 3");
    assertTrue(summary.rejected() == 1, label + " token rejected 应为 1");
    assertTrue(
        pool.rejectedDoubleReleases() - rejectedBefore == 1L,
        label + " END_TOKEN 哨兵不得误传给 releaseToken");
    verifyAllSlotsCleanAndReborrowable(pool);
  }

  private static String verifyS3TokenChannelAndQueue() {
    runTokenChannelCase("TOKEN_HEAD", 0);
    runTokenChannelCase("TOKEN_MID", 5);
    runTokenChannelCase("TOKEN_TAIL", 9);

    var pool = new ArenaPacketPool(16, TRACKS, FIELDS);
    var queue = new ArrayBlockingQueue<Long>(16);
    long[] borrowed = new long[8];
    for (int i = 0; i < borrowed.length; i++) {
      borrowed[i] = pool.tryBorrowToken();
      dirtyFrame(pool.bufferOf(borrowed[i]), i);
      queue.offer(Long.valueOf(borrowed[i]));
    }
    queue.offer(Long.valueOf(L098_AbortSafeDrainGuard.END_TOKEN));
    assertTrue(pool.releaseToken(borrowed[0]), "首令牌提前释放失败");
    assertTrue(pool.releaseToken(borrowed[4]), "中段令牌提前释放失败");
    assertTrue(pool.releaseToken(borrowed[7]), "尾令牌提前释放失败");
    DrainSummary qSummary = L098_AbortSafeDrainGuard.drainTokenQueue(queue, pool);
    assertTrue(qSummary.polled() == 9 && qSummary.released() == 5, "令牌队列回收计数异常: " + qSummary);
    assertTrue(qSummary.skippedSentinels() == 1 && qSummary.rejected() == 3, "令牌队列哨兵/拒收异常: " + qSummary);
    verifyAllSlotsCleanAndReborrowable(pool);
    return "S3_TOKEN_CHANNEL_QUEUE=PASS rawChannel=HEAD,MID,TAIL blockingQueue=5/8 activeLeases=0";
  }

  private static Thread startStubbornWorker(CountDownLatch releaseBlocker, AtomicInteger interrupts) {
    return Thread.ofPlatform()
        .name("l098-stubborn-worker")
        .start(
            () -> {
              while (releaseBlocker.getCount() > 0) {
                try {
                  releaseBlocker.await(200, TimeUnit.MILLISECONDS);
                } catch (InterruptedException ex) {
                  interrupts.incrementAndGet();
                }
              }
            });
  }

  private static void verifyJoinTimeoutAndCallerInterrupt(ArenaPacketPool pool) throws Exception {
    var queue = new ArrayBlockingQueue<int[][]>(8);
    for (int i = 0; i < 5; i++) {
      int[][] frame = pool.tryBorrow();
      dirtyFrame(frame, i);
      queue.offer(frame);
    }
    var cancelled = new AtomicBoolean(false);
    var releaseBlocker = new CountDownLatch(1);
    var ignoredInterrupts = new AtomicInteger();
    Thread stubbornWorker = startStubbornWorker(releaseBlocker, ignoredInterrupts);

    Thread.currentThread().interrupt();
    DrainSummary summary =
        L098_AbortSafeDrainGuard.abortAndDrainFrames(
            () -> cancelled.set(true), queue, END_FRAME, stubbornWorker, 40L, pool);
    boolean interruptRestored = Thread.interrupted();

    for (int i = 0; i < 3; i++) {
      int[][] frame = pool.tryBorrow();
      dirtyFrame(frame, 100 + i);
      queue.offer(frame);
    }
    DrainSummary timeoutSummary =
        L098_AbortSafeDrainGuard.abortAndDrainFrames(
            () -> cancelled.set(true), queue, END_FRAME, stubbornWorker, 20L, pool);

    releaseBlocker.countDown();
    stubbornWorker.join(1_000L);
    assertTrue(cancelled.get(), "abort 必须先置取消标志");
    assertTrue(interruptRestored, "join 被中断后必须恢复当前线程中断标志");
    assertTrue(summary.released() == 5, "即使 join 被中断仍须排空全部 5 个有效槽位");
    assertTrue(timeoutSummary.released() == 3, "join 超时后仍须排空全部 3 个有效槽位");
    verifyAllSlotsCleanAndReborrowable(pool);
  }

  private static String verifyS4EdgeCasesAndJoinInterrupt() throws Exception {
    var pool = new ArenaPacketPool(8, TRACKS, FIELDS);
    var emptyQueue = new ArrayBlockingQueue<int[][]>(8);
    DrainSummary emptySummary = L098_AbortSafeDrainGuard.drainFrameQueue(emptyQueue, END_FRAME, pool);
    assertTrue(emptySummary.polled() == 0 && emptySummary.released() == 0, "空队列应返回全 0 统计");

    var allInvalidQueue = new ArrayBlockingQueue<Long>(8);
    for (int i = 0; i < 4; i++) {
      long token = pool.tryBorrowToken();
      assertTrue(pool.releaseToken(token), "预释放失败");
      allInvalidQueue.offer(Long.valueOf(token));
    }
    DrainSummary invalidSummary = L098_AbortSafeDrainGuard.drainTokenQueue(allInvalidQueue, pool);
    assertTrue(invalidSummary.released() == 0 && invalidSummary.rejected() == 4, "全失效队列统计异常");
    assertTrue(pool.activeLeases() == 0, "全失效队列排空后 activeLeases 应为 0");

    var genericQueue = new ArrayBlockingQueue<String>(8);
    genericQueue.offer("BAD");
    genericQueue.offer("SENTINEL");
    genericQueue.offer("OK");
    DrainSummary genericSummary =
        L098_AbortSafeDrainGuard.drainObjectQueue(
            genericQueue,
            "SENTINEL",
            item -> {
              if ("BAD".equals(item)) {
                throw new IllegalStateException("simulated slot error");
              }
            });
    assertTrue(
        genericSummary.polled() == 3
            && genericSummary.released() == 1
            && genericSummary.skippedSentinels() == 1
            && genericSummary.rejected() == 1,
        "通用回调隔离统计异常: " + genericSummary);

    verifyJoinTimeoutAndCallerInterrupt(pool);
    return "S4_EDGE_CASES=PASS empty=0 allInvalid=4/4 genericIsolated=1/1 joinInterruptAndTimeout=PASS";
  }

  private static void releaseFrameBestEffort(
      ArenaPacketPool pool, int[][] frame, AtomicInteger raceRejected) {
    try {
      pool.release(frame);
    } catch (IllegalStateException ex) {
      raceRejected.incrementAndGet();
    }
  }

  private static Thread startFrameWorker(
      int round,
      AtomicBoolean cancelled,
      ArrayBlockingQueue<int[][]> queue,
      ArenaPacketPool pool,
      AtomicInteger raceRejected) {
    return Thread.ofVirtual()
        .name("l098-frame-worker-" + round)
        .start(
            () -> {
              try {
                while (!cancelled.get()) {
                  int[][] item = queue.poll(5, TimeUnit.MILLISECONDS);
                  if (item == END_FRAME) {
                    break;
                  }
                  if (item != null) {
                    releaseFrameBestEffort(pool, item, raceRejected);
                  }
                }
              } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
              } finally {
                L098_AbortSafeDrainGuard.drainFrameQueue(queue, END_FRAME, pool);
              }
            });
  }

  private static void runConcurrentFrameAbortRound(ExecutorService executor, int round) throws Exception {
    var pool = new ArenaPacketPool(64, TRACKS, FIELDS);
    var queue = new ArrayBlockingQueue<int[][]>(128);
    var cancelled = new AtomicBoolean(false);
    var startGate = new CountDownLatch(1);
    var doneGate = new CountDownLatch(CONCURRENT_THREADS);
    var errorRef = new AtomicReference<Throwable>();
    var raceRejected = new AtomicInteger();

    List<int[][]> seeded = new ArrayList<>(48);
    for (int i = 0; i < 48; i++) {
      int[][] frame = pool.tryBorrow();
      dirtyFrame(frame, round * 100 + i);
      seeded.add(frame);
      queue.offer(frame);
    }
    Thread worker = startFrameWorker(round, cancelled, queue, pool, raceRejected);

    for (int t = 0; t < CONCURRENT_THREADS; t++) {
      final int tid = t;
      executor.execute(
          () -> {
            try {
              startGate.await();
              if (tid < 8) {
                releaseFrameBestEffort(pool, seeded.get(tid * 5), raceRejected);
              }
              L098_AbortSafeDrainGuard.abortAndDrainFrames(
                  () -> cancelled.set(true), queue, END_FRAME, worker, 500L, pool);
            } catch (Throwable ex) {
              errorRef.compareAndSet(null, ex);
            } finally {
              doneGate.countDown();
            }
          });
    }
    startGate.countDown();
    assertTrue(doneGate.await(15, TimeUnit.SECONDS), "32 线程帧队列并发中止超时");
    worker.join(2_000L);
    assertTrue(errorRef.get() == null, "并发帧中止抛出异常: " + errorRef.get());
    L098_AbortSafeDrainGuard.drainFrameQueue(queue, END_FRAME, pool);
    verifyAllSlotsCleanAndReborrowable(pool);
  }

  private static Thread startTokenWorker(
      int round,
      AtomicBoolean cancelled,
      ArrayBlockingQueue<Long> queue,
      ArenaPacketPool pool) {
    return Thread.ofVirtual()
        .name("l098-token-worker-" + round)
        .start(
            () -> {
              try {
                while (!cancelled.get()) {
                  Long boxed = queue.poll(5, TimeUnit.MILLISECONDS);
                  if (boxed == null) {
                    continue;
                  }
                  long token = boxed.longValue();
                  if (token == L098_AbortSafeDrainGuard.END_TOKEN) {
                    break;
                  }
                  pool.releaseToken(token);
                }
              } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
              } finally {
                L098_AbortSafeDrainGuard.drainTokenQueue(queue, pool);
              }
            });
  }

  private static void runConcurrentTokenAbortRound(ExecutorService executor, int round) throws Exception {
    var pool = new ArenaPacketPool(64, TRACKS, FIELDS);
    var queue = new ArrayBlockingQueue<Long>(128);
    var cancelled = new AtomicBoolean(false);
    var startGate = new CountDownLatch(1);
    var doneGate = new CountDownLatch(CONCURRENT_THREADS);
    var errorRef = new AtomicReference<Throwable>();

    long[] seeded = new long[48];
    for (int i = 0; i < seeded.length; i++) {
      long token = pool.tryBorrowToken();
      dirtyFrame(pool.bufferOf(token), round * 100 + i);
      seeded[i] = token;
      queue.offer(Long.valueOf(token));
    }
    Thread worker = startTokenWorker(round, cancelled, queue, pool);

    for (int t = 0; t < CONCURRENT_THREADS; t++) {
      final int tid = t;
      executor.execute(
          () -> {
            try {
              startGate.await();
              if (tid < 8) {
                pool.releaseToken(seeded[tid * 5]);
              }
              L098_AbortSafeDrainGuard.abortAndDrainTokens(
                  () -> cancelled.set(true),
                  queue,
                  L098_AbortSafeDrainGuard.END_TOKEN,
                  worker,
                  500L,
                  pool);
            } catch (Throwable ex) {
              errorRef.compareAndSet(null, ex);
            } finally {
              doneGate.countDown();
            }
          });
    }
    startGate.countDown();
    assertTrue(doneGate.await(15, TimeUnit.SECONDS), "32 线程令牌队列并发中止超时");
    worker.join(2_000L);
    assertTrue(errorRef.get() == null, "并发令牌中止抛出异常: " + errorRef.get());
    L098_AbortSafeDrainGuard.drainTokenQueue(queue, pool);
    verifyAllSlotsCleanAndReborrowable(pool);
  }

  private static String verifyS5Concurrent32ThreadAbortStress() throws Exception {
    int rounds = 20;
    ExecutorService executor = Executors.newFixedThreadPool(CONCURRENT_THREADS);
    try {
      for (int r = 0; r < rounds; r++) {
        runConcurrentFrameAbortRound(executor, r);
        runConcurrentTokenAbortRound(executor, r);
      }
    } finally {
      executor.shutdownNow();
      executor.awaitTermination(5, TimeUnit.SECONDS);
    }
    return "S5_32T_CONCURRENT_ABORT=PASS threads=" + CONCURRENT_THREADS
        + " rounds=" + rounds + " frameAndTokenRecovery=100% activeLeases=0";
  }

  public static void main(String[] args) throws Exception {
    long startNanos = System.nanoTime();
    System.out.println(verifyS1BaselineUnguardedLeak());
    System.out.println(verifyS2FramePreReleaseAndSentinels());
    System.out.println(verifyS3TokenChannelAndQueue());
    System.out.println(verifyS4EdgeCasesAndJoinInterrupt());
    System.out.println(verifyS5Concurrent32ThreadAbortStress());
    long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
    System.out.println("L098_ABORT_DRAIN_ZERO_LEAK_ALL_PASS elapsedMs=" + elapsedMs);
  }
}

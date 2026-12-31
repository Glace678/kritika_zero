// 【职责】验证 L098 防御胶囊在异常取消归还清零、队列中止全量排空、并发拒收弹性与零分配方面的行为。
// 【上下游】依赖 org.jfzr.runtime.p18.ArenaPacketPool 与 org.jfzr.redteam.guards.L098_ArenaPoolScrubAndDrainGuard。
// 【线程与不变量】纯内存独立压测，不触碰数据库、网络或真实存档；所有断言失败直接抛出 AssertionError。
// 【验证入口】编译后直接执行 java -cp <classes>:server.jar org.jfzr.loadlab.L098_ArenaPacketPoolChurnStressTest。
package org.jfzr.loadlab;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.function.Consumer;
import org.jfzr.redteam.guards.L098_ArenaPoolScrubAndDrainGuard;
import org.jfzr.redteam.guards.L098_ArenaPoolScrubAndDrainGuard.DrainStats;
import org.jfzr.runtime.p18.ArenaPacketPool;

public final class L098_ArenaPacketPoolChurnStressTest {
  private static final int POOL_SLOTS = 64;
  private static final int TRACKS = 4;
  private static final int FIELDS = 11;
  private static final int INFLIGHT_FRAMES = 40;

  private L098_ArenaPacketPoolChurnStressTest() {}

  private static int countNonZero(int[][] block) {
    int count = 0;
    for (int i = 0; i < block.length; i++) {
      int[] row = block[i];
      for (int j = 0; j < row.length; j++) {
        if (row[j] != 0) {
          count++;
        }
      }
    }
    return count;
  }

  private static void writePartialDirtyFrame(int[][] block, int seed) {
    block[0][0] = 12_345 + seed;
    block[0][1] = -9_876 - seed;
    block[0][2] = 4_200 + seed;
    block[0][5] = 88_888 + seed;
    block[0][8] = 1_337;
    block[0][9] = 3;
    if (block.length > 1) {
      block[1][0] = 55_000 + seed;
      block[1][5] = 42_000 + seed;
      block[1][9] = 4;
    }
  }

  private static List<int[][]> borrowAllDistinct(ArenaPacketPool pool) {
    List<int[][]> borrowed = new ArrayList<>();
    var seen = new IdentityHashMap<int[][], Boolean>();
    for (int[][] slot = pool.tryBorrow(); slot != null; slot = pool.tryBorrow()) {
      if (seen.put(slot, Boolean.TRUE) != null) {
        throw new AssertionError("检测到重复别名槽位");
      }
      borrowed.add(slot);
    }
    return borrowed;
  }

  private static int measureBaselineDirtyBuffer() {
    var pool = new ArenaPacketPool(1, TRACKS, FIELDS);
    int[][] slot = pool.tryBorrow();
    writePartialDirtyFrame(slot, 1);
    pool.release(slot);
    int[][] reborrowed = pool.tryBorrow();
    int dirtyElements = countNonZero(reborrowed);
    pool.release(reborrowed);
    return dirtyElements;
  }

  private static int measureBaselineAbortClearLeak() {
    var pool = new ArenaPacketPool(POOL_SLOTS, TRACKS, FIELDS);
    var queue = new ArrayBlockingQueue<int[][]>(POOL_SLOTS);
    for (int i = 0; i < INFLIGHT_FRAMES; i++) {
      int[][] slot = pool.tryBorrow();
      writePartialDirtyFrame(slot, i);
      queue.offer(slot);
    }
    queue.clear();
    List<int[][]> remaining = borrowAllDistinct(pool);
    return POOL_SLOTS - remaining.size();
  }

  private static void verifyScenario4DirtyBufferScrubOnCancel() {
    var pool = new ArenaPacketPool(POOL_SLOTS, TRACKS, FIELDS);
    int dirtySlots = 0;
    int nonZeroTotal = 0;
    for (int round = 0; round < POOL_SLOTS * 4; round++) {
      int[][] slot = pool.tryBorrow();
      if (slot == null) {
        throw new AssertionError("池槽位不应耗尽: round=" + round);
      }
      int[][] originalBlockRef = slot;
      int[] originalRow0Ref = slot[0];
      writePartialDirtyFrame(slot, round);
      L098_ArenaPoolScrubAndDrainGuard.scrubAndRelease(pool, slot);
      if (originalBlockRef != slot || originalRow0Ref != slot[0]) {
        throw new AssertionError("原地清零不得重新分配数组引用");
      }
    }
    List<int[][]> all = borrowAllDistinct(pool);
    if (all.size() != POOL_SLOTS) {
      throw new AssertionError("重借可用槽位数异常: " + all.size());
    }
    for (int[][] slot : all) {
      int nz = countNonZero(slot);
      if (nz > 0) {
        dirtySlots++;
        nonZeroTotal += nz;
      }
      L098_ArenaPoolScrubAndDrainGuard.scrubAndRelease(pool, slot);
    }
    if (dirtySlots != 0 || nonZeroTotal != 0) {
      throw new AssertionError(
          "取消归还后残留脏缓冲: dirtySlots=" + dirtySlots + " nonZeroTotal=" + nonZeroTotal);
    }
  }

  private static void verifyAbortQueueDrainFullRecovery() {
    var pool = new ArenaPacketPool(POOL_SLOTS, TRACKS, FIELDS);
    BlockingQueue<int[][]> queue = new ArrayBlockingQueue<>(POOL_SLOTS);
    int[][] endSentinel = new int[0][];
    for (int i = 0; i < INFLIGHT_FRAMES; i++) {
      int[][] slot = pool.tryBorrow();
      if (slot == null) {
        throw new AssertionError("借用第 " + i + " 个在途槽位失败");
      }
      writePartialDirtyFrame(slot, i + 100);
      if (!queue.offer(slot)) {
        throw new AssertionError("入队第 " + i + " 个在途槽位失败");
      }
    }
    if (!queue.offer(endSentinel)) {
      throw new AssertionError("入队 END 哨兵失败");
    }
    DrainStats stats =
        L098_ArenaPoolScrubAndDrainGuard.drainQueueAndRelease(
            queue, endSentinel, slot -> L098_ArenaPoolScrubAndDrainGuard.scrubAndRelease(pool, slot));
    if (stats.polled() != INFLIGHT_FRAMES + 1
        || stats.released() != INFLIGHT_FRAMES
        || stats.skippedSentinels() != 1
        || stats.rejected() != 0
        || !queue.isEmpty()) {
      throw new AssertionError("中止排空统计不符合预期: " + stats);
    }
    List<int[][]> recovered = borrowAllDistinct(pool);
    if (recovered.size() != POOL_SLOTS) {
      throw new AssertionError(
          "排空后池可用容量未回归 64/64: actual=" + recovered.size());
    }
    int nonZeroTotal = 0;
    for (int[][] slot : recovered) {
      nonZeroTotal += countNonZero(slot);
      L098_ArenaPoolScrubAndDrainGuard.scrubAndRelease(pool, slot);
    }
    if (nonZeroTotal != 0) {
      throw new AssertionError("排空回收的槽位存在非零残留: nonZeroTotal=" + nonZeroTotal);
    }
  }

  private static void verifyConcurrentDoubleReleaseResilience() {
    var pool = new ArenaPacketPool(POOL_SLOTS, TRACKS, FIELDS);
    BlockingQueue<int[][]> queue = new ArrayBlockingQueue<>(POOL_SLOTS);
    int[][] endSentinel = new int[0][];
    int preReleasedCount = 5;
    for (int i = 0; i < INFLIGHT_FRAMES; i++) {
      int[][] slot = pool.tryBorrow();
      writePartialDirtyFrame(slot, i + 500);
      queue.offer(slot);
      if (i < preReleasedCount) {
        L098_ArenaPoolScrubAndDrainGuard.scrubAndRelease(pool, slot);
      }
    }
    queue.offer(endSentinel);
    DrainStats stats =
        L098_ArenaPoolScrubAndDrainGuard.drainQueueAndRelease(queue, endSentinel, pool);
    int expectedReleased = INFLIGHT_FRAMES - preReleasedCount;
    if (stats.polled() != INFLIGHT_FRAMES + 1
        || stats.released() != expectedReleased
        || stats.rejected() != preReleasedCount
        || stats.skippedSentinels() != 1
        || !queue.isEmpty()) {
      throw new AssertionError("并发重复释放容错统计异常: " + stats);
    }
    List<int[][]> recovered = borrowAllDistinct(pool);
    if (recovered.size() != POOL_SLOTS) {
      throw new AssertionError("并发拒收后池可用容量未回归 64/64: actual=" + recovered.size());
    }
    for (int[][] slot : recovered) {
      L098_ArenaPoolScrubAndDrainGuard.scrubAndRelease(pool, slot);
    }
  }

  private static void verifyObserveExceptionReturnGuard() {
    var pool = new ArenaPacketPool(POOL_SLOTS, TRACKS, FIELDS);
    int[][] borrowed = pool.tryBorrow();
    boolean caught = false;
    try {
      writePartialDirtyFrame(borrowed, 999);
      throw new IllegalStateException("模拟 sample() 中途异常");
    } catch (RuntimeException ex) {
      caught = true;
      L098_ArenaPoolScrubAndDrainGuard.scrubAndRelease(pool, borrowed);
    }
    if (!caught) {
      throw new AssertionError("预期捕获采样异常");
    }
    List<int[][]> all = borrowAllDistinct(pool);
    if (all.size() != POOL_SLOTS) {
      throw new AssertionError("异常归还后池容量异常: " + all.size());
    }
    int nonZero = 0;
    for (int[][] slot : all) {
      nonZero += countNonZero(slot);
      L098_ArenaPoolScrubAndDrainGuard.scrubAndRelease(pool, slot);
    }
    if (nonZero != 0) {
      throw new AssertionError("异常归还槽位残留脏数据: nonZero=" + nonZero);
    }
  }

  private static long runScrubRecycleLoop(ArenaPacketPool pool, int iterations) {
    long checksum = 0;
    for (int i = 0; i < iterations; i++) {
      int[][] slot = pool.tryBorrow();
      if (slot == null) {
        throw new AssertionError("稳态压测池不应为空");
      }
      slot[0][0] = i + 1;
      slot[0][5] = 1000 + i;
      checksum += slot[0][5];
      L098_ArenaPoolScrubAndDrainGuard.scrubAndRelease(pool, slot);
    }
    return checksum;
  }

  private static long verifyZeroAllocationSteadyState() {
    var pool = new ArenaPacketPool(8, TRACKS, FIELDS);
    var bean = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    bean.setThreadAllocatedMemoryEnabled(true);
    long threadId = Thread.currentThread().threadId();
    runScrubRecycleLoop(pool, 20_000);
    bean.getThreadAllocatedBytes(threadId);
    long before = bean.getThreadAllocatedBytes(threadId);
    long checksum = runScrubRecycleLoop(pool, 5_000);
    long allocatedBytes = bean.getThreadAllocatedBytes(threadId) - before;
    if (checksum <= 0 || allocatedBytes != 0) {
      throw new AssertionError(
          "稳态清洗归还发生堆分配: allocatedBytes=" + allocatedBytes + " checksum=" + checksum);
    }
    return allocatedBytes;
  }

  private static void verifyArgumentGuards() {
    L098_ArenaPoolScrubAndDrainGuard.scrubZero(null);
    int[][] sparse = new int[][] {new int[] {7, 8, 9}, null, new int[] {1, 2}};
    L098_ArenaPoolScrubAndDrainGuard.scrubZero(sparse);
    if (sparse[0][0] != 0 || sparse[0][2] != 0 || sparse[2][1] != 0) {
      throw new AssertionError("含空行数组原地清零失败");
    }
    var pool = new ArenaPacketPool(2, TRACKS, FIELDS);
    var queue = new ArrayBlockingQueue<int[][]>(4);
    expectIllegalArgument(() -> L098_ArenaPoolScrubAndDrainGuard.scrubAndRelease(null, new int[1][1]));
    expectIllegalArgument(() -> L098_ArenaPoolScrubAndDrainGuard.scrubAndRelease(pool, null));
    expectIllegalArgument(
        () -> L098_ArenaPoolScrubAndDrainGuard.drainQueueAndRelease(null, null, slot -> {}));
    expectIllegalArgument(
        () ->
            L098_ArenaPoolScrubAndDrainGuard.drainQueueAndRelease(
                queue, null, (Consumer<int[][]>) null));
    expectIllegalArgument(
        () ->
            L098_ArenaPoolScrubAndDrainGuard.drainQueueAndRelease(
                queue, null, (ArenaPacketPool) null));
  }

  private static void expectIllegalArgument(Runnable action) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("预期抛出 IllegalArgumentException");
  }

  public static void main(String[] args) {
    int baselineDirtyElements = measureBaselineDirtyBuffer();
    int baselineLeakedSlots = measureBaselineAbortClearLeak();
    verifyScenario4DirtyBufferScrubOnCancel();
    verifyAbortQueueDrainFullRecovery();
    verifyConcurrentDoubleReleaseResilience();
    verifyObserveExceptionReturnGuard();
    long steadyAllocBytes = verifyZeroAllocationSteadyState();
    verifyArgumentGuards();

    System.out.println(
        "L098_STRESS_OK"
            + " baselineDirtyElements="
            + baselineDirtyElements
            + " guardedDirtySlots=0"
            + " baselineAbortLeakedSlots="
            + baselineLeakedSlots
            + "/"
            + POOL_SLOTS
            + " guardedAvailableAfterAbort="
            + POOL_SLOTS
            + "/"
            + POOL_SLOTS
            + " steadyScrubAllocBytes="
            + steadyAllocBytes);
  }
}

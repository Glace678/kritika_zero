// 【职责】实弹回归验证 L098_ValidatedPostReleaseDrainGuard 拒收零写入、合法归还全清零、跨代令牌拦截与稳态零堆分配。
// 【上下游】依赖 org.jfzr.runtime.p18.ArenaPacketPool 与 org.jfzr.redteam.guards.L098_ValidatedPostReleaseDrainGuard。
// 【线程与不变量】纯内存独立测试，不触碰数据库、网络或真实存档；所有断言失败直接抛出 AssertionError。
// 【验证入口】编译后执行 java -cp <classes>:server-source/build/server.jar:app/lib/* org.jfzr.loadlab.L098_ScrubBeforeReleaseGuardTest。
package org.jfzr.loadlab;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.function.Consumer;
import org.jfzr.redteam.guards.L098_ValidatedPostReleaseDrainGuard;
import org.jfzr.redteam.guards.L098_ValidatedPostReleaseDrainGuard.DrainStats;
import org.jfzr.runtime.p18.ArenaPacketPool;

public final class L098_ScrubBeforeReleaseGuardTest {
  private static final int TRACKS = 2;
  private static final int FIELDS = 11;
  private static final int TOTAL_CELLS = TRACKS * FIELDS;
  private static final long SENTINEL_TOKEN = -1L;

  private L098_ScrubBeforeReleaseGuardTest() {}

  private static void fillAllNonZero(int[][] block, int seed) {
    for (int r = 0; r < block.length; r++) {
      int[] row = block[r];
      for (int c = 0; c < row.length; c++) {
        row[c] = seed + r * 100 + c + 1;
      }
    }
  }

  private static int countNonZero(int[][] block) {
    int count = 0;
    for (int r = 0; r < block.length; r++) {
      int[] row = block[r];
      for (int c = 0; c < row.length; c++) {
        if (row[c] != 0) {
          count++;
        }
      }
    }
    return count;
  }

  private static void assertMatchesSeed(int[][] block, int seed, String label) {
    for (int r = 0; r < block.length; r++) {
      int[] row = block[r];
      for (int c = 0; c < row.length; c++) {
        int expected = seed + r * 100 + c + 1;
        if (row[c] != expected) {
          throw new AssertionError(label + " corrupted at [" + r + "][" + c + "]: " + row[c]);
        }
      }
    }
  }

  private static List<int[][]> borrowAllDistinct(ArenaPacketPool pool) {
    List<int[][]> borrowed = new ArrayList<>();
    var seen = new IdentityHashMap<int[][], Boolean>();
    for (int[][] slot = pool.tryBorrow(); slot != null; slot = pool.tryBorrow()) {
      if (seen.put(slot, Boolean.TRUE) != null) {
        throw new AssertionError("duplicate aliased slot observed in pool");
      }
      borrowed.add(slot);
    }
    return borrowed;
  }

  private static void verifyForeignArrayRejectedWithoutWrite() {
    var pool = new ArenaPacketPool(4, TRACKS, FIELDS);
    int[][] foreign = new int[TRACKS][FIELDS];
    fillAllNonZero(foreign, 1_000);
    expectThrows(
        IllegalArgumentException.class,
        () -> L098_ValidatedPostReleaseDrainGuard.releaseValidated(pool, foreign));
    int remaining = countNonZero(foreign);
    if (remaining != TOTAL_CELLS) {
      throw new AssertionError("foreign array modified on reject: nonZero=" + remaining);
    }
    assertMatchesSeed(foreign, 1_000, "foreign releaseValidated");
    if (pool.activeLeases() != 0) {
      throw new AssertionError("unexpected activeLeases=" + pool.activeLeases());
    }
  }

  private static void verifyMixedQueueDrainProtectsForeignAndRecoversValid() {
    int capacity = 8;
    int validInFlight = 5;
    var pool = new ArenaPacketPool(capacity, TRACKS, FIELDS);
    BlockingQueue<int[][]> queue = new ArrayBlockingQueue<>(16);
    int[][] sentinel = new int[0][];
    int[][] foreign = new int[TRACKS][FIELDS];
    fillAllNonZero(foreign, 2_000);

    for (int i = 0; i < validInFlight; i++) {
      int[][] slot = pool.tryBorrow();
      fillAllNonZero(slot, 3_000 + i * 10);
      queue.offer(slot);
      if (i == 1) {
        queue.offer(foreign);
      }
    }
    queue.offer(sentinel);

    DrainStats stats =
        L098_ValidatedPostReleaseDrainGuard.drainQueueValidated(queue, sentinel, pool);
    if (stats.polled() != validInFlight + 2
        || stats.released() != validInFlight
        || stats.skippedSentinels() != 1
        || stats.rejected() != 1
        || !queue.isEmpty()) {
      throw new AssertionError("unexpected mixed queue drain stats: " + stats);
    }
    if (countNonZero(foreign) != TOTAL_CELLS) {
      throw new AssertionError("foreign array modified during drainQueueValidated");
    }
    assertMatchesSeed(foreign, 2_000, "mixed queue foreign");
    if (pool.activeLeases() != 0) {
      throw new AssertionError("activeLeases drift after drain: " + pool.activeLeases());
    }
    List<int[][]> recovered = borrowAllDistinct(pool);
    if (recovered.size() != capacity) {
      throw new AssertionError("capacity drift after drain: " + recovered.size());
    }
    for (int[][] slot : recovered) {
      if (countNonZero(slot) != 0) {
        throw new AssertionError("dirty slot after drain recovery");
      }
      L098_ValidatedPostReleaseDrainGuard.releaseValidated(pool, slot);
    }
  }

  private static void verifyFreeSlotDoubleReleaseRejectedWithoutMutation() {
    int capacity = 4;
    var pool = new ArenaPacketPool(capacity, TRACKS, FIELDS);
    int[][] slot = pool.tryBorrow();
    fillAllNonZero(slot, 4_000);
    L098_ValidatedPostReleaseDrainGuard.releaseValidated(pool, slot);
    if (countNonZero(slot) != 0) {
      throw new AssertionError("legitimate release did not clear slot");
    }
    // Write marker into the freed slot reference to prove rejected release performs 0 writes.
    fillAllNonZero(slot, 5_000);
    long rejectedBefore = pool.rejectedDoubleReleases();
    expectThrows(
        IllegalStateException.class,
        () -> L098_ValidatedPostReleaseDrainGuard.releaseValidated(pool, slot));
    if (countNonZero(slot) != TOTAL_CELLS) {
      throw new AssertionError("rejected double release mutated free slot buffer");
    }
    assertMatchesSeed(slot, 5_000, "free slot double release");
    if (pool.rejectedDoubleReleases() != rejectedBefore + 1 || pool.activeLeases() != 0) {
      throw new AssertionError("double release telemetry or activeLeases mismatch");
    }
    List<int[][]> all = borrowAllDistinct(pool);
    if (all.size() != capacity) {
      throw new AssertionError("free queue corrupted after double release: size=" + all.size());
    }
    for (int[][] s : all) {
      L098_ValidatedPostReleaseDrainGuard.releaseValidated(pool, s);
    }
  }

  private static void verifyStaleCrossGenerationTokenRejected() {
    var pool = new ArenaPacketPool(1, TRACKS, FIELDS);
    long gen1Token = pool.tryBorrowToken();
    if (gen1Token < 0L) {
      throw new AssertionError("failed to borrow gen1 token");
    }
    fillAllNonZero(pool.bufferOf(gen1Token), 6_000);
    if (!L098_ValidatedPostReleaseDrainGuard.releaseTokenValidated(pool, gen1Token)) {
      throw new AssertionError("legitimate gen1 token release failed");
    }
    long gen2Token = pool.tryBorrowToken();
    if (gen2Token < 0L || gen2Token == gen1Token) {
      throw new AssertionError("failed to borrow distinct gen2 token");
    }
    int[][] activeBuf = pool.bufferOf(gen2Token);
    if (countNonZero(activeBuf) != 0) {
      throw new AssertionError("re-borrowed gen2 buffer was not zeroed");
    }
    fillAllNonZero(activeBuf, 7_000);
    if (L098_ValidatedPostReleaseDrainGuard.releaseTokenValidated(pool, gen1Token)) {
      throw new AssertionError("stale gen1 token must be rejected");
    }
    if (countNonZero(activeBuf) != TOTAL_CELLS) {
      throw new AssertionError("stale token release corrupted active gen2 buffer");
    }
    assertMatchesSeed(activeBuf, 7_000, "active gen2 holder");
    if (pool.activeLeases() != 1 || pool.tryBorrowToken() >= 0L) {
      throw new AssertionError("stale token release corrupted lease state");
    }
    if (!L098_ValidatedPostReleaseDrainGuard.releaseTokenValidated(pool, gen2Token)) {
      throw new AssertionError("legitimate gen2 token release failed");
    }
    if (pool.activeLeases() != 0) {
      throw new AssertionError("activeLeases not zero after gen2 release");
    }
  }

  private static void verifyLegitimateReleaseZeroesAndDrainsTokens() {
    var pool = new ArenaPacketPool(4, TRACKS, FIELDS);
    int[][] block = pool.tryBorrow();
    fillAllNonZero(block, 8_000);
    L098_ValidatedPostReleaseDrainGuard.releaseValidated(pool, block);
    if (pool.activeLeases() != 0) {
      throw new AssertionError("activeLeases must be 0 after releaseValidated");
    }
    List<int[][]> all = borrowAllDistinct(pool);
    for (int[][] s : all) {
      if (countNonZero(s) != 0) {
        throw new AssertionError("non-zero residual after releaseValidated");
      }
      L098_ValidatedPostReleaseDrainGuard.releaseValidated(pool, s);
    }

    long t0 = pool.tryBorrowToken();
    long t1 = pool.tryBorrowToken();
    fillAllNonZero(pool.bufferOf(t0), 8_500);
    fillAllNonZero(pool.bufferOf(t1), 8_600);
    long[] tokenBatch = new long[] {t0, SENTINEL_TOKEN, t1, t0, -99L};
    int drained =
        L098_ValidatedPostReleaseDrainGuard.drainTokensValidated(
            tokenBatch, tokenBatch.length, SENTINEL_TOKEN, pool);
    if (drained != 2 || pool.activeLeases() != 0) {
      throw new AssertionError("drainTokensValidated mismatch: drained=" + drained);
    }
    for (int i = 0; i < 4; i++) {
      long tok = pool.tryBorrowToken();
      if (countNonZero(pool.bufferOf(tok)) != 0) {
        throw new AssertionError("non-zero residual after drainTokensValidated");
      }
      L098_ValidatedPostReleaseDrainGuard.releaseTokenValidated(pool, tok);
    }
    if (pool.activeLeases() != 0) {
      throw new AssertionError("activeLeases must be 0 after token re-borrow check");
    }
  }

  private static long runReleaseValidatedLoop(ArenaPacketPool pool, int iterations) {
    long sum = 0;
    for (int i = 0; i < iterations; i++) {
      int[][] slot = pool.tryBorrow();
      slot[0][0] = i + 1;
      sum += slot[0][0];
      L098_ValidatedPostReleaseDrainGuard.releaseValidated(pool, slot);
    }
    return sum;
  }

  private static long runTokenValidatedLoop(ArenaPacketPool pool, int iterations) {
    long sum = 0;
    for (int i = 0; i < iterations; i++) {
      long token = pool.tryBorrowToken();
      int[][] slot = pool.bufferOf(token);
      slot[0][0] = i + 1;
      sum += slot[0][0];
      if (!L098_ValidatedPostReleaseDrainGuard.releaseTokenValidated(pool, token)) {
        throw new AssertionError("steady token release failed");
      }
    }
    return sum;
  }

  private static long runDrainTokensLoop(ArenaPacketPool pool, long[] batch, int iterations) {
    long totalReleased = 0;
    for (int i = 0; i < iterations; i++) {
      long t0 = pool.tryBorrowToken();
      long t1 = pool.tryBorrowToken();
      pool.bufferOf(t0)[0][0] = i + 1;
      pool.bufferOf(t1)[0][0] = i + 2;
      batch[0] = t0;
      batch[1] = SENTINEL_TOKEN;
      batch[2] = t1;
      totalReleased +=
          L098_ValidatedPostReleaseDrainGuard.drainTokensValidated(batch, 3, SENTINEL_TOKEN, pool);
    }
    return totalReleased;
  }

  private static long[] verifyZeroAllocationSteadyState() {
    var pool = new ArenaPacketPool(8, TRACKS, FIELDS);
    long[] batch = new long[3];
    var bean = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    bean.setThreadAllocatedMemoryEnabled(true);
    long tid = Thread.currentThread().threadId();

    runReleaseValidatedLoop(pool, 20_000);
    runTokenValidatedLoop(pool, 20_000);
    runDrainTokensLoop(pool, batch, 20_000);
    bean.getThreadAllocatedBytes(tid);

    long b1 = bean.getThreadAllocatedBytes(tid);
    long s1 = runReleaseValidatedLoop(pool, 5_000);
    long allocBlock = bean.getThreadAllocatedBytes(tid) - b1;

    long b2 = bean.getThreadAllocatedBytes(tid);
    long s2 = runTokenValidatedLoop(pool, 5_000);
    long allocToken = bean.getThreadAllocatedBytes(tid) - b2;

    long b3 = bean.getThreadAllocatedBytes(tid);
    long s3 = runDrainTokensLoop(pool, batch, 5_000);
    long allocDrain = bean.getThreadAllocatedBytes(tid) - b3;

    if (s1 <= 0 || s2 <= 0 || s3 != 10_000) {
      throw new AssertionError("unexpected steady-state checksums");
    }
    if (allocBlock != 0 || allocToken != 0 || allocDrain != 0) {
      throw new AssertionError(
          "non-zero steady-state allocation: block="
              + allocBlock
              + " token="
              + allocToken
              + " drain="
              + allocDrain);
    }
    return new long[] {allocBlock, allocToken, allocDrain};
  }

  private static void verifyArgumentAndNpeGuards() {
    var pool = new ArenaPacketPool(2, TRACKS, FIELDS);
    BlockingQueue<int[][]> queue = new ArrayBlockingQueue<>(4);
    expectThrows(
        IllegalArgumentException.class,
        () -> L098_ValidatedPostReleaseDrainGuard.releaseValidated(null, new int[1][1]));
    expectThrows(
        IllegalArgumentException.class,
        () -> L098_ValidatedPostReleaseDrainGuard.releaseValidated(pool, null));
    expectThrows(
        IllegalArgumentException.class,
        () -> L098_ValidatedPostReleaseDrainGuard.releaseTokenValidated(null, 0L));
    expectThrows(
        IllegalArgumentException.class,
        () -> L098_ValidatedPostReleaseDrainGuard.drainQueueValidated(null, null, pool));
    expectThrows(
        IllegalArgumentException.class,
        () ->
            L098_ValidatedPostReleaseDrainGuard.drainQueueValidated(
                queue, null, (ArenaPacketPool) null));
    expectThrows(
        IllegalArgumentException.class,
        () ->
            L098_ValidatedPostReleaseDrainGuard.drainQueueValidated(
                queue, null, (Consumer<int[][]>) null));
    expectThrows(
        IllegalArgumentException.class,
        () -> L098_ValidatedPostReleaseDrainGuard.drainTokensValidated(null, 0, -1L, pool));
    expectThrows(
        IllegalArgumentException.class,
        () -> L098_ValidatedPostReleaseDrainGuard.drainTokensValidated(new long[2], 0, -1L, null));
    expectThrows(
        IllegalArgumentException.class,
        () -> L098_ValidatedPostReleaseDrainGuard.drainTokensValidated(new long[2], -1, -1L, pool));
    expectThrows(
        IllegalArgumentException.class,
        () -> L098_ValidatedPostReleaseDrainGuard.drainTokensValidated(new long[2], 3, -1L, pool));

    int[][] slot = pool.tryBorrow();
    queue.offer(slot);
    DrainStats nullSentinelStats =
        L098_ValidatedPostReleaseDrainGuard.drainQueueValidated(queue, null, pool);
    if (nullSentinelStats.released() != 1 || nullSentinelStats.skippedSentinels() != 0) {
      throw new AssertionError("null sentinel drain failed: " + nullSentinelStats);
    }

    queue.offer(new int[1][1]);
    expectThrows(
        NullPointerException.class,
        () ->
            L098_ValidatedPostReleaseDrainGuard.drainQueueValidated(
                queue,
                null,
                s -> {
                  throw new NullPointerException("simulated clearBlock NPE");
                }));
  }

  private static void expectThrows(Class<? extends Throwable> expectedType, Runnable action) {
    try {
      action.run();
    } catch (Throwable actual) {
      if (expectedType.isInstance(actual)) {
        return;
      }
      throw new AssertionError("unexpected exception: " + actual, actual);
    }
    throw new AssertionError("expected " + expectedType.getSimpleName());
  }

  public static void main(String[] args) {
    verifyForeignArrayRejectedWithoutWrite();
    verifyMixedQueueDrainProtectsForeignAndRecoversValid();
    verifyFreeSlotDoubleReleaseRejectedWithoutMutation();
    verifyStaleCrossGenerationTokenRejected();
    verifyLegitimateReleaseZeroesAndDrainsTokens();
    long[] allocs = verifyZeroAllocationSteadyState();
    verifyArgumentAndNpeGuards();

    System.out.println(
        "L098_SCRUB_BEFORE_RELEASE_GUARD_OK"
            + " foreignIntact=22/22"
            + " mixedDrainRejected=1"
            + " staleTokenRejected=true"
            + " allocBlockBytes="
            + allocs[0]
            + " allocTokenBytes="
            + allocs[1]
            + " allocDrainTokensBytes="
            + allocs[2]);
  }
}

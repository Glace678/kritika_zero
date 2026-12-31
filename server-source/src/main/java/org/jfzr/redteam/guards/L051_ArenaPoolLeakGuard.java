// 【职责】为 ArenaPacketPool 提供实例级槽位借出追踪、归还前清零与无阻塞队列排空归还防线。
// 【上下游】上游由录制/回放控制流或异常中止路径调用；下游委托 ArenaPacketPool 非阻塞借还原语，不改动原池实现。
// 【线程与不变量】全路径无阻塞且线程安全；归还前清零所有非空行，排空时跳过哨兵并安全吸收并发二次归还竞态异常。
// 【验证入口】执行 JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py 并运行 org.jfzr.redteam.guards.CryptoFrameFuzzTest。
package org.jfzr.redteam.guards;

import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.runtime.p18.ArenaPacketPool;

public final class L051_ArenaPoolLeakGuard {
  private static final AtomicLong STATIC_SUPPRESSED_DOUBLE_RELEASES = new AtomicLong();

  private final ArenaPacketPool pool;
  private final AtomicInteger activeBorrowed = new AtomicInteger();
  private final AtomicLong suppressedDoubleReleases = new AtomicLong();

  public L051_ArenaPoolLeakGuard(ArenaPacketPool pool) {
    this.pool = Objects.requireNonNull(pool, "arena packet pool must not be null");
  }

  public int[][] borrowTracked() {
    int[][] block = pool.tryBorrow();
    if (block != null) {
      activeBorrowed.incrementAndGet();
    }
    return block;
  }

  public void zeroAndRelease(int[][] block) {
    if (block == null) {
      throw new IllegalArgumentException("anonymous replay buffer must not be null");
    }
    zeroBlock(block);
    pool.release(block);
    activeBorrowed.updateAndGet(current -> current > 0 ? current - 1 : 0);
  }

  public int drainAndRelease(BlockingQueue<int[][]> queue, int[][] sentinel) {
    if (queue == null) {
      return 0;
    }
    int released = 0;
    int[][] slot;
    while ((slot = queue.poll()) != null) {
      if (slot == sentinel) {
        continue;
      }
      if (tryZeroAndReleaseTracked(slot)) {
        released++;
      }
    }
    return released;
  }

  public int activeBorrowed() {
    return activeBorrowed.get();
  }

  public long suppressedDoubleReleases() {
    return suppressedDoubleReleases.get();
  }

  public void assertZeroLeak() {
    int leaked = activeBorrowed.get();
    if (leaked != 0) {
      throw new IllegalStateException("ArenaPacketPool leak detected: activeBorrowed=" + leaked);
    }
  }

  public static int drainAndRelease(
      ArenaPacketPool pool, BlockingQueue<int[][]> queue, int[][] sentinel) {
    Objects.requireNonNull(pool, "arena packet pool must not be null");
    if (queue == null) {
      return 0;
    }
    int released = 0;
    int[][] slot;
    while ((slot = queue.poll()) != null) {
      if (slot == sentinel) {
        continue;
      }
      if (tryZeroAndReleaseStatic(pool, slot)) {
        released++;
      }
    }
    return released;
  }

  public static long staticSuppressedDoubleReleases() {
    return STATIC_SUPPRESSED_DOUBLE_RELEASES.get();
  }

  public static void zeroBlock(int[][] block) {
    if (block == null) {
      return;
    }
    for (int[] row : block) {
      if (row != null) {
        Arrays.fill(row, 0);
      }
    }
  }

  private boolean tryZeroAndReleaseTracked(int[][] slot) {
    try {
      zeroAndRelease(slot);
      return true;
    } catch (IllegalStateException concurrentDoubleRelease) {
      // 并发取消竞态窗口：工作线程可能已先一步归还该槽位，记录次数并继续排空其余槽位。
      suppressedDoubleReleases.incrementAndGet();
      return false;
    }
  }

  private static boolean tryZeroAndReleaseStatic(ArenaPacketPool pool, int[][] slot) {
    try {
      zeroBlock(slot);
      pool.release(slot);
      return true;
    } catch (IllegalStateException concurrentDoubleRelease) {
      // 并发取消竞态窗口：工作线程可能已先一步归还该槽位，记录次数并继续排空其余槽位。
      STATIC_SUPPRESSED_DOUBLE_RELEASES.incrementAndGet();
      return false;
    }
  }
}

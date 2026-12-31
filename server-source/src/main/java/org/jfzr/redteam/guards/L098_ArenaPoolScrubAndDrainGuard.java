// 【职责】为 ArenaPacketPool 归还路径提供零分配原地清零与中止队列安全排空防御胶囊。
// 【上下游】上游由 ArenaPacketPool.release() 或 DojoReplayCapture.abort()/observe() 调用；下游仅操作传入池与阻塞队列。
// 【线程与不变量】无共享可变状态，线程安全；scrubZero/scrubAndRelease 稳态 0 字节堆分配，drainQueueAndRelease 跳过哨兵且单槽拒收不中断排空。
// 【验证入口】python3 server-source/build.py 后运行 org.jfzr.loadlab.L098_ArenaPacketPoolChurnStressTest。
package org.jfzr.redteam.guards;

import java.util.Arrays;
import java.util.concurrent.BlockingQueue;
import java.util.function.Consumer;
import org.jfzr.runtime.p18.ArenaPacketPool;

public final class L098_ArenaPoolScrubAndDrainGuard {

  public record DrainStats(int polled, int released, int skippedSentinels, int rejected) {}

  private L098_ArenaPoolScrubAndDrainGuard() {}

  public static void scrubZero(int[][] block) {
    if (block == null) {
      return;
    }
    for (int i = 0; i < block.length; i++) {
      int[] row = block[i];
      if (row != null) {
        Arrays.fill(row, 0);
      }
    }
  }

  public static void scrubAndRelease(ArenaPacketPool pool, int[][] block) {
    if (pool == null) {
      throw new IllegalArgumentException("arena packet pool must not be null");
    }
    if (block == null) {
      throw new IllegalArgumentException("anonymous replay buffer must not be null");
    }
    scrubZero(block);
    pool.release(block);
  }

  public static DrainStats drainQueueAndRelease(
      BlockingQueue<int[][]> queue, int[][] sentinel, Consumer<int[][]> releaser) {
    if (queue == null) {
      throw new IllegalArgumentException("replay queue must not be null");
    }
    if (releaser == null) {
      throw new IllegalArgumentException("slot releaser must not be null");
    }
    int polled = 0;
    int released = 0;
    int skippedSentinels = 0;
    int rejected = 0;
    for (int[][] slot = queue.poll(); slot != null; slot = queue.poll()) {
      polled++;
      if (sentinel != null && slot == sentinel) {
        skippedSentinels++;
        continue;
      }
      try {
        releaser.accept(slot);
        released++;
      } catch (IllegalStateException | IllegalArgumentException ex) {
        rejected++;
      }
    }
    return new DrainStats(polled, released, skippedSentinels, rejected);
  }

  public static DrainStats drainQueueAndRelease(
      BlockingQueue<int[][]> queue, int[][] sentinel, ArenaPacketPool pool) {
    if (pool == null) {
      throw new IllegalArgumentException("arena packet pool must not be null");
    }
    return drainQueueAndRelease(queue, sentinel, slot -> scrubAndRelease(pool, slot));
  }
}

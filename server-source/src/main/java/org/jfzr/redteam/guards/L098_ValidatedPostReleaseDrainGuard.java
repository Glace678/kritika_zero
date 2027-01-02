// 【职责】为 ArenaPacketPool 提供校验优先的归还、代际令牌归还与异常隔离队列排空防线，杜绝拒收前误清零。
// 【上下游】上游供 DojoReplayCapture 中止/异常路径及未来令牌队列接入；下游仅委托 ArenaPacketPool 原语。
// 【线程与不变量】无共享可变状态，线程安全；拒收路径对目标缓冲零写入，合法归还由池内 CAS 后 clearBlock 清零，热路径零堆分配。
// 【验证入口】执行 JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py 后运行 org.jfzr.loadlab.L098_ScrubBeforeReleaseGuardTest。
package org.jfzr.redteam.guards;

import java.util.concurrent.BlockingQueue;
import java.util.function.Consumer;
import org.jfzr.runtime.p18.ArenaPacketPool;

public final class L098_ValidatedPostReleaseDrainGuard {

  public record DrainStats(int polled, int released, int skippedSentinels, int rejected) {}

  private L098_ValidatedPostReleaseDrainGuard() {}

  public static void releaseValidated(ArenaPacketPool pool, int[][] block) {
    if (pool == null) {
      throw new IllegalArgumentException("arena packet pool must not be null");
    }
    if (block == null) {
      throw new IllegalArgumentException("anonymous replay buffer must not be null");
    }
    pool.release(block);
  }

  public static boolean releaseTokenValidated(ArenaPacketPool pool, long token) {
    if (pool == null) {
      throw new IllegalArgumentException("arena packet pool must not be null");
    }
    return pool.releaseToken(token);
  }

  public static DrainStats drainQueueValidated(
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
      } catch (IllegalArgumentException | IllegalStateException rejectedRelease) {
        rejected++;
      }
    }
    return new DrainStats(polled, released, skippedSentinels, rejected);
  }

  public static DrainStats drainQueueValidated(
      BlockingQueue<int[][]> queue, int[][] sentinel, ArenaPacketPool pool) {
    if (queue == null) {
      throw new IllegalArgumentException("replay queue must not be null");
    }
    if (pool == null) {
      throw new IllegalArgumentException("arena packet pool must not be null");
    }
    return drainQueueValidated(queue, sentinel, slot -> releaseValidated(pool, slot));
  }

  public static int drainTokensValidated(
      long[] tokens, int count, long sentinelToken, ArenaPacketPool pool) {
    if (tokens == null) {
      throw new IllegalArgumentException("token buffer must not be null");
    }
    if (pool == null) {
      throw new IllegalArgumentException("arena packet pool must not be null");
    }
    if (count < 0 || count > tokens.length) {
      throw new IllegalArgumentException("token count out of range: " + count);
    }
    int released = 0;
    for (int i = 0; i < count; i++) {
      long token = tokens[i];
      if (token == sentinelToken) {
        continue;
      }
      if (pool.releaseToken(token)) {
        released++;
      }
    }
    return released;
  }
}

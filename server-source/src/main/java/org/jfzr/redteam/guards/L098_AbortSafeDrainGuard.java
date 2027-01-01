// 【职责】提供令牌队列与对象队列的异常隔离安全排空原语及先停写线程再排空的标准中止序防线胶囊。
// 【上下游】上游供 DojoReplayCapture.releaseQueuedFrames()/abort() 接线挂载；下游仅操作传入池、队列与工作线程。
// 【线程与不变量】无共享可变状态，线程安全；单槽释放异常绝不阻断其余在途槽位回收，跳过哨兵不误投递 release，join 被中断时恢复中断标志并保证排空执行。
// 【验证入口】JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py 后运行 org.jfzr.loadlab.L098_AbortDrainZeroLeakTest。
package org.jfzr.redteam.guards;

import java.util.Objects;
import java.util.concurrent.BlockingQueue;
import java.util.function.Consumer;
import java.util.function.LongPredicate;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.jfzr.runtime.p18.ArenaPacketPool;

public final class L098_AbortSafeDrainGuard {
  public static final long END_TOKEN = -1L;
  public static final long EMPTY_TOKEN = Long.MIN_VALUE;

  public record DrainSummary(int polled, int released, int skippedSentinels, int rejected) {
    public DrainSummary plus(DrainSummary other) {
      Objects.requireNonNull(other, "other drain summary must not be null");
      return new DrainSummary(
          polled + other.polled,
          released + other.released,
          skippedSentinels + other.skippedSentinels,
          rejected + other.rejected);
    }
  }

  private L098_AbortSafeDrainGuard() {}

  public static DrainSummary drainTokenChannel(
      LongSupplier tokenPoller, long emptyToken, long endToken, LongPredicate tokenReleaser) {
    Objects.requireNonNull(tokenPoller, "tokenPoller must not be null");
    Objects.requireNonNull(tokenReleaser, "tokenReleaser must not be null");
    if (emptyToken == endToken) {
      throw new IllegalArgumentException("emptyToken and endToken must be distinct");
    }
    int polled = 0;
    int released = 0;
    int skippedSentinels = 0;
    int rejected = 0;
    while (true) {
      long token = tokenPoller.getAsLong();
      if (token == emptyToken) {
        break;
      }
      polled++;
      if (token == endToken) {
        skippedSentinels++;
        continue;
      }
      if (releaseTokenIsolated(tokenReleaser, token)) {
        released++;
      } else {
        rejected++;
      }
    }
    return new DrainSummary(polled, released, skippedSentinels, rejected);
  }

  public static DrainSummary drainTokenChannel(
      LongSupplier tokenPoller, long emptyToken, long endToken, ArenaPacketPool pool) {
    Objects.requireNonNull(pool, "arena packet pool must not be null");
    return drainTokenChannel(tokenPoller, emptyToken, endToken, pool::releaseToken);
  }

  public static DrainSummary drainTokenChannel(LongSupplier tokenPoller, ArenaPacketPool pool) {
    return drainTokenChannel(tokenPoller, EMPTY_TOKEN, END_TOKEN, pool);
  }

  public static DrainSummary drainTokenQueue(
      BlockingQueue<Long> queue, long endToken, LongPredicate tokenReleaser) {
    Objects.requireNonNull(queue, "token queue must not be null");
    Objects.requireNonNull(tokenReleaser, "tokenReleaser must not be null");
    int polled = 0;
    int released = 0;
    int skippedSentinels = 0;
    int rejected = 0;
    for (Long boxed = queue.poll(); boxed != null; boxed = queue.poll()) {
      polled++;
      long token = boxed.longValue();
      if (token == endToken) {
        skippedSentinels++;
        continue;
      }
      if (releaseTokenIsolated(tokenReleaser, token)) {
        released++;
      } else {
        rejected++;
      }
    }
    return new DrainSummary(polled, released, skippedSentinels, rejected);
  }

  public static DrainSummary drainTokenQueue(
      BlockingQueue<Long> queue, long endToken, ArenaPacketPool pool) {
    Objects.requireNonNull(pool, "arena packet pool must not be null");
    return drainTokenQueue(queue, endToken, pool::releaseToken);
  }

  public static DrainSummary drainTokenQueue(BlockingQueue<Long> queue, ArenaPacketPool pool) {
    return drainTokenQueue(queue, END_TOKEN, pool);
  }

  public static <T> DrainSummary drainObjectQueue(
      BlockingQueue<T> queue, T sentinel, Consumer<T> releaser) {
    Objects.requireNonNull(queue, "replay queue must not be null");
    Objects.requireNonNull(releaser, "slot releaser must not be null");
    int polled = 0;
    int released = 0;
    int skippedSentinels = 0;
    int rejected = 0;
    for (T slot = queue.poll(); slot != null; slot = queue.poll()) {
      polled++;
      if (sentinel != null && slot == sentinel) {
        skippedSentinels++;
        continue;
      }
      if (releaseObjectIsolated(releaser, slot)) {
        released++;
      } else {
        rejected++;
      }
    }
    return new DrainSummary(polled, released, skippedSentinels, rejected);
  }

  public static DrainSummary drainFrameQueue(
      BlockingQueue<int[][]> queue, int[][] sentinel, ArenaPacketPool pool) {
    Objects.requireNonNull(pool, "arena packet pool must not be null");
    return drainObjectQueue(queue, sentinel, pool::release);
  }

  public static DrainSummary abortAndDrain(
      Runnable markCancelled,
      Runnable offerSentinel,
      Thread worker,
      long joinTimeoutMillis,
      Supplier<DrainSummary> drainAction) {
    Objects.requireNonNull(markCancelled, "markCancelled must not be null");
    Objects.requireNonNull(drainAction, "drainAction must not be null");
    if (joinTimeoutMillis < 0L) {
      throw new IllegalArgumentException("joinTimeoutMillis must be non-negative");
    }
    markCancelled.run();
    if (offerSentinel != null) {
      offerSentinel.run();
    }
    stopWorker(worker, joinTimeoutMillis);
    return drainAction.get();
  }

  public static DrainSummary abortAndDrainFrames(
      Runnable markCancelled,
      BlockingQueue<int[][]> queue,
      int[][] sentinel,
      Thread worker,
      long joinTimeoutMillis,
      ArenaPacketPool pool) {
    Objects.requireNonNull(queue, "replay queue must not be null");
    Objects.requireNonNull(pool, "arena packet pool must not be null");
    Runnable signalEnd = sentinel == null ? null : () -> queue.offer(sentinel);
    return abortAndDrain(
        markCancelled,
        signalEnd,
        worker,
        joinTimeoutMillis,
        () -> drainFrameQueue(queue, sentinel, pool));
  }

  public static DrainSummary abortAndDrainTokens(
      Runnable markCancelled,
      BlockingQueue<Long> queue,
      long endToken,
      Thread worker,
      long joinTimeoutMillis,
      ArenaPacketPool pool) {
    Objects.requireNonNull(queue, "token queue must not be null");
    Objects.requireNonNull(pool, "arena packet pool must not be null");
    return abortAndDrain(
        markCancelled,
        () -> queue.offer(Long.valueOf(endToken)),
        worker,
        joinTimeoutMillis,
        () -> drainTokenQueue(queue, endToken, pool));
  }

  private static void stopWorker(Thread worker, long joinTimeoutMillis) {
    if (worker == null || worker == Thread.currentThread() || !worker.isAlive()) {
      return;
    }
    worker.interrupt();
    try {
      worker.join(joinTimeoutMillis);
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
    }
  }

  private static boolean releaseTokenIsolated(LongPredicate tokenReleaser, long token) {
    try {
      return tokenReleaser.test(token);
    } catch (RuntimeException ex) {
      return false;
    }
  }

  private static <T> boolean releaseObjectIsolated(Consumer<T> releaser, T slot) {
    try {
      releaser.accept(slot);
      return true;
    } catch (RuntimeException ex) {
      return false;
    }
  }
}

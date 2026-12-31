// 【模块职责】单连接黑洞粘包分批续读防线胶囊，区分合法弱网突发与恶意洪泛并调度 EventLoop 续读。
// 【上游入口与下游输出】ConnectionHandler.allowDispatch 触发单次读帧上限时调用；通过 EventLoop 续读 pump() 或回调断线。
// 【线程模型与不变量】严格绑定单连接 Netty EventLoop 线程，全程无锁；续读不跳过、不重复解密 S-box 字节流。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整阈值或状态机后运行 ChaosNetworkPartitionDropTest 验证 70 帧零错位与洪泛拦截。
package org.jfzr.redteam.guards;

import io.netty.util.concurrent.EventExecutor;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.session.Stage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L094_BlackoutBurstDrainGuard {
  private static final Logger log = LoggerFactory.getLogger(L094_BlackoutBurstDrainGuard.class);

  public static final String PROP_MAX_PPS_WORLD_STATUS = "jfzr.net.maxPps.worldstatus";
  public static final String PROP_MAX_PPS_GATEWAY = "jfzr.net.maxPps.gateway";
  public static final String PROP_MAX_PPS_GAME = "jfzr.net.maxPps.game";
  public static final String PROP_MAX_BPS = "jfzr.net.maxBps";
  public static final String PROP_MAX_FRAMES_PER_READ = "jfzr.net.maxFramesPerRead";
  public static final String PROP_MAX_ACC_BYTES = "jfzr.net.maxAccBytes";

  public static final int DEFAULT_MAX_PPS_WORLD_STATUS = 16;
  public static final int DEFAULT_MAX_PPS_GATEWAY = 32;
  public static final int DEFAULT_MAX_PPS_GAME = 200;
  public static final int DEFAULT_MAX_BPS = 256 * 1024;
  public static final int DEFAULT_MAX_FRAMES_PER_READ = 64;
  public static final int DEFAULT_MAX_ACC_BYTES = 2 * FrameCodec.MAX_FRAME_U16;

  private static final int WINDOW_BUCKETS = 10;
  private static final long BUCKET_NANOS = TimeUnit.SECONDS.toNanos(1) / WINDOW_BUCKETS;

  public enum Decision {
    DISPATCH,
    YIELD_AND_RESCHEDULE,
    CLOSE_PPS_FLOOD,
    CLOSE_BPS_FLOOD,
    CLOSE_BUFFER_OVERFLOW,
    CLOSE_CHANNEL_INACTIVE;

    public boolean shouldClose() {
      return this != DISPATCH && this != YIELD_AND_RESCHEDULE;
    }
  }

  private final int maxFramesPerSec;
  private final int maxBytesPerSec;
  private final int maxFramesPerRead;
  private final int maxPendingBytes;

  private final int[] frameBuckets = new int[WINDOW_BUCKETS];
  private final int[] byteBuckets = new int[WINDOW_BUCKETS];
  private long windowBucketIndex;
  private boolean windowInitialized;
  private int windowFrames;
  private int windowBytes;

  private boolean drainScheduled;
  private boolean closed;
  private int yieldCount;
  private int resumedCount;
  private int rejectedFloodCount;
  private Decision lastDecision = Decision.DISPATCH;

  public L094_BlackoutBurstDrainGuard(Stage stage) {
    this(
        resolveMaxPps(Objects.requireNonNull(stage, "stage")),
        readPositiveInt(PROP_MAX_BPS, DEFAULT_MAX_BPS),
        readPositiveInt(PROP_MAX_FRAMES_PER_READ, DEFAULT_MAX_FRAMES_PER_READ),
        readPositiveInt(PROP_MAX_ACC_BYTES, DEFAULT_MAX_ACC_BYTES));
  }

  public L094_BlackoutBurstDrainGuard(
      int maxFramesPerSec, int maxBytesPerSec, int maxFramesPerRead, int maxPendingBytes) {
    if (maxFramesPerSec <= 0 || maxBytesPerSec <= 0 || maxFramesPerRead <= 0 || maxPendingBytes <= 0) {
      throw new IllegalArgumentException("所有配额与缓冲上限必须大于 0");
    }
    this.maxFramesPerSec = maxFramesPerSec;
    this.maxBytesPerSec = maxBytesPerSec;
    this.maxFramesPerRead = maxFramesPerRead;
    this.maxPendingBytes = maxPendingBytes;
  }

  public void reset() {
    Arrays.fill(this.frameBuckets, 0);
    Arrays.fill(this.byteBuckets, 0);
    this.windowBucketIndex = 0L;
    this.windowInitialized = false;
    this.windowFrames = 0;
    this.windowBytes = 0;
    this.drainScheduled = false;
    this.closed = false;
    this.yieldCount = 0;
    this.resumedCount = 0;
    this.rejectedFloodCount = 0;
    this.lastDecision = Decision.DISPATCH;
  }

  public void markClosed() {
    this.closed = true;
    this.drainScheduled = false;
  }

  /**
   * 独立模式：记录入站字节并校验 1 秒字节速率与待处理缓冲上限。
   */
  public Decision admitInboundBytes(long nowNanos, int incomingBytes, int currentPendingBytes) {
    if (this.closed) {
      return recordDecision(Decision.CLOSE_CHANNEL_INACTIVE);
    }
    if (incomingBytes < 0 || currentPendingBytes < 0) {
      throw new IllegalArgumentException("入站或待处理字节数不能为负");
    }
    this.advanceWindow(nowNanos);
    if ((long) this.windowBytes + incomingBytes > this.maxBytesPerSec) {
      this.rejectedFloodCount++;
      return recordDecision(Decision.CLOSE_BPS_FLOOD);
    }
    if ((long) currentPendingBytes + incomingBytes > this.maxPendingBytes) {
      this.rejectedFloodCount++;
      return recordDecision(Decision.CLOSE_BUFFER_OVERFLOW);
    }
    int slot = Math.floorMod(this.windowBucketIndex, WINDOW_BUCKETS);
    this.byteBuckets[slot] += incomingBytes;
    this.windowBytes += incomingBytes;
    return recordDecision(Decision.DISPATCH);
  }

  /**
   * 独立模式：在每帧解码前判定放行、让出续读或洪泛断线。
   * 仅在返回 DISPATCH 时消费 1 帧滑窗配额；返回 YIELD_AND_RESCHEDULE 时不推进滑窗与密流。
   */
  public Decision evaluateDispatch(int dispatchedInPump, int pendingBytes, long nowNanos) {
    if (this.closed) {
      return recordDecision(Decision.CLOSE_CHANNEL_INACTIVE);
    }
    this.advanceWindow(nowNanos);
    Decision quotaCheck = checkQuotaBounds(this.windowFrames, this.windowBytes, pendingBytes);
    if (quotaCheck != Decision.DISPATCH) {
      this.rejectedFloodCount++;
      return recordDecision(quotaCheck);
    }
    if (dispatchedInPump >= this.maxFramesPerRead) {
      return recordDecision(Decision.YIELD_AND_RESCHEDULE);
    }
    int slot = Math.floorMod(this.windowBucketIndex, WINDOW_BUCKETS);
    this.frameBuckets[slot]++;
    this.windowFrames++;
    return recordDecision(Decision.DISPATCH);
  }

  /**
   * 复用外部 InboundRateLimiter 滑窗计数：在单次读满 maxFramesPerRead 帧时判定让出或踢出。
   */
  public Decision evaluateReadOverflow(int externalWindowFrames, int externalWindowBytes, int pendingBytes) {
    if (this.closed) {
      return recordDecision(Decision.CLOSE_CHANNEL_INACTIVE);
    }
    Decision quotaCheck = checkQuotaBounds(externalWindowFrames, externalWindowBytes, pendingBytes);
    if (quotaCheck != Decision.DISPATCH) {
      this.rejectedFloodCount++;
      return recordDecision(quotaCheck);
    }
    return recordDecision(Decision.YIELD_AND_RESCHEDULE);
  }

  /**
   * 次日 1 行接线入口：供 ConnectionHandler.allowDispatch 在 dispatchedInPump >= maxFramesPerRead 时调用。
   * 返回值恒为 false（终止当前 pump 循环），合法突发将投递下一轮 EventLoop 续读，恶意洪泛立即回调断线。
   */
  public boolean handlePerReadBudgetReached(
      EventExecutor eventLoop,
      int externalWindowFrames,
      int externalWindowBytes,
      int pendingBytes,
      Runnable resumePump,
      Runnable closeChannel) {
    Objects.requireNonNull(resumePump, "resumePump");
    Objects.requireNonNull(closeChannel, "closeChannel");
    Decision decision = evaluateReadOverflow(externalWindowFrames, externalWindowBytes, pendingBytes);
    if (decision.shouldClose()) {
      this.markClosed();
      closeChannel.run();
      return false;
    }
    if (pendingBytes <= 0) {
      return false;
    }
    if (!scheduleResume(eventLoop, resumePump)) {
      this.markClosed();
      this.rejectedFloodCount++;
      recordDecision(Decision.CLOSE_CHANNEL_INACTIVE);
      closeChannel.run();
    }
    return false;
  }

  /**
   * 幂等投递下一轮 EventLoop 续读任务，确保同一连接不会重复排队且断线后不执行。
   */
  public boolean scheduleResume(EventExecutor eventLoop, Runnable resumePump) {
    Objects.requireNonNull(resumePump, "resumePump");
    if (this.closed || eventLoop == null || eventLoop.isShuttingDown()) {
      return false;
    }
    if (this.drainScheduled) {
      return true;
    }
    this.drainScheduled = true;
    this.yieldCount++;
    eventLoop.execute(
        () -> {
          this.drainScheduled = false;
          if (this.closed) {
            return;
          }
          this.resumedCount++;
          resumePump.run();
        });
    return true;
  }

  private Decision checkQuotaBounds(int currentFrames, int currentBytes, int pendingBytes) {
    if (pendingBytes > this.maxPendingBytes) {
      return Decision.CLOSE_BUFFER_OVERFLOW;
    }
    if (currentBytes > this.maxBytesPerSec) {
      return Decision.CLOSE_BPS_FLOOD;
    }
    if (currentFrames >= this.maxFramesPerSec) {
      return Decision.CLOSE_PPS_FLOOD;
    }
    return Decision.DISPATCH;
  }

  private void advanceWindow(long nowNanos) {
    long bucket = Math.floorDiv(nowNanos, BUCKET_NANOS);
    if (!this.windowInitialized) {
      this.windowBucketIndex = bucket;
      this.windowInitialized = true;
      return;
    }
    long delta = bucket - this.windowBucketIndex;
    if (delta <= 0L) {
      return;
    }
    if (delta >= WINDOW_BUCKETS) {
      clearWindowBuckets();
      this.windowBucketIndex = bucket;
      return;
    }
    for (long step = 1L; step <= delta; step++) {
      int slot = Math.floorMod(this.windowBucketIndex + step, WINDOW_BUCKETS);
      this.windowFrames -= this.frameBuckets[slot];
      this.windowBytes -= this.byteBuckets[slot];
      this.frameBuckets[slot] = 0;
      this.byteBuckets[slot] = 0;
    }
    this.windowBucketIndex = bucket;
  }

  private void clearWindowBuckets() {
    Arrays.fill(this.frameBuckets, 0);
    Arrays.fill(this.byteBuckets, 0);
    this.windowFrames = 0;
    this.windowBytes = 0;
  }

  private Decision recordDecision(Decision decision) {
    this.lastDecision = decision;
    return decision;
  }

  private static int resolveMaxPps(Stage stage) {
    return switch (stage) {
      case WORLD_STATUS -> readPositiveInt(PROP_MAX_PPS_WORLD_STATUS, DEFAULT_MAX_PPS_WORLD_STATUS);
      case GATEWAY -> readPositiveInt(PROP_MAX_PPS_GATEWAY, DEFAULT_MAX_PPS_GATEWAY);
      case GAME -> readPositiveInt(PROP_MAX_PPS_GAME, DEFAULT_MAX_PPS_GAME);
    };
  }

  private static int readPositiveInt(String property, int fallback) {
    String raw = System.getProperty(property);
    if (raw == null || raw.isBlank()) {
      return fallback;
    }
    try {
      int parsed = Integer.parseInt(raw.trim());
      return parsed > 0 ? parsed : fallback;
    } catch (NumberFormatException ex) {
      log.warn("无效整型配置 {}='{}'，回退默认值 {}", property, raw, fallback);
      return fallback;
    }
  }

  public int maxFramesPerSec() {
    return this.maxFramesPerSec;
  }

  public int maxBytesPerSec() {
    return this.maxBytesPerSec;
  }

  public int maxFramesPerRead() {
    return this.maxFramesPerRead;
  }

  public int maxPendingBytes() {
    return this.maxPendingBytes;
  }

  public int windowFrames() {
    return this.windowFrames;
  }

  public int windowBytes() {
    return this.windowBytes;
  }

  public boolean drainScheduled() {
    return this.drainScheduled;
  }

  public boolean isClosed() {
    return this.closed;
  }

  public int yieldCount() {
    return this.yieldCount;
  }

  public int resumedCount() {
    return this.resumedCount;
  }

  public int rejectedFloodCount() {
    return this.rejectedFloodCount;
  }

  public Decision lastDecision() {
    return this.lastDecision;
  }
}

// 【模块职责】单连接 100ms 子窗口平滑排空防线胶囊，区分合法黑洞突发延迟排空与恶意洪泛硬断连。
// 【上游入口与下游输出】ConnectionHandler.allowDispatch 触发 100ms 子窗口上限时调用；通过 EventLoop 延迟续读并控制 autoRead 或回调断线。
// 【线程模型与不变量】严格绑定单连接 Netty EventLoop 线程，全程无锁；延迟排空期间暂停 autoRead 防缓冲越界且不推进 S-box 密流。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整阈值或决策逻辑后运行 L094_BlackoutSubWindowPacingTest 验证 70 帧零误踢与 201 pps 拦截。
package org.jfzr.redteam.guards;

import io.netty.channel.Channel;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import org.jfzr.net.InboundRateLimiter;
import org.jfzr.protocol.FrameCodec;

public final class L094_BlackoutSubWindowPacingGuard {
  public static final int DEFAULT_MAX_PPS_GAME = InboundRateLimiter.DEFAULT_MAX_PPS_GAME;
  public static final int DEFAULT_MAX_BURST_100MS_GAME = InboundRateLimiter.DEFAULT_MAX_BURST_GAME;
  public static final int DEFAULT_MAX_BPS_GAME = InboundRateLimiter.DEFAULT_MAX_BPS;
  public static final int DEFAULT_MAX_FRAMES_PER_READ_UNAUTH =
      InboundRateLimiter.DEFAULT_MAX_FRAMES_PER_READ_UNAUTH;
  public static final int DEFAULT_MAX_FRAMES_PER_READ_GAME =
      InboundRateLimiter.DEFAULT_MAX_FRAMES_PER_READ_GAME;
  public static final int DEFAULT_MAX_ACC_BYTES = 2 * FrameCodec.MAX_FRAME_U16;

  public static final long BUCKET_NANOS = TimeUnit.MILLISECONDS.toNanos(100);
  public static final long MIN_DEFER_MS = 1L;
  public static final long MAX_DEFER_MS = 100L;

  public enum Action {
    ALLOW,
    DEFER_NEXT_BUCKET,
    CLOSE_RATE_LIMIT
  }

  public record Decision(Action action, long delayMs, String reason) {
    public Decision {
      Objects.requireNonNull(action, "action");
      Objects.requireNonNull(reason, "reason");
      if (delayMs < 0L) {
        throw new IllegalArgumentException("delayMs cannot be negative");
      }
    }

    public static Decision allow() {
      return new Decision(Action.ALLOW, 0L, "allow");
    }

    public static Decision deferNextBucket(long delayMs, String reason) {
      long bounded = Math.min(MAX_DEFER_MS, Math.max(MIN_DEFER_MS, delayMs));
      return new Decision(Action.DEFER_NEXT_BUCKET, bounded, reason);
    }

    public static Decision closeRateLimit(String reason) {
      return new Decision(Action.CLOSE_RATE_LIMIT, 0L, reason);
    }

    public boolean isAllow() {
      return this.action == Action.ALLOW;
    }

    public boolean isDefer() {
      return this.action == Action.DEFER_NEXT_BUCKET;
    }

    public boolean isClose() {
      return this.action == Action.CLOSE_RATE_LIMIT;
    }
  }

  private boolean deferScheduled;
  private boolean autoReadPaused;
  private boolean closed;
  private int deferCount;
  private int resumedCount;
  private int closeCount;
  private Decision lastDecision = Decision.allow();

  public L094_BlackoutSubWindowPacingGuard() {}

  /**
   * 评估当前待派发帧的 100ms 子窗口与 1s 窗口突发决策。
   * 未超 1s 上限但触达 100ms 桶上限的已认证连接返回 DEFER_NEXT_BUCKET(delayMs)，
   * 触发 1s 上限或未认证阶段超限时返回 CLOSE_RATE_LIMIT。
   */
  public static Decision evaluateBurstDecision(
      boolean unauth,
      int windowFrames,
      int maxPps,
      int subWindowFrames,
      int maxBurst100Ms,
      long nanosUntilNextBucket) {
    if (maxPps <= 0 || maxBurst100Ms <= 0 || windowFrames < 0 || subWindowFrames < 0) {
      return Decision.closeRateLimit("限流参数非法");
    }
    if ((long) windowFrames + 1L > maxPps) {
      return Decision.closeRateLimit("1s帧速率超限");
    }
    if ((long) subWindowFrames + 1L > maxBurst100Ms) {
      if (unauth) {
        return Decision.closeRateLimit("未认证100ms突发超限");
      }
      long delayMs = computeDeferDelayMs(nanosUntilNextBucket);
      return Decision.deferNextBucket(delayMs, "100ms子窗口平滑排空");
    }
    return Decision.allow();
  }

  /**
   * 叠加 1s 字节预算与累计缓冲上限的完整评估入口，防止延迟排空期间缓冲超过 DEFAULT_MAX_ACC_BYTES。
   */
  public static Decision evaluateBurstDecisionWithBudget(
      boolean unauth,
      int windowFrames,
      int maxPps,
      int subWindowFrames,
      int maxBurst100Ms,
      int windowBytes,
      int maxBps,
      int pendingBytes,
      int maxAccBytes,
      long nanosUntilNextBucket) {
    if (maxBps <= 0 || maxAccBytes <= 0 || windowBytes < 0 || pendingBytes < 0) {
      return Decision.closeRateLimit("字节或缓冲参数非法");
    }
    if (windowBytes > maxBps) {
      return Decision.closeRateLimit("1s字节速率超限");
    }
    if (pendingBytes > maxAccBytes) {
      return Decision.closeRateLimit("累计缓冲超限");
    }
    return evaluateBurstDecision(
        unauth, windowFrames, maxPps, subWindowFrames, maxBurst100Ms, nanosUntilNextBucket);
  }

  /**
   * 计算距离下一个 100ms 桶边界的剩余纳秒数，兼容时钟倒退或跨桶场景。
   */
  public static long nanosUntilNextBucket(long nowNanos, long currentBucketStartNanos) {
    long elapsed = nowNanos - currentBucketStartNanos;
    if (elapsed < 0L) {
      return BUCKET_NANOS;
    }
    long offsetInBucket = elapsed % BUCKET_NANOS;
    long remaining = BUCKET_NANOS - offsetInBucket;
    return remaining <= 0L ? BUCKET_NANOS : remaining;
  }

  /**
   * 将纳秒剩余时间向上取整为 [1ms, 100ms] 延迟，避免负值或 0ms 忙等。
   */
  public static long computeDeferDelayMs(long nanosUntilNextBucket) {
    if (nanosUntilNextBucket <= 0L) {
      return MIN_DEFER_MS;
    }
    long capped = Math.min(nanosUntilNextBucket, BUCKET_NANOS);
    long ceilMs = (capped + 999_999L) / 1_000_000L;
    return Math.min(MAX_DEFER_MS, Math.max(MIN_DEFER_MS, ceilMs));
  }

  /**
   * 单行接线入口：在 InboundRateLimiter.tryConsumeFrame 返回 false 时调用。
   * 返回 DEFER_NEXT_BUCKET 时暂停 autoRead 并幂等排程下一 100ms 桶续读；返回 CLOSE_RATE_LIMIT 时触发断连。
   */
  public Decision handleSubWindowLimit(
      Channel channel,
      InboundRateLimiter rateLimiter,
      boolean unauth,
      int pendingBytes,
      long nanosUntilNextBucket,
      Runnable resumePump,
      Runnable closeAction) {
    Objects.requireNonNull(channel, "channel");
    Objects.requireNonNull(rateLimiter, "rateLimiter");
    Objects.requireNonNull(resumePump, "resumePump");
    Objects.requireNonNull(closeAction, "closeAction");
    if (this.closed || !channel.isActive()) {
      return recordDecision(Decision.closeRateLimit("通道已关闭"));
    }
    Decision decision =
        evaluateBurstDecisionWithBudget(
            unauth,
            rateLimiter.windowFrames(),
            rateLimiter.maxFramesPerSec(),
            rateLimiter.subWindowFrames(),
            rateLimiter.maxBurstFramesPer100Ms(),
            rateLimiter.windowBytes(),
            rateLimiter.maxBytesPerSec(),
            pendingBytes,
            rateLimiter.maxAccBytes(),
            nanosUntilNextBucket);
    if (decision.isDefer()) {
      applyBackpressureAndSchedule(channel, decision.delayMs(), resumePump);
      return recordDecision(decision);
    }
    if (decision.isClose()) {
      this.closed = true;
      this.deferScheduled = false;
      this.closeCount++;
      closeAction.run();
      return recordDecision(decision);
    }
    return recordDecision(decision);
  }

  private void applyBackpressureAndSchedule(Channel channel, long delayMs, Runnable resumePump) {
    if (!this.autoReadPaused && channel.config().isAutoRead()) {
      channel.config().setAutoRead(false);
      this.autoReadPaused = true;
    }
    if (this.deferScheduled) {
      return;
    }
    this.deferScheduled = true;
    this.deferCount++;
    channel
        .eventLoop()
        .schedule(
            () -> {
              this.deferScheduled = false;
              if (this.closed || !channel.isActive()) {
                return;
              }
              this.resumedCount++;
              resumePump.run();
            },
            delayMs,
            TimeUnit.MILLISECONDS);
  }

  /**
   * 当积压缓冲已排空且不再需要延迟续读时，恢复通道 autoRead。
   */
  public void restoreAutoReadIfPaused(Channel channel) {
    if (!this.autoReadPaused || this.closed || channel == null || !channel.isActive()) {
      return;
    }
    this.autoReadPaused = false;
    channel.config().setAutoRead(true);
  }

  public void reset() {
    this.deferScheduled = false;
    this.autoReadPaused = false;
    this.closed = false;
    this.deferCount = 0;
    this.resumedCount = 0;
    this.closeCount = 0;
    this.lastDecision = Decision.allow();
  }

  public void markClosed() {
    this.closed = true;
    this.deferScheduled = false;
    this.autoReadPaused = false;
  }

  public boolean deferScheduled() {
    return this.deferScheduled;
  }

  public boolean autoReadPaused() {
    return this.autoReadPaused;
  }

  public boolean closed() {
    return this.closed;
  }

  public int deferCount() {
    return this.deferCount;
  }

  public int resumedCount() {
    return this.resumedCount;
  }

  public int closeCount() {
    return this.closeCount;
  }

  public Decision lastDecision() {
    return this.lastDecision;
  }

  private Decision recordDecision(Decision decision) {
    this.lastDecision = decision;
    return decision;
  }
}

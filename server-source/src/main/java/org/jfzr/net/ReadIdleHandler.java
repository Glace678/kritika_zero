// 【模块职责】监控单连接入站读空闲时长与预认证硬截止时间，超时后触发 READER_IDLE 或强制关闭通道。
// 【上游入口与下游输出】TcpService 始终安装在 ConnectionHandler 之前，认证完成后由 ConnectionHandler 取消预认证截止任务。
// 【线程模型与不变量】所有读写与定时回调均运行于通道事件循环；服务端出站写入不重置读空闲计时，预认证截止任务单调不可续命。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整超时逻辑后跑 Phase4TransportRegression、TcpEventLoopOwnershipRegression 与 L046PreAuthSlowlorisTest。
package org.jfzr.net;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import org.jfzr.session.Stage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class ReadIdleHandler extends ChannelInboundHandlerAdapter {
  private static final Logger log = LoggerFactory.getLogger(ReadIdleHandler.class);

  public static final String PROP_READER_IDLE_SEC = "jfzr.net.readerIdleSec";
  public static final String PROP_WORLD_STATUS_READER_IDLE_SEC = "jfzr.net.worldStatusReaderIdleSec";
  public static final String PROP_PRE_AUTH_DEADLINE_SEC = "jfzr.net.preAuthDeadlineSec";
  public static final int DEFAULT_READER_IDLE_SEC = 45;
  public static final int DEFAULT_WORLD_STATUS_READER_IDLE_SEC = 15;
  public static final int MIN_READER_IDLE_SEC = 5;
  public static final int DEFAULT_PRE_AUTH_DEADLINE_SEC = 10;
  public static final int MIN_PRE_AUTH_DEADLINE_SEC = 3;
  public static final int MAX_PRE_AUTH_DEADLINE_SEC = 30;

  private static final AtomicLong PRE_AUTH_TIMEOUT_COUNT = new AtomicLong();

  enum ReadIdleEvent {
    READER_IDLE
  }

  private final long readerIdleNanos;
  private final long preAuthDeadlineNanos;
  private final LongSupplier clock;
  private long lastReadNanos;
  private ScheduledFuture<?> timeoutFuture;
  private ScheduledFuture<?> preAuthDeadlineFuture;
  private BooleanSupplier authProbe;
  private boolean authenticated;
  private boolean destroyed;

  ReadIdleHandler(long readerIdleMillis) {
    this(readerIdleMillis, resolvePreAuthDeadlineMs());
  }

  ReadIdleHandler(long readerIdleMillis, long preAuthDeadlineMillis) {
    this(
        TimeUnit.MILLISECONDS.toNanos(
            readerIdleMillis > 0L
                ? readerIdleMillis
                : TimeUnit.SECONDS.toMillis(DEFAULT_READER_IDLE_SEC)),
        TimeUnit.MILLISECONDS.toNanos(Math.max(0L, preAuthDeadlineMillis)),
        System::nanoTime);
  }

  ReadIdleHandler(long readerIdleNanos, LongSupplier clock) {
    this(readerIdleNanos, 0L, clock);
  }

  public ReadIdleHandler(long readerIdleNanos, long preAuthDeadlineNanos, LongSupplier clock) {
    this.readerIdleNanos = Math.max(0L, readerIdleNanos);
    this.preAuthDeadlineNanos = Math.max(0L, preAuthDeadlineNanos);
    this.clock = clock;
  }

  public static long resolveIdleTimeoutMs(Stage stage) {
    String prop =
        stage == Stage.WORLD_STATUS ? PROP_WORLD_STATUS_READER_IDLE_SEC : PROP_READER_IDLE_SEC;
    int defaultSec =
        stage == Stage.WORLD_STATUS ? DEFAULT_WORLD_STATUS_READER_IDLE_SEC : DEFAULT_READER_IDLE_SEC;
    int resolvedSec = readPositiveClampedSeconds(prop, defaultSec, MIN_READER_IDLE_SEC, Integer.MAX_VALUE);
    return TimeUnit.SECONDS.toMillis(resolvedSec);
  }

  static long defaultTimeoutMillis(Stage stage) {
    return resolveIdleTimeoutMs(stage);
  }

  public static long resolvePreAuthDeadlineMs() {
    int resolvedSec =
        readPositiveClampedSeconds(
            PROP_PRE_AUTH_DEADLINE_SEC,
            DEFAULT_PRE_AUTH_DEADLINE_SEC,
            MIN_PRE_AUTH_DEADLINE_SEC,
            MAX_PRE_AUTH_DEADLINE_SEC);
    return TimeUnit.SECONDS.toMillis(resolvedSec);
  }

  public static long preAuthTimeoutCount() {
    return PRE_AUTH_TIMEOUT_COUNT.get();
  }

  private static int readPositiveClampedSeconds(
      String property, int defaultSec, int minSec, int maxSec) {
    String raw = System.getProperty(property);
    if (raw == null || raw.isBlank()) {
      return defaultSec;
    }
    try {
      int parsed = Integer.parseInt(raw.trim());
      if (parsed <= 0) {
        log.warn("Invalid non-positive property {}='{}', falling back to {}s", property, raw, defaultSec);
        return defaultSec;
      }
      int clamped = Math.min(maxSec, Math.max(minSec, parsed));
      if (clamped != parsed) {
        log.warn("Clamped property {}={}s to {}s", property, parsed, clamped);
      }
      return clamped;
    } catch (NumberFormatException ex) {
      log.warn("Unparseable integer property {}='{}', falling back to {}s", property, raw, defaultSec);
      return defaultSec;
    }
  }

  @Override
  public void handlerAdded(ChannelHandlerContext ctx) {
    if (ctx.channel().isActive() && ctx.channel().isRegistered()) {
      initialize(ctx);
    }
  }

  @Override
  public void channelRegistered(ChannelHandlerContext ctx) {
    if (ctx.channel().isActive()) {
      initialize(ctx);
    }
    ctx.fireChannelRegistered();
  }

  @Override
  public void channelActive(ChannelHandlerContext ctx) {
    initialize(ctx);
    ctx.fireChannelActive();
  }

  void recordReadProgress() {
    if (!this.destroyed) {
      this.lastReadNanos = this.clock.getAsLong();
    }
  }

  static void recordReadProgress(Channel channel) {
    if (channel == null) {
      return;
    }
    ReadIdleHandler handler = channel.pipeline().get(ReadIdleHandler.class);
    if (handler != null) {
      handler.recordReadProgress();
    }
  }

  void bindAuthProbe(BooleanSupplier probe) {
    this.authProbe = probe;
    if (!this.authenticated && !this.destroyed && probe != null && probe.getAsBoolean()) {
      this.markAuthenticated();
    }
  }

  static void bindAuthProbe(Channel channel, BooleanSupplier probe) {
    if (channel == null) {
      return;
    }
    ReadIdleHandler handler = channel.pipeline().get(ReadIdleHandler.class);
    if (handler != null) {
      handler.bindAuthProbe(probe);
    }
  }

  void markAuthenticated() {
    this.authenticated = true;
    if (this.preAuthDeadlineFuture != null) {
      this.preAuthDeadlineFuture.cancel(false);
      this.preAuthDeadlineFuture = null;
    }
  }

  public static void markAuthenticated(Channel channel) {
    if (channel == null) {
      return;
    }
    ReadIdleHandler handler = channel.pipeline().get(ReadIdleHandler.class);
    if (handler != null) {
      handler.markAuthenticated();
    }
  }

  @Override
  public void channelInactive(ChannelHandlerContext ctx) {
    destroy();
    ctx.fireChannelInactive();
  }

  @Override
  public void handlerRemoved(ChannelHandlerContext ctx) {
    destroy();
  }

  private void initialize(ChannelHandlerContext ctx) {
    if (this.destroyed) {
      return;
    }
    if (this.readerIdleNanos > 0L && this.timeoutFuture == null) {
      this.lastReadNanos = this.clock.getAsLong();
      scheduleCheck(ctx, this.readerIdleNanos);
    }
    if (this.preAuthDeadlineNanos > 0L && !this.authenticated && this.preAuthDeadlineFuture == null) {
      this.preAuthDeadlineFuture =
          ctx.executor()
              .schedule(
                  () -> onPreAuthDeadline(ctx),
                  Math.max(1L, this.preAuthDeadlineNanos),
                  TimeUnit.NANOSECONDS);
    }
  }

  private void onPreAuthDeadline(ChannelHandlerContext ctx) {
    if (this.destroyed || this.authenticated || !ctx.channel().isOpen()) {
      return;
    }
    if (this.authProbe != null && this.authProbe.getAsBoolean()) {
      this.markAuthenticated();
      return;
    }
    long count = PRE_AUTH_TIMEOUT_COUNT.incrementAndGet();
    log.warn(
        "[readIdle] 预认证截止超时 ({}ms, total={}) remote={} —— 强制断开",
        TimeUnit.NANOSECONDS.toMillis(this.preAuthDeadlineNanos),
        count,
        ctx.channel().remoteAddress());
    ctx.close();
  }

  private void scheduleCheck(ChannelHandlerContext ctx, long delayNanos) {
    if (this.destroyed || !ctx.channel().isOpen()) {
      return;
    }
    this.timeoutFuture =
        ctx.executor().schedule(() -> checkIdle(ctx), Math.max(1L, delayNanos), TimeUnit.NANOSECONDS);
  }

  private void checkIdle(ChannelHandlerContext ctx) {
    if (this.destroyed || !ctx.channel().isOpen()) {
      return;
    }
    long elapsed = this.clock.getAsLong() - this.lastReadNanos;
    long remaining = this.readerIdleNanos - elapsed;
    if (remaining <= 0L) {
      scheduleCheck(ctx, this.readerIdleNanos);
      ctx.fireUserEventTriggered(ReadIdleEvent.READER_IDLE);
      return;
    }
    scheduleCheck(ctx, remaining);
  }

  private void destroy() {
    this.destroyed = true;
    this.authProbe = null;
    if (this.timeoutFuture != null) {
      this.timeoutFuture.cancel(false);
      this.timeoutFuture = null;
    }
    if (this.preAuthDeadlineFuture != null) {
      this.preAuthDeadlineFuture.cancel(false);
      this.preAuthDeadlineFuture = null;
    }
  }
}

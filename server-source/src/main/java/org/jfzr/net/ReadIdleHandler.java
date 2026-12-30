// 【模块职责】监控单连接入站读空闲时长并在超时后触发 READER_IDLE 事件。
// 【上游入口与下游输出】TcpService 安装在 ConnectionHandler 之前，超时事件交由下游关闭通道。
// 【线程模型与不变量】所有读写与定时回调均运行于通道事件循环；服务端出站写入不重置读空闲计时。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整超时逻辑后跑 Phase4TransportRegression 与 TcpEventLoopOwnershipRegression。
package org.jfzr.net;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.jfzr.session.Stage;

final class ReadIdleHandler extends ChannelInboundHandlerAdapter {
  static final String PROP_READER_IDLE_SEC = "jfzr.net.readerIdleSec";
  static final String PROP_WORLD_STATUS_READER_IDLE_SEC = "jfzr.net.worldStatusReaderIdleSec";
  static final String PROP_WORLD_STATUS_MAX_LIFETIME_SEC = "jfzr.net.worldStatusMaxLifetimeSec";
  static final int DEFAULT_READER_IDLE_SEC = 45;
  static final int DEFAULT_WORLD_STATUS_READER_IDLE_SEC = 15;
  static final int DEFAULT_WORLD_STATUS_MAX_LIFETIME_SEC = 5;

  enum ReadIdleEvent {
    READER_IDLE
  }

  private final long readerIdleNanos;
  private final long maxLifetimeNanos;
  private final LongSupplier clock;
  private long connectedAtNanos;
  private long lastReadNanos;
  private ScheduledFuture<?> timeoutFuture;
  private boolean destroyed;

  ReadIdleHandler(long readerIdleMillis) {
    this(readerIdleMillis, 0L);
  }

  ReadIdleHandler(long readerIdleMillis, long maxLifetimeMillis) {
    this(
        TimeUnit.MILLISECONDS.toNanos(Math.max(0L, readerIdleMillis)),
        TimeUnit.MILLISECONDS.toNanos(Math.max(0L, maxLifetimeMillis)),
        System::nanoTime);
  }

  ReadIdleHandler(long readerIdleNanos, LongSupplier clock) {
    this(readerIdleNanos, 0L, clock);
  }

  ReadIdleHandler(long readerIdleNanos, long maxLifetimeNanos, LongSupplier clock) {
    this.readerIdleNanos = Math.max(0L, readerIdleNanos);
    this.maxLifetimeNanos = Math.max(0L, maxLifetimeNanos);
    this.clock = clock;
  }

  static long defaultTimeoutMillis(Stage stage) {
    int seconds =
        stage == Stage.WORLD_STATUS
            ? Integer.getInteger(PROP_WORLD_STATUS_READER_IDLE_SEC, DEFAULT_WORLD_STATUS_READER_IDLE_SEC)
            : Integer.getInteger(PROP_READER_IDLE_SEC, DEFAULT_READER_IDLE_SEC);
    if (seconds <= 0) {
      return 0L;
    }
    return TimeUnit.SECONDS.toMillis(seconds);
  }

  static long defaultMaxLifetimeMillis(Stage stage) {
    if (stage != Stage.WORLD_STATUS) {
      return 0L;
    }
    int seconds =
        Integer.getInteger(
            PROP_WORLD_STATUS_MAX_LIFETIME_SEC, DEFAULT_WORLD_STATUS_MAX_LIFETIME_SEC);
    if (seconds <= 0) {
      return 0L;
    }
    return TimeUnit.SECONDS.toMillis(seconds);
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
    if ((this.readerIdleNanos <= 0L && this.maxLifetimeNanos <= 0L)
        || this.timeoutFuture != null
        || this.destroyed) {
      return;
    }
    long now = this.clock.getAsLong();
    this.connectedAtNanos = now;
    this.lastReadNanos = now;
    scheduleCheck(ctx, nextDelayNanos(now));
  }

  private long nextDelayNanos(long now) {
    long delay = Long.MAX_VALUE;
    if (this.readerIdleNanos > 0L) {
      delay = Math.min(delay, this.readerIdleNanos - (now - this.lastReadNanos));
    }
    if (this.maxLifetimeNanos > 0L) {
      delay = Math.min(delay, this.maxLifetimeNanos - (now - this.connectedAtNanos));
    }
    return delay;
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
    long now = this.clock.getAsLong();
    long remaining = nextDelayNanos(now);
    if (remaining <= 0L) {
      long reschedule = this.readerIdleNanos > 0L ? this.readerIdleNanos : this.maxLifetimeNanos;
      scheduleCheck(ctx, reschedule);
      ctx.fireUserEventTriggered(ReadIdleEvent.READER_IDLE);
      return;
    }
    scheduleCheck(ctx, remaining);
  }

  private void destroy() {
    this.destroyed = true;
    if (this.timeoutFuture != null) {
      this.timeoutFuture.cancel(false);
      this.timeoutFuture = null;
    }
  }
}

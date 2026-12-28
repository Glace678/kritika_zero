// 【模块职责】维护会话的空闲判断和保活调度。
// 【上游入口与下游输出】连接层通知加载及写状态，调度器在规定生命周期内安排任务。
// 【线程模型与不变量】保活任务归属会话执行器，关闭后不能继续排入发送。
// 【安全修改指南（供人类与轻量 AI 阅读）】在隔离正常场景验证启动、空闲和取消。
package org.jfzr.net;

import io.netty.channel.Channel;
import io.netty.util.AttributeKey;
import io.netty.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** Idempotent, channel-local scheduling after the existing handshake has established framing. */
public final class KeepAliveScheduler {
  private static final AttributeKey<KeepAliveScheduler> KEY =
      AttributeKey.valueOf(KeepAliveScheduler.class, "state");
  private final Channel channel;
  private final Runnable heartbeat;
  private final LongSupplier clock;
  private final long normalNanos;
  private final long loadingNanos;
  private long lastHeartbeat;
  private long lastWrite;
  private boolean loading;
  private ScheduledFuture<?> next;

  private KeepAliveScheduler(
      Channel channel, int normal, int loading, Runnable heartbeat, LongSupplier clock) {
    this.channel = channel;
    this.heartbeat = heartbeat;
    this.clock = clock;
    this.normalNanos = TimeUnit.SECONDS.toNanos(normal);
    this.loadingNanos = TimeUnit.SECONDS.toNanos(Math.min(normal, loading));
    this.lastHeartbeat = clock.getAsLong();
    this.lastWrite = this.lastHeartbeat;
  }

  public static void start(Channel channel, int seconds, Runnable heartbeat) {
    int normal =
        Math.max(
            1, Math.min(20, Integer.getInteger("jfzr.keepalive.normalSec", Math.min(seconds, 10))));
    int loading = Math.max(6, Math.min(8, Integer.getInteger("jfzr.keepalive.loadingSec", 7)));
    start(channel, normal, loading, heartbeat, System::nanoTime);
  }

  static void start(
      Channel channel, int normal, int loading, Runnable heartbeat, LongSupplier clock) {
    if (!channel.eventLoop().inEventLoop() || !channel.isActive()) {
      return;
    }

    if (channel.attr(KEY).get() != null) {
      return;
    }

    var timer = new KeepAliveScheduler(channel, normal, loading, heartbeat, clock);
    channel.attr(KEY).set(timer);
    WriteBatchScope.useClock(channel, clock);
    channel.closeFuture().addListener(ignored -> timer.cancel());
    timer.schedule();
  }

  static void loading(Channel channel, boolean loading) {
    KeepAliveScheduler timer = channel.attr(KEY).get();
    if (timer == null || timer.loading == loading) {
      return;
    }

    timer.loading = loading;
    timer.cancel();
    timer.schedule();
  }

  static void onWrite(Channel channel) {
    KeepAliveScheduler timer = channel.attr(KEY).get();
    if (timer != null) {
      timer.lastWrite = timer.clock.getAsLong();
    }
  }

  static long quietNanos(Channel channel, long now, long lastRead) {
    KeepAliveScheduler timer = channel.attr(KEY).get();
    if (timer == null) {
      return now - lastRead;
    }

    return Math.min(now - lastRead, now - timer.lastWrite);
  }

  private long interval() {
    return this.loading ? this.loadingNanos : this.normalNanos;
  }

  private void schedule() {
    if (!this.channel.isActive()) {
      return;
    }

    long remaining = this.interval() - (this.clock.getAsLong() - this.lastHeartbeat);
    this.next =
        this.channel.eventLoop().schedule(this::tick, Math.max(remaining, 0), TimeUnit.NANOSECONDS);
  }

  private void tick() {
    if (!this.channel.isActive()) {
      return;
    }

    long now = this.clock.getAsLong();
    if (!this.channel.isWritable() && WriteBatchScope.closeIfStalled(this.channel, now)) {
      return;
    }

    this.lastHeartbeat = now;
    try {
      this.heartbeat.run();
    } catch (RuntimeException failure) {
      this.channel.close();
      throw failure;
    } finally {
      this.schedule();
    }
  }

  private void cancel() {
    if (this.next != null) {
      this.next.cancel(false);
      this.next = null;
    }
  }
}

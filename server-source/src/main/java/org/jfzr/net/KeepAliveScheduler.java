package org.jfzr.net;

import io.netty.channel.Channel;
import io.netty.util.AttributeKey;
import io.netty.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Idempotent, channel-local keepalive scheduler with explicit attribute detachment
 * on disconnect to prevent Channel -> Scheduler -> Session reference retention.
 */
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
      Channel channel, long normalNanos, long loadingNanos, Runnable heartbeat, LongSupplier clock) {
    this.channel = channel;
    this.heartbeat = heartbeat;
    this.clock = clock;
    this.normalNanos = Math.max(1_000_000L, normalNanos);
    this.loadingNanos = Math.max(1_000_000L, Math.min(this.normalNanos, loadingNanos));
    this.lastHeartbeat = clock.getAsLong();
    this.lastWrite = this.lastHeartbeat;
  }

  public static void start(Channel channel, int seconds, Runnable heartbeat) {
    int normal =
        Math.max(1, Math.min(20, Integer.getInteger("jfzr.keepalive.normalSec", Math.min(seconds, 10))));
    int loading = Math.max(6, Math.min(8, Integer.getInteger("jfzr.keepalive.loadingSec", 7)));
    start(channel, normal, loading, heartbeat, System::nanoTime);
  }

  public static void start(Channel channel, long intervalMillis, Runnable heartbeat) {
    if (channel == null || heartbeat == null || !channel.isActive()) return;
    long nanos = TimeUnit.MILLISECONDS.toNanos(Math.max(100L, intervalMillis));
    Runnable install = () -> attach(channel, nanos, nanos, heartbeat, System::nanoTime);
    if (channel.eventLoop().inEventLoop()) {
      install.run();
    } else {
      channel.eventLoop().execute(install);
    }
  }

  static void start(
      Channel channel, int normalSec, int loadingSec, Runnable heartbeat, LongSupplier clock) {
    if (!channel.eventLoop().inEventLoop() || !channel.isActive()) return;
    attach(
        channel,
        TimeUnit.SECONDS.toNanos(normalSec),
        TimeUnit.SECONDS.toNanos(Math.min(normalSec, loadingSec)),
        heartbeat,
        clock);
  }

  private static void attach(
      Channel channel, long normalNanos, long loadingNanos, Runnable heartbeat, LongSupplier clock) {
    if (!channel.isActive() || channel.attr(KEY).get() != null) return;
    KeepAliveScheduler timer =
        new KeepAliveScheduler(channel, normalNanos, loadingNanos, heartbeat, clock);
    channel.attr(KEY).set(timer);
    channel.closeFuture().addListener(ignored -> stop(channel));
    timer.schedule();
  }

  public static void stop(Channel channel) {
    if (channel == null) return;
    KeepAliveScheduler timer = channel.attr(KEY).getAndSet(null);
    if (timer != null) {
      timer.cancel();
    }
  }

  public static boolean isAttached(Channel channel) {
    return channel != null && channel.attr(KEY).get() != null;
  }

  static void loading(Channel channel, boolean loading) {
    KeepAliveScheduler timer = channel.attr(KEY).get();
    if (timer == null || timer.loading == loading) return;
    timer.loading = loading;
    timer.cancel();
    timer.schedule();
  }

  static void onWrite(Channel channel) {
    KeepAliveScheduler timer = channel.attr(KEY).get();
    if (timer != null) timer.lastWrite = timer.clock.getAsLong();
  }

  static long quietNanos(Channel channel, long now, long lastRead) {
    KeepAliveScheduler timer = channel.attr(KEY).get();
    if (timer == null) return now - lastRead;
    return Math.min(now - lastRead, now - timer.lastWrite);
  }

  private long interval() {
    return this.loading ? this.loadingNanos : this.normalNanos;
  }

  private void schedule() {
    if (!this.channel.isActive()) return;
    long remaining = this.interval() - (this.clock.getAsLong() - this.lastHeartbeat);
    this.next =
        this.channel.eventLoop().schedule(this::tick, Math.max(remaining, 0L), TimeUnit.NANOSECONDS);
  }

  private void tick() {
    if (!this.channel.isActive() || this.channel.attr(KEY).get() != this) return;
    this.lastHeartbeat = this.clock.getAsLong();
    try {
      this.heartbeat.run();
    } catch (RuntimeException failure) {
      stop(this.channel);
      this.channel.close();
      throw failure;
    } finally {
      if (this.channel.isActive() && this.channel.attr(KEY).get() == this) {
        this.schedule();
      }
    }
  }

  private void cancel() {
    if (this.next != null) {
      this.next.cancel(false);
      this.next = null;
    }
  }
}

// 【模块职责】在所属通道上管理一组 Netty 写入与合并刷新。
// 【上游入口与下游输出】网络业务打开作用域并提交写入，结束时归还合并结果。
// 【线程模型与不变量】检查通道归属，批次刷新不得越过所有者事件循环。
// 【安全修改指南（供人类与轻量 AI 阅读）】用正常有序回环夹具对照写入、刷新及关闭。
package org.jfzr.net;

import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelOutboundBuffer;
import io.netty.util.AttributeKey;
import io.netty.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Batches flushes, not frames. One owning channel event loop serializes every write. */
public final class WriteBatchScope implements AutoCloseable {
  private static final Logger log = LoggerFactory.getLogger(WriteBatchScope.class);
  private static final int FRAME_LIMIT = 32;
  private static final int BYTE_LIMIT = 64 * 1024;
  private static final long MIN_PENDING_WRITE_BYTES = 128L * 1024L;
  private static final long DEFAULT_MAX_PENDING_WRITE_BYTES = 512L * 1024L;
  private static final long MAX_PENDING_WRITE_BYTES =
      Math.max(
          MIN_PENDING_WRITE_BYTES,
          Long.getLong("jfzr.net.maxPendingWriteBytes", DEFAULT_MAX_PENDING_WRITE_BYTES));
  private static final long UNWRITABLE_GRACE_NANOS =
      TimeUnit.MILLISECONDS.toNanos(
          Math.max(1_000L, Long.getLong("jfzr.net.unwritableGraceMs", 5_000L)));
  private static final AttributeKey<State> KEY =
      AttributeKey.valueOf(WriteBatchScope.class, "state");
  private static final ChannelFutureListener WRITE_RESULT = WriteBatchScope::finishWrite;
  private static final boolean ENABLED =
      Boolean.parseBoolean(System.getProperty("jfzr.phase4.writeBatch", "true"));

  private final Channel channel;
  private final State state;
  private final int depth;
  private boolean closed;

  private WriteBatchScope(Channel channel, State state) {
    this.channel = channel;
    this.state = state;
    this.depth = ++state.depth;
  }

  public static WriteBatchScope open(Channel channel) {
    checkOwner(channel);
    return new WriteBatchScope(channel, state(channel));
  }

  public static void write(Channel channel, byte[] bytes) {
    checkOwner(channel);
    if (!channel.isActive()) {
      return;
    }

    State state = state(channel);
    if (state.backpressureClosed) {
      return;
    }

    if (channel.isWritable()) {
      if (state.unwritable) {
        clearUnwritable(state);
      }
    } else if (enforceBackpressure(channel, state, bytes.length, state.clock.getAsLong())) {
      return;
    }

    state.totalFrames++;
    if (!ENABLED || state.depth == 0) {
      state.totalFlushes++;
      channel.writeAndFlush(Unpooled.wrappedBuffer(bytes)).addListener(WRITE_RESULT);
      return;
    }

    if (state.pendingFrames > 0 && state.pendingBytes + bytes.length > BYTE_LIMIT) {
      flush(channel, state);
    }
    channel.write(Unpooled.wrappedBuffer(bytes)).addListener(WRITE_RESULT);
    state.pendingFrames++;
    state.pendingBytes += bytes.length;
    if (state.pendingFrames >= FRAME_LIMIT || state.pendingBytes >= BYTE_LIMIT) {
      flush(channel, state);
    }
  }

  static void useClock(Channel channel, LongSupplier clock) {
    if (clock != null) {
      state(channel).clock = clock;
    }
  }

  static boolean onWritabilityChanged(Channel channel, boolean writable) {
    checkOwner(channel);
    State state = state(channel);
    if (!writable) {
      if (state.unwritable) {
        return false;
      }
      state.unwritable = true;
      state.unwritableSinceNanos = state.clock.getAsLong();
      scheduleUnwritableGraceCheck(channel, state, UNWRITABLE_GRACE_NANOS);
      return true;
    }

    if (!state.unwritable) {
      return false;
    }
    clearUnwritable(state);
    return true;
  }

  static boolean closeIfStalled(Channel channel, long nowNanos) {
    checkOwner(channel);
    if (!channel.isActive()) {
      return true;
    }

    State state = state(channel);
    if (state.backpressureClosed) {
      return true;
    }

    return enforceBackpressure(channel, state, 0, nowNanos);
  }

  static long pendingOutboundBytes(Channel channel) {
    checkOwner(channel);
    State state = channel.attr(KEY).get();
    return pendingOutboundBytes(channel, state);
  }

  private static boolean enforceBackpressure(
      Channel channel, State state, int incomingBytes, long nowNanos) {
    if (!state.unwritable) {
      state.unwritable = true;
      state.unwritableSinceNanos = nowNanos;
    }

    long pendingBytes = pendingOutboundBytes(channel, state);
    long stalledNanos = nowNanos - state.unwritableSinceNanos;
    boolean overLimit = pendingBytes + incomingBytes > MAX_PENDING_WRITE_BYTES;
    boolean graceExpired = stalledNanos >= UNWRITABLE_GRACE_NANOS;
    if (!overLimit && !graceExpired) {
      if (state.unwritableGraceCheck == null) {
        long remainingNanos = Math.max(1L, UNWRITABLE_GRACE_NANOS - Math.max(0L, stalledNanos));
        scheduleUnwritableGraceCheck(channel, state, remainingNanos);
      }
      return false;
    }

    cancelUnwritableGraceCheck(state);
    state.backpressureClosed = true;
    state.pendingFrames = 0;
    state.pendingBytes = 0;
    log.warn(
        "[net] 关闭背压滞留连接 channel={} pendingBytes={} incomingBytes={} limit={} stalledMs={}",
        channel.remoteAddress(),
        pendingBytes,
        incomingBytes,
        MAX_PENDING_WRITE_BYTES,
        TimeUnit.NANOSECONDS.toMillis(Math.max(0L, stalledNanos)));
    channel.close();
    return true;
  }

  private static void clearUnwritable(State state) {
    state.unwritable = false;
    state.unwritableSinceNanos = 0L;
    cancelUnwritableGraceCheck(state);
  }

  private static void cancelUnwritableGraceCheck(State state) {
    if (state.unwritableGraceCheck != null) {
      state.unwritableGraceCheck.cancel(false);
      state.unwritableGraceCheck = null;
    }
  }

  private static void scheduleUnwritableGraceCheck(Channel channel, State state, long delayNanos) {
    if (!channel.isActive() || state.backpressureClosed || state.unwritableGraceCheck != null) {
      return;
    }
    if (!state.closeCleanupRegistered) {
      state.closeCleanupRegistered = true;
      channel.closeFuture().addListener(ignored -> cancelUnwritableGraceCheck(state));
    }
    state.unwritableGraceCheck =
        channel
            .eventLoop()
            .schedule(
                () -> onUnwritableGraceTimeout(channel, state), delayNanos, TimeUnit.NANOSECONDS);
  }

  private static void onUnwritableGraceTimeout(Channel channel, State state) {
    state.unwritableGraceCheck = null;
    if (!channel.isActive() || state.backpressureClosed || !state.unwritable) {
      return;
    }
    if (channel.isWritable()) {
      clearUnwritable(state);
      return;
    }
    enforceBackpressure(channel, state, 0, state.clock.getAsLong());
  }

  private static long pendingOutboundBytes(Channel channel, State state) {
    Channel.Unsafe unsafe = channel.unsafe();
    ChannelOutboundBuffer outbound = unsafe == null ? null : unsafe.outboundBuffer();
    if (outbound != null) {
      return outbound.totalPendingWriteBytes();
    }
    return state == null ? 0L : state.pendingBytes;
  }

  private static void finishWrite(ChannelFuture write) {
    if (write.isSuccess()) {
      KeepAliveScheduler.onWrite(write.channel());
    } else {
      // Do not continue a stateful encrypted stream after a lost outbound write.
      write.channel().close();
    }
  }

  private static State state(Channel channel) {
    State state = channel.attr(KEY).get();
    if (state == null) {
      state = new State();
      channel.attr(KEY).set(state);
    }
    return state;
  }

  private static void checkOwner(Channel channel) {
    if (!channel.eventLoop().inEventLoop()) {
      throw new IllegalStateException("Outbound batch must run on the channel event loop");
    }
  }

  private static void flush(Channel channel, State state) {
    if (state.pendingFrames == 0) {
      return;
    }

    state.pendingFrames = 0;
    state.pendingBytes = 0;
    state.totalFlushes++;
    channel.flush();
  }

  public static Counts counts(Channel channel) {
    checkOwner(channel);
    State state = channel.attr(KEY).get();
    return state == null ? new Counts(0, 0) : new Counts(state.totalFrames, state.totalFlushes);
  }

  @Override
  public void close() {
    checkOwner(this.channel);
    if (this.closed) {
      return;
    }

    if (this.state.depth != this.depth) {
      throw new IllegalStateException("Outbound batch scopes must close in reverse order");
    }
    this.closed = true;
    if (--this.state.depth == 0) {
      if (!this.state.backpressureClosed && this.channel.isActive()) {
        flush(this.channel, this.state);
      } else {
        this.state.pendingFrames = 0;
        this.state.pendingBytes = 0;
      }
    }
  }

  private static final class State {
    private int depth;
    private int pendingFrames;
    private int pendingBytes;
    private long totalFrames;
    private long totalFlushes;
    private long unwritableSinceNanos;
    private boolean unwritable;
    private boolean backpressureClosed;
    private ScheduledFuture<?> unwritableGraceCheck;
    private boolean closeCleanupRegistered;
    private LongSupplier clock = System::nanoTime;
  }

  public record Counts(long frames, long flushes) {}
}

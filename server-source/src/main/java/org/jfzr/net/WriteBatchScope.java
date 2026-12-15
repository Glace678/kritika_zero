// 【模块职责】在所属通道上管理一组 Netty 写入与合并刷新。
// 【上游入口与下游输出】网络业务打开作用域并提交写入，结束时归还合并结果。
// 【线程模型与不变量】检查通道归属，批次刷新不得越过所有者事件循环。
// 【安全修改指南（供人类与轻量 AI 阅读）】用正常有序回环夹具对照写入、刷新及关闭。
package org.jfzr.net;

import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.util.AttributeKey;

/** Batches flushes, not frames. One owning channel event loop serializes every write. */
public final class WriteBatchScope implements AutoCloseable {
  private static final int FRAME_LIMIT = 32;
  private static final int BYTE_LIMIT = 64 * 1024;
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
    State state = state(channel);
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
      flush(this.channel, this.state);
    }
  }

  private static final class State {
    private int depth;
    private int pendingFrames;
    private int pendingBytes;
    private long totalFrames;
    private long totalFlushes;
  }

  public record Counts(long frames, long flushes) {}
}

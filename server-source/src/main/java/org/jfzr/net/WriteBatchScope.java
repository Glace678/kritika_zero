package org.jfzr.net;

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.util.AttributeKey;
import org.jfzr.crypto.ICryptor;

/**
 * Low-GC outbound frame batcher & coalescer backed by Netty pooled ByteBufs and a ThreadLocal
 * scratch buffer. Preserves Phase 4 per-frame write() boundaries (Phase4TransportRegression)
 * while offering coalesced writeFrame() for high-frequency hot paths, with deterministic
 * ByteBuf release on channel close.
 */
public final class WriteBatchScope implements AutoCloseable {
  private static final int FRAME_LIMIT = 32;
  private static final int BYTE_LIMIT = 64 * 1024;
  private static final int INITIAL_COALESCE_BYTES = 2048;
  private static final int MAX_SCRATCH_RETAIN = 65_536;
  private static final AttributeKey<State> KEY =
      AttributeKey.valueOf(WriteBatchScope.class, "state");
  private static final ChannelFutureListener WRITE_RESULT = WriteBatchScope::finishWrite;
  private static final boolean ENABLED =
      Boolean.parseBoolean(System.getProperty("jfzr.phase4.writeBatch", "true"));
  private static final ThreadLocal<byte[]> FRAME_SCRATCH =
      ThreadLocal.withInitial(() -> new byte[4096]);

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

  /**
   * Queues a single encoded wire frame preserving exact outbound ByteBuf boundaries
   * while amortizing channel flush syscalls across the enclosing batch scope.
   */
  public static void write(Channel channel, byte[] bytes) {
    if (channel == null || bytes == null) {
      return;
    }
    checkOwner(channel);
    State state = state(channel);
    // Preserve strict FIFO ordering if any coalesced frames are pending.
    if (state.coalesced != null) {
      emitCoalesced(channel, state);
    }
    state.totalFrames++;
    ByteBuf out = channel.alloc().ioBuffer(bytes.length);
    out.writeBytes(bytes);
    if (!ENABLED || state.depth == 0) {
      state.totalFlushes++;
      channel.writeAndFlush(out).addListener(WRITE_RESULT);
      return;
    }
    if (state.pendingFrames > 0 && state.pendingBytes + bytes.length > BYTE_LIMIT) {
      flush(channel, state);
    }
    channel.write(out).addListener(WRITE_RESULT);
    state.pendingFrames++;
    state.pendingBytes += bytes.length;
    if (state.pendingFrames >= FRAME_LIMIT || state.pendingBytes >= BYTE_LIMIT) {
      flush(channel, state);
    }
  }

  /**
   * Coalesces bytes into a single pooled ByteBuf inside an active batch scope to minimize
   * per-frame allocations on high-frequency frame bursts.
   */
  public static void writeBytes(Channel channel, byte[] raw, int offset, int length) {
    if (channel == null || raw == null || length <= 0) {
      return;
    }
    checkOwner(channel);
    State state = state(channel);
    state.totalFrames++;
    if (!ENABLED || state.depth == 0) {
      state.totalFlushes++;
      ByteBuf out = channel.alloc().ioBuffer(length);
      out.writeBytes(raw, offset, length);
      channel.writeAndFlush(out).addListener(WRITE_RESULT);
      return;
    }

    if (state.pendingFrames > 0 && state.pendingBytes + length > BYTE_LIMIT) {
      flush(channel, state);
    }
    if (state.coalesced == null) {
      state.coalesced = channel.alloc().ioBuffer(Math.max(INITIAL_COALESCE_BYTES, length));
    }
    state.coalesced.writeBytes(raw, offset, length);
    state.pendingFrames++;
    state.pendingBytes += length;
    if (state.pendingFrames >= FRAME_LIMIT || state.pendingBytes >= BYTE_LIMIT) {
      flush(channel, state);
    }
  }

  public static void writeFrame(
      Channel channel,
      int stream,
      int opcode,
      byte[] body,
      int bodyOffset,
      int bodyLength,
      ICryptor downlinkCryptor) {
    if (channel == null) {
      return;
    }
    int payloadLen = Math.max(0, bodyLength);
    int totalLen = 6 + payloadLen;
    if (totalLen > 65_535) {
      throw new IllegalArgumentException("Frame exceeds 65535-byte wire cap: " + totalLen);
    }
    byte[] scratch = acquireScratch(totalLen);
    scratch[0] = (byte) (totalLen & 0xFF);
    scratch[1] = (byte) ((totalLen >>> 8) & 0xFF);
    scratch[2] = (byte) (stream & 0xFF);
    scratch[3] = (byte) ((stream >>> 8) & 0xFF);
    scratch[4] = (byte) (opcode & 0xFF);
    scratch[5] = (byte) ((opcode >>> 8) & 0xFF);
    if (payloadLen > 0 && body != null) {
      System.arraycopy(body, bodyOffset, scratch, 6, payloadLen);
    }
    if (downlinkCryptor != null) {
      downlinkCryptor.encodeInPlace(scratch, 4, totalLen - 4);
    }
    writeBytes(channel, scratch, 0, totalLen);
  }

  private static byte[] acquireScratch(int required) {
    byte[] buf = FRAME_SCRATCH.get();
    if (buf.length >= required) {
      return buf;
    }
    int nextCap = Math.max(required, buf.length << 1);
    byte[] grown = new byte[Math.min(Math.max(nextCap, required), MAX_SCRATCH_RETAIN)];
    if (required <= MAX_SCRATCH_RETAIN) {
      FRAME_SCRATCH.set(grown);
    }
    return grown;
  }

  private static void finishWrite(ChannelFuture write) {
    if (write.isSuccess()) {
      KeepAliveScheduler.onWrite(write.channel());
    } else {
      write.channel().close();
    }
  }

  private static State state(Channel channel) {
    State state = channel.attr(KEY).get();
    if (state == null) {
      state = new State();
      channel.attr(KEY).set(state);
      final State bound = state;
      channel.closeFuture().addListener(ignored -> releaseLeakedCoalesced(bound));
    }
    return state;
  }

  private static void releaseLeakedCoalesced(State state) {
    ByteBuf leftover = state.coalesced;
    state.coalesced = null;
    state.pendingFrames = 0;
    state.pendingBytes = 0;
    if (leftover != null && leftover.refCnt() > 0) {
      leftover.release();
    }
  }

  private static void checkOwner(Channel channel) {
    if (!channel.eventLoop().inEventLoop()) {
      throw new IllegalStateException("Outbound batch must run on the channel event loop");
    }
  }

  private static void emitCoalesced(Channel channel, State state) {
    ByteBuf pending = state.coalesced;
    state.coalesced = null;
    if (pending == null) {
      return;
    }
    if (pending.isReadable()) {
      channel.write(pending).addListener(WRITE_RESULT);
    } else {
      pending.release();
    }
  }

  private static void flush(Channel channel, State state) {
    if (state.pendingFrames == 0 && state.coalesced == null) {
      return;
    }
    emitCoalesced(channel, state);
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

  public void flush() {
    checkOwner(this.channel);
    flush(this.channel, this.state);
  }

  @Override
  public void close() {
    checkOwner(this.channel);
    if (this.closed) {
      return;
    }
    if (this.state.depth != this.depth) {
      releaseLeakedCoalesced(this.state);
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
    private ByteBuf coalesced;
  }

  public record Counts(long frames, long flushes) {}
}

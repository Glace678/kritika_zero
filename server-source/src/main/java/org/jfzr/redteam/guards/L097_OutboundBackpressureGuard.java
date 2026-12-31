// 【模块职责】统一封装混沌之塔等非标准出站热路径的背压门禁、S-box 原地加密与写失败断连防线。
// 【上游入口与下游输出】上游接收会话与业务帧/已加密帧；下游委托 WriteBatchScope 执行 512 KiB/5s 背压与写结果监听。
// 【线程模型与不变量】写入方法必须在所属通道事件循环内执行；通道非活跃或触发背压上限时直接断连且不推进 S-box 计数器。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改阈值或加密顺序后须运行 L097_NettyByteBufLeakHuntTest 验证慢消费断连与零泄漏。
package org.jfzr.redteam.guards;

import io.netty.channel.Channel;
import io.netty.channel.ChannelOutboundBuffer;
import org.jfzr.net.WriteBatchScope;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Unified outbound backpressure and S-box stream-consistency guard for non-standard write paths.
 *
 * <p>Enforces the server-wide 512 KiB pending-byte cap and 5s unwritable grace window via {@link
 * WriteBatchScope#write(Channel, byte[])}, checks channel liveness and pending-byte budget before
 * advancing the stateful S-box cipher, and closes the channel deterministically on backpressure
 * overflow or outbound write failure.
 */
public final class L097_OutboundBackpressureGuard {
  private static final Logger log = LoggerFactory.getLogger(L097_OutboundBackpressureGuard.class);
  private static final long MIN_PENDING_WRITE_BYTES = 128L * 1024L;
  private static final long DEFAULT_MAX_PENDING_WRITE_BYTES = 512L * 1024L;
  private static final long MAX_PENDING_WRITE_BYTES =
      Math.max(
          MIN_PENDING_WRITE_BYTES,
          Long.getLong("jfzr.net.maxPendingWriteBytes", DEFAULT_MAX_PENDING_WRITE_BYTES));

  private L097_OutboundBackpressureGuard() {}

  public static long maxPendingWriteBytes() {
    return MAX_PENDING_WRITE_BYTES;
  }

  public static long pendingOutboundBytes(Channel channel) {
    if (channel == null) {
      return 0L;
    }
    Channel.Unsafe unsafe = channel.unsafe();
    if (unsafe == null) {
      return 0L;
    }
    ChannelOutboundBuffer outbound = unsafe.outboundBuffer();
    return outbound == null ? 0L : outbound.totalPendingWriteBytes();
  }

  /**
   * Thread-safe delivery entry point mirroring {@code ChaosTowerPlanFiles.deliverSyncPacket},
   * ensuring encryption and backpressure checks always serialize on the channel event loop.
   */
  public static void deliverSyncPacket(Session clientSession, Packet packet) {
    if (clientSession == null || packet == null) {
      return;
    }
    Channel channel = clientSession.channel();
    if (channel == null || !channel.isActive()) {
      return;
    }
    Runnable send = () -> writeSyncFrame(clientSession, packet);
    if (channel.eventLoop().inEventLoop()) {
      send.run();
      return;
    }
    channel.eventLoop().execute(send);
  }

  /**
   * Encodes and writes a protocol packet on the channel event loop using the original 21984 net
   * stream header and in-place S-box cipher, rejecting and closing backpressure-stalled channels
   * before advancing the S-box counter.
   */
  public static boolean writeSyncFrame(Session clientSession, Packet packet) {
    if (clientSession == null || packet == null) {
      return false;
    }
    Channel channel = clientSession.channel();
    if (channel == null) {
      return false;
    }
    checkEventLoop(channel);
    if (!channel.isActive()) {
      return false;
    }

    byte[] body = packet.body();
    if (clientSession.gate() != null && clientSession.gate().intercept(packet.opcode(), body)) {
      return false;
    }

    int expectedFrameBytes = FrameCodec.HEADER_LEN + body.length;
    if (closeIfBackpressureExceeded(channel, expectedFrameBytes)) {
      return false;
    }

    byte[] frame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, packet.opcode(), body);
    if (clientSession.cryptEnabled()) {
      clientSession
          .enc()
          .encodeInPlace(frame, FrameCodec.CRYPT_OFFSET, frame.length - FrameCodec.CRYPT_OFFSET);
    }
    clientSession.countTx(frame.length);
    clientSession.countTxFrame();
    WriteBatchScope.write(channel, frame);
    return channel.isActive();
  }

  /**
   * Drop-in 1-line replacement for raw {@code channel.writeAndFlush(Unpooled.wrappedBuffer(frame))}
   * call sites that have already assembled and encrypted {@code frame}.
   */
  public static boolean writeEncryptedFrame(Session clientSession, byte[] frame) {
    if (clientSession == null || frame == null) {
      return false;
    }
    Channel channel = clientSession.channel();
    if (channel == null) {
      return false;
    }
    checkEventLoop(channel);
    if (!channel.isActive()) {
      return false;
    }
    if (closeIfBackpressureExceeded(channel, frame.length)) {
      return false;
    }
    WriteBatchScope.write(channel, frame);
    return channel.isActive();
  }

  private static boolean closeIfBackpressureExceeded(Channel channel, int incomingBytes) {
    long pendingBytes = pendingOutboundBytes(channel);
    if (pendingBytes + incomingBytes <= MAX_PENDING_WRITE_BYTES) {
      return false;
    }
    log.warn(
        "[l097-guard] 关闭出站背压超限连接 channel={} pendingBytes={} incomingBytes={} limit={}",
        channel.remoteAddress(),
        pendingBytes,
        incomingBytes,
        MAX_PENDING_WRITE_BYTES);
    channel.close();
    return true;
  }

  private static void checkEventLoop(Channel channel) {
    if (!channel.eventLoop().inEventLoop()) {
      throw new IllegalStateException("L097 outbound guard must run on the channel event loop");
    }
  }
}

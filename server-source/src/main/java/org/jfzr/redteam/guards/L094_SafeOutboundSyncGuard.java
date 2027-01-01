// 【模块职责】提供混沌之塔等跨线程下行同步帧的安全投递胶囊，统一接入 WriteBatchScope 并拦截停服竞态拒绝异常。
// 【上游入口与下游输出】供 ChaosTowerPlanFiles.deliverSyncPacket 次日 1 行委托调用；下游沿用 FrameCodec、ICryptor 与 WriteBatchScope.write。
// 【线程模型与不变量】无状态纯静态入口；跨线程任务归位通道 EventLoop 后二次校验 channel.isActive() 再推进 S-box，绝不污染密文流状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改帧头、加密偏移或 EventLoop 降级逻辑后须重跑 org.jfzr.loadlab.L094_SafeOutboundSyncTest 与 Phase4TransportRegression。

package org.jfzr.redteam.guards;

import io.netty.channel.Channel;
import io.netty.channel.EventLoop;
import java.util.concurrent.RejectedExecutionException;
import org.jfzr.crypto.ICryptor;
import org.jfzr.net.WriteBatchScope;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * L094 safe outbound sync delivery capsule.
 *
 * <p>Replaces direct {@code eventLoop().execute(...)} and raw {@code channel.writeAndFlush(...)}
 * calls with shutdown-race protection and unified {@link WriteBatchScope#write(Channel, byte[])}
 * delivery so backpressure and {@code WRITE_RESULT} write-failure channel closure remain active.
 */
public final class L094_SafeOutboundSyncGuard {
  private static final Logger log = LoggerFactory.getLogger(L094_SafeOutboundSyncGuard.class);

  private L094_SafeOutboundSyncGuard() {}

  /**
   * Delivers a sync packet using the default NetStream header hash ({@link
   * FrameCodec#HASH_NETSTREAM}).
   *
   * @return {@code true} if written immediately on the owning EventLoop or accepted into its queue;
   *     {@code false} if skipped, intercepted, inactive, or rejected during shutdown
   */
  public static boolean deliverSyncPacket(Session session, Packet packet) {
    return deliverSyncPacket(session, packet, FrameCodec.HASH_NETSTREAM);
  }

  /**
   * Safely delivers an outbound sync packet on the session channel's owning {@link EventLoop} via
   * {@link WriteBatchScope#write(Channel, byte[])}.
   *
   * <p>Guards against shutdown races by checking {@code eventLoop != null &&
   * !eventLoop.isShuttingDown()} before scheduling and catching {@link RejectedExecutionException}
   * around {@code eventLoop.execute(...)}.
   *
   * @param session target client session
   * @param packet outbound protocol packet
   * @param headerHash outer frame stream hash (e.g. {@link FrameCodec#HASH_NETSTREAM} = {@code
   *     21984})
   * @return {@code true} if written on the EventLoop or enqueued for delivery; {@code false} if
   *     invalid, inactive, intercepted, or rejected
   */
  public static boolean deliverSyncPacket(Session session, Packet packet, int headerHash) {
    if (session == null || packet == null) {
      return false;
    }
    Channel channel = session.channel();
    if (channel == null || !channel.isActive()) {
      return false;
    }
    EventLoop eventLoop = channel.eventLoop();
    if (eventLoop == null || eventLoop.isShuttingDown()) {
      log.debug(
          "[L094] Skip outbound sync delivery: EventLoop unavailable or shutting down session={}",
          session);
      return false;
    }
    if (eventLoop.inEventLoop()) {
      return writeSyncFrame(session, channel, packet, headerHash);
    }
    Runnable send = () -> writeSyncFrame(session, channel, packet, headerHash);
    try {
      eventLoop.execute(send);
      return true;
    } catch (RejectedExecutionException rejected) {
      log.warn(
          "[L094] Outbound sync delivery rejected by EventLoop during shutdown session={} reason={}",
          session,
          rejected.getMessage());
      return false;
    }
  }

  private static boolean writeSyncFrame(
      Session session, Channel channel, Packet packet, int headerHash) {
    if (!channel.isActive()) {
      return false;
    }
    byte[] body = packet.body();
    if (session.gate() != null && session.gate().intercept(packet.opcode(), body)) {
      return false;
    }
    byte[] frame = FrameCodec.packetBuffer(headerHash, packet.opcode(), body);
    if (session.cryptEnabled()) {
      ICryptor encoder = session.enc();
      if (encoder != null) {
        encoder.encodeInPlace(
            frame, FrameCodec.CRYPT_OFFSET, frame.length - FrameCodec.CRYPT_OFFSET);
      }
    }
    session.countTx(frame.length);
    session.countTxFrame();
    WriteBatchScope.write(channel, frame);
    return true;
  }
}

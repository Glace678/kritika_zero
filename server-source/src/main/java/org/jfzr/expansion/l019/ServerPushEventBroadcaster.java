// 【模块职责】提供 L019 独立零阻塞全服广播总线与单目标公告守卫，完成双重会话过滤、单次明文预编码与慢连接跳过。
// 【上游入口与下游输出】只读依赖 SessionManager，经 FrameCodec 预编码并交由 WriteBatchScope 在目标 EventLoop 写帧。
// 【线程模型与不变量】无共享 ByteBuf；仅在目标 EventLoop 二次确认资格与可写后才克隆帧并推进每连接流密码 enc()。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 server-source/build.py、test.py --skip-probes 与 L019ServerPushEventBroadcasterTest。
package org.jfzr.expansion.l019;

import io.netty.channel.Channel;
import io.netty.channel.EventLoop;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BiConsumer;
import org.jfzr.net.WriteBatchScope;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class ServerPushEventBroadcaster {
  private static final Logger log = LoggerFactory.getLogger(ServerPushEventBroadcaster.class);

  private final SessionManager sessionManager;
  private final LongAdder attempted = new LongAdder();
  private final LongAdder enqueued = new LongAdder();
  private final LongAdder written = new LongAdder();
  private final LongAdder skippedIneligible = new LongAdder();
  private final LongAdder skippedOnLoopRecheck = new LongAdder();
  private final LongAdder droppedUnwritable = new LongAdder();
  private final LongAdder droppedRejected = new LongAdder();

  public ServerPushEventBroadcaster(SessionManager sessionManager) {
    this.sessionManager = Objects.requireNonNull(sessionManager, "sessionManager");
  }

  public static boolean isEligible(Session session) {
    return session != null
        && session.stage() == Stage.GAME
        && session.characterId() > 0
        && isAuthenticatedActive(session);
  }

  public static boolean isAuthenticatedActive(Session session) {
    if (session == null || !session.handshakeDone() || session.isRevoked()) {
      return false;
    }
    String account = session.account();
    if (account == null || account.isEmpty()) {
      return false;
    }
    Channel channel = session.channel();
    return channel != null && channel.isActive();
  }

  public BroadcastReceipt broadcastToAuthenticatedGame(Packet packet) {
    if (packet == null) {
      return BroadcastReceipt.empty(Packet.UNKNOWN_OPCODE);
    }
    return broadcastToAuthenticatedGame(packet.opcode(), packet.body());
  }

  public int broadcastToAuthenticatedGameSessions(Packet packet) {
    BroadcastReceipt receipt = broadcastToAuthenticatedGame(packet);
    return receipt.written() + receipt.enqueued();
  }

  public BroadcastReceipt broadcastToAuthenticatedGame(int opcode, byte[] body) {
    return broadcastToSessions(sessionManager.byStage(Stage.GAME), opcode, body);
  }

  public BroadcastReceipt broadcastToSessions(Collection<Session> candidates, Packet packet) {
    if (packet == null) {
      return BroadcastReceipt.empty(Packet.UNKNOWN_OPCODE);
    }
    return broadcastToSessions(candidates, packet.opcode(), packet.body());
  }

  public BroadcastReceipt broadcastToSessions(
      Collection<Session> candidates, int opcode, byte[] body) {
    byte[] templateFrame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, opcode, body);
    CallCounts counts = new CallCounts();
    if (candidates != null) {
      for (Session session : candidates) {
        dispatchFrame(session, templateFrame, counts);
      }
    }
    return counts.toReceipt(opcode, templateFrame.length);
  }

  public boolean deliverNotice(Session target, Packet packet) {
    return deliverSingle(target, packet, true);
  }

  public boolean deliverAuthenticatedSession(Session target, Packet packet) {
    return deliverSingle(target, packet, false);
  }

  private boolean deliverSingle(Session target, Packet packet, boolean requireGameStage) {
    if (packet == null) {
      return false;
    }
    attempted.increment();
    if (!matchesGate(target, requireGameStage)) {
      skippedIneligible.increment();
      return false;
    }
    Channel channel = target.channel();
    if (!channel.isWritable()) {
      droppedUnwritable.increment();
      return false;
    }
    byte[] templateFrame =
        FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, packet.opcode(), packet.body());
    return enqueueOrWrite(target, channel, templateFrame, requireGameStage, null);
  }

  public BiConsumer<Session, Packet> asNoticeBroadcaster() {
    return this::deliverNotice;
  }

  public BroadcastMetricsSnapshot metricsSnapshot() {
    return new BroadcastMetricsSnapshot(
        attempted.sum(),
        enqueued.sum(),
        written.sum(),
        skippedIneligible.sum(),
        skippedOnLoopRecheck.sum(),
        droppedUnwritable.sum(),
        droppedRejected.sum());
  }

  private void dispatchFrame(Session session, byte[] templateFrame, CallCounts counts) {
    attempted.increment();
    counts.attempted++;
    if (!isEligible(session)) {
      skippedIneligible.increment();
      counts.skippedIneligible++;
      return;
    }
    Channel channel = session.channel();
    if (!channel.isWritable()) {
      droppedUnwritable.increment();
      counts.droppedUnwritable++;
      return;
    }
    enqueueOrWrite(session, channel, templateFrame, true, counts);
  }

  private boolean enqueueOrWrite(
      Session session,
      Channel channel,
      byte[] templateFrame,
      boolean requireGameStage,
      CallCounts counts) {
    EventLoop loop = channel.eventLoop();
    if (loop == null) {
      skippedIneligible.increment();
      if (counts != null) {
        counts.skippedIneligible++;
      }
      return false;
    }
    if (loop.inEventLoop()) {
      return writeOnEventLoop(session, channel, templateFrame, requireGameStage, false, counts);
    }
    try {
      loop.execute(
          () -> writeOnEventLoop(session, channel, templateFrame, requireGameStage, true, null));
      enqueued.increment();
      if (counts != null) {
        counts.enqueued++;
      }
      return true;
    } catch (RejectedExecutionException rejected) {
      droppedRejected.increment();
      if (counts != null) {
        counts.droppedRejected++;
      }
      log.debug("[l019] 广播任务被目标 EventLoop 拒绝 sessionId={} reason={}", session.id(), rejected.getMessage());
      return false;
    }
  }

  private boolean writeOnEventLoop(
      Session session,
      Channel channel,
      byte[] templateFrame,
      boolean requireGameStage,
      boolean fromAsyncLoop,
      CallCounts counts) {
    if (!matchesGate(session, requireGameStage)) {
      recordIneligibleOnLoop(fromAsyncLoop, counts);
      return false;
    }
    if (!channel.isWritable()) {
      droppedUnwritable.increment();
      if (counts != null) {
        counts.droppedUnwritable++;
      }
      return false;
    }
    byte[] outboundFrame = templateFrame.clone();
    if (session.cryptEnabled()) {
      session
          .enc()
          .encodeInPlace(
              outboundFrame,
              FrameCodec.CRYPT_OFFSET,
              outboundFrame.length - FrameCodec.CRYPT_OFFSET);
    }
    session.countTx(outboundFrame.length);
    session.countTxFrame();
    WriteBatchScope.write(channel, outboundFrame);
    written.increment();
    if (counts != null) {
      counts.written++;
    }
    return true;
  }

  private static boolean matchesGate(Session session, boolean requireGameStage) {
    return requireGameStage ? isEligible(session) : isAuthenticatedActive(session);
  }

  private void recordIneligibleOnLoop(boolean fromAsyncLoop, CallCounts counts) {
    if (fromAsyncLoop) {
      skippedOnLoopRecheck.increment();
      return;
    }
    skippedIneligible.increment();
    if (counts != null) {
      counts.skippedIneligible++;
    }
  }

  private static final class CallCounts {
    private int attempted;
    private int enqueued;
    private int written;
    private int skippedIneligible;
    private int skippedOnLoopRecheck;
    private int droppedUnwritable;
    private int droppedRejected;

    private BroadcastReceipt toReceipt(int opcode, int frameLength) {
      return new BroadcastReceipt(
          opcode,
          frameLength,
          attempted,
          enqueued,
          written,
          skippedIneligible,
          skippedOnLoopRecheck,
          droppedUnwritable,
          droppedRejected);
    }
  }
}

// 【模块职责】组织游戏循环的普通消息、批次、余额和状态发布。
// 【上游入口与下游输出】GameContext 把事件交给所属会话及通道。
// 【线程模型与不变量】写包必须沿用原事件循环，批次收尾后才触发刷新。
// 【安全修改指南（供人类与轻量 AI 阅读）】核对包序、余额与关闭中的通道，不能伪造回执。
// Game-event-loop publication, batching, ordinary balances and status.
package org.jfzr.game;

import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelPromise;
import java.util.concurrent.RejectedExecutionException;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.FeaturePackets;
import org.jfzr.net.KeepAliveScheduler;
import org.jfzr.net.WireDiagnostics;
import org.jfzr.net.WriteBatchScope;
import org.jfzr.protocol.EquipmentSync;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.InventoryCapacitySync;
import org.jfzr.protocol.InventoryItemMetadataSync;
import org.jfzr.protocol.NpcVitalSync;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.ProgressionSync;
import org.jfzr.protocol.QuestEquipUnlockSnapshot;
import org.jfzr.protocol.QuestLoginSync;
import org.jfzr.protocol.TownCombatPowerSync;
import org.jfzr.protocol.TutorialNoticeCodec;
import org.jfzr.protocol.WorldStatusPush;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class GameMessageDelivery {
  private static final Logger log = LoggerFactory.getLogger(GameContext.class);
  private final GameContext context;
  GameMessageDelivery(GameContext context) { this.context = context; }

  private Packet rewriteCashInfo(Session clientSession, Packet inputPacket) {
    try {
      String accountName = clientSession == null ? null : clientSession.account();
      if (accountName != null && !accountName.isEmpty()) {
        long accountId = context.accounts().findOrCreate(accountName, "").id();
        FeatureDb featureDb = new FeatureDb(context.database());
        return new Packet(
            inputPacket.opcode(),
            FeaturePackets.cashInfo(
                featureDb.cashPoint(accountId), featureDb.boundCashPoint(accountId)));
      } else {
        return inputPacket;
      }
    } catch (RuntimeException runtimeException) {
      return inputPacket;
    }
  }

  WriteBatchScope writeBatch(Session session) {
    return WriteBatchScope.open(session.channel());
  }

  /** Queue cross-channel writes before any session-sensitive frame processing. */
  static boolean enqueueIfOffLoop(Session session, Runnable task) {
    if (session.channel().eventLoop().inEventLoop()) {
      return false;
    }

    try {
      session
          .channel()
          .eventLoop()
          .execute(
              () -> {
                if (session.channel().isActive()) {
                  task.run();
                }
              });
    } catch (RejectedExecutionException stopped) {
      session.channel().close();
    }
    return true;
  }

  static Packet detached(Packet packet) {
    return new Packet(packet.opcode(), packet.body() == null ? null : packet.body().clone());
  }

  void sendPacket(Session clientSession, Packet inputPacket) {
    this.sendPacket(clientSession, inputPacket, false);
  }

  ChannelFuture sendPacketAndClose(Session clientSession, Packet inputPacket) {
    return sendPacketAndClose(clientSession, inputPacket, false);
  }

  ChannelFuture sendPacketRevokeAndClose(Session clientSession, Packet inputPacket) {
    return sendPacketAndClose(clientSession, inputPacket, true);
  }

  private ChannelFuture sendPacketAndClose(
      Session clientSession, Packet inputPacket, boolean revokeOnComplete) {
    if (clientSession == null || inputPacket == null) {
      return null;
    }
    var channel = clientSession.channel();
    if (channel == null) {
      if (revokeOnComplete) {
        revokeAndDetach(clientSession);
      }
      return null;
    }
    if (!channel.eventLoop().inEventLoop()) {
      return enqueueSendAndClose(clientSession, detached(inputPacket), revokeOnComplete);
    }
    return writeFrameAndCloseOnLoop(clientSession, inputPacket, revokeOnComplete);
  }

  private ChannelFuture enqueueSendAndClose(
      Session clientSession, Packet copy, boolean revokeOnComplete) {
    var channel = clientSession.channel();
    ChannelPromise promise = channel.newPromise();
    try {
      channel
          .eventLoop()
          .execute(() -> completeQueuedSendAndClose(clientSession, copy, revokeOnComplete, promise));
    } catch (RejectedExecutionException stopped) {
      if (revokeOnComplete) {
        revokeAndDetach(clientSession);
      }
      channel.close();
      promise.tryFailure(stopped);
    }
    return promise;
  }

  private void completeQueuedSendAndClose(
      Session clientSession, Packet copy, boolean revokeOnComplete, ChannelPromise promise) {
    ChannelFuture written = writeFrameAndCloseOnLoop(clientSession, copy, revokeOnComplete);
    if (written == null) {
      promise.trySuccess();
      return;
    }
    written.addListener(
        future -> {
          if (future.isSuccess()) {
            promise.trySuccess();
          } else {
            promise.tryFailure(future.cause());
          }
        });
  }

  private ChannelFuture writeFrameAndCloseOnLoop(
      Session clientSession, Packet inputPacket, boolean revokeOnComplete) {
    var channel = clientSession.channel();
    if (!channel.isActive()) {
      if (revokeOnComplete) {
        revokeAndDetach(clientSession);
      }
      return channel.close();
    }
    byte[] currentBody = inputPacket.body();
    byte[] packetBuffer = FrameCodec.packetBuffer(21984, inputPacket.opcode(), currentBody);
    if (clientSession.cryptEnabled()) {
      clientSession.enc().encodeInPlace(packetBuffer, 4, packetBuffer.length - 4);
    }
    clientSession.countTx(packetBuffer.length);
    clientSession.countTxFrame();
    ChannelFuture written = channel.writeAndFlush(Unpooled.wrappedBuffer(packetBuffer));
    if (revokeOnComplete) {
      return written.addListener(
          (ChannelFutureListener)
              future -> {
                revokeAndDetach(clientSession);
                future.channel().close();
              });
    }
    return written.addListener(ChannelFutureListener.CLOSE);
  }

  private void revokeAndDetach(Session clientSession) {
    clientSession.revoke();
    context.sessions().remove(clientSession);
  }

  void sendInventoryDefinition(Session clientSession, byte[] payload) {
    this.sendPacket(clientSession, new Packet(60812, payload), true);
  }

  void sendPacket(Session clientSession, Packet inputPacket, boolean allowInventory) {
    if (clientSession == null) {
      return;
    }

    if (!clientSession.channel().eventLoop().inEventLoop()) {
      Packet copy = detached(inputPacket);
      if (enqueueIfOffLoop(
          clientSession, () -> this.sendPacket(clientSession, copy, allowInventory))) {
        return;
      }
    }
    if (!ProgressionSync.isCapturedExperience(context, clientSession, inputPacket)) {
      inputPacket = NpcVitalSync.rewrite(context, clientSession, inputPacket);
      inputPacket = ProgressionSync.rewrite(context, clientSession, inputPacket);
      inputPacket = InventoryCapacitySync.rewrite(context, clientSession, inputPacket);
      inputPacket = TownCombatPowerSync.rewrite(context, inputPacket);
      inputPacket = QuestEquipUnlockSnapshot.rewrite(context, clientSession, inputPacket);
      if (inputPacket.opcode() == 61256) {
        inputPacket = this.rewriteCashInfo(clientSession, inputPacket);
      }

      inputPacket = EquipmentSync.rewrite(clientSession, inputPacket);
      inputPacket = TutorialProgressSync.rewrite(context, clientSession, inputPacket);
      inputPacket = StageLicenseSync.rewrite(context, clientSession, inputPacket);
      inputPacket = QuestLoginSync.rewrite(context, clientSession, inputPacket);
      if (inputPacket.opcode() == 16326) {
        try {
          inputPacket =
              new Packet(
                  inputPacket.opcode(),
                  TutorialNoticeCodec.merge(
                      inputPacket.body(), context.features().db().suppressedTutorialNotices()));
        } catch (IllegalArgumentException illegalArgumentException) {
          log.warn(
              "[TutorialNotice] appearance layout not rewritten: {}",
              illegalArgumentException.getMessage());
        }
      }

      if (inputPacket.opcode() == 60812 && WireDiagnostics.frames()) {
        byte[] currentBody = inputPacket.body();
        long identifier = -1L;
        if (currentBody != null && currentBody.length >= 279) {
          identifier =
              (long) currentBody[275] & 255L
                  | ((long) currentBody[276] & 255L) << 8
                  | ((long) currentBody[277] & 255L) << 16
                  | ((long) currentBody[278] & 255L) << 24;
        }

        StringBuilder textBuilder = new StringBuilder();
        if (currentBody != null) {
          for (int index = 0; index < currentBody.length && index < 24; index++) {
            textBuilder.append(String.format("%02x", currentBody[index] & 255));
          }
        }

        log.info(
            "[ed8c] len={} reason={} head={}",
            new Object[] {currentBody == null ? -1 : currentBody.length, identifier, textBuilder});
      }

      if (!allowInventory) {
        inputPacket = InventoryItemMetadataSync.rewrite(context, clientSession, inputPacket);
      }

      if (clientSession.gate() == null
          || !clientSession.gate().intercept(inputPacket.opcode(), inputPacket.body())) {
        context.sendRaw(clientSession, inputPacket);
      }
    }
  }

  void sendWorldStatus(Session clientSession) {
    String gatewayAddress = context.config().advertiseHost() + ":" + context.config().gatewayPort();
    byte[] statusPayload =
        WorldStatusPush.buildBody(
            context.config().worldName(), gatewayAddress, context.config().worldStatusText());
    log.info(
        "[WorldStatus] \u63a8\u9001 WorldInfo: \u4e16\u754c\u540d='{}' \u7f51\u5173={}"
            + " \u72b6\u6001={} body={}B",
        new Object[] {
          context.config().worldName(),
          gatewayAddress,
          context.config().worldStatusText(),
          statusPayload.length
        });
    this.sendPacket(clientSession, new Packet(65389, statusPayload));
  }

  void startKeepAlive(Session session) {
    if (!context.config().keepAliveEnabled() || !session.handshakeDone() || !session.cryptEnabled()) {
      return;
    }

    if (enqueueIfOffLoop(session, () -> this.startKeepAlive(session))) {
      return;
    }

    session.keepAliveStarted(true);
    // The existing keepalive is a transport message, not a gameplay burst. A scene gate
    // must not hold it behind pending world packets while the client is still loading.
    KeepAliveScheduler.start(
        session.channel(),
        context.config().keepAliveSec(),
        () -> context.sendRaw(session, new Packet(29539, new byte[0])));
  }
}

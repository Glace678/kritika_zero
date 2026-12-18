// 【模块职责】负责自有网关阶段的连接接入和登录分派。
// 【上游入口与下游输出】网络层传入会话及已解析数据，网关登记登录成员并交接阶段。
// 【线程模型与不变量】事件循环按连接顺序运行，阶段和成员状态须一致。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅用自有隔离客户端复验正常登录和会话释放。
package org.jfzr.handler;

import java.net.InetSocketAddress;
import java.time.LocalDateTime;
import java.util.List;
import org.jfzr.feature.FeatureConfig;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.FeaturePackets;
import org.jfzr.game.GameContext;
import org.jfzr.launcher.LauncherApi;
import org.jfzr.protocol.ClientLogon;
import org.jfzr.protocol.GameBatch;
import org.jfzr.protocol.LoginBusinessFrames;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.util.Hex;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class GatewayHandler implements StageHandler.RawObserver, StageHandler.DisconnectObserver {
  private static final Logger log = LoggerFactory.getLogger(GatewayHandler.class);
  private static final int OP_LOGON = 28971;
  private static final int OP_LOGON_RESULT = 22454;
  private final GameContext ctx;
  private final LoginBusinessFrames loginFrames;

  public GatewayHandler(GameContext inputCtx) {
    this.ctx = inputCtx;
    this.loginFrames = inputCtx.loginFrames();
  }

  @Override
  public Stage stage() {
    return Stage.GATEWAY;
  }

  @Override
  public void onConnect(Session clientSession) {
    log.info(
        "[Gateway] \u5ba2\u6237\u7aef\u63a5\u5165 {} \u2014\u2014"
            + " \u7acb\u5373\u660e\u6587\u4e0b\u53d1 WhoAreYou",
        clientSession.remote());
    this.ctx.sendWhoAreYou(clientSession, 1);
  }

  @Override
  public void onRawData(Session clientSession, byte[] payload, int onRawDataIndex) {
    log.info("[Gateway] \u539f\u59cb {} \u5b57\u8282: {}", onRawDataIndex, "[omitted]");
  }

  @Override
  public void onPacket(Session clientSession, Packet packet) {
    try (GameBatch.Scope scope = GameBatch.forSession(this.ctx, clientSession)) {
      this.handlePacket(clientSession, packet);
    }
  }

  private void handlePacket(Session clientSession, Packet packet) {
    if (!clientSession.keepAliveStarted()) {
      clientSession.keepAliveStarted(true);
      this.ctx.startKeepAlive(clientSession);
      log.info(
          "[Gateway] 收到首个上行帧 op=0x{} —— 启动保活（{}s）",
          Integer.toHexString(packet.opcode()).toUpperCase(),
          this.ctx.config().keepAliveSec());
    }

    switch (packet.opcode()) {
      case 2151:
        this.onAccountOption(clientSession, packet);
        break;
      case 4761:
        this.onRequestSwitchChannel(clientSession, packet);
        break;
      case 10444:
        this.onKnownNoReply(clientSession, packet);
        break;
      case 33002:
        try {
          this.ctx.sendPacket(
              clientSession, this.loginFrames.requestedAccountOption(clientSession, packet));
        } catch (IllegalArgumentException rejected) {
          log.debug("[Gateway] Invalid account option query len={}", packet.bodyLength());
        }
        break;
      case 28971:
        this.handleLogOn(clientSession, packet);
        break;
      case 32119:
        if (FeatureConfig.GATEWAY_CASH_REPLY) {
          this.onRequestCashInfoGateway(clientSession);
        } else {
          this.onKnownNoReply(clientSession, packet);
        }
        break;
      case 38875:
        this.loginFrames.clearInputCommandReset(clientSession, packet);
        break;
      case 58185:
        log.info("[Gateway] 客户端请求关闭（0xE349 ShutDown）—— 会话正常收尾");
        clientSession.shutdownRequested(true);
        break;
      case 63239:
        this.onRequestChannelList(clientSession, packet);
        break;
      case 63849:
        try {
          this.loginFrames.updateAccountOption(clientSession, packet);
        } catch (IllegalArgumentException rejected) {
          log.debug("[Gateway] Invalid account option update len={}", packet.bodyLength());
        }
        break;
      default:
        this.ctx.recordUnhandledOpcode(packet.opcode());
        log.info(
            "[Gateway] \u672a\u5b9e\u73b0 op=0x{} body={}",
            Integer.toHexString(packet.opcode()).toUpperCase(),
            Hex.toHex(packet.body()));
    }
  }

  private void handleLogOn(Session clientSession, Packet packet) {
    try {
      ClientLogon clientLogon;
      String text;
      boolean enabled;
      label41:
      {
        clientLogon = ClientLogon.read(packet);
        text = clientLogon.account();
        if (clientSession.channel().remoteAddress() instanceof InetSocketAddress inetSocketAddress
            && inetSocketAddress.getAddress().isLoopbackAddress()) {
          enabled = true;
          break label41;
        }

        enabled = false;
      }

      boolean currentEnabled = enabled;
      if (!LauncherApi.acceptNativeLogon(text, clientLogon.loginKey(), currentEnabled)) {
        log.warn("[Gateway] rejected missing/expired launcher authorization for account={}", text);
        clientSession.channel().close();
        return;
      }

      String remoteIp =
          (clientSession.channel() != null
                  && clientSession.channel().remoteAddress() instanceof InetSocketAddress isa)
              ? isa.getAddress().getHostAddress()
              : "";
      var activeBan =
          org.jfzr.fairplay.FairPlayBanStore.activeBan(this.ctx.database(), text, 0, remoteIp);
      if (activeBan != null) {
        log.warn(
            "[FairPlay] rejected suspended login account={} ip={} banId={} reason={}",
            text,
            remoteIp,
            activeBan.get("id"),
            activeBan.get("reason"));
        clientSession.channel().close();
        return;
      }

      clientSession.account(text);

      clientSession.accountId(hashAccount(text));
      log.info(
          "[Gateway] \u2605 LogOn: account='{}' local={} credential=redacted",
          text,
          currentEnabled);
      this.ctx.accounts().findOrCreate(text, "");
      this.ctx.observeReturneeLogin(clientSession);
      if (this.ctx.config().loginBatchReplayEnabled()) {
        this.replayLoginBatch(clientSession);

        publishLoginMembership(clientSession, text);
      } else {
        log.info("[Gateway] 响应模式（loginbatch.replay.enabled=false）—— 不回放登录批，等待客户端自主推进");
      }
    } catch (RuntimeException currentRuntimeException) {
      log.warn("[Gateway] LogOn \u89e3\u6790\u5931\u8d25: {}", currentRuntimeException.toString());
    }
  }

  private void publishLoginMembership(Session clientSession, String accountName) {
    try {
      long identifier = this.ctx.accounts().findOrCreate(accountName, "").id();
      FeatureDb.Vip currentVip = new FeatureDb(this.ctx.database()).vip(identifier);
      LocalDateTime localDateTime =
          FeaturePackets.parseExpire(
              org.jfzr.balance.SoloQuality.effectiveMembership(
                  this.ctx.database(), identifier, currentVip.membershipExpire()));
      boolean localEnabled = localDateTime != null && localDateTime.isAfter(LocalDateTime.now());
      byte[] membership = FeaturePackets.membership(0, localEnabled, localDateTime);
      this.ctx.sendPacket(clientSession, new Packet(17975, membership));
      log.info(
          "[vip] \u26050x4637 \u5df2\u4e0b\u53d1 active={} \u5230\u671f={} ({}B)",
          new Object[] {localEnabled, localDateTime, membership.length});
      FeatureDb featureDb = new FeatureDb(this.ctx.database());
      int cashPoint = featureDb.cashPoint(identifier);
      int boundCashPoint = featureDb.boundCashPoint(identifier);
      this.ctx.sendPacket(
          clientSession, new Packet(61256, FeaturePackets.cashInfo(cashPoint, boundCashPoint)));
      log.info(
          "[shop] \u26050xEF48 \u767b\u5f55\u671f\u4e0b\u53d1 \u70b9\u5238={}"
              + " \u7ed1\u5b9a\u70b9\u5238={}",
          cashPoint,
          boundCashPoint);
    } catch (RuntimeException runtimeException) {
      log.warn("[Gateway] 0x4637 \u4e0b\u53d1\u5931\u8d25: {}", runtimeException.getMessage());
    }
  }

  private void replayLoginBatch(Session clientSession) {
    List entries = this.ctx.config().replyIndices();
    if (entries.isEmpty()) {
      log.info(
          "[Gateway] loginbatch.reply.indices \u4e3a\u7a7a \u2014\u2014 \u4e0d\u4f5c\u5e94\u7b54");
    } else {
      int number = 0;

      for (int currentNumber : (java.lang.Iterable<Integer>) (java.lang.Iterable<?>) (entries)) {
        Packet packet = this.loginFrames.byIndex(clientSession, currentNumber);
        this.ctx.sendPacket(clientSession, packet);
        log.info(
            "[Gateway]   \u4e1a\u52a1\u5e94\u7b54 #{} op=0x{} ({}B)",
            new Object[] {
              currentNumber, Integer.toHexString(packet.opcode()), packet.body().length
            });
        number++;
      }

      log.info(
          "[Gateway] LogOn \u5e94\u7b54\u5b8c\u6210\uff1a{} \u5e27\uff08indices={}\uff09",
          number,
          entries);
      clientSession.loginBatchSent(true);
    }
  }

  private void onRequestChannelList(Session clientSession, Packet packet) {
    log.info(
        "[Gateway] RequestChannelList \u6536\u5230 body={} \u2192 \u56de AccountOption +"
            + " ChannelList",
        Hex.toHex(packet.body()));
    if (!clientSession.accountOptionSent()) {
      Packet currentPacket = this.loginFrames.byOpcode(clientSession, 2151);
      this.ctx.sendPacket(clientSession, currentPacket);
      clientSession.accountOptionSent(true);
      log.info(
          "[Gateway]   \u5148\u53d1 #15 AccountOption op=0x0867 ({}B)",
          currentPacket.body().length);
    } else {
      log.info("[Gateway]   AccountOption \u5df2\u53d1\u8fc7\uff0c\u8df3\u8fc7");
    }

    Packet localPacket = this.loginFrames.byOpcode(clientSession, 32267);
    this.ctx.sendPacket(clientSession, localPacket);
    log.info("[Gateway]   \u518d\u53d1 #16 ChannelList op=0x7E0B ({}B)", localPacket.body().length);
    this.ctx.startAutoAdvance(clientSession);
  }

  private void onRequestSwitchChannel(Session clientSession, Packet packet) {
    clientSession.switchChannelRequested(true);
    log.info(
        "[Gateway] RequestSwitchChannel \u6536\u5230 body={} \u2192 \u56de AllowSwitchChannel",
        Hex.toHex(packet.body()));
    this.ctx.sendPacket(clientSession, this.loginFrames.byOpcode(clientSession, 28780));
  }

  private void onRequestCashInfoGateway(Session clientSession) {
    try {
      long findOrCreate = this.ctx.accounts().findOrCreate(clientSession.account(), "").id();
      FeatureDb featureDb = new FeatureDb(this.ctx.database());
      int cashPoint = featureDb.cashPoint(findOrCreate);
      int boundCashPoint = featureDb.boundCashPoint(findOrCreate);
      byte[] cashInfo = FeaturePackets.cashInfo(cashPoint, boundCashPoint);
      this.ctx.sendPacket(clientSession, new Packet(61256, cashInfo));
      log.info(
          "[shop] \u2605\u7f51\u5173 0x7D77 \u2192 0xEF48 \u70b9\u5238={}"
              + " \u7ed1\u5b9a\u70b9\u5238={} ({}B)",
          new Object[] {cashPoint, boundCashPoint, cashInfo.length});
    } catch (Exception failure) {
      log.warn("[shop] \u7f51\u5173\u70b9\u5238\u5e94\u7b54\u5931\u8d25: {}", failure.getMessage());
    }
  }

  private void onAccountOption(Session clientSession, Packet packet) {
    log.info(
        "[Gateway] AccountOption \u8bf7\u6c42 body={} \u2192 \u56de AccountOption",
        Hex.toHex(packet.body()));
    this.ctx.sendPacket(clientSession, this.loginFrames.byOpcode(clientSession, 2151));
  }

  private void onKnownNoReply(Session clientSession, Packet packet) {
    log.info(
        "[Gateway] {} 请求 op=0x{} body={} —— 官方不回包，仅记录",
        new Object[] {
          nameOf(packet.opcode()),
          Integer.toHexString(packet.opcode()).toUpperCase(),
          Hex.toHex(packet.body())
        });
  }

  private static String nameOf(int nameOfIndex) {
    return switch (nameOfIndex) {
      case 10444 -> "(0x28CC)";
      case 32119 -> "_RequestCashInfo";
      case 33002 -> "GetAccountOption";
      default -> "?";
    };
  }

  private static long hashAccount(String index) {
    long identifier = 0L;

    for (int currentIndex = 0; currentIndex < index.length(); currentIndex++) {
      identifier = ((long) (index.charAt(currentIndex) % 31) + identifier * 31L) % 64000000L;
    }

    return identifier;
  }

  @Override
  public void onDisconnect(Session clientSession) {
    log.info("[Gateway] \u65ad\u5f00 account='{}'", clientSession.account());
  }
}

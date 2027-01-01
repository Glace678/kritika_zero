// 【模块职责】处理普通网关业务：会话保活、频道列表、切区和账户选项。
// 【上游入口与下游输出】GatewayHandler 保留登录与商城入口；本类复用原有会话及业务帧。
// 【线程模型与不变量】保持回包顺序与状态不变；日志保留原网关类别。
// 【安全修改指南】变更后复核大厅的频道及设置回包，不更改账户身份处理。
package org.jfzr.handler;

import org.jfzr.game.GameContext;
import org.jfzr.protocol.LoginBusinessFrames;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.util.Hex;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class GatewayBusinessRequests {
  private static final Logger log = LoggerFactory.getLogger(GatewayHandler.class);
  private final GameContext ctx;
  private final LoginBusinessFrames loginFrames;

  GatewayBusinessRequests(GameContext ctx, LoginBusinessFrames loginFrames) {
    this.ctx = ctx;
    this.loginFrames = loginFrames;
  }

  void beginPacket(Session clientSession, Packet packet) {
    if (!clientSession.keepAliveStarted()) {
      clientSession.keepAliveStarted(true);
      this.ctx.startKeepAlive(clientSession);
      log.info(
          "[Gateway] 收到首个上行帧 op=0x{} —— 启动保活（{}s）",
          Integer.toHexString(packet.opcode()).toUpperCase(),
          this.ctx.config().keepAliveSec());
    }
  }

  void handle(Session clientSession, Packet packet) {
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
          handleRejectedRequest(clientSession, "33002", rejected, false);
        }
        break;
      case 38875:
        try {
          this.loginFrames.clearInputCommandReset(clientSession, packet);
        } catch (IllegalArgumentException rejected) {
          handleRejectedRequest(clientSession, "38875", rejected, false);
        }
        break;
      case 58185:
        log.info("[Gateway] 客户端请求关闭（0xE349 ShutDown）—— 会话正常收尾");
        clientSession.shutdownRequested(true);
        clientSession.revoke();
        if (clientSession.channel() != null) {
          clientSession.channel().close();
        }
        break;
      case 63239:
        this.onRequestChannelList(clientSession, packet);
        break;
      case 63849:
        try {
          this.loginFrames.updateAccountOption(clientSession, packet);
        } catch (IllegalArgumentException rejected) {
          handleRejectedRequest(clientSession, "63849", rejected, false);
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

  private void onRequestChannelList(Session clientSession, Packet packet) {
    log.info(
        "[Gateway] RequestChannelList \u6536\u5230 body={} \u2192 \u56de AccountOption +"
            + " ChannelList",
        Hex.toHex(packet.body()));
    if (!clientSession.accountOptionSent()) {
      Packet currentPacket;
      try {
        currentPacket = this.loginFrames.byOpcode(clientSession, 2151);
      } catch (IllegalArgumentException rejected) {
        handleRejectedRequest(clientSession, "63239", rejected, true);
        return;
      }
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
    if (clientSession == null
        || clientSession.isRevoked()
        || clientSession.switchChannelRequested()) {
      log.warn(
          "[Gateway] 拒绝重复或已吊销的 RequestSwitchChannel session={} account='{}' revoked={}"
              + " switchRequested={}",
          clientSession == null ? "null" : clientSession.id(),
          clientSession == null ? "" : clientSession.account(),
          clientSession != null && clientSession.isRevoked(),
          clientSession != null && clientSession.switchChannelRequested());
      if (clientSession != null) {
        clientSession.revoke();
        this.ctx.sessions().remove(clientSession);
        if (clientSession.channel() != null) {
          clientSession.channel().close();
        }
      }
      return;
    }
    log.info(
        "[Gateway] RequestSwitchChannel \u6536\u5230 body={} \u2192 \u56de AllowSwitchChannel",
        Hex.toHex(packet.body()));
    clientSession.switchChannelRequested(true);
    try {
      Packet reply = this.loginFrames.byOpcode(clientSession, 28780);
      this.ctx.sendPacketRevokeAndClose(clientSession, reply);
    } catch (IllegalArgumentException rejected) {
      handleRejectedRequest(clientSession, "4761", rejected, true);
    }
  }

  private void onAccountOption(Session clientSession, Packet packet) {
    log.info(
        "[Gateway] AccountOption \u8bf7\u6c42 body={} \u2192 \u56de AccountOption",
        Hex.toHex(packet.body()));
    try {
      this.ctx.sendPacket(clientSession, this.loginFrames.byOpcode(clientSession, 2151));
    } catch (IllegalArgumentException rejected) {
      handleRejectedRequest(clientSession, "2151", rejected, true);
    }
  }

  private void handleRejectedRequest(
      Session clientSession, String op, IllegalArgumentException rejected, boolean forceClose) {
    if (clientSession != null && (forceClose || clientSession.isRevoked())) {
      clientSession.revoke();
      String account = clientSession.account();
      if (account != null && !account.isBlank()) {
        this.loginFrames.revokeSwitchTickets(account);
        this.ctx.sessions().revokeAccountSessions(account);
      }
      if (clientSession.channel() != null) {
        clientSession.channel().close();
      }
    }
    log.debug("[Gateway] rejected op={} reason={}", op, rejected.getMessage());
  }

  void onKnownNoReply(Session clientSession, Packet packet) {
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
}

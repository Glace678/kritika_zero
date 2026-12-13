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

public final class GatewayHandler implements StageHandler {
  private static final Logger log = LoggerFactory.getLogger(GatewayHandler.class);
  private static final int OP_LOGON = 28971;
  private static final int OP_LOGON_RESULT = 22454;
  private final GameContext ctx;
  private final LoginBusinessFrames loginFrames;

  public GatewayHandler(GameContext var1) {
    this.ctx = var1;
    this.loginFrames = var1.loginFrames();
  }

  @Override
  public Stage stage() {
    return Stage.GATEWAY;
  }

  @Override
  public void onConnect(Session var1) {
    log.info("[Gateway] \u5ba2\u6237\u7aef\u63a5\u5165 {} \u2014\u2014 \u7acb\u5373\u660e\u6587\u4e0b\u53d1 WhoAreYou", var1.remote());
    this.ctx.sendWhoAreYou(var1, 1);
  }

  @Override
  public void onRawData(Session var1, byte[] var2, int var3) {
    log.info("[Gateway] \u539f\u59cb {} \u5b57\u8282: {}", var3, "[omitted]");
  }

  @Override
  public void onPacket(Session var1, Packet var2) {
    try (GameBatch.Scope var3 = GameBatch.forSession(this.ctx, var1)) {
      this.handlePacket(var1, var2);
    }
  }

  private void handlePacket(Session var1, Packet var2) {
    if (!var1.keepAliveStarted()) {
      var1.keepAliveStarted(true);
      this.ctx.startKeepAlive(var1);
      log.info(
        "[Gateway] \u6536\u5230\u9996\u4e2a\u4e0a\u884c\u5e27 op=0x{} \u2014\u2014 \u542f\u52a8\u4fdd\u6d3b\uff08{}s\uff09",
        Integer.toHexString(var2.opcode()).toUpperCase(),
        this.ctx.config().keepAliveSec()
      );
    }

    switch (var2.opcode()) {
      case 2151:
        this.onAccountOption(var1, var2);
        break;
      case 4761:
        this.onRequestSwitchChannel(var1, var2);
        break;
      case 10444:
        this.onKnownNoReply(var1, var2);
        break;
      case 33002:
        try {
          this.ctx.sendPacket(var1, this.loginFrames.requestedAccountOption(var1, var2));
        } catch (IllegalArgumentException rejected) {
          log.debug("[Gateway] Invalid account option query len={}", var2.bodyLength());
        }
        break;
      case 28971:
        this.handleLogOn(var1, var2);
        break;
      case 32119:
        if (FeatureConfig.GATEWAY_CASH_REPLY) {
          this.onRequestCashInfoGateway(var1);
        } else {
          this.onKnownNoReply(var1, var2);
        }
        break;
      case 38875:
        this.loginFrames.clearInputCommandReset(var1, var2);
        break;
      case 58185:
        log.info("[Gateway] \u5ba2\u6237\u7aef\u8bf7\u6c42\u5173\u95ed\uff080xE349 ShutDown\uff09\u2014\u2014 \u4f1a\u8bdd\u6b63\u5e38\u6536\u5c3e");
        var1.shutdownRequested(true);
        break;
      case 63239:
        this.onRequestChannelList(var1, var2);
        break;
      case 63849:
        try {
          this.loginFrames.updateAccountOption(var1, var2);
        } catch (IllegalArgumentException rejected) {
          log.debug("[Gateway] Invalid account option update len={}", var2.bodyLength());
        }
        break;
      default:
        this.ctx.recordUnhandledOpcode(var2.opcode());
        log.info("[Gateway] \u672a\u5b9e\u73b0 op=0x{} body={}", Integer.toHexString(var2.opcode()).toUpperCase(), Hex.toHex(var2.body()));
    }
  }

  private void handleLogOn(Session var1, Packet var2) {
    try {
      ClientLogon var3;
      String var4;
      boolean var10000;
      label41: {
        var3 = ClientLogon.read(var2);
        var4 = var3.account();
        if (var1.channel().remoteAddress() instanceof InetSocketAddress var7 && var7.getAddress().isLoopbackAddress()) {
          var10000 = true;
          break label41;
        }

        var10000 = false;
      }

      boolean var6 = var10000;
      if (!LauncherApi.acceptNativeLogon(var4, var3.loginKey(), var6)) {
        log.warn("[Gateway] rejected missing/expired launcher authorization for account={}", var4);
        var1.channel().close();
        return;
      }

      String remoteIp = (var1.channel() != null && var1.channel().remoteAddress() instanceof InetSocketAddress isa)
          ? isa.getAddress().getHostAddress() : "";
      var activeBan = org.jfzr.fairplay.FairPlayBanStore.activeBan(this.ctx.database(), var4, 0, remoteIp);
      if (activeBan != null) {
        log.warn("[FairPlay] rejected suspended login account={} ip={} banId={} reason={}",
            var4, remoteIp, activeBan.get("id"), activeBan.get("reason"));
        var1.channel().close();
        return;
      }

      var1.account(var4);

      var1.accountId(hashAccount(var4));
      log.info("[Gateway] \u2605 LogOn: account='{}' local={} credential=redacted", var4, var6);
      this.ctx.accounts().findOrCreate(var4, "");
      if (this.ctx.config().loginBatchReplayEnabled()) {
        this.replayLoginBatch(var1);

        try {
          long var18 = this.ctx.accounts().findOrCreate(var4, "").id();
          FeatureDb.Vip var9 = new FeatureDb(this.ctx.database()).vip(var18);
          LocalDateTime var10 = FeaturePackets.parseExpire(org.jfzr.balance.SoloQuality.effectiveMembership(this.ctx.database(),var18,var9.membershipExpire()));
          boolean var11 = var10 != null && var10.isAfter(LocalDateTime.now());
          byte[] var12 = FeaturePackets.membership(0, var11, var10);
          this.ctx.sendPacket(var1, new Packet(17975, var12));
          log.info("[vip] \u26050x4637 \u5df2\u4e0b\u53d1 active={} \u5230\u671f={} ({}B)", new Object[]{var11, var10, var12.length});
          FeatureDb var13 = new FeatureDb(this.ctx.database());
          int var14 = var13.cashPoint(var18);
          int var15 = var13.boundCashPoint(var18);
          this.ctx.sendPacket(var1, new Packet(61256, FeaturePackets.cashInfo(var14, var15)));
          log.info("[shop] \u26050xEF48 \u767b\u5f55\u671f\u4e0b\u53d1 \u70b9\u5238={} \u7ed1\u5b9a\u70b9\u5238={}", var14, var15);
        } catch (RuntimeException var16) {
          log.warn("[Gateway] 0x4637 \u4e0b\u53d1\u5931\u8d25: {}", var16.getMessage());
        }
      } else {
        log.info(
          "[Gateway] \u54cd\u5e94\u6a21\u5f0f\uff08loginbatch.replay.enabled=false\uff09\u2014\u2014 \u4e0d\u56de\u653e\u767b\u5f55\u6279\uff0c\u7b49\u5f85\u5ba2\u6237\u7aef\u81ea\u4e3b\u63a8\u8fdb"
        );
      }
    } catch (RuntimeException var17) {
      log.warn("[Gateway] LogOn \u89e3\u6790\u5931\u8d25: {}", var17.toString());
    }
  }

  private void replayLoginBatch(Session var1) {
    List var2 = this.ctx.config().replyIndices();
    if (var2.isEmpty()) {
      log.info("[Gateway] loginbatch.reply.indices \u4e3a\u7a7a \u2014\u2014 \u4e0d\u4f5c\u5e94\u7b54");
    } else {
      int var3 = 0;

      for (int var5 : (java.lang.Iterable<Integer>)(java.lang.Iterable<?>)(var2)) {
        Packet var6 = this.loginFrames.byIndex(var1, var5);
        this.ctx.sendPacket(var1, var6);
        log.info("[Gateway]   \u4e1a\u52a1\u5e94\u7b54 #{} op=0x{} ({}B)", new Object[]{var5, Integer.toHexString(var6.opcode()), var6.body().length});
        var3++;
      }

      log.info("[Gateway] LogOn \u5e94\u7b54\u5b8c\u6210\uff1a{} \u5e27\uff08indices={}\uff09", var3, var2);
      var1.loginBatchSent(true);
    }
  }

  private void onRequestChannelList(Session var1, Packet var2) {
    log.info("[Gateway] RequestChannelList \u6536\u5230 body={} \u2192 \u56de AccountOption + ChannelList", Hex.toHex(var2.body()));
    if (!var1.accountOptionSent()) {
      Packet var3 = this.loginFrames.byOpcode(var1, 2151);
      this.ctx.sendPacket(var1, var3);
      var1.accountOptionSent(true);
      log.info("[Gateway]   \u5148\u53d1 #15 AccountOption op=0x0867 ({}B)", var3.body().length);
    } else {
      log.info("[Gateway]   AccountOption \u5df2\u53d1\u8fc7\uff0c\u8df3\u8fc7");
    }

    Packet var4 = this.loginFrames.byOpcode(var1, 32267);
    this.ctx.sendPacket(var1, var4);
    log.info("[Gateway]   \u518d\u53d1 #16 ChannelList op=0x7E0B ({}B)", var4.body().length);
    this.ctx.startAutoAdvance(var1);
  }

  private void onRequestSwitchChannel(Session var1, Packet var2) {
    var1.switchChannelRequested(true);
    log.info("[Gateway] RequestSwitchChannel \u6536\u5230 body={} \u2192 \u56de AllowSwitchChannel", Hex.toHex(var2.body()));
    this.ctx.sendPacket(var1, this.loginFrames.byOpcode(var1, 28780));
  }

  private void onRequestCashInfoGateway(Session var1) {
    try {
      long var2 = this.ctx.accounts().findOrCreate(var1.account(), "").id();
      FeatureDb var4 = new FeatureDb(this.ctx.database());
      int var5 = var4.cashPoint(var2);
      int var6 = var4.boundCashPoint(var2);
      byte[] var7 = FeaturePackets.cashInfo(var5, var6);
      this.ctx.sendPacket(var1, new Packet(61256, var7));
      log.info("[shop] \u2605\u7f51\u5173 0x7D77 \u2192 0xEF48 \u70b9\u5238={} \u7ed1\u5b9a\u70b9\u5238={} ({}B)", new Object[]{var5, var6, var7.length});
    } catch (Exception var8) {
      log.warn("[shop] \u7f51\u5173\u70b9\u5238\u5e94\u7b54\u5931\u8d25: {}", var8.getMessage());
    }
  }

  private void onAccountOption(Session var1, Packet var2) {
    log.info("[Gateway] AccountOption \u8bf7\u6c42 body={} \u2192 \u56de AccountOption", Hex.toHex(var2.body()));
    this.ctx.sendPacket(var1, this.loginFrames.byOpcode(var1, 2151));
  }

  private void onKnownNoReply(Session var1, Packet var2) {
    log.info(
      "[Gateway] {} \u8bf7\u6c42 op=0x{} body={} \u2014\u2014 \u5b98\u65b9\u4e0d\u56de\u5305\uff0c\u4ec5\u8bb0\u5f55",
      new Object[]{nameOf(var2.opcode()), Integer.toHexString(var2.opcode()).toUpperCase(), Hex.toHex(var2.body())}
    );
  }

  private static String nameOf(int var0) {
    return switch (var0) {
      case 10444 -> "(0x28CC)";
      case 32119 -> "_RequestCashInfo";
      case 33002 -> "GetAccountOption";
      default -> "?";
    };
  }

  private static long hashAccount(String var0) {
    long var1 = 0L;

    for (int var3 = 0; var3 < var0.length(); var3++) {
      var1 = ((long)(var0.charAt(var3) % 31) + var1 * 31L) % 64000000L;
    }

    return var1;
  }

  @Override
  public void onDisconnect(Session var1) {
    log.info("[Gateway] \u65ad\u5f00 account='{}'", var1.account());
  }
}

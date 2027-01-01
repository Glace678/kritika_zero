/* 【模块职责】端到端回归验证 GameHandler.dispatchTarget 账号级验证码门控、切角延续、TTL 过期重发阻断、断线重登记忆与作答解锁闭环。
 * 【上游入口与下游输出】在隔离临时 SQLite + GameContext + GameHandler + Netty EmbeddedChannel 上驱动真实协议分发与 FairPlay 回调链路。
 * 【线程模型与不变量】使用可注入时钟确定性推进 5 分钟 TTL，不触碰真实存档库；结束后清空静态状态、回收批处理引擎并删除临时目录。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 GameHandler、P12SessionCaptchaStore、L054_CaptchaGateGuard 或 FairPlayReportBridge 后运行本类 main。
 */

package org.jfzr.handler;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.config.ServerConfig;
import org.jfzr.crypto.CryptorFactory;
import org.jfzr.crypto.ICryptor;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.feature.P12EventSessionService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Preparation;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Target;
import org.jfzr.net.ConnectionHandler;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.redteam.guards.L054_CaptchaGateGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class GameHandlerCaptchaGateRegression {
  private static final int OP_BUSINESS_SHOP = OpcodeCatalog.OP_ECONOMY_SHOP_2878;
  private static final int OP_BUSINESS_SKILL = OpcodeCatalog.OP_USE_SKILL;
  private static final int OP_BUSINESS_HUD = P12EventSessionService.OP_UPDATE_CUSTOM_HUD_OFFSET;
  private static final AtomicInteger CHECKS = new AtomicInteger();

  private GameHandlerCaptchaGateRegression() {}

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    CHECKS.incrementAndGet();
  }

  private static ServerConfig testConfig(Path dbPath) {
    Path resDir =
        Files.isDirectory(Path.of("resource-minimal"))
            ? Path.of("resource-minimal")
            : Path.of("../resource-minimal");
    ServerConfig base = ServerConfig.load();
    return new ServerConfig(
        base.bindAddress(), base.worldStatusPort(), base.gatewayPort(), base.gamePort(),
        dbPath.toString(), resDir.toAbsolutePath().toString(), base.frameMode(),
        base.frameDumpLimit(), base.worldName(), base.worldStatusText(), base.advertiseHost(),
        base.logLevel(), base.worldStatusReplyEnabled(), base.worldStatusReplyOp(),
        base.handshakeReplyEnabled(), base.loginBatchReplayEnabled(),
        base.loginBatchReplyIndices(), base.autoAdvanceEnabled(), base.autoAdvanceSec(),
        base.roleListFrom(), base.roleListTo(), base.keepAliveSec(), false,
        base.worldStatusPushHex(), base.soloBalance());
  }

  private static GameContext openContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static Packet readNextServerPacket(
      EmbeddedChannel channel, FrameCodec codec, ICryptor clientDec) {
    ByteBuf out = channel.readOutbound();
    check(out != null, "expected outbound frame on EmbeddedChannel");
    try {
      byte[] raw = new byte[out.readableBytes()];
      out.readBytes(raw);
      if (clientDec != null) {
        clientDec.decodeInPlace(raw, 4, raw.length - 4);
      }
      Packet inner = FrameCodec.unwrapContainer(raw);
      if (inner != null) {
        return inner;
      }
      FrameCodec.Decoded decoded = codec.tryDecode(raw, raw.length);
      check(decoded.frame() != null, "outbound frame must decode cleanly");
      return decoded.frame();
    } finally {
      out.release();
    }
  }

  private static byte[] wrapNativeEnvelope(int opcode, byte[] payload) {
    byte[] body = java.util.Arrays.copyOf(payload, payload.length + 3);
    body[payload.length] = 0;
    byte[] frame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, opcode, body);
    int checksum = 0;
    for (int offset = 0; offset < frame.length - 2; offset++) {
      checksum ^= Byte.toUnsignedInt(frame[offset]) << 8;
      for (int bit = 0; bit < Byte.SIZE; bit++) {
        int poly = (checksum & 0x8000) == 0 ? 0 : 0x8005;
        checksum = ((checksum << 1) ^ poly) & 0xFFFF;
      }
    }
    body[payload.length + 1] = (byte) (checksum >>> 8);
    body[payload.length + 2] = (byte) checksum;
    return body;
  }

  private static String readIssuedCaptchaKey(
      EmbeddedChannel channel, GameContext ctx, ICryptor clientDec, String label) {
    Packet pushed = readNextServerPacket(channel, ctx.frameCodec(), clientDec);
    check(pushed.opcode() == P12EventSessionService.OP_ISSUE_CAPTCHA, label + " opcode 0x8A67");
    String key =
        String.valueOf(
            P12BinaryWireCodec.decodeS2c(P12EventSessionService.OP_ISSUE_CAPTCHA, pushed.body())
                .get("Key"));
    check(!key.isEmpty(), label + " key non-empty");
    return key;
  }

  private static Session openLiveSession(
      GameContext ctx,
      GameHandler handler,
      EmbeddedChannel channel,
      long accountId,
      String account,
      int charId) {
    Packet whoAreYou = readNextServerPacket(channel, ctx.frameCodec(), null);
    check(whoAreYou.opcode() == 37981, "handshake emits WhoAreYou");
    Session live = null;
    for (Session s : ctx.sessions().byStage(Stage.GAME)) {
      if (s.channel() == channel) {
        live = s;
        break;
      }
    }
    check(live != null, "live session registered for channel");
    live.account(account);
    live.accountId(accountId);
    live.characterId(charId);
    live.villageEntry(true);
    ctx.sessions().claimAccountOwnership(live);
    return live;
  }

  private static void verifyDispatchBlockingAndWhitelist(
      GameHandler handler, Session live, AtomicInteger bizHits, AtomicInteger allowHits) {
    var bizTarget =
        new Target<GameHandler>(
            "test.biz", Preparation.IMMEDIATE, (h, s, p) -> bizHits.incrementAndGet());
    var allowTarget =
        new Target<GameHandler>(
            "test.allow", Preparation.IMMEDIATE, (h, s, p) -> allowHits.incrementAndGet());

    handler.dispatchTarget(live, new Packet(OP_BUSINESS_SHOP, new byte[0]), bizTarget, false);
    handler.dispatchTarget(live, new Packet(OP_BUSINESS_SKILL, new byte[0]), bizTarget, false);
    handler.dispatchTarget(live, new Packet(OP_BUSINESS_HUD, new byte[0]), bizTarget, false);
    handler.dispatchTarget(
        live, new Packet(OpcodeCatalog.OP_SELECT_PLAYER, new byte[0]), bizTarget, false);
    check(bizHits.get() == 0, "all non-whitelisted business opcodes blocked by dispatchTarget");

    handler.dispatchTarget(
        live, new Packet(L054_CaptchaGateGuard.OP_ALIVE, new byte[0]), allowTarget, false);
    handler.dispatchTarget(
        live,
        new Packet(L054_CaptchaGateGuard.OP_REQUEST_SERVER_TIME, new byte[0]),
        allowTarget,
        false);
    check(allowHits.get() == 2, "whitelisted Alive & RequestServerTime allowed while pending");
  }

  private static void runFullLifecycle(Path dir) throws Exception {
    Path dbPath = dir.resolve("captcha-gate.db");
    ServerConfig config = testConfig(dbPath);
    AtomicLong fakeNow = new AtomicLong(1_700_200_000_000L);
    P12EventSessionService.setCaptchaClockForTest(fakeNow::get);
    P12EventSessionService.clearCaptchaStateForTest();

    try (Database db = new Database(dbPath.toString(), config.soloBalance())) {
      db.applySchema();
      try (GameContext ctx = openContext(config, db)) {
        GameHandler handler = new GameHandler(ctx);
        long accId = ctx.accounts().findOrCreate("gateTargetUser", "").id();
        long otherAccId = ctx.accounts().findOrCreate("cleanOtherUser", "").id();
        int charA = Math.toIntExact(ctx.characters().create(accId, 0, "GateCharA", 1).id());
        int charB = Math.toIntExact(ctx.characters().create(accId, 1, "GateCharB", 1).id());
        int cleanChar = Math.toIntExact(ctx.characters().create(otherAccId, 0, "CleanChar", 1).id());

        EmbeddedChannel ch1 = new EmbeddedChannel(new ConnectionHandler(ctx, Stage.GAME, handler));
        EmbeddedChannel chOther =
            new EmbeddedChannel(new ConnectionHandler(ctx, Stage.GAME, handler));
        EmbeddedChannel chReconnect = null;
        Session session1 = null;
        Session cleanSession = null;
        Session session2 = null;
        try {
          ICryptor dec1 = CryptorFactory.clientUplink(-118295816);
          session1 = openLiveSession(ctx, handler, ch1, accId, "gateTargetUser", charA);
          cleanSession = openLiveSession(ctx, handler, chOther, otherAccId, "cleanOtherUser", cleanChar);

          // 1. FairPlay high-risk trigger issues 0x8A67 and blocks business opcodes.
          FairPlayReportBridge.recordGeometryViolation(ctx.database(), session1);
          String key0 = readIssuedCaptchaKey(ch1, ctx, dec1, "initial challenge");
          check(FairPlayReportBridge.isHighRisk(session1), "session1 marked highRisk");
          check(P12EventSessionService.hasPendingCaptcha(session1), "session1 pending captcha");
          check(L054_CaptchaGateGuard.isPending(session1), "guard marks session1 pending");

          AtomicInteger bizHits = new AtomicInteger();
          AtomicInteger allowHits = new AtomicInteger();
          verifyDispatchBlockingAndWhitelist(handler, session1, bizHits, allowHits);

          // Unrelated account remains unaffected.
          AtomicInteger cleanHits = new AtomicInteger();
          var cleanTarget =
              new Target<GameHandler>(
                  "test.clean", Preparation.IMMEDIATE, (h, s, p) -> cleanHits.incrementAndGet());
          handler.dispatchTarget(
              cleanSession, new Packet(OP_BUSINESS_SHOP, new byte[0]), cleanTarget, false);
          check(cleanHits.get() == 1, "unrelated clean account is not blocked");

          // 2. Character switch on same account (charA -> charB) stays blocked.
          session1.characterId(charB);
          check(P12EventSessionService.hasPendingCaptcha(session1), "charB inherits pending captcha");
          check(L054_CaptchaGateGuard.isPending(session1), "guard keeps charB pending");
          var bizTarget =
              new Target<GameHandler>(
                  "test.biz2", Preparation.IMMEDIATE, (h, s, p) -> bizHits.incrementAndGet());
          handler.dispatchTarget(
              session1, new Packet(OP_BUSINESS_SHOP, new byte[0]), bizTarget, false);
          check(bizHits.get() == 0, "charB still blocked after character switch");

          // 3. Advance clock past 5-minute TTL -> fail-closed (no auto-release) + reissue 0x8A67.
          fakeNow.addAndGet(L054_CaptchaGateGuard.DEFAULT_CHALLENGE_TTL_MS + 5_000L);
          check(
              P12EventSessionService.hasPendingCaptcha(charA),
              "charA pending captcha does NOT auto-clear after 5m TTL");
          check(
              P12EventSessionService.hasPendingCaptcha(session1),
              "session1 pending captcha does NOT auto-clear after 5m TTL");
          handler.dispatchTarget(
              session1, new Packet(OP_BUSINESS_SKILL, new byte[0]), bizTarget, false);
          check(bizHits.get() == 0, "business packet still blocked after 5m TTL");
          String reissuedKey = readIssuedCaptchaKey(ch1, ctx, dec1, "post-TTL reissued challenge");
          check(!reissuedKey.equals(key0), "post-TTL reissued challenge rotates key");

          // 4. OP_LOGOFF is whitelisted while pending and does not clear account pending state.
          handler.onPacket(session1, new Packet(OpcodeCatalog.OP_LOGOFF, new byte[0]));
          ch1.runPendingTasks();
          Packet logoffReply = readNextServerPacket(ch1, ctx.frameCodec(), dec1);
          check(logoffReply.opcode() == OpcodeCatalog.F_LOGOFF, "OP_LOGOFF allowed while pending");
          check(!ch1.isActive(), "OP_LOGOFF closes channel");

          // 5. Reconnect with a brand-new pre-character Session -> still highRisk & blocked.
          chReconnect = new EmbeddedChannel(new ConnectionHandler(ctx, Stage.GAME, handler));
          ICryptor dec2 = CryptorFactory.clientUplink(-118295816);
          session2 = openLiveSession(ctx, handler, chReconnect, accId, "gateTargetUser", -1);
          check(FairPlayReportBridge.isHighRisk(session2), "highRisk persists across reconnect");
          check(P12EventSessionService.hasPendingCaptcha(session2), "pending persists across reconnect");
          check(L054_CaptchaGateGuard.isPending(session2), "guard pending persists across reconnect");
          handler.dispatchTarget(
              session2, new Packet(OP_BUSINESS_SHOP, new byte[0]), bizTarget, false);
          check(bizHits.get() == 0, "reconnected session blocked before solving captcha");

          // 6. Solve captcha on reconnected pre-character session via whitelisted 0xABA7 -> unlocks.
          byte[] solveBody =
              wrapNativeEnvelope(
                  P12EventSessionService.OP_VALIDATE_CAPTCHA,
                  new PacketWriter().bytes(RoleListBuilder.wstr(reissuedKey)).toByteArray());
          handler.onPacket(
              session2, new Packet(P12EventSessionService.OP_VALIDATE_CAPTCHA, solveBody));
          Packet valReply = readNextServerPacket(chReconnect, ctx.frameCodec(), dec2);
          Map<String, Object> fields =
              P12BinaryWireCodec.decodeReply(
                  P12BinaryWireCodec.route(P12EventSessionService.OP_VALIDATE_CAPTCHA),
                  valReply.body());
          check(((Number) fields.get("Result")).intValue() == 0, "0xABA7 succeeds on reconnect");
          check(!P12EventSessionService.hasPendingCaptcha(session2), "pending cleared after solve");
          check(!L054_CaptchaGateGuard.isPending(session2), "guard cleared after solve");
          check(!FairPlayReportBridge.isHighRisk(session2), "highRisk cleared after solve");

          // Normal business dispatch resumes immediately.
          session2.characterId(charA);
          handler.dispatchTarget(
              session2, new Packet(OP_BUSINESS_SHOP, new byte[0]), bizTarget, false);
          check(bizHits.get() == 1, "business opcode resumes immediately after captcha solved");
        } finally {
          if (session1 != null) {
            FairPlayReportBridge.clearHighRisk(session1);
            FairPlayReportBridge.clear(session1);
          }
          if (cleanSession != null) {
            FairPlayReportBridge.clear(cleanSession);
          }
          if (session2 != null) {
            FairPlayReportBridge.clearHighRisk(session2);
            FairPlayReportBridge.clear(session2);
          }
          FairPlayReportBridge.bindCaptchaIssuer(ctx.database(), null);
          P12WaveRouter.shutdownBatchEngine(ctx.database());
          ch1.finishAndReleaseAll();
          chOther.finishAndReleaseAll();
          if (chReconnect != null) {
            chReconnect.finishAndReleaseAll();
          }
        }
      }
    } finally {
      P12EventSessionService.setCaptchaClockForTest(null);
      P12EventSessionService.clearCaptchaStateForTest();
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("gamehandler-captcha-gate-");
    try {
      runFullLifecycle(dir);
    } finally {
      try (var walk = Files.walk(dir)) {
        walk.sorted(Comparator.reverseOrder())
            .forEach(
                p -> {
                  try {
                    Files.deleteIfExists(p);
                  } catch (Exception ignored) {
                    // Best-effort temp cleanup.
                  }
                });
      }
    }
    System.out.println(
        "{\"gameHandlerCaptchaGateRegressionChecks\":" + CHECKS.get() + ",\"status\":\"PASS\"}");
  }
}

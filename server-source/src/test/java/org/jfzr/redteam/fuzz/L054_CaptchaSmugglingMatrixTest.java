/* 【模块职责】基于真实已注册操作码 0xA177/0x841D/0xB13B 的防假阳性验证码走私靶场与账号级闸门回归矩阵。
 * 【上游入口与下游输出】前置校验 P12BinaryWireCodec.route(op) != null，驱动 GameHandler + EmbeddedChannel 与 L054_CaptchaAccountGateGuard。
 * 【线程模型与不变量】使用临时 SQLite、测试时钟与隔离 EmbeddedChannel；不修改存量文件，退出前清理静态状态与批处理引擎。
 * 【安全修改指南（供人类与轻量 AI 阅读）】在主干接线前后运行本类 main，确认 0xB13B 真实注册且拦截率与零误杀断言全绿。
 */

package org.jfzr.redteam.fuzz;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.config.ServerConfig;
import org.jfzr.crypto.CryptorFactory;
import org.jfzr.crypto.ICryptor;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.SessionObservations;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12EventSessionService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.handler.GameHandler;
import org.jfzr.net.ConnectionHandler;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.redteam.guards.L054_CaptchaAccountGateGuard;
import org.jfzr.redteam.guards.L054_CaptchaGateGuard.Action;
import org.jfzr.redteam.guards.L054_CaptchaGateGuard.FailureOutcome;
import org.jfzr.redteam.guards.L054_CaptchaGateGuard.GateDecision;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L054_CaptchaSmugglingMatrixTest {
  private static final int OP_SMUGGLE_RAID_LIST = 0xA177;
  private static final int OP_SMUGGLE_SEC_KB = 0x841D;
  private static final int OP_SMUGGLE_CASH_EXCHANGE = P12EconomyService.OP_CASH_EXCHANGE_MY_LIST;
  private static final int OP_UNREGISTERED_LEGACY_D247 = 0xD247;
  private static final int[] CALIBRATED_SMUGGLE_OPS = {
    OP_SMUGGLE_RAID_LIST, OP_SMUGGLE_SEC_KB, OP_SMUGGLE_CASH_EXCHANGE
  };
  private static final AtomicInteger CHECKS = new AtomicInteger();

  private L054_CaptchaSmugglingMatrixTest() {}

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    CHECKS.incrementAndGet();
  }

  private static void verifyCalibratedOpcodeRegistrations() {
    check(OP_SMUGGLE_CASH_EXCHANGE == 0xB13B, "OP_CASH_EXCHANGE_MY_LIST must equal 0xB13B");
    for (int op : CALIBRATED_SMUGGLE_OPS) {
      P12BinaryWireCodec.RouteSchema route = P12BinaryWireCodec.route(op);
      check(
          route != null,
          "smuggling probe opcode must be registered in P12BinaryWireCodec: 0x"
              + Integer.toHexString(op));
      check(
          L054_CaptchaAccountGateGuard.isRegisteredP12Opcode(op),
          "guard self-check confirms registered opcode: 0x" + Integer.toHexString(op));
      check(
          L054_CaptchaAccountGateGuard.requireRegisteredP12Opcode(op) == route,
          "requireRegisteredP12Opcode returns matching route for 0x" + Integer.toHexString(op));
    }
    L054_CaptchaAccountGateGuard.requireAllRegisteredP12Opcodes(CALIBRATED_SMUGGLE_OPS);

    check(
        P12BinaryWireCodec.route(OP_UNREGISTERED_LEGACY_D247) == null,
        "regression guard: legacy 0xD247 must remain unregistered in P12BinaryWireCodec");
    check(
        !L054_CaptchaAccountGateGuard.isRegisteredP12Opcode(OP_UNREGISTERED_LEGACY_D247),
        "guard self-check flags 0xD247 as unregistered");
    boolean rejected = false;
    try {
      L054_CaptchaAccountGateGuard.requireRegisteredP12Opcode(OP_UNREGISTERED_LEGACY_D247);
    } catch (IllegalArgumentException expected) {
      rejected = true;
    }
    check(rejected, "requireRegisteredP12Opcode rejects unregistered 0xD247");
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
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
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

  private static int guardedDispatch(
      Database db, Session session, int opcode, byte[] body, List<Packet> sink) {
    if (L054_CaptchaAccountGateGuard.blockIfPending(session, opcode)) {
      return 0;
    }
    int before = sink.size();
    P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add);
    return sink.size() - before;
  }

  private static ServerConfig testConfig(Path dbPath) {
    Path resDir =
        Files.isDirectory(Path.of("resource-minimal"))
            ? Path.of("resource-minimal")
            : Path.of("../resource-minimal");
    ServerConfig base = ServerConfig.load();
    return new ServerConfig(
        base.bindAddress(),
        base.worldStatusPort(),
        base.gatewayPort(),
        base.gamePort(),
        dbPath.toString(),
        resDir.toAbsolutePath().toString(),
        base.frameMode(),
        base.frameDumpLimit(),
        base.worldName(),
        base.worldStatusText(),
        base.advertiseHost(),
        base.logLevel(),
        base.worldStatusReplyEnabled(),
        base.worldStatusReplyOp(),
        base.handshakeReplyEnabled(),
        base.loginBatchReplayEnabled(),
        base.loginBatchReplyIndices(),
        base.autoAdvanceEnabled(),
        base.autoAdvanceSec(),
        base.roleListFrom(),
        base.roleListTo(),
        base.keepAliveSec(),
        false,
        base.worldStatusPushHex(),
        base.soloBalance());
  }

  private static void verifyBaselineTrunkExposure(
      GameHandler handler,
      GameContext ctx,
      EmbeddedChannel channel,
      ICryptor clientDec,
      Session live,
      int ch1,
      int ch2) {
    FairPlayReportBridge.recordGeometryViolation(ctx.database(), live);
    check(FairPlayReportBridge.isHighRisk(live), "baseline: FairPlay marks highRisk");
    check(P12EventSessionService.hasPendingCaptcha(ch1), "baseline: ch1 pending captcha");
    Packet pushed = readNextServerPacket(channel, ctx.frameCodec(), clientDec);
    check(
        pushed.opcode() == P12EventSessionService.OP_ISSUE_CAPTCHA,
        "baseline: server pushes S2C 0x8A67");

    int unguardedBlocked = 0;
    for (int op : CALIBRATED_SMUGGLE_OPS) {
      handler.onPacket(live, new Packet(op, wrapNativeEnvelope(op, new byte[0])));
      ByteBuf peek = channel.outboundMessages().isEmpty() ? null : channel.readOutbound();
      if (peek == null) {
        unguardedBlocked++;
      } else {
        byte[] raw = new byte[peek.readableBytes()];
        peek.readBytes(raw);
        peek.release();
        clientDec.decodeInPlace(raw, 4, raw.length - 4);
        Packet inner = FrameCodec.unwrapContainer(raw);
        Packet reply =
            inner != null ? inner : ctx.frameCodec().tryDecode(raw, raw.length).frame();
        check(
            reply != null && reply.opcode() == P12BinaryWireCodec.route(op).s2cOpcode(),
            "baseline exposure: unguarded 0x"
                + Integer.toHexString(op)
                + " emits real S2C reply");
      }
    }
    check(
        unguardedBlocked == 0,
        "baseline exposure: unpatched trunk blocks 0/3 real opcodes (0.0%), got="
            + unguardedBlocked);
    check(
        !P12EventSessionService.hasPendingCaptcha(ch2),
        "baseline exposure: ch2 escapes character-keyed pending state");
  }

  private static void verifyGuardSmugglingAndWhitelist(Database db, Session live) {
    L054_CaptchaAccountGateGuard.onCaptchaIssued(live);
    List<Packet> guardedSink = new ArrayList<>();
    int blockedCount = 0;
    for (int op : CALIBRATED_SMUGGLE_OPS) {
      int replies = guardedDispatch(db, live, op, new byte[0], guardedSink);
      check(replies == 0, "guard blocks real opcode 0x" + Integer.toHexString(op));
      blockedCount++;
    }
    check(blockedCount == CALIBRATED_SMUGGLE_OPS.length, "guard achieves 100% (3/3) block rate");

    int[] whitelist = {
      L054_CaptchaAccountGateGuard.OP_ALIVE,
      L054_CaptchaAccountGateGuard.OP_REQUEST_SERVER_TIME,
      L054_CaptchaAccountGateGuard.OP_LOGOFF,
      L054_CaptchaAccountGateGuard.OP_SHUTDOWN,
      L054_CaptchaAccountGateGuard.OP_VALIDATE_CAPTCHA,
      L054_CaptchaAccountGateGuard.OP_ISSUE_CAPTCHA
    };
    for (int op : whitelist) {
      GateDecision decision = L054_CaptchaAccountGateGuard.evaluate(live, op);
      check(decision.allowed(), "whitelist allows 0x" + Integer.toHexString(op));
      check(
          decision.action() == Action.ALLOW_WHITELISTED,
          "whitelist action is ALLOW_WHITELISTED for 0x" + Integer.toHexString(op));
    }
  }

  private static void verifyAccountSwitchAndCleanIsolation(
      Session live, long accId, int ch1, int ch2) {
    live.characterId(ch2);
    check(L054_CaptchaAccountGateGuard.isPending(live), "ch2 inherits account pending state");
    check(L054_CaptchaAccountGateGuard.isPendingAccount(accId), "accountId index marks pending");
    for (int op : CALIBRATED_SMUGGLE_OPS) {
      check(
          L054_CaptchaAccountGateGuard.blockIfPending(live, op),
          "ch2 blocked for 0x" + Integer.toHexString(op));
    }
    live.characterId(ch1);
    live.villageEntry(true);

    Session cleanOther = new Session("clean-other-session", null, Stage.GAME);
    cleanOther.accountId(accId + 999L);
    cleanOther.account("cleanPlayer");
    cleanOther.characterId(ch2 + 100);
    check(!L054_CaptchaAccountGateGuard.isPending(cleanOther), "other account is not pending");
    for (int op : CALIBRATED_SMUGGLE_OPS) {
      check(
          !L054_CaptchaAccountGateGuard.blockIfPending(cleanOther, op),
          "other account allowed for 0x" + Integer.toHexString(op));
    }
  }

  private static void verifyTtlExpiryReissue(
      GameContext ctx,
      EmbeddedChannel channel,
      ICryptor clientDec,
      Session live,
      int ch1,
      AtomicLong fakeNow) {
    AtomicInteger reissueCallbacks = new AtomicInteger();
    L054_CaptchaAccountGateGuard.setReissueCallbackForTest(
        session -> reissueCallbacks.incrementAndGet());
    fakeNow.addAndGet(L054_CaptchaAccountGateGuard.DEFAULT_CHALLENGE_TTL_MS + 1_000L);
    check(
        !P12EventSessionService.hasPendingCaptcha(ch1),
        "baseline exposure: P12SessionCaptchaStore TTL auto-clears pending");

    GateDecision decision =
        L054_CaptchaAccountGateGuard.evaluate(live, OP_SMUGGLE_CASH_EXCHANGE);
    check(
        L054_CaptchaAccountGateGuard.isExpiredReissueRequired(decision),
        "expired high-risk session stays blocked and requests reissue on 0xB13B");
    check(reissueCallbacks.get() == 1, "TTL expiry invokes reissue callback once");
    check(L054_CaptchaAccountGateGuard.reissueCount(live) == 1, "reissueCount increments to 1");

    P12EventSessionService.issueCaptchaChallenge(ctx, live);
    Packet reissued = readNextServerPacket(channel, ctx.frameCodec(), clientDec);
    check(
        reissued.opcode() == P12EventSessionService.OP_ISSUE_CAPTCHA,
        "reissued challenge emits S2C 0x8A67");
  }

  private static String verifyThreeWrongAnswersFairPlay(
      Database db,
      GameHandler handler,
      GameContext ctx,
      EmbeddedChannel channel,
      ICryptor clientDec,
      Session live) {
    AtomicInteger callbackHits = new AtomicInteger();
    L054_CaptchaAccountGateGuard.setFailureCallbackForTest(
        (accountKey, charId, failCount, cooldownUntilMs) -> callbackHits.incrementAndGet());
    long obsBefore = SessionObservations.revision(db);
    byte[] wrongBody =
        wrapNativeEnvelope(
            P12EventSessionService.OP_VALIDATE_CAPTCHA,
            new PacketWriter().bytes(RoleListBuilder.wstr("BAD000")).toByteArray());

    String latestKey = "";
    for (int attempt = 1; attempt <= 3; attempt++) {
      check(
          !L054_CaptchaAccountGateGuard.blockIfPending(
              live, P12EventSessionService.OP_VALIDATE_CAPTCHA),
          "0xABA7 allowed on attempt " + attempt);
      handler.onPacket(live, new Packet(P12EventSessionService.OP_VALIDATE_CAPTCHA, wrongBody));
      Packet valReply = readNextServerPacket(channel, ctx.frameCodec(), clientDec);
      Map<String, Object> fields =
          P12BinaryWireCodec.decodeReply(
              P12BinaryWireCodec.route(P12EventSessionService.OP_VALIDATE_CAPTCHA),
              valReply.body());
      latestKey = String.valueOf(fields.get("NewCaptchaKey"));
      FailureOutcome failOut = L054_CaptchaAccountGateGuard.onCaptchaFailed(db, live);
      if (attempt == 3) {
        check(((Number) fields.get("Result")).intValue() == 2, "3rd wrong enters cooldown Result=2");
        check(failOut.cooldownTriggered(), "guard triggers cooldown on 3rd wrong answer");
        check(failOut.riskReported(), "guard reports FairPlay risk on 3rd wrong answer");
      }
    }
    check(callbackHits.get() == 1, "3rd wrong answer invokes FairPlay failure callback");
    check(
        SessionObservations.revision(db) == obsBefore + 1L,
        "3rd wrong answer increments SessionObservations revision by 1");
    return latestKey;
  }

  private static void verifyNormalPlayerRecovery(
      Database db,
      GameHandler handler,
      GameContext ctx,
      EmbeddedChannel channel,
      ICryptor clientDec,
      Session live,
      AtomicLong fakeNow,
      String latestKey) {
    fakeNow.addAndGet(L054_CaptchaAccountGateGuard.COOLDOWN_MS + 1_000L);
    byte[] rightBody =
        wrapNativeEnvelope(
            P12EventSessionService.OP_VALIDATE_CAPTCHA,
            new PacketWriter().bytes(RoleListBuilder.wstr(latestKey)).toByteArray());
    handler.onPacket(live, new Packet(P12EventSessionService.OP_VALIDATE_CAPTCHA, rightBody));
    Packet okReply = readNextServerPacket(channel, ctx.frameCodec(), clientDec);
    Map<String, Object> okFields =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12EventSessionService.OP_VALIDATE_CAPTCHA), okReply.body());
    check(((Number) okFields.get("Result")).intValue() == 0, "valid captcha passes Result=0");
    L054_CaptchaAccountGateGuard.onCaptchaValidated(live);

    check(!L054_CaptchaAccountGateGuard.isPending(live), "normal player pending cleared");
    check(!FairPlayReportBridge.isHighRisk(live), "normal player highRisk cleared");
    List<Packet> recoveredSink = new ArrayList<>();
    for (int op : CALIBRATED_SMUGGLE_OPS) {
      int replies = guardedDispatch(db, live, op, new byte[0], recoveredSink);
      check(
          replies == 1,
          "normal player receives live reply after solve for 0x" + Integer.toHexString(op));
    }
  }

  private static void runLiveMatrix(Path dir) throws Exception {
    Path dbPath = dir.resolve("l054-matrix.db");
    ServerConfig config = testConfig(dbPath);
    AtomicLong fakeNow = new AtomicLong(1_700_200_000_000L);
    P12EventSessionService.setCaptchaClockForTest(fakeNow::get);
    P12EventSessionService.clearCaptchaStateForTest();
    L054_CaptchaAccountGateGuard.setClockForTest(fakeNow::get);
    L054_CaptchaAccountGateGuard.clearAllForTest();

    try (Database db = new Database(dbPath.toString(), config.soloBalance())) {
      db.applySchema();
      Constructor<GameContext> ctor =
          GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      try (GameContext ctx = ctor.newInstance(config, db)) {
        GameHandler handler = new GameHandler(ctx);
        long accId = ctx.accounts().findOrCreate("l054MatrixAcc", "").id();
        int ch1 = Math.toIntExact(ctx.characters().create(accId, 0, "MatrixChar1", 1).id());
        int ch2 = Math.toIntExact(ctx.characters().create(accId, 1, "MatrixChar2", 1).id());

        ConnectionHandler connHandler = new ConnectionHandler(ctx, Stage.GAME, handler);
        EmbeddedChannel channel = new EmbeddedChannel(connHandler);
        try {
          Packet whoAreYou = readNextServerPacket(channel, ctx.frameCodec(), null);
          check(whoAreYou.opcode() == 37981, "handshake emits WhoAreYou");
          ICryptor clientDec = CryptorFactory.clientUplink(-118295816);

          Session live = ctx.sessions().byStage(Stage.GAME).iterator().next();
          live.account("l054MatrixAcc");
          live.accountId(accId);
          live.characterId(ch1);
          live.villageEntry(true);
          check(ctx.sessions().claimAccountOwnership(live) == null, "live claims ownership");

          verifyBaselineTrunkExposure(handler, ctx, channel, clientDec, live, ch1, ch2);
          verifyGuardSmugglingAndWhitelist(db, live);
          verifyAccountSwitchAndCleanIsolation(live, accId, ch1, ch2);
          verifyTtlExpiryReissue(ctx, channel, clientDec, live, ch1, fakeNow);
          String latestKey =
              verifyThreeWrongAnswersFairPlay(db, handler, ctx, channel, clientDec, live);
          verifyNormalPlayerRecovery(
              db, handler, ctx, channel, clientDec, live, fakeNow, latestKey);
        } finally {
          for (Session s : ctx.sessions().byStage(Stage.GAME)) {
            FairPlayReportBridge.clear(s);
          }
          FairPlayReportBridge.bindCaptchaIssuer(ctx.database(), null);
          P12WaveRouter.shutdownBatchEngine(ctx.database());
          channel.finishAndReleaseAll();
        }
      }
    } finally {
      P12EventSessionService.setCaptchaClockForTest(null);
      P12EventSessionService.clearCaptchaStateForTest();
      L054_CaptchaAccountGateGuard.setClockForTest(null);
      L054_CaptchaAccountGateGuard.clearAllForTest();
    }
  }

  public static void main(String[] args) throws Exception {
    verifyCalibratedOpcodeRegistrations();
    Path dir = Files.createTempDirectory("l054-captcha-matrix-");
    try {
      runLiveMatrix(dir);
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
        "{\"l054CaptchaSmugglingMatrixAssertions\":" + CHECKS.get() + ",\"status\":\"PASS\"}");
  }
}

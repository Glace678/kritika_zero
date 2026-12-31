/* 【模块职责】灰盒实弹靶场与模糊回归测试，复现 L054 基线绕过链并验证 L054_CaptchaGateGuard 100% 阻断与零误杀。
 * 【上游入口与下游输出】构建独立 SQLite + GameContext + GameHandler + Netty EmbeddedChannel，校验业务包走私、切角逃逸、TTL 逃逸与 3 次答错风控。
 * 【线程模型与不变量】所有状态隔离于临时目录与测试时钟；不修改存量主干文件，结束后回收批处理引擎并释放 EmbeddedChannel。
 * 【安全修改指南（供人类与轻量 AI 阅读）】在 L054_CaptchaGateGuard 变更或次日单行接线前后运行本类 main。
 */

package org.jfzr.redteam.fuzz;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.config.ServerConfig;
import org.jfzr.crypto.CryptorFactory;
import org.jfzr.crypto.ICryptor;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.SessionObservations;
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
import org.jfzr.redteam.guards.L054_CaptchaGateGuard;
import org.jfzr.redteam.guards.L054_CaptchaGateGuard.Action;
import org.jfzr.redteam.guards.L054_CaptchaGateGuard.FailureOutcome;
import org.jfzr.redteam.guards.L054_CaptchaGateGuard.GateDecision;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class CaptchaBypassFuzzTest_PR1063 {
  private static final int OP_SMUGGLE_RAID_LIST = 0xA177;
  private static final int OP_SMUGGLE_SEC_KB = 0x841D;
  private static final int OP_SMUGGLE_ECONOMY = 0xD247;
  private static final int OP_SMUGGLE_HUD = P12EventSessionService.OP_UPDATE_CUSTOM_HUD_OFFSET;
  private static final AtomicInteger CHECKS = new AtomicInteger();

  private CaptchaBypassFuzzTest_PR1063() {}

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    CHECKS.incrementAndGet();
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

  private static int guardedDispatch(
      Database db, Session session, int opcode, byte[] body, List<Packet> sink) {
    if (L054_CaptchaGateGuard.blockIfPending(session, opcode)) {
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

  private static void runLiveHarness(Path dir) throws Exception {
    Path dbPath = dir.resolve("l054-fuzz.db");
    ServerConfig config = testConfig(dbPath);
    AtomicLong fakeNow = new AtomicLong(1_700_100_000_000L);
    P12EventSessionService.setCaptchaClockForTest(fakeNow::get);
    P12EventSessionService.clearCaptchaStateForTest();
    L054_CaptchaGateGuard.setClockForTest(fakeNow::get);
    L054_CaptchaGateGuard.clearAllForTest();

    try (Database db = new Database(dbPath.toString(), config.soloBalance())) {
      db.applySchema();
      Constructor<GameContext> ctor =
          GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      try (GameContext ctx = ctor.newInstance(config, db)) {
        GameHandler handler = new GameHandler(ctx);
        long accId = ctx.accounts().findOrCreate("l054FuzzAcc", "").id();
        int ch1 = Math.toIntExact(ctx.characters().create(accId, 0, "FuzzChar1", 1).id());
        int ch2 = Math.toIntExact(ctx.characters().create(accId, 1, "FuzzChar2", 1).id());

        ConnectionHandler connHandler = new ConnectionHandler(ctx, Stage.GAME, handler);
        EmbeddedChannel channel = new EmbeddedChannel(connHandler);
        try {
          Packet whoAreYou = readNextServerPacket(channel, ctx.frameCodec(), null);
          check(whoAreYou.opcode() == 37981, "handshake emits WhoAreYou");
          ICryptor clientDec = CryptorFactory.clientUplink(-118295816);

          Session live = ctx.sessions().byStage(Stage.GAME).iterator().next();
          live.account("l054FuzzAcc");
          live.accountId(accId);
          live.characterId(ch1);
          check(ctx.sessions().claimAccountOwnership(live) == null, "live claims ownership");

          // === Phase 1: Baseline exposure verification on unpatched trunk ===
          FairPlayReportBridge.recordGeometryViolation(ctx.database(), live);
          check(FairPlayReportBridge.isHighRisk(live), "baseline: FairPlay marks highRisk");
          check(P12EventSessionService.hasPendingCaptcha(ch1), "baseline: ch1 pending captcha");
          Packet pushed = readNextServerPacket(channel, ctx.frameCodec(), clientDec);
          check(
              pushed.opcode() == P12EventSessionService.OP_ISSUE_CAPTCHA,
              "baseline: server pushes S2C 0x8A67");
          String pushedKey =
              String.valueOf(
                  P12BinaryWireCodec.decodeS2c(
                          P12EventSessionService.OP_ISSUE_CAPTCHA, pushed.body())
                      .get("Key"));
          check(!pushedKey.isEmpty(), "baseline: pushed captcha key non-empty");

          // Baseline smuggle proof: unguarded GameHandler still processes business packet 0x841D.
          handler.onPacket(
              live,
              new Packet(
                  OP_SMUGGLE_SEC_KB, wrapNativeEnvelope(OP_SMUGGLE_SEC_KB, new byte[0])));
          Packet smuggledSecKb = readNextServerPacket(channel, ctx.frameCodec(), clientDec);
          check(smuggledSecKb != null, "baseline exposure: unguarded 0x841D smuggled reply");

          // Baseline character-switch escape proof: ch2 hasPendingCaptcha == false.
          check(
              !P12EventSessionService.hasPendingCaptcha(ch2),
              "baseline exposure: ch2 escapes character-keyed pending state");

          // === Phase 2: Capsule-protected 100% business packet smuggling block ===
          L054_CaptchaGateGuard.onCaptchaIssued(live);
          List<Packet> guardedSink = new ArrayList<>();
          int raidReplies =
              guardedDispatch(db, live, OP_SMUGGLE_RAID_LIST, new byte[0], guardedSink);
          int secKbReplies =
              guardedDispatch(db, live, OP_SMUGGLE_SEC_KB, new byte[0], guardedSink);
          int econReplies =
              guardedDispatch(db, live, OP_SMUGGLE_ECONOMY, new byte[0], guardedSink);
          int hudReplies =
              guardedDispatch(
                  db, live, OP_SMUGGLE_HUD, new byte[] {1, 2, 3, 4}, guardedSink);
          check(raidReplies == 0, "capsule blocks 0xA177 (RaidList) smuggling");
          check(secKbReplies == 0, "capsule blocks 0x841D (SecurityKeyboard) smuggling");
          check(econReplies == 0, "capsule blocks 0xD247 (Economy) smuggling");
          check(hudReplies == 0, "capsule blocks 0xDEDD (HUD) smuggling");

          // Fuzz 256 random non-whitelisted 16-bit opcodes: 100% must be blocked.
          Random rng = new Random(0x1054L);
          int fuzzedBlocked = 0;
          for (int i = 0; i < 256; i++) {
            int candidate = rng.nextInt(0x10000);
            if (L054_CaptchaGateGuard.isWhitelistedWhilePending(candidate)) {
              continue;
            }
            check(
                L054_CaptchaGateGuard.blockIfPending(live, candidate),
                "fuzz opcode must be blocked: 0x" + Integer.toHexString(candidate));
            fuzzedBlocked++;
          }
          check(fuzzedBlocked >= 250, "fuzz sweep verified >=250 distinct non-whitelist opcodes");

          // Whitelist continuity: Alive, RequestServerTime, LogOff, ShutDown, ValidateCaptcha.
          check(
              !L054_CaptchaGateGuard.blockIfPending(live, L054_CaptchaGateGuard.OP_ALIVE),
              "whitelist allows 0x0A45 Alive");
          check(
              !L054_CaptchaGateGuard.blockIfPending(
                  live, L054_CaptchaGateGuard.OP_REQUEST_SERVER_TIME),
              "whitelist allows 0xAA5B RequestServerTime");
          check(
              !L054_CaptchaGateGuard.blockIfPending(live, L054_CaptchaGateGuard.OP_LOGOFF),
              "whitelist allows 0x7B9C LogOff");
          check(
              !L054_CaptchaGateGuard.blockIfPending(live, L054_CaptchaGateGuard.OP_SHUTDOWN),
              "whitelist allows 0xE349 ShutDown");

          // === Phase 3: Same-account character-switch escape blocked ===
          live.characterId(ch2);
          check(L054_CaptchaGateGuard.isPending(live), "capsule keeps ch2 pending on same account");
          check(
              L054_CaptchaGateGuard.blockIfPending(live, OP_SMUGGLE_RAID_LIST),
              "ch2 blocked for 0xA177");
          check(
              L054_CaptchaGateGuard.blockIfPending(live, OP_SMUGGLE_SEC_KB),
              "ch2 blocked for 0x841D");
          check(
              L054_CaptchaGateGuard.blockIfPending(live, OP_SMUGGLE_ECONOMY),
              "ch2 blocked for 0xD247");
          live.characterId(ch1);

          // === Phase 4: 5-minute TTL escape blocked ===
          fakeNow.addAndGet(L054_CaptchaGateGuard.DEFAULT_CHALLENGE_TTL_MS + 1_000L);
          check(
              !P12EventSessionService.hasPendingCaptcha(ch1),
              "baseline exposure: P12SessionCaptchaStore TTL auto-clears pending");
          GateDecision ttlDecision = L054_CaptchaGateGuard.evaluate(live, OP_SMUGGLE_ECONOMY);
          check(!ttlDecision.allowed(), "capsule blocks 0xD247 after 5m TTL");
          check(
              ttlDecision.action() == Action.BLOCK_EXPIRED_REISSUE_REQUIRED,
              "capsule marks expired high-risk session as BLOCK_EXPIRED_REISSUE_REQUIRED");
          check(ttlDecision.reissueChallenge(), "capsule requests challenge reissue on TTL expiry");

          // Re-issue challenge in P12 store for Phase 5 & 6.
          P12EventSessionService.issueCaptchaChallenge(ctx, live);
          Packet reissued = readNextServerPacket(channel, ctx.frameCodec(), clientDec);
          check(
              reissued.opcode() == P12EventSessionService.OP_ISSUE_CAPTCHA,
              "reissued challenge emits S2C 0x8A67");

          // === Phase 5: 3 consecutive wrong answers trigger cooldown + FairPlay observation ===
          long obsBefore = SessionObservations.revision(db);
          byte[] wrongBody =
              wrapNativeEnvelope(
                  P12EventSessionService.OP_VALIDATE_CAPTCHA,
                  new PacketWriter().bytes(RoleListBuilder.wstr("BAD000")).toByteArray());
          String latestKey = "";
          for (int attempt = 1; attempt <= 3; attempt++) {
            check(
                !L054_CaptchaGateGuard.blockIfPending(
                    live, P12EventSessionService.OP_VALIDATE_CAPTCHA),
                "0xABA7 allowed on attempt " + attempt);
            handler.onPacket(
                live, new Packet(P12EventSessionService.OP_VALIDATE_CAPTCHA, wrongBody));
            Packet valReply = readNextServerPacket(channel, ctx.frameCodec(), clientDec);
            Map<String, Object> fields =
                P12BinaryWireCodec.decodeReply(
                    P12BinaryWireCodec.route(P12EventSessionService.OP_VALIDATE_CAPTCHA),
                    valReply.body());
            latestKey = String.valueOf(fields.get("NewCaptchaKey"));
            if (attempt == 3) {
              check(
                  ((Number) fields.get("Result")).intValue() == 2,
                  "3rd wrong 0xABA7 enters cooldown Result=2");
              check(
                  SessionObservations.revision(db) == obsBefore,
                  "baseline exposure: P12SessionCaptchaStore 3 fails do not report FairPlay");
            }
            FailureOutcome failOut = L054_CaptchaGateGuard.onCaptchaFailed(db, live);
            if (attempt == 3) {
              check(failOut.cooldownTriggered(), "capsule triggers cooldown on 3rd failure");
              check(failOut.riskReported(), "capsule reports FairPlay risk on 3rd failure");
            }
          }
          long obsAfter = SessionObservations.revision(db);
          check(
              obsAfter == obsBefore + 1L,
              "capsule increments FairPlay SessionObservations on 3rd failure");

          // === Phase 6: Normal player single-shot solve -> immediate full recovery ===
          fakeNow.addAndGet(L054_CaptchaGateGuard.COOLDOWN_MS + 1_000L);
          byte[] rightBody =
              wrapNativeEnvelope(
                  P12EventSessionService.OP_VALIDATE_CAPTCHA,
                  new PacketWriter().bytes(RoleListBuilder.wstr(latestKey)).toByteArray());
          handler.onPacket(
              live, new Packet(P12EventSessionService.OP_VALIDATE_CAPTCHA, rightBody));
          Packet okReply = readNextServerPacket(channel, ctx.frameCodec(), clientDec);
          Map<String, Object> okFields =
              P12BinaryWireCodec.decodeReply(
                  P12BinaryWireCodec.route(P12EventSessionService.OP_VALIDATE_CAPTCHA),
                  okReply.body());
          check(((Number) okFields.get("Result")).intValue() == 0, "valid captcha passes Result=0");
          L054_CaptchaGateGuard.onCaptchaValidated(live);

          check(!L054_CaptchaGateGuard.isPending(live), "normal player pending cleared");
          check(!FairPlayReportBridge.isHighRisk(live), "normal player highRisk cleared");
          check(
              !L054_CaptchaGateGuard.blockIfPending(live, OP_SMUGGLE_RAID_LIST),
              "normal player 0xA177 restored");
          check(
              !L054_CaptchaGateGuard.blockIfPending(live, OP_SMUGGLE_SEC_KB),
              "normal player 0x841D restored");
          check(
              !L054_CaptchaGateGuard.blockIfPending(live, OP_SMUGGLE_ECONOMY),
              "normal player 0xD247 restored");
          int recoveredSecKb =
              guardedDispatch(db, live, OP_SMUGGLE_SEC_KB, new byte[0], guardedSink);
          check(recoveredSecKb == 1, "normal player 0x841D emits live reply after solve");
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
      L054_CaptchaGateGuard.setClockForTest(null);
      L054_CaptchaGateGuard.clearAllForTest();
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l054-captcha-fuzz-");
    try {
      runLiveHarness(dir);
    } finally {
      try (var walk = Files.walk(dir)) {
        walk.sorted(java.util.Comparator.reverseOrder())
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
        "{\"l054CaptchaBypassFuzzAssertions\":" + CHECKS.get() + ",\"status\":\"PASS\"}");
  }
}

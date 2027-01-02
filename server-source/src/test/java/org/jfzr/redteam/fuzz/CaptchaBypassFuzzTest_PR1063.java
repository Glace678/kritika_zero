/* 【模块职责】灰盒实弹靶场与模糊回归测试，验证 L054_CaptchaGateGuard 接线至 GameHandler/P12WaveRouter/P12EventSessionService 后的全链路防绕过与零误杀。
 * 【上游入口与下游输出】构建独立 SQLite + GameContext + GameHandler + Netty EmbeddedChannel，校验业务包走私、切角逃逸、TTL 过期续锁重发、3 次答错风控与登出清理。
 * 【线程模型与不变量】所有状态隔离于临时目录与测试时钟；结束后回收批处理引擎并释放 EmbeddedChannel。
 * 【安全修改指南（供人类与轻量 AI 阅读）】在 L054_CaptchaGateGuard、GameHandler 或 P12EventSessionService 变更后运行本类 main。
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

          // === Phase 1: FairPlay risk trigger auto-registers L054 account-level pending state ===
          FairPlayReportBridge.recordGeometryViolation(ctx.database(), live);
          check(FairPlayReportBridge.isHighRisk(live), "wired: FairPlay marks highRisk");
          check(P12EventSessionService.hasPendingCaptcha(ch1), "wired: ch1 pending captcha");
          check(L054_CaptchaGateGuard.isPending(live), "wired: L054 guard pending auto-registered");
          check(
              L054_CaptchaGateGuard.isPendingAccount(accId),
              "wired: L054 guard tracks accountId pending state");
          Packet pushed = readNextServerPacket(channel, ctx.frameCodec(), clientDec);
          check(
              pushed.opcode() == P12EventSessionService.OP_ISSUE_CAPTCHA,
              "wired: server pushes S2C 0x8A67");
          String pushedKey =
              String.valueOf(
                  P12BinaryWireCodec.decodeS2c(
                          P12EventSessionService.OP_ISSUE_CAPTCHA, pushed.body())
                      .get("Key"));
          check(!pushedKey.isEmpty(), "wired: pushed captcha key non-empty");

          // === Phase 2: Live GameHandler & P12WaveRouter.tryHandle block business smuggling ===
          handler.onPacket(
              live,
              new Packet(
                  OP_SMUGGLE_SEC_KB, wrapNativeEnvelope(OP_SMUGGLE_SEC_KB, new byte[0])));
          check(
              channel.readOutbound() == null,
              "wired GameHandler blocks 0x841D (SecurityKeyboard) smuggling");

          handler.onPacket(
              live,
              new Packet(
                  OP_SMUGGLE_RAID_LIST, wrapNativeEnvelope(OP_SMUGGLE_RAID_LIST, new byte[0])));
          check(
              channel.readOutbound() == null,
              "wired GameHandler blocks 0xA177 (RaidList) smuggling");

          handler.onPacket(
              live,
              new Packet(
                  OP_SMUGGLE_HUD,
                  wrapNativeEnvelope(OP_SMUGGLE_HUD, new byte[] {1, 2, 3, 4})));
          check(
              channel.readOutbound() == null,
              "wired GameHandler blocks 0xDEDD (HUD) smuggling");

          boolean waveBlocked =
              P12WaveRouter.tryHandle(
                  ctx,
                  live,
                  new Packet(
                      OP_SMUGGLE_SEC_KB, wrapNativeEnvelope(OP_SMUGGLE_SEC_KB, new byte[0])));
          check(waveBlocked, "wired P12WaveRouter.tryHandle intercepts 0x841D while pending");
          check(
              channel.readOutbound() == null,
              "wired P12WaveRouter.tryHandle emits no reply when blocking 0x841D");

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
          handler.onPacket(
              live,
              new Packet(
                  L054_CaptchaGateGuard.OP_REQUEST_SERVER_TIME, new byte[0]));
          Packet clockReply = readNextServerPacket(channel, ctx.frameCodec(), clientDec);
          check(clockReply != null, "live GameHandler allows whitelisted 0xAA5B RequestServerTime");

          // === Phase 3: Same-account character-switch escape blocked live ===
          live.characterId(ch2);
          check(L054_CaptchaGateGuard.isPending(live), "wired: ch2 inherits account pending state");
          handler.onPacket(
              live,
              new Packet(
                  OP_SMUGGLE_SEC_KB, wrapNativeEnvelope(OP_SMUGGLE_SEC_KB, new byte[0])));
          check(
              channel.readOutbound() == null,
              "wired GameHandler blocks ch2 0x841D after character switch");
          check(
              P12WaveRouter.tryHandle(
                  ctx,
                  live,
                  new Packet(
                      OP_SMUGGLE_SEC_KB, wrapNativeEnvelope(OP_SMUGGLE_SEC_KB, new byte[0]))),
              "wired P12WaveRouter.tryHandle intercepts ch2 0x841D");
          check(
              channel.readOutbound() == null,
              "wired P12WaveRouter.tryHandle emits no reply for ch2 0x841D");
          check(
              L054_CaptchaGateGuard.blockIfPending(live, OP_SMUGGLE_RAID_LIST),
              "ch2 blocked for 0xA177");
          check(
              L054_CaptchaGateGuard.blockIfPending(live, OP_SMUGGLE_ECONOMY),
              "ch2 blocked for 0xD247");
          live.characterId(ch1);

          // === Phase 4: 5-minute TTL expiry blocked live & auto-reissues S2C 0x8A67 ===
          fakeNow.addAndGet(L054_CaptchaGateGuard.DEFAULT_CHALLENGE_TTL_MS + 1_000L);
          check(
              !P12EventSessionService.hasPendingCaptcha(ch1),
              "P12 local challenge expired after 5m TTL");
          handler.onPacket(
              live,
              new Packet(
                  OP_SMUGGLE_SEC_KB, wrapNativeEnvelope(OP_SMUGGLE_SEC_KB, new byte[0])));
          Packet reissued = readNextServerPacket(channel, ctx.frameCodec(), clientDec);
          check(
              reissued.opcode() == P12EventSessionService.OP_ISSUE_CAPTCHA,
              "wired GameHandler blocks expired 0x841D and auto-reissues S2C 0x8A67");
          check(
              channel.readOutbound() == null,
              "wired GameHandler emits only 0x8A67 reissue, no 0x841D reply");
          check(
              L054_CaptchaGateGuard.reissueCount(live) == 1,
              "L054 reissueCount incremented to 1 on live TTL expiry");
          check(
              P12EventSessionService.hasPendingCaptcha(ch1),
              "auto-reissue restores P12 local pending challenge");

          // === Phase 5: 3 consecutive wrong 0xABA7 answers auto-trigger cooldown + FairPlay ===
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
            check(
                L054_CaptchaGateGuard.failCount(live) == attempt,
                "wired 0xABA7 failure increments L054 failCount to " + attempt);
            if (attempt < 3) {
              check(
                  SessionObservations.revision(db) == obsBefore,
                  "FairPlay observation not reported before 3rd failure");
            } else {
              check(
                  ((Number) fields.get("Result")).intValue() == 2,
                  "3rd wrong 0xABA7 enters cooldown Result=2");
            }
          }
          long obsAfter = SessionObservations.revision(db);
          check(
              obsAfter == obsBefore + 1L,
              "wired 3rd failure auto-increments FairPlay SessionObservations");
          GateDecision cooldownDecision =
              L054_CaptchaGateGuard.evaluate(live, OP_SMUGGLE_HUD);
          check(
              !cooldownDecision.allowed()
                  && cooldownDecision.action() == Action.BLOCK_COOLDOWN_ACTIVE,
              "3rd failure activates L054 cooldown gate");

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

          check(!L054_CaptchaGateGuard.isPending(live), "wired 0xABA7 pass auto-clears pending");
          check(
              !L054_CaptchaGateGuard.isPendingAccount(accId),
              "wired 0xABA7 pass auto-clears account pending");
          check(!FairPlayReportBridge.isHighRisk(live), "normal player highRisk cleared");
          handler.onPacket(
              live,
              new Packet(
                  OP_SMUGGLE_SEC_KB, wrapNativeEnvelope(OP_SMUGGLE_SEC_KB, new byte[0])));
          Packet recoveredLiveReply = readNextServerPacket(channel, ctx.frameCodec(), clientDec);
          check(
              recoveredLiveReply != null,
              "live GameHandler restores 0x841D business reply immediately after solve");

          // === Phase 7: 0x7B9C LogOff clears local cache but preserves account high-risk lock ===
          FairPlayReportBridge.recordGeometryViolation(ctx.database(), live);
          Packet secondCaptcha = readNextServerPacket(channel, ctx.frameCodec(), clientDec);
          check(
              secondCaptcha.opcode() == P12EventSessionService.OP_ISSUE_CAPTCHA,
              "second FairPlay trigger emits S2C 0x8A67");
          check(P12EventSessionService.hasPendingCaptcha(ch1), "local captcha cache present");
          check(L054_CaptchaGateGuard.isPendingAccount(accId), "account lock present before LogOff");

          handler.onPacket(live, new Packet(L054_CaptchaGateGuard.OP_LOGOFF, new byte[0]));
          channel.runPendingTasks();
          Packet logoffReply = readNextServerPacket(channel, ctx.frameCodec(), clientDec);
          check(logoffReply.opcode() == 0xD925, "whitelisted 0x7B9C LogOff emits S2C 0xD925");
          check(
              !P12EventSessionService.hasPendingCaptcha(ch1),
              "0x7B9C LogOff & disconnect clear local character captcha cache");
          check(
              L054_CaptchaGateGuard.isPendingAccount(accId),
              "0x7B9C LogOff & disconnect preserve account-level high-risk pending state");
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

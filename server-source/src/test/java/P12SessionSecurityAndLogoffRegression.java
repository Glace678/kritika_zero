/* 【模块职责】定向回归验证 0x841D 安全键盘无损 24 位种子、0x8A67/0xABA7 验证码挑战与风控闭环、0x67B6 死桩清理及 0x7B9C 网关确定性登出断连。
 * 【上游入口与下游输出】使用独立临时 SQLite 库与 Netty EmbeddedChannel + ConnectionHandler + GameHandler 验证全链路行为。
 * 【线程模型与不变量】测试绝不触碰真实存档库；通过可注入时钟确定性验证冷却与过期，结束后回收批处理引擎并清理临时目录。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改会话安全、验证码状态机或网关登出编排后运行本类 main。
 */

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.config.ServerConfig;
import org.jfzr.crypto.CryptorFactory;
import org.jfzr.crypto.ICryptor;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.feature.P12EventSessionService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.handler.GameHandler;
import org.jfzr.handler.GatewayHandler;
import org.jfzr.net.ConnectionHandler;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class P12SessionSecurityAndLogoffRegression {
  private static final int OP_LOGOFF = 0x7B9C;
  private static final int F_LOGOFF = 0xD925;
  private static final int OP_REFRESH_LICENSE = 0x67B6;
  private static final AtomicInteger CHECKS = new AtomicInteger();

  private P12SessionSecurityAndLogoffRegression() {}

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    CHECKS.incrementAndGet();
  }

  private static String queryString(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "query returned no rows: " + sql);
      return rs.getString(1);
    }
  }

  private static Session makeSession(int charId, String account) {
    Session session = new Session("p12-sec-test-" + charId, null, Stage.GAME);
    session.characterId(charId);
    session.account(account);
    session.accountId(charId + 1000L);
    session.playerSerial(charId + 5000);
    return session;
  }

  private static Map<String, Object> dispatchAndDecode(
      Database db, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add);
    check(handled, "route must be handled for 0x" + Integer.toHexString(opcode));
    check(sink.size() == 1, "expected 1 reply for 0x" + Integer.toHexString(opcode));
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), sink.get(0).body());
  }

  private static void testSecurityKeyboardLosslessSeed(Database db) {
    P12EventSessionService.clearSecurityKeyboardStateForTest();
    try {
      Session actor = makeSession(401, "SecKbHero");
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      Set<Integer> distinctSeeds = new HashSet<>();
      for (int i = 0; i < 32; i++) {
        Map<String, Object> reply =
            dispatchAndDecode(db, actor, P12EventSessionService.OP_CREATE_SECURITY_KB, new byte[0]);
        check(((Number) reply.get("Result")).intValue() == 0, "0x841D Result=0");
        float wireSeed = ((Number) reply.get("Seed")).floatValue();
        int intSeed = (int) wireSeed;
        check((float) intSeed == wireSeed, "0x841D f32 seed must be lossless integer");
        check(intSeed >= 1 && intSeed <= 0x00FFFFFF, "0x841D seed must be within 24-bit positive range");
        check(
            P12EventSessionService.activeSecurityKeyboardSeed(actor) == intSeed,
            "0x841D wire seed must match active in-memory session seed");
        P12WaveRouter.flushBatchEngine(db);
        check(
            dao.getPreference(401, "sec_kb_seed", "").isEmpty(),
            "0x841D must not persist write-only sec_kb_seed in role preferences");
        distinctSeeds.add(intSeed);
      }
      check(distinctSeeds.size() >= 24, "0x841D SecureRandom seeds must have high entropy");

      Session unbound = new Session("p12-sec-unbound", null, Stage.GAME);
      Map<String, Object> failReply =
          dispatchAndDecode(db, unbound, P12EventSessionService.OP_CREATE_SECURITY_KB, new byte[0]);
      check(((Number) failReply.get("Result")).intValue() != 0, "0x841D fails closed on unbound session");
      check(((Number) failReply.get("Seed")).floatValue() == 0.0f, "0x841D unbound Seed=0");
      check(
          P12EventSessionService.activeSecurityKeyboardSeed(unbound) == 0,
          "0x841D unbound session stores no seed");
    } finally {
      P12EventSessionService.clearSecurityKeyboardStateForTest();
    }
  }

  private static void testPreCharacterSecurityKeyboardLifecycle(Database db) {
    AtomicLong fakeNow = new AtomicLong(1_700_000_000_000L);
    P12EventSessionService.setSecurityKeyboardClockForTest(fakeNow::get);
    P12EventSessionService.clearSecurityKeyboardStateForTest();
    try {
      Session preChar = new Session("p12-prechar-kb", null, Stage.GAME);
      preChar.characterId(0);
      preChar.accountId(4100L);
      preChar.account("PreCharKbUser");
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));

      // Create second password pre-character without prior 0x841D (backward compatibility).
      Map<String, Object> created =
          dispatchAndDecode(
              db, preChar, P12EventSessionService.OP_CREATE_SECOND_PWD, RoleListBuilder.wstr("135790"));
      check(((Number) created.get("Result")).intValue() == 0, "pre-char 0x22E7 create succeeds");

      // Issue 0x841D pre-character (characterId == 0, accountId > 0).
      Map<String, Object> kbReply1 =
          dispatchAndDecode(db, preChar, P12EventSessionService.OP_CREATE_SECURITY_KB, new byte[0]);
      check(((Number) kbReply1.get("Result")).intValue() == 0, "pre-char 0x841D Result=0");
      int seed1 = ((Number) kbReply1.get("Seed")).intValue();
      check(seed1 >= 1 && seed1 <= 0x00FFFFFF, "pre-char 0x841D seed in [1, 0x00FFFFFF]");
      check(
          P12EventSessionService.activeSecurityKeyboardSeed(preChar) == seed1,
          "pre-char 0x841D seed tracked in memory");
      P12WaveRouter.flushBatchEngine(db);
      check(
          dao.getPreference(0, "sec_kb_seed", "").isEmpty(),
          "pre-char 0x841D must not write sec_kb_seed preference");

      // Submitting 0x9E2C consumes the issued seed and authenticates the session.
      Map<String, Object> authOk =
          dispatchAndDecode(
              db, preChar, P12EventSessionService.OP_AUTH_SECOND_PWD, RoleListBuilder.wstr("135790"));
      check(((Number) authOk.get("Result")).intValue() == 0, "pre-char 0x9E2C with valid seed succeeds");
      check(preChar.secondPasswordAuthenticated(), "pre-char 0x9E2C sets secondPasswordAuthenticated=true");
      check(
          P12EventSessionService.activeSecurityKeyboardSeed(preChar) == 0,
          "pre-char 0x9E2C consumes active security keyboard seed");

      // Expired seed must be rejected and cleared without authenticating the session.
      preChar.secondPasswordAuthenticated(false);
      Map<String, Object> kbReply2 =
          dispatchAndDecode(db, preChar, P12EventSessionService.OP_CREATE_SECURITY_KB, new byte[0]);
      check(((Number) kbReply2.get("Result")).intValue() == 0, "second pre-char 0x841D succeeds");
      check(
          P12EventSessionService.activeSecurityKeyboardSeed(preChar) > 0,
          "second pre-char 0x841D seed active before expiry");
      fakeNow.addAndGet(6L * 60L * 1000L);
      Map<String, Object> authExpired =
          dispatchAndDecode(
              db, preChar, P12EventSessionService.OP_AUTH_SECOND_PWD, RoleListBuilder.wstr("135790"));
      check(((Number) authExpired.get("Result")).intValue() != 0, "expired seed rejects 0x9E2C");
      check(!preChar.secondPasswordAuthenticated(), "expired seed must not authenticate session");
      check(
          P12EventSessionService.activeSecurityKeyboardSeed(preChar) == 0,
          "expired seed is cleared after rejection");

      // Re-issuing 0x841D after expiry allows 0x9E2C to succeed again.
      Map<String, Object> kbReply3 =
          dispatchAndDecode(db, preChar, P12EventSessionService.OP_CREATE_SECURITY_KB, new byte[0]);
      check(((Number) kbReply3.get("Result")).intValue() == 0, "re-issued 0x841D succeeds");
      Map<String, Object> authReissued =
          dispatchAndDecode(
              db, preChar, P12EventSessionService.OP_AUTH_SECOND_PWD, RoleListBuilder.wstr("135790"));
      check(((Number) authReissued.get("Result")).intValue() == 0, "0x9E2C succeeds with fresh seed");
      check(preChar.secondPasswordAuthenticated(), "fresh seed authenticates session");

      // Live EmbeddedChannel pre-character 0x841D requires valid NativeRequestEnvelope.
      EmbeddedChannel liveChannel = new EmbeddedChannel();
      try {
        Session livePreChar = new Session("p12-prechar-live-kb", liveChannel, Stage.GAME);
        livePreChar.characterId(0);
        livePreChar.accountId(4101L);
        livePreChar.account("PreCharLiveKb");

        Map<String, Object> noEnv =
            dispatchAndDecode(
                db, livePreChar, P12EventSessionService.OP_CREATE_SECURITY_KB, new byte[0]);
        check(((Number) noEnv.get("Result")).intValue() != 0, "live 0x841D without envelope rejected");
        check(
            P12EventSessionService.activeSecurityKeyboardSeed(livePreChar) == 0,
            "rejected live 0x841D stores no seed");

        byte[] validEnv = wrapNativeEnvelope(P12EventSessionService.OP_CREATE_SECURITY_KB, new byte[0]);
        byte[] badCrc = java.util.Arrays.copyOf(validEnv, validEnv.length);
        badCrc[badCrc.length - 1] ^= 0x01;
        Map<String, Object> badEnv =
            dispatchAndDecode(db, livePreChar, P12EventSessionService.OP_CREATE_SECURITY_KB, badCrc);
        check(((Number) badEnv.get("Result")).intValue() != 0, "live 0x841D tampered CRC rejected");

        Map<String, Object> okEnv =
            dispatchAndDecode(db, livePreChar, P12EventSessionService.OP_CREATE_SECURITY_KB, validEnv);
        check(((Number) okEnv.get("Result")).intValue() == 0, "live 0x841D valid envelope accepted");
        int liveSeed = ((Number) okEnv.get("Seed")).intValue();
        check(liveSeed >= 1 && liveSeed <= 0x00FFFFFF, "live 0x841D seed in 24-bit range");
        check(
            P12EventSessionService.activeSecurityKeyboardSeed(livePreChar) == liveSeed,
            "live 0x841D stores active seed");
      } finally {
        liveChannel.finishAndReleaseAll();
      }
    } finally {
      P12EventSessionService.setSecurityKeyboardClockForTest(null);
      P12EventSessionService.clearSecurityKeyboardStateForTest();
    }
  }

  private static void testCaptchaStatefulLifecycle(Database db) {
    AtomicLong fakeNow = new AtomicLong(1_700_000_000_000L);
    P12EventSessionService.setCaptchaClockForTest(fakeNow::get);
    P12EventSessionService.clearCaptchaStateForTest();
    try {
      Session actor = makeSession(402, "CaptchaHero");
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));

      // 1. Fail-closed when no challenge was issued.
      Map<String, Object> noChallenge =
          dispatchAndDecode(db, actor, P12EventSessionService.OP_VALIDATE_CAPTCHA, new byte[0]);
      check(((Number) noChallenge.get("Result")).intValue() != 0, "0xABA7 fails closed without challenge");
      check(((Number) noChallenge.get("FailCount")).intValue() == 0, "no challenge FailCount=0");
      check(((Number) noChallenge.get("RemainSeconds")).intValue() == 0, "no challenge RemainSeconds=0");
      P12WaveRouter.flushBatchEngine(db);
      check(
          !"true".equals(dao.getPreference(402, "captcha_validated", "")),
          "no challenge must not mark captcha_validated=true");

      // 2. Issue challenge -> decode S2C 0x8A67.
      Packet issued = P12EventSessionService.issueCaptchaChallenge(dao, 402);
      check(issued.opcode() == P12EventSessionService.OP_ISSUE_CAPTCHA, "issued packet opcode is 0x8A67");
      Map<String, Object> issuedFields =
          P12BinaryWireCodec.decodeS2c(P12EventSessionService.OP_ISSUE_CAPTCHA, issued.body());
      String key0 = String.valueOf(issuedFields.get("Key"));
      check(key0.length() >= 4, "0x8A67 Key must be non-empty");
      check(P12EventSessionService.hasPendingCaptcha(402), "captcha challenge pending after issue");

      // 3. Wrong attempts increment FailCount, rotate key, and trigger cooldown on 3rd failure.
      byte[] wrongBody = new PacketWriter().bytes(RoleListBuilder.wstr("WRONG1")).toByteArray();
      Map<String, Object> fail1 =
          dispatchAndDecode(db, actor, P12EventSessionService.OP_VALIDATE_CAPTCHA, wrongBody);
      check(((Number) fail1.get("Result")).intValue() == 1, "1st wrong attempt Result=1");
      check(((Number) fail1.get("FailCount")).intValue() == 1, "1st wrong attempt FailCount=1");
      check(((Number) fail1.get("RemainSeconds")).intValue() == 0, "1st wrong attempt RemainSeconds=0");
      String key1 = String.valueOf(fail1.get("NewCaptchaKey"));
      check(!key1.isEmpty() && !key1.equals(key0), "1st wrong attempt rotates NewCaptchaKey");

      Map<String, Object> fail2 =
          dispatchAndDecode(db, actor, P12EventSessionService.OP_VALIDATE_CAPTCHA, new byte[0]);
      check(((Number) fail2.get("Result")).intValue() == 1, "2nd wrong/empty attempt Result=1");
      check(((Number) fail2.get("FailCount")).intValue() == 2, "2nd wrong attempt FailCount=2");
      String key2 = String.valueOf(fail2.get("NewCaptchaKey"));
      check(!key2.isEmpty() && !key2.equals(key1), "2nd wrong attempt rotates NewCaptchaKey");

      Map<String, Object> fail3 =
          dispatchAndDecode(db, actor, P12EventSessionService.OP_VALIDATE_CAPTCHA, wrongBody);
      check(((Number) fail3.get("Result")).intValue() == 2, "3rd wrong attempt enters cooldown Result=2");
      check(((Number) fail3.get("FailCount")).intValue() == 3, "3rd wrong attempt FailCount=3");
      check(((Number) fail3.get("RemainSeconds")).intValue() == 30, "3rd wrong attempt RemainSeconds=30");
      String key3 = String.valueOf(fail3.get("NewCaptchaKey"));
      check(!key3.isEmpty() && !key3.equals(key2), "3rd wrong attempt rotates NewCaptchaKey");

      // 4. During cooldown, even correct rotated key must be rejected.
      fakeNow.addAndGet(5_000L);
      byte[] key3Body = new PacketWriter().bytes(RoleListBuilder.wstr(key3)).toByteArray();
      Map<String, Object> duringCooldown =
          dispatchAndDecode(db, actor, P12EventSessionService.OP_VALIDATE_CAPTCHA, key3Body);
      check(((Number) duringCooldown.get("Result")).intValue() == 2, "cooldown rejects even correct key");
      check(((Number) duringCooldown.get("RemainSeconds")).intValue() >= 24, "cooldown RemainSeconds > 0");

      // 5. After cooldown expires, submitting rotated key succeeds.
      fakeNow.addAndGet(26_000L);
      Map<String, Object> passReply =
          dispatchAndDecode(db, actor, P12EventSessionService.OP_VALIDATE_CAPTCHA, key3Body);
      check(((Number) passReply.get("Result")).intValue() == 0, "valid rotated key passes Result=0");
      check(((Number) passReply.get("FailCount")).intValue() == 0, "pass resets FailCount=0");
      check(((Number) passReply.get("RemainSeconds")).intValue() == 0, "pass resets RemainSeconds=0");
      check("".equals(passReply.get("NewCaptchaKey")), "pass returns empty NewCaptchaKey");
      check(!P12EventSessionService.hasPendingCaptcha(402), "pass clears pending captcha");
      P12WaveRouter.flushBatchEngine(db);
      check("true".equals(dao.getPreference(402, "captcha_validated", "")), "pass persists captcha_validated=true");

      // 6. Replay of same key after pass fails closed.
      Map<String, Object> replay =
          dispatchAndDecode(db, actor, P12EventSessionService.OP_VALIDATE_CAPTCHA, key3Body);
      check(((Number) replay.get("Result")).intValue() != 0, "replaying consumed captcha fails closed");

      // 7. Per-character clearCaptchaState releases target character without affecting others.
      Packet reissued402 = P12EventSessionService.issueCaptchaChallenge(dao, 402);
      String reissuedKey402 =
          String.valueOf(
              P12BinaryWireCodec.decodeS2c(
                      P12EventSessionService.OP_ISSUE_CAPTCHA, reissued402.body())
                  .get("Key"));
      P12EventSessionService.issueCaptchaChallenge(dao, 404);
      check(P12EventSessionService.hasPendingCaptcha(402), "char 402 has pending captcha before clear");
      check(P12EventSessionService.hasPendingCaptcha(404), "char 404 has pending captcha before clear");
      P12EventSessionService.clearCaptchaState(0);
      P12EventSessionService.clearCaptchaState(-1);
      check(P12EventSessionService.hasPendingCaptcha(402), "clearCaptchaState(<=0) is no-op for 402");
      check(P12EventSessionService.hasPendingCaptcha(404), "clearCaptchaState(<=0) is no-op for 404");
      P12EventSessionService.clearCaptchaState(402);
      check(!P12EventSessionService.hasPendingCaptcha(402), "clearCaptchaState(402) clears pending captcha");
      check(P12EventSessionService.hasPendingCaptcha(404), "clearCaptchaState(402) preserves char 404");
      byte[] clearedKeyBody =
          new PacketWriter().bytes(RoleListBuilder.wstr(reissuedKey402)).toByteArray();
      Map<String, Object> afterClear =
          dispatchAndDecode(db, actor, P12EventSessionService.OP_VALIDATE_CAPTCHA, clearedKeyBody);
      check(((Number) afterClear.get("Result")).intValue() != 0, "cleared captcha fails closed on 0xABA7");
      P12EventSessionService.clearCaptchaState(404);
      check(!P12EventSessionService.hasPendingCaptcha(404), "clearCaptchaState(404) clears char 404");
    } finally {
      P12EventSessionService.setCaptchaClockForTest(null);
      P12EventSessionService.clearCaptchaStateForTest();
    }
  }

  private static void testRefreshLicenseDeadStubCleaned(Database db) {
    Session actor = makeSession(403, "LicenseHero");
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(db, actor, new Packet(OP_REFRESH_LICENSE, new byte[0]), sink::add);
    P12WaveRouter.flushBatchEngine(db);
    check(
        "".equals(dao.getPreference(403, "session_last_op", "")),
        "0x67B6 dead stub must not write session_last_op");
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

  private static void testGatewayLogoffAndFairPlayCaptchaLoop(Path dir) throws Exception {
    Path dbPath = dir.resolve("gateway-logoff.db");
    Path resDir = Files.isDirectory(Path.of("resource-minimal"))
        ? Path.of("resource-minimal")
        : Path.of("../resource-minimal");
    ServerConfig base = ServerConfig.load();
    ServerConfig config =
        new ServerConfig(
            base.bindAddress(), base.worldStatusPort(), base.gatewayPort(), base.gamePort(),
            dbPath.toString(), resDir.toAbsolutePath().toString(), base.frameMode(), base.frameDumpLimit(),
            base.worldName(), base.worldStatusText(), base.advertiseHost(), base.logLevel(),
            base.worldStatusReplyEnabled(), base.worldStatusReplyOp(), base.handshakeReplyEnabled(),
            base.loginBatchReplayEnabled(), base.loginBatchReplyIndices(), base.autoAdvanceEnabled(),
            base.autoAdvanceSec(), base.roleListFrom(), base.roleListTo(), base.keepAliveSec(),
            false, base.worldStatusPushHex(), base.soloBalance());

    try (Database gameDb = new Database(dbPath.toString(), config.soloBalance())) {
      gameDb.applySchema();
      Constructor<GameContext> ctor =
          GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      try (GameContext ctx = ctor.newInstance(config, gameDb)) {
        GameHandler handler = new GameHandler(ctx);
        Field partyField = GameHandler.class.getDeclaredField("partyService");
        partyField.setAccessible(true);
        PartyRuntimeService partyService = (PartyRuntimeService) partyField.get(handler);

        long accId = ctx.accounts().findOrCreate("logoffUser", "").id();
        int charId = Math.toIntExact(ctx.characters().create(accId, 0, "LogoffHero", 1).id());
        try (Connection conn = ctx.database().open();
            Statement st = conn.createStatement()) {
          st.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT)");
          st.execute("CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY, Id TEXT,"
              + " _parent_table TEXT, _parent_row_id TEXT, _ordinal INTEGER)");
          st.execute(
              "INSERT INTO character_progress(character_id, current_village) VALUES("
                  + charId + ", 'InitialTown')");
        }

        AtomicInteger inactiveCount = new AtomicInteger();
        ConnectionHandler connHandler = new ConnectionHandler(ctx, Stage.GAME, handler);
        EmbeddedChannel channel =
            new EmbeddedChannel(
                new ChannelInboundHandlerAdapter() {
                  @Override
                  public void channelInactive(ChannelHandlerContext chCtx) {
                    inactiveCount.incrementAndGet();
                    chCtx.fireChannelInactive();
                  }
                },
                connHandler);
        try {
          // Consume plaintext WhoAreYou handshake frame and initialize client-side decryptor.
          Packet whoAreYou = readNextServerPacket(channel, ctx.frameCodec(), null);
          check(whoAreYou.opcode() == 37981, "handshake emits WhoAreYou");
          ICryptor clientDec = CryptorFactory.clientUplink(-118295816);

          Session liveSession = ctx.sessions().byStage(Stage.GAME).iterator().next();
          liveSession.account("logoffUser");
          liveSession.accountId(accId);
          liveSession.characterId(charId);
          liveSession.currentStage("LogoffTown");
          liveSession.villageEntry(true);
          check(ctx.sessions().claimAccountOwnership(liveSession) == null, "liveSession claims ownership");

          // --- Part A: Upstream FairPlay risk trigger -> S2C 0x8A67 -> C2S 0xABA7 -> clear risk ---
          P12EventSessionService.clearCaptchaStateForTest();
          FairPlayReportBridge.recordGeometryViolation(ctx.database(), liveSession);
          check(FairPlayReportBridge.isHighRisk(liveSession), "FairPlay marks session highRisk");
          check(P12EventSessionService.hasPendingCaptcha(charId), "FairPlay triggers pending captcha");

          Packet pushedCaptcha = readNextServerPacket(channel, ctx.frameCodec(), clientDec);
          check(
              pushedCaptcha.opcode() == P12EventSessionService.OP_ISSUE_CAPTCHA,
              "FairPlay pushes S2C 0x8A67 IssueCaptcha");
          Map<String, Object> pushedFields =
              P12BinaryWireCodec.decodeS2c(
                  P12EventSessionService.OP_ISSUE_CAPTCHA, pushedCaptcha.body());
          String pushedKey = String.valueOf(pushedFields.get("Key"));
          check(!pushedKey.isEmpty(), "pushed 0x8A67 carries non-empty Key");

          byte[] validateBody =
              wrapNativeEnvelope(
                  P12EventSessionService.OP_VALIDATE_CAPTCHA,
                  new PacketWriter().bytes(RoleListBuilder.wstr(pushedKey)).toByteArray());
          handler.onPacket(
              liveSession, new Packet(P12EventSessionService.OP_VALIDATE_CAPTCHA, validateBody));
          Packet validateReply = readNextServerPacket(channel, ctx.frameCodec(), clientDec);
          Map<String, Object> valFields =
              P12BinaryWireCodec.decodeReply(
                  P12BinaryWireCodec.route(P12EventSessionService.OP_VALIDATE_CAPTCHA),
                  validateReply.body());
          check(((Number) valFields.get("Result")).intValue() == 0, "0xABA7 passes with pushed 0x8A67 key");
          check(!P12EventSessionService.hasPendingCaptcha(charId), "0xABA7 clears pending captcha");
          check(!FairPlayReportBridge.isHighRisk(liveSession), "0xABA7 clears FairPlay highRisk flag");

          // --- Part B: Gateway 0x7B9C LogOff -> 0xD925 + ChannelFutureListener.CLOSE -> onDisconnect ---
          partyService.createParty(liveSession, "LogoffParty", "LogoffTown", 0, "", 0, 4, "", true);
          check(partyService.memberIdsOf(charId).contains(charId), "character in party before LogOff");

          // Buffer a P12 preference write to verify 0x7B9C flushes P12 batch engine.
          byte[] hudBytes = new byte[] {0x11, 0x22, 0x33, 0x44};
          handler.onPacket(
              liveSession,
              new Packet(
                  P12EventSessionService.OP_UPDATE_CUSTOM_HUD_OFFSET,
                  wrapNativeEnvelope(
                      P12EventSessionService.OP_UPDATE_CUSTOM_HUD_OFFSET, hudBytes)));

          // Drain any earlier party-creation frames so the stream cipher stays synced for 0xD925.
          while (channel.outboundMessages().peek() != null) {
            readNextServerPacket(channel, ctx.frameCodec(), clientDec);
          }

          liveSession.secondPasswordAuthenticated(true);
          handler.onPacket(liveSession, new Packet(OP_LOGOFF, new byte[0]));
          check(liveSession.shutdownRequested(), "0x7B9C sets shutdownRequested(true)");
          check(liveSession.isRevoked(), "0x7B9C revokes session immediately");
          check(
              !liveSession.secondPasswordAuthenticated(),
              "0x7B9C clears secondPasswordAuthenticated");
          channel.runPendingTasks();

          Packet logoffReply = readNextServerPacket(channel, ctx.frameCodec(), clientDec);
          check(logoffReply.opcode() == F_LOGOFF, "0x7B9C writes S2C 0xD925 before close");
          Map<String, Object> logoffFields =
              P12BinaryWireCodec.decodeS2c(F_LOGOFF, logoffReply.body());
          check(((Number) logoffFields.get("Result")).intValue() == 0, "0xD925 Result=0");
          check(!channel.isActive(), "ChannelFutureListener.CLOSE closes channel after 0xD925");
          check(inactiveCount.get() == 1, "channelInactive fires exactly once");
          check(liveSession.isSharedStateCleaned(), "onDisconnect cleaned shared state");
          check(!liveSession.tryClaimCharacterDetach(), "character detach claimed exactly once");
          check(!ctx.sessions().isActiveAccountOwner(liveSession), "account ownership released");
          check(partyService.memberIdsOf(charId).isEmpty(), "character left party on LogOff disconnect");
          check(
              "LogoffTown".equals(
                  queryString(
                      ctx.database(),
                      "SELECT current_village FROM character_progress WHERE character_id=" + charId)),
              "LogOff disconnect persisted current_village=LogoffTown");

          P12WaveStateDao freshDao = new P12WaveStateDao(ctx.database(), null);
          check(
              java.util.Arrays.equals(
                  hudBytes, P12EventSessionService.loadCustomHudOffset(freshDao, charId)),
              "LogOff flushed P12 buffered writes to SQLite");

          // Duplicate onDisconnect and duplicate 0x7B9C must remain idempotent.
          handler.onDisconnect(liveSession);
          handler.onPacket(liveSession, new Packet(OP_LOGOFF, new byte[0]));
          check(channel.readOutbound() == null, "duplicate LogOff after close emits no extra frame");
        } finally {
          FairPlayReportBridge.clear(ctx.sessions().byStage(Stage.GAME).isEmpty() ? null : ctx.sessions().byStage(Stage.GAME).iterator().next());
          FairPlayReportBridge.bindCaptchaIssuer(ctx.database(), null);
          P12WaveRouter.shutdownBatchEngine(ctx.database());
          channel.finishAndReleaseAll();
        }
      }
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

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted(java.util.Comparator.reverseOrder())
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (Exception ignored) {
                  // Best-effort temp cleanup.
                }
              });
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("p12-sec-logoff-");
    Path unitDbPath = dir.resolve("unit.db");
    try (Database unitDb = new Database(unitDbPath.toString())) {
      try {
        testSecurityKeyboardLosslessSeed(unitDb);
        testPreCharacterSecurityKeyboardLifecycle(unitDb);
        testCaptchaStatefulLifecycle(unitDb);
        testRefreshLicenseDeadStubCleaned(unitDb);
        P12WaveRouter.flushBatchEngine(unitDb);
        check(
            P12WaveRouter.batchEngineFor(unitDb).errors() == 0L,
            "unitDb batchEngine errors()==0");
      } finally {
        P12WaveRouter.shutdownBatchEngine(unitDb);
      }
      testGatewayLogoffAndFairPlayCaptchaLoop(dir);
      testLogoffShutdownAndLogonFailureRevokeAndBlockPipelined(dir);
    } finally {
      deleteTree(dir);
    }
    System.out.println(
        "{\"p12SessionSecurityAndLogoffAssertions\":" + CHECKS.get() + ",\"status\":\"PASS\"}");
  }

  private static byte[] encodeClientFrame(ICryptor clientEnc, int opcode, byte[] body) {
    byte[] raw = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, opcode, body);
    clientEnc.encodeInPlace(raw, 4, raw.length - 4);
    return raw;
  }

  private static void testLogoffShutdownAndLogonFailureRevokeAndBlockPipelined(Path dir)
      throws Exception {
    Path dbPath = dir.resolve("logoff-pipeline.db");
    Path resDir = Files.isDirectory(Path.of("resource-minimal"))
        ? Path.of("resource-minimal")
        : Path.of("../resource-minimal");
    ServerConfig base = ServerConfig.load();
    ServerConfig config =
        new ServerConfig(
            base.bindAddress(), base.worldStatusPort(), base.gatewayPort(), base.gamePort(),
            dbPath.toString(), resDir.toAbsolutePath().toString(), base.frameMode(), base.frameDumpLimit(),
            base.worldName(), base.worldStatusText(), base.advertiseHost(), base.logLevel(),
            base.worldStatusReplyEnabled(), base.worldStatusReplyOp(), base.handshakeReplyEnabled(),
            base.loginBatchReplayEnabled(), base.loginBatchReplyIndices(), base.autoAdvanceEnabled(),
            base.autoAdvanceSec(), base.roleListFrom(), base.roleListTo(), base.keepAliveSec(),
            false, base.worldStatusPushHex(), base.soloBalance());

    try (Database gameDb = new Database(dbPath.toString(), config.soloBalance())) {
      gameDb.applySchema();
      Constructor<GameContext> ctor =
          GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      try (GameContext ctx = ctor.newInstance(config, gameDb)) {
        GameHandler gameHandler = new GameHandler(ctx);
        GatewayHandler gatewayHandler = new GatewayHandler(ctx);
        long accId = ctx.accounts().findOrCreate("pipeUser", "").id();
        int charId = Math.toIntExact(ctx.characters().create(accId, 0, "PipeHero", 1).id());

        // 1. Pipelined frame immediately following 0x7B9C in the same TCP read is blocked by pump().
        ConnectionHandler gameConn = new ConnectionHandler(ctx, Stage.GAME, gameHandler);
        EmbeddedChannel gameCh = new EmbeddedChannel(gameConn);
        try {
          Packet whoAreYou = readNextServerPacket(gameCh, ctx.frameCodec(), null);
          check(whoAreYou.opcode() == 37981, "pipeline game handshake emits WhoAreYou");
          Session liveSession = ctx.sessions().byStage(Stage.GAME).iterator().next();
          ICryptor clientEnc = CryptorFactory.serverDownlink(liveSession.handshakeEncKey());
          ICryptor clientDec = CryptorFactory.clientUplink(liveSession.handshakeDecKey());
          liveSession.account("pipeUser");
          liveSession.accountId(accId);
          liveSession.characterId(charId);
          liveSession.secondPasswordAuthenticated(true);
          check(ctx.sessions().claimAccountOwnership(liveSession) == null, "pipeline session claims ownership");

          byte[] logoffFrame = encodeClientFrame(clientEnc, OP_LOGOFF, new byte[0]);
          byte[] trailingFrame =
              encodeClientFrame(
                  clientEnc,
                  P12EventSessionService.OP_CREATE_SECURITY_KB,
                  wrapNativeEnvelope(P12EventSessionService.OP_CREATE_SECURITY_KB, new byte[0]));
          ByteBuf pipelined = Unpooled.wrappedBuffer(logoffFrame, trailingFrame);
          gameCh.writeInbound(pipelined);
          gameCh.runPendingTasks();

          check(liveSession.shutdownRequested(), "pipelined 0x7B9C sets shutdownRequested(true)");
          check(liveSession.isRevoked(), "pipelined 0x7B9C revokes session immediately");
          check(!liveSession.secondPasswordAuthenticated(), "pipelined 0x7B9C clears secondPasswordAuthenticated");
          Packet logoffReply = readNextServerPacket(gameCh, ctx.frameCodec(), clientDec);
          check(logoffReply.opcode() == F_LOGOFF, "pipelined 0x7B9C emits S2C 0xD925");
          check(gameCh.readOutbound() == null, "pipelined trailing frame after 0x7B9C emits no reply");
          check(!gameCh.isActive(), "pipelined 0x7B9C closes channel");
          P12WaveRouter.flushBatchEngine(ctx.database());
          P12WaveStateDao freshDao = new P12WaveStateDao(ctx.database(), null);
          check(
              "".equals(freshDao.getPreference(charId, "sec_kb_seed", "")),
              "pipelined 0x841D after 0x7B9C was blocked and did not persist sec_kb_seed");
        } finally {
          gameCh.finishAndReleaseAll();
        }

        // 2. GameHandler.dispatchTarget blocks shutdownRequested() even when isRevoked() is false.
        EmbeddedChannel guardCh = new EmbeddedChannel();
        try {
          Session guardSession = new Session("guard-shutdown-only", guardCh, Stage.GAME);
          guardSession.account("guardUser");
          guardSession.accountId(accId);
          guardSession.characterId(charId);
          guardSession.shutdownRequested(true);
          check(!guardSession.isRevoked(), "guardSession starts unrevoked to isolate shutdownRequested check");
          check(ctx.sessions().claimAccountOwnership(guardSession) == null, "guardSession claims ownership");

          Field uplinksField = GameHandler.class.getDeclaredField("UPLINKS");
          uplinksField.setAccessible(true);
          @SuppressWarnings("unchecked")
          UnifiedOpcodeDispatcher<GameHandler> uplinks =
              (UnifiedOpcodeDispatcher<GameHandler>) uplinksField.get(null);
          UnifiedOpcodeDispatcher.Target<GameHandler> target =
              uplinks.resolve(P12EventSessionService.OP_CREATE_SECURITY_KB, true, false);
          check(target != null, "resolved target for 0x841D");

          Method dispatchTarget =
              GameHandler.class.getDeclaredMethod(
                  "dispatchTarget",
                  Session.class,
                  Packet.class,
                  UnifiedOpcodeDispatcher.Target.class,
                  boolean.class);
          dispatchTarget.setAccessible(true);
          dispatchTarget.invoke(
              gameHandler,
              guardSession,
              new Packet(
                  P12EventSessionService.OP_CREATE_SECURITY_KB,
                  wrapNativeEnvelope(P12EventSessionService.OP_CREATE_SECURITY_KB, new byte[0])),
              target,
              true);
          guardCh.runPendingTasks();

          check(guardCh.readOutbound() == null, "dispatchTarget blocks shutdownRequested session without reply");
          check(!guardCh.isOpen(), "dispatchTarget closes channel for shutdownRequested session");
          P12WaveRouter.flushBatchEngine(ctx.database());
          P12WaveStateDao freshDao = new P12WaveStateDao(ctx.database(), null);
          check(
              "".equals(freshDao.getPreference(charId, "sec_kb_seed", "")),
              "dispatchTarget blocked 0x841D for shutdownRequested session");
        } finally {
          guardCh.finishAndReleaseAll();
        }

        // 3. Gateway 0xE349 (58185) revokes, closes channel, and blocks pipelined gateway frames.
        ConnectionHandler gwConn = new ConnectionHandler(ctx, Stage.GATEWAY, gatewayHandler);
        EmbeddedChannel gwCh = new EmbeddedChannel(gwConn);
        try {
          Packet whoAreYou = readNextServerPacket(gwCh, ctx.frameCodec(), null);
          check(whoAreYou.opcode() == 37981, "gateway handshake emits WhoAreYou");
          Session gwSession = ctx.sessions().byStage(Stage.GATEWAY).iterator().next();
          ICryptor clientEnc = CryptorFactory.serverDownlink(gwSession.handshakeEncKey());
          gwSession.account("pipeUser");
          gwSession.accountId(accId);

          byte[] shutdownFrame = encodeClientFrame(clientEnc, 58185, new byte[0]);
          byte[] trailingChannelList = encodeClientFrame(clientEnc, 63239, new byte[0]);
          gwCh.writeInbound(Unpooled.wrappedBuffer(shutdownFrame, trailingChannelList));
          gwCh.runPendingTasks();

          check(gwSession.shutdownRequested(), "0xE349 sets shutdownRequested(true)");
          check(gwSession.isRevoked(), "0xE349 revokes gateway session immediately");
          check(!gwCh.isOpen(), "0xE349 closes gateway channel");
          check(gwCh.readOutbound() == null, "pipelined 63239 after 0xE349 is blocked");
        } finally {
          gwCh.finishAndReleaseAll();
        }

        // 4. GatewayHandler.handleLogOn catch branch revokes session and closes channel.
        EmbeddedChannel logonFailCh = new EmbeddedChannel();
        try {
          Session logonFailSession = new Session("gw-logon-fail", logonFailCh, Stage.GATEWAY);
          gatewayHandler.onPacket(logonFailSession, new Packet(28971, new byte[0]));
          logonFailCh.runPendingTasks();

          check(logonFailSession.isRevoked(), "handleLogOn exception branch revokes session");
          check(!logonFailCh.isOpen(), "handleLogOn exception branch closes channel");
        } finally {
          logonFailCh.finishAndReleaseAll();
        }
      } finally {
        P12WaveRouter.shutdownBatchEngine(gameDb);
      }
    }
  }
}

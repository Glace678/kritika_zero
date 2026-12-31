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
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.config.ServerConfig;
import org.jfzr.crypto.CryptorFactory;
import org.jfzr.crypto.ICryptor;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.feature.P12EventSessionService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.game.SessionSelectionSync;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.handler.GameHandler;
import org.jfzr.handler.GatewayHandler;
import org.jfzr.net.ConnectionHandler;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.AccountRegistry;
import org.jfzr.session.LoginRateLimiter;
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

  private static Packet buildGatewayLogonPacket(String account, String password) {
    PacketWriter writer = new PacketWriter();
    byte[] accountBytes = account.getBytes(StandardCharsets.UTF_16LE);
    writer.u16(account.length() + 1);
    writer.bytes(accountBytes);
    writer.u16(0);
    writer.u16(1);
    writer.u16(0);
    byte[] keyBytes = password.getBytes(StandardCharsets.ISO_8859_1);
    writer.u16(keyBytes.length + 1);
    writer.bytes(keyBytes);
    writer.u8(0);
    writer.u8(0);
    writer.u8(0);
    writer.u16(4);
    writer.bytes("sig".getBytes(StandardCharsets.ISO_8859_1));
    writer.u8(0);
    return new Packet(0x712B, writer.toByteArray());
  }

  private static EmbeddedChannel channelWithRemoteIp(String ip) {
    InetSocketAddress remote = new InetSocketAddress(ip, 45001);
    return new EmbeddedChannel() {
      @Override
      public SocketAddress remoteAddress() {
        return remote;
      }
    };
  }

  private static void awaitEmbeddedGatewayLogon(EmbeddedChannel channel, Session session)
      throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (System.nanoTime() < deadline) {
      channel.runPendingTasks();
      if (!session.account().isEmpty() || session.isRevoked() || !channel.isActive()) {
        return;
      }
      Thread.sleep(10L);
    }
    channel.runPendingTasks();
  }

  private static void seedGatewayAuthAccounts(Database db) throws Exception {
    String pwHash = GatewayHandler.hashSaltedPassword("ValidPass#2026");
    try (Connection conn = db.open();
        PreparedStatement ins =
            conn.prepareStatement(
                "INSERT INTO account(id, login, password_hash, publisher)"
                    + " VALUES(?, ?, ?, 'tencent')")) {
      Object[][] rows = {
        {1001L, "banned_acct", pwHash},
        {1002L, "ip_banned_user", pwHash},
        {1003L, "rl_user", pwHash},
        {1004L, "rl_user_b", pwHash},
        {1005L, "rl_user_c", pwHash},
        {1006L, "async_ok", pwHash}
      };
      for (Object[] row : rows) {
        ins.setLong(1, (Long) row[0]);
        ins.setString(2, (String) row[1]);
        ins.setString(3, (String) row[2]);
        ins.executeUpdate();
      }
      FairPlayBanStore.ban(conn, "ACCOUNT", "banned_acct", 3600, "pre_auth_acct_ban", "gm");
      FairPlayBanStore.ban(conn, "IP", "203.0.113.77", 3600, "pre_auth_ip_ban", "gm");
    }
  }

  private static void testGatewayAuthHardening(Path dir) throws Exception {
    Path dbPath = dir.resolve("gateway-auth-hardening.db");
    Path resDir =
        Files.isDirectory(Path.of("resource-minimal"))
            ? Path.of("resource-minimal")
            : Path.of("../resource-minimal");
    ServerConfig base = ServerConfig.load();
    ServerConfig config =
        new ServerConfig(
            base.bindAddress(), base.worldStatusPort(), base.gatewayPort(), base.gamePort(),
            dbPath.toString(), resDir.toAbsolutePath().toString(), base.frameMode(), base.frameDumpLimit(),
            base.worldName(), base.worldStatusText(), base.advertiseHost(), base.logLevel(),
            base.worldStatusReplyEnabled(), base.worldStatusReplyOp(), base.handshakeReplyEnabled(),
            false, base.loginBatchReplyIndices(), false,
            base.autoAdvanceSec(), base.roleListFrom(), base.roleListTo(), base.keepAliveSec(),
            false, base.worldStatusPushHex(), base.soloBalance());

    try (Database authDb = new Database(dbPath.toString(), config.soloBalance())) {
      authDb.applySchema();
      seedGatewayAuthAccounts(authDb);
      Constructor<GameContext> ctor =
          GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      try (GameContext ctx = ctor.newInstance(config, authDb)) {
        testGatewayPreAuthBanSkipsPbkdf2(ctx);
        testGatewaySlidingWindowRateLimit(ctx);
        testGatewayAsyncOffloadAndDisconnectSafety(ctx);
        testGatewayBackpressureRejection(ctx);
      }
    }
  }

  private static void testGatewayPreAuthBanSkipsPbkdf2(GameContext ctx) {
    AtomicInteger submittedToPbkdf2 = new AtomicInteger();
    ExecutorService countingPool =
        new ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(4),
            runnable -> {
              Thread t = new Thread(runnable, "p12-preban-check");
              t.setDaemon(true);
              return t;
            }) {
          @Override
          public void execute(Runnable command) {
            submittedToPbkdf2.incrementAndGet();
            super.execute(command);
          }
        };
    try {
      GatewayHandler gateway = new GatewayHandler(ctx, countingPool, new LoginRateLimiter());
      EmbeddedChannel acctCh = channelWithRemoteIp("198.51.100.1");
      try {
        Session acctSess = new Session("gw-preban-acct", acctCh, Stage.GATEWAY);
        gateway.onPacket(acctSess, buildGatewayLogonPacket("Banned_Acct", "ValidPass#2026"));
        check(submittedToPbkdf2.get() == 0, "已封禁账号必须在触发 PBKDF2 前被拦截");
        check(acctSess.isRevoked() && !acctCh.isActive(), "已封禁账号登录必须立即 revoke 并断开连接");
        check(acctSess.account().isEmpty(), "已封禁账号不得绑定 session");
      } finally {
        acctCh.finishAndReleaseAll();
      }

      EmbeddedChannel ipCh = channelWithRemoteIp("203.0.113.77");
      try {
        Session ipSess = new Session("gw-preban-ip", ipCh, Stage.GATEWAY);
        gateway.onPacket(ipSess, buildGatewayLogonPacket("ip_banned_user", "ValidPass#2026"));
        check(submittedToPbkdf2.get() == 0, "已封禁 IP 必须在触发 PBKDF2 前被拦截");
        check(ipSess.isRevoked() && !ipCh.isActive(), "已封禁 IP 登录必须立即 revoke 并断开连接");
        check(ipSess.account().isEmpty(), "已封禁 IP 不得绑定 session");
      } finally {
        ipCh.finishAndReleaseAll();
      }
    } finally {
      countingPool.shutdownNow();
    }
  }

  private static void testGatewaySlidingWindowRateLimit(GameContext ctx) throws Exception {
    check(
        LoginRateLimiter.DEFAULT_IP_MAX_FAILURES > LoginRateLimiter.DEFAULT_ACCOUNT_MAX_FAILURES,
        "默认 IP 阈值应高于单账号阈值以降低 NAT 误伤");
    AtomicLong fakeNow = new AtomicLong(1_700_100_000_000L);
    LoginRateLimiter limiter =
        new LoginRateLimiter(5, 7, 60_000L, 60_000L, 64, fakeNow::get);
    AtomicInteger submitted = new AtomicInteger();
    ExecutorService worker =
        new ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(16),
            runnable -> {
              Thread t = new Thread(runnable, "p12-ratelimit-auth");
              t.setDaemon(true);
              return t;
            }) {
          @Override
          public void execute(Runnable command) {
            submitted.incrementAndGet();
            super.execute(command);
          }
        };
    try {
      GatewayHandler gateway = new GatewayHandler(ctx, worker, limiter);
      for (int i = 0; i < 5; i++) {
        String acctName = (i == 2) ? "RL_User" : "rl_user";
        EmbeddedChannel ch = channelWithRemoteIp("198.51.100.10");
        try {
          Session s = new Session("gw-rl-fail-" + i, ch, Stage.GATEWAY);
          gateway.onPacket(s, buildGatewayLogonPacket(acctName, "WrongPass#" + i));
          awaitEmbeddedGatewayLogon(ch, s);
          check(s.isRevoked() && !ch.isActive(), "第 " + (i + 1) + " 次错误密码应被拒绝");
        } finally {
          ch.finishAndReleaseAll();
        }
      }
      check(submitted.get() == 5, "前 5 次失败应进入异步认证");

      // 冷却期内即使提交正确密码也应直接拦截，不触发 PBKDF2
      fakeNow.addAndGet(10_000L);
      EmbeddedChannel lockedCh = channelWithRemoteIp("198.51.100.10");
      try {
        Session locked = new Session("gw-rl-locked", lockedCh, Stage.GATEWAY);
        gateway.onPacket(locked, buildGatewayLogonPacket("rl_user", "ValidPass#2026"));
        check(submitted.get() == 5, "账号冷却期内必须直接拒绝且不触发 PBKDF2");
        check(locked.isRevoked() && !lockedCh.isActive(), "账号冷却期内拒绝应立即关闭连接");
        check(locked.account().isEmpty(), "账号冷却期内不得绑定 session");
      } finally {
        lockedCh.finishAndReleaseAll();
      }

      // 冷却期过期后，正确密码登录成功并清除该账号失败记录
      fakeNow.addAndGet(61_000L);
      EmbeddedChannel okCh = channelWithRemoteIp("198.51.100.10");
      try {
        Session ok = new Session("gw-rl-ok", okCh, Stage.GATEWAY);
        gateway.onPacket(ok, buildGatewayLogonPacket("rl_user", "ValidPass#2026"));
        awaitEmbeddedGatewayLogon(okCh, ok);
        check(submitted.get() == 6, "冷却结束后应恢复进入认证流程");
        check("rl_user".equals(ok.account()) && ok.accountId() == 1003L, "冷却结束后正确密码应绑定账号");
        check(!ok.isRevoked() && okCh.isActive(), "登录成功连接应保持活跃");
        check(limiter.trackedAccountCount() == 0, "登录成功后应清除该账号的失败计数");
      } finally {
        okCh.finishAndReleaseAll();
      }

      // 验证源 IP 维度滑窗锁定（跨不同账号累计 7 次失败触发 IP 锁定）
      for (int i = 0; i < 7; i++) {
        String acct = i < 4 ? "rl_user_b" : "rl_user_c";
        EmbeddedChannel ch = channelWithRemoteIp("198.51.100.10");
        try {
          Session s = new Session("gw-ip-fail-" + i, ch, Stage.GATEWAY);
          gateway.onPacket(s, buildGatewayLogonPacket(acct, "WrongIpPass#" + i));
          awaitEmbeddedGatewayLogon(ch, s);
          check(s.isRevoked(), "IP 维度失败测试第 " + (i + 1) + " 次应失败");
        } finally {
          ch.finishAndReleaseAll();
        }
      }
      int submittedBeforeIpLock = submitted.get();
      EmbeddedChannel ipLockedCh = channelWithRemoteIp("198.51.100.10");
      try {
        Session ipLocked = new Session("gw-ip-locked", ipLockedCh, Stage.GATEWAY);
        gateway.onPacket(ipLocked, buildGatewayLogonPacket("rl_user", "ValidPass#2026"));
        check(submitted.get() == submittedBeforeIpLock, "IP 冷却期内必须直接拒绝且不触发 PBKDF2");
        check(ipLocked.isRevoked() && !ipLockedCh.isActive(), "IP 冷却期内必须立即断开");
      } finally {
        ipLockedCh.finishAndReleaseAll();
      }
    } finally {
      worker.shutdownNow();
    }
  }

  private static void testGatewayAsyncOffloadAndDisconnectSafety(GameContext ctx) throws Exception {
    CountDownLatch authStarted = new CountDownLatch(1);
    CountDownLatch allowAuthFinish = new CountDownLatch(1);
    CountDownLatch authTaskReturned = new CountDownLatch(1);
    AtomicBoolean ranOnWorkerThread = new AtomicBoolean();
    ExecutorService interceptingPool =
        new ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(8),
            runnable -> {
              Thread t = new Thread(runnable, "p12-async-auth-worker");
              t.setDaemon(true);
              return t;
            }) {
          @Override
          public void execute(Runnable command) {
            super.execute(
                () -> {
                  ranOnWorkerThread.set(Thread.currentThread().getName().equals("p12-async-auth-worker"));
                  authStarted.countDown();
                  try {
                    allowAuthFinish.await(5, TimeUnit.SECONDS);
                  } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                  }
                  try {
                    command.run();
                  } finally {
                    authTaskReturned.countDown();
                  }
                });
          }
        };
    try {
      // 1) 验证调用线程不阻塞、在认证线程执行 PBKDF2、并切回 EventLoop 完成会话绑定
      GatewayHandler gateway = new GatewayHandler(ctx, interceptingPool, new LoginRateLimiter());
      EmbeddedChannel okCh = channelWithRemoteIp("198.51.100.30");
      try {
        Session okSess = new Session("gw-async-ok", okCh, Stage.GATEWAY);
        gateway.onPacket(okSess, buildGatewayLogonPacket("async_ok", "ValidPass#2026"));
        check(okSess.account().isEmpty(), "handleLogOn 异步提交后应立即返回，尚未绑定账号");
        check(authStarted.await(5, TimeUnit.SECONDS), "认证任务应在独立工作线程启动");
        check(ranOnWorkerThread.get(), "PBKDF2 认证必须在独立认证工作线程执行");

        allowAuthFinish.countDown();
        check(authTaskReturned.await(5, TimeUnit.SECONDS), "认证工作线程应完成 PBKDF2");
        check(
            okSess.account().isEmpty(),
            "认证回调必须切回 EventLoop 队列，未驱动 EventLoop 前不得在工作线程直接绑定 Session");
        okCh.runPendingTasks();
        check(
            "async_ok".equals(okSess.account()) && okSess.accountId() == 1006L,
            "驱动 EventLoop 后应完成会话账号与 accountId 绑定");
        check(!okSess.isRevoked() && okCh.isActive(), "异步登录完成后连接应保持活跃");
      } finally {
        okCh.finishAndReleaseAll();
      }

      // 2) 验证认证进行中连接关闭/revoke 与同连接重复发包时不会绑定会话或签发票据
      CountDownLatch holdDisconnect = new CountDownLatch(1);
      CountDownLatch disconnectTaskStarted = new CountDownLatch(1);
      CountDownLatch disconnectTaskDone = new CountDownLatch(1);
      AtomicInteger disconnectSubmissions = new AtomicInteger();
      ExecutorService disconnectPool =
          new ThreadPoolExecutor(
              1, 1, 0L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(4),
              runnable -> {
                Thread t = new Thread(runnable, "p12-disconnect-auth-worker");
                t.setDaemon(true);
                return t;
              }) {
            @Override
            public void execute(Runnable command) {
              disconnectSubmissions.incrementAndGet();
              super.execute(
                  () -> {
                    disconnectTaskStarted.countDown();
                    try {
                      holdDisconnect.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException interrupted) {
                      Thread.currentThread().interrupt();
                    }
                    try {
                      command.run();
                    } finally {
                      disconnectTaskDone.countDown();
                    }
                  });
            }
          };
      try {
        GatewayHandler discGateway =
            new GatewayHandler(ctx, disconnectPool, new LoginRateLimiter());
        EmbeddedChannel closedCh = channelWithRemoteIp("198.51.100.31");
        try {
          Session closedSess = new Session("gw-async-closed", closedCh, Stage.GATEWAY);
          discGateway.onPacket(closedSess, buildGatewayLogonPacket("async_ok", "ValidPass#2026"));
          check(disconnectTaskStarted.await(5, TimeUnit.SECONDS), "断连防护认证任务已启动");
          // 同连接认证进行中重复提交 OP_LOGON 应立即拒绝且不得二次提交线程池
          discGateway.onPacket(closedSess, buildGatewayLogonPacket("async_ok", "ValidPass#2026"));
          check(disconnectSubmissions.get() == 1, "认证进行中重复 OP_LOGON 不得二次提交认证线程池");
          check(closedSess.isRevoked() && !closedCh.isActive(), "认证进行中重复 OP_LOGON 必须立即 revoke 并断开");
          holdDisconnect.countDown();
          check(disconnectTaskDone.await(5, TimeUnit.SECONDS), "断连防护认证任务已结束");
          closedCh.runPendingTasks();
          check(closedSess.account().isEmpty(), "已关闭/revoke 连接在异步回调后不得绑定账号");
          check(closedSess.accountId() <= 0L, "已关闭/revoke 连接在异步回调后不得写入 accountId");
          check(!closedSess.loginBatchSent(), "已关闭/revoke 连接不得下发登录批或票据");
          check(closedCh.readOutbound() == null, "已关闭/revoke 连接不得产生出站帧");
        } finally {
          closedCh.finishAndReleaseAll();
        }
      } finally {
        disconnectPool.shutdownNow();
      }
    } finally {
      interceptingPool.shutdownNow();
    }
  }

  private static void testGatewayBackpressureRejection(GameContext ctx) throws Exception {
    CountDownLatch holdWorker = new CountDownLatch(1);
    CountDownLatch workerOccupied = new CountDownLatch(1);
    ThreadPoolExecutor tinyPool =
        new ThreadPoolExecutor(
            1,
            1,
            60L,
            TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(1),
            runnable -> {
              Thread t = new Thread(runnable, "p12-tiny-auth-pool");
              t.setDaemon(true);
              return t;
            },
            new ThreadPoolExecutor.AbortPolicy());
    try {
      // 占满 1 个工作线程与 1 个有界队列槽位
      tinyPool.execute(
          () -> {
            workerOccupied.countDown();
            try {
              holdWorker.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
              Thread.currentThread().interrupt();
            }
          });
      check(workerOccupied.await(5, TimeUnit.SECONDS), "有界池工作线程已占位");
      tinyPool.execute(() -> {});

      GatewayHandler gateway = new GatewayHandler(ctx, tinyPool, new LoginRateLimiter());
      EmbeddedChannel bpCh = channelWithRemoteIp("198.51.100.40");
      try {
        Session bpSess = new Session("gw-backpressure", bpCh, Stage.GATEWAY);
        long startNanos = System.nanoTime();
        gateway.onPacket(bpSess, buildGatewayLogonPacket("async_ok", "ValidPass#2026"));
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        check(elapsedMs < 1000L, "队列满载背压拒绝不得阻塞调用线程");
        check(bpSess.isRevoked() && !bpCh.isActive(), "队列满载背压拒绝必须立即 revoke 并关闭连接");
        check(bpSess.account().isEmpty(), "队列满载背压拒绝不得绑定会话");
      } finally {
        bpCh.finishAndReleaseAll();
      }
    } finally {
      holdWorker.countDown();
      tinyPool.shutdownNow();
    }
  }

  private static byte[] extractSwitchBody(Packet allowPacket) {
    PacketReader reader = new PacketReader(allowPacket.body());
    reader.u32(); // result
    String channelId = readWideString(reader);
    String accountId = readWideString(reader);
    String sessionKey = readWideString(reader);
    PacketWriter writer = new PacketWriter();
    writeWideString(writer, channelId);
    writeWideString(writer, accountId);
    writeWideString(writer, sessionKey);
    return writer.toByteArray();
  }

  private static String readWideString(PacketReader reader) {
    int count = reader.u16();
    byte[] raw = reader.bytes(count * 2);
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  private static void writeWideString(PacketWriter writer, String text) {
    byte[] utf16 = text.getBytes(StandardCharsets.UTF_16LE);
    writer.u16(text.length() + 1);
    writer.bytes(utf16);
    writer.u16(0);
  }

  @SuppressWarnings("unchecked")
  private static void testAccountRegistryRevokeByAccount() throws Exception {
    AtomicLong fakeNanos = new AtomicLong(1_000_000_000L);
    AccountRegistry registry = new AccountRegistry(Duration.ofMinutes(2), 16, fakeNanos::get);
    Field outstandingField = AccountRegistry.class.getDeclaredField("outstanding");
    outstandingField.setAccessible(true);
    Map<String, Integer> outstanding = (Map<String, Integer>) outstandingField.get(registry);

    String aliceToken = registry.issue("local-game", "alice");
    String bobToken = registry.issue("local-game", "bob");
    check(outstanding.getOrDefault("alice", 0) == 1, "alice 签发票据后 outstanding=1");

    int revoked = registry.revokeByAccount("  Alice  ");
    check(revoked == 1, "revokeByAccount(\"Alice\") 应作废 \"alice\" 的 1 张票据");
    check(!outstanding.containsKey("alice"), "作废后 alice 的 outstanding 应归零并移除");
    check(!registry.claim("local-game", "alice", aliceToken), "作废后原票据 claim 必须返回 false");
    check(registry.revokeByAccount("alice") == 0, "重复作废应返回 0");
    check(registry.revokeByAccount(null) == 0 && registry.revokeByAccount("   ") == 0, "空账号作废返回 0");

    // 其他账号不受影响，且 alice 配额释放后可重新签发并正常认领。
    check(registry.claim("local-game", "bob", bobToken), "作废 alice 不应影响 bob 票据");
    String freshAlice = registry.issue("local-game", "alice");
    check(registry.claim("local-game", "alice", freshAlice), "作废后 alice 重新签发的票据可正常 claim");
  }

  private static void testLoginRateLimiterProtectsLockedEntriesOnEviction() {
    // 1) 目标账号与目标 IP 触发锁定后，注入远超 maxEntries 的无关失败记录，活跃锁定绝不被挤出，
    //    且满表时优先批量淘汰最旧未锁定条目并严格守住 maxEntries 上限。
    AtomicLong fakeNow = new AtomicLong(1_700_200_000_000L);
    int maxEntries = 64;
    LoginRateLimiter limiter =
        new LoginRateLimiter(3, 3, 60_000L, 120_000L, maxEntries, fakeNow::get);

    for (int i = 0; i < 3; i++) {
      limiter.recordFailure("victim_acct", "198.51.100.99");
      fakeNow.addAndGet(10L);
    }
    check(
        "account temporarily locked".equals(limiter.checkLockout("victim_acct", "")),
        "目标账号触发锁定后 checkLockout 必须返回 account temporarily locked");
    check(
        "ip temporarily locked".equals(limiter.checkLockout("", "198.51.100.99")),
        "目标 IP 触发锁定后 checkLockout 必须返回 ip temporarily locked");

    // 注入 63 个最旧未锁定条目将表填满到 maxEntries=64（此时 victim_acct 的 lastAccessMs 最旧）
    for (int i = 0; i < maxEntries - 1; i++) {
      fakeNow.addAndGet(10L);
      limiter.recordFailure("filler_" + i, "203.0.113." + (i + 1));
    }
    check(limiter.trackedAccountCount() == maxEntries, "填满后账号表大小应等于 maxEntries");
    check(limiter.trackedIpCount() == maxEntries, "填满后 IP 表大小应等于 maxEntries");

    // 再注入 1 条新失败记录触发批量淘汰：maxEntries=64 -> targetEvictions=2，
    // 应移除最旧的 2 个未锁定条目（filler_0, filler_1）后插入新条目，总数为 63（< maxEntries），
    // 且 victim_acct 与 victim IP 仍保持锁定。
    fakeNow.addAndGet(10L);
    limiter.recordFailure("overflow_trigger", "203.0.113.200");
    check(
        limiter.trackedAccountCount() == maxEntries - 1,
        "满表触发批量淘汰(batch=2)后插入 1 条新键，账号表大小应为 maxEntries-1");
    check(
        limiter.trackedIpCount() == maxEntries - 1,
        "满表触发批量淘汰(batch=2)后插入 1 条新键，IP 表大小应为 maxEntries-1");
    check(
        "account temporarily locked".equals(limiter.checkLockout("victim_acct", "")),
        "触发批量淘汰后目标账号必须仍处于 account temporarily locked");
    check(
        "ip temporarily locked".equals(limiter.checkLockout("", "198.51.100.99")),
        "触发批量淘汰后目标 IP 必须仍处于 ip temporarily locked");

    // 继续注入超过 maxEntries * 2 的无关失败记录，目标账号与目标 IP 仍不得被挤出且表大小 <= maxEntries。
    for (int i = 0; i < maxEntries * 2; i++) {
      fakeNow.addAndGet(10L);
      limiter.recordFailure("flood_" + i, "192.0.2." + (i % 250 + 1));
      check(
          limiter.trackedAccountCount() <= maxEntries,
          "洪泛注入过程中 trackedAccountCount 必须始终 <= maxEntries");
      check(
          limiter.trackedIpCount() <= maxEntries,
          "洪泛注入过程中 trackedIpCount 必须始终 <= maxEntries");
    }
    check(
        "account temporarily locked".equals(limiter.checkLockout("victim_acct", "")),
        "注入超过 maxEntries 的无关失败记录后，目标账号必须仍保持 account temporarily locked");
    check(
        "ip temporarily locked".equals(limiter.checkLockout("", "198.51.100.99")),
        "注入超过 maxEntries 的无关失败记录后，目标 IP 必须仍保持 ip temporarily locked");

    // 验证最旧未锁定条目 filler_0 / filler_1 已被优先淘汰：再失败 2 次不应立即触发 3 次锁定。
    fakeNow.addAndGet(10L);
    limiter.recordFailure("filler_0", "");
    limiter.recordFailure("filler_0", "");
    check(
        limiter.checkLockout("filler_0", "") == null,
        "被优先淘汰的最旧未锁定条目 filler_0 重新计数 2 次后不应立即锁定");

    // 2) 全表均为活跃锁定条目时再注入新失败记录：既有锁定全部保留，新未跟踪键不插入，表大小不超过 maxEntries。
    AtomicLong fullLockNow = new AtomicLong(1_700_300_000_000L);
    int smallCap = 4;
    LoginRateLimiter fullLockedLimiter =
        new LoginRateLimiter(2, 2, 60_000L, 120_000L, smallCap, fullLockNow::get);
    for (int i = 0; i < smallCap; i++) {
      fullLockedLimiter.recordFailure("locked_" + i, "198.51.100." + (10 + i));
      fullLockNow.addAndGet(5L);
      fullLockedLimiter.recordFailure("locked_" + i, "198.51.100." + (10 + i));
      fullLockNow.addAndGet(5L);
    }
    check(fullLockedLimiter.trackedAccountCount() == smallCap, "全锁表账号数应等于 smallCap");
    check(fullLockedLimiter.trackedIpCount() == smallCap, "全锁表 IP 数应等于 smallCap");

    // 再注入全新账号与全新 IP 的多次失败，不得挤掉既有锁定且表大小严格 <= smallCap。
    for (int i = 0; i < 5; i++) {
      fullLockNow.addAndGet(5L);
      fullLockedLimiter.recordFailure("new_attacker_" + i, "203.0.113." + (50 + i));
    }
    check(
        fullLockedLimiter.trackedAccountCount() == smallCap,
        "全表均在锁定时注入新失败记录，trackedAccountCount 不得超过 maxEntries");
    check(
        fullLockedLimiter.trackedIpCount() == smallCap,
        "全表均在锁定时注入新失败记录，trackedIpCount 不得超过 maxEntries");
    for (int i = 0; i < smallCap; i++) {
      check(
          "account temporarily locked"
              .equals(fullLockedLimiter.checkLockout("locked_" + i, "")),
          "全表锁定时既有锁定账号 locked_" + i + " 必须完整保留");
      check(
          "ip temporarily locked"
              .equals(fullLockedLimiter.checkLockout("", "198.51.100." + (10 + i))),
          "全表锁定时既有锁定 IP 198.51.100." + (10 + i) + " 必须完整保留");
    }
    check(
        fullLockedLimiter.checkLockout("new_attacker_0", "203.0.113.50") == null,
        "全表锁定时被降级跳过的新键不应被错误锁定");

    // 锁定期满后，第一阶段过期清理应自动恢复可用槽位并正常追踪新失败。
    fullLockNow.addAndGet(130_000L);
    fullLockedLimiter.recordFailure("recovered_acct", "203.0.113.99");
    fullLockedLimiter.recordFailure("recovered_acct", "203.0.113.99");
    check(
        "account temporarily locked"
            .equals(fullLockedLimiter.checkLockout("recovered_acct", "")),
        "锁定期满过期清理后应恢复可用槽位并正常锁定新账号");
    check(
        fullLockedLimiter.trackedAccountCount() <= smallCap,
        "恢复槽位后 trackedAccountCount 仍 <= smallCap");

    // 3) 极小容量 maxEntries = 1 边界验证：单条在锁记录受保护且不会除零或越界。
    AtomicLong tinyNow = new AtomicLong(1_700_400_000_000L);
    LoginRateLimiter tinyLimiter = new LoginRateLimiter(1, 1, 60_000L, 60_000L, 1, tinyNow::get);
    tinyLimiter.recordFailure("only_locked", "198.51.100.1");
    tinyNow.addAndGet(10L);
    tinyLimiter.recordFailure("intruder", "198.51.100.2");
    check(tinyLimiter.trackedAccountCount() == 1, "maxEntries=1 时账号表大小不得超过 1");
    check(
        "account temporarily locked".equals(tinyLimiter.checkLockout("only_locked", "")),
        "maxEntries=1 时在锁条目不得被驱逐");
  }

  private static void testLogoffAndDisconnectSwitchTicketRevocation(Path dir) throws Exception {
    Path dbPath = dir.resolve("switch-revoke.db");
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
      try (Connection conn = gameDb.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE IF NOT EXISTS login_channel(number INTEGER, id TEXT PRIMARY KEY, title TEXT, enabled INTEGER, capacity INTEGER, min_pvp_point INTEGER, max_pvp_point INTEGER, property_id TEXT, crowded_low INTEGER, crowded_high INTEGER)");
        st.execute("CREATE TABLE IF NOT EXISTS login_protocol_config(key TEXT PRIMARY KEY, value TEXT NOT NULL, evidence TEXT NOT NULL)");
        st.execute("INSERT OR IGNORE INTO login_channel VALUES(1,'local-game','LocalGame',1,1000,0,0,'prop',100,800)");
        st.execute("INSERT OR IGNORE INTO login_protocol_config VALUES('default.channel.id','local-game','test'),('gateway.channel.id','local-login','test')");
      }
      Constructor<GameContext> ctor =
          GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      try (GameContext ctx = ctor.newInstance(config, gameDb)) {
        GameHandler handler = new GameHandler(ctx);
        try {
          // 场景 1：会话 A 预囤切频票据后发送 OP_LOGOFF，票据立即失效。
          long logoffAccId = ctx.accounts().findOrCreate("logoffTicketUser", "").id();
          EmbeddedChannel chA = new EmbeddedChannel();
          try {
            Session sA = new Session("logoff-ticket-a", chA, Stage.GAME);
            sA.account("logoffTicketUser");
            sA.accountId(logoffAccId);
            sA.identityFrameSent(true);
            ctx.sessions().add(sA);
            ctx.sessions().claimAccountOwnership(sA);

            Packet allowA = ctx.loginFrames().allowSwitchChannel(sA);
            sA.switchPending(true);
            byte[] switchBodyA = extractSwitchBody(allowA);

            handler.onPacket(sA, new Packet(OP_LOGOFF, new byte[0]));
            check(!sA.switchPending(), "OP_LOGOFF 应清除 switchPending 标记");
            Session probeA = new Session("probe-a", null, Stage.GAME);
            check(
                !ctx.loginFrames().claimSwitch(probeA, switchBodyA),
                "OP_LOGOFF 后预囤的切频票据必须立即无法 claim");
          } finally {
            chA.finishAndReleaseAll();
          }

          // 场景 2：正常切频（通过 OP_REQUEST_SWITCH_CHANNEL 标记 switchPending=true）后断开旧连接，票据仍可正常 claim。
          long switchAccId = ctx.accounts().findOrCreate("normalSwitchUser", "").id();
          EmbeddedChannel chB = new EmbeddedChannel();
          try {
            Session sB = new Session("normal-switch-b", chB, Stage.GAME);
            sB.account("normalSwitchUser");
            sB.accountId(switchAccId);
            sB.identityFrameSent(true);
            ctx.sessions().add(sB);
            ctx.sessions().claimAccountOwnership(sB);

            check(
                SessionSelectionSync.onPacket(ctx, sB, new Packet(4761, new byte[0])),
                "OP_REQUEST_SWITCH_CHANNEL 应由 SessionSelectionSync 处理");
            check(sB.switchPending(), "签发切频票据后 session.switchPending() 必须为 true");
            Packet allowB = readNextServerPacket(chB, ctx.frameCodec(), null);
            byte[] switchBodyB = extractSwitchBody(allowB);

            handler.onDisconnect(sB);
            ctx.sessions().remove(sB);
            Session probeB = new Session("probe-b", null, Stage.GAME);
            check(
                ctx.loginFrames().claimSwitch(probeB, switchBodyB),
                "正常切频断开旧连接后，新签发的切频票据必须仍可正常 claim");
          } finally {
            chB.finishAndReleaseAll();
          }

          // 场景 3：非切频异常断连（switchPending=false）应立即吊销残留票据。
          long dropAccId = ctx.accounts().findOrCreate("abnormalDropUser", "").id();
          EmbeddedChannel chC = new EmbeddedChannel();
          try {
            Session sC = new Session("abnormal-drop-c", chC, Stage.GAME);
            sC.account("abnormalDropUser");
            sC.accountId(dropAccId);
            ctx.sessions().add(sC);
            ctx.sessions().claimAccountOwnership(sC);

            Packet allowC = ctx.loginFrames().allowSwitchChannel(sC);
            byte[] switchBodyC = extractSwitchBody(allowC);
            check(!sC.switchPending(), "未进入切频等待时 switchPending 应为 false");

            handler.onDisconnect(sC);
            ctx.sessions().remove(sC);
            Session probeC = new Session("probe-c", null, Stage.GAME);
            check(
                !ctx.loginFrames().claimSwitch(probeC, switchBodyC),
                "非切频异常断连后残留票据必须立即无法 claim");
          } finally {
            chC.finishAndReleaseAll();
          }
        } finally {
          P12WaveRouter.shutdownBatchEngine(ctx.database());
        }
      }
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
        testAccountRegistryRevokeByAccount();
        testLoginRateLimiterProtectsLockedEntriesOnEviction();
        P12WaveRouter.flushBatchEngine(unitDb);
        check(
            P12WaveRouter.batchEngineFor(unitDb).errors() == 0L,
            "unitDb batchEngine errors()==0");
      } finally {
        P12WaveRouter.shutdownBatchEngine(unitDb);
      }
      testGatewayLogoffAndFairPlayCaptchaLoop(dir);
      testLogoffShutdownAndLogonFailureRevokeAndBlockPipelined(dir);
      testGatewayAuthHardening(dir);
      testLogoffAndDisconnectSwitchTicketRevocation(dir);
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

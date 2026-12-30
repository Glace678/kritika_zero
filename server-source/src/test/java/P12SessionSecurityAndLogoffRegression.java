/* 【模块职责】定向回归验证 0x841D 安全键盘无损 24 位种子、0x8A67/0xABA7 验证码挑战与风控闭环、0x67B6 死桩清理及 0x7B9C 网关确定性登出断连。
 * 【上游入口与下游输出】使用独立临时 SQLite 库与 Netty EmbeddedChannel + ConnectionHandler + GameHandler 验证全链路行为。
 * 【线程模型与不变量】测试绝不触碰真实存档库；通过可注入时钟确定性验证冷却与过期，结束后回收批处理引擎并清理临时目录。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改会话安全、验证码状态机或网关登出编排后运行本类 main。
 */

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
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
import org.jfzr.game.SessionSelectionSync;
import org.jfzr.handler.GameHandler;
import org.jfzr.net.ConnectionHandler;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.AccountRegistry;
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
      P12WaveRouter.flushBatchEngine(db);
      String stored = dao.getPreference(401, "sec_kb_seed", "");
      check(Integer.toString(intSeed).equals(stored), "0x841D wire seed must match persisted sec_kb_seed");
      distinctSeeds.add(intSeed);
    }
    check(distinctSeeds.size() >= 24, "0x841D SecureRandom seeds must have high entropy");

    Session noChar = new Session("p12-sec-nochar", null, Stage.GAME);
    noChar.account("NoChar");
    Map<String, Object> failReply =
        dispatchAndDecode(db, noChar, P12EventSessionService.OP_CREATE_SECURITY_KB, new byte[0]);
    check(((Number) failReply.get("Result")).intValue() != 0, "0x841D fails closed without characterId");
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

          handler.onPacket(liveSession, new Packet(OP_LOGOFF, new byte[0]));
          channel.runPendingTasks();

          check(liveSession.shutdownRequested(), "0x7B9C sets shutdownRequested(true)");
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
        testCaptchaStatefulLifecycle(unitDb);
        testRefreshLicenseDeadStubCleaned(unitDb);
        testAccountRegistryRevokeByAccount();
        P12WaveRouter.flushBatchEngine(unitDb);
        check(
            P12WaveRouter.batchEngineFor(unitDb).errors() == 0L,
            "unitDb batchEngine errors()==0");
      } finally {
        P12WaveRouter.shutdownBatchEngine(unitDb);
      }
      testGatewayLogoffAndFairPlayCaptchaLoop(dir);
      testLogoffAndDisconnectSwitchTicketRevocation(dir);
    } finally {
      deleteTree(dir);
    }
    System.out.println(
        "{\"p12SessionSecurityAndLogoffAssertions\":" + CHECKS.get() + ",\"status\":\"PASS\"}");
  }
}

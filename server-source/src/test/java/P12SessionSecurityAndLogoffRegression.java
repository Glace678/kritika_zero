/* 【模块职责】定向回归验证 0x841D 安全键盘无损种子、0xABA7 有状态验证码 fail-closed 校验、0x7B9C 登出关连及 0x67B6 死桩清理。
 * 【上游入口与下游输出】使用独立临时 SQLite 库调用 P12WaveRouter 与 P12EventSessionService，验证 S2C 解码字段、会话标志、异步断连及库表无孤立写入。
 * 【线程模型与不变量】测试绝不触碰真实存档库；每次用例验证 batchEngine.errors()==0 并在结束时清理临时文件与 EmbeddedChannel。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改安全键盘、验证码或安全登出逻辑后运行本类 main。
 */

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12EventSessionService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

public final class P12SessionSecurityAndLogoffRegression {
  private static final int OP_REFRESH_LICENSE_RAW = 0x67B6;
  private static final int S2C_SECURITY_KB = 0x12FF;
  private static final int S2C_VALIDATE_CAPTCHA = 0xAA4C;
  private static final int S2C_LOGOFF = 0xD925;
  private static final AtomicInteger CHECKS = new AtomicInteger();

  private P12SessionSecurityAndLogoffRegression() {}

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    CHECKS.incrementAndGet();
  }

  private static Session makeSession(String id, int charId, EmbeddedChannel channel) {
    Session session = new Session(id, channel, null);
    session.characterId(charId);
    session.account("SecTester" + charId);
    session.accountId(charId + 1000L);
    session.playerSerial(charId + 5000);
    return session;
  }

  private static Map<String, Object> dispatchReply(
      Database db, Session session, int opcode, int expectedS2c, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add);
    check(handled, "route must be handled for 0x" + Integer.toHexString(opcode));
    check(sink.size() == 1, "expected 1 reply for 0x" + Integer.toHexString(opcode));
    check(
        sink.get(0).opcode() == expectedS2c,
        "expected S2C 0x" + Integer.toHexString(expectedS2c));
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), sink.get(0).body());
  }

  private static void testSecurityKeyboardSeed(Database db) {
    Session actor = makeSession("sec-kb-session-1", 401, null);
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    Set<Integer> distinctSeeds = new HashSet<>();

    for (int index = 0; index < 20; index++) {
      Map<String, Object> reply =
          dispatchReply(
              db, actor, P12EventSessionService.OP_CREATE_SECURITY_KB, S2C_SECURITY_KB, new byte[0]);
      check(((Number) reply.get("Result")).intValue() == 0, "0x841D Result=0");
      float wireSeed = ((Number) reply.get("Seed")).floatValue();
      int intSeed = (int) wireSeed;
      int serverSeed = P12EventSessionService.currentSecurityKeyboardSeed(actor.id());
      check(intSeed >= 1 && intSeed <= 0x00FFFFFF, "0x841D seed within lossless 24-bit range");
      check((float) intSeed == wireSeed, "0x841D f32 wire seed has zero fractional rounding");
      check(intSeed == serverSeed, "0x841D wire seed exactly equals server session seed");
      distinctSeeds.add(serverSeed);
    }

    check(distinctSeeds.size() >= 15, "0x841D generates randomized non-constant seeds");
    P12WaveRouter.flushBatchEngine(db);
    check(
        dao.getPreference(401, "sec_kb_seed", "").isEmpty(),
        "0x841D does not persist stale sec_kb_seed preference");
  }

  private static void testCaptchaFailClosedAndOneTimeUse(Database db) {
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));

    // 1. Unchallenged session must fail-closed with incrementing FailCount & RemainSeconds.
    Session unchallenged = makeSession("captcha-unchallenged", 402, null);
    Map<String, Object> r1 =
        dispatchReply(
            db,
            unchallenged,
            P12EventSessionService.OP_VALIDATE_CAPTCHA,
            S2C_VALIDATE_CAPTCHA,
            RoleListBuilder.wstr("ANY"));
    check(((Number) r1.get("Result")).intValue() == 1, "unchallenged 0xABA7 Result=1");
    check(((Number) r1.get("FailCount")).intValue() == 1, "unchallenged FailCount=1");
    check(((Number) r1.get("RemainSeconds")).intValue() == 5, "unchallenged RemainSeconds=5");
    String key1 = (String) r1.get("NewCaptchaKey");
    check(key1 != null && !key1.isEmpty(), "unchallenged returns non-empty NewCaptchaKey");

    Map<String, Object> r2 =
        dispatchReply(
            db,
            unchallenged,
            P12EventSessionService.OP_VALIDATE_CAPTCHA,
            S2C_VALIDATE_CAPTCHA,
            new byte[0]);
    check(((Number) r2.get("Result")).intValue() == 1, "second unchallenged 0xABA7 Result=1");
    check(((Number) r2.get("FailCount")).intValue() == 2, "second unchallenged FailCount=2");
    check(((Number) r2.get("RemainSeconds")).intValue() == 10, "second unchallenged RemainSeconds=10");
    String key2 = (String) r2.get("NewCaptchaKey");
    check(key2 != null && !key2.isEmpty() && !key2.equals(key1), "NewCaptchaKey rotates on failure");

    // 2. Wrong answer and empty body must fail and enforce cooldown.
    Session wrongSession = makeSession("captcha-wrong", 403, null);
    String issuedWrongKey =
        P12EventSessionService.issueCaptchaChallenge(wrongSession.id(), "K7M9", 60_000L);
    check(issuedWrongKey != null && !issuedWrongKey.isEmpty(), "issued captcha key non-empty");

    Map<String, Object> emptyReply =
        dispatchReply(
            db,
            wrongSession,
            P12EventSessionService.OP_VALIDATE_CAPTCHA,
            S2C_VALIDATE_CAPTCHA,
            new byte[0]);
    check(((Number) emptyReply.get("Result")).intValue() == 1, "empty 0xABA7 rejected");
    check(((Number) emptyReply.get("FailCount")).intValue() == 1, "empty 0xABA7 FailCount=1");
    check(((Number) emptyReply.get("RemainSeconds")).intValue() == 5, "empty 0xABA7 RemainSeconds=5");

    Map<String, Object> cooldownReply =
        dispatchReply(
            db,
            wrongSession,
            P12EventSessionService.OP_VALIDATE_CAPTCHA,
            S2C_VALIDATE_CAPTCHA,
            RoleListBuilder.wstr("K7M9"));
    check(((Number) cooldownReply.get("Result")).intValue() == 1, "cooldown 0xABA7 rejected");
    check(((Number) cooldownReply.get("FailCount")).intValue() == 2, "cooldown FailCount=2");
    check(((Number) cooldownReply.get("RemainSeconds")).intValue() == 10, "cooldown RemainSeconds=10");

    // 3. Expired challenge must be rejected even with exact answer.
    Session expiredSession = makeSession("captcha-expired", 404, null);
    P12EventSessionService.issueCaptchaChallenge(expiredSession.id(), "EX99", -1_000L);
    Map<String, Object> expiredReply =
        dispatchReply(
            db,
            expiredSession,
            P12EventSessionService.OP_VALIDATE_CAPTCHA,
            S2C_VALIDATE_CAPTCHA,
            RoleListBuilder.wstr("EX99"));
    check(((Number) expiredReply.get("Result")).intValue() == 1, "expired 0xABA7 rejected");
    check(((Number) expiredReply.get("FailCount")).intValue() == 1, "expired FailCount=1");

    // 4. Valid one-time challenge succeeds once, then replay is rejected.
    Session validSession = makeSession("captcha-valid", 405, null);
    P12EventSessionService.issueCaptchaChallenge(validSession.id(), "PASS42", 60_000L);
    Map<String, Object> okReply =
        dispatchReply(
            db,
            validSession,
            P12EventSessionService.OP_VALIDATE_CAPTCHA,
            S2C_VALIDATE_CAPTCHA,
            RoleListBuilder.wstr("PASS42"));
    check(((Number) okReply.get("Result")).intValue() == 0, "valid 0xABA7 Result=0");
    check(((Number) okReply.get("FailCount")).intValue() == 0, "valid 0xABA7 FailCount=0");
    check(((Number) okReply.get("RemainSeconds")).intValue() == 0, "valid 0xABA7 RemainSeconds=0");
    check("".equals(okReply.get("NewCaptchaKey")), "valid 0xABA7 clears NewCaptchaKey");

    Map<String, Object> replayReply =
        dispatchReply(
            db,
            validSession,
            P12EventSessionService.OP_VALIDATE_CAPTCHA,
            S2C_VALIDATE_CAPTCHA,
            RoleListBuilder.wstr("PASS42"));
    check(((Number) replayReply.get("Result")).intValue() == 1, "replayed 0xABA7 rejected");
    check(((Number) replayReply.get("FailCount")).intValue() == 1, "replayed 0xABA7 FailCount=1");

    P12WaveRouter.flushBatchEngine(db);
    check(
        dao.getPreference(405, "captcha_validated", "").isEmpty(),
        "0xABA7 must never write captcha_validated preference");
  }

  private static void testLogoffAndDeadRefreshLicenseStub(Database db) {
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));

    // 1. Offline session (channel == null): marks shutdownRequested(true), returns 0xD925(0), no session_last_op.
    Session offline = makeSession("logoff-offline", 406, null);
    dispatchReply(
        db, offline, P12EventSessionService.OP_CREATE_SECURITY_KB, S2C_SECURITY_KB, new byte[0]);
    check(
        P12EventSessionService.currentSecurityKeyboardSeed(offline.id()) > 0,
        "seed recorded before logoff");
    check(!offline.shutdownRequested(), "shutdownRequested initially false");

    Map<String, Object> logoffReply =
        dispatchReply(db, offline, P12EventSessionService.OP_LOGOFF, S2C_LOGOFF, new byte[0]);
    check(((Number) logoffReply.get("Result")).intValue() == 0, "0x7B9C Result=0");
    check(offline.shutdownRequested(), "0x7B9C sets shutdownRequested(true)");
    check(
        P12EventSessionService.currentSecurityKeyboardSeed(offline.id()) == 0,
        "0x7B9C clears in-memory security keyboard seed");
    check(
        dao.getPreference(406, "session_last_op", "").isEmpty(),
        "0x7B9C must not write orphan session_last_op");

    // 2. Live EmbeddedChannel session: 0xD925 reply emits while channel is still active; pending task closes it.
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session live = makeSession("logoff-live", 407, channel);
      AtomicBoolean activeDuringReply = new AtomicBoolean(false);
      List<Packet> sink = new ArrayList<>();
      boolean handled =
          P12WaveRouter.dispatch(
              db,
              live,
              new Packet(P12EventSessionService.OP_LOGOFF, new byte[0]),
              packet -> {
                activeDuringReply.set(channel.isActive());
                sink.add(packet);
              });
      check(handled, "live 0x7B9C handled");
      check(sink.size() == 1 && sink.get(0).opcode() == S2C_LOGOFF, "live 0x7B9C emits 0xD925");
      Map<String, Object> liveDec =
          P12BinaryWireCodec.decodeReply(
              P12BinaryWireCodec.route(P12EventSessionService.OP_LOGOFF), sink.get(0).body());
      check(((Number) liveDec.get("Result")).intValue() == 0, "live 0x7B9C Result=0");
      check(live.shutdownRequested(), "live 0x7B9C sets shutdownRequested(true)");
      check(activeDuringReply.get(), "channel remains active while S2C 0xD925 is emitted");
      check(channel.isActive(), "channel close is deferred to eventLoop task");
      channel.runPendingTasks();
      check(!channel.isActive(), "eventLoop task closes channel after 0xD925 write");
    } finally {
      channel.finishAndReleaseAll();
    }

    // 3. Dead 0x67B6 branch removed: dispatching 0x67B6 must not write session_last_op.
    Session licenseSession = makeSession("license-dead-stub", 408, null);
    List<Packet> ackSink = new ArrayList<>();
    check(
        P12WaveRouter.dispatch(
            db, licenseSession, new Packet(OP_REFRESH_LICENSE_RAW, new byte[0]), ackSink::add),
        "0x67B6 stateful_ack still accepted by wire router");
    check(ackSink.isEmpty(), "0x67B6 emits no reply");
    P12WaveRouter.flushBatchEngine(db);
    check(
        dao.getPreference(408, "session_last_op", "").isEmpty(),
        "0x67B6 must not write orphan session_last_op");
  }

  private static void deleteTempDb(Path dir, Path dbPath) throws Exception {
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
    Files.deleteIfExists(dir);
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("p12-sec-logoff-");
    Path dbPath = tempDir.resolve("session_security.db");
    try (Database db = new Database(dbPath.toString())) {
      try {
        testSecurityKeyboardSeed(db);
        testCaptchaFailClosedAndOneTimeUse(db);
        testLogoffAndDeadRefreshLicenseStub(db);
        P12WaveRouter.flushBatchEngine(db);
        check(
            P12WaveRouter.batchEngineFor(db).errors() == 0L,
            "batchEngine errors()==0");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      deleteTempDb(tempDir, dbPath);
    }
    System.out.println(
        "{\"p12SessionSecurityAndLogoffAssertions\":" + CHECKS.get() + ",\"status\":\"PASS\"}");
  }
}

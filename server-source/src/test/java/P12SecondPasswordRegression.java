/* 【模块职责】定向回归验证账号级二级密码 6 条协议状态机、PBKDF2 加盐校验、防爆破锁定、冷静期重置与多表同步。
 * 【上游入口与下游输出】使用独立临时 SQLite 库调用 P12WaveRouter、P12EventSessionService 与 SessionValuesDao，校验线格式与数据库落盘。
 * 【线程模型与不变量】测试仅操作临时目录库文件，结束前校验 batchEngine.errors()==0 并清理系统属性与临时文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改二级密码状态机或 SessionValuesDao 后运行本类 main。
 */

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.SessionValuesDao;
import org.jfzr.feature.P12EventSessionService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

public final class P12SecondPasswordRegression {
  private static final AtomicInteger CHECKS = new AtomicInteger();

  private P12SecondPasswordRegression() {}

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    CHECKS.incrementAndGet();
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "query returned no rows: " + sql);
      return rs.getLong(1);
    }
  }

  private static String queryString(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "query returned no rows: " + sql);
      return rs.getString(1);
    }
  }

  private static Session makeSession(String id, long accountId, int charId) {
    Session session = new Session(id, null, null);
    session.accountId(accountId);
    session.characterId(charId);
    session.account("acc-" + accountId);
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

  private static byte[] twoWstrs(String first, String second) {
    return new PacketWriter()
        .bytes(RoleListBuilder.wstr(first))
        .bytes(RoleListBuilder.wstr(second))
        .toByteArray();
  }

  private static void seedAccountTables(Database db, long accountId) throws Exception {
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS account_secondary_password_state("
            + "account_id INTEGER PRIMARY KEY,"
            + "is_configured INTEGER NOT NULL DEFAULT 0 CHECK(is_configured IN(0,1)))");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS account_protocol_option("
            + "account_id INTEGER PRIMARY KEY,"
            + "json_value TEXT NOT NULL,"
            + "input_command_reset INTEGER NOT NULL DEFAULT 0,"
            + "source TEXT NOT NULL,"
            + "updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS account_login_profile("
            + "account_id INTEGER PRIMARY KEY,"
            + "second_password_reset TEXT)");
    exec(
        db,
        "INSERT OR REPLACE INTO account_protocol_option(account_id,json_value,source) VALUES("
            + accountId
            + ",'{\"OP\":[{\"Name\":\"Audio\",\"Value\":\"80\"},"
            + "{\"Name\":\"SecondPassword_NotUse\",\"Value\":\"true\"}]}','test')");
    exec(
        db,
        "INSERT OR REPLACE INTO account_login_profile(account_id,second_password_reset) VALUES("
            + accountId
            + ",NULL)");
  }

  private static void testInvalidAccountAndUnconfiguredGuards(Database db) {
    SessionValuesDao sessionDao = new SessionValuesDao(db);
    Session noAccount = makeSession("sess-no-acc", 0L, 101);
    Map<String, Object> createNoAcc =
        dispatchAndDecode(db, noAccount, P12EventSessionService.OP_CREATE_SECOND_PWD, RoleListBuilder.wstr("123456"));
    check(((Number) createNoAcc.get("Result")).intValue() == 1, "accountId<=0 create rejected");
    Map<String, Object> authNoAcc =
        dispatchAndDecode(db, noAccount, P12EventSessionService.OP_AUTH_SECOND_PWD, RoleListBuilder.wstr("123456"));
    check(((Number) authNoAcc.get("Result")).intValue() == 1, "accountId<=0 auth rejected");
    check(((Number) authNoAcc.get("AuthState")).intValue() == 0, "accountId<=0 AuthState=0");
    Map<String, Object> resetNoAcc =
        dispatchAndDecode(db, noAccount, P12EventSessionService.OP_RESET_SECOND_PWD, new byte[0]);
    check(Boolean.FALSE.equals(resetNoAcc.get("IsSuccess")), "accountId<=0 reset rejected");
    check(((Number) resetNoAcc.get("ResetDateTime")).longValue() == 0L, "accountId<=0 ResetDateTime=0");

    Session unconfigured = makeSession("sess-unconf", 9001L, 101);
    check(sessionDao.secondPasswordState(9001L) == 3, "unconfigured secondPasswordState==3");
    Map<String, Object> authUnconf =
        dispatchAndDecode(db, unconfigured, P12EventSessionService.OP_AUTH_SECOND_PWD, RoleListBuilder.wstr("anything"));
    check(((Number) authUnconf.get("Result")).intValue() == 1, "unconfigured 0x9E2C must reject (no bypass)");
    check(((Number) authUnconf.get("AuthState")).intValue() == 0, "unconfigured 0x9E2C AuthState=0");
    check(((Number) authUnconf.get("RetryCount")).intValue() == 0, "unconfigured 0x9E2C RetryCount=0");
    check(!P12EventSessionService.isSecondPasswordAuthenticated(unconfigured), "unconfigured session not authed");

    Map<String, Object> changeUnconf =
        dispatchAndDecode(db, unconfigured, P12EventSessionService.OP_CHANGE_SECOND_PWD, twoWstrs("old", "new"));
    check(((Number) changeUnconf.get("Result")).intValue() == 1, "unconfigured 0x85BE rejected");

    Map<String, Object> deleteUnconf =
        dispatchAndDecode(db, unconfigured, P12EventSessionService.OP_DELETE_SECOND_PWD, RoleListBuilder.wstr("123456"));
    check(((Number) deleteUnconf.get("Result")).intValue() == 1, "unconfigured 0xD30B rejected");

    Map<String, Object> resetUnconf =
        dispatchAndDecode(db, unconfigured, P12EventSessionService.OP_RESET_SECOND_PWD, new byte[0]);
    check(Boolean.FALSE.equals(resetUnconf.get("IsSuccess")), "unconfigured 0x6995 IsSuccess=false");
    check(((Number) resetUnconf.get("ResetDateTime")).longValue() == 0L, "unconfigured 0x6995 ResetDateTime=0");

    Map<String, Object> completeUnconf =
        dispatchAndDecode(db, unconfigured, P12EventSessionService.OP_DELETE_SECOND_PWD_RESET, new byte[0]);
    check(Boolean.FALSE.equals(completeUnconf.get("IsSuccess")), "unconfigured 0x3B22 IsSuccess=false");
    check(((Number) completeUnconf.get("OldSecondPasswordState")).intValue() == 3, "unconfigured 0x3B22 state=3");
    check(((Number) completeUnconf.get("OldSecondPasswordResetDateTime")).longValue() == 0L, "unconfigured 0x3B22 resetTime=0");
  }

  private static void testCreateAuthChangeLockoutAndDelete(Database db) throws Exception {
    long accountId = 9001L;
    SessionValuesDao sessionDao = new SessionValuesDao(db);
    Session charA = makeSession("sess-char-a", accountId, 201);
    Session charB = makeSession("sess-char-b", accountId, 202);

    // Blank password creation rejected.
    Map<String, Object> blankCreate =
        dispatchAndDecode(db, charA, P12EventSessionService.OP_CREATE_SECOND_PWD, RoleListBuilder.wstr("   "));
    check(((Number) blankCreate.get("Result")).intValue() == 1, "blank 0x22E7 rejected");
    check(sessionDao.secondPasswordState(accountId) == 3, "blank 0x22E7 keeps state=3");

    // Valid creation succeeds and syncs state + protocol option.
    Map<String, Object> okCreate =
        dispatchAndDecode(db, charA, P12EventSessionService.OP_CREATE_SECOND_PWD, RoleListBuilder.wstr("654321"));
    check(((Number) okCreate.get("Result")).intValue() == 0, "valid 0x22E7 Result=0");
    check(sessionDao.secondPasswordState(accountId) == 0, "created secondPasswordState==0");

    String optAfterCreate =
        queryString(db, "SELECT json_value FROM account_protocol_option WHERE account_id=" + accountId);
    check(!optAfterCreate.contains("SecondPassword_NotUse"), "create removes SecondPassword_NotUse");

    String salt1 =
        queryString(db, "SELECT salt_b64 FROM account_secondary_password_credential WHERE account_id=" + accountId);
    String hash1 =
        queryString(db, "SELECT hash_b64 FROM account_secondary_password_credential WHERE account_id=" + accountId);
    check(Base64.getDecoder().decode(salt1).length == 16, "PBKDF2 salt is 16 bytes");
    check(Base64.getDecoder().decode(hash1).length == 32, "PBKDF2 hash is 256 bits");

    P12WaveStateDao waveDao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    check(waveDao.getPreference(201, "second_pwd_hash", "").isEmpty(), "must not write to p12_player_preferences");

    // Duplicate create rejected without altering salt/hash.
    Map<String, Object> dupCreate =
        dispatchAndDecode(db, charA, P12EventSessionService.OP_CREATE_SECOND_PWD, RoleListBuilder.wstr("999999"));
    check(((Number) dupCreate.get("Result")).intValue() == 1, "duplicate 0x22E7 rejected");
    check(
        hash1.equals(
            queryString(db, "SELECT hash_b64 FROM account_secondary_password_credential WHERE account_id=" + accountId)),
        "duplicate 0x22E7 preserves existing hash");

    // Cross-character auth on same account succeeds.
    Map<String, Object> authCharB =
        dispatchAndDecode(db, charB, P12EventSessionService.OP_AUTH_SECOND_PWD, RoleListBuilder.wstr("654321"));
    check(((Number) authCharB.get("Result")).intValue() == 0, "cross-character 0x9E2C Result=0");
    check(((Number) authCharB.get("AuthState")).intValue() == 1, "cross-character 0x9E2C AuthState=1");
    check(((Number) authCharB.get("RetryCount")).intValue() == 0, "cross-character 0x9E2C RetryCount=0");
    check(P12EventSessionService.isSecondPasswordAuthenticated(charB), "session marked authenticated");

    // Blank new password on 0x85BE rejected without modifying hash.
    Map<String, Object> blankChange =
        dispatchAndDecode(db, charA, P12EventSessionService.OP_CHANGE_SECOND_PWD, twoWstrs("654321", "  "));
    check(((Number) blankChange.get("Result")).intValue() == 1, "blank new password 0x85BE rejected");
    check(
        hash1.equals(
            queryString(db, "SELECT hash_b64 FROM account_secondary_password_credential WHERE account_id=" + accountId)),
        "blank new password 0x85BE preserves hash");

    // Consecutive wrong attempts increment RetryCount and trigger lockout at maxRetries=3.
    System.setProperty("jfzr.secondPassword.maxRetries", "3");
    System.setProperty("jfzr.secondPassword.lockMs", "60000");
    Map<String, Object> bad1 =
        dispatchAndDecode(db, charA, P12EventSessionService.OP_AUTH_SECOND_PWD, RoleListBuilder.wstr("000001"));
    check(((Number) bad1.get("Result")).intValue() == 1 && ((Number) bad1.get("RetryCount")).intValue() == 1, "wrong #1 RetryCount=1");
    Map<String, Object> bad2 =
        dispatchAndDecode(db, charA, P12EventSessionService.OP_CHANGE_SECOND_PWD, twoWstrs("000002", "111222"));
    check(((Number) bad2.get("Result")).intValue() == 1 && ((Number) bad2.get("RetryCount")).intValue() == 2, "wrong #2 via 0x85BE RetryCount=2");
    Map<String, Object> bad3 =
        dispatchAndDecode(db, charA, P12EventSessionService.OP_AUTH_SECOND_PWD, RoleListBuilder.wstr("000003"));
    check(((Number) bad3.get("Result")).intValue() == 1 && ((Number) bad3.get("RetryCount")).intValue() == 3, "wrong #3 RetryCount=3");

    // Even the correct password must be rejected while locked.
    Map<String, Object> lockedAuth =
        dispatchAndDecode(db, charA, P12EventSessionService.OP_AUTH_SECOND_PWD, RoleListBuilder.wstr("654321"));
    check(((Number) lockedAuth.get("Result")).intValue() == 1, "locked account rejects correct password");
    check(((Number) lockedAuth.get("AuthState")).intValue() == 0, "locked AuthState=0");
    check(((Number) lockedAuth.get("RetryCount")).intValue() == 3, "locked keeps RetryCount=3");

    // Expire lock window and verify valid change re-salts and resets RetryCount.
    exec(db, "UPDATE account_secondary_password_credential SET locked_until_ms=0 WHERE account_id=" + accountId);
    Map<String, Object> changeOk =
        dispatchAndDecode(db, charA, P12EventSessionService.OP_CHANGE_SECOND_PWD, twoWstrs("654321", "888999"));
    check(((Number) changeOk.get("Result")).intValue() == 0, "valid 0x85BE Result=0");
    check(((Number) changeOk.get("RetryCount")).intValue() == 0, "valid 0x85BE resets RetryCount=0");

    String salt2 =
        queryString(db, "SELECT salt_b64 FROM account_secondary_password_credential WHERE account_id=" + accountId);
    String hash2 =
        queryString(db, "SELECT hash_b64 FROM account_secondary_password_credential WHERE account_id=" + accountId);
    check(!salt1.equals(salt2), "change password generates fresh random salt");
    check(!hash1.equals(hash2), "change password updates hash");

    Map<String, Object> oldPwdAfterChange =
        dispatchAndDecode(db, charB, P12EventSessionService.OP_AUTH_SECOND_PWD, RoleListBuilder.wstr("654321"));
    check(((Number) oldPwdAfterChange.get("Result")).intValue() == 1, "old password rejected after change");
    Map<String, Object> newPwdAfterChange =
        dispatchAndDecode(db, charB, P12EventSessionService.OP_AUTH_SECOND_PWD, RoleListBuilder.wstr("888999"));
    check(((Number) newPwdAfterChange.get("Result")).intValue() == 0, "new password accepted after change");

    // Verify 0xD30B overrides contain only RetryCount and Result (no stray AuthState).
    Map<String, Object> directDelOverrides = new HashMap<>();
    P12EventSessionService.handleWave5(
        waveDao,
        202,
        charB,
        "SessionSystem",
        new Packet(P12EventSessionService.OP_DELETE_SECOND_PWD, RoleListBuilder.wstr("888999")),
        directDelOverrides);
    check(!directDelOverrides.containsKey("AuthState"), "0xD30B must not inject AuthState");
    check(((Number) directDelOverrides.get("Result")).intValue() == 0, "0xD30B valid Result=0");
    check(((Number) directDelOverrides.get("RetryCount")).intValue() == 0, "0xD30B valid RetryCount=0");
    check(sessionDao.secondPasswordState(accountId) == 3, "deleted secondPasswordState==3");
    check(!P12EventSessionService.isSecondPasswordAuthenticated(charB), "delete clears session auth");
    String optAfterDelete =
        queryString(db, "SELECT json_value FROM account_protocol_option WHERE account_id=" + accountId);
    check(optAfterDelete.contains("SecondPassword_NotUse"), "delete restores SecondPassword_NotUse");
  }

  private static void testResetAndCooldownFlow(Database db) throws Exception {
    long accountId = 9001L;
    SessionValuesDao sessionDao = new SessionValuesDao(db);
    Session actor = makeSession("sess-reset", accountId, 203);
    P12WaveStateDao waveDao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));

    // Re-create password for reset flow.
    Map<String, Object> created =
        dispatchAndDecode(db, actor, P12EventSessionService.OP_CREATE_SECOND_PWD, RoleListBuilder.wstr("246810"));
    check(((Number) created.get("Result")).intValue() == 0, "re-create 0x22E7 Result=0");
    check(sessionDao.secondPasswordState(accountId) == 0, "re-created state==0");

    // 0x3B22 before any 0x6995 request must fail and retain password.
    Map<String, Object> prematureNoReq =
        dispatchAndDecode(db, actor, P12EventSessionService.OP_DELETE_SECOND_PWD_RESET, new byte[0]);
    check(Boolean.FALSE.equals(prematureNoReq.get("IsSuccess")), "0x3B22 without 0x6995 fails");
    check(((Number) prematureNoReq.get("OldSecondPasswordState")).intValue() == 1, "0x3B22 without req state=1");
    check(((Number) prematureNoReq.get("OldSecondPasswordResetDateTime")).longValue() == 0L, "0x3B22 without req time=0");

    // 0x6995 with 60s cooldown: must NOT clear password, must not inject OldSecondPasswordState, must return non-zero ResetDateTime.
    System.setProperty("jfzr.secondPassword.resetCooldownMs", "60000");
    Map<String, Object> directResetOverrides = new HashMap<>();
    P12EventSessionService.handleWave5(
        waveDao,
        203,
        actor,
        "SessionSystem",
        new Packet(P12EventSessionService.OP_RESET_SECOND_PWD, new byte[0]),
        directResetOverrides);
    check(!directResetOverrides.containsKey("OldSecondPasswordState"), "0x6995 must not inject OldSecondPasswordState");
    check(Boolean.TRUE.equals(directResetOverrides.get("IsSuccess")), "0x6995 IsSuccess=true");
    long effectiveAt = ((Number) directResetOverrides.get("ResetDateTime")).longValue();
    check(effectiveAt > 0L, "0x6995 returns non-zero ResetDateTime");

    String profileReset =
        queryString(db, "SELECT second_password_reset FROM account_login_profile WHERE account_id=" + accountId);
    check(profileReset != null && !profileReset.isBlank(), "0x6995 syncs account_login_profile.second_password_reset");

    // Existing password must STILL work after 0x6995!
    Map<String, Object> authAfterReq =
        dispatchAndDecode(db, actor, P12EventSessionService.OP_AUTH_SECOND_PWD, RoleListBuilder.wstr("246810"));
    check(((Number) authAfterReq.get("Result")).intValue() == 0, "0x6995 does not clear password");

    // 0x3B22 while cooldown active must reject and return effectiveAt.
    Map<String, Object> earlyComplete =
        dispatchAndDecode(db, actor, P12EventSessionService.OP_DELETE_SECOND_PWD_RESET, new byte[0]);
    check(Boolean.FALSE.equals(earlyComplete.get("IsSuccess")), "0x3B22 before cooldown IsSuccess=false");
    check(((Number) earlyComplete.get("OldSecondPasswordState")).intValue() == 1, "0x3B22 before cooldown state=1");
    check(
        ((Number) earlyComplete.get("OldSecondPasswordResetDateTime")).longValue() == effectiveAt,
        "0x3B22 before cooldown returns scheduled ResetDateTime");
    check(sessionDao.secondPasswordState(accountId) == 0, "0x3B22 before cooldown keeps state=0");

    // Simulate cooldown expiry and complete reset via 0x3B22.
    long pastEffective = System.currentTimeMillis() - 1000L;
    exec(
        db,
        "UPDATE account_secondary_password_credential SET reset_effective_at_ms="
            + pastEffective
            + " WHERE account_id="
            + accountId);
    Map<String, Object> doneComplete =
        dispatchAndDecode(db, actor, P12EventSessionService.OP_DELETE_SECOND_PWD_RESET, new byte[0]);
    check(Boolean.TRUE.equals(doneComplete.get("IsSuccess")), "0x3B22 after cooldown IsSuccess=true");
    check(((Number) doneComplete.get("OldSecondPasswordState")).intValue() == 0, "0x3B22 after cooldown state=0");
    check(
        ((Number) doneComplete.get("OldSecondPasswordResetDateTime")).longValue() == pastEffective,
        "0x3B22 after cooldown returns effectiveAt");
    check(sessionDao.secondPasswordState(accountId) == 3, "0x3B22 after cooldown restores state=3");
    check(
        queryLong(db, "SELECT count(*) FROM account_secondary_password_credential WHERE account_id=" + accountId) == 0L,
        "0x3B22 after cooldown deletes credential row");
    check(
        queryString(db, "SELECT COALESCE(second_password_reset,'') FROM account_login_profile WHERE account_id=" + accountId)
            .isEmpty(),
        "0x3B22 clears account_login_profile.second_password_reset");
    String optAfterReset =
        queryString(db, "SELECT json_value FROM account_protocol_option WHERE account_id=" + accountId);
    check(optAfterReset.contains("SecondPassword_NotUse"), "0x3B22 restores SecondPassword_NotUse");

    // Auth after reset completion must fail (no empty-store bypass).
    Map<String, Object> authAfterReset =
        dispatchAndDecode(db, actor, P12EventSessionService.OP_AUTH_SECOND_PWD, RoleListBuilder.wstr("246810"));
    check(((Number) authAfterReset.get("Result")).intValue() == 1, "auth rejected after reset completion");
  }

  private static void deleteTempDb(Path dir, Path dbPath) throws Exception {
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
    Files.deleteIfExists(dir);
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("p12-second-pwd-");
    Path dbPath = dir.resolve("second_pwd.db");
    try (Database db = new Database(dbPath.toString())) {
      try {
        seedAccountTables(db, 9001L);
        testInvalidAccountAndUnconfiguredGuards(db);
        testCreateAuthChangeLockoutAndDelete(db);
        testResetAndCooldownFlow(db);
        P12WaveRouter.flushBatchEngine(db);
        check(
            P12WaveRouter.batchEngineFor(db).errors() == 0L,
            "batchEngine errors()==0");
      } finally {
        System.clearProperty("jfzr.secondPassword.maxRetries");
        System.clearProperty("jfzr.secondPassword.lockMs");
        System.clearProperty("jfzr.secondPassword.resetCooldownMs");
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      deleteTempDb(dir, dbPath);
    }
    System.out.println("{\"p12SecondPasswordAssertions\":" + CHECKS.get() + ",\"status\":\"PASS\"}");
  }
}

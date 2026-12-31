/* 【模块职责】只读实弹打靶验证 L053 二级密码基线缺口与 L053_SecondPasswordGateGuard 门禁防线胶囊。
 * 【上游入口与下游输出】独立 main 入口运行于临时 SQLite 库，验证 SessionValuesDao、Session 与 L053_SecondPasswordGateGuard。
 * 【线程模型与不变量】单线程隔离临时目录，不触碰生产库，退出时在 finally 清理全部临时文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后以 JDK 21 javac 编译并运行，全部用例 PASS 方可交付。
 */

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Comparator;
import java.util.stream.Stream;
import org.jfzr.data.Database;
import org.jfzr.data.dao.SessionValuesDao;
import org.jfzr.data.dao.SessionValuesDao.SecondPasswordOutcome;
import org.jfzr.redteam.guards.L053_SecondPasswordGateGuard;
import org.jfzr.redteam.guards.L053_SecondPasswordGateGuard.GateDecision;
import org.jfzr.redteam.guards.L053_SecondPasswordGateGuard.Reason;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L053_SecondPasswordGateBypassTest {
  private static final long BASE_NOW_MS = 1_760_000_000_000L;
  private static final long ACCOUNT_UNCONFIGURED = 1001L;
  private static final long ACCOUNT_CONFIGURED = 1002L;
  private static final long ACCOUNT_LOCKED = 1003L;
  private static final String VALID_SECOND_PWD = "246810";
  private static final String WRONG_SECOND_PWD = "000000";

  private L053_SecondPasswordGateBypassTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l053-second-password-gate-");
    Path dbPath = tempDir.resolve("l053_target.db");
    Path emptyDbPath = tempDir.resolve("l053_empty.db");
    try (Database db = new Database(dbPath.toString());
        Database emptyDb = new Database(emptyDbPath.toString())) {
      SessionValuesDao dao = new SessionValuesDao(db);
      SessionValuesDao emptyDao = new SessionValuesDao(emptyDb);

      runPhase1BaselineExploitProbe(db, dao);
      runPhase2Case1UnconfiguredAllowed(emptyDb, emptyDao, db, dao);
      runPhase2Case2ConfiguredUnauthenticatedDenied(db, dao);
      runPhase2Case3LockoutWindowForceDenied(db, dao);
      runPhase2Case4AuthenticatedAllowed(db, dao);
      runPhase2Case5RevokedSessionResetAndDenied(db, dao);
      runPhase2FailClosedEdgeCases(db, dao);

      System.out.println("[L053] ALL PASS (只读打靶段 + 防线胶囊5组核心用例 + fail-closed边界用例)");
    } finally {
      cleanupDirectory(tempDir);
    }
  }

  private static void runPhase1BaselineExploitProbe(Database db, SessionValuesDao dao)
      throws Exception {
    SecondPasswordOutcome created = dao.createSecondPassword(ACCOUNT_LOCKED, VALID_SECOND_PWD);
    check(created.success(), "创建测试账号二级密码应成功");
    check(
        dao.secondPasswordState(ACCOUNT_LOCKED)
            == SessionValuesDao.SECOND_PASSWORD_STATE_CONFIGURED,
        "创建后 secondPasswordState 应为 CONFIGURED(0)");

    for (int i = 1; i <= SessionValuesDao.SECOND_PASSWORD_MAX_FAILURES; i++) {
      SecondPasswordOutcome failed =
          dao.authenticateSecondPassword(ACCOUNT_LOCKED, WRONG_SECOND_PWD, BASE_NOW_MS + i * 1000L);
      check(!failed.success(), "第 " + i + " 次错误二级密码应失败");
      check(failed.retryCount() == i, "第 " + i + " 次失败计数应递增为 " + i);
    }

    long lockProbeTime = BASE_NOW_MS + 10_000L;
    long lockedUntilMs = readLockedUntilMs(db, ACCOUNT_LOCKED);
    long expectedLockUntil =
        BASE_NOW_MS
            + SessionValuesDao.SECOND_PASSWORD_MAX_FAILURES * 1000L
            + SessionValuesDao.DEFAULT_SECOND_PASSWORD_LOCKOUT_MS;
    check(
        lockedUntilMs == expectedLockUntil,
        "5次失败后 locked_until_ms 应精确落库30分钟锁定窗口");

    SecondPasswordOutcome blockedEvenIfCorrect =
        dao.authenticateSecondPassword(ACCOUNT_LOCKED, VALID_SECOND_PWD, lockProbeTime);
    check(!blockedEvenIfCorrect.success(), "30分钟锁定期内即便输入正确密码也必须被 DAO 拒绝");

    Session bypassSession = newSession("probe-bypass", ACCOUNT_LOCKED);
    check(
        !bypassSession.secondPasswordAuthenticated(),
        "未经过 0x9E2C 的新会话 secondPasswordAuthenticated 默认为 false（基线主链路未接线前无门禁读取）");
    System.out.println(
        "[L053][Phase1-只读打靶段] PASS: 已确认 5 次失败触发 30 分钟锁定落库(locked_until_ms="
            + lockedUntilMs
            + ")，且基线会话未认证标记默认为 false");
  }

  private static void runPhase2Case1UnconfiguredAllowed(
      Database emptyDb, SessionValuesDao emptyDao, Database db, SessionValuesDao dao) {
    Session emptyTableSession = newSession("case1-no-table", ACCOUNT_UNCONFIGURED);
    GateDecision noTableDecision =
        L053_SecondPasswordGateGuard.evaluateGate(
            emptyDao, emptyTableSession, ACCOUNT_UNCONFIGURED, "SelectPlayer", BASE_NOW_MS);
    check(noTableDecision.allowed(), "表不存在时未配置账号应放行");
    check(
        noTableDecision.reason() == Reason.ALLOWED_NOT_CONFIGURED,
        "表不存在放行原因应为 ALLOWED_NOT_CONFIGURED");

    Session unconfiguredSession = newSession("case1-unconfigured", ACCOUNT_UNCONFIGURED);
    GateDecision noRowDecision =
        L053_SecondPasswordGateGuard.evaluateGate(
            dao, unconfiguredSession, ACCOUNT_UNCONFIGURED, "SelectPlayer", BASE_NOW_MS);
    check(noRowDecision.allowed(), "未配置二级密码账号应放行");
    check(
        noRowDecision.reason() == Reason.ALLOWED_NOT_CONFIGURED,
        "无记录放行原因应为 ALLOWED_NOT_CONFIGURED");
    check(
        L053_SecondPasswordGateGuard.requireAuthenticated(
            db, unconfiguredSession, ACCOUNT_UNCONFIGURED, "CreatePlayer", BASE_NOW_MS),
        "Database 重载下未配置账号应放行");
    System.out.println("[L053][Case1-未配置二级密码放行] PASS: " + noRowDecision.auditMessage());
  }

  private static void runPhase2Case2ConfiguredUnauthenticatedDenied(
      Database db, SessionValuesDao dao) {
    SecondPasswordOutcome created = dao.createSecondPassword(ACCOUNT_CONFIGURED, VALID_SECOND_PWD);
    check(created.success(), "配置 ACCOUNT_CONFIGURED 二级密码应成功");

    Session unauthSession = newSession("case2-unauth", ACCOUNT_CONFIGURED);
    GateDecision decision =
        L053_SecondPasswordGateGuard.evaluateGate(
            dao, unauthSession, ACCOUNT_CONFIGURED, "SelectPlayer", BASE_NOW_MS);
    check(!decision.allowed(), "已配置二级密码且未通过 0x9E2C 时必须拦截");
    check(
        decision.reason() == Reason.DENIED_UNAUTHENTICATED,
        "拒绝原因应为 DENIED_UNAUTHENTICATED");
    check(
        decision.auditMessage().contains("SelectPlayer")
            && decision.auditMessage().contains(String.valueOf(ACCOUNT_CONFIGURED)),
        "审计消息应包含动作名与账号ID");
    check(
        !L053_SecondPasswordGateGuard.requireAuthenticated(
            db, unauthSession, ACCOUNT_CONFIGURED, "DeletePlayer", BASE_NOW_MS),
        "requireAuthenticated 应拒绝未认证删角请求");
    System.out.println("[L053][Case2-已配置未验拦截] PASS: " + decision.auditMessage());
  }

  private static void runPhase2Case3LockoutWindowForceDenied(Database db, SessionValuesDao dao) {
    long duringLockMs = BASE_NOW_MS + 60_000L;
    Session unauthLocked = newSession("case3-locked-unauth", ACCOUNT_LOCKED);
    GateDecision unauthDecision =
        L053_SecondPasswordGateGuard.evaluateGate(
            dao, unauthLocked, ACCOUNT_LOCKED, "SelectPlayer", duringLockMs);
    check(!unauthDecision.allowed(), "锁定期内未认证会话必须拒绝");
    check(
        unauthDecision.reason() == Reason.DENIED_LOCKED_OUT,
        "锁定期拒绝原因应为 DENIED_LOCKED_OUT");
    check(unauthDecision.lockedUntilMs() > duringLockMs, "拒绝结论应携带锁定截止时间");

    Session forgedAuthLocked = newSession("case3-locked-forged", ACCOUNT_LOCKED);
    forgedAuthLocked.secondPasswordAuthenticated(true);
    GateDecision forgedDecision =
        L053_SecondPasswordGateGuard.evaluateGate(
            db, forgedAuthLocked, ACCOUNT_LOCKED, "DeletePlayer", duringLockMs);
    check(!forgedDecision.allowed(), "锁定期内即使伪造 secondPasswordAuthenticated(true) 也必须拒绝");
    check(
        forgedDecision.reason() == Reason.DENIED_LOCKED_OUT,
        "锁定期伪造置位拒绝原因仍应为 DENIED_LOCKED_OUT");
    System.out.println("[L053][Case3-30分钟锁定期强制拒绝] PASS: " + forgedDecision.auditMessage());
  }

  private static void runPhase2Case4AuthenticatedAllowed(Database db, SessionValuesDao dao) {
    long authNowMs = BASE_NOW_MS + 20_000L;
    SecondPasswordOutcome authOutcome =
        dao.authenticateSecondPassword(ACCOUNT_CONFIGURED, VALID_SECOND_PWD, authNowMs);
    check(authOutcome.success(), "输入正确二级密码通过 0x9E2C 校验应成功");

    Session authedSession = newSession("case4-authed", ACCOUNT_CONFIGURED);
    authedSession.secondPasswordAuthenticated(true);

    GateDecision decision =
        L053_SecondPasswordGateGuard.evaluateGate(
            dao, authedSession, ACCOUNT_CONFIGURED, "SelectPlayer", authNowMs);
    check(decision.allowed(), "通过 0x9E2C 验密并置位后应放行");
    check(
        decision.reason() == Reason.ALLOWED_AUTHENTICATED,
        "放行原因应为 ALLOWED_AUTHENTICATED");
    check(
        L053_SecondPasswordGateGuard.requireAuthenticated(
            db, authedSession, ACCOUNT_CONFIGURED, "RestorePlayer", authNowMs),
        "Database 重载下已认证会话应放行");
    System.out.println("[L053][Case4-0x9E2C验密后放行] PASS: " + decision.auditMessage());
  }

  private static void runPhase2Case5RevokedSessionResetAndDenied(
      Database db, SessionValuesDao dao) {
    long nowMs = BASE_NOW_MS + 30_000L;
    Session session = newSession("case5-revoke", ACCOUNT_CONFIGURED);
    session.secondPasswordAuthenticated(true);
    check(
        L053_SecondPasswordGateGuard.requireAuthenticated(
            dao, session, ACCOUNT_CONFIGURED, "SelectPlayer", nowMs),
        "revoke 前已认证会话应放行");

    session.revoke();
    check(session.isRevoked(), "revoke() 后 isRevoked() 应为 true");
    check(!session.secondPasswordAuthenticated(), "revoke() 后认证标记应自动归零为 false");

    GateDecision afterRevoke =
        L053_SecondPasswordGateGuard.evaluateGate(
            db, session, ACCOUNT_CONFIGURED, "SelectPlayer", nowMs);
    check(!afterRevoke.allowed(), "revoke() 后会话必须重新被拦截");
    check(
        afterRevoke.reason() == Reason.DENIED_REVOKED_SESSION,
        "revoke() 后拒绝原因应为 DENIED_REVOKED_SESSION");
    System.out.println("[L053][Case5-revoke后归零重拦] PASS: " + afterRevoke.auditMessage());
  }

  private static void runPhase2FailClosedEdgeCases(Database db, SessionValuesDao dao) {
    GateDecision nullSession =
        L053_SecondPasswordGateGuard.evaluateGate(
            dao, null, ACCOUNT_CONFIGURED, "SelectPlayer", BASE_NOW_MS);
    check(
        !nullSession.allowed() && nullSession.reason() == Reason.DENIED_NULL_SESSION,
        "空会话应 fail-closed 拒绝");

    Session validSession = newSession("edge-invalid-account", ACCOUNT_CONFIGURED);
    validSession.secondPasswordAuthenticated(true);
    GateDecision badAccount =
        L053_SecondPasswordGateGuard.evaluateGate(
            dao, validSession, 0L, "SelectPlayer", BASE_NOW_MS);
    check(
        !badAccount.allowed() && badAccount.reason() == Reason.DENIED_INVALID_ACCOUNT,
        "accountId<=0 应 fail-closed 拒绝");

    GateDecision crossAccount =
        L053_SecondPasswordGateGuard.evaluateGate(
            dao, validSession, ACCOUNT_UNCONFIGURED, "SelectPlayer", BASE_NOW_MS);
    check(
        !crossAccount.allowed() && crossAccount.reason() == Reason.DENIED_INVALID_ACCOUNT,
        "会话绑定账号与目标账号不一致时应 fail-closed 拒绝");

    GateDecision nullStore =
        L053_SecondPasswordGateGuard.evaluateGate(
            (SessionValuesDao) null, validSession, ACCOUNT_CONFIGURED, "SelectPlayer", BASE_NOW_MS);
    check(
        !nullStore.allowed() && nullStore.reason() == Reason.DENIED_UNAVAILABLE_STORE,
        "空 DAO 应 fail-closed 拒绝");

    GateDecision nullDb =
        L053_SecondPasswordGateGuard.evaluateGate(
            (Database) null, validSession, ACCOUNT_CONFIGURED, "SelectPlayer", BASE_NOW_MS);
    check(
        !nullDb.allowed() && nullDb.reason() == Reason.DENIED_UNAVAILABLE_STORE,
        "空 Database 应 fail-closed 拒绝");

    System.out.println("[L053][Edge-fail-closed边界用例] PASS: 空会话/无效账号/跨账号/空存储均默认拒绝");
  }

  private static Session newSession(String id, long accountId) {
    Session session = new Session(id, null, Stage.GAME);
    session.account("acc_" + accountId);
    session.accountId(accountId);
    return session;
  }

  private static long readLockedUntilMs(Database db, long accountId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement query =
            conn.prepareStatement(
                "SELECT locked_until_ms FROM account_secondary_password_state WHERE account_id=?")) {
      query.setLong(1, accountId);
      try (ResultSet rows = query.executeQuery()) {
        check(rows.next(), "应存在 account_secondary_password_state 行");
        return rows.getLong(1);
      }
    }
  }

  private static void check(boolean condition, String detail) {
    if (!condition) {
      throw new AssertionError("L053 断言失败: " + detail);
    }
  }

  private static void cleanupDirectory(Path dir) {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (Stream<Path> walk = Files.walk(dir)) {
      walk.sorted(Comparator.reverseOrder())
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (Exception ignored) {
                  // 临时目录尽力清理
                }
              });
    } catch (Exception ignored) {
      // 临时目录尽力清理
    }
  }
}

/* 【模块职责】单元测试 L054_CaptchaGateGuard 的账号级挂起态、白名单判定、TTL 续锁、3 次失败风控上报与正常玩家核销。
 * 【上游入口与下游输出】直接驱动 L054_CaptchaGateGuard 公开契约并结合临时 SQLite 库验证 SessionObservations 联动。
 * 【线程模型与不变量】通过可注入时钟确定性推进 TTL 与冷却窗口，不触碰真实数据库，结束后清空静态状态与临时目录。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 L054_CaptchaGateGuard 后运行本类 main，确认 0 断言失败。
 */

package org.jfzr.redteam.guards;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.SessionObservations;
import org.jfzr.feature.P12EventSessionService;
import org.jfzr.redteam.guards.L054_CaptchaGateGuard.Action;
import org.jfzr.redteam.guards.L054_CaptchaGateGuard.FailureOutcome;
import org.jfzr.redteam.guards.L054_CaptchaGateGuard.GateDecision;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L054_CaptchaGateGuardTest {
  private static final int OP_SMUGGLE_RAID_LIST = 0xA177;
  private static final int OP_SMUGGLE_SEC_KB = 0x841D;
  private static final int OP_SMUGGLE_ECONOMY = 0xD247;
  private static final int OP_SMUGGLE_HUD = 0xDEDD;
  private static final AtomicInteger CHECKS = new AtomicInteger();

  private L054_CaptchaGateGuardTest() {}

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    CHECKS.incrementAndGet();
  }

  private static Session sessionOf(long accountId, int charId, String account) {
    Session session = new Session("guard-test-" + accountId + "-" + charId, null, Stage.GAME);
    session.accountId(accountId);
    session.characterId(charId);
    session.account(account);
    return session;
  }

  private static void testWhitelistAndBusinessBlocking() {
    AtomicLong clock = new AtomicLong(1_700_000_000_000L);
    L054_CaptchaGateGuard.setClockForTest(clock::get);
    L054_CaptchaGateGuard.clearAllForTest();
    try {
      Session session = sessionOf(2001L, 301, "guardUser1");
      check(!L054_CaptchaGateGuard.isPending(session), "fresh session not pending");
      check(
          L054_CaptchaGateGuard.evaluate(session, OP_SMUGGLE_RAID_LIST).action()
              == Action.ALLOW_NO_PENDING,
          "fresh session allows business packet");

      L054_CaptchaGateGuard.registerPending(session);
      check(L054_CaptchaGateGuard.isPending(session), "registered session is pending");
      check(L054_CaptchaGateGuard.isPendingAccount(2001L), "registered accountId is pending");

      int[] allowedOps = {
        L054_CaptchaGateGuard.OP_ALIVE,
        L054_CaptchaGateGuard.OP_REQUEST_SERVER_TIME,
        L054_CaptchaGateGuard.OP_LOGOFF,
        L054_CaptchaGateGuard.OP_SHUTDOWN,
        L054_CaptchaGateGuard.OP_VALIDATE_CAPTCHA,
        L054_CaptchaGateGuard.OP_ISSUE_CAPTCHA
      };
      for (int op : allowedOps) {
        GateDecision decision = L054_CaptchaGateGuard.evaluate(session, op);
        check(decision.allowed(), "whitelisted opcode allowed: 0x" + Integer.toHexString(op));
        check(decision.action() == Action.ALLOW_WHITELISTED, "action is ALLOW_WHITELISTED");
      }

      int[] blockedOps = {
        OP_SMUGGLE_RAID_LIST, OP_SMUGGLE_SEC_KB, OP_SMUGGLE_ECONOMY, OP_SMUGGLE_HUD, 0x8CAF, 0xE3BC
      };
      for (int op : blockedOps) {
        GateDecision decision = L054_CaptchaGateGuard.evaluate(session, op);
        check(!decision.allowed(), "business opcode blocked: 0x" + Integer.toHexString(op));
        check(decision.action() == Action.BLOCK_PENDING_CAPTCHA, "action is BLOCK_PENDING_CAPTCHA");
      }
    } finally {
      L054_CaptchaGateGuard.setClockForTest(null);
      L054_CaptchaGateGuard.clearAllForTest();
    }
  }

  private static void testAccountScopedCharacterSwitch() {
    AtomicLong clock = new AtomicLong(1_700_000_100_000L);
    L054_CaptchaGateGuard.setClockForTest(clock::get);
    L054_CaptchaGateGuard.clearAllForTest();
    try {
      Session char1 = sessionOf(3001L, 401, "altSwitcher");
      Session char2 = sessionOf(3001L, 402, "altSwitcher");
      Session otherAcc = sessionOf(3002L, 403, "cleanPlayer");

      L054_CaptchaGateGuard.registerPending(char1);
      check(L054_CaptchaGateGuard.isPending(char2), "same account char2 inherits pending state");
      check(
          L054_CaptchaGateGuard.blockIfPending(char2, OP_SMUGGLE_RAID_LIST),
          "char2 blocked for 0xA177");
      check(
          L054_CaptchaGateGuard.blockIfPending(char2, OP_SMUGGLE_SEC_KB),
          "char2 blocked for 0x841D");
      check(
          L054_CaptchaGateGuard.blockIfPending(char2, OP_SMUGGLE_ECONOMY),
          "char2 blocked for 0xD247");
      check(!L054_CaptchaGateGuard.isPending(otherAcc), "other account unaffected");
      check(
          !L054_CaptchaGateGuard.blockIfPending(otherAcc, OP_SMUGGLE_RAID_LIST),
          "other account allowed for 0xA177");
    } finally {
      L054_CaptchaGateGuard.setClockForTest(null);
      L054_CaptchaGateGuard.clearAllForTest();
    }
  }

  private static void testTtlExpiryRenewalForHighRisk() {
    AtomicLong clock = new AtomicLong(1_700_000_200_000L);
    L054_CaptchaGateGuard.setClockForTest(clock::get);
    L054_CaptchaGateGuard.clearAllForTest();
    AtomicInteger reissueCalls = new AtomicInteger();
    L054_CaptchaGateGuard.setReissueCallbackForTest(ignored -> reissueCalls.incrementAndGet());
    try {
      Session highRisk = sessionOf(4001L, 501, "ttlEscaper");
      L054_CaptchaGateGuard.registerPending(highRisk);

      // Advance past 5-minute TTL without solving captcha.
      clock.addAndGet(L054_CaptchaGateGuard.DEFAULT_CHALLENGE_TTL_MS + 1_000L);
      check(L054_CaptchaGateGuard.isPending(highRisk), "high-risk remains pending after TTL");

      GateDecision decision = L054_CaptchaGateGuard.evaluate(highRisk, OP_SMUGGLE_ECONOMY);
      check(!decision.allowed(), "high-risk still blocked after 5m TTL");
      check(
          decision.action() == Action.BLOCK_EXPIRED_REISSUE_REQUIRED,
          "expired high-risk returns BLOCK_EXPIRED_REISSUE_REQUIRED");
      check(decision.reissueChallenge(), "expired high-risk requests challenge reissue");
      check(reissueCalls.get() == 1, "reissue callback invoked once");
      check(L054_CaptchaGateGuard.reissueCount(highRisk) == 1, "reissueCount incremented to 1");

      // Whitelisted heartbeat/logoff/validate still allowed during renewed window.
      check(
          L054_CaptchaGateGuard.evaluate(highRisk, L054_CaptchaGateGuard.OP_ALIVE).allowed(),
          "0x0A45 Alive allowed after TTL renewal");
      check(
          L054_CaptchaGateGuard.evaluate(highRisk, L054_CaptchaGateGuard.OP_VALIDATE_CAPTCHA)
              .allowed(),
          "0xABA7 ValidateCaptcha allowed after TTL renewal");
    } finally {
      L054_CaptchaGateGuard.setClockForTest(null);
      L054_CaptchaGateGuard.clearAllForTest();
    }
  }

  private static void testThreeFailuresTriggerCooldownAndFairPlay(Database db) {
    AtomicLong clock = new AtomicLong(1_700_000_300_000L);
    L054_CaptchaGateGuard.setClockForTest(clock::get);
    L054_CaptchaGateGuard.clearAllForTest();
    AtomicReference<String> callbackAccount = new AtomicReference<>();
    AtomicInteger callbackFails = new AtomicInteger();
    L054_CaptchaGateGuard.setFailureCallbackForTest(
        (accKey, charId, fails, untilMs) -> {
          callbackAccount.set(accKey);
          callbackFails.set(fails);
        });
    try {
      Session brute = sessionOf(5001L, 601, "captchaBrute");
      L054_CaptchaGateGuard.registerPending(brute);
      long obsBefore = SessionObservations.revision(db);

      FailureOutcome f1 = L054_CaptchaGateGuard.onCaptchaFailed(db, brute);
      check(f1.failCount() == 1 && !f1.cooldownTriggered() && !f1.riskReported(), "1st fail");
      FailureOutcome f2 = L054_CaptchaGateGuard.onCaptchaFailed(db, brute);
      check(f2.failCount() == 2 && !f2.cooldownTriggered() && !f2.riskReported(), "2nd fail");
      FailureOutcome f3 = L054_CaptchaGateGuard.onCaptchaFailed(db, brute);
      check(f3.failCount() == 3, "3rd fail count=3");
      check(f3.cooldownTriggered(), "3rd fail triggers cooldown");
      check(f3.cooldownRemainMs() == L054_CaptchaGateGuard.COOLDOWN_MS, "cooldown 30s");
      check(f3.riskReported(), "3rd fail reports risk");
      check("aid:5001".equals(callbackAccount.get()), "callback received account key");
      check(callbackFails.get() == 3, "callback received failCount=3");

      long obsAfter = SessionObservations.revision(db);
      check(obsAfter == obsBefore + 1L, "FairPlay SessionObservations incremented on 3rd failure");

      GateDecision duringCooldown = L054_CaptchaGateGuard.evaluate(brute, OP_SMUGGLE_HUD);
      check(!duringCooldown.allowed(), "business packet blocked during cooldown");
      check(
          duringCooldown.action() == Action.BLOCK_COOLDOWN_ACTIVE,
          "cooldown returns BLOCK_COOLDOWN_ACTIVE");
    } finally {
      L054_CaptchaGateGuard.setClockForTest(null);
      L054_CaptchaGateGuard.clearAllForTest();
    }
  }

  private static void testNormalPlayerZeroFalsePositives(Database db) {
    AtomicLong clock = new AtomicLong(1_700_000_400_000L);
    L054_CaptchaGateGuard.setClockForTest(clock::get);
    L054_CaptchaGateGuard.clearAllForTest();
    try {
      Session normal = sessionOf(6001L, 701, "normalHero");
      FairPlayReportBridge.recordGeometryViolation(db, normal);
      L054_CaptchaGateGuard.onCaptchaIssued(normal);
      check(FairPlayReportBridge.isHighRisk(normal), "FairPlay highRisk set before solve");
      check(L054_CaptchaGateGuard.blockIfPending(normal, OP_SMUGGLE_RAID_LIST), "blocked before");

      // Player solves captcha once via whitelisted 0xABA7.
      check(
          !L054_CaptchaGateGuard.blockIfPending(
              normal, P12EventSessionService.OP_VALIDATE_CAPTCHA),
          "0xABA7 allowed for normal player");
      L054_CaptchaGateGuard.onCaptchaValidated(normal);

      check(!L054_CaptchaGateGuard.isPending(normal), "pending cleared immediately");
      check(!FairPlayReportBridge.isHighRisk(normal), "FairPlay highRisk cleared immediately");
      check(
          !L054_CaptchaGateGuard.blockIfPending(normal, OP_SMUGGLE_RAID_LIST),
          "0xA177 restored immediately");
      check(
          !L054_CaptchaGateGuard.blockIfPending(normal, OP_SMUGGLE_SEC_KB),
          "0x841D restored immediately");
      check(
          !L054_CaptchaGateGuard.blockIfPending(normal, OP_SMUGGLE_ECONOMY),
          "0xD247 restored immediately");
    } finally {
      FairPlayReportBridge.clear(sessionOf(6001L, 701, "normalHero"));
      L054_CaptchaGateGuard.setClockForTest(null);
      L054_CaptchaGateGuard.clearAllForTest();
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l054-guard-unit-");
    try (Database db = new Database(dir.resolve("guard.db").toString())) {
      testWhitelistAndBusinessBlocking();
      testAccountScopedCharacterSwitch();
      testTtlExpiryRenewalForHighRisk();
      testThreeFailuresTriggerCooldownAndFairPlay(db);
      testNormalPlayerZeroFalsePositives(db);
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
        "{\"l054CaptchaGateGuardUnitAssertions\":" + CHECKS.get() + ",\"status\":\"PASS\"}");
  }
}

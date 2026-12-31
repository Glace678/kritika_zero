/* 【模块职责】提供账号级验证码挂起态门控、高风险 TTL 续锁重发、3 次错答 FairPlay 升级与已注册操作码自检。
 * 【上游入口与下游输出】复用 L054_CaptchaGateGuard 契约，供 GameHandler.dispatchTarget 与 P12SessionCaptchaStore 次日接线及靶场调用。
 * 【线程模型与不变量】所有状态托管于 L054_CaptchaGateGuard 账号级线程安全索引；未注册操作码自检 fail-fast 杜绝假阳性。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改门控或自检逻辑后运行 L054_CaptchaSmugglingMatrixTest 与 build.py。
 */

package org.jfzr.redteam.guards;

import java.util.function.Consumer;
import java.util.function.LongSupplier;
import org.jfzr.data.Database;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.redteam.guards.L054_CaptchaGateGuard.Action;
import org.jfzr.redteam.guards.L054_CaptchaGateGuard.FailureOutcome;
import org.jfzr.redteam.guards.L054_CaptchaGateGuard.FailureRiskCallback;
import org.jfzr.redteam.guards.L054_CaptchaGateGuard.GateDecision;
import org.jfzr.session.Session;

/**
 * Account-scoped captcha gate facade and registered-opcode calibration guard (L054).
 *
 * <p>Extends the {@link L054_CaptchaGateGuard} contract with explicit {@link P12BinaryWireCodec}
 * registration self-checks so smuggling probes cannot report false positives on unregistered opcodes
 * such as {@code 0xD247}.
 */
public final class L054_CaptchaAccountGateGuard {
  public static final int OP_ALIVE = L054_CaptchaGateGuard.OP_ALIVE;
  public static final int OP_LOGOFF = L054_CaptchaGateGuard.OP_LOGOFF;
  public static final int OP_ISSUE_CAPTCHA = L054_CaptchaGateGuard.OP_ISSUE_CAPTCHA;
  public static final int OP_REQUEST_SERVER_TIME = L054_CaptchaGateGuard.OP_REQUEST_SERVER_TIME;
  public static final int OP_VALIDATE_CAPTCHA = L054_CaptchaGateGuard.OP_VALIDATE_CAPTCHA;
  public static final int OP_SHUTDOWN = L054_CaptchaGateGuard.OP_SHUTDOWN;

  public static final int OP_RAID_LIST = 0xA177;
  public static final int OP_SECURITY_KEYBOARD = 0x841D;
  public static final int OP_CASH_EXCHANGE_MY_LIST = P12EconomyService.OP_CASH_EXCHANGE_MY_LIST;

  public static final long DEFAULT_CHALLENGE_TTL_MS =
      L054_CaptchaGateGuard.DEFAULT_CHALLENGE_TTL_MS;
  public static final int MAX_FAILURES_BEFORE_COOLDOWN =
      L054_CaptchaGateGuard.MAX_FAILURES_BEFORE_COOLDOWN;
  public static final long COOLDOWN_MS = L054_CaptchaGateGuard.COOLDOWN_MS;

  private L054_CaptchaAccountGateGuard() {}

  public static void setClockForTest(LongSupplier customClock) {
    L054_CaptchaGateGuard.setClockForTest(customClock);
  }

  public static void setFailureCallbackForTest(FailureRiskCallback callback) {
    L054_CaptchaGateGuard.setFailureCallbackForTest(callback);
  }

  public static void setReissueCallbackForTest(Consumer<Session> callback) {
    L054_CaptchaGateGuard.setReissueCallbackForTest(callback);
  }

  public static void clearAllForTest() {
    L054_CaptchaGateGuard.clearAllForTest();
  }

  public static boolean isWhitelistedWhilePending(int opcode) {
    return L054_CaptchaGateGuard.isWhitelistedWhilePending(opcode);
  }

  public static boolean isRegisteredP12Opcode(int opcode) {
    return P12BinaryWireCodec.route(opcode) != null;
  }

  public static P12BinaryWireCodec.RouteSchema requireRegisteredP12Opcode(int opcode) {
    P12BinaryWireCodec.RouteSchema schema = P12BinaryWireCodec.route(opcode);
    if (schema == null) {
      throw new IllegalArgumentException(
          "Unregistered P12 opcode cannot be used as smuggling probe: 0x"
              + Integer.toHexString(opcode).toUpperCase());
    }
    return schema;
  }

  public static void requireAllRegisteredP12Opcodes(int... opcodes) {
    if (opcodes == null || opcodes.length == 0) {
      throw new IllegalArgumentException("At least one opcode must be provided");
    }
    for (int opcode : opcodes) {
      requireRegisteredP12Opcode(opcode);
    }
  }

  public static void registerPending(Session session) {
    L054_CaptchaGateGuard.registerPending(session);
  }

  public static void registerPending(Session session, long ttlMs) {
    L054_CaptchaGateGuard.registerPending(session, ttlMs);
  }

  public static void registerPending(long accountId, int characterId, boolean highRisk) {
    L054_CaptchaGateGuard.registerPending(accountId, characterId, highRisk);
  }

  public static void registerPending(
      long accountId, int characterId, boolean highRisk, long ttlMs) {
    L054_CaptchaGateGuard.registerPending(accountId, characterId, highRisk, ttlMs);
  }

  public static void onCaptchaIssued(Session session) {
    L054_CaptchaGateGuard.onCaptchaIssued(session);
  }

  public static boolean completeVerification(Session session) {
    return L054_CaptchaGateGuard.completeVerification(session);
  }

  public static boolean clearPendingAccount(long accountId) {
    return L054_CaptchaGateGuard.clearPendingAccount(accountId);
  }

  public static void onCaptchaValidated(Session session) {
    L054_CaptchaGateGuard.onCaptchaValidated(session);
  }

  public static boolean isPending(Session session) {
    return L054_CaptchaGateGuard.isPending(session);
  }

  public static boolean isPendingAccount(long accountId) {
    return L054_CaptchaGateGuard.isPendingAccount(accountId);
  }

  public static boolean shouldBlock(Session session, int opcode) {
    return L054_CaptchaGateGuard.shouldBlock(session, opcode);
  }

  public static boolean blockIfPending(Session session, int opcode) {
    return L054_CaptchaGateGuard.blockIfPending(session, opcode);
  }

  public static GateDecision evaluate(Session session, int opcode) {
    return L054_CaptchaGateGuard.evaluate(session, opcode);
  }

  public static boolean isExpiredReissueRequired(GateDecision decision) {
    return decision != null
        && !decision.allowed()
        && decision.action() == Action.BLOCK_EXPIRED_REISSUE_REQUIRED
        && decision.reissueChallenge();
  }

  public static FailureOutcome onCaptchaFailed(Database db, Session session) {
    return L054_CaptchaGateGuard.onCaptchaFailed(db, session);
  }

  public static FailureOutcome recordFailure(
      Database db, Session session, FailureRiskCallback callback) {
    return L054_CaptchaGateGuard.recordFailure(db, session, callback);
  }

  public static int failCount(Session session) {
    return L054_CaptchaGateGuard.failCount(session);
  }

  public static int reissueCount(Session session) {
    return L054_CaptchaGateGuard.reissueCount(session);
  }
}

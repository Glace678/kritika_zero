/* 【模块职责】封装账号级验证码挂起态门控、协议白名单判定、高风险 TTL 续锁及连续答错 FairPlay 风控联动。
 * 【上游入口与下游输出】供次日 GameHandler.dispatchTarget 与 P12SessionCaptchaStore 单行接线，联动 FairPlayReportBridge、FairPlayRiskRegistry 与 SessionObservations。
 * 【线程模型与不变量】ConcurrentHashMap 按账号键隔离，单账号状态同步串行更新；有界淘汰防内存膨胀，高风险挂起态过期不自动放行。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改白名单或状态机后运行 L054_CaptchaGateGuardTest、CaptchaBypassFuzzTest 与 P12SessionSecurityAndLogoffRegression。
 */

package org.jfzr.redteam.guards;

import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.FairPlayRiskRegistry;
import org.jfzr.fairplay.SessionObservations;
import org.jfzr.fairplay.Signal;
import org.jfzr.feature.P12EventSessionService;
import org.jfzr.session.Session;

/**
 * Zero-conflict drop-in captcha gate guard capsule (L054).
 *
 * <p>Enforces account-scoped pending captcha gating across character switches, preserves essential
 * protocol keepalive/logoff/captcha opcodes, renews lock and requests challenge reissue when a
 * high-risk challenge exceeds its 5-minute TTL, and escalates 3 consecutive wrong answers into
 * cooldown plus FairPlay risk observations.
 */
public final class L054_CaptchaGateGuard {
  public static final int OP_ALIVE = 0x0A45;
  public static final int OP_LOGOFF = 0x7B9C;
  public static final int OP_ISSUE_CAPTCHA = P12EventSessionService.OP_ISSUE_CAPTCHA;
  public static final int OP_REQUEST_SERVER_TIME = 0xAA5B;
  public static final int OP_VALIDATE_CAPTCHA = P12EventSessionService.OP_VALIDATE_CAPTCHA;
  public static final int OP_SHUTDOWN = 0xE349;

  public static final long DEFAULT_CHALLENGE_TTL_MS = 5L * 60L * 1000L;
  public static final int MAX_FAILURES_BEFORE_COOLDOWN = 3;
  public static final long COOLDOWN_MS = 30_000L;

  private static final int MAX_TRACKED_ACCOUNTS = 16_384;
  private static final int CAPTCHA_FAILURE_SIGNAL_WEIGHT = 85;
  private static final ConcurrentHashMap<String, AccountCaptchaState> PENDING =
      new ConcurrentHashMap<>();
  private static volatile LongSupplier clockMs = System::currentTimeMillis;
  private static volatile FailureRiskCallback globalFailureCallback;
  private static volatile Consumer<Session> globalReissueCallback;

  public enum Action {
    ALLOW_NO_PENDING,
    ALLOW_WHITELISTED,
    BLOCK_PENDING_CAPTCHA,
    BLOCK_EXPIRED_REISSUE_REQUIRED,
    BLOCK_COOLDOWN_ACTIVE
  }

  public record GateDecision(
      boolean allowed, Action action, String reason, boolean reissueChallenge) {}

  public record FailureOutcome(
      int failCount, boolean cooldownTriggered, long cooldownRemainMs, boolean riskReported) {}

  @FunctionalInterface
  public interface FailureRiskCallback {
    void onFailureThresholdReached(
        String accountKey, int characterId, int failCount, long cooldownUntilMs);
  }

  private static final class AccountCaptchaState {
    long expiresAtMs;
    long ttlMs;
    int failCount;
    long cooldownUntilMs;
    boolean highRisk;
    int reissueCount;
    int lastCharacterId;
  }

  private L054_CaptchaGateGuard() {}

  public static void setClockForTest(LongSupplier customClock) {
    clockMs = customClock == null ? System::currentTimeMillis : customClock;
  }

  public static void setFailureCallbackForTest(FailureRiskCallback callback) {
    globalFailureCallback = callback;
  }

  public static void setReissueCallbackForTest(Consumer<Session> callback) {
    globalReissueCallback = callback;
  }

  public static void clearAllForTest() {
    PENDING.clear();
    globalFailureCallback = null;
    globalReissueCallback = null;
  }

  public static boolean isWhitelistedWhilePending(int opcode) {
    return switch (opcode) {
      case OP_ALIVE,
          OP_REQUEST_SERVER_TIME,
          OP_LOGOFF,
          OP_SHUTDOWN,
          OP_VALIDATE_CAPTCHA,
          OP_ISSUE_CAPTCHA ->
          true;
      default -> false;
    };
  }

  public static void registerPending(Session session) {
    registerPending(session, DEFAULT_CHALLENGE_TTL_MS);
  }

  public static void registerPending(Session session, long ttlMs) {
    String key = accountKey(session);
    if (key == null) {
      return;
    }
    int charId = session.characterId();
    registerKey(key, charId, true, ttlMs, true);
  }

  public static void registerPending(long accountId, int characterId, boolean highRisk) {
    registerPending(accountId, characterId, highRisk, DEFAULT_CHALLENGE_TTL_MS);
  }

  public static void registerPending(
      long accountId, int characterId, boolean highRisk, long ttlMs) {
    if (accountId <= 0L) {
      return;
    }
    registerKey("aid:" + accountId, characterId, true, ttlMs, highRisk);
  }

  public static void onCaptchaIssued(Session session) {
    registerPending(session, DEFAULT_CHALLENGE_TTL_MS);
  }

  public static boolean completeVerification(Session session) {
    if (session == null) {
      return false;
    }
    String key = accountKey(session);
    boolean removed = key != null && PENDING.remove(key) != null;
    FairPlayReportBridge.clearHighRisk(session);
    return removed;
  }

  public static boolean clearPendingAccount(long accountId) {
    if (accountId <= 0L) {
      return false;
    }
    return PENDING.remove("aid:" + accountId) != null;
  }

  public static void onCaptchaValidated(Session session) {
    completeVerification(session);
  }

  public static boolean isPending(Session session) {
    if (session == null) {
      return false;
    }
    String key = accountKey(session);
    if (key != null && hasActiveOrHighRiskEntry(key, session)) {
      return true;
    }
    return FairPlayReportBridge.isHighRisk(session)
        || P12EventSessionService.hasPendingCaptcha(session.characterId());
  }

  public static boolean isPendingAccount(long accountId) {
    if (accountId <= 0L) {
      return false;
    }
    return hasActiveOrHighRiskEntry("aid:" + accountId, null);
  }

  public static boolean shouldBlock(Session session, int opcode) {
    return !evaluate(session, opcode).allowed();
  }

  public static boolean blockIfPending(Session session, int opcode) {
    return shouldBlock(session, opcode);
  }

  public static GateDecision evaluate(Session session, int opcode) {
    if (session == null) {
      return new GateDecision(true, Action.ALLOW_NO_PENDING, "no_session", false);
    }
    String key = accountKey(session);
    AccountCaptchaState state = key == null ? null : PENDING.get(key);
    boolean externalPending =
        FairPlayReportBridge.isHighRisk(session)
            || P12EventSessionService.hasPendingCaptcha(session.characterId());
    if (state == null && !externalPending) {
      return new GateDecision(true, Action.ALLOW_NO_PENDING, "no_pending_captcha", false);
    }
    if (isWhitelistedWhilePending(opcode)) {
      return new GateDecision(true, Action.ALLOW_WHITELISTED, "whitelisted_opcode", false);
    }
    if (state == null) {
      return new GateDecision(
          false, Action.BLOCK_PENDING_CAPTCHA, "external_high_risk_or_pending", false);
    }
    return evaluateTrackedState(key, state, session);
  }

  public static FailureOutcome recordFailure(Session session) {
    return recordFailure(null, session, globalFailureCallback);
  }

  public static FailureOutcome onCaptchaFailed(Database db, Session session) {
    return recordFailure(db, session, globalFailureCallback);
  }

  public static FailureOutcome recordFailure(
      Database db, Session session, FailureRiskCallback callback) {
    String key = accountKey(session);
    if (key == null) {
      return new FailureOutcome(0, false, 0L, false);
    }
    long now = clockMs.getAsLong();
    AccountCaptchaState state = ensureState(key, session, now);
    int fails;
    boolean triggered;
    long cooldownUntil;
    synchronized (state) {
      state.failCount++;
      state.highRisk = true;
      state.expiresAtMs = now + state.ttlMs;
      fails = state.failCount;
      triggered = fails >= MAX_FAILURES_BEFORE_COOLDOWN;
      if (triggered) {
        state.cooldownUntilMs = now + COOLDOWN_MS;
      }
      cooldownUntil = state.cooldownUntilMs;
    }
    boolean reported = false;
    if (triggered) {
      reported = dispatchFailureRisk(db, session, key, fails, cooldownUntil, callback);
    }
    long remainMs = triggered ? Math.max(0L, cooldownUntil - now) : 0L;
    return new FailureOutcome(fails, triggered, remainMs, reported);
  }

  public static int failCount(Session session) {
    String key = accountKey(session);
    AccountCaptchaState state = key == null ? null : PENDING.get(key);
    if (state == null) {
      return 0;
    }
    synchronized (state) {
      return state.failCount;
    }
  }

  public static int reissueCount(Session session) {
    String key = accountKey(session);
    AccountCaptchaState state = key == null ? null : PENDING.get(key);
    if (state == null) {
      return 0;
    }
    synchronized (state) {
      return state.reissueCount;
    }
  }

  private static GateDecision evaluateTrackedState(
      String key, AccountCaptchaState state, Session session) {
    long now = clockMs.getAsLong();
    boolean sessionHighRisk = FairPlayReportBridge.isHighRisk(session);
    boolean triggerReissue = false;
    GateDecision decision;
    synchronized (state) {
      if (session.characterId() > 0) {
        state.lastCharacterId = session.characterId();
      }
      if (now < state.cooldownUntilMs) {
        decision =
            new GateDecision(false, Action.BLOCK_COOLDOWN_ACTIVE, "captcha_cooldown_active", false);
      } else if (now > state.expiresAtMs) {
        if (state.highRisk || sessionHighRisk) {
          state.highRisk = true;
          state.expiresAtMs = now + state.ttlMs;
          state.reissueCount++;
          triggerReissue = true;
          decision =
              new GateDecision(
                  false, Action.BLOCK_EXPIRED_REISSUE_REQUIRED, "ttl_expired_reissue", true);
        } else {
          PENDING.remove(key, state);
          decision = new GateDecision(true, Action.ALLOW_NO_PENDING, "ttl_expired_low_risk", false);
        }
      } else {
        decision =
            new GateDecision(false, Action.BLOCK_PENDING_CAPTCHA, "captcha_pending", false);
      }
    }
    if (triggerReissue) {
      invokeReissueCallback(session);
    }
    return decision;
  }

  private static boolean dispatchFailureRisk(
      Database db,
      Session session,
      String accountKey,
      int failCount,
      long cooldownUntilMs,
      FailureRiskCallback callback) {
    boolean reported = false;
    int charId = session == null ? 0 : session.characterId();
    FailureRiskCallback activeCallback = callback != null ? callback : globalFailureCallback;
    if (activeCallback != null) {
      activeCallback.onFailureThresholdReached(accountKey, charId, failCount, cooldownUntilMs);
      reported = true;
    }
    if (db != null) {
      reportFairPlayObservation(db, session, accountKey, charId, failCount);
      reported = true;
    }
    return reported;
  }

  private static void reportFairPlayObservation(
      Database db, Session session, String accountKey, int charId, int failCount) {
    String accountName = session == null ? accountKey : session.account();
    long owner = charId > 0 ? charId : 1L;
    FairPlayEnforcementEngine engine =
        FairPlayRiskRegistry.engineFor(
            db, accountName, owner, FairPlayEnforcementEngine.Policy.standard());
    Signal signal =
        new Signal(
            Signal.Kind.RATE,
            CAPTCHA_FAILURE_SIGNAL_WEIGHT,
            failCount,
            MAX_FAILURES_BEFORE_COOLDOWN,
            false);
    FairPlayEnforcementEngine.Decision decision =
        engine.assessMonotonic(owner, clockMs.getAsLong(), signal);
    SessionObservations.add(db, decision);
  }

  private static void invokeReissueCallback(Session session) {
    Consumer<Session> callback = globalReissueCallback;
    if (callback != null && session != null) {
      callback.accept(session);
    }
  }

  private static boolean hasActiveOrHighRiskEntry(String key, Session session) {
    AccountCaptchaState state = PENDING.get(key);
    if (state == null) {
      return false;
    }
    long now = clockMs.getAsLong();
    boolean sessionHighRisk = session != null && FairPlayReportBridge.isHighRisk(session);
    synchronized (state) {
      return now <= state.expiresAtMs || state.highRisk || sessionHighRisk;
    }
  }

  private static AccountCaptchaState ensureState(String key, Session session, long now) {
    evictIfOversized(now);
    return PENDING.computeIfAbsent(
        key,
        ignored -> {
          AccountCaptchaState created = new AccountCaptchaState();
          created.ttlMs = DEFAULT_CHALLENGE_TTL_MS;
          created.expiresAtMs = now + DEFAULT_CHALLENGE_TTL_MS;
          created.highRisk = true;
          created.lastCharacterId = session == null ? 0 : session.characterId();
          return created;
        });
  }

  private static void registerKey(
      String key, int characterId, boolean resetCounters, long ttlMs, boolean highRisk) {
    long now = clockMs.getAsLong();
    long effectiveTtl = ttlMs > 0L ? ttlMs : DEFAULT_CHALLENGE_TTL_MS;
    evictIfOversized(now);
    AccountCaptchaState state =
        PENDING.computeIfAbsent(key, ignored -> new AccountCaptchaState());
    synchronized (state) {
      state.ttlMs = effectiveTtl;
      state.expiresAtMs = now + effectiveTtl;
      state.highRisk = highRisk;
      state.lastCharacterId = characterId;
      if (resetCounters) {
        state.failCount = 0;
        state.cooldownUntilMs = 0L;
      }
    }
  }

  static String accountKey(Session session) {
    if (session == null) {
      return null;
    }
    if (session.accountId() > 0L) {
      return "aid:" + session.accountId();
    }
    String account = session.account();
    if (account != null && !account.isBlank()) {
      return "acc:" + account.trim().toLowerCase(Locale.ROOT);
    }
    if (session.characterId() > 0) {
      return "char:" + session.characterId();
    }
    return null;
  }

  private static void evictIfOversized(long now) {
    if (PENDING.size() < MAX_TRACKED_ACCOUNTS) {
      return;
    }
    PENDING.entrySet().removeIf(entry -> isEvictable(entry.getValue(), now));
  }

  private static boolean isEvictable(AccountCaptchaState state, long now) {
    synchronized (state) {
      return !state.highRisk && now > state.expiresAtMs && now >= state.cooldownUntilMs;
    }
  }
}

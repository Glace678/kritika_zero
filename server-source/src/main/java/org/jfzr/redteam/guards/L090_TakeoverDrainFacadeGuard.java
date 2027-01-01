// 【模块职责】提供适配 R4 同步/异步顶号交接与经济所有权门禁的 L090 排空接线门面胶囊。
// 【上游入口与下游输出】供 GameHandler.claimAccountSession/finishHandoverOnNewLoop/dispatchTarget 与 EconomySession.owner 单行接线；底层复用 L090_InflightWriteDrainGuard。
// 【线程模型与不变量】严格遵守 writeLock->accountLock->detachLock 全局锁序，禁止读锁重入写锁；陈旧已撤销会话的异步交接回调幂等放行清理且绝不误撤销新主会话。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更排空超时、开关或交接逻辑后须复跑 L090_InflightDrainWiringContractTest 与 DualLoginReconnectRaceTest。
package org.jfzr.redteam.guards;

import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;

public final class L090_TakeoverDrainFacadeGuard {
  public static final String ENABLED_PROPERTY = L090_InflightWriteDrainGuard.ENABLED_PROPERTY;
  public static final String TIMEOUT_MS_PROPERTY = L090_InflightWriteDrainGuard.TIMEOUT_MS_PROPERTY;
  public static final long DEFAULT_DRAIN_TIMEOUT_MS =
      L090_InflightWriteDrainGuard.DEFAULT_DRAIN_TIMEOUT_MS;

  private static final AtomicLong SYNC_CLAIM_COUNT = new AtomicLong();
  private static final AtomicLong ASYNC_HANDOVER_COUNT = new AtomicLong();
  private static final AtomicLong STALE_HANDOVER_SKIP_COUNT = new AtomicLong();
  private static final AtomicLong ECONOMY_REJECTION_COUNT = new AtomicLong();

  private L090_TakeoverDrainFacadeGuard() {}

  @FunctionalInterface
  public interface CheckedDispatchAction {
    void run() throws Exception;
  }

  public static boolean isEnabled() {
    return L090_InflightWriteDrainGuard.isEnabled();
  }

  public static long configuredDrainTimeoutMs() {
    return L090_InflightWriteDrainGuard.configuredDrainTimeoutMs();
  }

  public static int trackedBarrierCount() {
    return L090_InflightWriteDrainGuard.trackedBarrierCount();
  }

  public static int activeInflightCount(String account) {
    return L090_InflightWriteDrainGuard.activeInflightCount(account);
  }

  public static long drainTimeoutAlerts() {
    return L090_InflightWriteDrainGuard.drainTimeoutAlerts();
  }

  public static long syncClaimCount() {
    return SYNC_CLAIM_COUNT.get();
  }

  public static long asyncHandoverCount() {
    return ASYNC_HANDOVER_COUNT.get();
  }

  public static long staleHandoverSkipCount() {
    return STALE_HANDOVER_SKIP_COUNT.get();
  }

  public static long economyRejectionCount() {
    return ECONOMY_REJECTION_COUNT.get();
  }

  public static boolean executeGuardedDispatchUnchecked(
      SessionManager sessions, Session session, Runnable action) {
    return L090_InflightWriteDrainGuard.withInflightReadLock(sessions, session, action);
  }

  public static boolean executeGuardedDispatch(
      SessionManager sessions, Session session, CheckedDispatchAction action) throws Exception {
    if (action == null || session == null) {
      return false;
    }
    Exception[] checkedFailure = new Exception[1];
    boolean executed =
        L090_InflightWriteDrainGuard.withInflightReadLock(
            sessions,
            session,
            () -> {
              try {
                action.run();
              } catch (RuntimeException ex) {
                throw ex;
              } catch (Exception ex) {
                checkedFailure[0] = ex;
              }
            });
    if (checkedFailure[0] != null) {
      throw checkedFailure[0];
    }
    return executed;
  }

  public static boolean drainBeforeSyncClaim(
      SessionManager sessions,
      String account,
      Session newSession,
      BooleanSupplier claimCriticalSection) {
    return drainBeforeSyncClaim(
        sessions, account, newSession, configuredDrainTimeoutMs(), claimCriticalSection);
  }

  public static boolean drainBeforeSyncClaim(
      SessionManager sessions,
      String account,
      Session newSession,
      long timeoutMs,
      BooleanSupplier claimCriticalSection) {
    if (claimCriticalSection == null) {
      return false;
    }
    if (newSession != null && newSession.isRevoked()) {
      STALE_HANDOVER_SKIP_COUNT.incrementAndGet();
      return claimCriticalSection.getAsBoolean();
    }
    SYNC_CLAIM_COUNT.incrementAndGet();
    Session previousOwner = resolvePreviousOwner(sessions, account, newSession);
    boolean[] claimResult = new boolean[1];
    L090_InflightWriteDrainGuard.drainAndTakeover(
        sessions,
        account,
        previousOwner,
        newSession,
        timeoutMs,
        () -> claimResult[0] = claimCriticalSection.getAsBoolean());
    return claimResult[0];
  }

  public static boolean drainBeforeSyncClaim(
      SessionManager sessions, String account, Session newSession, Runnable claimCriticalSection) {
    return drainBeforeSyncClaim(
        sessions, account, newSession, configuredDrainTimeoutMs(), claimCriticalSection);
  }

  public static boolean drainBeforeSyncClaim(
      SessionManager sessions,
      String account,
      Session newSession,
      long timeoutMs,
      Runnable claimCriticalSection) {
    if (claimCriticalSection == null) {
      return true;
    }
    if (newSession != null && newSession.isRevoked()) {
      STALE_HANDOVER_SKIP_COUNT.incrementAndGet();
      claimCriticalSection.run();
      return false;
    }
    SYNC_CLAIM_COUNT.incrementAndGet();
    Session previousOwner = resolvePreviousOwner(sessions, account, newSession);
    return L090_InflightWriteDrainGuard.drainAndTakeover(
        sessions, account, previousOwner, newSession, timeoutMs, claimCriticalSection);
  }

  public static boolean drainBeforeAsyncHandover(
      SessionManager sessions, String account, Session newSession, Runnable finishCriticalSection) {
    return drainBeforeAsyncHandover(
        sessions, account, newSession, configuredDrainTimeoutMs(), finishCriticalSection);
  }

  public static boolean drainBeforeAsyncHandover(
      SessionManager sessions,
      String account,
      Session newSession,
      long timeoutMs,
      Runnable finishCriticalSection) {
    if (finishCriticalSection == null) {
      return true;
    }
    if (newSession == null || newSession.isRevoked()) {
      STALE_HANDOVER_SKIP_COUNT.incrementAndGet();
      finishCriticalSection.run();
      return false;
    }
    ASYNC_HANDOVER_COUNT.incrementAndGet();
    Session currentOwner = resolvePreviousOwner(sessions, account, newSession);
    return L090_InflightWriteDrainGuard.drainAndTakeover(
        sessions, account, currentOwner, newSession, timeoutMs, finishCriticalSection);
  }

  public static void verifyActiveEconomySession(SessionManager sessions, Session session) {
    if (!isEnabled()) {
      return;
    }
    try {
      L090_InflightWriteDrainGuard.assertNotRevokedOwner(sessions, session);
    } catch (IllegalArgumentException ex) {
      ECONOMY_REJECTION_COUNT.incrementAndGet();
      throw ex;
    }
  }

  public static int requireActiveEconomyOwner(
      GameContext ctx, Session session, boolean town, boolean requireSolo) {
    try {
      return L090_InflightWriteDrainGuard.requireActiveEconomyOwner(ctx, session, town, requireSolo);
    } catch (IllegalArgumentException ex) {
      ECONOMY_REJECTION_COUNT.incrementAndGet();
      throw ex;
    }
  }

  public static boolean isActiveEconomyOwner(SessionManager sessions, Session session) {
    if (!isEnabled()) {
      return session != null;
    }
    return sessions != null
        && session != null
        && !session.isRevoked()
        && sessions.isActiveAccountOwner(session);
  }

  private static Session resolvePreviousOwner(
      SessionManager sessions, String account, Session incoming) {
    if (sessions == null) {
      return null;
    }
    String key = resolveAccountName(account, incoming);
    if (key.isEmpty()) {
      return null;
    }
    Session current = sessions.activeAccountOwner(key);
    return current == incoming ? null : current;
  }

  private static String resolveAccountName(String account, Session incoming) {
    String normalized = L090_InflightWriteDrainGuard.normalizeAccount(account);
    if (!normalized.isEmpty()) {
      return normalized;
    }
    if (incoming != null) {
      return L090_InflightWriteDrainGuard.normalizeAccount(incoming.account());
    }
    return "";
  }
}

// 【模块职责】提供账号级在途写排空栅栏与经济会话撤销双检守卫，防止顶号接管窗口出现跨会话写穿。
// 【上游入口与下游输出】供 GameHandler.dispatchTarget/claimAccountSession 与 EconomySession.owner 接线调用。
// 【线程模型与不变量】公平 ReentrantReadWriteLock 按归一化账号分片并引用计数回收；锁序固定为 writeLock->accountLock->detachLock，禁止读锁重入写锁。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更锁序、超时或开关后须复跑 DualLoginReconnectRaceTest 与 GameSessionUniquenessRegression。
package org.jfzr.redteam.guards;

import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L090_InflightWriteDrainGuard {
  public static final String ENABLED_PROPERTY = "jfzr.l090.drainGuard";
  public static final String TIMEOUT_MS_PROPERTY = "jfzr.l090.drainTimeoutMs";
  public static final long DEFAULT_DRAIN_TIMEOUT_MS = 500L;

  private static final Logger log = LoggerFactory.getLogger(L090_InflightWriteDrainGuard.class);
  private static final ConcurrentHashMap<String, AccountBarrier> BARRIERS =
      new ConcurrentHashMap<>();
  private static final AtomicLong DRAIN_TIMEOUT_ALERTS = new AtomicLong();

  private L090_InflightWriteDrainGuard() {}

  private static final class AccountBarrier {
    final ReentrantReadWriteLock rwLock = new ReentrantReadWriteLock(true);
    final AtomicInteger activeInflight = new AtomicInteger(0);
    final AtomicInteger refCount = new AtomicInteger(0);
  }

  public static boolean isEnabled() {
    String raw = System.getProperty(ENABLED_PROPERTY, "true");
    return !"false".equalsIgnoreCase(raw.trim());
  }

  public static long configuredDrainTimeoutMs() {
    String raw = System.getProperty(TIMEOUT_MS_PROPERTY);
    if (raw == null || raw.isBlank()) {
      return DEFAULT_DRAIN_TIMEOUT_MS;
    }
    try {
      long parsed = Long.parseLong(raw.trim());
      return parsed > 0L ? parsed : DEFAULT_DRAIN_TIMEOUT_MS;
    } catch (NumberFormatException ex) {
      log.warn("[L090] invalid {}='{}', fallback to {}ms", TIMEOUT_MS_PROPERTY, raw, DEFAULT_DRAIN_TIMEOUT_MS);
      return DEFAULT_DRAIN_TIMEOUT_MS;
    }
  }

  public static String normalizeAccount(String account) {
    if (account == null) {
      return "";
    }
    return account.trim().toLowerCase(Locale.ROOT);
  }

  public static int trackedBarrierCount() {
    return BARRIERS.size();
  }

  public static int activeInflightCount(String account) {
    String key = normalizeAccount(account);
    if (key.isEmpty()) {
      return 0;
    }
    AccountBarrier barrier = BARRIERS.get(key);
    return barrier == null ? 0 : barrier.activeInflight.get();
  }

  public static long drainTimeoutAlerts() {
    return DRAIN_TIMEOUT_ALERTS.get();
  }

  public static boolean withInflightReadLock(
      SessionManager sessions, Session session, Runnable action) {
    if (action == null || session == null) {
      return false;
    }
    if (!isEnabled()) {
      action.run();
      return true;
    }
    if (sessions == null) {
      return false;
    }
    String key = normalizeAccount(session.account());
    if (key.isEmpty()) {
      return runWithoutAccountKey(sessions, session, action);
    }
    AccountBarrier barrier = acquireBarrier(key);
    try {
      return executeUnderReadLock(barrier, sessions, session, action);
    } finally {
      releaseBarrier(key, barrier);
    }
  }

  public static boolean drainAndTakeover(
      SessionManager sessions,
      String account,
      Session oldSession,
      Session newSession,
      Runnable handoffAction) {
    return drainAndTakeover(
        sessions, account, oldSession, newSession, configuredDrainTimeoutMs(), handoffAction);
  }

  public static boolean drainAndTakeover(
      SessionManager sessions,
      String account,
      Session oldSession,
      Session newSession,
      long timeoutMs,
      Runnable handoffAction) {
    if (handoffAction == null) {
      return true;
    }
    revokePreviousSessions(sessions, account, oldSession, newSession);
    if (!isEnabled()) {
      handoffAction.run();
      return true;
    }
    String key = resolveAccountKey(account, oldSession, newSession);
    if (key.isEmpty()) {
      handoffAction.run();
      return true;
    }
    long effectiveTimeout = timeoutMs > 0L ? timeoutMs : DEFAULT_DRAIN_TIMEOUT_MS;
    AccountBarrier barrier = acquireBarrier(key);
    try {
      return executeUnderWriteLock(barrier, key, oldSession, newSession, effectiveTimeout, handoffAction);
    } finally {
      releaseBarrier(key, barrier);
    }
  }

  public static void assertNotRevokedOwner(SessionManager sessions, Session session) {
    if (!isEnabled()) {
      return;
    }
    if (!isActiveOwner(sessions, session)) {
      throw new IllegalArgumentException("Session revoked or no longer active account owner");
    }
  }

  public static int requireActiveEconomyOwner(
      GameContext ctx, Session session, boolean town, boolean requireSolo) {
    validateEconomyPreconditions(ctx, session, town, requireSolo);
    assertNotRevokedOwner(ctx.sessions(), session);
    var selected = ctx.characters().findById(session.characterId());
    if (selected == null) {
      throw new IllegalArgumentException("No selected character");
    }
    var owner = ctx.characters().findByLoginAndName(session.account(), selected.name());
    if (owner == null || owner.id() != session.characterId()) {
      throw new IllegalArgumentException("No selected character");
    }
    return session.characterId();
  }

  private static void validateEconomyPreconditions(
      GameContext ctx, Session session, boolean town, boolean requireSolo) {
    boolean invalid =
        ctx == null
            || (requireSolo && !ctx.database().solo().enabled())
            || session == null
            || session.stage() != Stage.GAME
            || session.channel() == null
            || !session.channel().isActive()
            || session.characterId() <= 0
            || session.account() == null
            || session.account().isBlank()
            || (town && (!session.villageEntry() || session.combatPlayerHp() <= 0));
    if (invalid) {
      String message =
          requireSolo
              ? "An authenticated local character is required"
              : "An authenticated character is required";
      throw new IllegalArgumentException(message);
    }
  }

  private static boolean runWithoutAccountKey(
      SessionManager sessions, Session session, Runnable action) {
    if (!isActiveOwner(sessions, session)) {
      return false;
    }
    action.run();
    return true;
  }

  private static boolean executeUnderReadLock(
      AccountBarrier barrier, SessionManager sessions, Session session, Runnable action) {
    barrier.rwLock.readLock().lock();
    try {
      if (!isActiveOwner(sessions, session)) {
        return false;
      }
      barrier.activeInflight.incrementAndGet();
      try {
        action.run();
        return true;
      } finally {
        barrier.activeInflight.decrementAndGet();
      }
    } finally {
      barrier.rwLock.readLock().unlock();
    }
  }

  private static boolean executeUnderWriteLock(
      AccountBarrier barrier,
      String key,
      Session oldSession,
      Session newSession,
      long timeoutMs,
      Runnable handoffAction) {
    if (barrier.rwLock.getReadHoldCount() > 0) {
      throw new IllegalStateException(
          "Deadlock prevented: cannot call drainAndTakeover while holding read lock for account="
              + key);
    }
    boolean acquired = tryAcquireWriteLock(barrier, key, oldSession, newSession, timeoutMs);
    if (!acquired) {
      handoffAction.run();
      return false;
    }
    try {
      handoffAction.run();
      return true;
    } finally {
      barrier.rwLock.writeLock().unlock();
    }
  }

  private static boolean tryAcquireWriteLock(
      AccountBarrier barrier,
      String key,
      Session oldSession,
      Session newSession,
      long timeoutMs) {
    try {
      boolean acquired = barrier.rwLock.writeLock().tryLock(timeoutMs, TimeUnit.MILLISECONDS);
      if (!acquired) {
        recordDrainTimeout(key, barrier.activeInflight.get(), oldSession, newSession, timeoutMs);
      }
      return acquired;
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
      recordDrainTimeout(key, barrier.activeInflight.get(), oldSession, newSession, timeoutMs);
      return false;
    }
  }

  private static void recordDrainTimeout(
      String key, int inflight, Session oldSession, Session newSession, long timeoutMs) {
    long alerts = DRAIN_TIMEOUT_ALERTS.incrementAndGet();
    log.warn(
        "[L090][AUDIT] inflight write drain timeout account={} timeoutMs={} activeInflight={} oldSession={} newSession={} totalAlerts={}",
        key,
        timeoutMs,
        inflight,
        sessionId(oldSession),
        sessionId(newSession),
        alerts);
  }

  private static void revokePreviousSessions(
      SessionManager sessions, String account, Session oldSession, Session newSession) {
    if (oldSession != null && oldSession != newSession) {
      oldSession.revoke();
    }
    if (sessions == null || account == null || account.isBlank()) {
      return;
    }
    Session current = sessions.activeAccountOwner(account);
    if (current != null && current != newSession && current != oldSession) {
      current.revoke();
    }
  }

  private static String resolveAccountKey(String account, Session oldSession, Session newSession) {
    String normalized = normalizeAccount(account);
    if (!normalized.isEmpty()) {
      return normalized;
    }
    if (newSession != null) {
      normalized = normalizeAccount(newSession.account());
    }
    if (normalized.isEmpty() && oldSession != null) {
      normalized = normalizeAccount(oldSession.account());
    }
    return normalized;
  }

  private static boolean isActiveOwner(SessionManager sessions, Session session) {
    return sessions != null
        && session != null
        && !session.isRevoked()
        && sessions.isActiveAccountOwner(session);
  }

  private static String sessionId(Session session) {
    return session == null ? "none" : session.id();
  }

  private static AccountBarrier acquireBarrier(String key) {
    return BARRIERS.compute(
        key,
        (k, existing) -> {
          AccountBarrier barrier = existing != null ? existing : new AccountBarrier();
          barrier.refCount.incrementAndGet();
          return barrier;
        });
  }

  private static void releaseBarrier(String key, AccountBarrier barrier) {
    BARRIERS.computeIfPresent(
        key,
        (k, existing) -> {
          if (existing == barrier && existing.refCount.decrementAndGet() <= 0) {
            return null;
          }
          return existing;
        });
  }
}

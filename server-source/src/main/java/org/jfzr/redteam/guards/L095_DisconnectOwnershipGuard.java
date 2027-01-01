// 【模块职责】提供断连所有权隔离防御胶囊：只读活跃视图纯过滤、原子断连清理门控与宽限期孤儿会话兜底回收。
// 【上游入口与下游输出】供 SessionManager / ConnectionHandler / GameHandler 次日接线调用，零副作用保护 activeGameByAccount 与 sessions。
// 【线程模型与不变量】无锁并发容器 + 每会话单次原子门控；只读遍历绝不驱逐所有权，正常断连恰清理一次，顶号旧会话零误删新会话。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整宽限期或所有权门控后须运行 L095_DisconnectCleanupRaceTest 与 L141ZombieSessionTest。

package org.jfzr.redteam.guards;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L095_DisconnectOwnershipGuard {
  public static final Duration DEFAULT_GRACE_PERIOD = Duration.ofSeconds(15);

  public enum CleanupDecision {
    CLEAN_SHARED_STATE,
    SKIP_SHARED_STATE_TAKEN_OVER,
    SKIP_DUPLICATE_CLEANUP,
    SKIP_UNOWNED
  }

  public record DisconnectClaim(
      CleanupDecision decision,
      String accountKey,
      Session replacedBy) {

    public boolean shouldPersistSharedState() {
      return decision == CleanupDecision.CLEAN_SHARED_STATE;
    }

    public boolean shouldDetachLocalResources() {
      return decision != CleanupDecision.SKIP_DUPLICATE_CLEANUP;
    }
  }

  public record GuardMetrics(
      int trackedSessions,
      int activeAccountOwners,
      int pendingDisconnects,
      int deadCandidatesTracked) {}

  private final ConcurrentHashMap<String, Session> sessions = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, Session> activeOwnerByAccount = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<Session, AtomicBoolean> cleanupClaimed = new ConcurrentHashMap<>();
  private final Set<Session> pendingDisconnectSessions = ConcurrentHashMap.newKeySet();
  private final ConcurrentHashMap<Session, Long> deadObservedAtNanos = new ConcurrentHashMap<>();
  private final LongSupplier nanoClock;

  public L095_DisconnectOwnershipGuard() {
    this(System::nanoTime);
  }

  public L095_DisconnectOwnershipGuard(LongSupplier nanoClock) {
    this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
  }

  /**
   * Read-only live session view: skips null and non-live sessions without evicting ownership
   * or mutating any registry.
   */
  public static List<Session> filterLiveSessions(Collection<Session> source) {
    if (source == null || source.isEmpty()) {
      return List.of();
    }
    List<Session> live = new ArrayList<>(source.size());
    for (Session session : source) {
      if (session == null || !session.isLive()) {
        continue;
      }
      live.add(session);
    }
    return List.copyOf(live);
  }

  /**
   * Read-only stage-filtered live session view with zero eviction side effects.
   */
  public static List<Session> filterLiveSessionsByStage(Collection<Session> source, Stage stage) {
    if (source == null || source.isEmpty() || stage == null) {
      return List.of();
    }
    List<Session> live = new ArrayList<>();
    for (Session session : source) {
      if (session == null || !session.isLive()) {
        continue;
      }
      if (session.stage() == stage) {
        live.add(session);
      }
    }
    return List.copyOf(live);
  }

  public List<Session> liveSessions() {
    return filterLiveSessions(this.sessions.values());
  }

  public List<Session> liveSessionsByStage(Stage stage) {
    return filterLiveSessionsByStage(this.sessions.values(), stage);
  }

  public void registerSession(Session session) {
    if (session == null) {
      return;
    }
    this.sessions.put(session.id(), session);
  }

  public Session claimAccountOwnership(Session incoming) {
    if (incoming == null || !incoming.isLive() || incoming.stage() != Stage.GAME) {
      return null;
    }
    String key = SessionManager.accountKey(incoming.account());
    if (key.isEmpty()) {
      return null;
    }
    this.sessions.putIfAbsent(incoming.id(), incoming);
    Session[] previousRef = new Session[1];
    this.activeOwnerByAccount.compute(
        key,
        (ignored, existing) -> {
          previousRef[0] = existing;
          return incoming;
        });
    Session previous = previousRef[0];
    return previous != null && previous != incoming ? previous : null;
  }

  public Session activeOwner(String account) {
    String key = SessionManager.accountKey(account);
    if (key.isEmpty()) {
      return null;
    }
    return this.activeOwnerByAccount.get(key);
  }

  public void markDisconnectPending(Session closing) {
    if (closing == null) {
      return;
    }
    if (this.sessions.containsKey(closing.id())) {
      this.pendingDisconnectSessions.add(closing);
    }
  }

  public int pendingDisconnects() {
    return this.pendingDisconnectSessions.size();
  }

  public int sessionCount() {
    return this.sessions.size();
  }

  public int activeOwnerCount() {
    return this.activeOwnerByAccount.size();
  }

  public GuardMetrics metrics() {
    return new GuardMetrics(
        this.sessions.size(),
        this.activeOwnerByAccount.size(),
        this.pendingDisconnectSessions.size(),
        this.deadObservedAtNanos.size());
  }

  /**
   * Atomically gates disconnect cleanup for {@code closing}:
   * - Normal disconnect: returns {@link CleanupDecision#CLEAN_SHARED_STATE} exactly once.
   * - Account taken over by a newer connection: returns {@link CleanupDecision#SKIP_SHARED_STATE_TAKEN_OVER}
   *   so shared-state persistence is skipped while local AOI/connection detach still proceeds.
   * - Duplicate call for the same session: returns {@link CleanupDecision#SKIP_DUPLICATE_CLEANUP}.
   */
  public DisconnectClaim claimDisconnectCleanup(Session closing) {
    if (closing == null) {
      return new DisconnectClaim(CleanupDecision.SKIP_UNOWNED, "", null);
    }
    AtomicBoolean gate = this.cleanupClaimed.computeIfAbsent(closing, ignored -> new AtomicBoolean(false));
    if (!gate.compareAndSet(false, true)) {
      return new DisconnectClaim(
          CleanupDecision.SKIP_DUPLICATE_CLEANUP,
          SessionManager.accountKey(closing.account()),
          null);
    }
    this.deadObservedAtNanos.remove(closing);
    String key = SessionManager.accountKey(closing.account());
    if (key.isEmpty()) {
      return new DisconnectClaim(CleanupDecision.SKIP_UNOWNED, "", null);
    }
    if (this.activeOwnerByAccount.remove(key, closing)) {
      return new DisconnectClaim(CleanupDecision.CLEAN_SHARED_STATE, key, null);
    }
    Session currentOwner = this.activeOwnerByAccount.get(key);
    if (currentOwner != null && currentOwner != closing) {
      return new DisconnectClaim(CleanupDecision.SKIP_SHARED_STATE_TAKEN_OVER, key, currentOwner);
    }
    return new DisconnectClaim(CleanupDecision.SKIP_UNOWNED, key, null);
  }

  /**
   * Runs local resource detach (such as AOI forget) before removing the session from the registry
   * and decrementing pending disconnects, guaranteeing {@code sessionCount() == 0} only after
   * all local detach steps complete.
   */
  public void completeDisconnect(Session closing, Runnable localDetachAction) {
    if (closing == null) {
      return;
    }
    try {
      if (localDetachAction != null) {
        localDetachAction.run();
      }
    } finally {
      this.sessions.remove(closing.id(), closing);
      this.pendingDisconnectSessions.remove(closing);
      this.deadObservedAtNanos.remove(closing);
    }
  }

  public List<Session> reapOnlyAfterGracePeriod() {
    return reapOnlyAfterGracePeriod(DEFAULT_GRACE_PERIOD);
  }

  /**
   * Fallback zombie reaper: reaps dead orphan sessions only after {@code gracePeriod} has elapsed
   * since first dead observation AND only if they never entered {@link #claimDisconnectCleanup}.
   */
  public List<Session> reapOnlyAfterGracePeriod(Duration gracePeriod) {
    long graceNanos = validateGracePeriodNanos(gracePeriod);
    long nowNanos = this.nanoClock.getAsLong();
    List<Session> reaped = new ArrayList<>();
    for (Session session : List.copyOf(this.sessions.values())) {
      if (tryReapOrphan(session, nowNanos, graceNanos)) {
        reaped.add(session);
      }
    }
    return List.copyOf(reaped);
  }

  private boolean tryReapOrphan(Session session, long nowNanos, long graceNanos) {
    if (session == null) {
      return false;
    }
    if (session.isLive()) {
      this.deadObservedAtNanos.remove(session);
      return false;
    }
    if (this.cleanupClaimed.containsKey(session)) {
      this.deadObservedAtNanos.remove(session);
      return false;
    }
    long observedAt = this.deadObservedAtNanos.computeIfAbsent(session, ignored -> nowNanos);
    if (nowNanos - observedAt < graceNanos) {
      return false;
    }
    if (!this.sessions.remove(session.id(), session)) {
      this.deadObservedAtNanos.remove(session);
      return false;
    }
    this.deadObservedAtNanos.remove(session);
    this.pendingDisconnectSessions.remove(session);
    String key = SessionManager.accountKey(session.account());
    if (!key.isEmpty()) {
      this.activeOwnerByAccount.remove(key, session);
    }
    return true;
  }

  private static long validateGracePeriodNanos(Duration gracePeriod) {
    if (gracePeriod == null || gracePeriod.isNegative()) {
      throw new IllegalArgumentException("gracePeriod must be non-negative");
    }
    if (gracePeriod.getSeconds() > Long.MAX_VALUE / 1_000_000_000L) {
      return Long.MAX_VALUE;
    }
    return gracePeriod.toNanos();
  }
}

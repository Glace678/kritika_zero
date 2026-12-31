// 【模块职责】封装 L094 组队 5 秒重连归队协调器与防重入、异常隔离的周期维护驱动胶囊。
// 【上游入口与下游输出】登录恢复点调用 rejoinOnLogin，心跳或定时调度调用 tickOnce/startScheduler；下游委派 PartyRuntimeService。
// 【线程模型与不变量】AtomicBoolean 保证维护步进不可重入，ConcurrentHashMap 追踪活跃队伍；单次异常仅记录不中断调度。
// 【安全修改指南（供人类与轻量 AI 阅读）】改动后运行 python3 server-source/build.py 与 org.jfzr.loadlab.L094_PartyReconnectMaintenanceTest。

package org.jfzr.redteam.guards;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.jfzr.party.PartyDungeonSync;
import org.jfzr.party.PartyModels.PartySnapshot;
import org.jfzr.party.PartyModels.Status;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.party.PartyRuntimeService.RejoinResult;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Zero-conflict L094 defensive capsule coordinating active-run reconnect recovery and
 * non-reentrant, fault-isolated periodic party maintenance.
 */
public final class L094_PartyReconnectMaintenanceGuard implements AutoCloseable {
  private static final Logger log =
      LoggerFactory.getLogger(L094_PartyReconnectMaintenanceGuard.class);
  public static final long DEFAULT_MAINTENANCE_INTERVAL_MS = 5_000L;
  public static final long DEFAULT_MIN_TICK_INTERVAL_MS = 1_000L;

  public record RejoinOutcome(
      boolean attempted,
      boolean rejoined,
      Status status,
      String message,
      int characterId,
      int partySerial,
      String runId,
      PartySnapshot party,
      PartyDungeonSync.RunSnapshot run,
      PartyDungeonSync.MazeRunSnapshot maze) {
    static RejoinOutcome skipped(int charId, String reason) {
      return new RejoinOutcome(
          false, false, Status.INVALID_STATE, reason, charId, -1, "", null, null, null);
    }

    static RejoinOutcome failed(int charId, String reason) {
      return new RejoinOutcome(
          true, false, Status.INVALID_STATE, reason, charId, -1, "", null, null, null);
    }
  }

  public record MaintenanceTickResult(
      boolean executed,
      boolean skippedReentrant,
      boolean skippedThrottled,
      boolean failed,
      int serviceReconciledCount,
      int leaderHandoverCount,
      int expiredPartyCleanupCount,
      String errorMessage) {
    public int totalReconciled() {
      return serviceReconciledCount + leaderHandoverCount + expiredPartyCleanupCount;
    }

    static MaintenanceTickResult reentrant() {
      return new MaintenanceTickResult(false, true, false, false, 0, 0, 0, "REENTRANT_SKIPPED");
    }

    static MaintenanceTickResult throttled() {
      return new MaintenanceTickResult(false, false, true, false, 0, 0, 0, "THROTTLED_SKIPPED");
    }
  }

  public record MetricsSnapshot(
      long rejoinAttempts,
      long rejoinSuccesses,
      long maintenanceTicks,
      long skippedReentrant,
      long maintenanceErrors,
      long serviceReconciledTotal,
      long leaderHandoverTotal,
      long expiredPartyCleanupTotal,
      int trackedPartyCount) {}

  private final PartyRuntimeService partyService;
  private final SessionManager sessions;
  private final LongSupplier clockNs;
  private final long minTickIntervalNs;
  private final ConcurrentHashMap<Integer, Integer> trackedParties = new ConcurrentHashMap<>();
  private final AtomicBoolean maintenanceRunning = new AtomicBoolean(false);
  private final AtomicLong lastTickNs = new AtomicLong(Long.MIN_VALUE);
  private final AtomicLong rejoinAttempts = new AtomicLong();
  private final AtomicLong rejoinSuccesses = new AtomicLong();
  private final AtomicLong maintenanceTicks = new AtomicLong();
  private final AtomicLong skippedReentrant = new AtomicLong();
  private final AtomicLong maintenanceErrors = new AtomicLong();
  private final AtomicLong serviceReconciledTotal = new AtomicLong();
  private final AtomicLong leaderHandoverTotal = new AtomicLong();
  private final AtomicLong expiredPartyCleanupTotal = new AtomicLong();
  private final Object schedulerLock = new Object();
  private ScheduledExecutorService scheduler;
  private ScheduledFuture<?> scheduledTask;

  public L094_PartyReconnectMaintenanceGuard(PartyRuntimeService partyService) {
    this(partyService, null, System::nanoTime, DEFAULT_MIN_TICK_INTERVAL_MS);
  }

  public L094_PartyReconnectMaintenanceGuard(
      PartyRuntimeService partyService, SessionManager sessions) {
    this(partyService, sessions, System::nanoTime, DEFAULT_MIN_TICK_INTERVAL_MS);
  }

  public L094_PartyReconnectMaintenanceGuard(
      PartyRuntimeService partyService,
      SessionManager sessions,
      LongSupplier clockNs,
      long minTickIntervalMs) {
    this.partyService = Objects.requireNonNull(partyService, "partyService");
    this.sessions = sessions;
    this.clockNs = clockNs == null ? System::nanoTime : clockNs;
    long clampedMs = Math.max(0L, minTickIntervalMs);
    this.minTickIntervalNs = TimeUnit.MILLISECONDS.toNanos(clampedMs);
  }

  public void trackParty(PartySnapshot snapshot) {
    if (snapshot != null && snapshot.partySerial() > 0) {
      trackedParties.put(snapshot.partySerial(), snapshot.leaderCharId());
    }
  }

  public void trackParty(int partySerial, int leaderCharId) {
    if (partySerial > 0) {
      trackedParties.put(partySerial, leaderCharId);
    }
  }

  public void untrackParty(int partySerial) {
    trackedParties.remove(partySerial);
  }

  public RejoinOutcome rejoinOnLogin(Session session) {
    if (session == null || session.characterId() <= 0) {
      return RejoinOutcome.skipped(-1, "INVALID_SESSION");
    }
    int charId = session.characterId();
    rejoinAttempts.incrementAndGet();
    try {
      RejoinResult result = partyService.tryRejoinActiveRun(session);
      return buildRejoinOutcome(charId, result);
    } catch (RuntimeException ex) {
      log.warn("[L094] tryRejoinActiveRun failed for charId={}", charId, ex);
      return RejoinOutcome.failed(charId, ex.getClass().getSimpleName());
    }
  }

  private RejoinOutcome buildRejoinOutcome(int charId, RejoinResult result) {
    if (result == null) {
      return RejoinOutcome.failed(charId, "NULL_REJOIN_RESULT");
    }
    PartySnapshot party = result.party();
    PartyDungeonSync.RunSnapshot run = result.run();
    int partySerial = party == null ? -1 : party.partySerial();
    String runId = run == null ? "" : run.runId();
    if (result.rejoined()) {
      rejoinSuccesses.incrementAndGet();
      trackParty(party);
    }
    return new RejoinOutcome(
        true,
        result.rejoined(),
        result.status(),
        result.message(),
        charId,
        partySerial,
        runId,
        party,
        run,
        result.maze());
  }

  public MaintenanceTickResult tickOnce() {
    return runTick(false);
  }

  public MaintenanceTickResult forceTickOnce() {
    return runTick(true);
  }

  private MaintenanceTickResult runTick(boolean bypassThrottle) {
    if (!maintenanceRunning.compareAndSet(false, true)) {
      skippedReentrant.incrementAndGet();
      return MaintenanceTickResult.reentrant();
    }
    try {
      long now = clockNs.getAsLong();
      if (!bypassThrottle && isThrottled(now)) {
        return MaintenanceTickResult.throttled();
      }
      lastTickNs.set(now);
      maintenanceTicks.incrementAndGet();
      return executeMaintenanceStep();
    } finally {
      maintenanceRunning.set(false);
    }
  }

  private boolean isThrottled(long nowNs) {
    long prev = lastTickNs.get();
    if (prev == Long.MIN_VALUE || minTickIntervalNs <= 0L) {
      return false;
    }
    return nowNs - prev < minTickIntervalNs;
  }

  private MaintenanceTickResult executeMaintenanceStep() {
    int serviceReconciled = 0;
    boolean failed = false;
    String errorMessage = "";
    try {
      serviceReconciled = partyService.tickMaintenance();
      serviceReconciledTotal.addAndGet(serviceReconciled);
    } catch (RuntimeException ex) {
      failed = true;
      errorMessage = ex.getClass().getSimpleName() + ": " + ex.getMessage();
      maintenanceErrors.incrementAndGet();
      log.warn("[L094] PartyRuntimeService.tickMaintenance failed; isolated", ex);
    }
    int[] probeCounts = reconcileTrackedParties();
    int handovers = probeCounts[0];
    int cleanups = probeCounts[1];
    if (probeCounts[2] > 0) {
      failed = true;
      if (errorMessage.isEmpty()) {
        errorMessage = "PARTY_PROBE_ERRORS=" + probeCounts[2];
      }
    }
    leaderHandoverTotal.addAndGet(handovers);
    expiredPartyCleanupTotal.addAndGet(cleanups);
    return new MaintenanceTickResult(
        true, false, false, failed, serviceReconciled, handovers, cleanups, errorMessage);
  }

  private int[] reconcileTrackedParties() {
    discoverSessionParties();
    int handovers = 0;
    int cleanups = 0;
    int errors = 0;
    List<Integer> serials = new ArrayList<>(trackedParties.keySet());
    for (int serial : serials) {
      int outcome = probeSingleParty(serial);
      if (outcome == 1) {
        handovers++;
      } else if (outcome == 2) {
        cleanups++;
      } else if (outcome < 0) {
        errors++;
      }
    }
    return new int[] {handovers, cleanups, errors};
  }

  private void discoverSessionParties() {
    if (sessions == null) {
      return;
    }
    Set<Integer> seenCharIds = new LinkedHashSet<>();
    for (Session session : sessions.byStage(Stage.GAME)) {
      if (session != null && session.characterId() > 0 && seenCharIds.add(session.characterId())) {
        discoverSingleSessionParty(session.characterId());
      }
    }
  }

  private void discoverSingleSessionParty(int charId) {
    try {
      PartySnapshot snap = partyService.getMyPartyInfo(charId);
      if (snap != null && snap.partySerial() > 0) {
        trackedParties.putIfAbsent(snap.partySerial(), snap.leaderCharId());
      }
    } catch (RuntimeException ex) {
      maintenanceErrors.incrementAndGet();
      log.warn("[L094] Failed to inspect party for charId={}; isolated", charId, ex);
    }
  }

  private int probeSingleParty(int partySerial) {
    Integer previousLeader = trackedParties.get(partySerial);
    try {
      PartySnapshot after = partyService.getPartyInfo(partySerial);
      if (after == null || after.members().isEmpty()) {
        trackedParties.remove(partySerial);
        return 2;
      }
      trackedParties.put(partySerial, after.leaderCharId());
      if (previousLeader != null && previousLeader != after.leaderCharId()) {
        return 1;
      }
      return 0;
    } catch (RuntimeException ex) {
      maintenanceErrors.incrementAndGet();
      log.warn("[L094] Party probe failed for partySerial={}; isolated", partySerial, ex);
      return -1;
    }
  }

  public boolean startScheduler(long periodMs) {
    long safePeriodMs = Math.max(10L, periodMs);
    synchronized (schedulerLock) {
      if (scheduler != null && !scheduler.isShutdown()) {
        return false;
      }
      scheduler =
          Executors.newSingleThreadScheduledExecutor(
              r -> {
                Thread t = new Thread(r, "l094-party-maintenance");
                t.setDaemon(true);
                return t;
              });
      scheduledTask =
          scheduler.scheduleAtFixedRate(
              this::runScheduledStepSafely, safePeriodMs, safePeriodMs, TimeUnit.MILLISECONDS);
      return true;
    }
  }

  private void runScheduledStepSafely() {
    try {
      forceTickOnce();
    } catch (Throwable ex) {
      maintenanceErrors.incrementAndGet();
      log.error("[L094] Unexpected error in scheduled party maintenance step; continuing", ex);
    }
  }

  public void stopScheduler() {
    synchronized (schedulerLock) {
      if (scheduledTask != null) {
        scheduledTask.cancel(false);
        scheduledTask = null;
      }
      if (scheduler != null) {
        scheduler.shutdownNow();
        scheduler = null;
      }
    }
  }

  public boolean isSchedulerRunning() {
    synchronized (schedulerLock) {
      return scheduler != null && !scheduler.isShutdown();
    }
  }

  public MetricsSnapshot metrics() {
    return new MetricsSnapshot(
        rejoinAttempts.get(),
        rejoinSuccesses.get(),
        maintenanceTicks.get(),
        skippedReentrant.get(),
        maintenanceErrors.get(),
        serviceReconciledTotal.get(),
        leaderHandoverTotal.get(),
        expiredPartyCleanupTotal.get(),
        trackedParties.size());
  }

  @Override
  public void close() {
    stopScheduler();
  }
}

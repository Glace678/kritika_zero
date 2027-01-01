// 【模块职责】提供 L060 关卡生命周期（OP_STAGE_FAIL/OP_RENEW_SECTOR/OP_LOCAL_DEAD）副本态门控、幂等状态机与切区节流胶囊。
// 【上游入口与下游输出】供 P12CombatReports.handleStageUplink 1 行接线调用；放行时委派 BuffTickScheduler、StageG12LifecycleBridge 与 SpecialAttackStateService。
// 【线程模型与不变量】按会话独立跟踪器加锁原子判重，锁外执行 Buff 与 SQLite 持久化，受 MAX_TRACKED_SESSIONS 封顶；城镇态与重复上报 0 副作用。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改门控条件、节流阈值或状态机后须重跑 python3 server-source/build.py 与 L060_StageLifecycleFuzzTest。
package org.jfzr.redteam.guards;

import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.Phase8GameplayRouter;
import org.jfzr.feature.SpecialAttackStateService;
import org.jfzr.feature.StageG12LifecycleBridge;
import org.jfzr.session.Session;

/**
 * Zero-conflict L060 defense capsule for stage lifecycle uplinks ({@code OP_LOCAL_DEAD},
 * {@code OP_RENEW_SECTOR}, {@code OP_STAGE_FAIL}) in {@link P12CombatReports}.
 */
public final class L060_StageLifecycleGuard {
  public static final long DEFAULT_MIN_SECTOR_RENEW_INTERVAL_MS = 1_000L;
  public static final int DEFAULT_MAX_SECTOR_RENEWALS_PER_RUN = 32;
  public static final int MAX_TRACKED_SESSIONS = 16_384;

  public static final String PROP_GUARD_ENABLED = "jfzr.l060.stageLifecycleGuard";
  public static final String PROP_MIN_RENEW_INTERVAL_MS = "jfzr.l060.minSectorRenewIntervalMs";
  public static final String PROP_MAX_RENEWALS_PER_RUN = "jfzr.l060.maxSectorRenewalsPerRun";

  private static final ConcurrentHashMap<String, RunLifecycleTracker> SESSION_TRACKERS =
      new ConcurrentHashMap<>();

  public enum Decision {
    ACCEPTED,
    REJECTED_NOT_IN_DUNGEON,
    REJECTED_ALIVE_OR_INVALID_HP,
    REJECTED_ALREADY_DEAD,
    REJECTED_ALREADY_FAILED,
    REJECTED_DEAD_OR_FAILED,
    REJECTED_RENEW_RATE_LIMITED,
    REJECTED_RENEW_CAP_EXCEEDED
  }

  public record LifecycleResult(Decision decision, int runSectorRenewals, boolean persisted) {
    public boolean accepted() {
      return decision == Decision.ACCEPTED;
    }
  }

  private static final class RunLifecycleTracker {
    String boundRunId;
    int runSectorRenewals;
    long lastRenewMs = Long.MIN_VALUE;

    void syncRun(String runId, P12CombatReports.ActorReportState state) {
      if (boundRunId != null && !boundRunId.equals(runId)) {
        runSectorRenewals = 0;
        lastRenewMs = Long.MIN_VALUE;
        state.stageFailed = false;
      }
      if (state.activeDungeonRunId != null && !state.activeDungeonRunId.equals(runId)) {
        state.stageFailed = false;
      }
      boundRunId = runId;
      state.activeDungeonRunId = runId;
    }
  }

  private L060_StageLifecycleGuard() {}

  /**
   * One-line drop-in hook for {@code P12CombatReports.handleStageUplink}.
   *
   * @return {@code true} when {@code opcode} is handled by this guard (accepted or rejected),
   *     {@code false} for unrelated opcodes so caller switch continues normally.
   */
  public static boolean handleStageLifecycle(
      Database db,
      int opcode,
      Session session,
      P12CombatReports.ActorReportState state,
      BuffTickScheduler buffs,
      long nowMs) {
    if (!isGuardEnabled()) {
      return false;
    }
    if (opcode == P12CombatReports.OP_LOCAL_DEAD) {
      handleLocalDead(db, session, state, buffs, nowMs);
      return true;
    }
    if (opcode == P12CombatReports.OP_RENEW_SECTOR) {
      handleRenewSector(db, session, state, buffs, nowMs);
      return true;
    }
    if (opcode == P12CombatReports.OP_STAGE_FAIL) {
      handleStageFail(db, session, state, buffs, nowMs);
      return true;
    }
    return false;
  }

  /**
   * Guards {@code OP_LOCAL_DEAD} (3165): requires an active dungeon session with non-positive HP
   * and enforces idempotent dead-state short-circuit until rebirth clears {@code state.dead}.
   */
  public static LifecycleResult handleLocalDead(
      Database db,
      Session session,
      P12CombatReports.ActorReportState state,
      BuffTickScheduler buffs,
      long nowMs) {
    if (!isInActiveDungeon(session) || state == null) {
      return new LifecycleResult(Decision.REJECTED_NOT_IN_DUNGEON, 0, false);
    }
    if (!(session.combatPlayerHp() <= 0.0)) {
      return new LifecycleResult(Decision.REJECTED_ALIVE_OR_INVALID_HP, 0, false);
    }
    RunLifecycleTracker tracker = trackerFor(session);
    int runRenewals;
    synchronized (tracker) {
      tracker.syncRun(session.dungeonRunId(), state);
      if (state.dead) {
        return new LifecycleResult(Decision.REJECTED_ALREADY_DEAD, tracker.runSectorRenewals, false);
      }
      state.dead = true;
      captureDeathPosition(session, state);
      runRenewals = tracker.runSectorRenewals;
    }
    clearNonGlobalBuffsAndFloors(session, buffs, nowMs);
    boolean persisted = clearAwakeningAndSpecialAttack(db, session, nowMs);
    return new LifecycleResult(Decision.ACCEPTED, runRenewals, persisted);
  }

  /**
   * Guards {@code OP_RENEW_SECTOR} (27871): requires an active, living, non-failed dungeon run
   * and enforces both minimum interval throttling and per-run renewal ceiling.
   */
  public static LifecycleResult handleRenewSector(
      Database db,
      Session session,
      P12CombatReports.ActorReportState state,
      BuffTickScheduler buffs,
      long nowMs) {
    return handleRenewSector(
        db,
        session,
        state,
        buffs,
        nowMs,
        effectiveMinRenewIntervalMs(),
        effectiveMaxRenewalsPerRun());
  }

  /** Overload with explicit throttle and per-run ceiling for deterministic testing. */
  public static LifecycleResult handleRenewSector(
      Database db,
      Session session,
      P12CombatReports.ActorReportState state,
      BuffTickScheduler buffs,
      long nowMs,
      long minIntervalMs,
      int maxRenewalsPerRun) {
    if (!isInActiveDungeon(session) || state == null) {
      return new LifecycleResult(Decision.REJECTED_NOT_IN_DUNGEON, 0, false);
    }
    long safeInterval = Math.max(0L, minIntervalMs);
    int safeCap = Math.max(1, maxRenewalsPerRun);
    RunLifecycleTracker tracker = trackerFor(session);
    int totalRenewals;
    int runRenewals;
    synchronized (tracker) {
      tracker.syncRun(session.dungeonRunId(), state);
      Decision block = checkRenewEligibilityLocked(session, state, tracker, nowMs, safeInterval, safeCap);
      if (block != null) {
        return new LifecycleResult(block, tracker.runSectorRenewals, false);
      }
      tracker.runSectorRenewals++;
      tracker.lastRenewMs = nowMs;
      state.sectorRenewals++;
      state.activeProjectiles.clear();
      totalRenewals = state.sectorRenewals;
      runRenewals = tracker.runSectorRenewals;
    }
    clearOwnerFloors(session, buffs);
    boolean persisted = persistSectorRenewal(db, session, totalRenewals, nowMs);
    return new LifecycleResult(Decision.ACCEPTED, runRenewals, persisted);
  }

  /**
   * Guards {@code OP_STAGE_FAIL} (60248): requires an active dungeon session and allows failure
   * settlement at most once per {@code dungeonRunId}.
   */
  public static LifecycleResult handleStageFail(
      Database db,
      Session session,
      P12CombatReports.ActorReportState state,
      BuffTickScheduler buffs,
      long nowMs) {
    if (!isInActiveDungeon(session) || state == null) {
      return new LifecycleResult(Decision.REJECTED_NOT_IN_DUNGEON, 0, false);
    }
    RunLifecycleTracker tracker = trackerFor(session);
    int runRenewals;
    synchronized (tracker) {
      tracker.syncRun(session.dungeonRunId(), state);
      if (state.stageFailed) {
        return new LifecycleResult(Decision.REJECTED_ALREADY_FAILED, tracker.runSectorRenewals, false);
      }
      state.stageFailed = true;
      runRenewals = tracker.runSectorRenewals;
    }
    clearNonGlobalBuffsAndFloors(session, buffs, nowMs);
    boolean persisted = persistStageFail(db, session, nowMs);
    return new LifecycleResult(Decision.ACCEPTED, runRenewals, persisted);
  }

  /** Returns {@code true} iff session is outside village with a non-blank {@code dungeonRunId}. */
  public static boolean isInActiveDungeon(Session session) {
    if (session == null || session.villageEntry()) {
      return false;
    }
    String runId = session.dungeonRunId();
    return runId != null && !runId.isBlank();
  }

  /** Removes per-session lifecycle tracking state on disconnect or character detach. */
  public static void clearSession(Session session) {
    if (session == null) {
      return;
    }
    SESSION_TRACKERS.remove(sessionKey(session));
  }

  public static int trackedSessionCount() {
    return SESSION_TRACKERS.size();
  }

  public static boolean isGuardEnabled() {
    String raw = System.getProperty(PROP_GUARD_ENABLED);
    return raw == null || !"false".equalsIgnoreCase(raw.trim());
  }

  private static Decision checkRenewEligibilityLocked(
      Session session,
      P12CombatReports.ActorReportState state,
      RunLifecycleTracker tracker,
      long nowMs,
      long minIntervalMs,
      int maxRenewalsPerRun) {
    if (state.dead || isAuthoritativelyDead(session) || state.stageFailed) {
      return Decision.REJECTED_DEAD_OR_FAILED;
    }
    if (tracker.runSectorRenewals >= maxRenewalsPerRun) {
      return Decision.REJECTED_RENEW_CAP_EXCEEDED;
    }
    if (tracker.lastRenewMs != Long.MIN_VALUE && minIntervalMs > 0L) {
      if (nowMs < tracker.lastRenewMs || nowMs - tracker.lastRenewMs < minIntervalMs) {
        return Decision.REJECTED_RENEW_RATE_LIMITED;
      }
    }
    return null;
  }

  private static boolean isAuthoritativelyDead(Session session) {
    return session != null && !session.villageEntry() && session.combatPlayerHp() == 0.0;
  }

  private static void captureDeathPosition(
      Session session, P12CombatReports.ActorReportState state) {
    float[] currentPos = session.scenePosition();
    if (isFiniteVec3(currentPos)) {
      state.deathPosition = currentPos.clone();
      return;
    }
    if (isFiniteVec3(state.lastPosition)) {
      state.deathPosition = state.lastPosition.clone();
    }
  }

  private static void clearNonGlobalBuffsAndFloors(
      Session session, BuffTickScheduler buffs, long nowMs) {
    if (buffs == null || session.playerSerial() <= 0) {
      return;
    }
    int serial = session.playerSerial();
    buffs.detachAll(serial, false, nowMs);
    buffs.removeFloorsByOwner(serial);
  }

  private static void clearOwnerFloors(Session session, BuffTickScheduler buffs) {
    if (buffs == null || session.playerSerial() <= 0) {
      return;
    }
    buffs.removeFloorsByOwner(session.playerSerial());
  }

  private static boolean persistSectorRenewal(
      Database db, Session session, int sectorRenewals, long nowMs) {
    boolean touchedDb = false;
    if (db != null) {
      StageG12LifecycleBridge.onSectorRenewed(db, session, sectorRenewals);
      touchedDb = true;
    }
    boolean resetSpecial = clearAwakeningAndSpecialAttack(db, session, nowMs);
    return touchedDb || resetSpecial;
  }

  private static boolean persistStageFail(Database db, Session session, long nowMs) {
    boolean touchedDb = false;
    if (db != null) {
      StageG12LifecycleBridge.onStageEnded(db, session);
      touchedDb = true;
    }
    boolean resetSpecial = clearAwakeningAndSpecialAttack(db, session, nowMs);
    return touchedDb || resetSpecial;
  }

  private static boolean clearAwakeningAndSpecialAttack(Database db, Session session, long nowMs) {
    if (session == null || session.characterId() <= 0) {
      return false;
    }
    int charId = session.characterId();
    Phase8GameplayRouter.clearAwakeningState(charId);
    if (db == null) {
      return false;
    }
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    return SpecialAttackStateService.resetActiveSession(dao, charId, nowMs);
  }

  private static RunLifecycleTracker trackerFor(Session session) {
    String key = sessionKey(session);
    RunLifecycleTracker existing = SESSION_TRACKERS.get(key);
    if (existing != null) {
      return existing;
    }
    if (SESSION_TRACKERS.size() >= MAX_TRACKED_SESSIONS) {
      SESSION_TRACKERS.clear();
    }
    return SESSION_TRACKERS.computeIfAbsent(key, ignored -> new RunLifecycleTracker());
  }

  private static String sessionKey(Session session) {
    if (session == null || session.id() == null || session.id().isBlank()) {
      return "anonymous";
    }
    return session.id();
  }

  private static boolean isFiniteVec3(float[] vec) {
    return vec != null
        && vec.length >= 3
        && Float.isFinite(vec[0])
        && Float.isFinite(vec[1])
        && Float.isFinite(vec[2]);
  }

  private static long effectiveMinRenewIntervalMs() {
    String raw = System.getProperty(PROP_MIN_RENEW_INTERVAL_MS);
    if (raw == null || raw.isBlank()) {
      return DEFAULT_MIN_SECTOR_RENEW_INTERVAL_MS;
    }
    try {
      return Math.max(0L, Long.parseLong(raw.trim()));
    } catch (NumberFormatException ignored) {
      return DEFAULT_MIN_SECTOR_RENEW_INTERVAL_MS;
    }
  }

  private static int effectiveMaxRenewalsPerRun() {
    String raw = System.getProperty(PROP_MAX_RENEWALS_PER_RUN);
    if (raw == null || raw.isBlank()) {
      return DEFAULT_MAX_SECTOR_RENEWALS_PER_RUN;
    }
    try {
      return Math.max(1, Integer.parseInt(raw.trim()));
    } catch (NumberFormatException ignored) {
      return DEFAULT_MAX_SECTOR_RENEWALS_PER_RUN;
    }
  }
}

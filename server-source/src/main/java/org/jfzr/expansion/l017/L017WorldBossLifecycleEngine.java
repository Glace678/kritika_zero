/* 【模块职责】消费只读 WorldBossCatalog.scheduledWindow，驱动世界 Boss 全周期确定性状态迁移与准入判定。
 * 【上游入口与下游输出】由服务端周期心跳与 L017CombatDamageBridge 驱动；只读调用 WorldBossService 落库并输出状态与结算事件。
 * 【线程模型与不变量】内部状态加锁同步；所有时间判定均接收显式 Instant now，绝不篡改原版目录档位，结算态每实例至多触发一次。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅允许只读调用 WorldBossService/WorldBossCatalog；修改后运行 L017LifecycleStateMachineTest。
 */

package org.jfzr.expansion.l017;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;
import org.jfzr.data.Database;
import org.jfzr.world.zenithboss.WorldBossCatalog;
import org.jfzr.world.zenithboss.WorldBossService;

public final class L017WorldBossLifecycleEngine {
  public static final ZoneId DEFAULT_ZONE = ZoneOffset.ofHours(8);
  public static final long DEFAULT_PREVIEW_LEAD_SECONDS = 600L;

  public enum LifecycleState {
    IDLE,
    PREVIEW,
    ACTIVE,
    KILLED,
    ESCAPED
  }

  public enum AdmissionPolicy {
    STRICT_ORIGINAL,
    SOLO_ALLOW_LOW_ACTIVITY
  }

  public record LifecycleSnapshot(
      LifecycleState state,
      long instanceId,
      int bossIndex,
      int bossLevel,
      long maxHp,
      long currentHp,
      L017EnragePhaseTracker.EnragePhase enragePhase,
      long previewRemainingSeconds,
      long battleRemainingSeconds,
      Instant windowStart,
      Instant windowEnd,
      int requiredMembers,
      boolean admissionAllowed,
      Instant observedAt) {}

  public record StateTransitionEvent(
      LifecycleState fromState,
      LifecycleState toState,
      long instanceId,
      Instant occurredAt,
      String reason) {}

  public record SettlementEvent(
      long instanceId,
      LifecycleState outcome,
      boolean killed,
      long remainingHp,
      long maxHp,
      long finishCharacterId,
      String finishPlayerName,
      Instant settledAt) {}

  private final Database db;
  private final WorldBossCatalog catalog;
  private final ZoneId zone;
  private final long previewLeadSeconds;
  private final int bossIndex;
  private final int bossLevel;
  private final AdmissionPolicy admissionPolicy;
  private final L017EnragePhaseTracker enrageTracker;
  private final Consumer<StateTransitionEvent> stateListener;
  private final Consumer<SettlementEvent> settlementListener;

  private LifecycleState state = LifecycleState.IDLE;
  private WorldBossService.BossInstance activeInstance;
  private WorldBossCatalog.Window trackedWindow;
  private long settledInstanceId = -1L;

  public L017WorldBossLifecycleEngine(
      Database db,
      WorldBossCatalog catalog,
      int bossIndex,
      int bossLevel,
      AdmissionPolicy admissionPolicy,
      long previewLeadSeconds,
      Consumer<StateTransitionEvent> stateListener,
      Consumer<SettlementEvent> settlementListener) {
    this(
        db,
        catalog,
        DEFAULT_ZONE,
        bossIndex,
        bossLevel,
        admissionPolicy,
        previewLeadSeconds,
        new L017EnragePhaseTracker(),
        stateListener,
        settlementListener);
  }

  public L017WorldBossLifecycleEngine(
      Database db,
      WorldBossCatalog catalog,
      ZoneId zone,
      int bossIndex,
      int bossLevel,
      AdmissionPolicy admissionPolicy,
      long previewLeadSeconds,
      L017EnragePhaseTracker enrageTracker,
      Consumer<StateTransitionEvent> stateListener,
      Consumer<SettlementEvent> settlementListener) {
    this.db = Objects.requireNonNull(db, "db");
    this.catalog = Objects.requireNonNull(catalog, "catalog");
    this.zone = Objects.requireNonNull(zone, "zone");
    if (bossIndex < 0 || bossLevel < 1 || previewLeadSeconds < 1L) {
      throw new IllegalArgumentException("Invalid L017 lifecycle engine parameters");
    }
    this.bossIndex = bossIndex;
    this.bossLevel = bossLevel;
    this.admissionPolicy = Objects.requireNonNull(admissionPolicy, "admissionPolicy");
    this.previewLeadSeconds = previewLeadSeconds;
    this.enrageTracker = Objects.requireNonNull(enrageTracker, "enrageTracker");
    this.stateListener = stateListener;
    this.settlementListener = settlementListener;
  }

  public synchronized LifecycleSnapshot tick(Instant now) throws SQLException {
    return tick(now, 1);
  }

  public synchronized LifecycleSnapshot tick(Instant now, int onlineParticipants)
      throws SQLException {
    Objects.requireNonNull(now, "now");
    if (onlineParticipants < 0) {
      throw new IllegalArgumentException("onlineParticipants must be non-negative");
    }
    if (!catalog.enabled()) {
      transitionTo(LifecycleState.IDLE, 0L, now, "catalog_disabled");
      return buildSnapshot(now, null, false);
    }
    if (state == LifecycleState.ACTIVE && activeInstance != null) {
      return tickActiveInstance(now, onlineParticipants);
    }
    Optional<WorldBossCatalog.Window> optWindow = catalog.scheduledWindow(now, zone);
    if (optWindow.isEmpty()) {
      transitionTo(LifecycleState.IDLE, 0L, now, "no_schedule");
      return buildSnapshot(now, null, false);
    }
    return tickNonActiveWindow(now, onlineParticipants, optWindow.get());
  }

  private LifecycleSnapshot tickActiveInstance(Instant now, int onlineParticipants)
      throws SQLException {
    WorldBossService.BossInstance refreshed = reloadInstance(activeInstance.instanceId());
    if (refreshed != null) {
      activeInstance = refreshed;
    }
    if ("KILLED".equals(activeInstance.status())) {
      lockSettled(LifecycleState.KILLED, activeInstance, now, "boss_killed");
      return buildSnapshot(now, trackedWindow, isAdmissionAllowed(trackedWindow, onlineParticipants));
    }
    Instant end = Instant.ofEpochSecond(activeInstance.windowEndEpoch());
    if (!now.isBefore(end) || "EXPIRED".equals(activeInstance.status())) {
      WorldBossService.expireOverdue(db, now);
      WorldBossService.BossInstance frozen = reloadInstance(activeInstance.instanceId());
      if (frozen != null) {
        activeInstance = frozen;
      }
      lockSettled(LifecycleState.ESCAPED, activeInstance, now, "window_timeout_escaped");
      return buildSnapshot(now, trackedWindow, isAdmissionAllowed(trackedWindow, onlineParticipants));
    }
    return buildSnapshot(now, trackedWindow, isAdmissionAllowed(trackedWindow, onlineParticipants));
  }

  private LifecycleSnapshot tickNonActiveWindow(
      Instant now, int onlineParticipants, WorldBossCatalog.Window window) throws SQLException {
    boolean admitted = isAdmissionAllowed(window, onlineParticipants);
    if (isTerminalState() && sameWindow(trackedWindow, window)) {
      return buildSnapshot(now, trackedWindow, admitted);
    }
    if (window.contains(now)) {
      return enterActiveIfAdmitted(now, window, admitted);
    }
    Instant previewStart = window.starts().minusSeconds(previewLeadSeconds);
    if (!now.isBefore(previewStart) && now.isBefore(window.starts())) {
      trackedWindow = window;
      activeInstance = null;
      transitionTo(LifecycleState.PREVIEW, 0L, now, "preview_countdown");
      return buildSnapshot(now, window, admitted);
    }
    if (isTerminalState()) {
      return buildSnapshot(now, trackedWindow, admitted);
    }
    trackedWindow = window;
    transitionTo(LifecycleState.IDLE, 0L, now, "awaiting_preview");
    return buildSnapshot(now, window, admitted);
  }

  private LifecycleSnapshot enterActiveIfAdmitted(
      Instant now, WorldBossCatalog.Window window, boolean admitted) throws SQLException {
    trackedWindow = window;
    if (!admitted) {
      transitionTo(LifecycleState.PREVIEW, 0L, now, "waiting_minimum_members");
      return buildSnapshot(now, window, false);
    }
    Optional<WorldBossService.BossInstance> spawned =
        WorldBossService.spawnForWindow(db, catalog, now, bossIndex, bossLevel);
    if (spawned.isEmpty()) {
      transitionTo(LifecycleState.IDLE, 0L, now, "spawn_unavailable");
      return buildSnapshot(now, window, true);
    }
    activeInstance = spawned.get();
    enrageTracker.reset(activeInstance.instanceId());
    if ("KILLED".equals(activeInstance.status())) {
      lockSettled(LifecycleState.KILLED, activeInstance, now, "already_killed");
      return buildSnapshot(now, window, true);
    }
    if ("EXPIRED".equals(activeInstance.status())) {
      lockSettled(LifecycleState.ESCAPED, activeInstance, now, "already_expired");
      return buildSnapshot(now, window, true);
    }
    transitionTo(LifecycleState.ACTIVE, activeInstance.instanceId(), now, "window_opened");
    return buildSnapshot(now, window, true);
  }

  public synchronized Optional<SettlementEvent> syncAfterDamage(
      WorldBossService.DamageResult damageResult,
      long finisherCharacterId,
      String finisherName,
      Instant now)
      throws SQLException {
    Objects.requireNonNull(damageResult, "damageResult");
    Objects.requireNonNull(now, "now");
    if (activeInstance == null) {
      return Optional.empty();
    }
    WorldBossService.BossInstance reloaded = reloadInstance(activeInstance.instanceId());
    if (reloaded != null) {
      activeInstance = reloaded;
    }
    if (damageResult.killedNow() || "KILLED".equals(damageResult.status())) {
      return lockSettled(
          LifecycleState.KILLED, activeInstance, finisherCharacterId, finisherName, now, "boss_killed");
    }
    if ("EXPIRED".equals(damageResult.status())) {
      return lockSettled(
          LifecycleState.ESCAPED, activeInstance, 0L, "", now, "window_timeout_escaped");
    }
    return Optional.empty();
  }

  public synchronized LifecycleSnapshot currentSnapshot(Instant now) {
    Objects.requireNonNull(now, "now");
    return buildSnapshot(now, trackedWindow, admissionPolicy == AdmissionPolicy.SOLO_ALLOW_LOW_ACTIVITY);
  }

  public boolean isAdmissionAllowed(WorldBossCatalog.Window window, int onlineParticipants) {
    if (window == null || onlineParticipants <= 0) {
      return false;
    }
    if (admissionPolicy == AdmissionPolicy.SOLO_ALLOW_LOW_ACTIVITY) {
      return true;
    }
    return onlineParticipants >= window.minimumMembers();
  }

  public synchronized LifecycleState state() {
    return state;
  }

  public synchronized Optional<WorldBossService.BossInstance> activeInstance() {
    return Optional.ofNullable(activeInstance);
  }

  public L017EnragePhaseTracker enrageTracker() {
    return enrageTracker;
  }

  public WorldBossCatalog catalog() {
    return catalog;
  }

  public Database database() {
    return db;
  }

  public AdmissionPolicy admissionPolicy() {
    return admissionPolicy;
  }

  private Optional<SettlementEvent> lockSettled(
      LifecycleState outcome, WorldBossService.BossInstance inst, Instant now, String reason) {
    return lockSettled(
        outcome, inst, inst.finishCharacterId(), inst.finishPlayerName(), now, reason);
  }

  private Optional<SettlementEvent> lockSettled(
      LifecycleState outcome,
      WorldBossService.BossInstance inst,
      long finishCid,
      String finishName,
      Instant now,
      String reason) {
    transitionTo(outcome, inst.instanceId(), now, reason);
    if (settledInstanceId == inst.instanceId()) {
      return Optional.empty();
    }
    settledInstanceId = inst.instanceId();
    long finalCid = inst.finishCharacterId() > 0L ? inst.finishCharacterId() : finishCid;
    String finalName = resolveFinisherName(inst.finishPlayerName(), finishName);
    SettlementEvent event =
        new SettlementEvent(
            inst.instanceId(),
            outcome,
            outcome == LifecycleState.KILLED,
            inst.currentHp(),
            inst.maxHp(),
            finalCid,
            finalName,
            now);
    if (settlementListener != null) {
      settlementListener.accept(event);
    }
    return Optional.of(event);
  }

  private void transitionTo(LifecycleState next, long instanceId, Instant now, String reason) {
    if (state == next) {
      return;
    }
    LifecycleState prev = state;
    state = next;
    if (stateListener != null) {
      stateListener.accept(new StateTransitionEvent(prev, next, instanceId, now, reason));
    }
  }

  private LifecycleSnapshot buildSnapshot(
      Instant now, WorldBossCatalog.Window window, boolean admitted) {
    long instId = activeInstance != null ? activeInstance.instanceId() : 0L;
    long maxHp = activeInstance != null ? activeInstance.maxHp() : 0L;
    long curHp = activeInstance != null ? activeInstance.currentHp() : 0L;
    long previewSec = 0L;
    long battleSec = 0L;
    if (state == LifecycleState.PREVIEW && window != null) {
      previewSec = Math.max(0L, window.starts().getEpochSecond() - now.getEpochSecond());
    } else if (state == LifecycleState.ACTIVE && activeInstance != null) {
      battleSec = Math.max(0L, activeInstance.windowEndEpoch() - now.getEpochSecond());
    }
    Instant wStart = window != null ? window.starts() : null;
    Instant wEnd = window != null ? window.ends() : null;
    int minMembers = window != null ? window.minimumMembers() : 0;
    return new LifecycleSnapshot(
        state,
        instId,
        bossIndex,
        bossLevel,
        maxHp,
        curHp,
        enrageTracker.currentPhase(),
        previewSec,
        battleSec,
        wStart,
        wEnd,
        minMembers,
        admitted,
        now);
  }

  private WorldBossService.BossInstance reloadInstance(long instanceId) throws SQLException {
    try (Connection conn = db.open()) {
      return WorldBossService.findById(conn, instanceId).orElse(null);
    }
  }

  private boolean isTerminalState() {
    return state == LifecycleState.KILLED || state == LifecycleState.ESCAPED;
  }

  private static String resolveFinisherName(String instName, String fallback) {
    if (instName != null && !instName.isEmpty()) {
      return instName;
    }
    return fallback == null ? "" : fallback;
  }

  private static boolean sameWindow(WorldBossCatalog.Window a, WorldBossCatalog.Window b) {
    return a != null && b != null && a.starts().equals(b.starts()) && a.ends().equals(b.ends());
  }
}

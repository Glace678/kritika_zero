/* 【模块职责】作为 L021 副本动态事件总装门面，以 String roomInstanceId 统一编排总线、Buff 桥接、Boss 锁血、隐藏波次与竞速引擎。
 * 【上游入口与下游输出】宿主战斗、波次、房间生命周期与结算入口单行调用本类；全部动态推帧与重连快照统一经 RoomDynamicPushBus 发出。
 * 【线程模型与不变量】并发安全；退房/退役统一清理四组件状态并阻断延迟鬼影帧；所有房间推帧严格单调 eventSeq 且零串房。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整总装接口或快照装配后须运行 build.py 与 L021StageDynamicCoordinatorTest。
 */

package org.jfzr.expansion.l021;

import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.expansion.l021.BossPhaseStateMachine.BreakWindowDecision;
import org.jfzr.expansion.l021.BossPhaseStateMachine.DamageDecision;
import org.jfzr.expansion.l021.BossPhaseStateMachine.PhaseConfig;
import org.jfzr.expansion.l021.HiddenWaveWarningScheduler.DelayScheduler;
import org.jfzr.expansion.l021.HiddenWaveWarningScheduler.ScheduleResult;
import org.jfzr.expansion.l021.HiddenWaveWarningScheduler.WaveSlotKey;
import org.jfzr.expansion.l021.RoomDynamicPushBus.MemberEndpoint;
import org.jfzr.expansion.l021.RoomDynamicPushBus.RejoinDeliveryReceipt;
import org.jfzr.expansion.l021.RoomReconnectSnapshot.BossPhaseView;
import org.jfzr.expansion.l021.RoomReconnectSnapshot.HiddenWaveWarningView;
import org.jfzr.expansion.l021.RoomReconnectSnapshot.StateProvider;
import org.jfzr.expansion.l021.RoomReconnectSnapshot.TimeAttackView;
import org.jfzr.protocol.P12ConditionalS2cCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

/**
 * Unified room-scoped coordinator facade for L021 stage dynamic systems.
 *
 * <p>Coordinates {@link RoomDynamicPushBus}, {@link BuffDurationRoomScopedBridge},
 * {@link BossPhaseStateMachine}, {@link HiddenWaveWarningScheduler}, and per-room
 * {@link AuthoritativeTimeAttackController} instances under a single {@code String roomInstanceId}
 * key, routing every dynamic S2C push frame through {@link RoomDynamicPushBus}.
 */
public final class L021StageDynamicCoordinator {
  private final RoomDynamicPushBus pushBus;
  private final BuffDurationRoomScopedBridge buffBridge;
  private final BossPhaseStateMachine bossPhaseMachine;
  private final HiddenWaveWarningScheduler hiddenWaveScheduler;
  private final ConcurrentHashMap<String, AuthoritativeTimeAttackController> timeAttacks =
      new ConcurrentHashMap<>();
  private final LongSupplier nanoClock;
  private final LongSupplier wallClockMillis;
  private volatile BuffTickScheduler buffScheduler;

  public L021StageDynamicCoordinator(ScheduledExecutorService executor) {
    this(
        HiddenWaveWarningScheduler.fromExecutor(executor),
        System::nanoTime,
        System::currentTimeMillis,
        PhaseConfig.defaults());
  }

  public L021StageDynamicCoordinator(
      DelayScheduler delayScheduler, LongSupplier nanoClock, LongSupplier wallClockMillis) {
    this(delayScheduler, nanoClock, wallClockMillis, PhaseConfig.defaults());
  }

  public L021StageDynamicCoordinator(
      DelayScheduler delayScheduler,
      LongSupplier nanoClock,
      LongSupplier wallClockMillis,
      PhaseConfig bossPhaseConfig) {
    Objects.requireNonNull(delayScheduler, "delayScheduler must not be null");
    this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock must not be null");
    this.wallClockMillis =
        Objects.requireNonNull(wallClockMillis, "wallClockMillis must not be null");
    Objects.requireNonNull(bossPhaseConfig, "bossPhaseConfig must not be null");
    this.pushBus = new RoomDynamicPushBus();
    this.buffBridge = new BuffDurationRoomScopedBridge(pushBus);
    this.bossPhaseMachine = new BossPhaseStateMachine(0L, bossPhaseConfig);
    this.hiddenWaveScheduler = new HiddenWaveWarningScheduler(delayScheduler, this.nanoClock);
  }

  /** Creates a new room with an auto-generated immutable {@code roomInstanceId}. */
  public String createRoom() {
    return pushBus.createRoom();
  }

  /** Creates a new room with the specified {@code roomInstanceId} and returns its generation. */
  public long createRoom(String roomInstanceId) {
    return pushBus.createRoom(roomInstanceId);
  }

  /** Joins a member endpoint into {@code roomInstanceId}. */
  public long joinMember(String roomInstanceId, MemberEndpoint member) {
    return pushBus.joinMember(roomInstanceId, member);
  }

  /** Convenience overload binding a live {@link Session} into {@code roomInstanceId}. */
  public long joinMember(
      String roomInstanceId, Session session, Consumer<Packet> packetSender) {
    return pushBus.joinMember(roomInstanceId, MemberEndpoint.forSession(session, packetSender));
  }

  /** Binds an actor serial (player or NPC/Boss) to {@code roomInstanceId} for 0x7E42 routing. */
  public void bindActor(int actorSerial, String roomInstanceId) {
    buffBridge.bindActor(actorSerial, roomInstanceId);
  }

  /** Removes a member from {@code roomInstanceId} immediately so subsequent frames never reach it. */
  public boolean leaveMember(String roomInstanceId, String sessionId) {
    return pushBus.leaveMember(roomInstanceId, sessionId);
  }

  /**
   * Removes a member from {@code roomInstanceId} and automatically retires the room if no active
   * members remain.
   */
  public boolean leaveMemberAndRetireIfEmpty(String roomInstanceId, String sessionId) {
    boolean left = pushBus.leaveMember(roomInstanceId, sessionId);
    if (roomInstanceId != null && pushBus.activeMembers(roomInstanceId).isEmpty()) {
      retireRoom(roomInstanceId);
    }
    return left;
  }

  /**
   * Retires {@code roomInstanceId} across all coordinated L021 components, cancelling pending
   * hidden waves, clearing Boss state, unbinding Buff actors, and invalidating room generation.
   */
  public void retireRoom(String roomInstanceId) {
    if (roomInstanceId == null || roomInstanceId.isBlank()) {
      return;
    }
    pushBus.retireRoom(roomInstanceId);
    buffBridge.unbindRoomActors(roomInstanceId);
    hiddenWaveScheduler.clearRoom(roomInstanceId);
    bossPhaseMachine.clearRoom(roomInstanceId);
    timeAttacks.remove(roomInstanceId);
  }

  /** Binds the server-wide {@link BuffTickScheduler} used to collect 0x7E42 reconnect snapshots. */
  public void bindBuffScheduler(BuffTickScheduler scheduler) {
    this.buffScheduler = scheduler;
  }

  /** Returns the room-scoped packet emitter to pass into {@link BuffTickScheduler}'s constructor. */
  public Consumer<Packet> buffPacketEmitter() {
    return buffBridge.packetEmitter();
  }

  /**
   * Evaluates incoming Boss damage for atomic phase-lock clamping and broadcasts all resulting
   * S2C frames ({@code 0x79D9}, {@code 0x7E6B}, {@code 0x3105}, {@code 0x6009}) through
   * {@link RoomDynamicPushBus}.
   */
  public DamageDecision onBossDamage(
      String roomInstanceId,
      int bossSerial,
      double currentHp,
      double maxHp,
      double incomingDamage,
      long nowNanos) {
    DamageDecision decision =
        bossPhaseMachine.evaluateIncomingDamage(
            roomInstanceId, bossSerial, currentHp, maxHp, incomingDamage, nowNanos);
    broadcastFrames(roomInstanceId, decision.frames());
    return decision;
  }

  /**
   * Handles an alive Boss toughness-break edge and broadcasts {@code 0x7E42} + {@code 0x3105}
   * through {@link RoomDynamicPushBus}.
   */
  public BreakWindowDecision onBossToughnessBroken(
      String roomInstanceId, int bossSerial, long durationNanos, long nowNanos) {
    BreakWindowDecision decision =
        bossPhaseMachine.onToughnessBroken(roomInstanceId, bossSerial, durationNanos, nowNanos);
    broadcastFrames(roomInstanceId, decision.frames());
    return decision;
  }

  /**
   * Schedules a hidden wave with 3-second advance warning and generation-guarded broadcast on
   * {@link RoomDynamicPushBus}, preventing ghost frames if the room retires before firing.
   */
  public ScheduleResult scheduleHiddenWave(
      String roomInstanceId,
      long sectorEpoch,
      String waveSlotKey,
      long spawnDelayNanos,
      Packet warningPacket,
      Runnable spawnAction) {
    Objects.requireNonNull(warningPacket, "warningPacket must not be null");
    Objects.requireNonNull(spawnAction, "spawnAction must not be null");
    long capturedGeneration = pushBus.roomGeneration(roomInstanceId);
    if (capturedGeneration <= 0L || pushBus.isRetired(roomInstanceId)) {
      return ScheduleResult.rejected();
    }
    WaveSlotKey slotKey = new WaveSlotKey(roomInstanceId, sectorEpoch, waveSlotKey);
    Runnable guardedWarning =
        () -> pushBus.broadcastGuarded(roomInstanceId, capturedGeneration, warningPacket);
    Runnable guardedSpawn =
        () -> runIfGenerationActive(roomInstanceId, capturedGeneration, spawnAction);
    return hiddenWaveScheduler.scheduleHiddenWave(
        slotKey, spawnDelayNanos, guardedWarning, guardedSpawn);
  }

  /**
   * Convenience overload that broadcasts both {@code warningPacket} and {@code spawnPacket}
   * through {@link RoomDynamicPushBus#broadcastGuarded}.
   */
  public ScheduleResult scheduleHiddenWave(
      String roomInstanceId,
      long sectorEpoch,
      String waveSlotKey,
      long spawnDelayNanos,
      Packet warningPacket,
      Packet spawnPacket) {
    Objects.requireNonNull(spawnPacket, "spawnPacket must not be null");
    long capturedGeneration = pushBus.roomGeneration(roomInstanceId);
    if (capturedGeneration <= 0L || pushBus.isRetired(roomInstanceId)) {
      return ScheduleResult.rejected();
    }
    return scheduleHiddenWave(
        roomInstanceId,
        sectorEpoch,
        waveSlotKey,
        spawnDelayNanos,
        warningPacket,
        () -> pushBus.broadcastGuarded(roomInstanceId, capturedGeneration, spawnPacket));
  }

  /**
   * Creates, registers, and starts a room-scoped {@link AuthoritativeTimeAttackController} whose
   * output frames ({@code 0xE25C}, {@code 0x2EB7}, {@code 0x4719}, {@code 0xDF84}, {@code 0xF51E})
   * are routed through {@link RoomDynamicPushBus#broadcastGuarded}.
   */
  public AuthoritativeTimeAttackController startTimeAttack(
      String roomInstanceId, String stageId, String timeAttackId, long durationSeconds) {
    long capturedGeneration = pushBus.roomGeneration(roomInstanceId);
    if (capturedGeneration <= 0L || pushBus.isRetired(roomInstanceId)) {
      throw new IllegalStateException("Cannot start time-attack for inactive room: " + roomInstanceId);
    }
    AuthoritativeTimeAttackController controller =
        new AuthoritativeTimeAttackController(
            stageId,
            timeAttackId,
            durationSeconds,
            AuthoritativeTimeAttackController.DEFAULT_MILESTONES_SECONDS,
            nanoClock,
            wallClockMillis,
            packet -> pushBus.broadcastGuarded(roomInstanceId, capturedGeneration, packet));
    timeAttacks.put(roomInstanceId, controller);
    controller.start();
    return controller;
  }

  /** Advances the room's time-attack state machine using the authoritative monotonic clock. */
  public List<Packet> tickTimeAttack(String roomInstanceId) {
    AuthoritativeTimeAttackController controller = activeTimeAttack(roomInstanceId);
    if (controller == null) {
      return List.of();
    }
    return controller.tick();
  }

  /** Records authoritative stage DPS and broadcasts {@code 0x4719} when active and changed. */
  public List<Packet> recordTimeAttackDps(String roomInstanceId, long dpsPoint) {
    AuthoritativeTimeAttackController controller = activeTimeAttack(roomInstanceId);
    if (controller == null) {
      return List.of();
    }
    return controller.recordDps(dpsPoint);
  }

  /** Pre-settlement clear gate: returns {@code true} if no timer exists or clear is within limit. */
  public boolean canAcceptClear(String roomInstanceId) {
    AuthoritativeTimeAttackController controller = activeTimeAttack(roomInstanceId);
    return controller == null || controller.canAcceptClear();
  }

  /** Completes the room's time-attack clear and emits completion {@code 0x2EB7}. */
  public List<Packet> completeTimeAttackClear(String roomInstanceId) {
    AuthoritativeTimeAttackController controller = activeTimeAttack(roomInstanceId);
    if (controller == null) {
      return List.of();
    }
    return controller.completeClear();
  }

  /**
   * Builds a {@link RoomReconnectSnapshot.StateProvider} capturing real state from all coordinated
   * L021 components for {@code roomInstanceId}.
   */
  public StateProvider stateProvider() {
    return roomId -> captureSnapshot(roomId, buffScheduler, nanoClock.getAsLong(), wallClockMillis.getAsLong());
  }

  /** Builds a {@link RoomReconnectSnapshot.StateProvider} with an explicit scheduler and clocks. */
  public StateProvider stateProvider(
      BuffTickScheduler scheduler, long nowNanos, long nowMs) {
    return roomId -> captureSnapshot(roomId, scheduler, nowNanos, nowMs);
  }

  /**
   * Atomically re-registers a reconnecting member and delivers the complete ordered reconnect
   * snapshot ({@code 0x3105 -> 0x7E6B -> 0x2EB7 -> 0x7E42* -> 0x08F3}) via
   * {@link RoomDynamicPushBus#onMemberRejoin}.
   */
  public RejoinDeliveryReceipt onMemberRejoin(String roomInstanceId, MemberEndpoint member) {
    return pushBus.onMemberRejoin(roomInstanceId, member, stateProvider());
  }

  /** Rejoins a member using an explicit {@link BuffTickScheduler} for {@code 0x7E42} collection. */
  public RejoinDeliveryReceipt onMemberRejoin(
      String roomInstanceId, MemberEndpoint member, BuffTickScheduler scheduler) {
    StateProvider provider =
        roomId -> captureSnapshot(roomId, scheduler, nanoClock.getAsLong(), wallClockMillis.getAsLong());
    return pushBus.onMemberRejoin(roomInstanceId, member, provider);
  }

  /** Convenience overload rejoining a live {@link Session} with automatic snapshot delivery. */
  public RejoinDeliveryReceipt onMemberRejoin(
      String roomInstanceId, Session session, Consumer<Packet> packetSender) {
    return onMemberRejoin(roomInstanceId, MemberEndpoint.forSession(session, packetSender));
  }

  public RoomDynamicPushBus pushBus() {
    return pushBus;
  }

  public BuffDurationRoomScopedBridge buffBridge() {
    return buffBridge;
  }

  public BossPhaseStateMachine bossPhaseMachine() {
    return bossPhaseMachine;
  }

  public HiddenWaveWarningScheduler hiddenWaveScheduler() {
    return hiddenWaveScheduler;
  }

  public AuthoritativeTimeAttackController timeAttackController(String roomInstanceId) {
    return roomInstanceId == null ? null : timeAttacks.get(roomInstanceId);
  }

  public Set<String> activeMembers(String roomInstanceId) {
    return pushBus.activeMembers(roomInstanceId);
  }

  private RoomReconnectSnapshot captureSnapshot(
      String roomInstanceId, BuffTickScheduler scheduler, long nowNanos, long nowMs) {
    BossPhaseView bossView = bossPhaseMachine.snapshotView(roomInstanceId, nowNanos);
    AuthoritativeTimeAttackController controller = timeAttacks.get(roomInstanceId);
    TimeAttackView timeAttackView = controller == null ? null : controller.snapshotView(nowNanos);
    List<P12ConditionalS2cCodec.ChangeBuffDurationData> activeBuffs =
        scheduler == null
            ? List.of()
            : buffBridge.collectActiveBuffFrames(scheduler, roomInstanceId, nowMs);
    HiddenWaveWarningView waveView = hiddenWaveScheduler.snapshotView(roomInstanceId, nowMs);
    return new RoomReconnectSnapshot(
        roomInstanceId, bossView, timeAttackView, activeBuffs, waveView);
  }

  private AuthoritativeTimeAttackController activeTimeAttack(String roomInstanceId) {
    if (roomInstanceId == null || pushBus.isRetired(roomInstanceId)) {
      return null;
    }
    return timeAttacks.get(roomInstanceId);
  }

  private void broadcastFrames(String roomInstanceId, List<Packet> frames) {
    if (frames == null || frames.isEmpty()) {
      return;
    }
    for (Packet frame : frames) {
      pushBus.broadcastToRoom(roomInstanceId, frame);
    }
  }

  private void runIfGenerationActive(
      String roomInstanceId, long expectedGeneration, Runnable action) {
    if (pushBus.isRetired(roomInstanceId)) {
      return;
    }
    if (pushBus.roomGeneration(roomInstanceId) != expectedGeneration) {
      return;
    }
    action.run();
  }
}

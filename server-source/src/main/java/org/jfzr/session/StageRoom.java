/* 【模块职责】为一次房间生命期持有战斗、表现指标、波次执行器，杜绝跨人和跨局复用。
 * 【上游入口与下游输出】Session 换房时替换实例；0x59CB 路由和清场检查读取本房间的执行器。
 * 【线程模型与不变量】确切房间提供所有者事件循环边界；保留战斗锁与旧许可，锁内只读不可变波次快照。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增转场时同步检查旧回调失效，跑 StageWaveRegression。
 */

package org.jfzr.session;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jfzr.game.VerifiedPracticeEntry;
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageObservation;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.world.stage.StageTransferHistory;
import org.jfzr.world.stage.StageWaveRuntime;

/**
 * Strong ownership, not a process-wide table keyed by account, channel, or worker thread. Rooms can
 * outlive a single member when party support explicitly shares an instance.
 */
public final class StageRoom {
  private static final AtomicLong NEXT_STAGE_INSTANCE_ID = new AtomicLong();
  private final long stageInstanceId;
  private final Session owner;
  private final StageWaveSerials waveSerials;
  private final StageCombatState combat;
  private record EntryMarker(byte[] body, long generation, int role, int player, String run) {
    boolean current(Session session, long entryGeneration) {
      return generation == entryGeneration && role == session.characterId()
          && player == session.playerSerial() && Objects.equals(run, session.dungeonRunId());
    }
  }
  private static final Method WAVE_INVALIDATE = resolveWaveInvalidate();
  private final AtomicBoolean retired = new AtomicBoolean(false);
  private volatile Thread retiringThread;
  private volatile EntryMarker pendingRoster;
  private volatile StageCombatState.EntryRoster initialRoster;
  private volatile VerifiedPracticeEntry.RoomProof practice;
  private volatile AuthoredPracticeScene authoredScene;
  private volatile ParallelMazeRules.RouteSession mazeRouteSession;
  private static final boolean OBSERVE = Boolean.getBoolean("jfzr.zenith.observeStage");
  private static final long SAMPLE_NANOS = 16_666_667L;
  private volatile StageObservation observation;
  private volatile String observedRun;
  private volatile String observedSector;
  private long observedEpoch;

  private static Method resolveWaveInvalidate() {
    try {
      Method method = StageWaveRuntime.class.getDeclaredMethod("invalidate");
      method.setAccessible(true);
      return method;
    } catch (ReflectiveOperationException failure) {
      throw new ExceptionInInitializerError(failure);
    }
  }

  public static boolean observationEnabled() {
    return OBSERVE;
  }

  public void enableObservation() {
    if (!OBSERVE || !onOwnerLane() || !available()) {
      return;
    }
    if (observation != null && sameObservation()) {
      return;
    }
    if (combat.sectorAliveCount() == 0) {
      return;
    }
    observedRun = owner.dungeonRunId();
    observedSector = owner.combatSector();
    observedEpoch = combat.settlementEpoch();
    observation = new StageObservation();
    schedule(observation);
  }

  private void schedule(StageObservation captured) {
    try {
      owner.channel().eventLoop().schedule(() -> sample(captured), SAMPLE_NANOS, TimeUnit.NANOSECONDS);
    } catch (RejectedExecutionException closing) {
      observation = null;
    }
  }

  private void sample(StageObservation captured) {
    if (captured != observation) {
      return;
    }
    if (!onOwnerLane() || !available() || !sameObservation()) {
      observation = null;
      return;
    }
    combat.observeStage(captured.next(System.nanoTime(), initialRoster()));
    schedule(captured);
  }

  public List<StageObservation.Frame> observation() {
    if (!onOwnerLane() || !available() || observation == null || !sameObservation()) {
      return List.of();
    }
    return observation.read();
  }

  private boolean available() {
    return owner.channel().isActive() && !owner.shutdownRequested() && !owner.villageEntry()
        && owner.dungeonRunId() != null && owner.combatSector() != null;
  }

  private boolean sameObservation() {
    return combat.settlementEpoch() == observedEpoch && Objects.equals(owner.dungeonRunId(), observedRun)
        && Objects.equals(owner.combatSector(), observedSector);
  }

  void clearMonsterHpOnOwner() {
    if (retired.get()) {
      return;
    }
    if (owner.channel() == null || onOwnerLane()) {
      combat.clearMonsterHp();
    } else {
      runOnOwner(combat::clearMonsterHp);
    }
  }

  private boolean onOwnerLane() {
    var channel = owner.channel();
    return !retired.get() && channel != null && channel.isRegistered()
        && channel.eventLoop().inEventLoop() && owner.stageRoom() == this;
  }

  StageRoom(Session owner) {
    this.stageInstanceId = NEXT_STAGE_INSTANCE_ID.incrementAndGet();
    this.owner = owner;
    if (owner.channel() == null) {
      waveSerials = StageWaveSerials.offline();
      combat = StageCombatState.detached(waveSerials);
    } else {
      waveSerials = new StageWaveSerials(this::requireOwnerLane);
      combat = StageCombatState.live(waveSerials, this::requireOwnerLane);
    }
  }

  /**
   * Route a command for this exact room. A role change or closed channel makes queued work inert.
   * This boundary does not replace battle locking or capabilities checked inside the command.
   */
  public void runOnOwner(Runnable task) {
    var channel = owner.channel();
    if (retired.get() || channel == null || !channel.isRegistered() || owner.stageRoom() != this) {
      return;
    }
    var lane = channel.eventLoop();
    if (lane.inEventLoop()) {
      runIfCurrent(task);
      return;
    }
    try {
      lane.execute(() -> runIfCurrent(task));
    } catch (RejectedExecutionException closing) {
      return;
    }
  }

  private void runIfCurrent(Runnable task) {
    if (!retired.get() && owner.channel().isActive() && owner.stageRoom() == this) {
      task.run();
    }
  }

  /** Normal owner departures cancel this room's timers before the session publishes its replacement. */
  void retireWavesOnOwner() {
    retireDeparting();
  }

  /** 幂等退役离场房间：无论同线程还是跨线程离房，均可靠清空波次定时器、观察采样、怪物血量与波次序号。 */
  public void retireDeparting() {
    if (!retired.compareAndSet(false, true)) {
      return;
    }
    clearRoomReferences();
    var channel = owner.channel();
    if (channel == null || !channel.isRegistered()) {
      retireState();
      return;
    }
    var lane = channel.eventLoop();
    if (lane.inEventLoop()) {
      retireState();
      return;
    }
    try {
      lane.execute(this::retireState);
    } catch (RejectedExecutionException closing) {
      retireState();
    }
  }

  private void clearRoomReferences() {
    pendingRoster = null;
    initialRoster = null;
    observation = null;
    observedRun = null;
    observedSector = null;
    practice = null;
    authoredScene = null;
    mazeRouteSession = null;
  }

  private void retireState() {
    retiringThread = Thread.currentThread();
    try {
      clearRoomReferences();
      retireWaves();
      combat.clearMonsterHp();
      waveSerials.retire();
    } finally {
      retiringThread = null;
    }
  }

  private void retireWaves() {
    var channel = owner.channel();
    if (channel != null && channel.isRegistered() && channel.eventLoop().inEventLoop()
        && owner.stageRoom() == this) {
      try {
        waves.reset(owner);
        return;
      } catch (IllegalStateException replaced) {
        invalidateWaves();
        return;
      }
    }
    invalidateWaves();
  }

  private void invalidateWaves() {
    try {
      WAVE_INVALIDATE.invoke(waves);
    } catch (ReflectiveOperationException failure) {
      throw new IllegalStateException("Failed to invalidate departing wave runtime", failure);
    }
    waveSerials.retire();
  }

  /** The normal load producer gives the exact body an owner-scoped pending observation marker. */
  public void prepareInitialRoster(byte[] loadEndBody) {
    if (onOwnerLane() && available() && initialRoster() == null) {
      pendingRoster = new EntryMarker(loadEndBody, combat.sectorEntryGeneration(),
          owner.characterId(), owner.playerSerial(), owner.dungeonRunId());
    }
  }

  /** Commit only after the marked load frame reaches the normal local outbound write path. */
  public void finishInitialRoster(byte[] loadEndBody) {
    if (!onOwnerLane() || !available() || pendingRoster == null || pendingRoster.body() != loadEndBody) {
      return;
    }
    var marker = pendingRoster;
    pendingRoster = null;
    if (marker.current(owner, combat.sectorEntryGeneration())) {
      initialRoster = combat.captureEntryRoster(owner, marker.generation());
    }
  }

  /** Immutable actor facts at initial actor-load time, not live death/clearance authority. */
  public StageCombatState.EntryRoster initialRoster() {
    var roster = initialRoster;
    if (roster != null && !retired.get() && owner.stageRoom() == this && owner.channel().isActive()
        && roster.generation() == combat.sectorEntryGeneration()) {
      return roster;
    }
    return null;
  }

  private final StageTransferHistory transfers = new StageTransferHistory();

  public StageTransferHistory transfers() {
    return transfers;
  }

  private final StageWaveRuntime waves = new StageWaveRuntime();

  public StageWaveRuntime waves() {
    return waves;
  }

  private void requireOwnerLane() {
    if (onOwnerLane()) {
      return;
    }
    if (retired.get() && retiringThread == Thread.currentThread()) {
      return;
    }
    throw new IllegalStateException("Room mutation requires the current room owner");
  }

  public void bindPractice(VerifiedPracticeEntry.RoomProof proof) {
    requireOwnerLane();
    practice = Objects.requireNonNull(proof);
  }

  public void bindMazeRoute(ParallelMazeRules.Route route) {
    requireOwnerLane();
    mazeRouteSession = Objects.requireNonNull(route, "route").openSession();
  }

  public ParallelMazeRules.RouteSession mazeRouteSession() {
    if (retired.get() || owner.stageRoom() != this) {
      return null;
    }
    return mazeRouteSession;
  }

  public void scheduleAuthoredPractice(org.jfzr.physics.authored.PracticeSceneBackend backend) {
    if (backend == null || !onOwnerLane() || !available()) {
      return;
    }
    if (authoredScene == null) {
      authoredScene = new AuthoredPracticeScene(this, owner);
    }
    authoredScene.paid(backend);
  }

  public AuthoredPracticeScene.View authoredPracticeView() {
    if (authoredScene == null || !onOwnerLane() || !available()) {
      return null;
    }
    return authoredScene.view();
  }

  public VerifiedPracticeEntry.RoomProof practice() {
    if (!onOwnerLane() || !available()) {
      return null;
    }
    return practice;
  }

  public long stageInstanceId() {
    return stageInstanceId;
  }

  public StageWaveSerials waveSerials() {
    return waveSerials;
  }

  private final org.jfzr.balance.RunMetrics metrics = new org.jfzr.balance.RunMetrics();

  public org.jfzr.balance.RunMetrics metrics() {
    return metrics;
  }

  public StageCombatState combat() {
    return combat;
  }
}

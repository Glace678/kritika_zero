// 【模块职责】协调合法房间所有者的移动、读条、技能消耗与练习状态。
// 【上游入口与下游输出】从 StageRoom 的房间对象接入，继续使用原有协议、公式表和结算器。
// 【线程模型与不变量】实时房间保留所有者事件循环；离线模式使用同一房间监视器，不以领域对象替代原锁。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更须核对房间所有权、重复帧与重置代次，不能预判玩家输入。
package org.jfzr.protocol;

import org.jfzr.combat.NativeLaunchBook;
import org.jfzr.combat.SkillBlessingBook;
import org.jfzr.combat.SkillCast;

import java.util.HashMap;
import java.util.Map;
import java.util.WeakHashMap;
import org.jfzr.combat.EncounterGeometry;
import org.jfzr.combat.HitFeedbackValidator;
import org.jfzr.data.Database;
import org.jfzr.fairplay.Signal;
import org.jfzr.physics.Vec;
import org.jfzr.session.Session;

public final class StageCombatCoordinator {
  public static final long COMBO_DECAY_NANOS = 4_000_000_000L;
  private static final int OP_REBIRTH_POS = 0x0968;
  private static final double NPC_FACING_THRESHOLD = 0.5;
  static final String NPC_MAX_SPEED_PROP = "jfzr.c15.npcMaxSpeed";
  static final String NPC_INITIAL_CREDIT_PROP = "jfzr.c15.npcInitialCredit";
  static final String NPC_MAX_BURST_CREDIT_PROP = "jfzr.c15.npcMaxBurstCredit";
  static final String NPC_MAX_STEP_DISTANCE_PROP = "jfzr.c15.npcMaxStepDistance";
  static final String NPC_MAX_VERTICAL_LIFT_PROP = "jfzr.c15.npcMaxVerticalLift";
  private static final double DEFAULT_NPC_MAX_SPEED = 600.0;
  private static final double DEFAULT_NPC_INITIAL_CREDIT = 200.0;
  private static final double DEFAULT_NPC_MAX_BURST_CREDIT = 300.0;
  private static final double DEFAULT_NPC_MAX_STEP_DISTANCE = 350.0;
  private static final double DEFAULT_NPC_MAX_VERTICAL_LIFT = 200.0;
  private static final WeakHashMap<StageCombatState, RoomFeedbackState> FEEDBACK_STATES =
      new WeakHashMap<>();

  public record ComboSnapshot(int comboCount, int maxCombo, long lastHitNanos) {}

  record NpcHeight(double currentY, double groundY) {}

  private static final class NpcPoseState {
    double x;
    double z;
    double faceX;
    double faceZ;
    double currentY;
    double groundY;
    long updatedAtNanos;
    double horizontalCredit;
    double spatialCredit;
    long creditTickNanos;

    NpcPoseState(double x, double y, double z, double faceX, double faceZ, long creditTickNanos) {
      this.x = x;
      this.z = z;
      this.faceX = faceX;
      this.faceZ = faceZ;
      this.currentY = y;
      this.groundY = y;
      double initialCredit = npcInitialCredit();
      this.horizontalCredit = initialCredit;
      this.spatialCredit = initialCredit;
      this.creditTickNanos = creditTickNanos;
    }
  }

  private static final class RoomFeedbackState {
    long entryGeneration;
    final Map<Integer, NpcPoseState> npcPoses = new HashMap<>();
    final Map<Integer, Long> counterWindows = new HashMap<>();
    int comboCount;
    int maxCombo;
    long lastHitNanos;
    boolean comboDirty;

    RoomFeedbackState(long entryGeneration) {
      this.entryGeneration = entryGeneration;
    }

    void resetSector(long nextGeneration) {
      entryGeneration = nextGeneration;
      npcPoses.clear();
      counterWindows.clear();
      comboCount = 0;
      maxCombo = 0;
      lastHitNanos = 0L;
      comboDirty = false;
    }
  }

  private static RoomFeedbackState feedbackState(StageCombatState room) {
    if (room == null) {
      return null;
    }
    RoomFeedbackState state;
    synchronized (FEEDBACK_STATES) {
      state = FEEDBACK_STATES.computeIfAbsent(
          room, r -> new RoomFeedbackState(r.sectors.entryGeneration));
    }
    synchronized (state) {
      long generation = room.sectors.entryGeneration;
      if (state.entryGeneration != generation) {
        state.resetSector(generation);
      }
    }
    return state;
  }

  static void registerNpcPose(
      StageCombatState room, int npcSerial, double x, double y, double z, double dx, double dz) {
    if (room == null || npcSerial == 0) {
      return;
    }
    RoomFeedbackState state = feedbackState(room);
    double safeX = Double.isFinite(x) ? x : Double.NaN;
    double safeY = Double.isFinite(y) ? y : Double.NaN;
    double safeZ = Double.isFinite(z) ? z : Double.NaN;
    double safeDx = Double.isFinite(dx) ? dx : Double.NaN;
    double safeDz = Double.isFinite(dz) ? dz : Double.NaN;
    long now = System.nanoTime();
    synchronized (state) {
      state.npcPoses.put(npcSerial, new NpcPoseState(safeX, safeY, safeZ, safeDx, safeDz, now));
    }
  }

  static void registerNpcBase(StageCombatState room, Session clientSession, int npcSerial) {
    if (room == null || npcSerial == 0) {
      return;
    }
    double x = Double.NaN;
    double y = Double.NaN;
    double z = Double.NaN;
    if (clientSession != null) {
      float[] npcPos = clientSession.lootPosition(npcSerial);
      if (npcPos != null && npcPos.length >= 3
          && Float.isFinite(npcPos[0]) && Float.isFinite(npcPos[1]) && Float.isFinite(npcPos[2])) {
        x = npcPos[0];
        y = npcPos[1];
        z = npcPos[2];
      } else {
        y = knownSessionHeight(clientSession, npcSerial);
      }
    }
    registerNpcPose(room, npcSerial, x, y, z, Double.NaN, Double.NaN);
  }

  static double knownSessionHeight(Session clientSession, int npcSerial) {
    if (clientSession == null) {
      return Double.NaN;
    }
    float[] npcPos = clientSession.lootPosition(npcSerial);
    if (npcPos != null && npcPos.length >= 3 && Float.isFinite(npcPos[1])) {
      return npcPos[1];
    }
    float[] scenePos = clientSession.scenePosition();
    if (scenePos != null && scenePos.length >= 3 && Float.isFinite(scenePos[1])) {
      return scenePos[1];
    }
    return Double.NaN;
  }

  static NpcHeight npcHeight(StageCombatState room, int npcSerial, long now, long maxAgeNanos) {
    RoomFeedbackState state = feedbackState(room);
    if (state == null || npcSerial == 0) {
      return null;
    }
    synchronized (state) {
      NpcPoseState pose = state.npcPoses.get(npcSerial);
      if (pose == null || !Double.isFinite(pose.currentY) || !Double.isFinite(pose.groundY)) {
        return null;
      }
      if (pose.updatedAtNanos != 0L && maxAgeNanos > 0L) {
        long age = now - pose.updatedAtNanos;
        if (age < 0L || age >= maxAgeNanos) {
          return null;
        }
      }
      return new NpcHeight(pose.currentY, pose.groundY);
    }
  }

  /**
   * 更新指定怪物的动态破招窗口状态。
   * 当 {@code active} 为 {@code false}，或目标已死亡/销毁时立即清除窗口。
   */
  public static void updateNpcCounterWindow(
      StageCombatState room, int npcSerial, boolean active, long expiresAtNanos) {
    RoomFeedbackState state = feedbackState(room);
    if (state == null || npcSerial == 0) {
      return;
    }
    synchronized (state) {
      if (!active
          || room.roster.destroyed.containsKey(npcSerial)
          || room.roster.monsterHp(npcSerial) == 0) {
        state.counterWindows.remove(npcSerial);
        return;
      }
      state.counterWindows.put(npcSerial, expiresAtNanos);
    }
  }

  /**
   * 按持续时长开启指定怪物的动态破招窗口，供边界外 AI 调度器在攻击前摇阶段调用。
   * 当 {@code durationNanos <= 0} 时直接关闭窗口。
   */
  public static void openNpcCounterWindow(
      StageCombatState room, int npcSerial, long now, long durationNanos) {
    if (durationNanos <= 0L) {
      updateNpcCounterWindow(room, npcSerial, false, 0L);
      return;
    }
    updateNpcCounterWindow(room, npcSerial, true, now + durationNanos);
  }

  /**
   * 查询指定怪物在 {@code now} 时刻是否处于有效动态破招窗口内；若已过期或死亡则自动清理。
   */
  public static boolean isNpcCounterWindowActive(
      StageCombatState room, int npcSerial, long now) {
    RoomFeedbackState state = feedbackState(room);
    if (state == null || npcSerial == 0) {
      return false;
    }
    synchronized (state) {
      if (room.roster.destroyed.containsKey(npcSerial)
          || room.roster.monsterHp(npcSerial) == 0) {
        state.counterWindows.remove(npcSerial);
        return false;
      }
      Long expiresAt = state.counterWindows.get(npcSerial);
      if (expiresAt == null) {
        return false;
      }
      if (now - expiresAt >= 0L) {
        state.counterWindows.remove(npcSerial);
        return false;
      }
      return true;
    }
  }

  static ComboSnapshot recordPlayerHit(StageCombatState room, long now) {
    RoomFeedbackState state = feedbackState(room);
    if (state == null) {
      return new ComboSnapshot(0, 0, 0L);
    }
    synchronized (state) {
      if (state.comboCount > 0 && now - state.lastHitNanos >= COMBO_DECAY_NANOS) {
        state.comboCount = 0;
      }
      state.comboCount++;
      if (state.comboCount > state.maxCombo) {
        state.maxCombo = state.comboCount;
      }
      state.lastHitNanos = now;
      state.comboDirty = true;
      return new ComboSnapshot(state.comboCount, state.maxCombo, state.lastHitNanos);
    }
  }

  static void recordPlayerDamaged(StageCombatState room) {
    RoomFeedbackState state = feedbackState(room);
    if (state == null) {
      return;
    }
    synchronized (state) {
      if (state.comboCount != 0) {
        state.comboDirty = true;
      }
      state.comboCount = 0;
      state.lastHitNanos = 0L;
    }
  }

  /**
   * 获取当前扇区的只读连击快照，并在超时后按 {@link #COMBO_DECAY_NANOS} 衰减当前连击数。
   */
  public static ComboSnapshot comboSnapshot(StageCombatState room, long now) {
    RoomFeedbackState state = feedbackState(room);
    if (state == null) {
      return new ComboSnapshot(0, 0, 0L);
    }
    synchronized (state) {
      if (state.comboCount > 0 && now - state.lastHitNanos >= COMBO_DECAY_NANOS) {
        state.comboCount = 0;
        state.comboDirty = true;
      }
      return new ComboSnapshot(state.comboCount, state.maxCombo, state.lastHitNanos);
    }
  }

  /**
   * 消费一次尚未下发的连击状态变更快照，供边界外协议编解码层在命中结算后广播原生连击/评价帧。
   * 无新增变化时返回 {@code null}。
   */
  public static ComboSnapshot drainComboUpdate(StageCombatState room, long now) {
    RoomFeedbackState state = feedbackState(room);
    if (state == null) {
      return null;
    }
    synchronized (state) {
      if (state.comboCount > 0 && now - state.lastHitNanos >= COMBO_DECAY_NANOS) {
        state.comboCount = 0;
        state.comboDirty = true;
      }
      if (!state.comboDirty) {
        return null;
      }
      state.comboDirty = false;
      return new ComboSnapshot(state.comboCount, state.maxCombo, state.lastHitNanos);
    }
  }

  private static void observeNpcMotion(
      StageCombatState room, Session clientSession, Packet packet, long now) {
    if (clientSession == null
        || clientSession.villageEntry()
        || packet == null
        || packet.opcode() == OP_REBIRTH_POS
        || !LootPositionCodec.supports(packet.opcode())) {
      return;
    }
    java.util.List<LootPositionCodec.Position> positions;
    try {
      positions = LootPositionCodec.read(packet.opcode(), packet.body());
    } catch (IllegalArgumentException invalid) {
      CombatHandler.log.debug(
          "[combat] 忽略无效 NPC 位置上报 op=0x{} len={}: {}",
          Integer.toHexString(packet.opcode()),
          packet.bodyLength(),
          invalid.getMessage());
      return;
    }
    RoomFeedbackState state = feedbackState(room);
    if (state == null || positions.isEmpty()) {
      return;
    }
    for (LootPositionCodec.Position pt : positions) {
      if (!isKnownHostileNpc(room, clientSession, pt.serial())
          || !Float.isFinite(pt.x())
          || !Float.isFinite(pt.y())
          || !Float.isFinite(pt.z())) {
        continue;
      }
      applyNpcPositionSample(room, clientSession, state, pt, now);
    }
  }

  private static void applyNpcPositionSample(
      StageCombatState room,
      Session clientSession,
      RoomFeedbackState state,
      LootPositionCodec.Position pt,
      long now) {
    if (pt.x() == 0.0f && pt.y() == 0.0f && pt.z() == 0.0f) {
      recordNpcTamper(room, clientSession, pt.serial(), new Signal(Signal.Kind.GEOMETRY, 60, 0.0, 1.0, false));
      return;
    }
    EncounterGeometry.Pose updatedPose = null;
    Signal rejection = null;
    synchronized (state) {
      NpcPoseState pose = ensureAnchoredPoseLocked(room, clientSession, state, pt.serial(), now);
      if (pose == null) {
        rejection = new Signal(Signal.Kind.GEOMETRY, 40, 0.0, 1.0, false);
      } else {
        double baseY = resolveBaseY(pose, clientSession, pt.serial());
        rejection = validateNpcSample(room, pose, baseY, pt, now);
        if (rejection == null) {
          updatedPose = commitNpcSampleLocked(pose, baseY, pt, now);
        }
      }
    }
    if (rejection != null) {
      recordNpcTamper(room, clientSession, pt.serial(), rejection);
      return;
    }
    float[] vec = pt.vector();
    clientSession.lootPosition(pt.serial(), vec);
    room.roster.recordValidPosition(pt.serial(), vec);
    if (updatedPose != null) {
      room.geometry.npc(pt.serial(), updatedPose);
    }
  }

  private static NpcPoseState ensureAnchoredPoseLocked(
      StageCombatState room, Session clientSession, RoomFeedbackState state, int serial, long now) {
    NpcPoseState pose = state.npcPoses.get(serial);
    if (pose != null && Double.isFinite(pose.x) && Double.isFinite(pose.z)) {
      return pose;
    }
    NpcPoseState seeded = seedAnchoredNpcPose(room, clientSession, serial, now);
    if (seeded != null) {
      state.npcPoses.put(serial, seeded);
    }
    return seeded;
  }

  private static NpcPoseState seedAnchoredNpcPose(
      StageCombatState room, Session clientSession, int serial, long now) {
    EncounterGeometry.Pose enemyPose = room.geometry.enemyPose(serial);
    if (enemyPose != null && Double.isFinite(enemyPose.x()) && Double.isFinite(enemyPose.z())) {
      double knownY = knownSessionHeight(clientSession, serial);
      return new NpcPoseState(
          enemyPose.x(), knownY, enemyPose.z(), enemyPose.dx(), enemyPose.dz(), now);
    }
    float[] rosterPos = room.roster.lastValidPosition(serial);
    if (isValidPositionArray(rosterPos)) {
      return new NpcPoseState(
          rosterPos[0], rosterPos[1], rosterPos[2], Double.NaN, Double.NaN, now);
    }
    float[] previous = clientSession.lootPosition(serial);
    if (isValidPositionArray(previous)) {
      return new NpcPoseState(previous[0], previous[1], previous[2], Double.NaN, Double.NaN, now);
    }
    return null;
  }

  private static Signal validateNpcSample(
      StageCombatState room,
      NpcPoseState pose,
      double baseY,
      LootPositionCodec.Position pt,
      long now) {
    double dx = pt.x() - pose.x;
    double dz = pt.z() - pose.z;
    double dy = pt.y() - baseY;
    double horizontalDist = Math.hypot(dx, dz);
    double spatialDist = HitFeedbackValidator.travel(dx, dy, dz);
    if (!Double.isFinite(horizontalDist) || !Double.isFinite(spatialDist)) {
      return new Signal(Signal.Kind.GEOMETRY, 60, 0.0, 1.0, false);
    }
    double maxStep = npcMaxStepDistance();
    if (horizontalDist > maxStep || spatialDist > maxStep) {
      return new Signal(
          Signal.Kind.SPEED, 70, Math.max(horizontalDist, spatialDist), maxStep, false);
    }
    double maxLift = npcMaxVerticalLift();
    if (dy > maxLift) {
      return new Signal(Signal.Kind.GEOMETRY, 70, dy, maxLift, false);
    }
    double refill = Math.max(0L, now - pose.creditTickNanos) * 1e-9 * npcMaxSpeed();
    double maxBurst = npcMaxBurstCredit();
    double nextHorizontal = Math.min(maxBurst, pose.horizontalCredit + refill);
    if (horizontalDist > nextHorizontal) {
      return new Signal(Signal.Kind.SPEED, 60, horizontalDist, nextHorizontal, false);
    }
    double nextSpatial = Math.min(maxBurst, pose.spatialCredit + refill);
    if (spatialDist > nextSpatial) {
      return new Signal(Signal.Kind.SPEED, 60, spatialDist, nextSpatial, false);
    }
    if (room.physics != null
        && room.physics.enabled()
        && room.physics.blocked(new Vec(pose.x, baseY, pose.z), new Vec(pt.x(), pt.y(), pt.z()))) {
      return new Signal(Signal.Kind.GEOMETRY, 60, 1.0, 0.0, false);
    }
    return null;
  }

  private static EncounterGeometry.Pose commitNpcSampleLocked(
      NpcPoseState pose, double baseY, LootPositionCodec.Position pt, long now) {
    double dx = pt.x() - pose.x;
    double dz = pt.z() - pose.z;
    double dy = pt.y() - baseY;
    double horizontalDist = Math.hypot(dx, dz);
    double spatialDist = HitFeedbackValidator.travel(dx, dy, dz);
    double refill = Math.max(0L, now - pose.creditTickNanos) * 1e-9 * npcMaxSpeed();
    double maxBurst = npcMaxBurstCredit();
    pose.horizontalCredit = Math.max(0.0, Math.min(maxBurst, pose.horizontalCredit + refill) - horizontalDist);
    pose.spatialCredit = Math.max(0.0, Math.min(maxBurst, pose.spatialCredit + refill) - spatialDist);
    pose.creditTickNanos = now;
    if (Double.isFinite(horizontalDist) && horizontalDist > NPC_FACING_THRESHOLD) {
      pose.faceX = dx / horizontalDist;
      pose.faceZ = dz / horizontalDist;
    }
    pose.x = pt.x();
    pose.z = pt.z();
    pose.currentY = pt.y();
    pose.groundY = Double.isFinite(pose.groundY) ? Math.min(pose.groundY, pt.y()) : Math.min(baseY, pt.y());
    pose.updatedAtNanos = now;
    if (Double.isFinite(pose.faceX)
        && Double.isFinite(pose.faceZ)
        && Math.hypot(pose.faceX, pose.faceZ) > 0.01) {
      return new EncounterGeometry.Pose(pt.x(), pt.z(), pose.faceX, pose.faceZ);
    }
    return null;
  }

  private static double resolveBaseY(NpcPoseState pose, Session clientSession, int serial) {
    if (Double.isFinite(pose.currentY)) {
      return pose.currentY;
    }
    double knownY = knownSessionHeight(clientSession, serial);
    return Double.isFinite(knownY) ? knownY : 0.0;
  }

  private static boolean isValidPositionArray(float[] pos) {
    if (pos == null || pos.length < 3
        || !Float.isFinite(pos[0]) || !Float.isFinite(pos[1]) || !Float.isFinite(pos[2])) {
      return false;
    }
    return pos[0] != 0.0f || pos[1] != 0.0f || pos[2] != 0.0f;
  }

  private static void recordNpcTamper(
      StageCombatState room, Session clientSession, int npcSerial, Signal signal) {
    if (room != null) {
      synchronized (room) {
        room.rejectedTamperCount.merge(npcSerial, 1L, Long::sum);
      }
    }
    StageProjectileContact.recordIntegrityViolation(room, clientSession, signal);
  }

  private static double npcMaxSpeed() {
    return configuredPositive(NPC_MAX_SPEED_PROP, DEFAULT_NPC_MAX_SPEED);
  }

  private static double npcInitialCredit() {
    double burst = npcMaxBurstCredit();
    return Math.min(burst, configuredPositive(NPC_INITIAL_CREDIT_PROP, DEFAULT_NPC_INITIAL_CREDIT));
  }

  private static double npcMaxBurstCredit() {
    return configuredPositive(NPC_MAX_BURST_CREDIT_PROP, DEFAULT_NPC_MAX_BURST_CREDIT);
  }

  private static double npcMaxStepDistance() {
    return configuredPositive(NPC_MAX_STEP_DISTANCE_PROP, DEFAULT_NPC_MAX_STEP_DISTANCE);
  }

  private static double npcMaxVerticalLift() {
    return configuredPositive(NPC_MAX_VERTICAL_LIFT_PROP, DEFAULT_NPC_MAX_VERTICAL_LIFT);
  }

  private static double configuredPositive(String prop, double fallback) {
    String raw = System.getProperty(prop);
    if (raw == null || raw.isBlank()) {
      return fallback;
    }
    try {
      double parsed = Double.parseDouble(raw.trim());
      return Double.isFinite(parsed) && parsed > 0.0 ? parsed : fallback;
    } catch (NumberFormatException ignored) {
      return fallback;
    }
  }

  static Runnable writerFor(StageCombatState room, Runnable liveWriter) {
    if (liveWriter != null) {
      return liveWriter;
    }
    return () -> {
      if (!Thread.holdsLock(room)) {
        throw new IllegalStateException("Detached room writes require the battle monitor");
      }
    };
  }

  static org.jfzr.physics.Vec observeMotion(StageCombatState room, Session clientSession, Packet packet) {
    if (!room.detached) {
      requireLiveRoomOwner(room, clientSession);
      return recordMotion(room, clientSession, packet);
    }
    synchronized (room) {
      return recordMotion(room, clientSession, packet);
    }
  }

  static void requireLiveRoomOwner(StageCombatState room, Session clientSession) {
    if (!room.detached) {
      room.monsterHealth.requireOwner();
      if (clientSession == null || clientSession.stageRoom().combat() != room) {
        throw new IllegalStateException("Room mutation requires the current room session");
      }
    }
  }

  static org.jfzr.physics.Vec recordMotion(StageCombatState room, Session clientSession, Packet packet) {
    long now = System.nanoTime();
    room.geometry.observe(clientSession, packet, now);
    observeNpcMotion(room, clientSession, packet, now);
    var point = room.geometry.acceptedPosition(now);
    if (room.physics.enabled() && point != null && room.activePreload != null) {
      var sector = room.activePreload.get(clientSession.currentStage(),
          room.sectors.sectorOf(clientSession));
      if (sector != null) {
        room.physics.observe(clientSession.playerSerial(), sector.map(), point, now);
      } else {
        room.physics.remove(clientSession.playerSerial());
      }
    }
    return point;
  }

  private static boolean isKnownHostileNpc(StageCombatState room, Session clientSession, int serial) {
    if (serial == 0
        || serial == clientSession.playerSerial()
        || room.roster.destroyed.containsKey(serial)
        || room.roster.monsterHp(serial) == 0.0) {
      return false;
    }
    return room.roster.opponents.containsKey(serial) || room.sectors.alive.containsKey(serial);
  }

  static SkillCast.PaidPractice paidPractice(StageCombatState room,
      Session owner, org.jfzr.game.VerifiedPracticeEntry.Pose origin) {
    if (!room.detached) {
      requireLiveRoomOwner(room, owner);
      return paidAtOrigin(room, owner, origin);
    }
    synchronized (room) {
      return paidAtOrigin(room, owner, origin);
    }
  }

  static SkillCast.PaidPractice paidAtOrigin(StageCombatState room,
      Session owner, org.jfzr.game.VerifiedPracticeEntry.Pose origin) {
    if (origin == null || !room.geometry.stillAtPracticeOrigin(origin)) {
      return null;
    }
    return room.casts.paidPractice(owner);
  }

  static boolean useSkill(StageCombatState room, Session clientSession, byte[] body) {
    return useSkill(room, clientSession, body, null, null, null);
  }

  static boolean useSkill(StageCombatState room, Session actor, byte[] body, NativeLaunchBook launches,
      SkillBlessingBook book, java.util.function.Consumer<Packet> changes) {
    if (!room.detached) {
      requireLiveRoomOwner(room, actor);
      return admitCast(room, actor, body, launches, book, changes);
    }
    synchronized (room) {
      return admitCast(room, actor, body, launches, book, changes);
    }
  }

  static boolean admitCast(StageCombatState room, Session actor, byte[] body, NativeLaunchBook launches,
      SkillBlessingBook book, java.util.function.Consumer<Packet> changes) {
    long now = System.nanoTime();
    if (room.combatDb == null || !room.casts.start(room.combatDb, room.combatResources, actor, body, now,
        launches)) {
      return false;
    }
    if (room.blessings != null && book != null && room.towerSession.current == null
        && !room.settlement.read().limitsCombat()) {
      room.blessings.paid(room.combatDb, room.combatResources, actor, room.casts.paidContact(), book,
          now, changes);
    }
    return true;
  }

  static Map<String, Double> panel(StageCombatState room, Session actor) {
    if (!room.detached) {
      requireLiveRoomOwner(room, actor);
      return panel(room, actor, System.nanoTime());
    }
    synchronized (room) {
      return panel(room, actor, System.nanoTime());
    }
  }

  static Map<String, Double> panel(StageCombatState room, Session actor, long now) {
    if (room.blessings == null) {
      return actor.actorStatusValues();
    }
    return room.blessings.panel(actor, now);
  }

  static int reserveBlessingSerial(StageCombatState room, int ownerSerial) {
    if (!room.detached) {
      room.monsterHealth.requireOwner();
      return nextBlessingSerial(room, ownerSerial);
    }
    synchronized (room) {
      return nextBlessingSerial(room, ownerSerial);
    }
  }

  static int nextBlessingSerial(StageCombatState room, int ownerSerial) {
    int key = room.nextWaveSerial();
    if (key <= 0 || key >= 0x50000000 || key == ownerSerial || room.roster.namesBySerial.containsKey(key)
        || room.waveSerials.contains(key) || key == StageSettlementCoordinator.bossSerial(room)) {
      return 0;
    }
    return key;
  }

  static void observeBlessing(StageCombatState room, Database db, Session actor, Packet packet) {
    requireLiveRoomOwner(room, actor);
    if (db == room.combatDb && room.towerSession.current == null
        && !room.settlement.read().limitsCombat() && room.blessings != null) {
      room.blessings.observe(actor, packet);
    }
  }

  static void clearBlessings(StageCombatState room) {
    if (room.blessings != null) {
      room.blessings.clear();
    }
  }

  /** Only the owner's event loop can issue this command. Check the current room before touching its cast. */
  static boolean requestPracticeReset(StageCombatState room, Database db, Session actor) {
    if (!room.detached) {
      return resetAuthorizedPractice(room, db, actor);
    }
    synchronized (room) {
      return resetAuthorizedPractice(room, db, actor);
    }
  }

  static boolean resetAuthorizedPractice(StageCombatState room, Database db, Session actor) {
    if (actor == null || actor.stageRoom().combat() != room || actor.channel() == null
        || !actor.channel().isActive() || !actor.channel().eventLoop().inEventLoop()
        || db != room.combatDb || room.towerSession.current != null
        || room.settlement.read().limitsCombat() || room.formulas == null) {
      return false;
    }
    return room.casts.resetPracticeCooldowns(db, actor);
  }
}

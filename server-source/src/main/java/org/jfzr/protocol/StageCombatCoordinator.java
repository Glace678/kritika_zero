// 【模块职责】协调合法房间所有者的移动、读条、技能消耗与练习状态。
// 【上游入口与下游输出】从 StageRoom 的房间对象接入，继续使用原有协议、公式表和结算器。
// 【线程模型与不变量】实时房间保留所有者事件循环；离线模式使用同一房间监视器，不以领域对象替代原锁。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更须核对房间所有权、重复帧与重置代次，不能预判玩家输入。
package org.jfzr.protocol;

import org.jfzr.combat.NativeLaunchBook;
import org.jfzr.combat.SkillBlessingBook;
import org.jfzr.combat.SkillCast;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import org.jfzr.combat.EncounterGeometry;
import org.jfzr.data.Database;
import org.jfzr.session.Session;

public final class StageCombatCoordinator {
  public static final long COMBO_DECAY_NANOS = 4_000_000_000L;
  public static final long DEFAULT_COUNTER_WINDOW_NANOS = 1_200_000_000L;
  public static final int MAX_PENDING_COMBO_EVENTS = 64;
  private static final int OP_REBIRTH_POS = 0x0968;
  private static final double NPC_FACING_THRESHOLD = 0.5;
  private static final WeakHashMap<StageCombatState, RoomFeedbackState> FEEDBACK_STATES =
      new WeakHashMap<>();

  public record ComboSnapshot(int comboCount, int maxCombo, long lastHitNanos) {}

  /**
   * 服务端权威连击与战斗反馈事件。
   * 浮空边界契约：C15 仅负责维护权威浮空状态判定与本事件中的 {@code airborne} 标志输出；
   * 击退/浮空速度矢量同步由协议组在 0x66DC ActionSync 路径核实后承接，
   * 浮空伤害倍率由公式组在 DamageFormulaEngine 中独立评审实现。
   */
  public record ComboEvent(
      boolean playerDamaged,
      String skillId,
      double damage,
      boolean airborne,
      boolean toughnessBroken,
      boolean counter,
      boolean back,
      boolean exSkill,
      int comboCount,
      int maxCombo,
      long timestampNanos) {}

  record NpcHeight(double currentY, double groundY) {}

  private static final class NpcPoseState {
    double x;
    double z;
    double faceX;
    double faceZ;
    double currentY;
    double groundY;
    long updatedAtNanos;

    NpcPoseState(double x, double y, double z, double faceX, double faceZ) {
      this.x = x;
      this.z = z;
      this.faceX = faceX;
      this.faceZ = faceZ;
      this.currentY = y;
      this.groundY = y;
    }
  }

  private static final class RoomFeedbackState {
    long entryGeneration;
    final Map<Integer, NpcPoseState> npcPoses = new HashMap<>();
    final Map<Integer, Long> counterWindows = new HashMap<>();
    final ArrayDeque<ComboEvent> comboEvents = new ArrayDeque<>(MAX_PENDING_COMBO_EVENTS);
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
      comboEvents.clear();
      comboCount = 0;
      maxCombo = 0;
      lastHitNanos = 0L;
      comboDirty = false;
    }

    void appendComboEvent(ComboEvent event) {
      while (comboEvents.size() >= MAX_PENDING_COMBO_EVENTS) {
        comboEvents.removeFirst();
      }
      comboEvents.addLast(event);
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
    synchronized (state) {
      state.npcPoses.put(npcSerial, new NpcPoseState(safeX, safeY, safeZ, safeDx, safeDz));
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
   * 面向外部调用方的房间级破招窗口幂等同步入口。
   * 当 {@code counterWindow} 为 {@code false}、{@code durationNanos <= 0} 或目标已死亡/销毁时立即关闭。
   */
  public static void syncNpcCounterWindow(
      StageCombatState room,
      int npcSerial,
      boolean counterWindow,
      long now,
      long durationNanos) {
    if (!counterWindow || durationNanos <= 0L) {
      updateNpcCounterWindow(room, npcSerial, false, 0L);
      return;
    }
    openNpcCounterWindow(room, npcSerial, now, durationNanos);
  }

  /** 使用默认窗口时长按布尔态幂等同步指定怪物的破招窗口。 */
  public static void syncNpcCounterWindow(
      StageCombatState room, int npcSerial, boolean counterWindow, long now) {
    syncNpcCounterWindow(room, npcSerial, counterWindow, now, DEFAULT_COUNTER_WINDOW_NANOS);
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
    return recordPlayerHit(room, now, null, 1.0, false, false, false, false, false);
  }

  static ComboSnapshot recordPlayerHit(
      StageCombatState room,
      long now,
      String skillId,
      double authoritativeDamage,
      boolean airborne,
      boolean toughnessBroken,
      boolean counter,
      boolean back,
      boolean exSkill) {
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
      double safeDamage =
          Double.isFinite(authoritativeDamage) && authoritativeDamage > 0.0
              ? authoritativeDamage
              : 0.0;
      state.appendComboEvent(
          new ComboEvent(
              false,
              skillId,
              safeDamage,
              airborne,
              toughnessBroken,
              counter,
              back,
              exSkill,
              state.comboCount,
              state.maxCombo,
              now));
      return new ComboSnapshot(state.comboCount, state.maxCombo, state.lastHitNanos);
    }
  }

  static void recordPlayerDamaged(StageCombatState room) {
    recordPlayerDamaged(room, 0.0, System.nanoTime());
  }

  static void recordPlayerDamaged(StageCombatState room, double damageTaken, long now) {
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
      double safeDamage =
          Double.isFinite(damageTaken) && damageTaken > 0.0 ? damageTaken : 0.0;
      state.appendComboEvent(
          new ComboEvent(
              true,
              null,
              safeDamage,
              false,
              false,
              false,
              false,
              false,
              0,
              state.maxCombo,
              now));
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

  /**
   * 消费并清空当前扇区有界缓冲的权威连击/受击事件列表，供会话与评价层同步至权威结算状态。
   * 未消费时队列严格上限为 {@link #MAX_PENDING_COMBO_EVENTS}，不会造成内存持续增长。
   */
  public static List<ComboEvent> drainComboEvents(StageCombatState room) {
    RoomFeedbackState state = feedbackState(room);
    if (state == null) {
      return List.of();
    }
    synchronized (state) {
      if (state.comboEvents.isEmpty()) {
        return List.of();
      }
      List<ComboEvent> drained = List.copyOf(state.comboEvents);
      state.comboEvents.clear();
      return drained;
    }
  }

  /** 返回当前扇区待消费的权威连击事件数量，供监控与测试校验有界性及零积压。 */
  public static int pendingComboEventCount(StageCombatState room) {
    RoomFeedbackState state = feedbackState(room);
    if (state == null) {
      return 0;
    }
    synchronized (state) {
      return state.comboEvents.size();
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
    float[] previous = clientSession.lootPosition(pt.serial());
    EncounterGeometry.Pose updatedPose = null;
    synchronized (state) {
      NpcPoseState pose = state.npcPoses.get(pt.serial());
      if (pose == null) {
        pose = seedNpcPose(previous, pt, now);
        state.npcPoses.put(pt.serial(), pose);
      }
      updatedPose = updateNpcPoseLocked(pose, pt, now);
    }
    clientSession.lootPosition(pt.serial(), pt.vector());
    if (updatedPose != null) {
      room.geometry.npc(pt.serial(), updatedPose);
    }
  }

  private static NpcPoseState seedNpcPose(
      float[] previous, LootPositionCodec.Position pt, long now) {
    if (previous != null
        && previous.length >= 3
        && Float.isFinite(previous[0])
        && Float.isFinite(previous[2])) {
      double prevY = Float.isFinite(previous[1]) ? previous[1] : pt.y();
      NpcPoseState seeded =
          new NpcPoseState(previous[0], prevY, previous[2], Double.NaN, Double.NaN);
      seeded.updatedAtNanos = now;
      return seeded;
    }
    NpcPoseState fresh = new NpcPoseState(pt.x(), pt.y(), pt.z(), Double.NaN, Double.NaN);
    fresh.updatedAtNanos = now;
    return fresh;
  }

  private static EncounterGeometry.Pose updateNpcPoseLocked(
      NpcPoseState pose, LootPositionCodec.Position pt, long now) {
    if (Double.isFinite(pose.x) && Double.isFinite(pose.z)) {
      double dx = pt.x() - pose.x;
      double dz = pt.z() - pose.z;
      double norm = Math.hypot(dx, dz);
      if (Double.isFinite(norm) && norm > NPC_FACING_THRESHOLD) {
        pose.faceX = dx / norm;
        pose.faceZ = dz / norm;
      }
    }
    pose.x = pt.x();
    pose.z = pt.z();
    pose.currentY = pt.y();
    pose.groundY = Double.isFinite(pose.groundY) ? Math.min(pose.groundY, pt.y()) : pt.y();
    pose.updatedAtNanos = now;
    if (Double.isFinite(pose.faceX)
        && Double.isFinite(pose.faceZ)
        && Math.hypot(pose.faceX, pose.faceZ) > 0.01) {
      return new EncounterGeometry.Pose(pt.x(), pt.z(), pose.faceX, pose.faceZ);
    }
    return null;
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

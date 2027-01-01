// 【模块职责】整合副本内 NPC 掉落坐标拉怪吸物防线，复用锚点与位移上限模型并提供波次/会话清理与单行接线入口。
// 【上游入口与下游输出】供 StageCombatCoordinator.applyNpcPositionSample:L346 单行替换接入；校验通过后写入 Session.lootPosition。
// 【线程模型与不变量】按 Session 弱引用隔离锚点表并监听切角/换局/跨扇区/波次重置；未锚定、非有限浮点或超限坐标一律 fail-closed 拒绝且保留原权威锚点。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整位移或世界边界阈值时须与 L061_NpcLootPoseGuard、MonsterLootSync、SessionVillagePose 对齐，并复跑 L061_NpcPoseLootPullFuzzTest。

package org.jfzr.redteam.guards;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.net.aoi.VillageMotionFields;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.session.Session;
import org.jfzr.session.StageRoom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L061_NpcPoseLootPullGuard {
  private static final Logger log = LoggerFactory.getLogger(L061_NpcPoseLootPullGuard.class);

  public static final double MAX_STEP_HORIZONTAL =
      L061_NpcLootPoseGuard.MAX_MONSTER_STEP_HORIZONTAL;
  public static final double MAX_STEP_VERTICAL =
      L061_NpcLootPoseGuard.MAX_MONSTER_STEP_VERTICAL;
  public static final double MAX_ANCHOR_DRIFT_HORIZONTAL =
      L061_NpcLootPoseGuard.MAX_MONSTER_ANCHOR_DRIFT_HORIZONTAL;
  public static final double MAX_ANCHOR_DRIFT_VERTICAL =
      L061_NpcLootPoseGuard.MAX_MONSTER_ANCHOR_DRIFT_VERTICAL;
  public static final double MAX_WORLD_COORD = VillageMotionFields.DEFAULT_MAX_WORLD_COORD;

  private static final Map<Session, SessionAnchorState> STATES =
      Collections.synchronizedMap(new WeakHashMap<>());

  private static final class SessionAnchorState {
    int characterId;
    String runId;
    String stageId;
    String sectorId;
    long stageInstanceId;
    long sectorGeneration;
    final Map<Integer, float[]> spawnAnchors = new HashMap<>();
  }

  private L061_NpcPoseLootPullGuard() {}

  /**
   * 供 StageCombatCoordinator.applyNpcPositionSample:L346 直接替换调用的单行静态门控入口。
   */
  public static boolean acceptNpcLootPose(
      Session session, int npcSerial, float[] previous, float[] candidate) {
    if (session == null || npcSerial == 0 || !isWithinWorldBounds(candidate)) {
      log.warn("[l061-pose-guard] 拒绝非法/非有限/越界 NPC 坐标上报 serial={}", npcSerial);
      return false;
    }
    SessionAnchorState state = stateFor(session);
    float[] current = session.lootPosition(npcSerial);
    float[] anchor = resolveOrPinAnchor(state, npcSerial, previous, current);
    if (anchor == null) {
      log.warn(
          "[l061-pose-guard] 拒绝未锚定 NPC 坐标上报 serial={} char={}",
          npcSerial,
          session.characterId());
      return false;
    }
    float[] base = selectStepBase(previous, current, anchor);
    if (!withinMotionLimits(npcSerial, base, anchor, candidate)) {
      return false;
    }
    session.lootPosition(npcSerial, copyVec3(candidate));
    return true;
  }

  public static boolean isWithinWorldBounds(float[] coords) {
    return coords != null
        && coords.length == 3
        && VillageMotionFields.isWithinWorldBounds(coords)
        && FairPlayReportBridge.isWithinBounds(coords);
  }

  public static boolean recordSpawnAnchor(Session session, int npcSerial, float[] anchor) {
    if (session == null || npcSerial == 0 || !isWithinWorldBounds(anchor)) {
      return false;
    }
    float[] normalized = copyVec3(anchor);
    SessionAnchorState state = stateFor(session);
    synchronized (state) {
      state.spawnAnchors.put(npcSerial, copyVec3(normalized));
    }
    session.lootPosition(npcSerial, normalized);
    return true;
  }

  public static float[] spawnAnchor(Session session, int npcSerial) {
    if (session == null || npcSerial == 0) {
      return null;
    }
    SessionAnchorState state = stateFor(session);
    synchronized (state) {
      float[] anchor = state.spawnAnchors.get(npcSerial);
      return anchor == null ? null : copyVec3(anchor);
    }
  }

  public static void resetWave(Session session) {
    if (session == null) {
      return;
    }
    SessionAnchorState state = STATES.get(session);
    if (state == null) {
      return;
    }
    synchronized (state) {
      state.spawnAnchors.clear();
    }
  }

  public static void clearNpcAnchor(Session session, int npcSerial) {
    if (session == null || npcSerial == 0) {
      return;
    }
    SessionAnchorState state = STATES.get(session);
    if (state == null) {
      return;
    }
    synchronized (state) {
      state.spawnAnchors.remove(npcSerial);
    }
  }

  public static void clearSession(Session session) {
    if (session != null) {
      STATES.remove(session);
      L061_NpcLootPoseGuard.clearSession(session);
    }
  }

  private static SessionAnchorState stateFor(Session session) {
    SessionAnchorState state = STATES.computeIfAbsent(session, ignored -> new SessionAnchorState());
    int characterId = session.characterId();
    String runId = session.dungeonRunId();
    String stageId = session.currentStage();
    String sectorId = session.combatSector();
    long stageInstanceId = readStageInstanceId(session);
    long sectorGeneration = readSectorGeneration(session);
    synchronized (state) {
      boolean contextChanged = state.characterId != characterId
          || !Objects.equals(state.runId, runId)
          || !Objects.equals(state.stageId, stageId)
          || !Objects.equals(state.sectorId, sectorId)
          || state.stageInstanceId != stageInstanceId
          || state.sectorGeneration != sectorGeneration;
      if (contextChanged) {
        state.characterId = characterId;
        state.runId = runId;
        state.stageId = stageId;
        state.sectorId = sectorId;
        state.stageInstanceId = stageInstanceId;
        state.sectorGeneration = sectorGeneration;
        state.spawnAnchors.clear();
      }
    }
    return state;
  }

  private static long readStageInstanceId(Session session) {
    StageRoom room = session.stageRoom();
    return room == null ? 0L : room.stageInstanceId();
  }

  private static long readSectorGeneration(Session session) {
    StageRoom room = session.stageRoom();
    if (room == null) {
      return 0L;
    }
    StageCombatState combat = room.combat();
    return combat == null ? 0L : combat.sectorEntryGeneration();
  }

  private static float[] resolveOrPinAnchor(
      SessionAnchorState state, int npcSerial, float[] previous, float[] current) {
    synchronized (state) {
      float[] existing = state.spawnAnchors.get(npcSerial);
      if (existing != null) {
        return copyVec3(existing);
      }
      float[] seed = isWithinWorldBounds(previous) ? previous : current;
      if (!isWithinWorldBounds(seed)) {
        return null;
      }
      float[] pinned = copyVec3(seed);
      state.spawnAnchors.put(npcSerial, pinned);
      return copyVec3(pinned);
    }
  }

  private static float[] selectStepBase(float[] previous, float[] current, float[] anchor) {
    if (isWithinWorldBounds(previous) && isWithinAnchorDrift(anchor, previous)) {
      return previous;
    }
    if (isWithinWorldBounds(current) && isWithinAnchorDrift(anchor, current)) {
      return current;
    }
    return anchor;
  }

  private static boolean isWithinAnchorDrift(float[] anchor, float[] sample) {
    double driftH = planarDistance(anchor, sample);
    double driftV = Math.abs((double) sample[1] - anchor[1]);
    return Double.isFinite(driftH)
        && Double.isFinite(driftV)
        && driftH <= MAX_ANCHOR_DRIFT_HORIZONTAL
        && driftV <= MAX_ANCHOR_DRIFT_VERTICAL;
  }

  private static boolean withinMotionLimits(
      int npcSerial, float[] base, float[] anchor, float[] candidate) {
    double stepH = planarDistance(base, candidate);
    double stepV = Math.abs((double) candidate[1] - base[1]);
    double driftH = planarDistance(anchor, candidate);
    double driftV = Math.abs((double) candidate[1] - anchor[1]);
    boolean rejected = !Double.isFinite(stepH)
        || !Double.isFinite(stepV)
        || !Double.isFinite(driftH)
        || !Double.isFinite(driftV)
        || stepH > MAX_STEP_HORIZONTAL
        || stepV > MAX_STEP_VERTICAL
        || driftH > MAX_ANCHOR_DRIFT_HORIZONTAL
        || driftV > MAX_ANCHOR_DRIFT_VERTICAL;
    if (rejected) {
      log.warn(
          "[l061-pose-guard] 拒绝异常 NPC 位移 serial={} stepH={} stepV={} driftH={} driftV={}",
          npcSerial,
          stepH,
          stepV,
          driftH,
          driftV);
      return false;
    }
    return true;
  }

  private static double planarDistance(float[] from, float[] to) {
    return Math.hypot((double) to[0] - from[0], (double) to[2] - from[2]);
  }

  private static float[] copyVec3(float[] source) {
    return new float[] {source[0], source[1], source[2]};
  }
}

// 【模块职责】校验并守卫副本内 NPC 掉落坐标更新，阻断远距拉怪落点吸物。
// 【上游入口与下游输出】供 StageCombatCoordinator.refreshNpcPose 接入；复用 FairPlayReportBridge.isWithinBounds 并对齐 MonsterLootSync 阈值后写入 Session.lootPosition。
// 【线程模型与不变量】按 Session 弱引用隔离锚点表，切角/换局/换图自动清空；未锚定或超阈值上报一律 fail-closed 拒绝，绝不漂移出生锚点。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整步长或锚点漂移阈值时须与 MonsterLootSync 保持一致，并运行 L061_StageClearLootFuzzTest 复核。

package org.jfzr.redteam.guards;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L061_NpcLootPoseGuard {
  private static final Logger log = LoggerFactory.getLogger(L061_NpcLootPoseGuard.class);

  public static final double MAX_MONSTER_STEP_HORIZONTAL = 350.0;
  public static final double MAX_MONSTER_STEP_VERTICAL = 250.0;
  public static final double MAX_MONSTER_ANCHOR_DRIFT_HORIZONTAL = 1200.0;
  public static final double MAX_MONSTER_ANCHOR_DRIFT_VERTICAL = 300.0;

  private static final Map<Session, SessionAnchorState> STATES =
      Collections.synchronizedMap(new WeakHashMap<>());

  private static final class SessionAnchorState {
    int characterId;
    String runId;
    String sectorId;
    final Map<Integer, float[]> spawnAnchors = new HashMap<>();
  }

  private L061_NpcLootPoseGuard() {}

  public static boolean recordSpawnAnchor(Session session, int npcSerial, float[] anchor) {
    if (session == null || npcSerial == 0 || !FairPlayReportBridge.isWithinBounds(anchor)) {
      return false;
    }
    float[] normalized = copyVec3(anchor);
    SessionAnchorState state = stateFor(session);
    synchronized (state) {
      state.spawnAnchors.put(npcSerial, normalized.clone());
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
      return anchor == null ? null : anchor.clone();
    }
  }

  public static void clearSession(Session session) {
    if (session != null) {
      STATES.remove(session);
    }
  }

  public static boolean validateAndAcceptNpcPose(
      Session session, int npcSerial, float[] candidate) {
    if (session == null || npcSerial == 0 || !FairPlayReportBridge.isWithinBounds(candidate)) {
      log.warn("[l061-guard] 拒绝非法或越界 NPC 坐标上报 serial={}", npcSerial);
      return false;
    }
    SessionAnchorState state = stateFor(session);
    float[] previous = session.lootPosition(npcSerial);
    float[] anchor = resolveOrPinAnchor(state, npcSerial, previous);
    if (anchor == null) {
      log.warn(
          "[l061-guard] 拒绝未锚定 NPC 坐标上报 serial={} char={}",
          npcSerial,
          session.characterId());
      return false;
    }
    float[] base = FairPlayReportBridge.isWithinBounds(previous) ? previous : anchor;
    if (!withinMotionLimits(npcSerial, base, anchor, candidate)) {
      return false;
    }
    session.lootPosition(npcSerial, copyVec3(candidate));
    return true;
  }

  private static SessionAnchorState stateFor(Session session) {
    SessionAnchorState state = STATES.computeIfAbsent(session, ignored -> new SessionAnchorState());
    int characterId = session.characterId();
    String runId = session.dungeonRunId();
    String sectorId = session.combatSector();
    synchronized (state) {
      boolean changed = state.characterId != characterId
          || !Objects.equals(state.runId, runId)
          || !Objects.equals(state.sectorId, sectorId);
      if (changed) {
        state.characterId = characterId;
        state.runId = runId;
        state.sectorId = sectorId;
        state.spawnAnchors.clear();
      }
    }
    return state;
  }

  private static float[] resolveOrPinAnchor(
      SessionAnchorState state, int npcSerial, float[] previous) {
    synchronized (state) {
      float[] anchor = state.spawnAnchors.get(npcSerial);
      if (anchor != null) {
        return anchor;
      }
      if (!FairPlayReportBridge.isWithinBounds(previous)) {
        return null;
      }
      float[] pinned = copyVec3(previous);
      state.spawnAnchors.put(npcSerial, pinned);
      return pinned;
    }
  }

  private static boolean withinMotionLimits(
      int npcSerial, float[] base, float[] anchor, float[] candidate) {
    double stepH = planarDistance(base, candidate);
    double stepV = Math.abs((double) candidate[1] - base[1]);
    double driftH = planarDistance(anchor, candidate);
    double driftV = Math.abs((double) candidate[1] - anchor[1]);
    boolean invalid = !Double.isFinite(stepH)
        || !Double.isFinite(stepV)
        || !Double.isFinite(driftH)
        || !Double.isFinite(driftV)
        || stepH > MAX_MONSTER_STEP_HORIZONTAL
        || stepV > MAX_MONSTER_STEP_VERTICAL
        || driftH > MAX_MONSTER_ANCHOR_DRIFT_HORIZONTAL
        || driftV > MAX_MONSTER_ANCHOR_DRIFT_VERTICAL;
    if (invalid) {
      log.warn(
          "[l061-guard] 拒绝异常 NPC 位移 serial={} stepH={} stepV={} driftH={} driftV={}",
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

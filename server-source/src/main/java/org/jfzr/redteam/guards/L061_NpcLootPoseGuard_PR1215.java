// 【模块职责】拦截异常 NPC 位移对地面掉落坐标的篡改，限制单步与出生锚点漂移边界。
// 【上游入口与下游输出】StageCombatCoordinator.refreshNpcPose 与怪物刷怪入口调用；消费 Session 场景上下文，输出校验结论。
// 【线程模型与不变量】按 WeakHashMap<Session, AnchorState> 同步隔离；角色/局号/扇区切换自动清空锚点，未锚定或超界坐标绝不放行。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持与 MonsterLootSync 相同的水平/垂直位移阈值；修改后运行 L061_StageClearLootFuzzTest_PR1215。

package org.jfzr.redteam.guards;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.session.Session;

public final class L061_NpcLootPoseGuard_PR1215 {
  public static final double MAX_STEP_HORIZONTAL = 350.0;
  public static final double MAX_STEP_VERTICAL = 250.0;
  public static final double MAX_ANCHOR_DRIFT_HORIZONTAL = 1200.0;
  public static final double MAX_ANCHOR_DRIFT_VERTICAL = 300.0;

  private static final Map<Session, AnchorState> STATES =
      Collections.synchronizedMap(new WeakHashMap<>());

  public record Decision(
      boolean accepted,
      String reason,
      double stepHorizontal,
      double stepVertical,
      double driftHorizontal,
      double driftVertical) {}

  private static final class AnchorState {
    int characterId;
    String runId;
    String sectorId;
    final Map<Integer, float[]> spawnAnchors = new HashMap<>();
  }

  private L061_NpcLootPoseGuard_PR1215() {}

  public static void recordSpawnAnchor(Session session, int npcSerial, float[] spawnPos) {
    if (session == null || npcSerial <= 0 || !FairPlayReportBridge.isWithinBounds(spawnPos)) {
      return;
    }
    AnchorState state = stateFor(session);
    synchronized (state) {
      state.spawnAnchors.put(npcSerial, spawnPos.clone());
    }
  }

  public static boolean acceptLootPoseUpdate(
      Session session, int npcSerial, float[] previousPos, float[] candidatePos) {
    return evaluate(session, npcSerial, previousPos, candidatePos).accepted();
  }

  public static Decision evaluate(
      Session session, int npcSerial, float[] previousPos, float[] candidatePos) {
    if (session == null || npcSerial <= 0 || session.villageEntry()) {
      return reject("INVALID_CONTEXT", 0.0, 0.0, 0.0, 0.0);
    }
    if (!FairPlayReportBridge.isWithinBounds(candidatePos)) {
      return reject("OUT_OF_BOUNDS", Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY, 0.0, 0.0);
    }
    float[] anchor = resolveAnchor(session, npcSerial, previousPos);
    if (anchor == null) {
      return reject("UNANCHORED_NPC", 0.0, 0.0, 0.0, 0.0);
    }
    float[] base = FairPlayReportBridge.isWithinBounds(previousPos) ? previousPos : anchor;
    double stepH = planarDistance(base, candidatePos);
    double stepV = Math.abs((double) candidatePos[1] - base[1]);
    double driftH = planarDistance(anchor, candidatePos);
    double driftV = Math.abs((double) candidatePos[1] - anchor[1]);
    return decide(stepH, stepV, driftH, driftV);
  }

  public static void clear(Session session) {
    if (session != null) {
      STATES.remove(session);
    }
  }

  private static Decision decide(double stepH, double stepV, double driftH, double driftV) {
    if (!Double.isFinite(stepH) || !Double.isFinite(stepV)
        || !Double.isFinite(driftH) || !Double.isFinite(driftV)) {
      return reject("NON_FINITE_DELTA", stepH, stepV, driftH, driftV);
    }
    if (stepH > MAX_STEP_HORIZONTAL || stepV > MAX_STEP_VERTICAL) {
      return reject("STEP_EXCEEDED", stepH, stepV, driftH, driftV);
    }
    if (driftH > MAX_ANCHOR_DRIFT_HORIZONTAL || driftV > MAX_ANCHOR_DRIFT_VERTICAL) {
      return reject("ANCHOR_DRIFT_EXCEEDED", stepH, stepV, driftH, driftV);
    }
    return new Decision(true, "OK", stepH, stepV, driftH, driftV);
  }

  private static float[] resolveAnchor(Session session, int npcSerial, float[] previousPos) {
    AnchorState state = stateFor(session);
    synchronized (state) {
      float[] anchor = state.spawnAnchors.get(npcSerial);
      if (anchor == null && FairPlayReportBridge.isWithinBounds(previousPos)) {
        anchor = previousPos.clone();
        state.spawnAnchors.put(npcSerial, anchor);
      }
      return anchor;
    }
  }

  private static AnchorState stateFor(Session session) {
    AnchorState state = STATES.computeIfAbsent(session, ignored -> new AnchorState());
    int charId = session.characterId();
    String runId = session.dungeonRunId();
    String sectorId = session.combatSector();
    synchronized (state) {
      if (state.characterId != charId
          || !Objects.equals(state.runId, runId)
          || !Objects.equals(state.sectorId, sectorId)) {
        state.characterId = charId;
        state.runId = runId;
        state.sectorId = sectorId;
        state.spawnAnchors.clear();
      }
    }
    return state;
  }

  private static double planarDistance(float[] a, float[] b) {
    return Math.hypot((double) b[0] - a[0], (double) b[2] - a[2]);
  }

  private static Decision reject(
      String reason, double stepH, double stepV, double driftH, double driftV) {
    return new Decision(false, reason, stepH, stepV, driftH, driftV);
  }
}

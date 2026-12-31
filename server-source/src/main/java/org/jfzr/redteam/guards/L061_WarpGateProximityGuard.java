// 【模块职责】提供 L061 传送门空间距离校验与 0x75AA 踩门写库去重限流守卫胶囊。
// 【上游入口与下游输出】供 StageSectorRouter 的 onStepInWarpGate 与 onChangeSector 单行接入，不修改存量持久化逻辑。
// 【线程模型与不变量】按会话弱引用并发加锁记录最近落库快照；门坐标缺失时仅告警并安全降级，不误卡正常玩家。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整容差或限流窗口后执行 build.py 与 L061_StageClearLootFuzzTest 核对。
package org.jfzr.redteam.guards;

import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;
import org.jfzr.session.Session;
import org.jfzr.world.stage.StageGraph;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L061_WarpGateProximityGuard {
  private static final Logger log = LoggerFactory.getLogger(L061_WarpGateProximityGuard.class);

  public static final double DEFAULT_GATE_TRIGGER_RADIUS = 6.0;
  public static final double CLIENT_SYNC_LAG_MARGIN = 6.0;
  public static final double DEFAULT_PROXIMITY_TOLERANCE =
      DEFAULT_GATE_TRIGGER_RADIUS + CLIENT_SYNC_LAG_MARGIN;
  public static final long DEFAULT_STEP_IN_MIN_INTERVAL_MS = 500L;

  private record StepInSnapshot(
      String stageId, String sectorId, String gateId, boolean stepIn, long lastPersistMs) {
    boolean matchesState(String stage, String sector, String gate, boolean entering) {
      return stepIn == entering
          && Objects.equals(stageId, stage)
          && Objects.equals(sectorId, sector)
          && Objects.equals(gateId, gate);
    }
  }

  private static final Map<Session, StepInSnapshot> SESSION_STEP_STATES = new WeakHashMap<>();

  private L061_WarpGateProximityGuard() {}

  /**
   * 校验玩家坐标是否处于目标传送门的平面（XZ）触发容差范围内。
   * 缺失或非法门坐标时安全降级为仅记录告警并返回 true，避免因静态数据缺失误卡正常玩家。
   */
  public static boolean isWithinGateProximity(
      float[] playerPos, float[] gatePos, double tolerance) {
    if (!hasValidCoordinates(gatePos)) {
      log.warn("[L061] Missing or invalid warp gate coordinates; degrading safely to allow warp");
      return true;
    }
    if (!hasValidCoordinates(playerPos)) {
      log.warn("[L061] Missing or invalid player coordinates; rejecting warp gate proximity check");
      return false;
    }
    if (!Double.isFinite(tolerance) || tolerance < 0.0) {
      log.warn("[L061] Invalid proximity tolerance={}; rejecting warp gate check", tolerance);
      return false;
    }
    double dx = (double) horizontalX(playerPos) - horizontalX(gatePos);
    double dz = (double) horizontalZ(playerPos) - horizontalZ(gatePos);
    double distance = Math.hypot(dx, dz);
    if (distance > tolerance) {
      log.debug(
          "[L061] Rejected out-of-range warp gate request: distance={} tolerance={}",
          distance,
          tolerance);
      return false;
    }
    return true;
  }

  /**
   * StageSectorRouter.onChangeSector 单行接线入口：从 StageGraph 解析门坐标与半径后执行距离校验。
   */
  public static boolean canUseWarpGate(
      Session session, StageGraph stageGraph, String sectorId, String gateId) {
    if (session == null || isBlank(sectorId) || isBlank(gateId)) {
      return false;
    }
    StageGraph.Gate gate = resolveGate(stageGraph, sectorId, gateId);
    if (gate == null || gate.position() == null) {
      return isWithinGateProximity(session.scenePosition(), null, DEFAULT_PROXIMITY_TOLERANCE);
    }
    float[] gatePos =
        new float[] {(float) gate.position().x(), (float) gate.position().z()};
    double tolerance = effectiveTolerance(gate.radius());
    return isWithinGateProximity(session.scenePosition(), gatePos, tolerance);
  }

  /**
   * 校验 0x75AA 踩门事件是否应当触发 SQLite 持久化。
   * 未清图、状态未变化或在限流窗口内的高频重复请求均在内存层短路返回 false。
   */
  public static boolean shouldPersistStepIn(
      Session session,
      String stageId,
      String sectorId,
      String gateId,
      boolean stepIn,
      boolean passageReady,
      long nowMs) {
    if (session == null || isBlank(stageId) || isBlank(sectorId) || isBlank(gateId)) {
      return false;
    }
    if (!passageReady) {
      log.debug(
          "[L061] Short-circuited 0x75AA persistence before sector clear: char={} gate={}",
          session.characterId(),
          gateId);
      return false;
    }
    return tryRecordStepIn(session, stageId, sectorId, gateId, stepIn, nowMs);
  }

  /** 清理会话内存中的踩门限流状态，用于切图、下线或测试隔离。 */
  public static void clearSessionState(Session session) {
    if (session == null) {
      return;
    }
    synchronized (SESSION_STEP_STATES) {
      SESSION_STEP_STATES.remove(session);
    }
  }

  private static boolean tryRecordStepIn(
      Session session,
      String stageId,
      String sectorId,
      String gateId,
      boolean stepIn,
      long nowMs) {
    synchronized (SESSION_STEP_STATES) {
      StepInSnapshot previous = SESSION_STEP_STATES.get(session);
      if (previous != null) {
        if (previous.matchesState(stageId, sectorId, gateId, stepIn)) {
          return false;
        }
        if (isThrottled(previous.lastPersistMs(), nowMs)) {
          return false;
        }
      }
      SESSION_STEP_STATES.put(
          session, new StepInSnapshot(stageId, sectorId, gateId, stepIn, nowMs));
      return true;
    }
  }

  private static boolean isThrottled(long lastPersistMs, long nowMs) {
    if (nowMs < lastPersistMs) {
      return true;
    }
    return (nowMs - lastPersistMs) < DEFAULT_STEP_IN_MIN_INTERVAL_MS;
  }

  private static StageGraph.Gate resolveGate(
      StageGraph stageGraph, String sectorId, String gateId) {
    if (stageGraph == null) {
      return null;
    }
    StageGraph.Sector sector = stageGraph.sectors().get(sectorId);
    if (sector == null) {
      return null;
    }
    return sector.gates().get(gateId);
  }

  private static double effectiveTolerance(Double gateRadius) {
    if (gateRadius != null && Double.isFinite(gateRadius) && gateRadius >= 0.0) {
      return gateRadius + CLIENT_SYNC_LAG_MARGIN;
    }
    return DEFAULT_PROXIMITY_TOLERANCE;
  }

  private static boolean hasValidCoordinates(float[] coords) {
    if (coords == null || coords.length < 2) {
      return false;
    }
    if (!Float.isFinite(coords[0]) || !Float.isFinite(coords[1])) {
      return false;
    }
    return coords.length < 3 || Float.isFinite(coords[2]);
  }

  private static float horizontalX(float[] coords) {
    return coords[0];
  }

  private static float horizontalZ(float[] coords) {
    return coords.length >= 3 ? coords[2] : coords[1];
  }

  private static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }
}

// 【模块职责】校验玩家当前权威坐标与传送门几何距离，拦截 0x75AA/0xD753 远程越距踏门与切扇区。
// 【上游入口与下游输出】StageSectorRouter.onStepInWarpGate 与 onChangeSector 调用；读取 Session 坐标与 WarpGateTable 几何返回校验结论。
// 【线程模型与不变量】无状态纯校验，线程安全；非有限坐标、越界坐标或超出传送门半径+网络容差一律拒绝。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持容差兼容原版传送门碰撞半径；修改后运行 L061_StageClearLootFuzzTest_PR1215。

package org.jfzr.redteam.guards;

import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.protocol.WarpGateTable;
import org.jfzr.session.Session;

public final class L061_WarpGateProximityGuard_PR1215 {
  public static final double DEFAULT_GATE_INTERACT_RADIUS = 350.0;
  public static final double DEFAULT_GATE_RADIUS_MARGIN = 150.0;
  public static final double DEFAULT_VERTICAL_TOLERANCE = 300.0;

  public record GateGeometry(double x, double y, double z, double radius) {}

  public record Decision(
      boolean allowed, String reason, double planarDistance, double maxAllowedRadius) {}

  private L061_WarpGateProximityGuard_PR1215() {}

  public static boolean isPlayerNearGate(Session session, GateGeometry gate) {
    if (session == null) {
      return false;
    }
    return checkProximity(session.scenePosition(), gate).allowed();
  }

  public static Decision checkSectorGate(
      Session session, String stageId, String sectorId, String gateId) {
    if (session == null || stageId == null || sectorId == null || gateId == null) {
      return new Decision(false, "INVALID_CONTEXT", Double.POSITIVE_INFINITY, 0.0);
    }
    WarpGateTable.SectorInfo info = WarpGateTable.sector(stageId, sectorId);
    if (info == null || !info.gates.containsKey(gateId)) {
      return new Decision(false, "UNKNOWN_GATE_GEOMETRY", Double.POSITIVE_INFINITY, 0.0);
    }
    double[] xz = info.gates.get(gateId);
    if (xz == null || xz.length < 2) {
      return new Decision(false, "UNKNOWN_GATE_GEOMETRY", Double.POSITIVE_INFINITY, 0.0);
    }
    double radius = info.radius.getOrDefault(gateId, 0.0);
    GateGeometry gate = new GateGeometry(xz[0], info.centerY, xz[1], radius);
    return checkProximity(session.scenePosition(), gate);
  }

  public static Decision checkProximity(float[] playerPos, GateGeometry gate) {
    if (!FairPlayReportBridge.isWithinBounds(playerPos)) {
      return new Decision(false, "INVALID_PLAYER_POSITION", Double.POSITIVE_INFINITY, 0.0);
    }
    if (gate == null || !Double.isFinite(gate.x()) || !Double.isFinite(gate.z())) {
      return new Decision(false, "INVALID_GATE_GEOMETRY", Double.POSITIVE_INFINITY, 0.0);
    }
    double maxRadius = resolveAllowedRadius(gate.radius());
    double planar = Math.hypot((double) playerPos[0] - gate.x(), (double) playerPos[2] - gate.z());
    if (!Double.isFinite(planar) || planar > maxRadius) {
      return new Decision(false, "OUT_OF_WARP_GATE_RANGE", planar, maxRadius);
    }
    if (Double.isFinite(gate.y())) {
      double vertical = Math.abs((double) playerPos[1] - gate.y());
      if (!Double.isFinite(vertical) || vertical > DEFAULT_VERTICAL_TOLERANCE) {
        return new Decision(false, "OUT_OF_WARP_GATE_VERTICAL", planar, maxRadius);
      }
    }
    return new Decision(true, "OK", planar, maxRadius);
  }

  private static double resolveAllowedRadius(double configuredRadius) {
    if (Double.isFinite(configuredRadius) && configuredRadius > 0.0) {
      return configuredRadius + DEFAULT_GATE_RADIUS_MARGIN;
    }
    return DEFAULT_GATE_INTERACT_RADIUS;
  }
}

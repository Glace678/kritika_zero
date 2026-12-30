// 【模块职责】提供传送门空间可达性校验与权威跃迁原子提交守卫，同时消除正常过门误杀与远程全图切区漏检。
// 【上游入口与下游输出】供 StageSectorRouter 与 CrossStageTransfer 接线调用；同步写入 Session、FairPlayReportBridge 与村庄 VillagePositionStream。
// 【线程模型与不变量】无全局可变位置状态；单会话跃迁在 session 监视器下原子提交，仅接受有限坐标与非负延迟容差。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持 L057 零冲突锁，改后运行 python3 server-source/build.py 与 MovementTeleportFuzzTest。

package org.jfzr.redteam.guards;

import org.jfzr.data.Database;
import org.jfzr.fairplay.EconomyAndProtocolValidator;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.net.aoi.VillagePositionStream;
import org.jfzr.session.Session;
import org.jfzr.world.stage.StageGraph;

/**
 * L057 warp-gate proximity verification and authoritative warp commit guard.
 */
public final class L057_WarpGateAuthorityGuard {
  public static final float MIN_GATE_RADIUS = 120.0f;
  public static final float DEFAULT_LATENCY_MARGIN = 150.0f;

  private static volatile VillagePositionStream boundVillageStream;

  private L057_WarpGateAuthorityGuard() {}

  public static void bindVillagePositionStream(VillagePositionStream stream) {
    boundVillageStream = stream;
  }

  public static void unbindVillagePositionStream() {
    boundVillageStream = null;
  }

  public static boolean isWithinGateReach(float[] playerPos, float[] gatePos, float gateRadius) {
    return isWithinGateReach(playerPos, gatePos, gateRadius, DEFAULT_LATENCY_MARGIN);
  }

  public static boolean isWithinGateReach(
      float[] playerPos, float[] gatePos, float gateRadius, float latencyMargin) {
    if (!isFinitePosition(playerPos) || !isFinitePosition(gatePos)) {
      return false;
    }
    if (!Float.isFinite(gateRadius) || !Float.isFinite(latencyMargin) || latencyMargin < 0.0f) {
      return false;
    }
    double horizontalDistance = horizontalDistance(playerPos, gatePos);
    double allowedReach = allowedReach(gateRadius, latencyMargin);
    return Double.isFinite(horizontalDistance) && horizontalDistance <= allowedReach;
  }

  public static boolean verifyGateReach(
      Database db, Session session, StageGraph.Sector sector, String gateId) {
    return verifyGateReach(db, session, sector, gateId, DEFAULT_LATENCY_MARGIN);
  }

  public static boolean verifyGateReach(
      Database db, Session session, StageGraph.Sector sector, String gateId, float latencyMargin) {
    if (session == null || sector == null || gateId == null || gateId.isBlank()) {
      return false;
    }
    StageGraph.Gate gate = sector.gates().get(gateId);
    if (gate == null || gate.position() == null) {
      return false;
    }
    float gateY = sector.centerY() == null ? 0.0f : sector.centerY().floatValue();
    float[] gatePos = new float[] {
      (float) gate.position().x(), gateY, (float) gate.position().z()
    };
    float gateRadius = gate.radius() == null ? MIN_GATE_RADIUS : gate.radius().floatValue();
    return verifyGateReach(db, session, gatePos, gateRadius, latencyMargin);
  }

  public static boolean verifyGateReach(
      Database db, Session session, float[] gatePos, float gateRadius) {
    return verifyGateReach(db, session, gatePos, gateRadius, DEFAULT_LATENCY_MARGIN);
  }

  public static boolean verifyGateReach(
      Database db, Session session, float[] gatePos, float gateRadius, float latencyMargin) {
    if (session == null) {
      return false;
    }
    float[] playerPos = session.scenePosition();
    if (isWithinGateReach(playerPos, gatePos, gateRadius, latencyMargin)) {
      return true;
    }
    recordGateReachViolation(db, session, playerPos, gatePos, gateRadius, latencyMargin);
    return false;
  }

  public static void commitAuthorizedWarp(Session session, float[] targetPos) {
    commitAuthorizedWarp(session, targetPos, boundVillageStream);
  }

  public static void commitAuthorizedWarp(
      Session session, float[] targetPos, VillagePositionStream villageStream) {
    if (session == null || !isFinitePosition(targetPos)) {
      return;
    }
    float[] safeTarget = new float[] {targetPos[0], targetPos[1], targetPos[2]};
    synchronized (session) {
      session.scenePosition(safeTarget);
      FairPlayReportBridge.recordWarp(session, safeTarget);
      if (session.villageEntry() && villageStream != null) {
        villageStream.syncAuthoritativePosition(session, safeTarget);
      }
    }
  }

  private static void recordGateReachViolation(
      Database db,
      Session session,
      float[] playerPos,
      float[] gatePos,
      float gateRadius,
      float latencyMargin) {
    if (!isFinitePosition(playerPos)) {
      FairPlayReportBridge.recordGeometryViolation(db, session);
      return;
    }
    if (!isFinitePosition(gatePos)
        || !Float.isFinite(gateRadius)
        || !Float.isFinite(latencyMargin)
        || latencyMargin < 0.0f) {
      return;
    }
    double allowed = allowedReach(gateRadius, latencyMargin);
    double observed = horizontalDistance(playerPos, gatePos);
    long allowedUnits = Math.max(0L, Math.round(allowed));
    long observedUnits = Math.max(allowedUnits + 1L, Math.round(observed));
    EconomyAndProtocolValidator.Scene scene =
        session.villageEntry()
            ? EconomyAndProtocolValidator.Scene.TOWN
            : EconomyAndProtocolValidator.Scene.STAGE;
    FairPlayReportBridge.checkProtocolMessage(
        db, session, scene, scene, observedUnits, allowedUnits);
  }

  private static double horizontalDistance(float[] playerPos, float[] gatePos) {
    double dx = (double) playerPos[0] - gatePos[0];
    double dz = (double) playerPos[2] - gatePos[2];
    return Math.hypot(dx, dz);
  }

  private static double allowedReach(float gateRadius, float latencyMargin) {
    return (double) Math.max(gateRadius, MIN_GATE_RADIUS) + latencyMargin;
  }

  private static boolean isFinitePosition(float[] pos) {
    return pos != null
        && pos.length >= 3
        && Float.isFinite(pos[0])
        && Float.isFinite(pos[1])
        && Float.isFinite(pos[2]);
  }
}

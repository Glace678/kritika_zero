// 【模块职责】以场景厘米单位（1m=100u）统一传送门距离校验，并原子执行坐标提交与缩放后的 FairPlay/EKF 重锚。
// 【上游入口与下游输出】供 StageSectorRouter 与 CrossStageTransfer 接线；联动 Session、FairPlayReportBridge 与 VillagePositionStream。
// 【线程模型与不变量】无全局可变位置状态；单会话跃迁在 session 锁内原子提交，仅接受有限坐标与非负容差。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持 L057 零冲突锁，改后运行 server-source/build.py 与 L057_SectorPortalAuthorityTest。

package org.jfzr.redteam.guards;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.fairplay.EconomyAndProtocolValidator;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.net.aoi.VillagePositionStream;
import org.jfzr.physics.Vec;
import org.jfzr.session.Session;
import org.jfzr.world.stage.StageGraph;
import org.jfzr.world.stage.StagePortals;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * L057 统一尺度传送门距离校验与原子重锚守卫胶囊（1m = 100 场景单位）。
 */
public final class L057_PortalReachAndCommitGuard {
  private static final Logger log = LoggerFactory.getLogger(L057_PortalReachAndCommitGuard.class);

  public static final double SCENE_UNITS_PER_METER = 100.0;
  public static final double TELEMETRY_POSITION_SCALE = 0.01;
  public static final double METRIC_RADIUS_CUTOFF = 10.0;
  public static final double DEFAULT_SCENE_GATE_RADIUS =
      StagePortals.DEFAULT_GATE_RADIUS * SCENE_UNITS_PER_METER;
  public static final double MIN_SCENE_GATE_RADIUS = 120.0;
  public static final double DEFAULT_LATENCY_MARGIN = 150.0;

  private static volatile VillagePositionStream boundVillageStream;

  public enum CommitStatus {
    COMMITTED,
    COMMITTED_SERVER_FORCED,
    REJECTED_OUT_OF_REACH,
    REJECTED_INVALID_INPUT
  }

  public record CommitOutcome(
      CommitStatus status, double observedDistance, double allowedReach) {
    public boolean committed() {
      return status == CommitStatus.COMMITTED
          || status == CommitStatus.COMMITTED_SERVER_FORCED;
    }
  }

  private static final class TelemetrySyncHandles {
    static final Field STATES_FIELD;
    static final Method SESSION_KEY_METHOD;
    static final Method RESYNC_METHOD;
    static final Field TELEMETRY_FIELD;
    static final Field LAST_SERVER_MS_FIELD;
    static final boolean AVAILABLE;

    static {
      Field states = null;
      Method sessionKey = null;
      Method resync = null;
      Field telemetry = null;
      Field lastServerMs = null;
      boolean ok = false;
      try {
        Class<?> bridge = FairPlayReportBridge.class;
        states = bridge.getDeclaredField("STATES");
        states.setAccessible(true);
        sessionKey = bridge.getDeclaredMethod("sessionKey", Session.class);
        sessionKey.setAccessible(true);
        Class<?> stateClass = Class.forName(bridge.getName() + "$SessionState");
        resync = bridge.getDeclaredMethod("resyncTelemetryState", stateClass, Vec.class, long.class);
        resync.setAccessible(true);
        telemetry = stateClass.getDeclaredField("telemetry");
        telemetry.setAccessible(true);
        lastServerMs = stateClass.getDeclaredField("lastServerMs");
        lastServerMs.setAccessible(true);
        ok = true;
      } catch (ReflectiveOperationException ex) {
        log.warn("[l057] FairPlay telemetry resync handle init failed: {}", ex.getMessage());
      }
      STATES_FIELD = states;
      SESSION_KEY_METHOD = sessionKey;
      RESYNC_METHOD = resync;
      TELEMETRY_FIELD = telemetry;
      LAST_SERVER_MS_FIELD = lastServerMs;
      AVAILABLE = ok;
    }

    private TelemetrySyncHandles() {}
  }

  private L057_PortalReachAndCommitGuard() {}

  public static void bindVillagePositionStream(VillagePositionStream stream) {
    boundVillageStream = stream;
  }

  public static void unbindVillagePositionStream() {
    boundVillageStream = null;
  }

  /** 将门半径统一归一化为场景单位（1m=100u）；<=10.0 视为米制并自动乘以 100。 */
  public static double normalizeRadiusToSceneUnits(Double rawRadius) {
    if (rawRadius == null || rawRadius == 0.0) {
      return DEFAULT_SCENE_GATE_RADIUS;
    }
    double value = rawRadius;
    if (!Double.isFinite(value) || value < 0.0) {
      return Double.NaN;
    }
    double scaled = value <= METRIC_RADIUS_CUTOFF ? value * SCENE_UNITS_PER_METER : value;
    if (!Double.isFinite(scaled)) {
      return Double.NaN;
    }
    return Math.max(MIN_SCENE_GATE_RADIUS, scaled);
  }

  public static double allowedReachSceneUnits(Double rawRadius, double latencyMargin) {
    if (!Double.isFinite(latencyMargin) || latencyMargin < 0.0) {
      return Double.NaN;
    }
    double radius = normalizeRadiusToSceneUnits(rawRadius);
    if (!Double.isFinite(radius)) {
      return Double.NaN;
    }
    double limit = radius + latencyMargin;
    return Double.isFinite(limit) ? limit : Double.NaN;
  }

  public static boolean isWithinGateReach(
      float[] playerPos, float[] gatePos, Double rawGateRadius) {
    return isWithinGateReach(playerPos, gatePos, rawGateRadius, DEFAULT_LATENCY_MARGIN);
  }

  public static boolean isWithinGateReach(
      float[] playerPos, float[] gatePos, Double rawGateRadius, double latencyMargin) {
    if (!isFinitePosition(playerPos) || !isFinitePosition(gatePos)) {
      return false;
    }
    double allowed = allowedReachSceneUnits(rawGateRadius, latencyMargin);
    if (!Double.isFinite(allowed)) {
      return false;
    }
    double distance = horizontalDistance(playerPos, gatePos);
    return Double.isFinite(distance) && distance <= allowed;
  }

  public static boolean verifyGateReach(
      Database db, Session session, StageGraph.Sector sector, String gateId) {
    return verifyGateReach(db, session, sector, gateId, DEFAULT_LATENCY_MARGIN);
  }

  public static boolean verifyGateReach(
      Database db,
      Session session,
      StageGraph.Sector sector,
      String gateId,
      double latencyMargin) {
    StageGraph.Gate gate = resolveGate(sector, gateId);
    if (session == null || gate == null) {
      return false;
    }
    return verifyGateReach(db, session, gatePositionOf(sector, gate), gate.radius(), latencyMargin);
  }

  public static boolean verifyGateReach(
      Database db,
      Session session,
      float[] gatePos,
      Double rawGateRadius,
      double latencyMargin) {
    if (session == null) {
      return false;
    }
    float[] playerPos = session.scenePosition();
    if (isWithinGateReach(playerPos, gatePos, rawGateRadius, latencyMargin)) {
      return true;
    }
    recordGateReachViolation(db, session, playerPos, gatePos, rawGateRadius, latencyMargin);
    return false;
  }

  public static CommitOutcome authorizeGateAndCommitWarp(
      Database db,
      Session session,
      StageGraph.Sector sector,
      String gateId,
      float[] targetPos,
      float[] targetDir) {
    return authorizeGateAndCommitWarp(
        db, session, sector, gateId, targetPos, targetDir, DEFAULT_LATENCY_MARGIN, boundVillageStream);
  }

  public static CommitOutcome authorizeGateAndCommitWarp(
      Database db,
      Session session,
      StageGraph.Sector sector,
      String gateId,
      float[] targetPos,
      float[] targetDir,
      double latencyMargin,
      VillagePositionStream villageStream) {
    StageGraph.Gate gate = resolveGate(sector, gateId);
    if (gate == null) {
      return new CommitOutcome(CommitStatus.REJECTED_INVALID_INPUT, Double.NaN, Double.NaN);
    }
    return authorizeGateAndCommitWarp(
        db,
        session,
        gatePositionOf(sector, gate),
        gate.radius(),
        targetPos,
        targetDir,
        latencyMargin,
        villageStream);
  }

  public static CommitOutcome authorizeGateAndCommitWarp(
      Database db,
      Session session,
      float[] gatePos,
      Double rawGateRadius,
      float[] targetPos,
      float[] targetDir,
      double latencyMargin,
      VillagePositionStream villageStream) {
    if (session == null || !isFinitePosition(targetPos) || !isFinitePosition(gatePos)) {
      return new CommitOutcome(CommitStatus.REJECTED_INVALID_INPUT, Double.NaN, Double.NaN);
    }
    double allowed = allowedReachSceneUnits(rawGateRadius, latencyMargin);
    if (!Double.isFinite(allowed)) {
      return new CommitOutcome(CommitStatus.REJECTED_INVALID_INPUT, Double.NaN, Double.NaN);
    }
    float[] playerPos = session.scenePosition();
    if (!isFinitePosition(playerPos)) {
      FairPlayReportBridge.recordGeometryViolation(db, session);
      return new CommitOutcome(CommitStatus.REJECTED_OUT_OF_REACH, Double.NaN, allowed);
    }
    double distance = horizontalDistance(playerPos, gatePos);
    if (!Double.isFinite(distance) || distance > allowed) {
      recordGateReachViolation(db, session, playerPos, gatePos, rawGateRadius, latencyMargin);
      return new CommitOutcome(CommitStatus.REJECTED_OUT_OF_REACH, distance, allowed);
    }
    commitWarpAtomically(session, targetPos, targetDir, villageStream);
    return new CommitOutcome(CommitStatus.COMMITTED, distance, allowed);
  }

  /** 无门体坐标元数据的特殊脚本切区：显式服务端权威强制传送，跳过距离校验但仍执行缩放后的 recordWarp 重锚。 */
  public static CommitOutcome commitAuthoritativeForcedWarp(
      Session session, float[] targetPos, float[] targetDir) {
    return commitAuthoritativeForcedWarp(session, targetPos, targetDir, boundVillageStream);
  }

  public static CommitOutcome commitAuthoritativeForcedWarp(
      Session session,
      float[] targetPos,
      float[] targetDir,
      VillagePositionStream villageStream) {
    if (session == null || !isFinitePosition(targetPos)) {
      return new CommitOutcome(CommitStatus.REJECTED_INVALID_INPUT, Double.NaN, Double.NaN);
    }
    commitWarpAtomically(session, targetPos, targetDir, villageStream);
    return new CommitOutcome(CommitStatus.COMMITTED_SERVER_FORCED, 0.0, Double.POSITIVE_INFINITY);
  }

  private static void commitWarpAtomically(
      Session session,
      float[] targetPos,
      float[] targetDir,
      VillagePositionStream villageStream) {
    float[] safeTarget = new float[] {targetPos[0], targetPos[1], targetPos[2]};
    float[] safeDir = isFinitePosition(targetDir)
        ? new float[] {targetDir[0], targetDir[1], targetDir[2]}
        : null;
    synchronized (session) {
      session.scenePosition(safeTarget);
      if (safeDir != null) {
        session.sceneDirection(safeDir);
      }
      FairPlayReportBridge.recordWarp(session, safeTarget);
      resyncScaledTelemetryEpoch(session, safeTarget);
      if (session.villageEntry() && villageStream != null) {
        villageStream.syncAuthoritativePosition(session, safeTarget);
      }
    }
  }

  private static void resyncScaledTelemetryEpoch(Session session, float[] targetPos) {
    if (!TelemetrySyncHandles.AVAILABLE) {
      return;
    }
    try {
      @SuppressWarnings("unchecked")
      Map<String, Object> states = (Map<String, Object>) TelemetrySyncHandles.STATES_FIELD.get(null);
      String key = (String) TelemetrySyncHandles.SESSION_KEY_METHOD.invoke(null, session);
      Object state = states.get(key);
      if (state == null) {
        return;
      }
      synchronized (state) {
        if (TelemetrySyncHandles.TELEMETRY_FIELD.get(state) == null) {
          return;
        }
        long lastServerMs = TelemetrySyncHandles.LAST_SERVER_MS_FIELD.getLong(state);
        long nowNanos = Math.max(1L, lastServerMs) * 1_000_000L;
        Vec scaled = new Vec(targetPos[0], targetPos[1], targetPos[2]).scale(TELEMETRY_POSITION_SCALE);
        TelemetrySyncHandles.RESYNC_METHOD.invoke(null, state, scaled, nowNanos);
      }
    } catch (ReflectiveOperationException ex) {
      log.warn("[l057] scaled EKF telemetry resync failed: {}", ex.getMessage());
    }
  }

  private static StageGraph.Gate resolveGate(StageGraph.Sector sector, String gateId) {
    if (sector == null || gateId == null || gateId.isBlank()) {
      return null;
    }
    StageGraph.Gate gate = sector.gates().get(gateId);
    if (gate == null || gate.position() == null) {
      return null;
    }
    return gate;
  }

  private static float[] gatePositionOf(StageGraph.Sector sector, StageGraph.Gate gate) {
    float gateY = sector.centerY() == null ? 0.0f : sector.centerY().floatValue();
    return new float[] {(float) gate.position().x(), gateY, (float) gate.position().z()};
  }

  private static void recordGateReachViolation(
      Database db,
      Session session,
      float[] playerPos,
      float[] gatePos,
      Double rawGateRadius,
      double latencyMargin) {
    if (!isFinitePosition(playerPos)) {
      FairPlayReportBridge.recordGeometryViolation(db, session);
      return;
    }
    double allowed = allowedReachSceneUnits(rawGateRadius, latencyMargin);
    if (!isFinitePosition(gatePos) || !Double.isFinite(allowed)) {
      return;
    }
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

  private static boolean isFinitePosition(float[] pos) {
    return pos != null
        && pos.length >= 3
        && Float.isFinite(pos[0])
        && Float.isFinite(pos[1])
        && Float.isFinite(pos[2]);
  }
}

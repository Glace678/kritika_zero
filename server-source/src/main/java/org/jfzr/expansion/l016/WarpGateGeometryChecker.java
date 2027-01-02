// 【模块职责】只读核验玩家权威坐标与目标传送门的平面及垂直距离，并支持混沌塔源扇区解析。
// 【上游入口与下游输出】WarpGateGuardInterceptor 调用本校验器；默认委托 WarpGateTable.sector，测试可注入纯内存桩。
// 【线程模型与不变量】无可变共享状态；返回不可变 DistanceVerdict，不修改会话坐标或静态门表。
// 【安全修改指南】调整距离公式或兜底策略后运行 L016WarpGateGuardTest 复核平面、垂直与混沌塔用例。
package org.jfzr.expansion.l016;

import java.util.Map;
import java.util.Objects;
import org.jfzr.combat.ChaosTower;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.protocol.WarpGateTable;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class WarpGateGeometryChecker {

  private static final Logger log = LoggerFactory.getLogger(WarpGateGeometryChecker.class);

  public record LookupContext(String stageId, String sectorId, boolean tower) {}

  public record SectorGeometry(
      double centerY, Map<String, double[]> gates, Map<String, Double> radius) {

    public static SectorGeometry from(WarpGateTable.SectorInfo info) {
      if (info == null) {
        return null;
      }
      return new SectorGeometry(info.centerY, info.gates, info.radius);
    }
  }

  @FunctionalInterface
  public interface SectorLookup {
    SectorGeometry lookup(String stageId, String sectorId);
  }

  public enum VerdictReason {
    WITHIN_RANGE,
    GEOMETRY_UNAVAILABLE,
    INVALID_POSITION,
    MISSING_RADIUS,
    PLANAR_OUT_OF_RANGE,
    VERTICAL_OUT_OF_RANGE
  }

  public record DistanceVerdict(
      boolean allowed, double observedDistance, double maxAllowedDistance, VerdictReason reason) {}

  public static final SectorLookup DEFAULT_LOOKUP =
      (stageId, sectorId) -> {
        try {
          return SectorGeometry.from(WarpGateTable.sector(stageId, sectorId));
        } catch (IllegalArgumentException ex) {
          log.warn(
              "[l016] Ambiguous stage lookup in WarpGateTable stage={} sector={}: {}",
              stageId,
              sectorId,
              ex.getMessage());
          return null;
        }
      };

  private final SectorLookup sectorLookup;

  public WarpGateGeometryChecker() {
    this(DEFAULT_LOOKUP);
  }

  public WarpGateGeometryChecker(SectorLookup sectorLookup) {
    this.sectorLookup = Objects.requireNonNull(sectorLookup, "sectorLookup");
  }

  public static LookupContext resolveLookupContext(Session session) {
    if (session == null) {
      return null;
    }
    if (session.stageRoom() != null && session.stageRoom().combat() != null) {
      StageCombatState combat = session.stageRoom().combat();
      if (combat.hasTower()) {
        ChaosTower tower = combat.tower();
        if (tower != null && tower.source() != null) {
          return new LookupContext(tower.source().stage(), tower.source().sector(), true);
        }
      }
    }
    return new LookupContext(session.currentStage(), session.combatSector(), false);
  }

  public DistanceVerdict evaluateDistance(
      Session session, String gateId, WarpGateGuardConfig config) {
    LookupContext context = resolveLookupContext(session);
    if (context == null) {
      return unavailableVerdict(config);
    }
    return evaluateDistance(session, context.stageId(), context.sectorId(), gateId, config);
  }

  public DistanceVerdict evaluateDistance(
      Session session,
      String stageId,
      String sectorId,
      String gateId,
      WarpGateGuardConfig config) {
    WarpGateGuardConfig effectiveConfig = config == null ? WarpGateGuardConfig.defaults() : config;
    if (isBlank(stageId) || isBlank(sectorId) || isBlank(gateId)) {
      return unavailableVerdict(effectiveConfig);
    }
    SectorGeometry sector;
    try {
      sector = sectorLookup.lookup(stageId, sectorId);
    } catch (IllegalArgumentException ex) {
      log.warn(
          "[l016] Sector geometry lookup failed stage={} sector={}: {}",
          stageId,
          sectorId,
          ex.getMessage());
      return unavailableVerdict(effectiveConfig);
    }
    double[] gate = extractGatePoint(sector, gateId);
    if (gate == null) {
      return unavailableVerdict(effectiveConfig);
    }
    float[] pos = session == null ? null : session.scenePosition();
    if (!isValidPosition(pos)) {
      return new DistanceVerdict(false, 1.0, 0.0, VerdictReason.INVALID_POSITION);
    }
    double effectiveRadius = resolveRadius(sector, gateId, effectiveConfig);
    if (effectiveRadius < 0.0) {
      return new DistanceVerdict(false, 1.0, 0.0, VerdictReason.MISSING_RADIUS);
    }
    return compareDistances(pos, gate, sector.centerY(), effectiveRadius, effectiveConfig);
  }

  private static DistanceVerdict compareDistances(
      float[] pos,
      double[] gate,
      double centerY,
      double effectiveRadius,
      WarpGateGuardConfig config) {
    double planarDist = Math.hypot((double) pos[0] - gate[0], (double) pos[2] - gate[1]);
    double maxPlanar = effectiveRadius + config.planarTolerance();
    if (planarDist > maxPlanar) {
      return new DistanceVerdict(false, planarDist, maxPlanar, VerdictReason.PLANAR_OUT_OF_RANGE);
    }
    double verticalDelta = Math.abs((double) pos[1] - centerY);
    double maxVertical = config.verticalTolerance();
    if (verticalDelta > maxVertical) {
      return new DistanceVerdict(
          false, verticalDelta, maxVertical, VerdictReason.VERTICAL_OUT_OF_RANGE);
    }
    return new DistanceVerdict(true, planarDist, maxPlanar, VerdictReason.WITHIN_RANGE);
  }

  private static double resolveRadius(
      SectorGeometry sector, String gateId, WarpGateGuardConfig config) {
    Double declared = sector.radius() == null ? null : sector.radius().get(gateId);
    if (declared != null && Double.isFinite(declared) && declared > 0.0) {
      return declared;
    }
    if (config.rejectMissingRadius()) {
      return -1.0;
    }
    return config.defaultGateRadius();
  }

  private static double[] extractGatePoint(SectorGeometry sector, String gateId) {
    if (sector == null || !Double.isFinite(sector.centerY()) || sector.gates() == null) {
      return null;
    }
    double[] gate = sector.gates().get(gateId);
    if (gate == null || gate.length < 2 || !Double.isFinite(gate[0]) || !Double.isFinite(gate[1])) {
      return null;
    }
    return gate;
  }

  private static DistanceVerdict unavailableVerdict(WarpGateGuardConfig config) {
    boolean allowed = config == null || !config.rejectUnavailableGeometry();
    return new DistanceVerdict(allowed, 0.0, 0.0, VerdictReason.GEOMETRY_UNAVAILABLE);
  }

  private static boolean isValidPosition(float[] pos) {
    return pos != null
        && pos.length >= 3
        && Float.isFinite(pos[0])
        && Float.isFinite(pos[1])
        && Float.isFinite(pos[2]);
  }

  private static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }
}

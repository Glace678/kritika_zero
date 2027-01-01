// 【模块职责】委托权威拓扑求解器 L118StageTransitPhysicsBound，只读计算起始扇区到 Boss 扇区的安全最短跑图距离与物理耗时下界。
// 【上游入口与下游输出】上游传入不可变 StageGraph 与最大合法移速参数；输出显式区分 AVAILABLE/UNAVAILABLE 的 OptionalDouble 与 OptionalLong。
// 【线程模型与不变量】纯静态无状态工具类，线程安全；缺坐标、非法半径、空图或断图返回 Optional.empty()，非法移速或安全系数快速抛出 IllegalArgumentException。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持只读委托与保守向下取整语义；修改后运行 build.py、L118SafeStageTraversalBoundsTest 与 L118StageClearOutlierDetectorTest_PR1483/PR1487。

package org.jfzr.forensics;

import java.util.OptionalDouble;
import java.util.OptionalLong;
import org.jfzr.fairplay.MovementConsistencyValidator.Authority;
import org.jfzr.forensics.L118StageTransitPhysicsBound.PhysicsBound;
import org.jfzr.forensics.L118StageTransitPhysicsBound.Status;
import org.jfzr.forensics.L118StageTransitPhysicsBound.TransitConfig;
import org.jfzr.world.stage.StageGraph;

public final class L118SafeStageTraversalBounds {
  private static final Authority PURE_DISTANCE_AUTHORITY =
      new Authority(1e15, 1.0, 1.0, 0.0, 0.0, 0L);
  private static final TransitConfig PURE_DISTANCE_CONFIG =
      new TransitConfig(0.0, 1.0, 0L, 0L);

  private L118SafeStageTraversalBounds() {}

  public static OptionalDouble shortestTraversalDistance(StageGraph graph) {
    PhysicsBound bound =
        new L118StageTransitPhysicsBound()
            .computeBound(graph, PURE_DISTANCE_AUTHORITY, PURE_DISTANCE_CONFIG);
    if (bound.status() != Status.AVAILABLE) {
      return OptionalDouble.empty();
    }
    return OptionalDouble.of(bound.minDistanceUnits());
  }

  public static OptionalLong minPhysicalTraversalMs(
      StageGraph graph, double maxLegitimateMoveSpeed, double safetyFactor) {
    if (!Double.isFinite(maxLegitimateMoveSpeed) || maxLegitimateMoveSpeed <= 0.0) {
      throw new IllegalArgumentException(
          "maxLegitimateMoveSpeed must be finite and positive: " + maxLegitimateMoveSpeed);
    }
    if (!Double.isFinite(safetyFactor) || safetyFactor <= 0.0 || safetyFactor > 1.0) {
      throw new IllegalArgumentException(
          "safetyFactor must be finite and in (0, 1]: " + safetyFactor);
    }
    OptionalDouble shortestDistance = shortestTraversalDistance(graph);
    if (shortestDistance.isEmpty()) {
      return OptionalLong.empty();
    }
    double distance = shortestDistance.getAsDouble();
    if (!Double.isFinite(distance) || distance <= 0.0) {
      return OptionalLong.of(0L);
    }
    double minSeconds = (distance / maxLegitimateMoveSpeed) * safetyFactor;
    return OptionalLong.of(Math.max(0L, (long) Math.floor(minSeconds * 1000.0)));
  }
}

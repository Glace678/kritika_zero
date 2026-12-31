// 【模块职责】组合扫掠碰撞、导航三角网可行走区与探索路由边界，提供即插即用穿墙守卫胶囊。
// 【上游入口与下游输出】移动校验入口提交起止坐标；调用 SweptColliderCCD、NavigationMesh、PathSafety 与 StageExplorationGuard.RouteBook 返回放行或截断坐标。
// 【线程模型与不变量】实例完全不可变且无状态，可多线程共享；任一防线命中即返回带安全回退点的 Blocked 判决。
// 【安全修改指南（供人类与轻量 AI 阅读）】改容差或导航平面映射后必跑 MovementTeleportFuzzTest 与 PhysicsAuthorityRegressionTest。

package org.jfzr.redteam.guards;

import java.util.ArrayList;
import java.util.List;
import org.jfzr.physics.SweptColliderCCD;
import org.jfzr.physics.SweptColliderCCD.Box;
import org.jfzr.physics.SweptColliderCCD.Hit;
import org.jfzr.physics.Vec;
import org.jfzr.physics.navigation.NavigationMesh;
import org.jfzr.physics.navigation.PathSafety;
import org.jfzr.physics.navigation.Point2;
import org.jfzr.world.stage.StageExplorationGuard;

/**
 * Plug-and-play composite movement boundary guard combining swept AABB CCD,
 * NavigationMesh walkability / segment-in-domain checks, and StageExplorationGuard
 * route verification without mutating existing production movement classes.
 */
public final class L057_PhysicsNavBoundaryGuard {
  public static final Vec DEFAULT_HULL = new Vec(0.2, 0.35, 0.2);
  private static final double CLAMP_EPSILON = 1e-6;
  private static final int NAV_CLAMP_STEPS = 16;

  public record AABB(int id, Vec min, Vec max) {
    public AABB {
      if (min == null || max == null) {
        throw new IllegalArgumentException("AABB bounds must be non-null");
      }
      if (min.x() > max.x() || min.y() > max.y() || min.z() > max.z()) {
        throw new IllegalArgumentException("inverted AABB bounds");
      }
    }

    public Box toBox() {
      return new Box(id, min, max);
    }

    public static AABB fromBox(Box box) {
      if (box == null) {
        throw new IllegalArgumentException("box must be non-null");
      }
      return new AABB(box.id(), box.min(), box.max());
    }
  }

  public record ExplorationContext(String stage, String sector, String map) {
    public ExplorationContext {
      if (stage == null || stage.isBlank() || sector == null || sector.isBlank()
          || map == null || map.isBlank()) {
        throw new IllegalArgumentException("stage, sector, and map must be non-blank");
      }
    }
  }

  public enum BlockReason {
    NON_FINITE_ENDPOINT,
    SWEPT_OBSTACLE_COLLISION,
    NAVMESH_DESTINATION_OUT_OF_BOUNDS,
    NAVMESH_SEGMENT_OUT_OF_DOMAIN,
    EXPLORATION_BOUNDARY_VIOLATION
  }

  public sealed interface Decision permits Allowed, Blocked {
    boolean allowed();
  }

  public record Allowed(Vec destination) implements Decision {
    @Override
    public boolean allowed() {
      return true;
    }
  }

  public record Blocked(BlockReason reason, String detail, Vec safeClampPoint) implements Decision {
    public Blocked(BlockReason reason, Vec safeClampPoint) {
      this(reason, reason.name(), safeClampPoint);
    }

    @Override
    public boolean allowed() {
      return false;
    }
  }

  private final List<Box> obstacles;
  private final NavigationMesh navMesh;
  private final StageExplorationGuard.RouteBook explorationGuard;
  private final ExplorationContext explorationContext;
  private final Vec hullHalfExtent;

  public L057_PhysicsNavBoundaryGuard(
      List<AABB> obstacles,
      NavigationMesh navMesh,
      StageExplorationGuard.RouteBook explorationGuard) {
    this(obstacles, navMesh, explorationGuard, null, DEFAULT_HULL);
  }

  public L057_PhysicsNavBoundaryGuard(
      List<AABB> obstacles,
      NavigationMesh navMesh,
      StageExplorationGuard.RouteBook explorationGuard,
      ExplorationContext explorationContext) {
    this(obstacles, navMesh, explorationGuard, explorationContext, DEFAULT_HULL);
  }

  public L057_PhysicsNavBoundaryGuard(
      List<AABB> obstacles,
      NavigationMesh navMesh,
      StageExplorationGuard.RouteBook explorationGuard,
      ExplorationContext explorationContext,
      Vec hullHalfExtent) {
    Vec hull = hullHalfExtent == null ? DEFAULT_HULL : hullHalfExtent;
    if (hull.x() < 0 || hull.y() < 0 || hull.z() < 0) {
      throw new IllegalArgumentException("hullHalfExtent must be non-negative");
    }
    this.obstacles = toBoxes(obstacles);
    this.navMesh = navMesh;
    this.explorationGuard = explorationGuard;
    this.explorationContext = explorationContext;
    this.hullHalfExtent = hull;
  }

  public static L057_PhysicsNavBoundaryGuard fromBoxes(
      List<Box> boxes,
      NavigationMesh navMesh,
      StageExplorationGuard.RouteBook explorationGuard,
      ExplorationContext explorationContext,
      Vec hullHalfExtent) {
    List<AABB> converted = new ArrayList<>();
    if (boxes != null) {
      for (Box box : boxes) {
        converted.add(AABB.fromBox(box));
      }
    }
    return new L057_PhysicsNavBoundaryGuard(
        converted, navMesh, explorationGuard, explorationContext, hullHalfExtent);
  }

  /**
   * Assertion guard preventing silent physics bypass when -Djfzr.p9.physics=true
   * is configured with an empty or null static obstacle list.
   */
  public static void requireNonEmptyObstaclesWhenEnabled(boolean physicsEnabled, List<?> obstacles) {
    if (physicsEnabled && (obstacles == null || obstacles.isEmpty())) {
      throw new IllegalStateException(
          "Physics enabled (-Djfzr.p9.physics=true) requires non-empty static obstacles");
    }
  }

  public int obstacleCount() {
    return obstacles.size();
  }

  public Decision checkSegment(
      double fromX, double fromY, double fromZ, double toX, double toY, double toZ) {
    if (!isFinite(fromX, fromY, fromZ)) {
      return new Blocked(BlockReason.NON_FINITE_ENDPOINT, "non-finite start endpoint", Vec.ZERO);
    }
    Vec from = new Vec(fromX, fromY, fromZ);
    if (!isFinite(toX, toY, toZ)) {
      return new Blocked(BlockReason.NON_FINITE_ENDPOINT, "non-finite target endpoint", from);
    }
    return checkSegment(from, new Vec(toX, toY, toZ));
  }

  public Decision checkSegment(Vec from, Vec to) {
    if (from == null) {
      return new Blocked(BlockReason.NON_FINITE_ENDPOINT, "null start endpoint", Vec.ZERO);
    }
    if (to == null) {
      return new Blocked(BlockReason.NON_FINITE_ENDPOINT, "null target endpoint", from);
    }
    if (!isDeltaFinite(from, to)) {
      return new Blocked(BlockReason.NON_FINITE_ENDPOINT, "segment delta overflow", from);
    }
    Blocked obstacleBlock = checkObstacles(from, to);
    if (obstacleBlock != null) {
      return obstacleBlock;
    }
    Blocked navBlock = checkNavMesh(from, to);
    if (navBlock != null) {
      return navBlock;
    }
    Blocked explorationBlock = checkExploration(from, to);
    if (explorationBlock != null) {
      return explorationBlock;
    }
    return new Allowed(to);
  }

  private Blocked checkObstacles(Vec from, Vec to) {
    if (obstacles.isEmpty()) {
      return null;
    }
    Vec delta = to.minus(from);
    Hit hit = SweptColliderCCD.first(from, delta, hullHalfExtent, obstacles);
    if (hit == null) {
      return null;
    }
    double safeT = Math.max(0.0, hit.t() - CLAMP_EPSILON);
    Vec safeClamp = from.add(delta.scale(safeT));
    String detail = "swept CCD hit obstacle#" + hit.id() + " at t=" + hit.t();
    return new Blocked(BlockReason.SWEPT_OBSTACLE_COLLISION, detail, safeClamp);
  }

  private Blocked checkNavMesh(Vec from, Vec to) {
    if (navMesh == null) {
      return null;
    }
    Point2 start2d = new Point2(from.x(), from.z());
    Point2 end2d = new Point2(to.x(), to.z());
    if (navMesh.locate(end2d).isEmpty()) {
      Vec clamp = clampInsideNavMesh(from, to, start2d);
      return new Blocked(
          BlockReason.NAVMESH_DESTINATION_OUT_OF_BOUNDS,
          "destination outside walkable NavigationMesh",
          clamp);
    }
    if (!PathSafety.segmentInDomain(navMesh, start2d, end2d)) {
      Vec clamp = clampInsideNavMesh(from, to, start2d);
      return new Blocked(
          BlockReason.NAVMESH_SEGMENT_OUT_OF_DOMAIN,
          "segment crosses unwalkable NavigationMesh void/corner",
          clamp);
    }
    return null;
  }

  private Vec clampInsideNavMesh(Vec from, Vec to, Point2 start2d) {
    if (navMesh.locate(start2d).isEmpty()) {
      return from;
    }
    Vec delta = to.minus(from);
    double lo = 0.0;
    double hi = 1.0;
    for (int step = 0; step < NAV_CLAMP_STEPS; step++) {
      double mid = lo + (hi - lo) * 0.5;
      Vec candidate = from.add(delta.scale(mid));
      Point2 candidate2d = new Point2(candidate.x(), candidate.z());
      if (PathSafety.segmentInDomain(navMesh, start2d, candidate2d)) {
        lo = mid;
      } else {
        hi = mid;
      }
    }
    return from.add(delta.scale(lo));
  }

  private Blocked checkExploration(Vec from, Vec to) {
    if (explorationGuard == null || explorationContext == null) {
      return null;
    }
    List<Integer> route =
        explorationGuard.routeFromSpawn(
            explorationContext.stage(),
            explorationContext.sector(),
            explorationContext.map(),
            to.x(),
            to.z());
    if (route.isEmpty()) {
      return new Blocked(
          BlockReason.EXPLORATION_BOUNDARY_VIOLATION,
          "destination outside authorized StageExplorationGuard route",
          from);
    }
    return null;
  }

  private static List<Box> toBoxes(List<AABB> obstacles) {
    if (obstacles == null || obstacles.isEmpty()) {
      return List.of();
    }
    List<Box> boxes = new ArrayList<>(obstacles.size());
    for (AABB aabb : obstacles) {
      if (aabb == null) {
        throw new IllegalArgumentException("obstacle entry must be non-null");
      }
      boxes.add(aabb.toBox());
    }
    return List.copyOf(boxes);
  }

  private static boolean isFinite(double x, double y, double z) {
    return Double.isFinite(x) && Double.isFinite(y) && Double.isFinite(z);
  }

  private static boolean isDeltaFinite(Vec from, Vec to) {
    return Double.isFinite(to.x() - from.x())
        && Double.isFinite(to.y() - from.y())
        && Double.isFinite(to.z() - from.z());
  }
}

// 【模块职责】提供零分配多轴 Slab 裁剪辅助与 LegacySweptScene 多轴穿墙安全回退防线胶囊。
// 【上游入口与下游输出】L096_CombatHotpathCacheGuard、ServerPhysicsWorld 与串行接线窗口调用，异常时回退 SweptColliderCCD.first。
// 【线程模型与不变量】静态裁剪无共享可变状态；Workspace 按线程隔离，障碍列表弱引用缓存，零穿墙、零 NaN 且保留 dc6214167 溢出保护。
// 【安全修改指南（供人类与轻量 AI 阅读）】改动后运行 build.py 与 org.jfzr.loadlab.L096_SahBvhTunnelingRegressionTest 验证逐比特一致性。

package org.jfzr.redteam.guards;

import java.lang.reflect.Field;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.WeakHashMap;
import org.jfzr.physics.SweptColliderCCD;
import org.jfzr.physics.SweptColliderCCD.Box;
import org.jfzr.physics.SweptColliderCCD.Hit;
import org.jfzr.physics.Vec;
import org.jfzr.physics.geometry.Bounds3;
import org.jfzr.physics.geometry.Bounds3.Sweep;
import org.jfzr.physics.geometry.LegacySweptScene;
import org.jfzr.physics.geometry.SahBvh;
import org.jfzr.physics.geometry.Vec3;

/**
 * Zero-conflict multi-axis slab clipping guard and safe {@link LegacySweptScene} query fallback
 * for the {@code d9c60c5af} {@code SahBvh.entryMultiAxis} regression (L096).
 */
public final class L096_SahBvhMultiAxisGuard {
  public static final int MAX_THREAD_WORKSPACES = 64;

  private static final ThreadLocal<IdentityHashMap<LegacySweptScene, SahBvh.Workspace>>
      THREAD_WORKSPACES = ThreadLocal.withInitial(() -> new IdentityHashMap<>(8));

  private static final WeakHashMap<LegacySweptScene, List<Box>> SCENE_OBSTACLES =
      new WeakHashMap<>();

  private static final boolean SAH_BVH_MULTI_AXIS_HEALTHY = probeSahBvhMultiAxisHealth();

  private L096_SahBvhMultiAxisGuard() {}

  // -------------------------------------------------------------------------
  // 1. Allocation-free multi-axis slab clipping (local entry/exit only)
  // -------------------------------------------------------------------------

  /**
   * Computes multi-axis swept AABB entry time against packed 8-double BVH bounds using strictly
   * local {@code entry}/{@code exit} intervals and {@code dc6214167} 0.25 overflow scaling.
   */
  public static double entryMultiAxis(
      double[] bounds,
      int index,
      double originX,
      double originY,
      double originZ,
      double halfX,
      double halfY,
      double halfZ,
      double velocityX,
      double velocityY,
      double velocityZ,
      double limit) {
    int offset = index << 3;
    return entryMultiAxisBox(
        bounds[offset],
        bounds[offset + 1],
        bounds[offset + 2],
        bounds[offset + 3],
        bounds[offset + 4],
        bounds[offset + 5],
        originX,
        originY,
        originZ,
        halfX,
        halfY,
        halfZ,
        velocityX,
        velocityY,
        velocityZ,
        limit);
  }

  /** Convenience overload over immutable {@link Bounds3} and {@link Sweep}. */
  public static double entryMultiAxis(Bounds3 bounds, Sweep sweep, double limit) {
    Objects.requireNonNull(bounds, "bounds");
    Objects.requireNonNull(sweep, "sweep");
    return entryMultiAxisBox(
        bounds.min().x(),
        bounds.max().x(),
        bounds.min().y(),
        bounds.max().y(),
        bounds.min().z(),
        bounds.max().z(),
        sweep.origin().x(),
        sweep.origin().y(),
        sweep.origin().z(),
        sweep.halfExtent().x(),
        sweep.halfExtent().y(),
        sweep.halfExtent().z(),
        sweep.velocity().x(),
        sweep.velocity().y(),
        sweep.velocity().z(),
        limit);
  }

  /**
   * Allocation-free 3-axis slab intersection with local {@code entry}/{@code exit} convergence.
   * When {@code velocityZ == 0} and the Z interval overlaps, returns the X/Y converged entry time.
   */
  public static double entryMultiAxisBox(
      double minX,
      double maxX,
      double minY,
      double maxY,
      double minZ,
      double maxZ,
      double originX,
      double originY,
      double originZ,
      double halfX,
      double halfY,
      double halfZ,
      double velocityX,
      double velocityY,
      double velocityZ,
      double limit) {
    if (!(limit >= 0.0)) {
      return Double.POSITIVE_INFINITY;
    }
    if (stationaryMiss(minX, maxX, halfX, originX, velocityX)
        || stationaryMiss(minY, maxY, halfY, originY, velocityY)
        || stationaryMiss(minZ, maxZ, halfZ, originZ, velocityZ)) {
      return Double.POSITIVE_INFINITY;
    }
    double entry = 0.0;
    double exit = limit;
    if (velocityX != 0.0) {
      double first = axisEntry(minX, maxX, halfX, originX, velocityX);
      double last = axisExit(minX, maxX, halfX, originX, velocityX);
      entry = Math.max(entry, first);
      exit = Math.min(exit, last);
      if (entry > exit) {
        return Double.POSITIVE_INFINITY;
      }
    }
    if (velocityY != 0.0) {
      double first = axisEntry(minY, maxY, halfY, originY, velocityY);
      double last = axisExit(minY, maxY, halfY, originY, velocityY);
      entry = Math.max(entry, first);
      exit = Math.min(exit, last);
      if (entry > exit) {
        return Double.POSITIVE_INFINITY;
      }
    }
    if (velocityZ != 0.0) {
      double first = axisEntry(minZ, maxZ, halfZ, originZ, velocityZ);
      double last = axisExit(minZ, maxZ, halfZ, originZ, velocityZ);
      entry = Math.max(entry, first);
      exit = Math.min(exit, last);
      if (entry > exit) {
        return Double.POSITIVE_INFINITY;
      }
    }
    return entry;
  }

  /**
   * Overflow-safe slab division matching {@code Bounds3.slabTime} ({@code dc6214167}): rescales by
   * exact power-of-two {@code 0.25} whenever {@code diff} overflows to non-finite.
   */
  public static double slabTime(
      double diff, double bound, double signedHalf, double origin, double speed) {
    if (Double.isFinite(diff)) {
      return diff / speed;
    }
    double scaledDiff = bound * 0.25 + signedHalf * 0.25 - origin * 0.25;
    double scaledSpeed = speed * 0.25;
    if (scaledSpeed != 0.0) {
      return scaledDiff / scaledSpeed;
    }
    if (scaledDiff == 0.0) {
      return 0.0;
    }
    return (scaledDiff > 0.0) == (speed > 0.0)
        ? Double.POSITIVE_INFINITY
        : Double.NEGATIVE_INFINITY;
  }

  private static boolean stationaryMiss(
      double min, double max, double half, double origin, double velocity) {
    if (velocity != 0.0) {
      return false;
    }
    double low = min - half - origin;
    double high = max + half - origin;
    if (!Double.isFinite(low) || !Double.isFinite(high)) {
      low = min * 0.25 - half * 0.25 - origin * 0.25;
      high = max * 0.25 + half * 0.25 - origin * 0.25;
    }
    return low > 0.0 || high < 0.0;
  }

  private static double axisEntry(
      double minBound, double maxBound, double half, double origin, double speed) {
    if (speed > 0.0) {
      double low = minBound - half - origin;
      return slabTime(low, minBound, -half, origin, speed);
    }
    double high = maxBound + half - origin;
    return slabTime(high, maxBound, half, origin, speed);
  }

  private static double axisExit(
      double minBound, double maxBound, double half, double origin, double speed) {
    if (speed > 0.0) {
      double high = maxBound + half - origin;
      return slabTime(high, maxBound, half, origin, speed);
    }
    double low = minBound - half - origin;
    return slabTime(low, minBound, -half, origin, speed);
  }

  // -------------------------------------------------------------------------
  // 2. Runtime SahBvh multi-axis health probe & safe LegacySweptScene wrapper
  // -------------------------------------------------------------------------

  /** Returns {@code true} iff exactly one axis of {@code delta} has non-zero velocity. */
  public static boolean isSingleAxis(Vec delta) {
    Objects.requireNonNull(delta, "delta");
    int movingAxes = 0;
    if (delta.x() != 0.0) {
      movingAxes++;
    }
    if (delta.y() != 0.0) {
      movingAxes++;
    }
    if (delta.z() != 0.0) {
      movingAxes++;
    }
    return movingAxes == 1;
  }

  /** Cached result of probing {@link SahBvh} multi-axis correctness at class load time. */
  public static boolean isSahBvhMultiAxisHealthy() {
    return SAH_BVH_MULTI_AXIS_HEALTHY;
  }

  /**
   * Actively probes {@link SahBvh} with a 1-box diagonal XZ sweep, a workspace-reused {@code
   * velocityZ == 0} XY sweep, and a zero-velocity overlap sweep to detect {@code d9c60c5af}.
   */
  public static boolean probeSahBvhMultiAxisHealth() {
    Bounds3 box = new Bounds3(new Vec3(3.0, 0.0, 3.0), new Vec3(4.0, 3.0, 4.0));
    SahBvh bvh = new SahBvh(List.of(box));
    SahBvh.Workspace workspace = bvh.workspace();

    Sweep diagXz = new Sweep(new Vec3(0.0, 1.0, 0.0), new Vec3(4.5, 0.0, 4.5), new Vec3(0.3, 0.3, 0.3), 1.0);
    SahBvh.Hit xzHit = bvh.nearest(diagXz, workspace);
    double expectedXz = entryMultiAxis(box, diagXz, 1.0);
    if (!xzHit.found() || Double.doubleToLongBits(xzHit.time()) != Double.doubleToLongBits(expectedXz)) {
      return false;
    }

    Sweep xyZeroZ = new Sweep(new Vec3(0.0, 0.5, 3.5), new Vec3(4.5, 0.5, 0.0), new Vec3(0.3, 0.3, 0.3), 1.0);
    SahBvh.Hit xyHit = bvh.nearest(xyZeroZ, workspace);
    double expectedXy = entryMultiAxis(box, xyZeroZ, 1.0);
    if (!xyHit.found() || Double.doubleToLongBits(xyHit.time()) != Double.doubleToLongBits(expectedXy)) {
      return false;
    }

    Sweep zeroOverlap = new Sweep(new Vec3(3.5, 1.0, 3.5), new Vec3(0.0, 0.0, 0.0), new Vec3(0.3, 0.3, 0.3), 1.0);
    SahBvh.Hit zeroHit = bvh.nearest(zeroOverlap, workspace);
    return zeroHit.found() && Double.doubleToLongBits(zeroHit.time()) == Double.doubleToLongBits(0.0);
  }

  /**
   * Safe CCD query against {@code scene} with an explicit obstacle list (zero reflection). Uses
   * thread-local {@link SahBvh.Workspace} for single-axis sweeps or healthy {@link SahBvh}; falls
   * back to exact scalar {@link SweptColliderCCD#first} when multi-axis anomaly is detected.
   */
  public static Hit firstHit(
      LegacySweptScene scene, List<Box> obstacles, Vec origin, Vec delta, Vec half) {
    Objects.requireNonNull(obstacles, "obstacles");
    validateInputs(origin, delta, half);
    if (scene != null && (SAH_BVH_MULTI_AXIS_HEALTHY || isSingleAxis(delta))) {
      return scene.first(origin, delta, half, workspaceFor(scene));
    }
    return SweptColliderCCD.first(origin, delta, half, obstacles);
  }

  /**
   * Drop-in safe replacement matching {@link L096_CombatHotpathCacheGuard#firstHit} signature.
   * Falls back to exact scalar {@link SweptColliderCCD#first} when {@link SahBvh} multi-axis
   * anomaly is detected.
   */
  public static Hit firstHit(LegacySweptScene scene, Vec origin, Vec delta, Vec half) {
    Objects.requireNonNull(scene, "scene");
    validateInputs(origin, delta, half);
    if (SAH_BVH_MULTI_AXIS_HEALTHY || isSingleAxis(delta)) {
      return scene.first(origin, delta, half, workspaceFor(scene));
    }
    return SweptColliderCCD.first(origin, delta, half, obstaclesFor(scene));
  }

  /** Returns a thread-local reusable {@link SahBvh.Workspace} bound to {@code scene}. */
  public static SahBvh.Workspace workspaceFor(LegacySweptScene scene) {
    Objects.requireNonNull(scene, "scene");
    IdentityHashMap<LegacySweptScene, SahBvh.Workspace> map = THREAD_WORKSPACES.get();
    SahBvh.Workspace workspace = map.get(scene);
    if (workspace != null) {
      return workspace;
    }
    if (map.size() >= MAX_THREAD_WORKSPACES) {
      map.clear();
    }
    workspace = scene.workspace();
    map.put(scene, workspace);
    return workspace;
  }

  /** Clears thread-local {@link SahBvh.Workspace} instances for the current thread. */
  public static void clearThreadWorkspaces() {
    THREAD_WORKSPACES.remove();
  }

  private static void validateInputs(Vec origin, Vec delta, Vec half) {
    Objects.requireNonNull(origin, "origin");
    Objects.requireNonNull(delta, "delta");
    Objects.requireNonNull(half, "half");
    if (half.x() < 0.0 || half.y() < 0.0 || half.z() < 0.0) {
      throw new IllegalArgumentException("extent");
    }
  }

  private static List<Box> obstaclesFor(LegacySweptScene scene) {
    synchronized (SCENE_OBSTACLES) {
      List<Box> cached = SCENE_OBSTACLES.get(scene);
      if (cached != null) {
        return cached;
      }
      List<Box> extracted = extractObstacles(scene);
      SCENE_OBSTACLES.put(scene, extracted);
      return extracted;
    }
  }

  @SuppressWarnings("unchecked")
  private static List<Box> extractObstacles(LegacySweptScene scene) {
    try {
      Field field = LegacySweptScene.class.getDeclaredField("singletons");
      field.setAccessible(true);
      List<List<Box>> singletons = (List<List<Box>>) field.get(scene);
      Box[] boxes = new Box[singletons.size()];
      for (int i = 0; i < singletons.size(); i++) {
        boxes[i] = singletons.get(i).get(0);
      }
      return List.of(boxes);
    } catch (ReflectiveOperationException ex) {
      throw new IllegalStateException("Failed to extract obstacle list from LegacySweptScene", ex);
    }
  }
}

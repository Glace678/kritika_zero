// 【模块职责】封装非空物理障碍物与导航网格装配守卫、旧城镇外框回退及冲量/击飞极值防溢出保护。
// 【上游入口与下游输出】供物理世界构建与移动主链接入；联合 ServerPhysicsWorld、SweptColliderCCD、NavigationMesh、PathSafety 与 KnockbackLaunchSolver 输出安全判决。
// 【线程模型与不变量】ValidatedWorld 与全部记录体不可变且无共享可变状态；开启物理校验时绝不静默放行空障碍物装配。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改碰撞容差、外框回退或初速上界后必跑 L057_PhysicsObstacleCollisionTest 与 PhysicsAuthorityRegressionTest。

package org.jfzr.redteam.guards;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.jfzr.physics.KnockbackLaunchSolver;
import org.jfzr.physics.KnockbackLaunchSolver.Motion;
import org.jfzr.physics.ServerPhysicsWorld;
import org.jfzr.physics.SweptColliderCCD;
import org.jfzr.physics.SweptColliderCCD.Box;
import org.jfzr.physics.SweptColliderCCD.Hit;
import org.jfzr.physics.Vec;
import org.jfzr.physics.navigation.NavigationMesh;
import org.jfzr.physics.navigation.PathSafety;
import org.jfzr.physics.navigation.Point2;

/**
 * Assembly and numerical safety guard capsule for L057 physics obstacle validation.
 */
public final class L057_PhysicsObstacleAssemblyGuard {
  public static final Vec DEFAULT_HULL = new Vec(0.2, 0.35, 0.2);
  public static final WorldBounds DEFAULT_WORLD_BOUNDS =
      new WorldBounds(
          new Vec(-100_000.0, -10_000.0, -100_000.0),
          new Vec(100_000.0, 10_000.0, 100_000.0));
  public static final double MAX_SAFE_RISE_UP_SPEED = KnockbackLaunchSolver.MAX_LAUNCH_SPEED;
  private static final double SKIN_EPS = 1e-4;
  private static final double CLAMP_EPSILON = 1e-6;
  private static final int NAV_CLAMP_STEPS = 16;

  private L057_PhysicsObstacleAssemblyGuard() {}

  public record WorldBounds(Vec min, Vec max) {
    public WorldBounds {
      Objects.requireNonNull(min, "min");
      Objects.requireNonNull(max, "max");
      if (min.x() > max.x() || min.y() > max.y() || min.z() > max.z()) {
        throw new IllegalArgumentException("inverted world bounds");
      }
    }

    public boolean contains(Vec point) {
      if (point == null) {
        return false;
      }
      return point.x() >= min.x()
          && point.x() <= max.x()
          && point.y() >= min.y()
          && point.y() <= max.y()
          && point.z() >= min.z()
          && point.z() <= max.z();
    }

    public Vec clamp(Vec point) {
      double cx = Math.max(min.x(), Math.min(max.x(), point.x()));
      double cy = Math.max(min.y(), Math.min(max.y(), point.y()));
      double cz = Math.max(min.z(), Math.min(max.z(), point.z()));
      return new Vec(cx, cy, cz);
    }
  }

  public enum AssemblyStatus {
    ACTIVE_FULL,
    ACTIVE_OBSTACLES_ONLY,
    FALLBACK_WORLD_AABB_ONLY,
    UNCONFIGURED_EMPTY_OBSTACLES,
    DISABLED
  }

  public enum BlockReason {
    NON_FINITE_ENDPOINT,
    WORLD_BOUNDS_EXCEEDED,
    UNCONFIGURED_EMPTY_OBSTACLES,
    OBSTACLE_COLLISION,
    NAVMESH_OUT_OF_BOUNDS,
    NAVMESH_SEGMENT_OUT_OF_DOMAIN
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
    @Override
    public boolean allowed() {
      return false;
    }
  }

  public record RiseStep(
      double dy, double up, double hold, double move, boolean apex, boolean recovery) {}

  public record ValidatedWorld(
      String stageId,
      AssemblyStatus status,
      boolean physicsEnabled,
      ServerPhysicsWorld physicsWorld,
      List<Box> obstacles,
      NavigationMesh navMesh,
      WorldBounds worldBounds,
      Vec hullHalfExtent,
      List<String> warnings) {
    public ValidatedWorld {
      obstacles = List.copyOf(obstacles);
      warnings = List.copyOf(warnings);
    }

    public boolean isConfigured() {
      return status != AssemblyStatus.UNCONFIGURED_EMPTY_OBSTACLES;
    }

    public ValidatedWorld requireConfigured() {
      if (!isConfigured()) {
        String detail = warnings.isEmpty() ? "empty obstacles" : warnings.getFirst();
        throw new IllegalStateException("L057 physics world unconfigured: " + detail);
      }
      return this;
    }

    public int obstacleCount() {
      return obstacles.size();
    }

    public Decision checkSegment(
        double fromX, double fromY, double fromZ, double toX, double toY, double toZ) {
      if (!isFinite(fromX, fromY, fromZ)) {
        return new Blocked(BlockReason.NON_FINITE_ENDPOINT, "non-finite start", Vec.ZERO);
      }
      Vec from = new Vec(fromX, fromY, fromZ);
      if (!isFinite(toX, toY, toZ)) {
        return new Blocked(BlockReason.NON_FINITE_ENDPOINT, "non-finite target", from);
      }
      return checkSegment(from, new Vec(toX, toY, toZ));
    }

    public Decision checkSegment(Vec from, Vec to) {
      if (from == null) {
        return new Blocked(BlockReason.NON_FINITE_ENDPOINT, "null start", Vec.ZERO);
      }
      if (to == null) {
        return new Blocked(BlockReason.NON_FINITE_ENDPOINT, "null target", from);
      }
      if (!worldBounds.contains(from) || !worldBounds.contains(to)) {
        Vec safe = worldBounds.contains(from) ? from : worldBounds.clamp(from);
        return new Blocked(BlockReason.WORLD_BOUNDS_EXCEEDED, "outside world AABB", safe);
      }
      if (!isDeltaFinite(from, to)) {
        return new Blocked(BlockReason.NON_FINITE_ENDPOINT, "segment delta overflow", from);
      }
      if (status == AssemblyStatus.UNCONFIGURED_EMPTY_OBSTACLES) {
        return new Blocked(
            BlockReason.UNCONFIGURED_EMPTY_OBSTACLES,
            "physics enabled without static obstacles for stage " + stageId,
            from);
      }
      if (status == AssemblyStatus.DISABLED || status == AssemblyStatus.FALLBACK_WORLD_AABB_ONLY) {
        return new Allowed(to);
      }
      Blocked obstacleBlock = checkObstacles(from, to);
      if (obstacleBlock != null) {
        return obstacleBlock;
      }
      Blocked navBlock = checkNavMesh(from, to);
      if (navBlock != null) {
        return navBlock;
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
      double segLen = delta.length();
      double backoff = segLen > 0.0 ? Math.min(hit.t(), SKIN_EPS / segLen) : hit.t();
      double safeT = Math.max(0.0, Math.min(hit.t() - CLAMP_EPSILON, hit.t() - backoff));
      Vec safeClamp = from.add(delta.scale(safeT));
      return new Blocked(
          BlockReason.OBSTACLE_COLLISION,
          "swept CCD hit box#" + hit.id() + " at t=" + hit.t(),
          safeClamp);
    }

    private Blocked checkNavMesh(Vec from, Vec to) {
      if (navMesh == null) {
        return null;
      }
      Point2 start2d = new Point2(from.x(), from.z());
      Point2 end2d = new Point2(to.x(), to.z());
      if (navMesh.locate(end2d).isEmpty()) {
        Vec safeClamp = clampInsideNavMesh(from, to, start2d);
        return new Blocked(
            BlockReason.NAVMESH_OUT_OF_BOUNDS, "destination outside navMesh", safeClamp);
      }
      if (!PathSafety.segmentInDomain(navMesh, start2d, end2d)) {
        Vec safeClamp = clampInsideNavMesh(from, to, start2d);
        return new Blocked(
            BlockReason.NAVMESH_SEGMENT_OUT_OF_DOMAIN, "segment crosses navMesh void", safeClamp);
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
        if (PathSafety.segmentInDomain(navMesh, start2d, new Point2(candidate.x(), candidate.z()))) {
          lo = mid;
        } else {
          hi = mid;
        }
      }
      return from.add(delta.scale(lo));
    }
  }

  public static ValidatedWorld buildValidatedWorld(
      String stageId, List<Box> obstacles, NavigationMesh navMesh) {
    return buildValidatedWorld(
        stageId, true, obstacles, navMesh, DEFAULT_WORLD_BOUNDS, DEFAULT_HULL, false);
  }

  public static ValidatedWorld buildStrictValidatedWorld(
      String stageId, List<Box> obstacles, NavigationMesh navMesh) {
    return buildValidatedWorld(stageId, obstacles, navMesh).requireConfigured();
  }

  public static ValidatedWorld buildLegacyCompatibleWorld(
      String stageId, List<Box> obstacles, NavigationMesh navMesh, WorldBounds worldBounds) {
    WorldBounds bounds = worldBounds == null ? DEFAULT_WORLD_BOUNDS : worldBounds;
    return buildValidatedWorld(stageId, true, obstacles, navMesh, bounds, DEFAULT_HULL, true);
  }

  public static ValidatedWorld buildValidatedWorld(
      String stageId,
      boolean physicsEnabled,
      List<Box> obstacles,
      NavigationMesh navMesh,
      WorldBounds worldBounds,
      Vec hullHalfExtent,
      boolean allowLegacyTownFallback) {
    if (stageId == null || stageId.isBlank()) {
      throw new IllegalArgumentException("stageId must be non-blank");
    }
    WorldBounds bounds = worldBounds == null ? DEFAULT_WORLD_BOUNDS : worldBounds;
    Vec hull = hullHalfExtent == null ? DEFAULT_HULL : hullHalfExtent;
    validateHull(hull);
    List<Box> safeObstacles = copyObstacles(obstacles);
    List<String> warnings = new ArrayList<>();
    double maxCoord = maxWorldExtent(bounds);

    if (!physicsEnabled) {
      ServerPhysicsWorld disabledWorld =
          new ServerPhysicsWorld(false, List.of(), List.of(), false, ignored -> {}, maxCoord);
      return new ValidatedWorld(
          stageId, AssemblyStatus.DISABLED, false, disabledWorld,
          List.of(), navMesh, bounds, hull, warnings);
    }

    if (safeObstacles.isEmpty()) {
      return assembleEmptyObstacleWorld(
          stageId, navMesh, bounds, hull, maxCoord, allowLegacyTownFallback, warnings);
    }

    AssemblyStatus status =
        navMesh == null ? AssemblyStatus.ACTIVE_OBSTACLES_ONLY : AssemblyStatus.ACTIVE_FULL;
    if (navMesh == null) {
      warnings.add("stage " + stageId + " has no NavigationMesh; using static obstacles + world AABB");
    }
    ServerPhysicsWorld activeWorld =
        new ServerPhysicsWorld(true, safeObstacles, List.of(), false, ignored -> {}, maxCoord);
    return new ValidatedWorld(
        stageId, status, true, activeWorld, safeObstacles, navMesh, bounds, hull, warnings);
  }

  private static ValidatedWorld assembleEmptyObstacleWorld(
      String stageId,
      NavigationMesh navMesh,
      WorldBounds bounds,
      Vec hull,
      double maxCoord,
      boolean allowLegacyTownFallback,
      List<String> warnings) {
    ServerPhysicsWorld fallbackWorld =
        new ServerPhysicsWorld(false, List.of(), List.of(), false, ignored -> {}, maxCoord);
    if (allowLegacyTownFallback && navMesh == null) {
      warnings.add(
          "legacy town stage " + stageId + " lacks obstacles/navMesh; fallback to world AABB only");
      return new ValidatedWorld(
          stageId, AssemblyStatus.FALLBACK_WORLD_AABB_ONLY, true, fallbackWorld,
          List.of(), null, bounds, hull, warnings);
    }
    warnings.add(
        "stage " + stageId + " enabled physics with empty obstacle list; refusing silent bypass");
    return new ValidatedWorld(
        stageId, AssemblyStatus.UNCONFIGURED_EMPTY_OBSTACLES, true, fallbackWorld,
        List.of(), navMesh, bounds, hull, warnings);
  }

  /**
   * Overflow-safe impulse clamping: scales by maxAbs before computing Euclidean norm so that
   * vectors near Double.MAX_VALUE never exceed maxSpeed due to Vec.length() saturating.
   */
  public static Vec safeClampImpulse(Vec impulse) {
    return safeClampImpulse(impulse, ServerPhysicsWorld.MAX_IMPULSE_SPEED);
  }

  public static Vec safeClampImpulse(Vec impulse, double maxSpeed) {
    if (impulse == null) {
      throw new IllegalArgumentException("null impulse vector");
    }
    if (!Double.isFinite(maxSpeed) || maxSpeed < 0.0) {
      throw new IllegalArgumentException("invalid maxSpeed");
    }
    if (maxSpeed == 0.0) {
      return Vec.ZERO;
    }
    double maxAbs =
        Math.max(Math.abs(impulse.x()), Math.max(Math.abs(impulse.y()), Math.abs(impulse.z())));
    if (maxAbs == 0.0) {
      return Vec.ZERO;
    }
    double sx = impulse.x() / maxAbs;
    double sy = impulse.y() / maxAbs;
    double sz = impulse.z() / maxAbs;
    double unitLen = Math.sqrt(sx * sx + sy * sy + sz * sz);
    if (unitLen <= maxSpeed / maxAbs) {
      return impulse;
    }
    double scale = maxSpeed / unitLen;
    double rx = sx * scale;
    double ry = sy * scale;
    double rz = sz * scale;
    if (Math.hypot(Math.hypot(rx, ry), rz) > maxSpeed) {
      double tightened = Math.nextDown(scale);
      rx = sx * tightened;
      ry = sy * tightened;
      rz = sz * tightened;
    }
    return new Vec(rx, ry, rz);
  }

  /**
   * Overflow-safe rise advancement protecting against up > sqrt(Double.MAX_VALUE) (~1.34e154)
   * overflowing up * up in KnockbackLaunchSolver.advanceRise.
   */
  public static RiseStep safeAdvanceRise(
      double startY, double up, double hold, double dt, int juggleCount) {
    validateRiseInputs(startY, up, hold, dt, juggleCount);
    if (startY >= KnockbackLaunchSolver.MAX_AIR_HEIGHT) {
      return new RiseStep(0.0, 0.0, 0.0, dt, true, true);
    }
    if (up <= 0.0) {
      return new RiseStep(0.0, up, hold, dt, true, false);
    }
    double safeUp = Math.min(up, MAX_SAFE_RISE_UP_SPEED);
    double g = KnockbackLaunchSolver.BASE_RISE_GRAVITY;
    double rise = Math.min(dt, safeUp / g);
    double riseDy = safeUp * rise - 0.5 * g * rise * rise;
    if (startY + riseDy >= KnockbackLaunchSolver.MAX_AIR_HEIGHT) {
      double remainingHeight = Math.max(0.0, KnockbackLaunchSolver.MAX_AIR_HEIGHT - startY);
      double disc = Math.max(0.0, safeUp * safeUp - 2.0 * g * remainingHeight);
      double tCap = Math.max(0.0, Math.min(rise, (safeUp - Math.sqrt(disc)) / g));
      return new RiseStep(remainingHeight, 0.0, 0.0, Math.max(0.0, dt - tCap), true, true);
    }
    double nextUp = safeUp - rise * g;
    double remainingMove = Math.max(0.0, dt - rise);
    if (nextUp <= 1e-8) {
      return new RiseStep(riseDy, 0.0, apexHoldFor(juggleCount), remainingMove, true, false);
    }
    return new RiseStep(riseDy, nextUp, hold, remainingMove, false, false);
  }

  public static Motion safeTick(Motion motion, double dt) {
    Objects.requireNonNull(motion, "motion");
    if (!(dt > 0.0 && dt <= 0.1)) {
      throw new IllegalArgumentException("physics step");
    }
    Vec safeVel = safeClampImpulse(motion.velocity(), MAX_SAFE_RISE_UP_SPEED);
    int juggleCount = motion.juggleCount();
    boolean recovery =
        motion.recoveryProtected()
            || juggleCount >= KnockbackLaunchSolver.MAX_JUGGLE_COUNT
            || motion.position().y() >= KnockbackLaunchSolver.MAX_AIR_HEIGHT;
    boolean apex = recovery || motion.apexReached();
    double hold = recovery ? 0.0 : motion.hold();
    double up = recovery ? Math.min(safeVel.y(), 0.0) : safeVel.y();

    RiseStep step =
        (!apex && up > 0.0)
            ? safeAdvanceRise(motion.position().y(), up, hold, dt, juggleCount)
            : new RiseStep(0.0, up, hold, dt, apex, recovery);

    double still = Math.min(step.hold(), step.move());
    double nextHold = step.hold() - still;
    double fallTime = step.move() - still;
    double fallGravity =
        KnockbackLaunchSolver.BASE_FALL_GRAVITY
            * (1.0 + KnockbackLaunchSolver.FALL_GRAVITY_JUGGLE_STEP * juggleCount);
    double dy = step.dy() + step.up() * fallTime - 0.5 * fallGravity * fallTime * fallTime;
    double nextUp = step.up() - fallGravity * fallTime;

    double attenuation = Math.exp(-4.5 * dt);
    Vec dp =
        new Vec(
            safeVel.x() * (1.0 - attenuation) / 4.5, dy, safeVel.z() * (1.0 - attenuation) / 4.5);
    Vec nextVelocity = new Vec(safeVel.x() * attenuation, nextUp, safeVel.z() * attenuation);
    return new Motion(
        motion.position().add(dp), nextVelocity, nextHold, step.apex(), juggleCount, step.recovery());
  }

  private static void validateRiseInputs(
      double startY, double up, double hold, double dt, int juggleCount) {
    if (!(dt > 0.0 && dt <= 0.1)) {
      throw new IllegalArgumentException("physics step");
    }
    if (!Double.isFinite(startY) || !Double.isFinite(up)) {
      throw new IllegalArgumentException("non-finite rise input");
    }
    if (!Double.isFinite(hold) || hold < 0.0 || hold > 1.0) {
      throw new IllegalArgumentException("hold");
    }
    if (juggleCount < 0) {
      throw new IllegalArgumentException("juggleCount");
    }
  }

  private static double apexHoldFor(int juggleCount) {
    if (juggleCount >= KnockbackLaunchSolver.MAX_JUGGLE_COUNT) {
      return 0.0;
    }
    return KnockbackLaunchSolver.BASE_APEX_HOLD
        * (1.0 - (double) juggleCount / KnockbackLaunchSolver.MAX_JUGGLE_COUNT);
  }

  private static void validateHull(Vec hull) {
    if (hull.x() < 0.0 || hull.y() < 0.0 || hull.z() < 0.0) {
      throw new IllegalArgumentException("hullHalfExtent must be non-negative");
    }
  }

  private static List<Box> copyObstacles(List<Box> obstacles) {
    if (obstacles == null || obstacles.isEmpty()) {
      return List.of();
    }
    List<Box> copy = new ArrayList<>(obstacles.size());
    for (Box box : obstacles) {
      if (box == null) {
        throw new IllegalArgumentException("obstacle entry must be non-null");
      }
      copy.add(box);
    }
    return List.copyOf(copy);
  }

  private static double maxWorldExtent(WorldBounds bounds) {
    double maxX = Math.max(Math.abs(bounds.min().x()), Math.abs(bounds.max().x()));
    double maxY = Math.max(Math.abs(bounds.min().y()), Math.abs(bounds.max().y()));
    double maxZ = Math.max(Math.abs(bounds.min().z()), Math.abs(bounds.max().z()));
    return Math.max(1.0, Math.max(maxX, Math.max(maxY, maxZ)));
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

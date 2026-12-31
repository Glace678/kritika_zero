// 【模块职责】验证 L057 非空障碍物与导航网格装配守卫的穿墙拦截、导航网拒收、走廊斜坡零误杀与极值防溢出。
// 【上游入口与下游输出】独立 main 实弹靶场驱动 L057_PhysicsObstacleAssemblyGuard、ServerPhysicsWorld 与 KnockbackLaunchSolver 并断言全量通过。
// 【线程模型与不变量】单线程确定性伪随机种子执行；不修改仓库配置，测试结束恢复全部系统属性。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整障碍物装配、回退策略或数值钳制后必须全量重跑本测试。

package org.jfzr.redteam.fuzz;

import java.util.List;
import java.util.Random;
import org.jfzr.physics.KnockbackLaunchSolver;
import org.jfzr.physics.KnockbackLaunchSolver.Motion;
import org.jfzr.physics.ServerPhysicsWorld;
import org.jfzr.physics.SweptColliderCCD.Box;
import org.jfzr.physics.Vec;
import org.jfzr.physics.navigation.ConstrainedDelaunay;
import org.jfzr.physics.navigation.NavigationMesh;
import org.jfzr.physics.navigation.Point2;
import org.jfzr.redteam.guards.L057_PhysicsObstacleAssemblyGuard;
import org.jfzr.redteam.guards.L057_PhysicsObstacleAssemblyGuard.Allowed;
import org.jfzr.redteam.guards.L057_PhysicsObstacleAssemblyGuard.AssemblyStatus;
import org.jfzr.redteam.guards.L057_PhysicsObstacleAssemblyGuard.BlockReason;
import org.jfzr.redteam.guards.L057_PhysicsObstacleAssemblyGuard.Blocked;
import org.jfzr.redteam.guards.L057_PhysicsObstacleAssemblyGuard.Decision;
import org.jfzr.redteam.guards.L057_PhysicsObstacleAssemblyGuard.RiseStep;
import org.jfzr.redteam.guards.L057_PhysicsObstacleAssemblyGuard.ValidatedWorld;
import org.jfzr.redteam.guards.L057_PhysicsObstacleAssemblyGuard.WorldBounds;

public final class L057_PhysicsObstacleCollisionTest {
  private static int assertions;

  private L057_PhysicsObstacleCollisionTest() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("FAIL: " + label);
    }
  }

  private static Vec v(double x, double y, double z) {
    return new Vec(x, y, z);
  }

  private static List<Point2> rect(double minX, double minZ, double maxX, double maxZ) {
    return List.of(
        new Point2(minX, minZ),
        new Point2(maxX, minZ),
        new Point2(maxX, maxZ),
        new Point2(minX, maxZ));
  }

  private static NavigationMesh buildArenaNavMesh() {
    List<Point2> outer = rect(0.0, 0.0, 30.0, 30.0);
    List<Point2> pillarHole = rect(13.0, 13.0, 17.0, 17.0);
    return ConstrainedDelaunay.build(outer, List.of(pillarHole), List.of());
  }

  private static List<Box> buildCorridorWalls() {
    Box leftWall = new Box(1, v(0.0, 0.0, 9.5), v(11.0, 6.0, 10.5));
    Box rightWall = new Box(2, v(19.0, 0.0, 9.5), v(30.0, 6.0, 10.5));
    Box thinPartition = new Box(3, v(24.0, 0.0, 0.0), v(24.0, 6.0, 8.0));
    return List.of(leftWall, rightWall, thinPartition);
  }

  /** T08: Reproduce ServerPhysicsWorld.configured() empty-solids bypass and verify guard. */
  private static void testT08EmptyObstacleAssemblyGuard() {
    String prev = System.getProperty("jfzr.p9.physics");
    try {
      System.setProperty("jfzr.p9.physics", "true");
      ServerPhysicsWorld baseline = ServerPhysicsWorld.configured();
      check(baseline.enabled(), "T08 baseline configured() enabled under -Djfzr.p9.physics=true");
      check(
          !baseline.blocked(v(4.0, 1.0, 8.0), v(4.0, 1.0, 12.0)),
          "T08 baseline configured() fails to block wall because solids is List.of()");
    } finally {
      if (prev == null) {
        System.clearProperty("jfzr.p9.physics");
      } else {
        System.setProperty("jfzr.p9.physics", prev);
      }
    }

    NavigationMesh navMesh = buildArenaNavMesh();
    ValidatedWorld unconfigured =
        L057_PhysicsObstacleAssemblyGuard.buildValidatedWorld("stage_t08", List.of(), navMesh);
    check(!unconfigured.isConfigured(), "empty obstacles must mark world unconfigured");
    check(
        unconfigured.status() == AssemblyStatus.UNCONFIGURED_EMPTY_OBSTACLES,
        "status must be UNCONFIGURED_EMPTY_OBSTACLES");
    check(!unconfigured.warnings().isEmpty(), "unconfigured world must emit explicit warning");
    Decision failClosed = unconfigured.checkSegment(v(4.0, 1.0, 8.0), v(4.0, 1.0, 12.0));
    check(
        failClosed instanceof Blocked b
            && b.reason() == BlockReason.UNCONFIGURED_EMPTY_OBSTACLES,
        "unconfigured world must fail closed instead of silently allowing wall clip");

    boolean threw = false;
    try {
      L057_PhysicsObstacleAssemblyGuard.buildStrictValidatedWorld("stage_t08", List.of(), navMesh);
    } catch (IllegalStateException expected) {
      threw = true;
    }
    check(threw, "buildStrictValidatedWorld must throw IllegalStateException on empty obstacles");

    ValidatedWorld active =
        L057_PhysicsObstacleAssemblyGuard.buildStrictValidatedWorld(
            "stage_t08", buildCorridorWalls(), navMesh);
    check(active.isConfigured(), "non-empty obstacles world must be configured");
    check(active.status() == AssemblyStatus.ACTIVE_FULL, "status must be ACTIVE_FULL");
    check(active.physicsWorld().enabled(), "underlying ServerPhysicsWorld must be enabled");
    check(
        active.physicsWorld().blocked(v(4.0, 1.0, 8.0), v(4.0, 1.0, 12.0)),
        "assembled ServerPhysicsWorld must block wall penetration");
  }

  /** 100% interception of straight, thin-wall, diagonal, and fuzzed wall-clipping vectors. */
  private static void testWallClippingInterception() {
    ValidatedWorld world =
        L057_PhysicsObstacleAssemblyGuard.buildStrictValidatedWorld(
            "stage_wall", buildCorridorWalls(), buildArenaNavMesh());

    Decision straight = world.checkSegment(v(5.0, 1.0, 8.0), v(5.0, 1.0, 12.0));
    check(
        straight instanceof Blocked b
            && b.reason() == BlockReason.OBSTACLE_COLLISION
            && b.safeClampPoint().z() <= 9.31,
        "straight wall clip blocked before wall face");

    Decision thin = world.checkSegment(v(22.0, 1.0, 4.0), v(26.0, 1.0, 4.0));
    check(
        thin instanceof Blocked b
            && b.reason() == BlockReason.OBSTACLE_COLLISION
            && b.safeClampPoint().x() <= 23.81,
        "zero-thickness partition clip blocked");

    Decision corner = world.checkSegment(v(10.5, 1.0, 8.8), v(11.6, 1.0, 10.2));
    check(
        corner instanceof Blocked b && b.reason() == BlockReason.OBSTACLE_COLLISION,
        "diagonal corner clip blocked");

    Random rng = new Random(2026057L);
    int blockedCount = 0;
    int totalRays = 200;
    for (int i = 0; i < totalRays; i++) {
      double x = 0.5 + rng.nextDouble() * 10.0;
      double y = 0.5 + rng.nextDouble() * 4.0;
      double zStart = 5.0 + rng.nextDouble() * 3.5;
      double zEnd = 11.5 + rng.nextDouble() * 5.0;
      Decision d = world.checkSegment(v(x, y, zStart), v(x, y, zEnd));
      if (d instanceof Blocked b
          && b.reason() == BlockReason.OBSTACLE_COLLISION
          && b.safeClampPoint().z() < 9.5) {
        blockedCount++;
      }
    }
    check(blockedCount == totalRays, "200/200 fuzzed wall-clipping rays must be blocked");
  }

  /** 100% rejection of coordinates outside NavigationMesh and segments crossing holes. */
  private static void testNavMeshOutOfBoundsAndHoleRejection() {
    NavigationMesh navMesh = buildArenaNavMesh();
    ValidatedWorld world =
        L057_PhysicsObstacleAssemblyGuard.buildStrictValidatedWorld(
            "stage_nav", buildCorridorWalls(), navMesh);

    Decision outsideOuter = world.checkSegment(v(2.0, 1.0, 2.0), v(-2.0, 1.0, 2.0));
    check(
        outsideOuter instanceof Blocked b
            && b.reason() == BlockReason.NAVMESH_OUT_OF_BOUNDS
            && !navMesh.locate(new Point2(b.safeClampPoint().x(), b.safeClampPoint().z())).isEmpty(),
        "coordinate outside outer navMesh rejected with walkable clamp point");

    Decision insideHole = world.checkSegment(v(12.0, 1.0, 15.0), v(15.0, 1.0, 15.0));
    check(
        insideHole instanceof Blocked b && b.reason() == BlockReason.NAVMESH_OUT_OF_BOUNDS,
        "coordinate inside pillar hole rejected");

    Decision acrossHole = world.checkSegment(v(12.0, 1.0, 15.0), v(18.0, 1.0, 15.0));
    check(
        acrossHole instanceof Blocked b
            && b.reason() == BlockReason.NAVMESH_SEGMENT_OUT_OF_DOMAIN
            && !navMesh.locate(new Point2(b.safeClampPoint().x(), b.safeClampPoint().z())).isEmpty(),
        "segment crossing pillar hole rejected by PathSafety");
  }

  /** Zero false positives on legal corridor movement, doorway traversal, and slopes/ramps. */
  private static void testLegalCorridorAndSlopeZeroFalsePositives() {
    ValidatedWorld world =
        L057_PhysicsObstacleAssemblyGuard.buildStrictValidatedWorld(
            "stage_corridor", buildCorridorWalls(), buildArenaNavMesh());

    Vec[] corridorWaypoints = {
      v(15.0, 0.0, 4.0),
      v(15.0, 0.5, 8.0),
      v(15.0, 1.2, 11.5),
      v(11.5, 2.0, 12.0),
      v(11.5, 2.8, 18.5),
      v(18.5, 3.5, 18.5),
      v(22.0, 1.0, 22.0)
    };
    for (int i = 0; i < corridorWaypoints.length - 1; i++) {
      Decision d = world.checkSegment(corridorWaypoints[i], corridorWaypoints[i + 1]);
      check(d instanceof Allowed, "legal corridor/ramp segment #" + i + " must pass");
    }

    // Continuous ramp ascent and descent along corridor x=15, z in [2..8].
    for (int step = 0; step < 30; step++) {
      double z0 = 2.0 + step * 0.2;
      double z1 = z0 + 0.2;
      double y0 = step * 0.15;
      double y1 = (step + 1) * 0.15;
      check(
          world.checkSegment(v(15.0, y0, z0), v(15.0, y1, z1)) instanceof Allowed,
          "ramp ascent step " + step + " must pass");
      check(
          world.checkSegment(v(15.0, y1, z1), v(15.0, y0, z0)) instanceof Allowed,
          "ramp descent step " + step + " must pass");
    }

    // Parallel sliding near wall with safe hull clearance.
    for (int step = 0; step < 40; step++) {
      double x0 = 1.0 + step * 0.2;
      check(
          world.checkSegment(v(x0, 1.0, 8.5), v(x0 + 0.2, 1.0, 8.5)) instanceof Allowed,
          "parallel slide near wall step " + step + " must pass");
    }
  }

  /** Legacy town scenes without exported NavigationMesh fall back to world outer AABB bounds. */
  private static void testLegacyTownWorldBoundsFallback() {
    WorldBounds townBounds = new WorldBounds(v(-500.0, -50.0, -500.0), v(500.0, 200.0, 500.0));
    ValidatedWorld town =
        L057_PhysicsObstacleAssemblyGuard.buildLegacyCompatibleWorld(
            "town_legacy_01", List.of(), null, townBounds);

    check(town.isConfigured(), "legacy town fallback must remain configured");
    check(
        town.status() == AssemblyStatus.FALLBACK_WORLD_AABB_ONLY,
        "legacy town without navMesh/obstacles must use FALLBACK_WORLD_AABB_ONLY");
    check(!town.warnings().isEmpty(), "legacy town fallback must record warning");

    check(
        town.checkSegment(v(0.0, 0.0, 0.0), v(120.0, 5.0, -80.0)) instanceof Allowed,
        "normal legacy town movement must have 0 false positives");
    check(
        town.checkSegment(v(490.0, 0.0, 0.0), v(600.0, 0.0, 0.0)) instanceof Blocked b
            && b.reason() == BlockReason.WORLD_BOUNDS_EXCEEDED,
        "movement outside legacy town outer AABB must be blocked");
    check(
        town.checkSegment(Double.NaN, 0.0, 0.0, 1.0, 0.0, 1.0) instanceof Blocked b
            && b.reason() == BlockReason.NON_FINITE_ENDPOINT,
        "non-finite endpoint in legacy town must be blocked");
  }

  /** Extreme Double.MAX_VALUE impulse clamping and up > 1.34e154 knockback rise protection. */
  private static void testExtremeImpulseAndKnockbackOverflowProtection() {
    Vec maxVec = new Vec(Double.MAX_VALUE, Double.MAX_VALUE, Double.MAX_VALUE);
    Vec baselineClamped = ServerPhysicsWorld.clampImpulse(maxVec);
    check(
        baselineClamped.length() > ServerPhysicsWorld.MAX_IMPULSE_SPEED + 1.0,
        "baseline clampImpulse overshoots MAX_IMPULSE_SPEED on Double.MAX_VALUE vector");

    Vec safeMax = L057_PhysicsObstacleAssemblyGuard.safeClampImpulse(maxVec, 64.0);
    check(
        Double.isFinite(safeMax.x()) && Double.isFinite(safeMax.y()) && Double.isFinite(safeMax.z()),
        "safeClampImpulse output must be finite");
    check(
        safeMax.length() <= 64.0 + 1e-9 && safeMax.length() >= 63.999,
        "safeClampImpulse must clamp Double.MAX_VALUE vector strictly to maxSpeed=64");

    Vec negMax = new Vec(-Double.MAX_VALUE, 0.0, -Double.MAX_VALUE);
    Vec safeNeg = L057_PhysicsObstacleAssemblyGuard.safeClampImpulse(negMax, 50.0);
    check(safeNeg.length() <= 50.0 + 1e-9 && safeNeg.x() < 0.0 && safeNeg.z() < 0.0,
        "safeClampImpulse preserves negative extreme direction");

    Vec tiny = new Vec(1e-300, -1e-300, 1e-300);
    check(
        L057_PhysicsObstacleAssemblyGuard.safeClampImpulse(tiny, 64.0).equals(tiny),
        "safeClampImpulse keeps sub-threshold tiny vector unchanged");
    check(
        L057_PhysicsObstacleAssemblyGuard.safeClampImpulse(maxVec, 0.0).equals(Vec.ZERO),
        "safeClampImpulse with maxSpeed=0 returns Vec.ZERO");

    // Baseline KnockbackLaunchSolver.tick throws on up > 1.34e154 due to up * up overflow.
    boolean baselineThrew = false;
    try {
      Motion extremeMotion = new Motion(Vec.ZERO, new Vec(0.0, 1.35e154, 0.0), 0.0, false);
      KnockbackLaunchSolver.tick(extremeMotion, 0.05);
    } catch (IllegalArgumentException expected) {
      baselineThrew = true;
    }
    check(baselineThrew, "baseline KnockbackLaunchSolver.tick throws on up=1.35e154 overflow");

    double[] extremeUps = {1.35e154, 1e200, Double.MAX_VALUE};
    for (double up : extremeUps) {
      RiseStep stepHalf = L057_PhysicsObstacleAssemblyGuard.safeAdvanceRise(0.0, up, 0.0, 0.05, 0);
      check(
          Double.isFinite(stepHalf.dy())
              && Double.isFinite(stepHalf.up())
              && Double.isFinite(stepHalf.move())
              && stepHalf.dy() <= KnockbackLaunchSolver.MAX_AIR_HEIGHT + 1e-9
              && stepHalf.up() <= L057_PhysicsObstacleAssemblyGuard.MAX_SAFE_RISE_UP_SPEED,
          "safeAdvanceRise(dt=0.05) handles up=" + up + " with bounded height and speed");

      RiseStep stepCap = L057_PhysicsObstacleAssemblyGuard.safeAdvanceRise(0.0, up, 0.0, 0.1, 0);
      check(
          Double.isFinite(stepCap.dy())
              && Double.isFinite(stepCap.move())
              && Math.abs(stepCap.dy() - KnockbackLaunchSolver.MAX_AIR_HEIGHT) < 1e-9
              && stepCap.apex()
              && stepCap.recovery(),
          "safeAdvanceRise(dt=0.1) hits MAX_AIR_HEIGHT cap branch cleanly for up=" + up);

      Motion extremeMotion =
          new Motion(Vec.ZERO, new Vec(Double.MAX_VALUE, up, -Double.MAX_VALUE), 0.0, false);
      Motion ticked = L057_PhysicsObstacleAssemblyGuard.safeTick(extremeMotion, 0.05);
      check(
          Double.isFinite(ticked.position().x())
              && Double.isFinite(ticked.position().y())
              && Double.isFinite(ticked.position().z())
              && ticked.position().y() <= KnockbackLaunchSolver.MAX_AIR_HEIGHT + 1e-9,
          "safeTick handles extreme motion up=" + up + " with finite bounded output");
    }

    // Verify exact parity with KnockbackLaunchSolver.tick for normal knockback speeds.
    Motion normal = new Motion(v(1.0, 0.5, -2.0), v(4.0, 12.0, -3.0), 0.0, false);
    Motion expected = KnockbackLaunchSolver.tick(normal, 0.05);
    Motion actual = L057_PhysicsObstacleAssemblyGuard.safeTick(normal, 0.05);
    check(
        Math.abs(actual.position().x() - expected.position().x()) < 1e-9
            && Math.abs(actual.position().y() - expected.position().y()) < 1e-9
            && Math.abs(actual.position().z() - expected.position().z()) < 1e-9
            && actual.apexReached() == expected.apexReached()
            && actual.recoveryProtected() == expected.recoveryProtected(),
        "safeTick matches KnockbackLaunchSolver.tick on normal velocities");
  }

  public static void main(String[] args) {
    testT08EmptyObstacleAssemblyGuard();
    testWallClippingInterception();
    testNavMeshOutOfBoundsAndHoleRejection();
    testLegalCorridorAndSlopeZeroFalsePositives();
    testLegacyTownWorldBoundsFallback();
    testExtremeImpulseAndKnockbackOverflowProtection();
    System.out.println(
        "PASS: L057_PhysicsObstacleCollisionTest (" + assertions + " assertions)");
  }
}

// 【模块职责】验证 L057 穿墙守卫胶囊的障碍物加载校验、直线穿墙、切角穿墙、合法滑行/过门与探索边界拦截。
// 【上游入口与下游输出】独立 main 入口驱动 L057_PhysicsNavBoundaryGuard 与真实物理/导航组件，输出零误杀与 100% 拦截统计。
// 【线程模型与不变量】单线程确定性伪随机种子执行；使用临时目录构造隔离探索关卡，不修改仓库数据或全局配置。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整碰撞容差或导航边界判定后必须全量重跑本模糊测试。

package org.jfzr.redteam.fuzz;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import org.jfzr.physics.ServerPhysicsWorld;
import org.jfzr.physics.Vec;
import org.jfzr.physics.navigation.ConstrainedDelaunay;
import org.jfzr.physics.navigation.ExpandedExplorationNav;
import org.jfzr.physics.navigation.NavigationMesh;
import org.jfzr.physics.navigation.Point2;
import org.jfzr.redteam.guards.L057_PhysicsNavBoundaryGuard;
import org.jfzr.redteam.guards.L057_PhysicsNavBoundaryGuard.AABB;
import org.jfzr.redteam.guards.L057_PhysicsNavBoundaryGuard.Allowed;
import org.jfzr.redteam.guards.L057_PhysicsNavBoundaryGuard.BlockReason;
import org.jfzr.redteam.guards.L057_PhysicsNavBoundaryGuard.Blocked;
import org.jfzr.redteam.guards.L057_PhysicsNavBoundaryGuard.Decision;
import org.jfzr.redteam.guards.L057_PhysicsNavBoundaryGuard.ExplorationContext;
import org.jfzr.world.stage.StageExplorationGuard;
import org.jfzr.world.stage.UniversalStageCatalog;

public final class MovementTeleportFuzzTest_PR1179 {
  private static int assertions;

  private MovementTeleportFuzzTest_PR1179() {}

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

  private static NavigationMesh buildCourtyardMeshWithPillarHole() {
    List<Point2> outer = rect(0.0, 0.0, 20.0, 20.0);
    List<Point2> pillarHole = rect(8.0, 8.0, 12.0, 12.0);
    return ConstrainedDelaunay.build(outer, List.of(pillarHole), List.of());
  }

  private static List<AABB> buildDoorwayWalls() {
    AABB leftWall = new AABB(1, v(0.0, 0.0, 9.5), v(8.5, 4.0, 10.5));
    AABB rightWall = new AABB(2, v(11.5, 0.0, 9.5), v(20.0, 4.0, 10.5));
    AABB thinPartition = new AABB(3, v(15.0, 0.0, 0.0), v(15.0, 4.0, 8.0));
    return List.of(leftWall, rightWall, thinPartition);
  }

  /** T08: Verify empty-obstacle misconfiguration detection when physics is enabled. */
  private static void testT08ObstacleLoadingGuard() {
    L057_PhysicsNavBoundaryGuard.requireNonEmptyObstaclesWhenEnabled(false, List.of());
    L057_PhysicsNavBoundaryGuard.requireNonEmptyObstaclesWhenEnabled(false, null);
    L057_PhysicsNavBoundaryGuard.requireNonEmptyObstaclesWhenEnabled(true, buildDoorwayWalls());

    boolean caughtEmpty = false;
    try {
      L057_PhysicsNavBoundaryGuard.requireNonEmptyObstaclesWhenEnabled(true, List.of());
    } catch (IllegalStateException expected) {
      caughtEmpty = true;
    }
    check(caughtEmpty, "T08 empty obstacles with physicsEnabled=true must throw");

    boolean caughtNull = false;
    try {
      L057_PhysicsNavBoundaryGuard.requireNonEmptyObstaclesWhenEnabled(true, null);
    } catch (IllegalStateException expected) {
      caughtNull = true;
    }
    check(caughtNull, "T08 null obstacles with physicsEnabled=true must throw");

    String previous = System.getProperty("jfzr.p9.physics");
    try {
      System.setProperty("jfzr.p9.physics", "true");
      ServerPhysicsWorld misconfigured = ServerPhysicsWorld.configured();
      check(misconfigured.enabled(), "ServerPhysicsWorld.configured() enabled under -Djfzr.p9.physics=true");
      check(
          !misconfigured.blocked(v(2.0, 1.0, 8.0), v(2.0, 1.0, 12.0)),
          "baseline ServerPhysicsWorld.configured() silently fails to block wall due to empty List.of()");
    } finally {
      if (previous == null) {
        System.clearProperty("jfzr.p9.physics");
      } else {
        System.setProperty("jfzr.p9.physics", previous);
      }
    }
  }

  private static void testNonFiniteAndOverflowEndpoints() {
    var guard = new L057_PhysicsNavBoundaryGuard(buildDoorwayWalls(), null, null);
    Decision nanStart = guard.checkSegment(Double.NaN, 1.0, 2.0, 2.0, 1.0, 2.0);
    check(nanStart instanceof Blocked b && b.reason() == BlockReason.NON_FINITE_ENDPOINT, "NaN start blocked");

    Decision infEnd = guard.checkSegment(2.0, 1.0, 2.0, Double.POSITIVE_INFINITY, 1.0, 2.0);
    check(
        infEnd instanceof Blocked b
            && b.reason() == BlockReason.NON_FINITE_ENDPOINT
            && b.safeClampPoint().equals(v(2.0, 1.0, 2.0)),
        "Infinity target blocked and clamped to start");

    Decision nullFrom = guard.checkSegment(null, v(1.0, 1.0, 1.0));
    check(nullFrom instanceof Blocked b && b.reason() == BlockReason.NON_FINITE_ENDPOINT, "null start blocked");

    Decision nullTo = guard.checkSegment(v(1.0, 1.0, 1.0), null);
    check(nullTo instanceof Blocked b && b.reason() == BlockReason.NON_FINITE_ENDPOINT, "null target blocked");

    Decision overflow = guard.checkSegment(v(-1e308, 1.0, 1.0), v(1e308, 1.0, 1.0));
    check(overflow instanceof Blocked b && b.reason() == BlockReason.NON_FINITE_ENDPOINT, "delta overflow blocked");
  }

  /** Straight-line wall clipping at legal running speeds (0.5m - 6.0m per tick): 100% blocked. */
  private static void testStraightWallClipFuzz() {
    var guard = new L057_PhysicsNavBoundaryGuard(buildDoorwayWalls(), null, null);
    Random rng = new Random(0x57_2026L);
    int total = 500;
    int blockedCount = 0;
    for (int i = 0; i < total; i++) {
      boolean hitLeft = (i % 2 == 0);
      double x = hitLeft ? 0.5 + rng.nextDouble() * 7.5 : 12.0 + rng.nextDouble() * 7.5;
      double startZ = 7.0 + rng.nextDouble() * 2.0;
      double speed = 2.0 + rng.nextDouble() * 4.0;
      double targetZ = startZ + speed;
      if (targetZ <= 10.6) {
        targetZ = 11.2;
      }
      Decision decision = guard.checkSegment(v(x, 1.0, startZ), v(x, 1.0, targetZ));
      if (decision instanceof Blocked b && b.reason() == BlockReason.SWEPT_OBSTACLE_COLLISION) {
        check(b.safeClampPoint().z() <= 9.31, "clamp point stays before wall face");
        blockedCount++;
      }
    }
    check(blockedCount == total, "straight wall clip must be 100% blocked, got " + blockedCount + "/" + total);

    Decision thinHit = guard.checkSegment(v(14.0, 1.0, 4.0), v(16.0, 1.0, 4.0));
    check(
        thinHit instanceof Blocked b
            && b.reason() == BlockReason.SWEPT_OBSTACLE_COLLISION
            && b.safeClampPoint().x() < 14.81,
        "zero-thickness wall crossed at legal run speed must be blocked");
  }

  /** Corner clipping across wall corners and NavigationMesh hole corners: 100% blocked. */
  private static void testCornerClippingAndNavMeshHole() {
    NavigationMesh mesh = buildCourtyardMeshWithPillarHole();
    AABB pillarAabb = new AABB(10, v(8.0, 0.0, 8.0), v(12.0, 4.0, 12.0));
    var combinedGuard = new L057_PhysicsNavBoundaryGuard(List.of(pillarAabb), mesh, null);
    var navOnlyGuard = new L057_PhysicsNavBoundaryGuard(List.of(), mesh, null);

    // Diagonal corner clip across pillar corner (8,8)
    Decision ccdCorner = combinedGuard.checkSegment(v(7.5, 1.0, 8.5), v(8.5, 1.0, 7.5));
    check(
        ccdCorner instanceof Blocked b && b.reason() == BlockReason.SWEPT_OBSTACLE_COLLISION,
        "diagonal wall corner clip blocked by SweptColliderCCD");

    // NavMesh-only corner clip across pillar hole (both endpoints walkable, segment cuts hole)
    Decision navCorner = navOnlyGuard.checkSegment(v(7.5, 1.0, 9.0), v(9.0, 1.0, 7.5));
    check(
        navCorner instanceof Blocked b
            && b.reason() == BlockReason.NAVMESH_SEGMENT_OUT_OF_DOMAIN
            && !mesh.locate(new Point2(b.safeClampPoint().x(), b.safeClampPoint().z())).isEmpty(),
        "navmesh corner clip blocked with walkable safeClampPoint");

    // NavMesh destination directly inside pillar hole
    Decision navHoleDest = navOnlyGuard.checkSegment(v(7.0, 1.0, 10.0), v(10.0, 1.0, 10.0));
    check(
        navHoleDest instanceof Blocked b && b.reason() == BlockReason.NAVMESH_DESTINATION_OUT_OF_BOUNDS,
        "destination inside navmesh hole blocked");

    // NavMesh destination outside outer boundary
    Decision navOutside = navOnlyGuard.checkSegment(v(19.0, 1.0, 10.0), v(22.0, 1.0, 10.0));
    check(
        navOutside instanceof Blocked b && b.reason() == BlockReason.NAVMESH_DESTINATION_OUT_OF_BOUNDS,
        "destination outside navmesh outer ring blocked");
  }

  /** Legal wall sliding, doorway passage, and multi-segment detour around obstacle: 0 false positives. */
  private static void testLegalWallSlidingDoorwayAndDetour() {
    NavigationMesh courtyard = ConstrainedDelaunay.build(rect(0.0, 0.0, 20.0, 20.0), List.of(), List.of());
    var guard = new L057_PhysicsNavBoundaryGuard(buildDoorwayWalls(), courtyard, null);

    // Parallel sliding along left wall at legal clearance (wall z=[9.5,10.5], hull.z=0.2 -> z=9.0 is clear)
    for (int i = 0; i < 100; i++) {
      double fromX = 0.5 + i * 0.07;
      double toX = fromX + 1.0;
      Decision slide = guard.checkSegment(v(fromX, 1.0, 9.0), v(toX, 1.0, 9.0));
      check(slide instanceof Allowed, "parallel wall slide must not false-positive at step " + i);
    }

    // Straight and diagonal traversal through doorway gap x in [8.5, 11.5] (clear core [8.8, 11.2])
    for (double x = 9.0; x <= 11.0; x += 0.25) {
      Decision pass = guard.checkSegment(v(x, 1.0, 7.0), v(x, 1.0, 13.0));
      check(pass instanceof Allowed, "doorway straight traversal must pass at x=" + x);
    }
    check(
        guard.checkSegment(v(9.2, 1.0, 8.0), v(10.8, 1.0, 12.0)) instanceof Allowed,
        "doorway diagonal traversal must pass");

    // Multi-segment legal detour around pillar hole
    NavigationMesh holeMesh = buildCourtyardMeshWithPillarHole();
    AABB pillarAabb = new AABB(10, v(8.0, 0.0, 8.0), v(12.0, 4.0, 12.0));
    var detourGuard = new L057_PhysicsNavBoundaryGuard(List.of(pillarAabb), holeMesh, null);
    List<Vec> waypoints =
        List.of(v(6.0, 1.0, 10.0), v(6.0, 1.0, 6.0), v(14.0, 1.0, 6.0), v(14.0, 1.0, 10.0));
    for (int i = 0; i < waypoints.size() - 1; i++) {
      Decision leg = detourGuard.checkSegment(waypoints.get(i), waypoints.get(i + 1));
      check(leg instanceof Allowed, "legal detour leg " + i + " must pass");
    }
  }

  /** Exploration boundary enforcement with a real StageExplorationGuard.RouteBook. */
  private static void testExplorationBoundaryEnforcement() throws Exception {
    Path tempRoot = Files.createTempDirectory("l057-explore-");
    try {
      String stage = "l057_stage";
      String sector = "courtyard";
      String map = "/Maps/Owned/L057Test.exportedmap";
      String sourceHash = "a".repeat(64);
      String layoutText =
          "zenith-explore-layout-v1\n"
              + "scope\t" + stage + "\t" + sector + "\t" + sourceHash + "\n"
              + "grid\t4\t4\t1000\t0\t0\n"
              + "cell\t0\t0\n"
              + "cell\t1\t0\n"
              + "cell\t2\t0\n"
              + "edge\t0\t1\n"
              + "edge\t1\t0\n"
              + "edge\t1\t2\n"
              + "edge\t2\t1\n";
      Path layoutFile = tempRoot.resolve("layout.tsv");
      Files.writeString(layoutFile, layoutText, StandardCharsets.US_ASCII);
      String layoutHash = sha256(Files.readAllBytes(layoutFile));
      ExpandedExplorationNav nav = ExpandedExplorationNav.load(layoutFile, layoutHash, sourceHash);

      Path xml = tempRoot.resolve("Common/Database/Stage/l057.xml");
      Files.createDirectories(xml.getParent());
      Files.writeString(
          xml,
          """
          <allm><Stage><item type="Apple::Sdb::StageInfo">
            <Id value="l057_stage"/><StageType value="STAGE"/><StartingSectorId value="courtyard"/>
            <Sectors><item type="Apple::Sdb::Sector">
              <Id value="courtyard"/><SectorPath value="/Maps/Owned/L057Test.exportedmap"/>
              <SectorCenterPosition value="(0,0,0)"/>
            </item></Sectors>
          </item></Stage></allm>
          """,
          StandardCharsets.UTF_8);
      String stageXmlHash = sha256(Files.readAllBytes(xml));
      UniversalStageCatalog catalog = UniversalStageCatalog.load(tempRoot, null);
      StageExplorationGuard.Scope scope = new StageExplorationGuard.Scope(map, stageXmlHash, 1000.0);
      StageExplorationGuard.RouteBook routeBook =
          StageExplorationGuard.review(catalog, nav, scope, new float[] {0.5f, 0.0f, 0.5f});

      var ctx = new ExplorationContext(stage, sector, map);
      var guard = new L057_PhysicsNavBoundaryGuard(List.of(), null, routeBook, ctx);

      // Cell 0 (0.5, 0.5) -> Cell 2 (2.5, 0.5) is authorized
      check(
          guard.checkSegment(v(0.5, 0.0, 0.5), v(2.5, 0.0, 0.5)) instanceof Allowed,
          "authorized exploration cell destination must pass");

      // Cell 3 (3.5, 0.5) is not in authorized layout -> blocked
      Decision outsideExplore = guard.checkSegment(v(2.5, 0.0, 0.5), v(3.5, 0.0, 0.5));
      check(
          outsideExplore instanceof Blocked b
              && b.reason() == BlockReason.EXPLORATION_BOUNDARY_VIOLATION
              && b.safeClampPoint().equals(v(2.5, 0.0, 0.5)),
          "unauthorized exploration cell must be blocked and clamped to start");
    } finally {
      deleteRecursive(tempRoot);
    }
  }

  private static String sha256(byte[] data) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
  }

  private static void deleteRecursive(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      for (Path path : stream.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }

  public static void main(String[] args) throws Exception {
    testT08ObstacleLoadingGuard();
    testNonFiniteAndOverflowEndpoints();
    testStraightWallClipFuzz();
    testCornerClippingAndNavMeshHole();
    testLegalWallSlidingDoorwayAndDetour();
    testExplorationBoundaryEnforcement();
    System.out.println("PASS: MovementTeleportFuzzTest (" + assertions + " assertions)");
  }
}

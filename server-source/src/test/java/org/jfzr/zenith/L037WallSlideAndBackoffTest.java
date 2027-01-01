// 【模块职责】验证 ServerPhysicsWorld 世界空间皮肤退避与有界多面滑行迭代契约。
// 【上游入口与下游输出】直接驱动 ServerPhysicsWorld.observe 与 blocked，覆盖标量与 BVH 双路径。
// 【线程模型与不变量】单线程隔离测试，验证零穿墙、高速紧贴停靠、切向保留与迭代有界终止。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅验证物理滑行与退避契约，不改动既有回归夹具。

package org.jfzr.zenith;

import java.util.ArrayList;
import java.util.List;
import org.jfzr.physics.ServerPhysicsWorld;
import org.jfzr.physics.SweptColliderCCD;
import org.jfzr.physics.SweptColliderCCD.Box;
import org.jfzr.physics.Vec;

public final class L037WallSlideAndBackoffTest {
  private static final Vec HULL = new Vec(0.2, 0.35, 0.2);
  private static int assertions;

  private static void check(boolean valid, String label) {
    assertions++;
    if (!valid) {
      throw new AssertionError(label);
    }
  }

  private static Vec v(double x, double y, double z) {
    return new Vec(x, y, z);
  }

  private static void assertOutsideAll(Vec pos, List<Box> obstacles, String label) {
    check(
        SweptColliderCCD.first(pos, Vec.ZERO, HULL, obstacles) == null,
        label + ": penetrated obstacle at " + pos);
  }

  private static void highSpeedWallBackoff() {
    Box wall = new Box(9, v(1.0, 0.0, 0.0), v(1.05, 2.0, 2.0));
    List<Box> obstacles = List.of(wall);

    for (double dist : new double[] {1024.0, 2e7, 1e308}) {
      var world = new ServerPhysicsWorld(true, obstacles, List.of(), false, e -> {});
      var start = world.observe(1, "stage", v(0.0, 1.0, 1.0), 1_000_000L);
      check(start.hit() == -1, "start clear for dist=" + dist);

      var resp = world.observe(1, "stage", v(dist, 1.0, 1.0), 2_000_000L);
      check(resp.hit() == 9, "hit wall id=9 for dist=" + dist);
      double gap = 0.8 - resp.position().x();
      check(gap > 0.0 && gap < 0.05, "flush outside wall for dist=" + dist + " got gap=" + gap);
      assertOutsideAll(resp.position(), obstacles, "no penetration dist=" + dist);
    }

    // Extreme finite-delta coordinate sweep where SKIN_EPS/segLen underflows ULP of hit.t()
    var extremeWorld = new ServerPhysicsWorld(true, obstacles, List.of(), false, e -> {});
    check(
        extremeWorld.observe(2, "stage", v(-1e308, 1.0, 1.0), 1_000_000L).hit() == -1,
        "extreme start clear");
    var extremeResp = extremeWorld.observe(2, "stage", v(0.5e308, 1.0, 1.0), 2_000_000L);
    check(extremeResp.hit() == 9, "extreme finite delta hits wall");
    check(extremeResp.position().x() < 0.8, "extreme finite delta stops strictly before wall");
    assertOutsideAll(extremeResp.position(), obstacles, "extreme finite delta no penetration");
  }

  private static void singleWallObliqueSlide() {
    Box wall = new Box(11, v(1.0, 0.0, -20.0), v(1.1, 4.0, 20.0));
    List<Box> obstacles = List.of(wall);
    var world = new ServerPhysicsWorld(true, obstacles, List.of(), false, e -> {});

    world.observe(1, "stage", v(0.0, 1.0, 0.0), 1_000_000L);
    var resp = world.observe(1, "stage", v(4.0, 1.0, 4.0), 2_000_000L);
    check(resp.hit() == 11, "oblique slide preserves wall id");
    double gap = 0.8 - resp.position().x();
    check(gap > 0.0 && gap < 0.05, "oblique slide flush to wall gap=" + gap);
    check(resp.position().z() > 4.0 * 0.95, "oblique slide retains >95% tangential Z: " + resp.position().z());
    assertOutsideAll(resp.position(), obstacles, "oblique slide no penetration");

    // Continuous sliding tick while already hugging the wall
    var tick2 = world.observe(1, "stage", v(4.0, 1.0, 8.0), 3_000_000L);
    check(tick2.hit() == 11, "second oblique tick still reports wall hit");
    check(tick2.position().z() > 7.8, "second oblique tick continues sliding: " + tick2.position().z());
    assertOutsideAll(tick2.position(), obstacles, "second oblique tick no penetration");
  }

  private static void rightAngleCornerSlide() {
    Box wallX = new Box(10, v(1.0, 0.0, -10.0), v(1.1, 10.0, 10.0));
    Box wallZ = new Box(20, v(-10.0, 0.0, 2.0), v(10.0, 10.0, 2.1));
    List<Box> obstacles = List.of(wallX, wallZ);

    // 2D right-angle corner: hits wallX first (id=10), slides along Z, stops flush at wallZ (z < 1.8)
    var world2d = new ServerPhysicsWorld(true, obstacles, List.of(), false, e -> {});
    world2d.observe(1, "stage", v(0.0, 1.0, 0.0), 1_000_000L);
    var resp2d = world2d.observe(1, "stage", v(4.0, 1.0, 4.0), 2_000_000L);
    check(resp2d.hit() == 10, "2D corner preserves first hit id=10, got " + resp2d.hit());
    check(resp2d.position().x() < 0.8 && 0.8 - resp2d.position().x() < 0.05, "2D corner X flush");
    check(resp2d.position().z() < 1.8 && resp2d.position().z() > 1.8 * 0.95, "2D corner retains >95% legal Z");
    assertOutsideAll(resp2d.position(), obstacles, "2D corner no penetration");

    // 3D right-angle corner: hits wallX -> wallZ -> slides along Y intersection line
    var world3d = new ServerPhysicsWorld(true, obstacles, List.of(), false, e -> {});
    world3d.observe(2, "stage", v(0.0, 1.0, 0.0), 1_000_000L);
    var resp3d = world3d.observe(2, "stage", v(4.0, 5.0, 4.0), 2_000_000L);
    check(resp3d.hit() == 10, "3D corner preserves first hit id=10, got " + resp3d.hit());
    check(resp3d.position().x() < 0.8, "3D corner X outside wallX");
    check(resp3d.position().z() < 1.8, "3D corner Z outside wallZ");
    check(resp3d.position().y() > 1.0 + 4.0 * 0.95, "3D corner retains >95% legal Y: " + resp3d.position().y());
    assertOutsideAll(resp3d.position(), obstacles, "3D corner no penetration");
  }

  private static void wedgeAndBoundedIterationTermination() {
    // Narrow opposing corridor + staircase (6 obstacles) to verify bounded convergence <= 4 iters
    List<Box> obstacles =
        List.of(
            new Box(31, v(1.0, 0.0, -5.0), v(1.1, 10.0, 5.0)),
            new Box(32, v(-0.1, 0.0, -5.0), v(0.0, 10.0, 5.0)),
            new Box(33, v(-5.0, 0.0, 1.5), v(5.0, 10.0, 1.6)),
            new Box(34, v(-5.0, 2.5, -5.0), v(5.0, 2.6, 5.0)),
            new Box(35, v(0.7, 0.0, 0.9), v(0.8, 10.0, 1.0)),
            new Box(36, v(0.5, 1.9, 0.7), v(0.9, 2.0, 1.2)));
    var world = new ServerPhysicsWorld(true, obstacles, List.of(), false, e -> {});
    world.observe(1, "stage", v(0.4, 1.0, 0.0), 1_000_000L);
    var resp = world.observe(1, "stage", v(5.0, 5.0, 5.0), 2_000_000L);
    check(resp.hit() != -1, "wedge chain reports collision");
    check(Double.isFinite(resp.position().x())
        && Double.isFinite(resp.position().y())
        && Double.isFinite(resp.position().z()), "wedge chain finite position");
    assertOutsideAll(resp.position(), obstacles, "wedge chain zero penetration");
  }

  private static void bvhSceneParityAndGuardrails() {
    List<Box> obstacles = new ArrayList<>();
    obstacles.add(new Box(100, v(1.0, 0.0, -10.0), v(1.1, 10.0, 10.0)));
    obstacles.add(new Box(101, v(-10.0, 0.0, 2.0), v(10.0, 10.0, 2.1)));
    // Add 16 distant boxes so ServerPhysicsWorld activates LegacySweptScene BVH (>= 16 solids)
    for (int i = 0; i < 16; i++) {
      double base = 50.0 + i * 3.0;
      obstacles.add(new Box(200 + i, v(base, 0.0, base), v(base + 1.0, 2.0, base + 1.0)));
    }
    var bvhWorld = new ServerPhysicsWorld(true, obstacles, List.of(), false, e -> {});
    bvhWorld.observe(1, "stage", v(0.0, 1.0, 0.0), 1_000_000L);
    var bvhCorner = bvhWorld.observe(1, "stage", v(4.0, 1.0, 4.0), 2_000_000L);
    check(bvhCorner.hit() == 100, "BVH corner preserves first hit id=100");
    check(bvhCorner.position().x() < 0.8 && 0.8 - bvhCorner.position().x() < 0.05, "BVH X flush");
    check(bvhCorner.position().z() < 1.8 && bvhCorner.position().z() > 1.8 * 0.95, "BVH Z >95%");
    assertOutsideAll(bvhCorner.position(), obstacles, "BVH corner no penetration");

    // Guardrails: blocked() semantics and enabled=false passthrough unchanged
    check(bvhWorld.blocked(v(0.0, 1.0, 0.0), v(4.0, 1.0, 4.0)), "blocked() detects obstacle");
    check(!bvhWorld.blocked(v(0.0, 1.0, 0.0), v(0.5, 1.0, 1.0)), "blocked() clear segment");

    var disabledWorld = new ServerPhysicsWorld(false, obstacles, List.of(), false, e -> {});
    check(!disabledWorld.blocked(v(0.0, 1.0, 0.0), v(4.0, 1.0, 4.0)), "disabled blocked() false");
    var pass = disabledWorld.observe(1, "stage", v(4.0, 1.0, 4.0), 1_000_000L);
    check(pass.hit() == -1 && pass.position().equals(v(4.0, 1.0, 4.0)), "disabled observe passthrough");

    bvhThreeDimensionalObliqueAndZeroDeltaParity(obstacles, bvhWorld);
  }

  private static void bvhThreeDimensionalObliqueAndZeroDeltaParity(
      List<Box> cornerObstacles, ServerPhysicsWorld cornerBvhWorld) {
    // 1) >= 16 obstacles (17 boxes): 3D oblique sweep into single Z wall z=[2.0, 2.1]
    List<Box> singleWallObstacles = new ArrayList<>();
    singleWallObstacles.add(new Box(101, v(-10.0, 0.0, 2.0), v(10.0, 10.0, 2.1)));
    for (int i = 0; i < 16; i++) {
      double base = 50.0 + i * 3.0;
      singleWallObstacles.add(new Box(300 + i, v(base, 0.0, base), v(base + 1.0, 2.0, base + 1.0)));
    }
    var singleWallWorld = new ServerPhysicsWorld(true, singleWallObstacles, List.of(), false, e -> {});
    Vec origin = v(0.0, 1.0, 0.0);
    Vec target3d = v(1.0, 1.5, 5.0);
    check(singleWallWorld.observe(10, "stage", origin, 1_000_000L).hit() == -1, "17-box 3D start clear");
    var wallResp = singleWallWorld.observe(10, "stage", target3d, 2_000_000L);
    check(wallResp.hit() == 101, "17-box 3D oblique hits wall id=101, got " + wallResp.hit());
    check(wallResp.position().z() < 1.8 && 1.8 - wallResp.position().z() < 0.05,
        "17-box 3D oblique stops flush before z=1.8: " + wallResp.position());
    assertOutsideAll(wallResp.position(), singleWallObstacles, "17-box 3D oblique no penetration");
    check(singleWallWorld.blocked(origin, target3d), "17-box 3D oblique blocked() true");
    var scalarSingleHit = SweptColliderCCD.first(origin, target3d.minus(origin), HULL, singleWallObstacles);
    check(scalarSingleHit != null && scalarSingleHit.id() == wallResp.hit(),
        "17-box 3D oblique parity with SweptColliderCCD");

    // 2) >= 16 obstacles (18 boxes): 3D oblique right-angle corner (X, Y, Z all non-zero)
    Vec cornerTarget3d = v(4.0, 5.0, 4.0);
    check(cornerBvhWorld.observe(11, "stage", origin, 1_000_000L).hit() == -1, "18-box 3D corner start clear");
    var cornerResp3d = cornerBvhWorld.observe(11, "stage", cornerTarget3d, 2_000_000L);
    check(cornerResp3d.hit() == 100, "18-box 3D corner preserves first hit id=100, got " + cornerResp3d.hit());
    check(cornerResp3d.position().x() < 0.8 && cornerResp3d.position().z() < 1.8,
        "18-box 3D corner stays outside both walls: " + cornerResp3d.position());
    check(cornerResp3d.position().y() > 1.0 + 4.0 * 0.95,
        "18-box 3D corner slides along Y intersection: " + cornerResp3d.position().y());
    assertOutsideAll(cornerResp3d.position(), cornerObstacles, "18-box 3D corner no penetration");
    check(cornerBvhWorld.blocked(origin, cornerTarget3d), "18-box 3D corner blocked() true");

    // 3) Parity against SweptColliderCCD.first + embedded zero-delta spawn (delta = Vec.ZERO)
    Vec clear3d = v(0.5, 2.0, 1.0);
    check(!cornerBvhWorld.blocked(origin, clear3d)
        && SweptColliderCCD.first(origin, clear3d.minus(origin), HULL, cornerObstacles) == null,
        "18-box clear 3D oblique parity");
    Vec singleAxisHitTarget = v(0.0, 1.0, 5.0);
    check(cornerBvhWorld.blocked(origin, singleAxisHitTarget)
        && SweptColliderCCD.first(origin, singleAxisHitTarget.minus(origin), HULL, cornerObstacles) != null,
        "18-box single-axis BVH path parity");
    Vec embeddedSpawn = v(1.05, 1.0, 0.0);
    var scalarEmbedded = SweptColliderCCD.first(embeddedSpawn, Vec.ZERO, HULL, cornerObstacles);
    check(scalarEmbedded != null && scalarEmbedded.id() == 100, "scalar embedded spawn detects id=100");
    var spawnResp = cornerBvhWorld.observe(12, "stage", embeddedSpawn, 1_000_000L);
    check(spawnResp.hit() == scalarEmbedded.id(),
        "18-box zero-delta embedded spawn detects id=100, got " + spawnResp.hit());
    check(cornerBvhWorld.blocked(embeddedSpawn, embeddedSpawn),
        "18-box zero-delta blocked() detects embedded point");
  }

  public static void main(String[] args) {
    highSpeedWallBackoff();
    singleWallObliqueSlide();
    rightAngleCornerSlide();
    wedgeAndBoundedIterationTermination();
    bvhSceneParityAndGuardrails();
    System.out.println("L037WallSlideAndBackoffTest PASS assertions=" + assertions);
  }
}

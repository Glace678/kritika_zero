// 【模块职责】回归验证 SahBvh 多轴扫掠穿墙缺陷及 L096_SahBvhMultiAxisGuard 零穿墙逐比特一致性。
// 【上游入口与下游输出】独立 main 入口运行 18 盒 ServerPhysicsWorld 斜向击飞、单轴对照、Workspace 复用与 200×120 并发压测。
// 【线程模型与不变量】每次运行清理线程本地 Workspace；默认验证防线胶囊零穿墙且逐比特等价，--strict-bvh 额外验证原生 SahBvh 原位修复。
// 【安全修改指南（供人类与轻量 AI 阅读）】扩展场景时保留 Double.doubleToLongBits 逐比特断言与 dc6214167 溢出缩放对照。

package org.jfzr.loadlab;

import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.physics.ServerPhysicsWorld;
import org.jfzr.physics.SweptColliderCCD;
import org.jfzr.physics.SweptColliderCCD.Box;
import org.jfzr.physics.SweptColliderCCD.Hit;
import org.jfzr.physics.Vec;
import org.jfzr.physics.geometry.Bounds3;
import org.jfzr.physics.geometry.Bounds3.Sweep;
import org.jfzr.physics.geometry.LegacySweptScene;
import org.jfzr.physics.geometry.SahBvh;
import org.jfzr.physics.geometry.Vec3;
import org.jfzr.redteam.guards.L096_SahBvhMultiAxisGuard;

/**
 * Regression suite for {@code d9c60c5af} {@code SahBvh.entryMultiAxis} diagonal knockback
 * tunneling and {@link L096_SahBvhMultiAxisGuard} bit-identical zero-tunneling fallback.
 */
public final class L096_SahBvhTunnelingRegressionTest {
  private static final Vec HULL = new Vec(0.2, 0.35, 0.2);
  private static final int CONCURRENCY = 200;
  private static final int TICKS = 120;
  private static final AtomicInteger CHECKS = new AtomicInteger();

  private L096_SahBvhTunnelingRegressionTest() {}

  private static void check(boolean condition, String message) {
    CHECKS.incrementAndGet();
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  public static void main(String[] args) throws Exception {
    boolean strictBvh = false;
    for (String arg : args) {
      if ("--strict-bvh".equals(arg)) {
        strictBvh = true;
      }
    }
    try {
      verifyEighteenBoxDiagonalKnockbacks(strictBvh);
      verifySingleAxisControls();
      verifyWorkspaceReuseConsecutiveQueries(strictBvh);
      verifyOverflowScalingParity();
      verifyConcurrent200x120BitParity(strictBvh);
      System.out.println(
          "L096_SahBvhTunnelingRegressionTest PASSED ("
              + CHECKS.get()
              + " checks, sahBvhHealthy="
              + L096_SahBvhMultiAxisGuard.isSahBvhMultiAxisHealthy()
              + ", strictBvh="
              + strictBvh
              + ")");
    } finally {
      L096_SahBvhMultiAxisGuard.clearThreadWorkspaces();
    }
  }

  // -------------------------------------------------------------------------
  // 1. 18-box ServerPhysicsWorld diagonal XZ / XY / XYZ knockbacks
  // -------------------------------------------------------------------------

  private static List<Box> buildEighteenBoxArena() {
    List<Box> boxes = new ArrayList<>(18);
    // Box id=1 placed so diagonal XZ knockback from (0, 1, 0) with delta (5, 0, 5) hits at t=0.6.
    boxes.add(new Box(1, new Vec(3.2, 0.0, 3.2), new Vec(4.2, 3.0, 4.2)));
    // Box id=2 for diagonal XY knockback with velocityZ == 0 and Z overlapping.
    boxes.add(new Box(2, new Vec(-4.2, 2.35, -0.5), new Vec(-3.2, 4.0, 0.5)));
    // Box id=3 for diagonal XYZ knockback.
    boxes.add(new Box(3, new Vec(2.2, 2.35, -4.2), new Vec(3.2, 4.0, -3.2)));
    // 15 surrounding room pillars (total 18 >= 16 triggers ServerPhysicsWorld indexedSolids BVH).
    for (int i = 0; i < 15; i++) {
      double px = 12.0 + (i % 5) * 4.0;
      double pz = -10.0 + (i / 5) * 8.0;
      boxes.add(new Box(4 + i, new Vec(px, 0.0, pz), new Vec(px + 1.5, 3.5, pz + 1.5)));
    }
    return List.copyOf(boxes);
  }

  private static void verifyEighteenBoxDiagonalKnockbacks(boolean strictBvh) {
    List<Box> boxes = buildEighteenBoxArena();
    check(boxes.size() == 18, "expected exactly 18 boxes to trigger BVH threshold");
    ServerPhysicsWorld world = new ServerPhysicsWorld(true, boxes, List.of(), false, e -> {});
    LegacySweptScene scene = new LegacySweptScene(boxes);

    Vec origin = new Vec(0.0, 1.0, 0.0);
    Vec[] diagonalDeltas = {
      new Vec(5.0, 0.0, 5.0),
      new Vec(-5.0, 2.5, 0.0),
      new Vec(4.0, 2.5, -5.0),
      new Vec(5.0, 0.2, 5.0)
    };
    String[] labels = {"XZ_knockback", "XY_knockback_vz0", "XYZ_knockback", "XYZ_upward_knockback"};

    int rawBvhTunnels = 0;
    for (int i = 0; i < diagonalDeltas.length; i++) {
      Vec delta = diagonalDeltas[i];
      Vec target = origin.add(delta);
      Hit scalar = SweptColliderCCD.first(origin, delta, HULL, boxes);
      check(scalar != null, labels[i] + " must hit obstacle in scalar reference");
      if (i == 0) {
        check(scalar.id() == 1, "XZ minimal repro expected box id=1, got " + scalar.id());
        check(
            Double.doubleToLongBits(scalar.t()) == Double.doubleToLongBits(0.6),
            "XZ minimal repro expected t=0.6, got " + scalar.t());
      }

      Hit guardExplicit = L096_SahBvhMultiAxisGuard.firstHit(scene, boxes, origin, delta, HULL);
      Hit guardSceneOnly = L096_SahBvhMultiAxisGuard.firstHit(scene, origin, delta, HULL);
      assertHitsBitIdentical(scalar, guardExplicit, labels[i] + "/guardExplicit");
      assertHitsBitIdentical(scalar, guardSceneOnly, labels[i] + "/guardSceneOnly");

      boolean worldBlocked = world.blocked(origin, target);
      Hit rawBvh = scene.first(origin, delta, HULL);
      if (!worldBlocked || rawBvh == null) {
        rawBvhTunnels++;
      }
      if (strictBvh) {
        check(worldBlocked, labels[i] + " strict-bvh expected ServerPhysicsWorld.blocked == true");
        assertHitsBitIdentical(scalar, rawBvh, labels[i] + "/strictRawBvh");
      }
    }

    boolean healthy = L096_SahBvhMultiAxisGuard.probeSahBvhMultiAxisHealth();
    check(
        healthy == (rawBvhTunnels == 0),
        "probeSahBvhMultiAxisHealth(" + healthy + ") must match rawBvhTunnels=" + rawBvhTunnels);
    System.out.println(
        "18-box diagonal knockback check OK: guardedTunnels=0, rawBvhTunnels=" + rawBvhTunnels);
  }

  // -------------------------------------------------------------------------
  // 2. Single-axis controls (+X, -X, +Y, -Y, +Z, -Z)
  // -------------------------------------------------------------------------

  private static void verifySingleAxisControls() {
    List<Box> boxes = new ArrayList<>(18);
    boxes.add(new Box(1, new Vec(2.0, 0.0, -1.0), new Vec(3.0, 2.0, 1.0)));
    boxes.add(new Box(2, new Vec(-3.0, 0.0, -1.0), new Vec(-2.0, 2.0, 1.0)));
    boxes.add(new Box(3, new Vec(-1.0, 3.0, -1.0), new Vec(1.0, 4.0, 1.0)));
    boxes.add(new Box(4, new Vec(-1.0, -2.0, -1.0), new Vec(1.0, -1.0, 1.0)));
    boxes.add(new Box(5, new Vec(-1.0, 0.0, 2.0), new Vec(1.0, 2.0, 3.0)));
    boxes.add(new Box(6, new Vec(-1.0, 0.0, -3.0), new Vec(1.0, 2.0, -2.0)));
    for (int i = 0; i < 12; i++) {
      double x = 20.0 + i * 3.0;
      boxes.add(new Box(7 + i, new Vec(x, 0.0, 20.0), new Vec(x + 1.0, 2.0, 21.0)));
    }
    ServerPhysicsWorld world = new ServerPhysicsWorld(true, boxes, List.of(), false, e -> {});
    LegacySweptScene scene = new LegacySweptScene(boxes);

    Vec origin = new Vec(0.0, 1.0, 0.0);
    Vec[] singleDeltas = {
      new Vec(5.0, 0.0, 0.0),
      new Vec(-5.0, 0.0, 0.0),
      new Vec(0.0, 5.0, 0.0),
      new Vec(0.0, -5.0, 0.0),
      new Vec(0.0, 0.0, 5.0),
      new Vec(0.0, 0.0, -5.0)
    };
    for (int i = 0; i < singleDeltas.length; i++) {
      Vec delta = singleDeltas[i];
      check(L096_SahBvhMultiAxisGuard.isSingleAxis(delta), "expected single-axis delta " + i);
      Hit scalar = SweptColliderCCD.first(origin, delta, HULL, boxes);
      Hit rawBvh = scene.first(origin, delta, HULL);
      Hit guardHit = L096_SahBvhMultiAxisGuard.firstHit(scene, boxes, origin, delta, HULL);
      check(scalar != null, "single-axis control must hit " + i);
      check(world.blocked(origin, origin.add(delta)), "single-axis world.blocked must be true " + i);
      assertHitsBitIdentical(scalar, rawBvh, "singleAxis/rawBvh/" + i);
      assertHitsBitIdentical(scalar, guardHit, "singleAxis/guard/" + i);
    }
  }

  // -------------------------------------------------------------------------
  // 3. Reused SahBvh.Workspace consecutive queries (no stale axisEntry leak)
  // -------------------------------------------------------------------------

  private static void verifyWorkspaceReuseConsecutiveQueries(boolean strictBvh) {
    List<Box> boxes = buildEighteenBoxArena();
    LegacySweptScene scene = new LegacySweptScene(boxes);
    SahBvh.Workspace sharedWorkspace = scene.workspace();

    Vec[] origins = {
      new Vec(0.0, 1.0, 0.0),
      new Vec(0.0, 1.0, 0.0),
      new Vec(0.0, 1.0, 0.0),
      new Vec(3.5, 1.0, 3.5),
      new Vec(0.0, 1.0, 3.7),
      new Vec(0.0, 1.0, 0.0)
    };
    Vec[] deltas = {
      new Vec(5.0, 0.0, 5.0),
      new Vec(-5.0, 2.5, 0.0),
      new Vec(4.0, 2.5, -5.0),
      new Vec(0.0, 0.0, 0.0),
      new Vec(5.0, 0.0, 0.0),
      new Vec(5.0, 0.0, 5.0)
    };

    for (int i = 0; i < origins.length; i++) {
      Hit scalar = SweptColliderCCD.first(origins[i], deltas[i], HULL, boxes);
      Hit guardExplicit =
          L096_SahBvhMultiAxisGuard.firstHit(scene, boxes, origins[i], deltas[i], HULL);
      Hit guardSceneOnly = L096_SahBvhMultiAxisGuard.firstHit(scene, origins[i], deltas[i], HULL);
      assertHitsBitIdentical(scalar, guardExplicit, "reuse/guardExplicit/" + i);
      assertHitsBitIdentical(scalar, guardSceneOnly, "reuse/guardSceneOnly/" + i);
      if (strictBvh) {
        Hit raw = scene.first(origins[i], deltas[i], HULL, sharedWorkspace);
        assertHitsBitIdentical(scalar, raw, "reuse/strictRaw/" + i);
      }
    }

    // Verify packed double[] entryMultiAxis helper directly against Bounds3.entryTime.
    Bounds3 targetBox = new Bounds3(new Vec3(3.2, 0.0, 3.2), new Vec3(4.2, 3.0, 4.2));
    double[] packed = {3.2, 4.2, 0.0, 3.0, 3.2, 4.2, 0.0, 0.0};
    Sweep[] sweeps = {
      new Sweep(new Vec3(0.0, 1.0, 0.0), new Vec3(5.0, 0.0, 5.0), new Vec3(0.2, 0.35, 0.2), 1.0),
      new Sweep(new Vec3(0.0, 1.0, 3.7), new Vec3(5.0, 0.5, 0.0), new Vec3(0.2, 0.35, 0.2), 1.0),
      new Sweep(new Vec3(0.0, 1.0, 9.0), new Vec3(5.0, 0.5, 0.0), new Vec3(0.2, 0.35, 0.2), 1.0),
      new Sweep(new Vec3(3.7, 1.0, 3.7), new Vec3(0.0, 0.0, 0.0), new Vec3(0.2, 0.35, 0.2), 1.0)
    };
    for (int i = 0; i < sweeps.length; i++) {
      Sweep sw = sweeps[i];
      double expected = targetBox.entryTime(sw, sw.duration());
      double actualPacked =
          L096_SahBvhMultiAxisGuard.entryMultiAxis(
              packed,
              0,
              sw.origin().x(),
              sw.origin().y(),
              sw.origin().z(),
              sw.halfExtent().x(),
              sw.halfExtent().y(),
              sw.halfExtent().z(),
              sw.velocity().x(),
              sw.velocity().y(),
              sw.velocity().z(),
              sw.duration());
      double actualObj = L096_SahBvhMultiAxisGuard.entryMultiAxis(targetBox, sw, sw.duration());
      check(
          Double.doubleToLongBits(expected) == Double.doubleToLongBits(actualPacked),
          "packed entryMultiAxis mismatch at " + i + ": " + expected + " vs " + actualPacked);
      check(
          Double.doubleToLongBits(expected) == Double.doubleToLongBits(actualObj),
          "Bounds3 entryMultiAxis mismatch at " + i + ": " + expected + " vs " + actualObj);
    }
  }

  // -------------------------------------------------------------------------
  // 4. dc6214167 cross-zero huge coordinate overflow scaling parity
  // -------------------------------------------------------------------------

  private static void verifyOverflowScalingParity() {
    Bounds3 hugeBox =
        new Bounds3(new Vec3(1.0e308, -1.0, 1.0e308), new Vec3(1.5e308, 1.0, 1.5e308));
    Sweep[] finiteParitySweeps = {
      new Sweep(
          new Vec3(-1.0e308, 0.0, -1.0e308),
          new Vec3(1.5e308, 0.0, 1.5e308),
          new Vec3(1.0, 0.5, 1.0),
          2.0),
      new Sweep(
          new Vec3(-1.0e308, 0.0, 1.2e308),
          new Vec3(1.5e308, 0.25, 0.0),
          new Vec3(1.0, 0.5, 1.0),
          2.0)
    };
    for (int i = 0; i < finiteParitySweeps.length; i++) {
      Sweep sw = finiteParitySweeps[i];
      double expected = hugeBox.entryTime(sw, sw.duration());
      double actual = L096_SahBvhMultiAxisGuard.entryMultiAxis(hugeBox, sw, sw.duration());
      check(!Double.isNaN(actual), "overflow sweep produced NaN at " + i);
      check(
          Double.doubleToLongBits(expected) == Double.doubleToLongBits(actual),
          "dc6214167 overflow parity mismatch at " + i + ": " + expected + " vs " + actual);
    }
    double finiteHit =
        L096_SahBvhMultiAxisGuard.entryMultiAxis(hugeBox, finiteParitySweeps[0], 2.0);
    check(
        Double.isFinite(finiteHit) && finiteHit > 1.0 && finiteHit < 2.0,
        "expected finite cross-zero overflow hit in (1,2), got " + finiteHit);

    // Subnormal velocity across huge cross-zero gap: scaledSpeed underflows to 0.0 -> must miss (+Infinity).
    Sweep subnormalMiss =
        new Sweep(
            new Vec3(-1.0e308, 0.0, -1.0e308),
            new Vec3(Double.MIN_VALUE, 0.0, Double.MIN_VALUE),
            new Vec3(1.0, 0.5, 1.0),
            1.0);
    double subnormalEntry = L096_SahBvhMultiAxisGuard.entryMultiAxis(hugeBox, subnormalMiss, 1.0);
    check(
        subnormalEntry == Double.POSITIVE_INFINITY,
        "expected +Infinity for unreachable subnormal cross-zero sweep, got " + subnormalEntry);
    Box hugeCcdBox = new Box(99, new Vec(1.0e308, -1.0, 1.0e308), new Vec(1.5e308, 1.0, 1.5e308));
    Hit scalarSubnormal =
        SweptColliderCCD.first(
            new Vec(-1.0e308, 0.0, -1.0e308),
            new Vec(Double.MIN_VALUE, 0.0, Double.MIN_VALUE),
            new Vec(1.0, 0.5, 1.0),
            List.of(hugeCcdBox));
    check(scalarSubnormal == null, "scalar CCD must also miss subnormal cross-zero sweep");
  }

  // -------------------------------------------------------------------------
  // 5. 200-concurrency x 120-tick random-direction sweeps bit-for-bit parity
  // -------------------------------------------------------------------------

  private static List<Box> buildStressScene() {
    List<Box> boxes = new ArrayList<>(48);
    int id = 1;
    for (int gx = 0; gx < 4; gx++) {
      for (int gz = 0; gz < 4; gz++) {
        double x = gx * 6.0;
        double z = gz * 6.0;
        boxes.add(new Box(id++, new Vec(x, 0.0, z), new Vec(x + 1.8, 3.0, z + 1.8)));
      }
    }
    for (int w = 0; w < 16; w++) {
      double wx = 3.0 + w * 2.5;
      boxes.add(new Box(id++, new Vec(wx, 0.0, -2.0), new Vec(wx + 0.05, 4.0, 30.0)));
    }
    for (int t = 0; t < 16; t++) {
      double tz = t * 2.0;
      boxes.add(new Box(id++, new Vec(-4.0, 0.0, tz), new Vec(-3.0, 3.0, tz + 1.2)));
    }
    return List.copyOf(boxes);
  }

  private static void verifyConcurrent200x120BitParity(boolean strictBvh) throws Exception {
    List<Box> boxes = buildStressScene();
    LegacySweptScene scene = new LegacySweptScene(boxes);
    ExecutorService pool = Executors.newFixedThreadPool(8);
    AtomicInteger hitCount = new AtomicInteger();
    AtomicInteger nanCount = new AtomicInteger();
    AtomicInteger tunnelCount = new AtomicInteger();
    try {
      List<Future<Void>> futures = new ArrayList<>(CONCURRENCY);
      for (int worker = 0; worker < CONCURRENCY; worker++) {
        int seed = 96_000 + worker;
        futures.add(
            pool.submit(
                () -> {
                  runWorker(scene, boxes, seed, strictBvh, hitCount, nanCount, tunnelCount);
                  return null;
                }));
      }
      for (Future<Void> future : futures) {
        future.get(60, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }
    check(hitCount.get() > 0, "expected non-zero hits in 200x120 concurrent stress");
    check(nanCount.get() == 0, "expected NaN=0, got " + nanCount.get());
    check(tunnelCount.get() == 0, "expected tunneling=0, got " + tunnelCount.get());
    System.out.println(
        "200x120 concurrent multi-axis parity OK: totalSweeps="
            + (CONCURRENCY * TICKS)
            + ", hits="
            + hitCount.get()
            + ", NaN=0, tunneling=0");
  }

  private static void runWorker(
      LegacySweptScene scene,
      List<Box> boxes,
      int seed,
      boolean strictBvh,
      AtomicInteger hitCount,
      AtomicInteger nanCount,
      AtomicInteger tunnelCount) {
    SplittableRandom rng = new SplittableRandom(seed);
    SahBvh.Workspace strictWs = strictBvh ? scene.workspace() : null;
    try {
      for (int tick = 0; tick < TICKS; tick++) {
        Vec origin = new Vec(rng.nextDouble(-5.0, 32.0), 1.0, rng.nextDouble(-1.0, 28.0));
        Vec delta = nextStressDelta(rng, tick);
        Hit scalar = SweptColliderCCD.first(origin, delta, HULL, boxes);
        Hit guardExplicit = L096_SahBvhMultiAxisGuard.firstHit(scene, boxes, origin, delta, HULL);
        Hit guardSceneOnly = L096_SahBvhMultiAxisGuard.firstHit(scene, origin, delta, HULL);
        assertHitsBitIdentical(scalar, guardExplicit, "200x120/guardExplicit", nanCount);
        assertHitsBitIdentical(scalar, guardSceneOnly, "200x120/guardSceneOnly", nanCount);
        if (strictBvh) {
          Hit raw = scene.first(origin, delta, HULL, strictWs);
          assertHitsBitIdentical(scalar, raw, "200x120/strictRaw", nanCount);
        }
        if (guardExplicit != null) {
          hitCount.incrementAndGet();
        } else if (scalar != null) {
          tunnelCount.incrementAndGet();
        }
      }
    } finally {
      L096_SahBvhMultiAxisGuard.clearThreadWorkspaces();
    }
  }

  private static Vec nextStressDelta(SplittableRandom rng, int tick) {
    int mode = tick % 6;
    if (mode == 0) {
      return new Vec(6.0, 0.0, 0.0);
    }
    if (mode == 1) {
      return new Vec(rng.nextDouble(-4.0, 4.0), 0.0, rng.nextDouble(-4.0, 4.0));
    }
    if (mode == 2) {
      return new Vec(rng.nextDouble(-4.0, 4.0), rng.nextDouble(-0.5, 0.5), 0.0);
    }
    if (mode == 3) {
      return Vec.ZERO;
    }
    return new Vec(
        rng.nextDouble(-4.0, 4.0), rng.nextDouble(-0.5, 0.5), rng.nextDouble(-4.0, 4.0));
  }

  private static void assertHitsBitIdentical(Hit expected, Hit actual, String label) {
    assertHitsBitIdentical(expected, actual, label, null);
  }

  private static void assertHitsBitIdentical(
      Hit expected, Hit actual, String label, AtomicInteger nanCount) {
    if (expected == null && actual == null) {
      return;
    }
    check(
        expected != null && actual != null,
        label + " hit presence mismatch: " + expected + " vs " + actual);
    if (!Double.isFinite(actual.t())
        || !Double.isFinite(actual.normal().x())
        || !Double.isFinite(actual.normal().y())
        || !Double.isFinite(actual.normal().z())) {
      if (nanCount != null) {
        nanCount.incrementAndGet();
      }
      throw new AssertionError(label + " non-finite hit: " + actual);
    }
    check(expected.id() == actual.id(), label + " hit id mismatch: " + expected + " vs " + actual);
    check(
        Double.doubleToLongBits(expected.t()) == Double.doubleToLongBits(actual.t()),
        label + " hit t mismatch: " + expected + " vs " + actual);
    check(
        Double.doubleToLongBits(expected.normal().x())
            == Double.doubleToLongBits(actual.normal().x()),
        label + " normal.x mismatch");
    check(
        Double.doubleToLongBits(expected.normal().y())
            == Double.doubleToLongBits(actual.normal().y()),
        label + " normal.y mismatch");
    check(
        Double.doubleToLongBits(expected.normal().z())
            == Double.doubleToLongBits(actual.normal().z()),
        label + " normal.z mismatch");
  }
}

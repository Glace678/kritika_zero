// 【职责】一套场景核对三层碰撞契约：旧版查询与索引一致、旋转物体首碰、BVH 布局与重入。
// 【运行】无参数按顺序运行全部；legacy、scene、layout 可各自单跑，保留原始断言与回执。

import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import org.jfzr.physics.SweptColliderCCD.Box;
import org.jfzr.physics.SweptColliderCCD.Hit;
import org.jfzr.physics.SweptColliderCCD;
import org.jfzr.physics.Vec;
import org.jfzr.physics.geometry.Bounds3.Sweep;
import org.jfzr.physics.geometry.Bounds3;
import org.jfzr.physics.geometry.Convex.Motion;
import org.jfzr.physics.geometry.Convex;
import org.jfzr.physics.geometry.LegacySweptScene;
import org.jfzr.physics.geometry.SahBvh;
import org.jfzr.physics.geometry.StaticConvexScene;
import org.jfzr.physics.geometry.Vec3;

public final class Phase10GeometryContracts {
  private Phase10GeometryContracts() {}

  public static void main(String[] args) throws Exception {
    if (args.length == 0) {
      legacy();
      scene();
      layout();
      return;
    }
    if (args.length != 1) {
      throw new IllegalArgumentException("Choose legacy, scene or layout");
    }
    switch (args[0]) {
      case "legacy" -> legacy();
      case "scene" -> scene();
      case "layout" -> layout();
      default -> throw new IllegalArgumentException("Unknown geometry contract: " + args[0]);
    }
  }

  private static void legacy() {
    checkBoundaries();
    Random random = new Random(77910);
    for (int scene = 0; scene < 20; scene++) {
      List<Box> boxes = boxes(random);
      LegacySweptScene index = new LegacySweptScene(boxes);
      SahBvh.Workspace workspace = index.workspace();
      for (int query = 0; query < 500; query++) {
        Vec point = position(random, 6);
        Vec move = position(random, 4);
        if (query % 4 == 0) {
          move = new Vec(move.x(), -1e-13, 1e-15);
        }
        check(boxes, index, workspace, point, move, new Vec(.2, .35, .2));
      }
    }
    System.out.println("Phase10GeometryLegacyRegression passed (10,000 seeded + 13 boundary queries)");
  }

  private static List<Box> boxes(Random random) {
    List<Box> boxes = new ArrayList<>();
    for (int obstacle = 0; obstacle < 120; obstacle++) {
      Vec min = position(random, 8);
      Vec max = min.add(new Vec(random.nextDouble() * 2, random.nextDouble() * 2, random.nextDouble() * 2));
      boxes.add(new Box(random.nextInt(50) - 10, min, max));
    }
    return boxes;
  }

  private static Vec position(Random random, double radius) {
    return new Vec(random.nextDouble(-radius, radius), random.nextDouble(-radius, radius),
        random.nextDouble(-radius, radius));
  }

  private static void checkBoundaries() {
    List<Box> boxes = List.of(
        new Box(7, new Vec(0, 0, 0), new Vec(1, 2, 2)),
        new Box(7, new Vec(0, 0, 0), new Vec(2, 1, 2)),
        new Box(6, new Vec(1, 1, 1), new Vec(2, 2, 2)),
        new Box(3, new Vec(1, 1, 1), new Vec(2, 2, 2)));
    LegacySweptScene index = new LegacySweptScene(boxes);
    SahBvh.Workspace workspace = index.workspace();
    check(boxes, index, workspace, new Vec(1.5, 1.5, 1.5), new Vec(1, 1, 0), Vec.ZERO);
    check(boxes, index, workspace, Vec.ZERO, new Vec(-1, -1, 0), Vec.ZERO);
    check(boxes, index, workspace, Vec.ZERO, new Vec(-1, 0, 0), Vec.ZERO);
    check(boxes, index, workspace, new Vec(-1, -1, 0), new Vec(1, 1, 0), Vec.ZERO);
    check(boxes, index, workspace, new Vec(-1, 0, 0), new Vec(1, 0, 0), Vec.ZERO);
    check(boxes, index, workspace, new Vec(-1e-13, 0, 0), new Vec(1e-13, -0.0, 0), Vec.ZERO);
    check(boxes, index, workspace, new Vec(-1e-12, 0, 0), new Vec(1e-12, 0, 0), Vec.ZERO);
    check(boxes, index, workspace, new Vec(1.5, .5, .5), new Vec(-1, 1, 0), new Vec(.5, .5, .5));
    check(boxes, index, workspace, new Vec(-1e-13, .5, .5), new Vec(2e-13, 0, 0), Vec.ZERO);
    check(boxes, index, workspace, new Vec(-1e308, .5, .5), new Vec(1.5e308, 0, 0), Vec.ZERO);

    List<Box> extended = List.of(
        new Box(11, new Vec(1, 0, 0), new Vec(1, 2, 2)),
        new Box(12, new Vec(0, 0, 0), new Vec(1e308, 2, 2)));
    LegacySweptScene extIndex = new LegacySweptScene(extended);
    SahBvh.Workspace extWorkspace = extIndex.workspace();
    check(extended, extIndex, extWorkspace, new Vec(1 - 1e-13, 1, 1), new Vec(2e-13, 0, 0), Vec.ZERO);
    check(extended, extIndex, extWorkspace, new Vec(1, 1, 1), new Vec(1, 0, 0), Vec.ZERO);
    check(extended, extIndex, extWorkspace, new Vec(-1e308, 1, 1), new Vec(1.5e308, 0, 0), Vec.ZERO);
  }

  private static void check(List<Box> boxes, LegacySweptScene index, SahBvh.Workspace workspace,
               Vec origin, Vec move, Vec half) {
    Hit legacy = SweptColliderCCD.first(origin, move, half, boxes);
    Hit accelerated = index.first(origin, move, half, workspace);
    if (!Objects.equals(legacy, accelerated)) {
      throw new AssertionError("legacy mismatch: " + legacy + " / " + accelerated);
    }
  }

  private static void scene() {
    Convex sphere = new Convex.Capsule(Vec3.ZERO, Vec3.ZERO, 1);
    Convex point = new Convex.Box(Vec3.ZERO);
    Convex box = new Convex.Box(new Vec3(1, 1, .5));
    Motion falsePositive = Motion.fixed(sphere, new Vec3(0, .85, .85));
    Motion rotated = new Motion(box, new Vec3(4, 0, 0), Vec3.ZERO, new Vec3(0, 0, 1), Math.PI / 4, 0);
    Motion later = Motion.fixed(sphere, new Vec3(8, 0, 0));
    StaticConvexScene scene = new StaticConvexScene(List.of(falsePositive, later, rotated));
    Motion ray = new Motion(point, new Vec3(-2, 0, 0), new Vec3(20, 0, 0), Vec3.X, 0, 0);
    StaticConvexScene.Contact contact = scene.firstContact(ray, 1, 1e-10, 1e-13, scene.workspace());
    if (!contact.found() || contact.id() != 2) {
      throw new AssertionError("expected rotated box, not nearest narrow-phase miss: " + contact);
    }
    double expected = (6 - Math.sqrt(2) - 1e-10) / 20;
    if (Math.abs(contact.result().time() - expected) >= 1e-9) {
      throw new AssertionError("wrong rotated box TOI: " + contact);
    }
    if (scene.firstContact(ray, .01, 1e-10, 1e-13, scene.workspace()).found()) {
      throw new AssertionError("short ray must miss");
    }
    System.out.println("Phase10GeometrySceneRegression passed");
  }

  // 修复 ±Double.MAX_VALUE 跨零差值溢出后，verifyAxisEdges 中 4 条极值跨零用例由误判 +Infinity 修正为精确命中 2.0，其余 48,060 条逐比特不变。
  private static final String REGULAR_SCENES_LAYOUT =
      "14e61ea95701d99b79d02d8b80463e1e4e30fa40c7928e67267d002f9062d737";
  private static final String INITIAL_LAYOUT =
      "b028ff7542a9bfc15a13b86e7e2a58ffce6d9faa35e7551eb60d5e6c1e0c6408";
  private static final ByteBuffer ONE = ByteBuffer.allocate(Long.BYTES);
  private static final Random RNG = new Random(0x5eedda11);
  private static final double[] EDGE = {
    -Double.MAX_VALUE, -1, -0.0, 0, Double.MIN_VALUE, Double.MIN_NORMAL, 1, Double.MAX_VALUE
  };

  private static void layout() throws Exception {
    MessageDigest digest = MessageDigest.getInstance("SHA-256");
    long samples = 0;
    for (int scene = 0; scene < 80; scene++) {
      List<Bounds3> bounds = new ArrayList<>();
      int size = scene % 8 == 0 ? scene % 5 : 204 + RNG.nextInt(250);
      for (int index = 0; index < size; index++) {
        Vec3 origin = point();
        Vec3 extent =
            index % 7 == 0
                ? Vec3.ZERO
                : new Vec3(4 * RNG.nextDouble(), 4 * RNG.nextDouble(), 4 * RNG.nextDouble());
        bounds.add(new Bounds3(origin, origin.plus(extent)));
      }
      if (!bounds.isEmpty()) {
        bounds.add(bounds.getFirst());
      }
      SahBvh tree = new SahBvh(bounds);
      SahBvh.Workspace work = tree.workspace();
      for (int query = 0; query < 512; query++) {
        Vec3 origin =
            query % 6 == 0 && !bounds.isEmpty() ? bounds.get(query % bounds.size()).min() : point();
        Vec3 speed = new Vec3(component(query), component(query + 1), component(query + 2));
        Vec3 extent =
            query % 7 == 0
                ? Vec3.ZERO
                : new Vec3(RNG.nextDouble(), RNG.nextDouble(), RNG.nextDouble());
        double duration = query % 11 == 0 ? -0.0 : RNG.nextDouble() * 32;
        verify(digest, tree, work, new Sweep(origin, speed, extent, duration), bounds);
        samples++;
      }
    }
    String regularActual = HexFormat.of().formatHex(((MessageDigest) digest.clone()).digest());
    if (samples != 40_960 || !regularActual.equals(REGULAR_SCENES_LAYOUT)) {
      throw new AssertionError(
          "Regular-scene layout fingerprint mismatch: " + samples + " " + regularActual);
    }
    for (double minimum : EDGE) {
      for (double maximum : EDGE) {
        if (minimum > maximum) {
          continue;
        }
        List<Bounds3> bounds =
            List.of(
                new Bounds3(new Vec3(minimum, -0., -1), new Vec3(maximum, 0., 1)),
                new Bounds3(new Vec3(-.25, -0., -1), new Vec3(.25, 0., 1)));
        SahBvh tree = new SahBvh(bounds);
        SahBvh.Workspace work = tree.workspace();
        samples += verifyAxisEdges(digest, tree, work, bounds);
      }
    }

    String actual = HexFormat.of().formatHex(digest.digest());
    if (samples != 48_064 || !actual.equals(INITIAL_LAYOUT)) {
      throw new AssertionError("Baseline layout fingerprint mismatch: " + samples + " " + actual);
    }
    reentrantQueries();
    System.out.printf(
        "{\"layoutCases\":%d,\"orderedSha256\":\"%s\",\"reentrantQueries\":480}%n",
        samples, actual);
  }

  private static int verifyAxisEdges(
      MessageDigest digest, SahBvh tree, SahBvh.Workspace work, List<Bounds3> bounds) {
    int samples = 0;
    for (double origin : EDGE) {
      for (double speed : EDGE) {
        for (double extent : new double[] {0, Double.MIN_VALUE, Double.MAX_VALUE}) {
          verify(
              digest,
              tree,
              work,
              new Sweep(
                  new Vec3(origin, -0., 0),
                  new Vec3(speed, -0., 0),
                  new Vec3(extent, 0, 0),
                  Double.MAX_VALUE),
              bounds);
          samples++;
        }
      }
    }
    return samples;
  }

  private static Vec3 point() {
    return new Vec3(
        RNG.nextDouble() * 24 - 12, RNG.nextDouble() * 24 - 12, RNG.nextDouble() * 24 - 12);
  }

  private static double component(int index) {
    return switch (index % 7) {
      case 0 -> 0;
      case 1 -> -0.;
      case 2 -> Double.MIN_VALUE;
      case 3 -> -Double.MIN_NORMAL;
      default -> RNG.nextDouble() * 4 - 2;
    };
  }

  private static void verify(
      MessageDigest digest, SahBvh tree, SahBvh.Workspace work, Sweep sweep, List<Bounds3> bounds) {
    var hit = tree.nearest(sweep, work);
    var oracle = tree.nearestLinear(sweep);
    if (hit.id() != oracle.id()
        || Double.doubleToRawLongBits(hit.time()) != Double.doubleToRawLongBits(oracle.time())) {
      throw new AssertionError("nearest mismatch: " + hit + " versus " + oracle);
    }
    update(digest, hit.id());
    update(digest, Double.doubleToRawLongBits(hit.time()));
    update(digest, hit.nodeTests());
    update(digest, hit.primitiveTests());
    List<Integer> visits = new ArrayList<>();
    tree.visitCandidates(sweep, work, visits::add);
    var oracleIds = new ArrayList<Integer>();
    for (int id = 0; id < bounds.size(); id++) {
      if (bounds.get(id).entryTime(sweep, sweep.duration()) <= sweep.duration()) {
        oracleIds.add(id);
      }
    }
    if (!visits.stream().sorted().toList().equals(oracleIds)) {
      throw new AssertionError("visitor mismatch");
    }
    update(digest, visits.size());
    for (int id : visits) {
      update(digest, id);
    }
  }

  private static void update(MessageDigest digest, long value) {
    ONE.clear();
    ONE.putLong(value);
    digest.update(ONE.array());
  }

  private static void reentrantQueries() throws Exception {
    List<Bounds3> boxes = new ArrayList<>();
    int count = 160;
    for (int id = 0; id < count; id++) {
      double x = id * 2;
      boxes.add(new Bounds3(new Vec3(x, -1, -1), new Vec3(x + 1, 1, 1)));
    }
    SahBvh tree = new SahBvh(boxes);
    Sweep forward = new Sweep(new Vec3(-1, 0, 0), Vec3.X, Vec3.ZERO, 400);
    Sweep backward = new Sweep(new Vec3(320, 0, 0), Vec3.X.times(-1), Vec3.ZERO, 400);

    Callable<String> scenario =
        () -> {
          var outer = tree.workspace();
          var inner = tree.workspace();
          var visited = new ArrayList<Integer>();
          var nested = new ArrayList<SahBvh.Hit>();
          var expected = tree.nearest(backward, inner);
          if (expected.id() != count - 1 || expected.time() != 1) {
            throw new AssertionError(expected);
          }
          tree.visitCandidates(
              forward,
              outer,
              id -> {
                visited.add(id);
                nested.add(tree.nearest(backward, inner));
              });
          if (visited.size() != count || nested.size() != count) {
            throw new AssertionError("wrong candidate count");
          }
          List<Integer> sorted = visited.stream().sorted().toList();
          for (int id = 0; id < count; id++) {
            if (sorted.get(id) != id || !nested.get(id).equals(expected)) {
              throw new AssertionError("nested workspace traversal differed at " + id);
            }
          }
          return visited.size() + " " + nested.size() + " " + expected + " ordered=" + visited;
        };
    try (var threads = Executors.newFixedThreadPool(2)) {
      var first = threads.submit(scenario);
      var second = threads.submit(scenario);
      String expected = scenario.call();
      if (!first.get().equals(expected) || !second.get().equals(expected)) {
        throw new AssertionError("independent concurrent workspaces differ");
      }
    }
  }
}

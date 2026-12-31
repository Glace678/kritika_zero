import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import org.jfzr.physics.geometry.Bounds3;
import org.jfzr.physics.geometry.Bounds3.Sweep;
import org.jfzr.physics.geometry.SahBvh;
import org.jfzr.physics.geometry.Vec3;

/**
 * Check a packed query against an independent slab scan and the pre-packing traversal order.
 * Positions use metres and times seconds. Include signed zero, empty scenes, duplicate boxes,
 * extreme finite bounds and nested read-only queries. Never share workspace across callers. The
 * regular-scene digest matches the pre-packing tree bit-for-bit; the combined digest was updated
 * after enabling 0.25 anti-overflow scaling for +/-Double.MAX_VALUE EDGE slabs.
 */
public final class Phase10GeometryLayoutRegression {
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

  public static void main(String[] args) throws Exception {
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

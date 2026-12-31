import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Random;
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

/** Actual legacy authority entry point versus indexed adapter, with strict record equality. */
public final class Phase10GeometryLegacyRegression {
    private static final Vec WORLD_HULL = new Vec(0.2, 0.35, 0.2);

    private Phase10GeometryLegacyRegression() {
    }

    public static void main(String[] args) {
        checkBoundaries();
        checkMultiAxisSixteenObstaclesAndWorkspaceReuse();
        checkExtremeMultiAxisScaling();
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
        System.out.println("Phase10GeometryLegacyRegression passed (10,000 seeded + boundary + multi-axis queries)");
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

    private static void checkMultiAxisSixteenObstaclesAndWorkspaceReuse() {
        List<Box> obstacles = new ArrayList<>();
        obstacles.add(new Box(1, new Vec(5.0, 0.0, 5.0), new Vec(6.0, 2.0, 6.0)));
        for (int id = 2; id <= 16; id++) {
            double base = id * 20.0;
            obstacles.add(new Box(id, new Vec(base, 0.0, base), new Vec(base + 1.0, 2.0, base + 1.0)));
        }
        LegacySweptScene scene = new LegacySweptScene(obstacles);
        SahBvh.Workspace workspace = scene.workspace();
        ServerPhysicsWorld world = new ServerPhysicsWorld(true, obstacles, List.of(), false, ignored -> {});

        // 1) 起点在 Z 范围外的多轴对角扫掠（复用同一 workspace）
        Hit diagonal = checkWithWorld(obstacles, scene, workspace, world,
                new Vec(0.0, 1.0, 0.0), new Vec(10.0, 0.0, 10.0));
        if (diagonal == null || diagonal.id() != 1 || Math.abs(diagonal.t() - 0.48) > 1e-12) {
            throw new AssertionError("multi-axis diagonal hit mismatch: " + diagonal);
        }
        // 2) 连续复用同一 workspace：先远距未命中/晚命中，再立刻查早命中与初始重叠，确认无脏状态残留
        checkWithWorld(obstacles, scene, workspace, world, new Vec(-5.0, 1.0, -5.0), new Vec(2.0, 0.5, 2.0));
        checkWithWorld(obstacles, scene, workspace, world, new Vec(0.0, 1.0, 0.0), new Vec(10.0, 0.2, 10.0));
        checkWithWorld(obstacles, scene, workspace, world, new Vec(5.5, 1.0, 5.5), new Vec(1.0, 0.5, 1.0));
        // 3) 单轴对照组与无遮挡轨迹
        checkWithWorld(obstacles, scene, workspace, world, new Vec(0.0, 1.0, 5.5), new Vec(10.0, 0.0, 0.0));
        checkWithWorld(obstacles, scene, workspace, world, new Vec(5.5, 1.0, 0.0), new Vec(0.0, 0.0, 10.0));
        checkWithWorld(obstacles, scene, workspace, world, new Vec(0.0, 1.0, -5.0), new Vec(10.0, 0.0, -2.0));
        // 4) velocityZ == 0 且起点恰好在 Z 边界上
        checkWithWorld(obstacles, scene, workspace, world, new Vec(0.0, 1.0, 5.0), new Vec(10.0, 0.1, 0.0));
        checkWithWorld(obstacles, scene, workspace, world, new Vec(0.0, 1.0, 4.8), new Vec(10.0, 0.1, 0.0));
        // 5) 零长度位移 delta = Vec.ZERO（重叠与非重叠）
        checkWithWorld(obstacles, scene, workspace, world, new Vec(5.5, 1.0, 5.5), Vec.ZERO);
        checkWithWorld(obstacles, scene, workspace, world, new Vec(0.0, 1.0, 0.0), Vec.ZERO);
    }

    private static void checkExtremeMultiAxisScaling() {
        List<Bounds3> boxes = List.of(
                new Bounds3(new Vec3(1e308 - 1e306, -1.0, 1e308 - 1e306), new Vec3(1e308, 1.0, 1e308)));
        SahBvh bvh = new SahBvh(boxes);
        SahBvh.Workspace work = bvh.workspace();
        Sweep sweep = new Sweep(new Vec3(-1e308, 0.0, -1e308), new Vec3(1e308, 1e-6, 1e308), Vec3.ZERO, 3.0);
        SahBvh.Hit hit = bvh.nearest(sweep, work);
        SahBvh.Hit oracle = bvh.nearestLinear(sweep);
        if (!hit.found() || hit.id() != oracle.id()
                || Double.doubleToRawLongBits(hit.time()) != Double.doubleToRawLongBits(oracle.time())) {
            throw new AssertionError("extreme multi-axis mismatch: " + hit + " vs " + oracle);
        }
    }

    private static Hit checkWithWorld(List<Box> boxes, LegacySweptScene scene, SahBvh.Workspace workspace,
                                      ServerPhysicsWorld world, Vec origin, Vec move) {
        Hit legacy = SweptColliderCCD.first(origin, move, WORLD_HULL, boxes);
        Hit accelerated = scene.first(origin, move, WORLD_HULL, workspace);
        if (!Objects.equals(legacy, accelerated)) {
            throw new AssertionError("scene mismatch: " + legacy + " / " + accelerated);
        }
        boolean blocked = world.blocked(origin, origin.add(move));
        if (blocked != (legacy != null)) {
            throw new AssertionError("world.blocked mismatch: blocked=" + blocked + " legacy=" + legacy);
        }
        return accelerated;
    }

    private static void check(List<Box> boxes, LegacySweptScene index, SahBvh.Workspace workspace,
                              Vec origin, Vec move, Vec half) {
        Hit legacy = SweptColliderCCD.first(origin, move, half, boxes);
        Hit accelerated = index.first(origin, move, half, workspace);
        if (!Objects.equals(legacy, accelerated)) {
            throw new AssertionError("legacy mismatch: " + legacy + " / " + accelerated);
        }
    }
}

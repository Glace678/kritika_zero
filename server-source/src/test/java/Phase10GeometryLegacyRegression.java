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
    private Phase10GeometryLegacyRegression() {
    }

    public static void main(String[] args) {
        checkBoundaries();
        checkServerPhysicsWorldDiagonalParity();
        checkWorkspaceReuseNoPoisoning();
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
        System.out.println("Phase10GeometryLegacyRegression passed (10,000 seeded + 13 boundary + 16-obstacle diagonal & workspace reuse queries)");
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

    private static void checkServerPhysicsWorldDiagonalParity() {
        List<Box> fifteenObstacles = wallWithDistantBoxes(15);
        List<Box> sixteenObstacles = wallWithDistantBoxes(16);
        ServerPhysicsWorld scalarWorld = new ServerPhysicsWorld(true, fifteenObstacles, List.of(), false, e -> {});
        ServerPhysicsWorld bvhWorld = new ServerPhysicsWorld(true, sixteenObstacles, List.of(), false, e -> {});

        Vec origin = Vec.ZERO;
        // XZ horizontal diagonal, 3D diagonal, and +X single-axis must all hit wall id=100
        assertWorldMoveParity(scalarWorld, bvhWorld, 1, origin, new Vec(10, 0, 10), true, 100);
        assertWorldMoveParity(scalarWorld, bvhWorld, 2, origin, new Vec(10, 1, 10), true, 100);
        assertWorldMoveParity(scalarWorld, bvhWorld, 3, origin, new Vec(10, 0, 0), true, 100);
        // Open-space +Z single-axis and open-space diagonal must not be falsely blocked
        assertWorldMoveParity(scalarWorld, bvhWorld, 4, origin, new Vec(0, 0, 10), false, -1);
        assertWorldMoveParity(scalarWorld, bvhWorld, 5, origin, new Vec(-5, 0, 5), false, -1);
    }

    private static List<Box> wallWithDistantBoxes(int totalCount) {
        List<Box> list = new ArrayList<>(totalCount);
        list.add(new Box(100, new Vec(4, -5, -5), new Vec(5, 5, 20)));
        for (int i = 1; i < totalCount; i++) {
            double x = 100.0 + i * 10.0;
            list.add(new Box(200 + i, new Vec(x, 0, 0), new Vec(x + 1, 2, 2)));
        }
        return list;
    }

    private static void assertWorldMoveParity(
            ServerPhysicsWorld scalarWorld, ServerPhysicsWorld bvhWorld,
            int actorId, Vec origin, Vec target, boolean expectBlocked, int expectedHitId) {
        boolean scalarBlocked = scalarWorld.blocked(origin, target);
        boolean bvhBlocked = bvhWorld.blocked(origin, target);
        if (scalarBlocked != expectBlocked || bvhBlocked != expectBlocked) {
            throw new AssertionError("blocked mismatch for target=" + target
                    + " scalar=" + scalarBlocked + " bvh=" + bvhBlocked + " expected=" + expectBlocked);
        }
        scalarWorld.observe(actorId, "test_map", origin, 1_000_000L);
        bvhWorld.observe(actorId, "test_map", origin, 1_000_000L);
        ServerPhysicsWorld.Response scalarResp = scalarWorld.observe(actorId, "test_map", target, 2_000_000L);
        ServerPhysicsWorld.Response bvhResp = bvhWorld.observe(actorId, "test_map", target, 2_000_000L);
        if (!Objects.equals(scalarResp, bvhResp)) {
            throw new AssertionError("observe parity mismatch for target=" + target
                    + " scalar=" + scalarResp + " bvh=" + bvhResp);
        }
        if (bvhResp.hit() != expectedHitId) {
            throw new AssertionError("unexpected hit id for target=" + target
                    + " actual=" + bvhResp.hit() + " expected=" + expectedHitId);
        }
        if (expectBlocked && bvhResp.position().x() >= 4.0) {
            throw new AssertionError("tunnelled past wall x=4.0: " + bvhResp.position());
        }
    }

    private static void checkWorkspaceReuseNoPoisoning() {
        List<Bounds3> boxes = List.of(
                new Bounds3(new Vec3(4, -2, -2), new Vec3(5, 2, 10)),
                new Bounds3(new Vec3(-6, -2, 4), new Vec3(-4, 2, 6)),
                new Bounds3(new Vec3(2, 3, 2), new Vec3(4, 5, 4)),
                new Bounds3(new Vec3(10, -1, 10), new Vec3(12, 1, 12)));
        SahBvh bvh = new SahBvh(boxes);
        SahBvh.Workspace shared = bvh.workspace();
        List<Sweep> sweeps = List.of(
                new Sweep(new Vec3(0, 0, 0), new Vec3(10, 0, 10), new Vec3(0.2, 0.35, 0.2), 1.0),
                new Sweep(new Vec3(0, 0, 0), new Vec3(10, 1, 0), new Vec3(0.2, 0.35, 0.2), 1.0),
                new Sweep(new Vec3(0, 0, 0), new Vec3(-10, 0, 10), new Vec3(0.2, 0.35, 0.2), 1.0),
                new Sweep(new Vec3(0, 0, 0), new Vec3(0, 0, 10), new Vec3(0.2, 0.35, 0.2), 1.0),
                new Sweep(new Vec3(0, 0, 0), new Vec3(5, 6, 5), new Vec3(0.2, 0.35, 0.2), 1.0),
                new Sweep(new Vec3(0, 0, 0), new Vec3(10, 0, 10), new Vec3(0.2, 0.35, 0.2), 1.0));
        for (Sweep sweep : sweeps) {
            SahBvh.Hit reusedHit = bvh.nearest(sweep, shared);
            SahBvh.Hit freshHit = bvh.nearest(sweep, bvh.workspace());
            SahBvh.Hit linearHit = bvh.nearestLinear(sweep);
            if (reusedHit.id() != linearHit.id()
                    || Double.doubleToRawLongBits(reusedHit.time()) != Double.doubleToRawLongBits(linearHit.time())
                    || reusedHit.id() != freshHit.id()
                    || Double.doubleToRawLongBits(reusedHit.time()) != Double.doubleToRawLongBits(freshHit.time())) {
                throw new AssertionError("workspace reuse mismatch: reused=" + reusedHit
                        + " fresh=" + freshHit + " linear=" + linearHit);
            }
        }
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

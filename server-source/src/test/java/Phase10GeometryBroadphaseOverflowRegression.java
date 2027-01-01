import java.util.ArrayList;
import java.util.List;
import org.jfzr.physics.geometry.Bounds3;
import org.jfzr.physics.geometry.Bounds3.Sweep;
import org.jfzr.physics.geometry.Convex;
import org.jfzr.physics.geometry.Convex.Motion;
import org.jfzr.physics.geometry.SahBvh;
import org.jfzr.physics.geometry.StaticConvexScene;
import org.jfzr.physics.geometry.Vec3;

/**
 * Adversarial regression for opposite-sign large-coordinate broad-phase overflow,
 * subnormal velocity scaling, and StaticConvexScene huge-radius linear fallback.
 */
public final class Phase10GeometryBroadphaseOverflowRegression {
    private Phase10GeometryBroadphaseOverflowRegression() {
    }

    public static void main(String[] args) {
        verifyProbe6WallTunneling();
        verifySingleAndMultiAxisOppositeSignSweeps();
        verifySubnormalVelocityBoundary();
        verifyStaticSceneHugeRadiusFallback();
        System.out.println("Phase10GeometryBroadphaseOverflowRegression passed");
    }

    private static void verifyProbe6WallTunneling() {
        List<Bounds3> boxes = List.of(
                new Bounds3(new Vec3(1e308 - 1e306, -1, -1), new Vec3(1e308, 1, 1)));
        Sweep sweep = new Sweep(new Vec3(-1e308, 0, 0), new Vec3(1e308, 0, 0), Vec3.ZERO, 3.0);
        double entry = boxes.getFirst().entryTime(sweep, 3.0);
        if (!Double.isFinite(entry) || entry < 1.9 || entry > 2.1) {
            throw new AssertionError("probe6 Bounds3.entryTime missed or out of range: " + entry);
        }
        assertBvhMatchesOracle(boxes, sweep, true, 0);

        List<Bounds3> centeredBoxes = List.of(
                new Bounds3(new Vec3(1e308 - 1.0, -1, -1), new Vec3(1e308 + 1.0, 1, 1)));
        double centeredEntry = centeredBoxes.getFirst().entryTime(sweep, 3.0);
        if (!Double.isFinite(centeredEntry) || centeredEntry < 1.9 || centeredEntry > 2.1) {
            throw new AssertionError("probe6 centered entryTime out of range: " + centeredEntry);
        }
        assertBvhMatchesOracle(centeredBoxes, sweep, true, 0);

        Convex unitBox = new Convex.Box(new Vec3(1, 1, 1));
        Convex point = new Convex.Box(Vec3.ZERO);
        StaticConvexScene scene = new StaticConvexScene(
                List.of(Motion.fixed(unitBox, new Vec3(1e308, 0, 0))));
        Motion mover = new Motion(
                point, new Vec3(-1e308, 0, 0), new Vec3(1e308, 0, 0), Vec3.X, 0, 0);
        StaticConvexScene.Contact contact =
                scene.firstContact(mover, 3.0, 1e-6, 1e-9, scene.workspace());
        if (!contact.found() || contact.id() != 0) {
            throw new AssertionError("probe6 StaticConvexScene missed contact: " + contact);
        }
    }

    private static void verifySingleAndMultiAxisOppositeSignSweeps() {
        List<Bounds3> positiveTarget = List.of(
                new Bounds3(new Vec3(1e308 - 1e306, -1, -1), new Vec3(1e308, 1, 1)));
        Sweep singleAxis = new Sweep(
                new Vec3(-1e308, 0, 0), new Vec3(1e308, 0, 0), Vec3.ZERO, 3.0);
        Sweep multiAxis = new Sweep(
                new Vec3(-1e308, 0, 0), new Vec3(1e308, 1e-6, 0), Vec3.ZERO, 3.0);
        assertBvhMatchesOracle(positiveTarget, singleAxis, true, 0);
        assertBvhMatchesOracle(positiveTarget, multiAxis, true, 0);

        List<Bounds3> negativeTarget = List.of(
                new Bounds3(new Vec3(-1e308, -1, -1), new Vec3(-1e308 + 1e306, 1, 1)));
        Sweep negSingle = new Sweep(
                new Vec3(1e308, 0, 0), new Vec3(-1e308, 0, 0), Vec3.ZERO, 3.0);
        Sweep negMulti = new Sweep(
                new Vec3(1e308, 0, 0), new Vec3(-1e308, -1e-6, 1e-6), Vec3.ZERO, 3.0);
        assertBvhMatchesOracle(negativeTarget, negSingle, true, 0);
        assertBvhMatchesOracle(negativeTarget, negMulti, true, 0);
    }

    private static void verifySubnormalVelocityBoundary() {
        List<Bounds3> farPositive = List.of(
                new Bounds3(new Vec3(1e308, -1, -1), new Vec3(1e308, 1, 1)));
        Sweep slowForward = new Sweep(
                new Vec3(-1e308, 0, 0), new Vec3(Double.MIN_VALUE, 0, 0), Vec3.ZERO, 10.0);
        double forwardEntry = farPositive.getFirst().entryTime(slowForward, 10.0);
        if (Double.isNaN(forwardEntry) || forwardEntry != Double.POSITIVE_INFINITY) {
            throw new AssertionError("subnormal forward velocity must miss without NaN: " + forwardEntry);
        }
        assertBvhMatchesOracle(farPositive, slowForward, false, -1);

        Sweep slowMulti = new Sweep(
                new Vec3(-1e308, 0, 0), new Vec3(Double.MIN_VALUE, -Double.MIN_VALUE, 0), Vec3.ZERO, 10.0);
        double multiEntry = farPositive.getFirst().entryTime(slowMulti, 10.0);
        if (Double.isNaN(multiEntry) || multiEntry != Double.POSITIVE_INFINITY) {
            throw new AssertionError("subnormal multi-axis velocity must miss without NaN: " + multiEntry);
        }
        assertBvhMatchesOracle(farPositive, slowMulti, false, -1);

        List<Bounds3> straddling = List.of(
                new Bounds3(new Vec3(-1e308, -1, -1), new Vec3(1e308, 1, 1)));
        Sweep slowInside = new Sweep(
                new Vec3(1e308, 0, 0), new Vec3(-Double.MIN_VALUE, 0, 0), Vec3.ZERO, 10.0);
        double insideEntry = straddling.getFirst().entryTime(slowInside, 10.0);
        if (Double.isNaN(insideEntry) || insideEntry != 0.0) {
            throw new AssertionError("subnormal velocity inside huge box must hit at t=0: " + insideEntry);
        }
        assertBvhMatchesOracle(straddling, slowInside, true, 0);

        Bounds3 farNegative = new Bounds3(new Vec3(-1e308, -1, -1), new Vec3(-0.9e308, 1, 1));
        Sweep slowAway = new Sweep(
                new Vec3(1e308, 0, 0), new Vec3(Double.MIN_VALUE, 0, 0), Vec3.ZERO, 1.0);
        double awayEntry = farNegative.entryTime(slowAway, 1.0);
        if (Double.isNaN(awayEntry) || awayEntry != Double.POSITIVE_INFINITY) {
            throw new AssertionError("subnormal velocity moving away must return +Infinity: " + awayEntry);
        }
        Sweep slowToward = new Sweep(
                new Vec3(1e308, 0, 0), new Vec3(-Double.MIN_VALUE, 0, 0), Vec3.ZERO, 1.0);
        double towardEntry = farNegative.entryTime(slowToward, 1.0);
        if (Double.isNaN(towardEntry) || towardEntry != Double.POSITIVE_INFINITY) {
            throw new AssertionError("subnormal velocity far from box must return +Infinity: " + towardEntry);
        }
    }

    private static void verifyStaticSceneHugeRadiusFallback() {
        Convex obstacleShape = new Convex.Box(new Vec3(1, 1, 1));
        StaticConvexScene scene = new StaticConvexScene(
                List.of(Motion.fixed(obstacleShape, new Vec3(10, 0, 0))));

        Convex hugeCapsule = new Convex.Capsule(Vec3.ZERO, Vec3.ZERO, Double.MAX_VALUE);
        Motion hugeMover = new Motion(hugeCapsule, Vec3.ZERO, Vec3.ZERO, Vec3.X, 0, 0);
        StaticConvexScene.Contact capsuleContact =
                scene.firstContact(hugeMover, 1.0, 1e-3, 1e-6, scene.workspace());
        if (!capsuleContact.found() || capsuleContact.id() != 0) {
            throw new AssertionError("huge capsule fallback missed contact: " + capsuleContact);
        }

        Convex hugeBox = new Convex.Box(new Vec3(1e200, 1e200, 1e200));
        Motion hugeBoxMover = new Motion(hugeBox, Vec3.ZERO, Vec3.X, Vec3.X, 0, 0);
        StaticConvexScene.Contact boxContact =
                scene.firstContact(hugeBoxMover, 1.0, 1e-3, 1e-6, scene.workspace());
        if (!boxContact.found() || boxContact.id() != 0) {
            throw new AssertionError("huge box fallback missed contact: " + boxContact);
        }
    }

    private static void assertBvhMatchesOracle(
            List<Bounds3> boxes, Sweep sweep, boolean expectFound, int expectedId) {
        SahBvh bvh = new SahBvh(boxes);
        SahBvh.Workspace work = bvh.workspace();
        SahBvh.Hit nearest = bvh.nearest(sweep, work);
        SahBvh.Hit linear = bvh.nearestLinear(sweep);
        if (nearest.found() != expectFound || nearest.id() != expectedId) {
            throw new AssertionError("unexpected nearest hit: " + nearest);
        }
        if (nearest.id() != linear.id()
                || Double.doubleToRawLongBits(nearest.time()) != Double.doubleToRawLongBits(linear.time())) {
            throw new AssertionError("nearest mismatch vs nearestLinear: " + nearest + " vs " + linear);
        }
        List<Integer> visited = new ArrayList<>();
        bvh.visitCandidates(sweep, work, visited::add);
        List<Integer> oracleIds = new ArrayList<>();
        for (int id = 0; id < boxes.size(); id++) {
            if (boxes.get(id).entryTime(sweep, sweep.duration()) <= sweep.duration()) {
                oracleIds.add(id);
            }
        }
        if (!visited.stream().sorted().toList().equals(oracleIds)) {
            throw new AssertionError("visitCandidates mismatch: " + visited + " vs " + oracleIds);
        }
    }
}

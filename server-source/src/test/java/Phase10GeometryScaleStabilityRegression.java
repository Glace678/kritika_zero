import java.util.List;
import java.util.Random;
import org.jfzr.physics.geometry.Convex;
import org.jfzr.physics.geometry.Convex.Motion;
import org.jfzr.physics.geometry.Gjk;
import org.jfzr.physics.geometry.Vec3;

/** Adversarial scale-stability regression for Vec3, Capsule, SimplexProjection, and Gjk. */
public final class Phase10GeometryScaleStabilityRegression {
    private Phase10GeometryScaleStabilityRegression() {
    }

    public static void main(String[] args) {
        checkLargeTriangleHullSeparation();
        checkExtremeVectorAndBoxSeparation();
        checkTinyDirectionCapsuleAndVec3();
        checkDegenerateAndExtremeSimplexGuards();
        checkRegularScaleRandomRegression();
        System.out.println("Phase10GeometryScaleStabilityRegression passed");
    }

    private static void checkLargeTriangleHullSeparation() {
        Convex hullA = new Convex.Hull(List.of(
                Vec3.ZERO,
                new Vec3(2e78, 0, 0),
                new Vec3(0, 2e78, 0)));
        Convex hullB = new Convex.Box(new Vec3(1, 1, 1));
        Gjk.Support diff = Gjk.difference(
                Motion.fixed(hullA, Vec3.ZERO),
                Motion.fixed(hullB, new Vec3(2e78, 2e78, 2e78)),
                0);
        Gjk.Result result = Gjk.distance(diff, 1e-6);
        assertTrue(result.state() == Gjk.State.SEPARATED,
                "expected SEPARATED at 1e78 scale, got " + result);
        assertTrue(Double.isFinite(result.distance()) && result.distance() > 2e78,
                "expected distance > 2e78, got " + result.distance());
        assertTrue(Double.isFinite(result.lowerBound()) && result.lowerBound() > 0,
                "expected positive lowerBound, got " + result.lowerBound());
        assertTrue(Math.abs(result.normal().norm() - 1.0) <= 1e-12,
                "expected unit normal, got " + result.normal());
    }

    private static void checkExtremeVectorAndBoxSeparation() {
        Vec3 v = new Vec3(2e154, 0, 0);
        assertTrue(Double.isFinite(v.norm()) && Math.abs(v.norm() - 2e154) <= 1e140,
                "expected finite norm ~2e154, got " + v.norm());
        assertTrue(v.normalized().equals(Vec3.X),
                "expected Vec3.X from normalized(), got " + v.normalized());

        Vec3 diag = new Vec3(2e154, 2e154, 2e154);
        assertTrue(Double.isFinite(diag.norm()),
                "expected finite diagonal norm at 2e154, got " + diag.norm());
        assertTrue(Math.abs(diag.normalized().norm() - 1.0) <= 1e-12,
                "expected unit diagonal normalized(), got " + diag.normalized());

        Convex box = new Convex.Box(new Vec3(1, 1, 1));
        Gjk.Support diff = Gjk.difference(
                Motion.fixed(box, Vec3.ZERO),
                Motion.fixed(box, new Vec3(2e154, 0, 0)),
                0);
        Gjk.Result result = Gjk.distance(diff, 1e-6);
        assertTrue(result.state() == Gjk.State.SEPARATED,
                "expected SEPARATED at 2e154 scale, got " + result);
        assertTrue(Double.isFinite(result.distance()) && result.distance() > 1e154,
                "expected distance > 1e154, got " + result.distance());
        assertTrue(result.lowerBound() > 0,
                "expected positive lowerBound at 2e154, got " + result.lowerBound());
    }

    private static void checkTinyDirectionCapsuleAndVec3() {
        Convex.Capsule cap = new Convex.Capsule(Vec3.ZERO, Vec3.ZERO, 1.0);
        Vec3 tiny = new Vec3(1e-200, 0, 0);
        assertTrue(Double.isFinite(tiny.norm()) && Math.abs(tiny.norm() - 1e-200) <= 1e-212,
                "expected norm ~1e-200, got " + tiny.norm());
        assertTrue(tiny.normalized().equals(Vec3.X),
                "expected Vec3.X for 1e-200 normalized, got " + tiny.normalized());

        Vec3 support = cap.support(tiny);
        assertTrue(support.equals(new Vec3(1.0, 0.0, 0.0)),
                "expected capsule support (1,0,0), got " + support);

        Vec3 subnormal = new Vec3(0, Double.MIN_VALUE, 0);
        assertTrue(subnormal.norm() == Double.MIN_VALUE,
                "expected subnormal norm Double.MIN_VALUE, got " + subnormal.norm());
        assertTrue(subnormal.normalized().equals(new Vec3(0, 1, 0)),
                "expected unit Y for subnormal, got " + subnormal.normalized());
        assertTrue(cap.support(subnormal).equals(new Vec3(0, 1, 0)),
                "expected capsule support (0,1,0) for subnormal, got " + cap.support(subnormal));

        assertTrue(Vec3.ZERO.norm() == 0.0, "expected zero norm for Vec3.ZERO");
        assertTrue(cap.support(Vec3.ZERO).equals(Vec3.ZERO),
                "expected endpoint for zero direction capsule support");
        boolean threw = false;
        try {
            Vec3.ZERO.normalized();
        } catch (IllegalArgumentException expected) {
            threw = true;
        }
        assertTrue(threw, "expected IllegalArgumentException for Vec3.ZERO.normalized()");
    }

    private static void checkDegenerateAndExtremeSimplexGuards() {
        // Collinear 3-point hull separated from origin at 1e78 scale.
        Convex collinearLarge = new Convex.Hull(List.of(
                new Vec3(1e78, 1e78, 1e78),
                new Vec3(2e78, 1e78, 1e78),
                new Vec3(3e78, 1e78, 1e78)));
        Gjk.Result collinearRes = Gjk.distance(collinearLarge::support, 1e-6);
        assertTrue(collinearRes.state() != Gjk.State.NEAR_OR_INTERSECTING,
                "collinear 1e78 hull must not falsely intersect: " + collinearRes);
        assertTrue(Double.isFinite(collinearRes.distance()) && collinearRes.distance() > 1e78,
                "collinear 1e78 hull must retain positive distance: " + collinearRes);

        // Extreme 2e154 3-point triangle hull separated from origin.
        Convex extremeTriangle = new Convex.Hull(List.of(
                new Vec3(1e154, 1e154, 2e154),
                new Vec3(2e154, 1e154, 2e154),
                new Vec3(1e154, 2e154, 2e154)));
        Gjk.Result extremeRes = Gjk.distance(extremeTriangle::support, 1e-6);
        assertTrue(extremeRes.state() != Gjk.State.NEAR_OR_INTERSECTING,
                "extreme 2e154 triangle must not falsely return ZERO: " + extremeRes);
        assertTrue(Double.isFinite(extremeRes.distance()) && extremeRes.distance() > 1e154,
                "extreme 2e154 triangle distance must stay > 1e154: " + extremeRes);

        // Near-degenerate thin triangle at 1e78 scale.
        Convex nearDegenerate = new Convex.Hull(List.of(
                new Vec3(1e78, 0, 1e78),
                new Vec3(2e78, 0, 1e78),
                new Vec3(1.5e78, 1e62, 1e78)));
        Gjk.Result thinRes = Gjk.distance(nearDegenerate::support, 1e-6);
        assertTrue(thinRes.state() != Gjk.State.NEAR_OR_INTERSECTING,
                "thin 1e78 triangle must not falsely intersect: " + thinRes);
        assertTrue(Double.isFinite(thinRes.distance()) && thinRes.distance() > 1e78,
                "thin 1e78 triangle must retain distance > 1e78: " + thinRes);

        // Non-finite Euclidean norm (sqrt(3) * 1.5e308 > Double.MAX_VALUE) returns UNRESOLVED cleanly.
        Vec3 overflowNormPoint = new Vec3(1.5e308, 1.5e308, 1.5e308);
        assertTrue(!Double.isFinite(overflowNormPoint.norm()),
                "expected infinite norm for (1.5e308, 1.5e308, 1.5e308)");
        assertTrue(Math.abs(overflowNormPoint.normalized().norm() - 1.0) <= 1e-12,
                "expected unit normalized() even when Euclidean norm overflows");
        Gjk.Result overflowNormRes = Gjk.distance(direction -> overflowNormPoint, 1e-6);
        assertTrue(overflowNormRes.state() == Gjk.State.UNRESOLVED,
                "expected UNRESOLVED when upper bound overflows, got " + overflowNormRes);
    }

    private static void checkRegularScaleRandomRegression() {
        Random random = new Random(20260405L);
        for (int i = 0; i < 1000; i++) {
            double x = random.nextDouble(-100.0, 100.0);
            double y = random.nextDouble(-100.0, 100.0);
            double z = random.nextDouble(-100.0, 100.0);
            Vec3 v = new Vec3(x, y, z);
            double expectedNorm = Math.sqrt(v.normSquared());
            assertTrue(Math.abs(v.norm() - expectedNorm) <= 1e-12 * Math.max(1.0, expectedNorm),
                    "regular norm mismatch for " + v);
            if (expectedNorm > 0) {
                Vec3 unit = v.normalized();
                assertTrue(Math.abs(unit.norm() - 1.0) <= 1e-12,
                        "regular normalized not unit for " + v);
                double alignment = unit.dot(v) / expectedNorm;
                assertTrue(Math.abs(alignment - 1.0) <= 1e-12,
                        "regular normalized misaligned for " + v);
            }
        }
        Convex box = new Convex.Box(new Vec3(0.5, 0.5, 0.5));
        for (int i = 0; i < 200; i++) {
            double gap = 0.05 + random.nextDouble() * 10.0;
            Gjk.Result res = Gjk.distance(
                    Gjk.difference(Motion.fixed(box, Vec3.ZERO), Motion.fixed(box, new Vec3(1.0 + gap, 0, 0)), 0),
                    1e-9);
            assertTrue(res.state() == Gjk.State.SEPARATED,
                    "regular separated box mismatch: " + res);
            assertTrue(Math.abs(res.distance() - gap) <= 1e-7,
                    "regular box distance mismatch: expected " + gap + ", got " + res.distance());
        }
    }

    private static void assertTrue(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}

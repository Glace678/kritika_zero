import org.jfzr.physics.geometry.ConservativeAdvancement;
import org.jfzr.physics.geometry.ConservativeAdvancement.Interval;
import org.jfzr.physics.geometry.ConservativeAdvancement.Result;
import org.jfzr.physics.geometry.ConservativeAdvancement.State;
import org.jfzr.physics.geometry.Convex;
import org.jfzr.physics.geometry.Convex.Motion;
import org.jfzr.physics.geometry.Vec3;

/** Adversarial regression tests for ConservativeAdvancement non-finite speed and Motion angle overflow. */
public final class Phase10GeometryCaMotionRegression {
    private static final Vec3 Z = new Vec3(0, 0, 1);

    private Phase10GeometryCaMotionRegression() {
    }

    public static void main(String[] args) {
        verifyProbe5InfMinusInfClosingSpeed();
        verifyProbe10AngularOverflowSupport();
        verifyNonFiniteTimeRejected();
        verifyRelativeVelocityOverflow();
        verifyInfiniteClosingSpeedBranches();
        verifyBracketedContactWithAngularOverflow();
        System.out.println("Phase10GeometryCaMotionRegression passed");
    }

    private static void verifyProbe5InfMinusInfClosingSpeed() {
        Convex largeBox = new Convex.Box(new Vec3(10, 10, 10));
        // Diagonal separation gives normal = (1/sqrt(2), 1/sqrt(2), 0), so
        // velocity.dot(normal) = (1.5e308 / sqrt(2)) * 2 = +Infinity,
        // while rotationalSpeed = 1e308 * (10 * sqrt(3)) = +Infinity => Inf - Inf = NaN.
        Motion first = new Motion(
                largeBox, new Vec3(100, 100, 0), new Vec3(1.5e308, 1.5e308, 0), Z, 0, 1e308);
        Motion second = Motion.fixed(largeBox, Vec3.ZERO);
        Result result = ConservativeAdvancement.firstContact(first, second, 1.0, 1e-6, 1e-9);
        if (result.state() != State.POTENTIAL_CONTACT) {
            throw new AssertionError("probe5 expected POTENTIAL_CONTACT, got: " + result);
        }
        if (!Double.isFinite(result.time()) || result.time() < 0) {
            throw new AssertionError("probe5 expected finite non-negative time, got: " + result);
        }
    }

    private static void verifyProbe10AngularOverflowSupport() {
        Convex unitBox = new Convex.Box(new Vec3(1, 1, 1));
        Motion motion = new Motion(unitBox, Vec3.ZERO, Vec3.ZERO, Z, 0, 1e308);
        Vec3 support = motion.support(Vec3.X, 10.0);
        double norm = support.norm();
        double maxNorm = Math.sqrt(3.0) + 1e-9;
        if (!Double.isFinite(norm) || norm < 1.0 - 1e-9 || norm > maxNorm) {
            throw new AssertionError("probe10 support out of valid box bounds: " + support + " norm=" + norm);
        }

        // Also test negative angular speed overflow
        Motion reverseMotion = new Motion(unitBox, Vec3.ZERO, Vec3.ZERO, Z, 1.25, -1e308);
        Vec3 reverseSupport = reverseMotion.support(Vec3.X, 10.0);
        double reverseNorm = reverseSupport.norm();
        if (!Double.isFinite(reverseNorm) || reverseNorm < 1.0 - 1e-9 || reverseNorm > maxNorm) {
            throw new AssertionError("negative overflow support out of bounds: " + reverseSupport);
        }
    }

    private static void verifyNonFiniteTimeRejected() {
        Convex unitBox = new Convex.Box(new Vec3(1, 1, 1));
        Motion motion = new Motion(unitBox, Vec3.ZERO, Vec3.ZERO, Z, 0, 1.0);
        expectIllegalArgument(() -> motion.support(Vec3.X, Double.NaN), "NaN time");
        expectIllegalArgument(() -> motion.support(Vec3.X, Double.POSITIVE_INFINITY), "+Inf time");
        expectIllegalArgument(() -> motion.support(Vec3.X, Double.NEGATIVE_INFINITY), "-Inf time");
    }

    private static void verifyRelativeVelocityOverflow() {
        Convex unitBox = new Convex.Box(new Vec3(1, 1, 1));
        // Separated at t = 0 with opposite-sign 1e308 velocities => fail-closed POTENTIAL_CONTACT at t = 0
        Motion sepFirst = new Motion(unitBox, new Vec3(10, 0, 0), new Vec3(1e308, 0, 0), Z, 0, 0);
        Motion sepSecond = new Motion(unitBox, Vec3.ZERO, new Vec3(-1e308, 0, 0), Z, 0, 0);
        Result sepResult = ConservativeAdvancement.firstContact(sepFirst, sepSecond, 1.0, 1e-6, 1e-9);
        if (sepResult.state() != State.POTENTIAL_CONTACT || sepResult.time() != 0.0) {
            throw new AssertionError("expected POTENTIAL_CONTACT at t=0 for separated overflow: " + sepResult);
        }

        // Overlapping at t = 0 with opposite-sign 1e308 velocities => CONTACT at t = 0
        Motion hitFirst = new Motion(unitBox, new Vec3(0.5, 0, 0), new Vec3(1e308, 0, 0), Z, 0, 0);
        Motion hitSecond = new Motion(unitBox, Vec3.ZERO, new Vec3(-1e308, 0, 0), Z, 0, 0);
        Result hitResult = ConservativeAdvancement.firstContact(hitFirst, hitSecond, 1.0, 1e-6, 1e-9);
        if (hitResult.state() != State.CONTACT || hitResult.time() != 0.0) {
            throw new AssertionError("expected CONTACT at t=0 for overlapping overflow: " + hitResult);
        }
    }

    private static void verifyInfiniteClosingSpeedBranches() {
        Convex largeBox = new Convex.Box(new Vec3(10, 10, 10));
        // rotationalSpeed = +Infinity, velocity = 0 => closingSpeed = +Infinity => POTENTIAL_CONTACT
        Motion fastSpin = new Motion(largeBox, new Vec3(100, 0, 0), Vec3.ZERO, Z, 0, 1e308);
        Motion fixed = Motion.fixed(largeBox, Vec3.ZERO);
        Result spinResult = ConservativeAdvancement.firstContact(fastSpin, fixed, 1.0, 1e-6, 1e-9);
        if (spinResult.state() != State.POTENTIAL_CONTACT || !Double.isFinite(spinResult.time())) {
            throw new AssertionError("expected POTENTIAL_CONTACT for +Inf closingSpeed: " + spinResult);
        }

        // rotationalSpeed = 0, receding velocity.dot(normal) = +Infinity => closingSpeed <= 0 => CLEAR
        Motion fastRecede = new Motion(
                largeBox, new Vec3(100, 100, 0), new Vec3(1.5e308, 1.5e308, 0), Z, 0, 0);
        Result recedeResult = ConservativeAdvancement.firstContact(fastRecede, fixed, 1.0, 1e-6, 1e-9);
        if (recedeResult.state() != State.CLEAR) {
            throw new AssertionError("expected CLEAR for fast receding bodies: " + recedeResult);
        }
    }

    private static void verifyBracketedContactWithAngularOverflow() {
        Convex unitBox = new Convex.Box(new Vec3(1, 1, 1));
        Motion spinning = new Motion(unitBox, new Vec3(10, 0, 0), Vec3.ZERO, Z, 0, 1e308);
        Motion fixed = Motion.fixed(unitBox, Vec3.ZERO);
        Interval interval = ConservativeAdvancement.bracketedContact(
                spinning, fixed, 10.0, 1e-6, 1e-9, 10.0);
        if (interval.advance().state() != State.POTENTIAL_CONTACT
                || !Double.isFinite(interval.advance().time())) {
            throw new AssertionError("bracketedContact unexpected result: " + interval);
        }
    }

    private static void expectIllegalArgument(Runnable action, String label) {
        try {
            action.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("expected IllegalArgumentException for " + label);
    }
}

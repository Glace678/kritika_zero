// 【模块职责】求平移转动凸体的首次可能接触及可选见证。
// 【上游入口与下游输出】StaticConvexScene 调用，Gjk 提供距离上下界。
// 【线程模型与不变量】时间有界，可能接触不是确认重叠；无见证时不能越过安全停点。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更迭代终止须测试运动上界和收敛失败。

package org.jfzr.physics.geometry;

/**
 * First proximity time in a bounded time interval (seconds) for linearly translating,
 * constantly rotating convex bodies. A support plane gives a lower distance bound;
 * translation projected on its normal and maximal tip speed bound how fast it can close.
 * POTENTIAL_CONTACT is a fail-closed stopping time, not a confirmed geometric contact.
 */
public final class ConservativeAdvancement {
    private static final int MAX_ITERATIONS = 160;
    private static final double RELATIVE_ULP_GUARD = 16.0 * Math.ulp(1.0);

    public enum State {
        CONTACT, CLEAR, POTENTIAL_CONTACT
    }

    public record Result(State state, double time, double distance, int iterations) {
        public boolean mayContact() {
            return state != State.CLEAR;
        }
    }

    /**
     * Safe stopping time plus an optional later witness within the requested time tolerance.
     * An absent witness does not permit advancing past the safe stopping time.
     */
    public record Interval(Result advance, double confirmedBy) {
        public boolean hasWitness() {
            return Double.isFinite(confirmedBy);
        }
    }

    public static Interval bracketedContact(Convex.Motion first, Convex.Motion second,
                                            double duration, double clearance, double distanceTolerance,
                                            double timeTolerance) {
        if (!Double.isFinite(timeTolerance) || !(timeTolerance > 0)) {
            throw new IllegalArgumentException("invalid time tolerance");
        }
        Result advance = firstContact(first, second, duration, clearance, distanceTolerance);
        if (advance.state == State.CLEAR) {
            return new Interval(advance, Double.POSITIVE_INFINITY);
        }
        if (advance.state == State.CONTACT) {
            return new Interval(advance, advance.time);
        }
        // This later sample is evidence, never a substitute for the earlier safe time.
        double probeTime = Math.min(duration, Math.nextDown(advance.time + timeTolerance));
        if (probeTime > advance.time) {
            Gjk.Result probe = Gjk.distance(Gjk.difference(first, second, probeTime), distanceTolerance);
            if (Double.isFinite(probe.distance()) && probe.distance() <= clearance) {
                return new Interval(advance, probeTime);
            }
        }
        return new Interval(advance, Double.POSITIVE_INFINITY);
    }

    private ConservativeAdvancement() {
    }

    public static Result firstContact(Convex.Motion first, Convex.Motion second,
                                      double duration, double clearance, double distanceTolerance) {
        if (!Double.isFinite(duration) || duration < 0 || !Double.isFinite(clearance)
                || !Double.isFinite(distanceTolerance) || !(clearance > distanceTolerance)
                || !(distanceTolerance > 0)) {
            throw new IllegalArgumentException("invalid time or clearance");
        }
        double vx = first.velocity().x() - second.velocity().x();
        double vy = first.velocity().y() - second.velocity().y();
        double vz = first.velocity().z() - second.velocity().z();
        if (!Double.isFinite(vx) || !Double.isFinite(vy) || !Double.isFinite(vz)) {
            return initialContact(first, second, clearance, distanceTolerance);
        }
        Vec3 velocity = new Vec3(vx, vy, vz);
        double rotationalSpeed = tipSpeed(first) + tipSpeed(second);
        double time = 0;
        double distance = 0;
        for (int iteration = 1; iteration <= MAX_ITERATIONS; iteration++) {
            Gjk.Result gap = Gjk.distance(Gjk.difference(first, second, time), distanceTolerance);
            distance = gap.distance();
            if (!Double.isFinite(distance) || !Double.isFinite(gap.lowerBound())) {
                return new Result(State.POTENTIAL_CONTACT, time, Double.POSITIVE_INFINITY, iteration);
            }
            if (distance <= clearance) {
                return new Result(State.CONTACT, time, distance, iteration);
            }
            double lower = Math.nextDown(gap.lowerBound());
            if (lower <= clearance) {
                return new Result(State.POTENTIAL_CONTACT, time, distance, iteration);
            }
            double closingSpeed = Math.nextUp(rotationalSpeed - velocity.dot(gap.normal()));
            if (!Double.isFinite(closingSpeed)) {
                return new Result(State.POTENTIAL_CONTACT, time, distance, iteration);
            }
            if (closingSpeed <= 0) {
                return new Result(State.CLEAR, duration, distance, iteration);
            }
            double step = Math.nextDown((lower - clearance) / closingSpeed);
            double nextTime = Math.nextDown(time + step);
            if (!Double.isFinite(step) || !Double.isFinite(nextTime)) {
                return new Result(State.POTENTIAL_CONTACT, time, distance, iteration);
            }
            if (nextTime > duration || time == duration) {
                return new Result(State.CLEAR, duration, distance, iteration);
            }
            if (!Double.isFinite(step) || !Double.isFinite(nextTime) || nextTime <= time || isStalled(time, nextTime, duration, distance, clearance, distanceTolerance)) {
                return new Result(State.POTENTIAL_CONTACT, time, distance, iteration);
            }
            time = nextTime;
        }
        return new Result(State.POTENTIAL_CONTACT, time, distance, MAX_ITERATIONS);
    }

    private static double tipSpeed(Convex.Motion motion) {
        double angularSpeed = Math.abs(motion.angularSpeed());
        if (angularSpeed == 0) {
            return 0;
        }
        return angularSpeed * motion.shape().radius();
    }

    private static boolean isStalled(double time, double nextTime, double duration,
                                     double distance, double clearance, double distanceTolerance) {
        double effectiveDistanceTolerance = Math.max(distanceTolerance,
                Math.max(1.0, distance) * RELATIVE_ULP_GUARD);
        double minTimeStep = Math.max(time, Math.min(1.0, duration)) * RELATIVE_ULP_GUARD;
        return nextTime - time <= minTimeStep
                || distance - clearance <= effectiveDistanceTolerance;
    }

    private static Result initialContact(Convex.Motion first, Convex.Motion second,
                                         double clearance, double distanceTolerance) {
        double dx = first.origin().x() - second.origin().x();
        double dy = first.origin().y() - second.origin().y();
        double dz = first.origin().z() - second.origin().z();
        if (!Double.isFinite(dx) || !Double.isFinite(dy) || !Double.isFinite(dz)) {
            return new Result(State.POTENTIAL_CONTACT, 0, Double.POSITIVE_INFINITY, 1);
        }
        Vec3 centerGap = new Vec3(dx, dy, dz);
        Gjk.Support support = direction -> centerGap.plus(
                first.offsetSupport(direction, 0).minus(second.offsetSupport(direction.times(-1), 0)));
        Gjk.Result gap = Gjk.distance(support, distanceTolerance);
        if (!Double.isFinite(gap.distance())) {
            return new Result(State.POTENTIAL_CONTACT, 0, Double.POSITIVE_INFINITY, 1);
        }
        State state = gap.distance() <= clearance ? State.CONTACT : State.POTENTIAL_CONTACT;
        return new Result(state, 0, gap.distance(), 1);
    }
}

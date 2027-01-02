// 【模块职责】估计两凸体 Minkowski 差到原点的距离夹界。
// 【上游入口与下游输出】ConservativeAdvancement 驱动距离查询，Epa 消费结果和支持映射。
// 【线程模型与不变量】单纯形上界与分离平面下界分开；到预算不自动证接触。
// 【安全修改指南（供人类与轻量 AI 阅读）】改收敛判定需同时覆盖远离、重叠与细长体。

package org.jfzr.physics.geometry;

import java.util.ArrayList;
import java.util.List;

/**
 * GJK distance on A-B in metres. The simplex upper bound and separating-plane lower
 * bound bracket the true distance in exact arithmetic. A capped or stalled search
 * never certifies contact or clearance unless its reported bracket supports it.
 */
public final class Gjk {
    public enum State {
        SEPARATED, NEAR_OR_INTERSECTING, UNRESOLVED
    }

    @FunctionalInterface
    public interface Support {
        Vec3 sample(Vec3 direction);
    }

    public record Result(State state, double distance, double lowerBound, Vec3 normal,
                         List<Vec3> simplex, int iterations) {
        public Result {
            simplex = List.copyOf(simplex);
        }
    }

    private static final int MAX_ITERATIONS = 64;
    private static final double RELATIVE_ULP_GUARD = 16.0 * Math.ulp(1.0);
    private static final Support OVERFLOW_SUPPORT = direction -> {
        throw new IllegalArgumentException("non-finite vector");
    };

    private Gjk() {
    }

    public static Support difference(Convex.Motion first, Convex.Motion second, double time) {
        if (!Double.isFinite(time)) {
            throw new IllegalArgumentException("non-finite time");
        }
        // Subtract world centres separately so a common large translation cancels once.
        double cx = (first.origin().x() - second.origin().x())
                + (first.velocity().x() - second.velocity().x()) * time;
        double cy = (first.origin().y() - second.origin().y())
                + (first.velocity().y() - second.velocity().y()) * time;
        double cz = (first.origin().z() - second.origin().z())
                + (first.velocity().z() - second.velocity().z()) * time;
        if (!Double.isFinite(cx) || !Double.isFinite(cy) || !Double.isFinite(cz)) {
            return OVERFLOW_SUPPORT;
        }
        Vec3 centerGap = new Vec3(cx, cy, cz);
        return direction -> {
            Vec3 localFirst = first.offsetSupport(direction, time);
            Vec3 localSecond = second.offsetSupport(direction.times(-1), time);
            return centerGap.plus(localFirst.minus(localSecond));
        };
    }

    public static Result distance(Support support, double tolerance) {
        if (!(tolerance > 0) || !Double.isFinite(tolerance)) {
            throw new IllegalArgumentException("invalid distance tolerance");
        }
        if (support == OVERFLOW_SUPPORT) {
            return unresolvedOverflow();
        }
        Vec3 first = sampleOrNull(support, Vec3.X);
        if (first == null) {
            return unresolvedOverflow();
        }
        List<Vec3> candidates = new ArrayList<>(4);
        List<Vec3> visited = new ArrayList<>(MAX_ITERATIONS);
        candidates.add(first);
        visited.add(first);
        double previousDistance = Double.POSITIVE_INFINITY;
        double bestLower = 0;
        Vec3 bestNormal = Vec3.ZERO;
        for (int iteration = 1; iteration <= MAX_ITERATIONS; iteration++) {
            SimplexProjection.Result projected = SimplexProjection.closest(candidates);
            Vec3 point = projected.point();
            double upper = point.norm();
            if (!Double.isFinite(upper)) {
                return new Result(State.UNRESOLVED, upper, bestLower,
                        bestNormal, projected.feature(), iteration);
            }
            if (upper <= tolerance) {
                return new Result(State.NEAR_OR_INTERSECTING, upper, 0,
                        Vec3.ZERO, projected.feature(), iteration);
            }
            Vec3 normal = point.normalized();
            Vec3 next = sampleOrNull(support, normal.times(-1));
            if (next == null) {
                return unresolvedOverflow();
            }
            double gap = normal.dot(next);
            if (gap > bestLower) {
                bestLower = gap;
                bestNormal = normal;
            }
            double lower = Math.min(bestLower, upper);
            double effectiveTolerance = Math.max(tolerance,
                    Math.max(1.0, upper) * RELATIVE_ULP_GUARD);
            if (Double.isFinite(upper) && lower > 0 && upper - lower <= effectiveTolerance) {
                return new Result(State.SEPARATED, upper, lower,
                        bestNormal, projected.feature(), iteration);
            }
            if (upper >= previousDistance || visited.contains(next) || iteration == MAX_ITERATIONS) {
                return new Result(State.UNRESOLVED, upper, lower,
                        bestNormal, projected.feature(), iteration);
            }
            previousDistance = upper;
            visited.add(next);
            candidates.clear();
            candidates.addAll(projected.feature());
            candidates.add(next);
        }
        throw new AssertionError("unreachable GJK iteration guard");
    }

    private static Vec3 sampleOrNull(Support support, Vec3 direction) {
        try {
            return support.sample(direction);
        } catch (IllegalArgumentException error) {
            if ("non-finite vector".equals(error.getMessage())) {
                return null;
            }
            throw error;
        }
    }

    private static Result unresolvedOverflow() {
        return new Result(State.UNRESOLVED, Double.POSITIVE_INFINITY, 0, Vec3.ZERO, List.of(), 0);
    }
}

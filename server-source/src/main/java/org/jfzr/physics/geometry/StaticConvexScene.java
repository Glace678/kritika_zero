// 【模块职责】组合静态 BVH 宽相与旋转凸体的连续精查。
// 【上游入口与下游输出】构造接收静态碰撞体；查询返回原槽位和保守推进结果。
// 【线程模型与不变量】工作区归调用者；旋转外包允许候选误报，不应漏掉可能接触。
// 【安全修改指南（供人类与轻量 AI 阅读）】标记潜在接触时禁止将其直接写成已命中。

package org.jfzr.physics.geometry;

import java.util.ArrayList;
import java.util.List;
import org.jfzr.physics.geometry.Bounds3.Sweep;
import org.jfzr.physics.geometry.ConservativeAdvancement.Result;
import org.jfzr.physics.geometry.Convex.Motion;

/**
 * Broad-phase AABB BVH + continuous narrow-phase geometry for static collider snapshots.
 * Collider IDs are input positions. The sweep radius encloses any rotation about the
 * mover pivot; therefore broad-phase false positives are allowed, false negatives are
 * not in exact arithmetic. Do not treat a POTENTIAL_CONTACT as a measured overlap.
 */
public final class StaticConvexScene {
    private static final double NARROW_PHASE_SAFE_MAGNITUDE = 1e150;
    private static final Vec3 Y = new Vec3(0, 1, 0);
    private static final Vec3 Z = new Vec3(0, 0, 1);

    private final List<Motion> colliders;
    private final SahBvh broadPhase;

    public record Contact(int id, Result result) {
        public boolean found() {
            return id >= 0;
        }
    }

    public StaticConvexScene(List<Motion> colliders) {
        this.colliders = List.copyOf(colliders);
        List<Bounds3> bounds = new ArrayList<>(colliders.size());
        for (Motion collider : this.colliders) {
            if (!collider.velocity().equals(Vec3.ZERO) || collider.angularSpeed() != 0) {
                throw new IllegalArgumentException("static scene cannot contain a moving collider");
            }
            bounds.add(boundsOf(collider));
        }
        broadPhase = new SahBvh(bounds);
    }

    public SahBvh.Workspace workspace() {
        return broadPhase.workspace();
    }

    public Contact firstContact(Motion mover, double duration, double clearance,
                                double distanceTolerance, SahBvh.Workspace workspace) {
        if (!(clearance > distanceTolerance) || !(distanceTolerance > 0)
                || !Double.isFinite(clearance) || !Double.isFinite(distanceTolerance)) {
            throw new IllegalArgumentException("invalid clearance");
        }
        if (!Double.isFinite(duration) || duration < 0) {
            throw new IllegalArgumentException("invalid duration");
        }
        double expansion = Math.nextUp(mover.shape().radius() + clearance);
        NarrowSearch search = new NarrowSearch(mover, duration, clearance, distanceTolerance);
        if (!Double.isFinite(expansion)) {
            for (int id = 0; id < colliders.size(); id++) {
                search.test(id);
            }
            return search.best;
        }
        Vec3 extent = new Vec3(expansion, expansion, expansion);
        Sweep sweep = new Sweep(mover.origin(), mover.velocity(), extent, duration);
        broadPhase.visitCandidates(sweep, workspace, search::test);
        return search.best;
    }

    private static boolean narrowPhaseMayOverflow(Motion mover, Motion collider, double duration) {
        double moverRadius = mover.shape().radius();
        double colliderRadius = collider.shape().radius();
        double combinedRadius = moverRadius + colliderRadius;
        if (!Double.isFinite(combinedRadius)
                || combinedRadius > NARROW_PHASE_SAFE_MAGNITUDE
                || !Double.isFinite(Math.abs(mover.angularSpeed()) * moverRadius)) {
            return true;
        }
        return axisMayOverflow(mover.origin().x(), collider.origin().x(),
                mover.velocity().x(), duration, combinedRadius)
                || axisMayOverflow(mover.origin().y(), collider.origin().y(),
                mover.velocity().y(), duration, combinedRadius)
                || axisMayOverflow(mover.origin().z(), collider.origin().z(),
                mover.velocity().z(), duration, combinedRadius);
    }

    private static boolean axisMayOverflow(double moverOrigin, double colliderOrigin,
                                           double velocity, double duration, double combinedRadius) {
        double originGap = moverOrigin - colliderOrigin;
        double travel = velocity * duration;
        double startExtent = Math.abs(originGap) + combinedRadius;
        double endExtent = Math.abs(originGap + travel) + combinedRadius;
        return !Double.isFinite(originGap)
                || !Double.isFinite(travel)
                || !(startExtent <= NARROW_PHASE_SAFE_MAGNITUDE)
                || !(endExtent <= NARROW_PHASE_SAFE_MAGNITUDE);
    }

    private static Bounds3 boundsOf(Motion motion) {
        Vec3 min = new Vec3(
                supportMin(motion, Vec3.X.times(-1), 0),
                supportMin(motion, Y.times(-1), 1),
                supportMin(motion, Z.times(-1), 2));
        Vec3 max = new Vec3(
                supportMax(motion, Vec3.X, 0),
                supportMax(motion, Y, 1),
                supportMax(motion, Z, 2));
        return new Bounds3(min, max);
    }

    private static double supportMin(Motion motion, Vec3 direction, int axis) {
        try {
            return clampNextDown(motion.support(direction, 0).coordinate(axis));
        } catch (IllegalArgumentException error) {
            if ("non-finite vector".equals(error.getMessage())) {
                return -Double.MAX_VALUE;
            }
            throw error;
        }
    }

    private static double supportMax(Motion motion, Vec3 direction, int axis) {
        try {
            return clampNextUp(motion.support(direction, 0).coordinate(axis));
        } catch (IllegalArgumentException error) {
            if ("non-finite vector".equals(error.getMessage())) {
                return Double.MAX_VALUE;
            }
            throw error;
        }
    }

    private static double clampNextDown(double value) {
        return value == -Double.MAX_VALUE ? -Double.MAX_VALUE : Math.nextDown(value);
    }

    private static double clampNextUp(double value) {
        return value == Double.MAX_VALUE ? Double.MAX_VALUE : Math.nextUp(value);
    }

    private final class NarrowSearch {
        private final Motion mover;
        private final double duration;
        private final double clearance;
        private final double distanceTolerance;
        private Contact best = new Contact(-1, null);

        NarrowSearch(Motion mover, double duration, double clearance, double distanceTolerance) {
            this.mover = mover;
            this.duration = duration;
            this.clearance = clearance;
            this.distanceTolerance = distanceTolerance;
        }

        void test(int id) {
            Motion collider = colliders.get(id);
            Result pair = narrowPhaseMayOverflow(mover, collider, duration)
                    ? new Result(ConservativeAdvancement.State.POTENTIAL_CONTACT, 0,
                            Double.POSITIVE_INFINITY, 0)
                    : ConservativeAdvancement.firstContact(
                            mover, collider, duration, clearance, distanceTolerance);
            if (!pair.mayContact()) {
                return;
            }
            if (!best.found() || pair.time() < best.result.time()
                    || (pair.time() == best.result.time() && id < best.id)) {
                best = new Contact(id, pair);
            }
        }
    }
}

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
        double expansion = Math.nextUp(mover.shape().radius() + clearance);
        Vec3 extent = new Vec3(expansion, expansion, expansion);
        Sweep sweep = new Sweep(mover.origin(), mover.velocity(), extent, duration);
        NarrowSearch search = new NarrowSearch(mover, duration, clearance, distanceTolerance);
        broadPhase.visitCandidates(sweep, workspace, search::test);
        return search.best;
    }

    private static Bounds3 boundsOf(Motion motion) {
        Vec3 min = new Vec3(Math.nextDown(motion.support(Vec3.X.times(-1), 0).x()),
                Math.nextDown(motion.support(Y.times(-1), 0).y()),
                Math.nextDown(motion.support(Z.times(-1), 0).z()));
        Vec3 max = new Vec3(Math.nextUp(motion.support(Vec3.X, 0).x()),
                Math.nextUp(motion.support(Y, 0).y()),
                Math.nextUp(motion.support(Z, 0).z()));
        return new Bounds3(min, max);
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
            Result pair = ConservativeAdvancement.firstContact(
                    mover, colliders.get(id), duration, clearance, distanceTolerance);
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

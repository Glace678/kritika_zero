package org.jfzr.physics.geometry;

import java.util.ArrayList;
import java.util.List;
import org.jfzr.physics.SweptColliderCCD;
import org.jfzr.physics.SweptColliderCCD.Box;
import org.jfzr.physics.SweptColliderCCD.Hit;
import org.jfzr.physics.Vec;
import org.jfzr.physics.geometry.Bounds3.Sweep;

/**
 * Static broad phase for the original server axis-aligned sweep API. The legacy sweep
 * still owns every authoritative decision, normal and contact-face tie. Inclusive
 * BVH slabs may over-report candidates (notably objects exited exactly at t=0).
 * ID ties retain original snapshot list order, independent of BVH traversal.
 */
public final class LegacySweptScene {
    private static final double STATIONARY_THRESHOLD = 1e-12;

    private final SahBvh tree;
    private final List<List<Box>> singletons;

    public LegacySweptScene(List<Box> obstacles) {
        List<Bounds3> bounds = new ArrayList<>(obstacles.size());
        List<List<Box>> entries = new ArrayList<>(obstacles.size());
        for (Box box : obstacles) {
            bounds.add(new Bounds3(convert(box.min()), convert(box.max())));
            entries.add(List.of(box));
        }
        tree = new SahBvh(bounds);
        singletons = List.copyOf(entries);
    }

    public Hit first(Vec origin, Vec delta, Vec half) {
        return first(origin, delta, half, tree.workspace());
    }

    public SahBvh.Workspace workspace() {
        return tree.workspace();
    }

    public Hit first(Vec origin, Vec delta, Vec half, SahBvh.Workspace workspace) {
        if (half.x() < 0 || half.y() < 0 || half.z() < 0) {
            throw new IllegalArgumentException("extent");
        }
        Vec3 motion = new Vec3(stationaryAware(delta.x()), stationaryAware(delta.y()),
                stationaryAware(delta.z()));
        Sweep sweep = new Sweep(convert(origin), motion, convert(half), 1);
        LegacySearch search = new LegacySearch(origin, delta, half);
        tree.visitCandidates(sweep, workspace, search::test);
        return search.best;
    }

    private static double stationaryAware(double speed) {
        if (Math.abs(speed) < STATIONARY_THRESHOLD) {
            return 0;
        }
        return speed;
    }

    private static Vec3 convert(Vec vector) {
        return new Vec3(vector.x(), vector.y(), vector.z());
    }

    private final class LegacySearch {
        private final Vec origin;
        private final Vec delta;
        private final Vec half;
        private Hit best;
        private int bestIndex;

        LegacySearch(Vec origin, Vec delta, Vec half) {
            this.origin = origin;
            this.delta = delta;
            this.half = half;
        }

        void test(int index) {
            Hit hit = SweptColliderCCD.first(origin, delta, half, singletons.get(index));
            if (hit == null) {
                return;
            }
            if (best == null || hit.t() < best.t() || (hit.t() == best.t() && betterTie(hit, index))) {
                best = hit;
                bestIndex = index;
            }
        }

        private boolean betterTie(Hit hit, int index) {
            return hit.id() < best.id() || (hit.id() == best.id() && index < bestIndex);
        }
    }
}

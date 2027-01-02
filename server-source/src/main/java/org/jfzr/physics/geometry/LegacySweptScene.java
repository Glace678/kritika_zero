// 【模块职责】用静态 BVH 缩小原有轴对齐扫掠的候选集合。
// 【上游入口与下游输出】ServerPhysicsWorld 查询，SweptColliderCCD 保留最终时点、法向和并列规则。
// 【线程模型与不变量】宽相可多报，原列表 ID 次序不因树遍历改变。
// 【安全修改指南（供人类与轻量 AI 阅读）】改索引同一输入对照旧扫掠，覆盖零时出界并列。

package org.jfzr.physics.geometry;

import java.util.ArrayList;
import java.util.Arrays;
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
    private static final double EXTREME_COORDINATE = 1e150;
    private static final int[] EMPTY_INT_ARRAY = new int[0];

    private final SahBvh tree;
    private final List<List<Box>> singletons;
    private final int[] normalOriginalIndices;
    private final int[] extremeOriginalIndices;

    public LegacySweptScene(List<Box> obstacles) {
        int count = obstacles.size();
        List<Bounds3> normalBounds = new ArrayList<>(count);
        List<List<Box>> entries = new ArrayList<>(count);
        int[] normalIndices = new int[count];
        int normalCount = 0;
        int[] extremeIndices = EMPTY_INT_ARRAY;
        int extremeCount = 0;
        int index = 0;
        for (Box box : obstacles) {
            entries.add(List.of(box));
            if (isExtreme(box.min()) || isExtreme(box.max())) {
                extremeIndices = appendIndex(extremeIndices, extremeCount, index);
                extremeCount++;
            } else {
                normalBounds.add(new Bounds3(convert(box.min()), convert(box.max())));
                normalIndices[normalCount++] = index;
            }
            index++;
        }
        tree = new SahBvh(normalBounds);
        singletons = List.copyOf(entries);
        normalOriginalIndices = Arrays.copyOf(normalIndices, normalCount);
        extremeOriginalIndices = extremeCount == 0
                ? EMPTY_INT_ARRAY
                : Arrays.copyOf(extremeIndices, extremeCount);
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
        LegacySearch search = new LegacySearch(origin, delta, half);
        if (isExtreme(origin) || isExtreme(delta) || isExtreme(half)) {
            for (int index = 0; index < singletons.size(); index++) {
                search.test(index);
            }
            return search.best;
        }
        Sweep sweep = new Sweep(convert(origin), convert(delta), convert(half), 1);
        if (extremeOriginalIndices.length == 0) {
            tree.visitCandidates(sweep, workspace, search::test);
            return search.best;
        }
        tree.visitCandidates(sweep, workspace, candidate -> search.test(normalOriginalIndices[candidate]));
        for (int index : extremeOriginalIndices) {
            search.test(index);
        }
        return search.best;
    }

    private static int[] appendIndex(int[] array, int size, int value) {
        int[] target = array;
        if (size == target.length) {
            target = Arrays.copyOf(target, Math.max(4, target.length * 2));
        }
        target[size] = value;
        return target;
    }

    private static boolean isExtreme(Vec vector) {
        return Math.abs(vector.x()) > EXTREME_COORDINATE
                || Math.abs(vector.y()) > EXTREME_COORDINATE
                || Math.abs(vector.z()) > EXTREME_COORDINATE;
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

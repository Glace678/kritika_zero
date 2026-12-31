// 【模块职责】只在静态场景加载时按 SAH 分组并把节点铺成连续数组。
// 【上游入口与下游输出】SahBvh 传入已冻结的包围盒；输出节点、叶子和工作栈容量。
// 【线程模型与不变量】排序、分桶和中间节点只属于这次构建，完成后即可释放。
// 【安全修改指南】几何相等时按原输入 ID；修改布局后跑原有布局哈希和独立扫描。

package org.jfzr.physics.geometry;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

final class SahBvhBuilder {
    record Layout(double[] nodeBounds, long[] nodeLinks, double[] leafBounds,
                  int[] leafIds, int stackCapacity) {}

    static Layout pack(List<Bounds3> bounds) {
        var builder = new SahBvhBuilder(bounds);
        return new Layout(builder.nodeBounds, builder.nodeLinks, builder.leafBounds,
                builder.leafIds, builder.stackCapacity);
    }

    private static final int BINS = 16;
    private static final int TARGET_LEAF_SIZE = 4;
    private static final int MEDIAN_FALLBACK_MIN_COUNT = 16;
    private static final int IMBALANCE_RATIO = 16;
    private static final int MAX_UNBALANCED_STREAK = 1;
    private static final int MAX_SAH_DEPTH = 24;

    private record Primitive(int id, Bounds3 bounds) {
    }

    private record Split(int axis, int bin, double min, double span, boolean halfScaled,
                         double cost, int leftCount) {
        int binOf(Bounds3 bounds) {
            return binIndex(bounds.centroid(axis), min, span, halfScaled);
        }
    }

    private static final class Bin {
        private int count;
        private Bounds3 bounds;

        void append(Bounds3 moreBounds, int moreCount) {
            if (moreCount == 0) {
                return;
            }
            if (bounds == null) {
                bounds = moreBounds;
            } else {
                bounds = bounds.merge(moreBounds);
            }
            count += moreCount;
        }
    }

    private static final class Node {
        private final int start;
        private final int end;
        private final int depth;
        private final int unbalancedStreak;
        private Bounds3 bounds;
        private int left = -1;
        private int right = -1;

        Node(int start, int end, int depth, int unbalancedStreak) {
            this.start = start;
            this.end = end;
            this.depth = depth;
            this.unbalancedStreak = unbalancedStreak;
        }
    }

    private final Primitive[] primitives;
    private final double[] nodeBounds;
    private final long[] nodeLinks;
    private final double[] leafBounds;
    private final int[] leafIds;
    private final int stackCapacity;

    private SahBvhBuilder(List<Bounds3> bounds) {
        primitives = new Primitive[bounds.size()];
        for (int index = 0; index < primitives.length; index++) {
            primitives[index] = new Primitive(index, bounds.get(index));
        }
        List<Node> built = new ArrayList<>();
        stackCapacity = build(built);
        nodeBounds = new double[Math.multiplyExact(built.size(), 8)];
        nodeLinks = new long[built.size()];
        flattenTiles(built);

        leafBounds = new double[Math.multiplyExact(primitives.length, 8)];
        leafIds = new int[primitives.length];
        for (int index = 0; index < primitives.length; index++) {
            Primitive primitive = primitives[index];
            storeBounds(leafBounds, index, primitive.bounds);
            leafIds[index] = primitive.id;
        }
    }

    /**
     * Pairs of siblings are emitted together in bounded three-level subtree tiles.
     * Pending tiles contain one root (the scene root) or an original sibling pair.
     */
    private void flattenTiles(List<Node> built) {
        if (built.isEmpty()) {
            return;
        }
        TileOrder order = new TileOrder(built.size());
        order.pack(built);
        for (int index = 0; index < built.size(); index++) {
            Node node = built.get(order.packedToOriginal[index]);
            storeBounds(nodeBounds, index, node.bounds);
            int first = node.left < 0 ? ~node.start : order.originalToPacked[node.left];
            int second = node.left < 0 ? node.end : order.originalToPacked[node.right];
            nodeLinks[index] = (Integer.toUnsignedLong(second) << 32) | Integer.toUnsignedLong(first);
        }
    }

    private static final class TileOrder {
        private final int[] packedToOriginal;
        private final int[] originalToPacked;
        private final int[] tileRoots;
        private final int[] local = new int[14];
        private int pending = 1;
        private int assigned = 0;

        TileOrder(int size) {
            packedToOriginal = new int[size];
            originalToPacked = new int[size];
            tileRoots = new int[size];
        }

        void pack(List<Node> built) {
            for (int tile = 0; tile < pending; tile++) {
                packTile(built, tile);
            }
            if (assigned != built.size()) {
                throw new IllegalStateException("incomplete tiled BVH");
            }
        }

        private void packTile(List<Node> built, int tile) {
            int root = tileRoots[tile];
            local[0] = root;
            int end = 1;
            if (tile != 0) {
                local[end++] = root + 1;
            }
            int begin = 0;
            for (int level = 0; level < 3; level++) {
                int currentEnd = end;
                for (int entry = begin; entry < currentEnd; entry++) {
                    int original = local[entry];
                    originalToPacked[original] = assigned;
                    packedToOriginal[assigned++] = original;
                    int child = built.get(original).left;
                    if (child < 0) {
                        continue;
                    }
                    if (level == 2) {
                        tileRoots[pending++] = child;
                    } else {
                        local[end++] = child;
                        local[end++] = child + 1;
                    }
                }
                begin = currentEnd;
            }
        }
    }

    private static void storeBounds(double[] destination, int index, Bounds3 bounds) {
        int offset = index << 3;
        destination[offset] = bounds.min().x();
        destination[offset + 1] = bounds.max().x();
        destination[offset + 2] = bounds.min().y();
        destination[offset + 3] = bounds.max().y();
        destination[offset + 4] = bounds.min().z();
        destination[offset + 5] = bounds.max().z();
    }

    private int build(List<Node> built) {
        if (primitives.length == 0) {
            return 1;
        }
        ArrayDeque<Node> pending = new ArrayDeque<>();
        built.add(new Node(0, primitives.length, 1, 0));
        pending.push(built.getFirst());
        int maxDepth = 1;
        while (!pending.isEmpty()) {
            Node node = pending.pop();
            node.bounds = computeBounds(node.start, node.end);
            splitNode(node, built, pending);
            maxDepth = Math.max(maxDepth, node.depth);
        }
        return maxDepth;
    }

    private record SplitChoice(int middle, int leftStreak, int rightStreak) {}

    private void splitNode(Node node, List<Node> built, ArrayDeque<Node> pending) {
        int count = node.end - node.start;
        if (count <= TARGET_LEAF_SIZE) {
            return;
        }
        double parentArea = node.bounds.area();
        if (parentArea == 0) {
            return;
        }
        double areaScale = areaScaleFor(node.bounds, parentArea, count);
        double effectiveParentArea = effectiveArea(node.bounds, areaScale);
        Split split = bestSplit(node, areaScale, effectiveParentArea);
        SplitChoice choice = resolveSplit(node, count, split, areaScale, effectiveParentArea);
        if (choice == null) {
            return;
        }
        node.left = built.size();
        built.add(new Node(node.start, choice.middle(), node.depth + 1, choice.leftStreak()));
        node.right = built.size();
        built.add(new Node(choice.middle(), node.end, node.depth + 1, choice.rightStreak()));
        pending.push(built.get(node.right));
        pending.push(built.get(node.left));
    }

    private SplitChoice resolveSplit(Node node, int count, Split split,
                                     double areaScale, double parentArea) {
        boolean scaleUnderflow = areaScale > 0 && parentArea == 0;
        if (split == null || scaleUnderflow) {
            return medianChoice(node, count);
        }
        if (split.cost >= count * parentArea) {
            return null;
        }
        int rightCount = count - split.leftCount;
        int minSide = Math.min(split.leftCount, rightCount);
        boolean unbalanced = count >= MEDIAN_FALLBACK_MIN_COUNT
                && minSide * IMBALANCE_RATIO < count;
        if (shouldUseMedian(node, unbalanced)) {
            return medianChoice(node, count);
        }
        int middle = partition(node, split);
        if (middle == node.start || middle == node.end) {
            throw new IllegalStateException("SAH partition does not match bin counts");
        }
        return sahChoice(node, middle, unbalanced);
    }

    private static boolean shouldUseMedian(Node node, boolean unbalanced) {
        if (node.depth >= MAX_SAH_DEPTH) {
            return true;
        }
        return unbalanced && node.unbalancedStreak >= MAX_UNBALANCED_STREAK;
    }

    private static SplitChoice sahChoice(Node node, int middle, boolean unbalanced) {
        if (!unbalanced) {
            return new SplitChoice(middle, 0, 0);
        }
        int leftCount = middle - node.start;
        int rightCount = node.end - middle;
        int nextStreak = node.unbalancedStreak + 1;
        int leftStreak = leftCount >= rightCount ? nextStreak : 0;
        int rightStreak = rightCount >= leftCount ? nextStreak : 0;
        return new SplitChoice(middle, leftStreak, rightStreak);
    }

    private SplitChoice medianChoice(Node node, int count) {
        int axis = longestCentroidAxis(node);
        if (axis < 0) {
            return null;
        }
        Arrays.sort(primitives, node.start, node.end, (a, b) -> {
            int cmp = Double.compare(a.bounds.centroid(axis), b.bounds.centroid(axis));
            return cmp != 0 ? cmp : Integer.compare(a.id, b.id);
        });
        int middle = node.start + (count >>> 1);
        return new SplitChoice(middle, 0, 0);
    }

    private int longestCentroidAxis(Node node) {
        int bestAxis = -1;
        double bestHalfSpan = 0;
        for (int axis = 0; axis < 3; axis++) {
            double halfSpan = centroidHalfSpan(node, axis);
            if (halfSpan > bestHalfSpan) {
                bestHalfSpan = halfSpan;
                bestAxis = axis;
            }
        }
        return bestAxis;
    }

    private double centroidHalfSpan(Node node, int axis) {
        double min = Double.POSITIVE_INFINITY;
        double max = Double.NEGATIVE_INFINITY;
        for (int index = node.start; index < node.end; index++) {
            double center = primitives[index].bounds.centroid(axis);
            min = Math.min(min, center);
            max = Math.max(max, center);
        }
        double halfSpan = max * 0.5 - min * 0.5;
        if (halfSpan > 0) {
            return halfSpan;
        }
        return max > min ? Double.MIN_VALUE : 0.0;
    }

    private static double areaScaleFor(Bounds3 bounds, double parentArea, int count) {
        if (Double.isFinite(parentArea) && Double.isFinite(count * parentArea)) {
            return 0.0;
        }
        return bounds.maxHalfExtent();
    }

    private static double effectiveArea(Bounds3 bounds, double areaScale) {
        return areaScale > 0 ? bounds.normalizedArea(areaScale) : bounds.area();
    }

    private Bounds3 computeBounds(int start, int end) {
        Bounds3 bounds = primitives[start].bounds;
        for (int index = start + 1; index < end; index++) {
            bounds = bounds.merge(primitives[index].bounds);
        }
        return bounds;
    }

    private Split bestSplit(Node node, double areaScale, double parentArea) {
        Split best = null;
        for (int axis = 0; axis < 3; axis++) {
            Split candidate = bestAxisSplit(node, axis, areaScale, parentArea);
            if (candidate != null && (best == null || candidate.cost < best.cost)) {
                best = candidate;
            }
        }
        return best;
    }

    private Split bestAxisSplit(Node node, int axis, double areaScale, double parentArea) {
        double min = Double.POSITIVE_INFINITY;
        double max = Double.NEGATIVE_INFINITY;
        for (int index = node.start; index < node.end; index++) {
            double center = primitives[index].bounds.centroid(axis);
            min = Math.min(min, center);
            max = Math.max(max, center);
        }
        double span = max - min;
        if (!(span > 0)) {
            return null;
        }
        boolean halfScaled = !Double.isFinite(span);
        double binMin = halfScaled ? min * 0.5 : min;
        double binSpan = halfScaled ? max * 0.5 - binMin : span;
        if (!(binSpan > 0)) {
            return null;
        }
        Bin[] bins = populateBins(node, axis, binMin, binSpan, halfScaled);
        Boundary best = minimumCostBoundary(bins, areaScale);
        if (best == null) {
            return null;
        }
        return new Split(axis, best.index(), binMin, binSpan, halfScaled,
                parentArea + best.cost(), best.leftCount());
    }

    private Bin[] populateBins(Node node, int axis, double binMin,
                               double binSpan, boolean halfScaled) {
        Bin[] bins = new Bin[BINS];
        Arrays.setAll(bins, index -> new Bin());
        for (int index = node.start; index < node.end; index++) {
            Bounds3 bounds = primitives[index].bounds;
            int bin = binIndex(bounds.centroid(axis), binMin, binSpan, halfScaled);
            bins[bin].append(bounds, 1);
        }
        return bins;
    }

    private static int binIndex(double centroid, double min, double span, boolean halfScaled) {
        double offset = halfScaled ? centroid * 0.5 - min : centroid - min;
        int raw = (int) ((offset / span) * BINS);
        if (raw < 0) {
            return 0;
        }
        return Math.min(BINS - 1, raw);
    }

    private record Boundary(int index, double cost, int leftCount) {}

    private static Boundary minimumCostBoundary(Bin[] bins, double areaScale) {
        int[] rightCount = new int[BINS];
        double[] rightArea = new double[BINS];
        Bin right = new Bin();
        for (int bin = BINS - 1; bin >= 0; bin--) {
            rightCount[bin] = right.count;
            rightArea[bin] = right.count == 0 ? 0 : effectiveArea(right.bounds, areaScale);
            right.append(bins[bin].bounds, bins[bin].count);
        }

        Bin left = new Bin();
        int bestBin = -1;
        int bestLeftCount = 0;
        double bestCost = Double.POSITIVE_INFINITY;
        for (int bin = 0; bin < BINS - 1; bin++) {
            left.append(bins[bin].bounds, bins[bin].count);
            if (left.count == 0 || rightCount[bin] == 0) {
                continue;
            }
            double cost = left.count * effectiveArea(left.bounds, areaScale)
                    + rightCount[bin] * rightArea[bin];
            if (cost < bestCost) {
                bestCost = cost;
                bestBin = bin;
                bestLeftCount = left.count;
            }
        }
        return bestBin < 0 ? null : new Boundary(bestBin, bestCost, bestLeftCount);
    }

    private int partition(Node node, Split split) {
        int left = node.start;
        int right = node.end - 1;
        while (left <= right) {
            if (split.binOf(primitives[left].bounds) <= split.bin) {
                left++;
            } else {
                Primitive moved = primitives[left];
                primitives[left] = primitives[right];
                primitives[right] = moved;
                right--;
            }
        }
        return left;
    }

}

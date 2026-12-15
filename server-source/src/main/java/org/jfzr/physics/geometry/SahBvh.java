// 【模块职责】按表面积代价构建静态包围盒树并查首次候选。
// 【上游入口与下游输出】StaticConvexScene、LegacySweptScene 传入 AABB 与独立查询工作区。
// 【线程模型与不变量】树不可变；工作区不能并发共享，并列按原 ID。
// 【安全修改指南（供人类与轻量 AI 阅读）】改分割须在全量扫描旁路验证不漏、同时间并列不漂移。

package org.jfzr.physics.geometry;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.jfzr.physics.geometry.Bounds3.Sweep;

/**
 * Immutable 16-bin surface-area heuristic BVH over static world AABBs in metres.
 * Child ranges partition the original IDs; nearest-hit ties select the lowest original ID.
 * Query workspaces are caller-owned: use a different workspace for each concurrent query.
 */
public final class SahBvh {
    private static final int BINS = 16;
    private static final int TARGET_LEAF_SIZE = 4;

    private record Primitive(int id, Bounds3 bounds) {
    }

    private record Split(int axis, int bin, double min, double span, double cost) {
        int binOf(Bounds3 bounds) {
            return binIndex(bounds.centroid(axis), min, span);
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
        private Bounds3 bounds;
        private int left = -1;
        private int right = -1;

        Node(int start, int end, int depth) {
            this.start = start;
            this.end = end;
            this.depth = depth;
        }
    }

    public record Hit(int id, double time, int nodeTests, int primitiveTests) {
        public boolean found() {
            return id >= 0;
        }
    }

    @FunctionalInterface
    public interface CandidateVisitor {
        void accept(int id);
    }

    public static final class Workspace {
        private final int[] nodes;
        private final double[] entries;
        private final SweepSlabs slabs = new SweepSlabs();

        private Workspace(int size) {
            nodes = new int[size];
            entries = new double[size];
        }
    }

    private final Primitive[] primitives;
    private final double[] nodeBounds;
    private final long[] nodeLinks;
    private final double[] leafBounds;
    private final int[] leafIds;
    private final int stackCapacity;

    public SahBvh(List<Bounds3> bounds) {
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
        int size = built.size();
        if (size == 0) {
            return;
        }

        int[] packedToOriginal = new int[size];
        int[] originalToPacked = new int[size];
        int[] tileRoots = new int[size];
        int[] local = new int[14];
        int pending = 1;
        int assigned = 0;
        for (int tile = 0; tile < pending; tile++) {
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
                    int old = local[entry];
                    originalToPacked[old] = assigned;
                    packedToOriginal[assigned++] = old;
                    int child = built.get(old).left;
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
        if (assigned != size) {
            throw new IllegalStateException("incomplete tiled BVH");
        }

        for (int index = 0; index < size; index++) {
            Node node = built.get(packedToOriginal[index]);
            storeBounds(nodeBounds, index, node.bounds);
            int first = node.left < 0 ? ~node.start : originalToPacked[node.left];
            int second = node.left < 0 ? node.end : originalToPacked[node.right];
            nodeLinks[index] = (Integer.toUnsignedLong(second) << 32) | Integer.toUnsignedLong(first);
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
        built.add(new Node(0, primitives.length, 1));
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

    private void splitNode(Node node, List<Node> built, ArrayDeque<Node> pending) {
        int count = node.end - node.start;
        if (count <= TARGET_LEAF_SIZE || node.bounds.area() == 0) {
            return;
        }
        Split split = bestSplit(node);
        if (split == null || split.cost >= count * node.bounds.area()) {
            return;
        }
        int middle = partition(node, split);
        if (middle == node.start || middle == node.end) {
            throw new IllegalStateException("SAH partition does not match bin counts");
        }
        node.left = built.size();
        built.add(new Node(node.start, middle, node.depth + 1));
        node.right = built.size();
        built.add(new Node(middle, node.end, node.depth + 1));
        pending.push(built.get(node.right));
        pending.push(built.get(node.left));
    }

    private Bounds3 computeBounds(int start, int end) {
        Bounds3 bounds = primitives[start].bounds;
        for (int index = start + 1; index < end; index++) {
            bounds = bounds.merge(primitives[index].bounds);
        }
        return bounds;
    }

    private Split bestSplit(Node node) {
        Split best = null;
        for (int axis = 0; axis < 3; axis++) {
            Split candidate = bestAxisSplit(node, axis);
            if (candidate != null && (best == null || candidate.cost < best.cost)) {
                best = candidate;
            }
        }
        return best;
    }

    private Split bestAxisSplit(Node node, int axis) {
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
        Bin[] bins = new Bin[BINS];
        Arrays.setAll(bins, index -> new Bin());
        for (int index = node.start; index < node.end; index++) {
            Bounds3 bounds = primitives[index].bounds;
            bins[binIndex(bounds.centroid(axis), min, span)].append(bounds, 1);
        }
        int bestBin = minimumCostBoundary(bins);
        if (bestBin < 0) {
            return null;
        }
        return new Split(axis, bestBin, min, span, node.bounds.area() + partitionCost(bins, bestBin));
    }

    private static int binIndex(double centroid, double min, double span) {
        return Math.min(BINS - 1, (int) (((centroid - min) / span) * BINS));
    }

    private static int minimumCostBoundary(Bin[] bins) {
        Bin[] suffix = new Bin[BINS];
        Bin right = new Bin();
        for (int bin = BINS - 1; bin >= 0; bin--) {
            suffix[bin] = new Bin();
            suffix[bin].append(right.bounds, right.count);
            right.append(bins[bin].bounds, bins[bin].count);
        }
        Bin left = new Bin();
        int bestBin = -1;
        double bestCost = Double.POSITIVE_INFINITY;
        for (int bin = 0; bin < BINS - 1; bin++) {
            left.append(bins[bin].bounds, bins[bin].count);
            right = suffix[bin];
            if (left.count != 0 && right.count != 0) {
                double cost = left.count * left.bounds.area() + right.count * right.bounds.area();
                if (cost < bestCost) {
                    bestCost = cost;
                    bestBin = bin;
                }
            }
        }
        return bestBin;
    }

    private static double partitionCost(Bin[] bins, int boundary) {
        Bin left = new Bin();
        Bin right = new Bin();
        for (int index = 0; index < BINS; index++) {
            if (index <= boundary) {
                left.append(bins[index].bounds, bins[index].count);
            } else {
                right.append(bins[index].bounds, bins[index].count);
            }
        }
        return left.count * left.bounds.area() + right.count * right.bounds.area();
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

    public Workspace workspace() {
        return new Workspace(stackCapacity);
    }

    public Hit nearest(Sweep sweep, Workspace workspace) {
        if (nodeLinks.length == 0) {
            return new Hit(-1, sweep.duration(), 0, 0);
        }
        return traverseNearest(sweep, workspace);
    }

    /** Enumerates all broad-phase hits; the visitor must not reenter with the same workspace. */
    public void visitCandidates(Sweep sweep, Workspace workspace, CandidateVisitor visitor) {
        if (visitor == null) {
            throw new IllegalArgumentException("missing candidate visitor");
        }
        if (nodeLinks.length != 0) {
            traverseCandidates(sweep, workspace, visitor);
        }
    }

    private Hit traverseNearest(Sweep sweep, Workspace workspace) {
        if (workspace.nodes.length < stackCapacity) {
            throw new IllegalArgumentException("workspace is too small for this tree");
        }
        SweepSlabs slabs = workspace.slabs;
        slabs.reset(sweep);
        int[] stackNodes = workspace.nodes;
        double[] stackEntries = workspace.entries;
        double limit = sweep.duration();
        if (!(slabs.entry(nodeBounds, 0, limit) <= limit)) {
            return new Hit(-1, limit, 1, 0);
        }
        int stackSize = 0;
        int node = 0;
        int winner = -1;
        int nodeTests = 1;
        int primitiveTests = 0;
        for (;;) {
            long link = nodeLinks[node];
            int left = (int) link;
            int right = (int) (link >>> 32);
            if (left >= 0) {
                double leftEntry = slabs.entry(nodeBounds, left, limit);
                double rightEntry = slabs.entry(nodeBounds, right, limit);
                nodeTests += 2;
                boolean leftFirst = leftEntry <= rightEntry;
                double farEntry = leftFirst ? rightEntry : leftEntry;
                if (farEntry <= limit) {
                    stackNodes[stackSize] = leftFirst ? right : left;
                    stackEntries[stackSize++] = farEntry;
                }
                double nearEntry = leftFirst ? leftEntry : rightEntry;
                if (nearEntry <= limit) {
                    node = leftFirst ? left : right;
                    continue;
                }
            } else {
                int start = ~left;
                primitiveTests += right - start;
                for (int index = start; index < right; index++) {
                    double entry = slabs.entry(leafBounds, index, limit);
                    if (entry > limit) {
                        continue;
                    }
                    int id = leafIds[index];
                    if (entry < limit || winner < 0 || id < winner) {
                        limit = entry;
                        winner = id;
                    }
                }
            }
            do {
                if (stackSize == 0) {
                    return new Hit(winner, limit, nodeTests, primitiveTests);
                }
                stackSize--;
            } while (stackEntries[stackSize] > limit);
            node = stackNodes[stackSize];
        }
    }

    private void traverseCandidates(Sweep sweep, Workspace workspace, CandidateVisitor visitor) {
        if (workspace.nodes.length < stackCapacity) {
            throw new IllegalArgumentException("workspace is too small for this tree");
        }
        SweepSlabs slabs = workspace.slabs;
        slabs.reset(sweep);
        int[] stackNodes = workspace.nodes;
        double limit = sweep.duration();
        if (!(slabs.entry(nodeBounds, 0, limit) <= limit)) {
            return;
        }
        int stackSize = 0;
        int node = 0;
        for (;;) {
            long link = nodeLinks[node];
            int left = (int) link;
            int right = (int) (link >>> 32);
            if (left >= 0) {
                double leftEntry = slabs.entry(nodeBounds, left, limit);
                double rightEntry = slabs.entry(nodeBounds, right, limit);
                boolean leftFirst = leftEntry <= rightEntry;
                double farEntry = leftFirst ? rightEntry : leftEntry;
                if (farEntry <= limit) {
                    stackNodes[stackSize++] = leftFirst ? right : left;
                }
                double nearEntry = leftFirst ? leftEntry : rightEntry;
                if (nearEntry <= limit) {
                    node = leftFirst ? left : right;
                    continue;
                }
            } else {
                for (int index = ~left; index < right; index++) {
                    if (slabs.entry(leafBounds, index, limit) <= limit) {
                        visitor.accept(leafIds[index]);
                    }
                }
            }
            if (stackSize == 0) {
                return;
            }
            node = stackNodes[--stackSize];
        }
    }

    /** Scalar sweep inputs, reset on each traversal and owned by one workspace. */
    private static final class SweepSlabs {
        private double originX;
        private double originY;
        private double originZ;
        private double halfX;
        private double halfY;
        private double halfZ;
        private double velocityX;
        private double velocityY;
        private double velocityZ;
        private boolean singleAxis;
        private int stat1Offset;
        private int stat2Offset;
        private int moveNearOffset;
        private int moveFarOffset;
        private double stat1Half;
        private double stat1Origin;
        private double stat2Half;
        private double stat2Origin;
        private double moveNearHalf;
        private double moveFarHalf;
        private double moveOrigin;
        private double moveVelocity;

        void reset(Sweep sweep) {
            originX = sweep.origin().x();
            originY = sweep.origin().y();
            originZ = sweep.origin().z();
            halfX = sweep.halfExtent().x();
            halfY = sweep.halfExtent().y();
            halfZ = sweep.halfExtent().z();
            velocityX = sweep.velocity().x();
            velocityY = sweep.velocity().y();
            velocityZ = sweep.velocity().z();
            configureSingleAxis();
        }

        private void configureSingleAxis() {
            if (velocityX != 0 && velocityY == 0 && velocityZ == 0) {
                setSingleAxis(2, halfY, originY, 4, halfZ, originZ, 0, halfX, originX, velocityX);
            } else if (velocityX == 0 && velocityY != 0 && velocityZ == 0) {
                setSingleAxis(0, halfX, originX, 4, halfZ, originZ, 2, halfY, originY, velocityY);
            } else if (velocityX == 0 && velocityY == 0 && velocityZ != 0) {
                setSingleAxis(0, halfX, originX, 2, halfY, originY, 4, halfZ, originZ, velocityZ);
            } else {
                singleAxis = false;
            }
        }

        private void setSingleAxis(int s1, double h1, double o1, int s2, double h2, double o2,
                                   int m0, double hm, double om, double vm) {
            singleAxis = true;
            stat1Offset = s1;
            stat1Half = h1;
            stat1Origin = o1;
            stat2Offset = s2;
            stat2Half = h2;
            stat2Origin = o2;
            boolean positive = vm > 0;
            moveNearOffset = positive ? m0 : m0 + 1;
            moveFarOffset = positive ? m0 + 1 : m0;
            moveNearHalf = positive ? -hm : hm;
            moveFarHalf = -moveNearHalf;
            moveOrigin = om;
            moveVelocity = vm;
        }

        double entry(double[] bounds, int index, double limit) {
            if (singleAxis) {
                return entrySingleAxis(bounds, index, limit);
            }
            return entryMultiAxis(bounds, index, limit);
        }

        private double entrySingleAxis(double[] bounds, int index, double limit) {
            int offset = index << 3;
            int s1 = offset + stat1Offset;
            if (bounds[s1] - stat1Half - stat1Origin > 0 || bounds[s1 + 1] + stat1Half - stat1Origin < 0) {
                return Double.POSITIVE_INFINITY;
            }
            int s2 = offset + stat2Offset;
            if (bounds[s2] - stat2Half - stat2Origin > 0 || bounds[s2 + 1] + stat2Half - stat2Origin < 0) {
                return Double.POSITIVE_INFINITY;
            }
            double first = (bounds[offset + moveNearOffset] + moveNearHalf - moveOrigin) / moveVelocity;
            double last = (bounds[offset + moveFarOffset] + moveFarHalf - moveOrigin) / moveVelocity;
            double entry = first > 0 ? first : 0;
            double exit = last < limit ? last : limit;
            return entry > exit ? Double.POSITIVE_INFINITY : entry;
        }

        private double entryMultiAxis(double[] bounds, int index, double limit) {
            int offset = index << 3;
            double entry = 0;
            double exit = limit;
            double xLow = bounds[offset] - halfX - originX;
            double xHigh = bounds[offset + 1] + halfX - originX;
            if (velocityX == 0) {
                if (xLow > 0 || xHigh < 0) {
                    return Double.POSITIVE_INFINITY;
                }
            } else {
                double first = (velocityX > 0 ? xLow : xHigh) / velocityX;
                double last = (velocityX > 0 ? xHigh : xLow) / velocityX;
                entry = first > entry ? first : entry;
                exit = last < exit ? last : exit;
                if (entry > exit) {
                    return Double.POSITIVE_INFINITY;
                }
            }
            double yLow = bounds[offset + 2] - halfY - originY;
            double yHigh = bounds[offset + 3] + halfY - originY;
            if (velocityY == 0) {
                if (yLow > 0 || yHigh < 0) {
                    return Double.POSITIVE_INFINITY;
                }
            } else {
                double first = (velocityY > 0 ? yLow : yHigh) / velocityY;
                double last = (velocityY > 0 ? yHigh : yLow) / velocityY;
                entry = first > entry ? first : entry;
                exit = last < exit ? last : exit;
                if (entry > exit) {
                    return Double.POSITIVE_INFINITY;
                }
            }
            double zLow = bounds[offset + 4] - halfZ - originZ;
            double zHigh = bounds[offset + 5] + halfZ - originZ;
            if (velocityZ == 0) {
                if (zLow > 0 || zHigh < 0) {
                    return Double.POSITIVE_INFINITY;
                }
                return entry;
            }
            double first = (velocityZ > 0 ? zLow : zHigh) / velocityZ;
            double last = (velocityZ > 0 ? zHigh : zLow) / velocityZ;
            entry = first > entry ? first : entry;
            exit = last < exit ? last : exit;
            return entry > exit ? Double.POSITIVE_INFINITY : entry;
        }
    }

    public Hit nearestLinear(Sweep sweep) {
        Search search = new Search(sweep, null, null);
        search.scan(0, primitives.length);
        return search.result();
    }

    private final class Search {
        private final Sweep sweep;
        private final Workspace workspace;
        private final CandidateVisitor visitor;
        private int size;
        private int id = -1;
        private double limit;
        private int nodeTests;
        private int primitiveTests;

        Search(Sweep sweep, Workspace workspace, CandidateVisitor visitor) {
            this.sweep = sweep;
            this.workspace = workspace;
            this.visitor = visitor;
            limit = sweep.duration();
        }

        void scan(int start, int end) {
            for (int index = start; index < end; index++) {
                Primitive primitive = primitives[index];
                double entry = primitive.bounds.entryTime(sweep, limit);
                primitiveTests++;
                if (visitor != null) {
                    if (entry <= limit) {
                        visitor.accept(primitive.id);
                    }
                } else if (entry < limit || (entry == limit && (id < 0 || primitive.id < id))) {
                    id = primitive.id;
                    limit = entry;
                }
            }
        }

        Hit result() {
            return new Hit(id, limit, nodeTests, primitiveTests);
        }
    }
}

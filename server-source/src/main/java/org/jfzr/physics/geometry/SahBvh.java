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
        nodeBounds = new double[Math.multiplyExact(built.size(), 6)];
        nodeLinks = new long[built.size()];
        flattenTiles(built);

        leafBounds = new double[Math.multiplyExact(primitives.length, 6)];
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
        int offset = index * 6;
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
        return traverse(sweep, workspace, null);
    }

    /** Enumerates all broad-phase hits; the visitor must not reenter with the same workspace. */
    public void visitCandidates(Sweep sweep, Workspace workspace, CandidateVisitor visitor) {
        if (visitor == null) {
            throw new IllegalArgumentException("missing candidate visitor");
        }
        if (nodeLinks.length != 0) {
            traverse(sweep, workspace, visitor);
        }
    }

    private Hit traverse(Sweep sweep, Workspace workspace, CandidateVisitor visitor) {
        if (workspace.nodes.length < stackCapacity) {
            throw new IllegalArgumentException("workspace is too small for this tree");
        }
        SweepSlabs slabs = workspace.slabs;
        slabs.reset(sweep);
        int[] stackNodes = workspace.nodes;
        double[] stackEntries = workspace.entries;
        double limit = sweep.duration();
        double rootEntry = slabs.entry(nodeBounds, 0, limit);
        if (!(rootEntry <= limit)) {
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
            // Negative low word marks a leaf; its complement is the first primitive.
            if (left >= 0) {
                double leftEntry = slabs.entry(nodeBounds, left, limit);
                double rightEntry = slabs.entry(nodeBounds, right, limit);
                nodeTests += 2;
                // Test both children once, then travel directly into the nearer one.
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
                    int id = leafIds[index];
                    if (visitor != null) {
                        emitCandidate(visitor, id, entry, limit);
                        continue;
                    }
                    if (entry < limit || (entry == limit && (winner < 0 || id < winner))) {
                        limit = entry;
                        winner = id;
                    }
                }
            }
            // Discard deferred nodes made unreachable by a nearer primitive hit.
            do {
                if (stackSize == 0) {
                    return new Hit(winner, limit, nodeTests, primitiveTests);
                }
                stackSize--;
            } while (stackEntries[stackSize] > limit);
            node = stackNodes[stackSize];
        }
    }

    private static void emitCandidate(CandidateVisitor visitor, int primitiveId,
                                      double entryTime, double limit) {
        if (entryTime <= limit) {
            visitor.accept(primitiveId);
        }
    }

    /** Scalar sweep inputs, reset on each traversal and owned by one workspace. */
    private static final class SweepSlabs {
        private double originX;
        private double originY;
        private double originZ;
        private double halfExtentX;
        private double halfExtentY;
        private double halfExtentZ;
        private double velocityX;
        private double velocityY;
        private double velocityZ;

        void reset(Sweep sweep) {
            originX = sweep.origin().x();
            originY = sweep.origin().y();
            originZ = sweep.origin().z();
            halfExtentX = sweep.halfExtent().x();
            halfExtentY = sweep.halfExtent().y();
            halfExtentZ = sweep.halfExtent().z();
            velocityX = sweep.velocity().x();
            velocityY = sweep.velocity().y();
            velocityZ = sweep.velocity().z();
        }

        double entry(double[] bounds, int index, double limit) {
            int offset = index * 6;
            // Test stationary slabs without divisions, preserving the original arithmetic order.
            double xLow = bounds[offset] - halfExtentX - originX;
            double xHigh = bounds[offset + 1] + halfExtentX - originX;
            if (velocityX == 0 && (xLow > 0 || xHigh < 0)) {
                return Double.POSITIVE_INFINITY;
            }
            double yLow = bounds[offset + 2] - halfExtentY - originY;
            double yHigh = bounds[offset + 3] + halfExtentY - originY;
            if (velocityY == 0 && (yLow > 0 || yHigh < 0)) {
                return Double.POSITIVE_INFINITY;
            }
            double zLow = bounds[offset + 4] - halfExtentZ - originZ;
            double zHigh = bounds[offset + 5] + halfExtentZ - originZ;
            if (velocityZ == 0 && (zLow > 0 || zHigh < 0)) {
                return Double.POSITIVE_INFINITY;
            }

            // A disjoint partial interval cannot be repaired by any remaining axis.
            double entry = 0;
            double exit = limit;
            if (velocityX != 0) {
                double first = (velocityX > 0 ? xLow : xHigh) / velocityX;
                double last = (velocityX > 0 ? xHigh : xLow) / velocityX;
                if (first > entry) {
                    entry = first;
                }
                if (last < exit) {
                    exit = last;
                }
                if (entry > exit) {
                    return Double.POSITIVE_INFINITY;
                }
            }
            if (velocityY != 0) {
                double first = (velocityY > 0 ? yLow : yHigh) / velocityY;
                double last = (velocityY > 0 ? yHigh : yLow) / velocityY;
                if (first > entry) {
                    entry = first;
                }
                if (last < exit) {
                    exit = last;
                }
                if (entry > exit) {
                    return Double.POSITIVE_INFINITY;
                }
            }
            if (velocityZ != 0) {
                double first = (velocityZ > 0 ? zLow : zHigh) / velocityZ;
                double last = (velocityZ > 0 ? zHigh : zLow) / velocityZ;
                if (first > entry) {
                    entry = first;
                }
                if (last < exit) {
                    exit = last;
                }
            }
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

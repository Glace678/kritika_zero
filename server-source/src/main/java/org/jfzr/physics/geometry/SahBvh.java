// 【模块职责】按表面积代价构建静态包围盒树并查首次候选。
// 【上游入口与下游输出】StaticConvexScene、LegacySweptScene 传入 AABB 与独立查询工作区。
// 【线程模型与不变量】树不可变；工作区不能并发共享，并列按原 ID。
// 【安全修改指南（供人类与轻量 AI 阅读）】改分割须在全量扫描旁路验证不漏、同时间并列不漂移。

package org.jfzr.physics.geometry;

import java.util.List;
import org.jfzr.physics.geometry.Bounds3.Sweep;

/**
 * Immutable 16-bin surface-area heuristic BVH over static world AABBs in metres.
 * Child ranges partition the original IDs; nearest-hit ties select the lowest original ID.
 * Query workspaces are caller-owned: use a different workspace for each concurrent query.
 */
public final class SahBvh {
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

        private int pending;
        private int nearestId;
        private double nearestTime;

        private Workspace(int size) {
            nodes = new int[size];
            entries = new double[size];
        }

        private void begin(Sweep sweep, int required) {
            if (nodes.length < required) {
                throw new IllegalArgumentException("workspace is too small for this tree");
            }
            pending = 0;
            nearestId = -1;
            nearestTime = sweep.duration();
            slabs.reset(sweep);
        }

        private int firstChild(double[] bounds, int left, int right, double limit) {
            double leftEntry = slabs.entry(bounds, left, limit);
            double rightEntry = slabs.entry(bounds, right, limit);
            boolean leftFirst = leftEntry <= rightEntry;
            double farEntry = leftFirst ? rightEntry : leftEntry;
            if (farEntry <= limit) {
                nodes[pending] = leftFirst ? right : left;
                entries[pending] = farEntry;
                pending++;
            }
            double nearEntry = leftFirst ? leftEntry : rightEntry;
            if (nearEntry <= limit) {
                return leftFirst ? left : right;
            }
            return -1;
        }

        private int nextNode(double limit) {
            while (pending > 0) {
                pending--;
                if (entries[pending] <= limit) {
                    return nodes[pending];
                }
            }
            return -1;
        }
    }

    // Keep only the immutable bounds for the independent scalar reference, not the build objects.
    private final List<Bounds3> originalBounds;
    private final double[] nodeBounds;
    private final long[] nodeLinks;
    private final double[] leafBounds;
    private final int[] leafIds;
    private final int stackCapacity;

    public SahBvh(List<Bounds3> bounds) {
        originalBounds = List.copyOf(bounds);
        var layout = SahBvhBuilder.pack(originalBounds);
        nodeBounds = layout.nodeBounds();
        nodeLinks = layout.nodeLinks();
        leafBounds = layout.leafBounds();
        leafIds = layout.leafIds();
        stackCapacity = layout.stackCapacity();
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
        workspace.begin(sweep, stackCapacity);
        if (!(workspace.slabs.entry(nodeBounds, 0, workspace.nearestTime) <= workspace.nearestTime)) {
            return new Hit(-1, workspace.nearestTime, 1, 0);
        }
        int nodeTests = 1;
        int primitiveTests = 0;
        int node = 0;
        while (node >= 0) {
            long link = nodeLinks[node];
            int left = (int) link;
            int right = (int) (link >>> 32);
            if (left >= 0) {
                nodeTests += 2;
                node = workspace.firstChild(nodeBounds, left, right, workspace.nearestTime);
                if (node >= 0) {
                    continue;
                }
            } else {
                int start = ~left;
                primitiveTests += right - start;
                nearestInLeaf(workspace, start, right);
            }
            node = workspace.nextNode(workspace.nearestTime);
        }
        return new Hit(workspace.nearestId, workspace.nearestTime, nodeTests, primitiveTests);
    }

    private void nearestInLeaf(Workspace workspace, int start, int end) {
        for (int index = start; index < end; index++) {
            double entry = workspace.slabs.entry(leafBounds, index, workspace.nearestTime);
            if (entry > workspace.nearestTime) {
                continue;
            }
            int id = leafIds[index];
            if (entry < workspace.nearestTime || workspace.nearestId < 0 || id < workspace.nearestId) {
                workspace.nearestTime = entry;
                workspace.nearestId = id;
            }
        }
    }

    private void traverseCandidates(Sweep sweep, Workspace workspace, CandidateVisitor visitor) {
        workspace.begin(sweep, stackCapacity);
        double limit = sweep.duration();
        if (!(workspace.slabs.entry(nodeBounds, 0, limit) <= limit)) {
            return;
        }
        int node = 0;
        while (node >= 0) {
            long link = nodeLinks[node];
            int left = (int) link;
            int right = (int) (link >>> 32);
            if (left >= 0) {
                node = workspace.firstChild(nodeBounds, left, right, limit);
                if (node >= 0) {
                    continue;
                }
            } else {
                visitLeaf(workspace.slabs, ~left, right, limit, visitor);
            }
            node = workspace.nextNode(limit);
        }
    }

    private void visitLeaf(SweepSlabs slabs, int start, int end, double limit, CandidateVisitor visitor) {
        for (int index = start; index < end; index++) {
            if (slabs.entry(leafBounds, index, limit) <= limit) {
                visitor.accept(leafIds[index]);
            }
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
        private double axisEntry;
        private double axisExit;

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

        private static boolean outsideStationary(double min, double max, double half, double origin) {
            double low = min - half - origin;
            double high = max + half - origin;
            if (!Double.isFinite(low) || !Double.isFinite(high)) {
                low = min * 0.25 - half * 0.25 - origin * 0.25;
                high = max * 0.25 + half * 0.25 - origin * 0.25;
            }
            return low > 0 || high < 0;
        }

        private double entrySingleAxis(double[] bounds, int index, double limit) {
            int offset = index << 3;
            int s1 = offset + stat1Offset;
            if (outsideStationary(bounds[s1], bounds[s1 + 1], stat1Half, stat1Origin)) {
                return Double.POSITIVE_INFINITY;
            }
            int s2 = offset + stat2Offset;
            if (outsideStationary(bounds[s2], bounds[s2 + 1], stat2Half, stat2Origin)) {
                return Double.POSITIVE_INFINITY;
            }
            double nearBound = bounds[offset + moveNearOffset];
            double farBound = bounds[offset + moveFarOffset];
            double first = Bounds3.slabTime(nearBound + moveNearHalf - moveOrigin,
                    nearBound, moveNearHalf, moveOrigin, moveVelocity);
            double last = Bounds3.slabTime(farBound + moveFarHalf - moveOrigin,
                    farBound, moveFarHalf, moveOrigin, moveVelocity);
            double entry = first > 0 ? first : 0;
            double exit = last < limit ? last : limit;
            return entry > exit ? Double.POSITIVE_INFINITY : entry;
        }

        private boolean clipAxis(double min, double max, double half, double origin, double rawVelocity) {
            double low = min - half - origin;
            double high = max + half - origin;
            double velocity = rawVelocity;
            if (!Double.isFinite(low) || !Double.isFinite(high)) {
                low = min * 0.25 - half * 0.25 - origin * 0.25;
                high = max * 0.25 + half * 0.25 - origin * 0.25;
                velocity = rawVelocity * 0.25;
            }
            if (rawVelocity == 0) {
                return !(low > 0 || high < 0);
            }
            double near = rawVelocity > 0 ? low : high;
            double far = rawVelocity > 0 ? high : low;
            double first = Bounds3.safeDivide(near, velocity, rawVelocity);
            double last = Bounds3.safeDivide(far, velocity, rawVelocity);
            if (first > axisEntry) {
                axisEntry = first;
            }
            if (last < axisExit) {
                axisExit = last;
            }
            return axisEntry <= axisExit;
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
                double first = axisEntry(xLow, xHigh, bounds[offset], bounds[offset + 1], halfX, originX, velocityX);
                double last = axisExit(xLow, xHigh, bounds[offset], bounds[offset + 1], halfX, originX, velocityX);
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
                double first = axisEntry(yLow, yHigh, bounds[offset + 2], bounds[offset + 3], halfY, originY, velocityY);
                double last = axisExit(yLow, yHigh, bounds[offset + 2], bounds[offset + 3], halfY, originY, velocityY);
                entry = first > entry ? first : entry;
                exit = last < exit ? last : exit;
                if (entry > exit) {
                    return Double.POSITIVE_INFINITY;
                }
            }
            if (!clipAxis(bounds[offset + 4], bounds[offset + 5], halfZ, originZ, velocityZ)) {
                return Double.POSITIVE_INFINITY;
            }
            double first = axisEntry(zLow, zHigh, bounds[offset + 4], bounds[offset + 5], halfZ, originZ, velocityZ);
            double last = axisExit(zLow, zHigh, bounds[offset + 4], bounds[offset + 5], halfZ, originZ, velocityZ);
            entry = first > entry ? first : entry;
            exit = last < exit ? last : exit;
            return entry > exit ? Double.POSITIVE_INFINITY : entry;
        }

        private static double axisEntry(double low, double high, double minBound, double maxBound,
                                        double half, double origin, double speed) {
            if (speed > 0) {
                return Bounds3.slabTime(low, minBound, -half, origin, speed);
            }
            return Bounds3.slabTime(high, maxBound, half, origin, speed);
        }

        private static double axisExit(double low, double high, double minBound, double maxBound,
                                       double half, double origin, double speed) {
            if (speed > 0) {
                return Bounds3.slabTime(high, maxBound, half, origin, speed);
            }
            return Bounds3.slabTime(low, minBound, -half, origin, speed);
        }
    }

    public Hit nearestLinear(Sweep sweep) {
        int winner = -1;
        double limit = sweep.duration();
        // Ascending ID gives the original tie order without allocating a search object.
        for (int id = 0; id < originalBounds.size(); id++) {
            double entry = originalBounds.get(id).entryTime(sweep, limit);
            if (entry < limit || (entry == limit && winner < 0)) {
                winner = id;
                limit = entry;
            }
        }
        return new Hit(winner, limit, 0, originalBounds.size());
    }
}

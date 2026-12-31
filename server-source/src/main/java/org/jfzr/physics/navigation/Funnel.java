// 【模块职责】在已选三角走廊内拉出点路径。
// 【上游入口与下游输出】调用者提供走廊及端点；用精确转向选择漏斗顶点。
// 【线程模型与不变量】复杂障碍的走廊由上游决定，不给扫掠圆盘净空证书。
// 【安全修改指南（供人类与轻量 AI 阅读）】改门户顺序须测试夹角、共享边和起终点重合。

package org.jfzr.physics.navigation;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.jfzr.physics.navigation.NavigationMesh.Edge;
import org.jfzr.physics.navigation.NavigationMesh.Triangle;

/**
 * Pulls a shortest point path through a supplied simple triangle corridor. Lengths
 * are in map units; orientation signs are exact. The caller owns corridor selection
 * and must not interpret a point corridor as a swept-disc clearance certificate.
 */
public final class Funnel {
    private Funnel() {
    }

    public static List<Point2> pull(List<Triangle> corridor, Point2 start, Point2 finish) {
        validateCorridor(corridor, start, finish);
        List<Portal> portals = new ArrayList<>(corridor.size() + 1);
        for (int index = 1; index < corridor.size(); index++) {
            portals.add(between(corridor.get(index - 1), corridor.get(index)));
        }
        portals.add(new Portal(finish, finish));
        return pullPortals(portals, start, finish);
    }

    private static void validateCorridor(List<Triangle> corridor, Point2 start, Point2 finish) {
        if (corridor == null || start == null || finish == null) {
            throw new IllegalArgumentException("Funnel corridor and endpoints must not be null");
        }
        if (corridor.isEmpty()) {
            throw new IllegalArgumentException("Path endpoints are outside the corridor");
        }
        Set<Set<Point2>> seen = HashSet.newHashSet(corridor.size());
        for (Triangle face : corridor) {
            if (face == null) {
                throw new IllegalArgumentException("Funnel corridor must not contain null triangles");
            }
            if (!seen.add(faceKey(face))) {
                throw new IllegalArgumentException("Funnel corridor must be simple without repeated triangles");
            }
        }
        if (!corridor.getFirst().contains(start) || !corridor.getLast().contains(finish)) {
            throw new IllegalArgumentException("Path endpoints are outside the corridor");
        }
    }

    private static Set<Point2> faceKey(Triangle face) {
        return Set.of(face.first(), face.second(), face.third());
    }

    private static Portal between(Triangle previous, Triangle next) {
        if (previous == null || next == null) {
            throw new IllegalArgumentException("Corridor faces must not be null");
        }
        if (previous.equals(next) || faceKey(previous).equals(faceKey(next))) {
            throw new IllegalArgumentException("Corridor faces must be distinct");
        }
        List<Edge> nextEdges = next.edges();
        for (Edge edge : previous.edges()) {
            if (!nextEdges.contains(edge)) {
                continue;
            }
            int side = ExactPredicates.orient2d(edge.first(), edge.second(), previous.opposite(edge));
            // The corridor moves away from the previous opposite vertex.
            if (side < 0) {
                return new Portal(edge.first(), edge.second());
            }
            return new Portal(edge.second(), edge.first());
        }
        throw new IllegalArgumentException("Corridor faces do not have a common portal");
    }

    private static List<Point2> pullPortals(List<Portal> portals, Point2 start, Point2 finish) {
        List<Point2> path = new ArrayList<>();
        path.add(start);
        State state = new State(start);
        for (int index = 0; index < portals.size(); index++) {
            Portal portal = portals.get(index);
            Point2 corner = state.update(portal, index);
            if (corner != null) {
                addDistinct(path, corner);
                index = state.apexIndex;
            }
        }
        addDistinct(path, finish);
        return List.copyOf(path);
    }

    private static void addDistinct(List<Point2> path, Point2 point) {
        if (!path.getLast().equals(point)) {
            path.add(point);
        }
    }

    private record Portal(Point2 left, Point2 right) {
    }

    private static final class State {
        private Point2 apex;
        private Point2 left;
        private Point2 right;
        private int apexIndex = -1;
        private int leftIndex = -1;
        private int rightIndex = -1;

        State(Point2 start) {
            apex = start;
            left = start;
            right = start;
        }

        Point2 update(Portal portal, int index) {
            if (ExactPredicates.orient2d(apex, right, portal.right) >= 0) {
                if (apex.equals(right) || ExactPredicates.orient2d(apex, left, portal.right) <= 0) {
                    right = portal.right;
                    rightIndex = index;
                } else {
                    return reset(left, leftIndex);
                }
            }
            if (ExactPredicates.orient2d(apex, left, portal.left) <= 0) {
                if (apex.equals(left) || ExactPredicates.orient2d(apex, right, portal.left) >= 0) {
                    left = portal.left;
                    leftIndex = index;
                } else {
                    return reset(right, rightIndex);
                }
            }
            return null;
        }

        private Point2 reset(Point2 corner, int index) {
            apex = corner;
            left = corner;
            right = corner;
            apexIndex = index;
            leftIndex = index;
            rightIndex = index;
            return corner;
        }
    }
}

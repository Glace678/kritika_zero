// 【模块职责】用局部翻边恢复必须出现在网格中的约束段。
// 【上游入口与下游输出】ConstrainedDelaunay 提供 MutableTriangulation 与已受保护边。
// 【线程模型与不变量】翻边限合法凸四边形，不翻受保护边；结果仍可能未恢复。
// 【安全修改指南（供人类与轻量 AI 阅读）】不要用删除相交边跳过校验，测停滞和显式交点。

package org.jfzr.physics.navigation;

import java.util.ArrayDeque;
import java.util.Set;

import org.jfzr.physics.navigation.NavigationMesh.Edge;
import org.jfzr.physics.navigation.NavigationMesh.Triangle;

/**
 * Inserts a required segment by legal convex-quadrilateral flips across its strip.
 * Work that remains intersecting goes to the back of the queue. Protected edges
 * cannot cross the requested edge because the caller validates the straight-line graph.
 */
final class ConstraintRecovery {
    private ConstraintRecovery() {
    }

    static boolean recover(MutableTriangulation mesh, Edge required, Set<Edge> protectedEdges) {
        if (mesh.edges().containsKey(required)) {
            return true;
        }
        ArrayDeque<Edge> crossed = collectCrossings(mesh, required, protectedEdges);
        long limit = 4L * crossed.size() * crossed.size() + 1;
        long attempts = 0;
        int stalled = 0;
        while (!crossed.isEmpty()) {
            Edge edge = crossed.removeFirst();
            Edge replacement = tryFlip(mesh, edge);
            if (replacement == null) {
                crossed.addLast(edge);
                stalled++;
            } else {
                stalled = 0;
                if (crosses(required, replacement)) {
                    crossed.addLast(replacement);
                }
            }
            if (attempts++ > limit || (!crossed.isEmpty() && stalled >= crossed.size())) {
                return false;
            }
        }
        return mesh.edges().containsKey(required);
    }

    private static ArrayDeque<Edge> collectCrossings(MutableTriangulation mesh, Edge required,
                                                      Set<Edge> protectedEdges) {
        ArrayDeque<Edge> crossed = new ArrayDeque<>();
        Triangle current = firstFace(mesh, required);
        Edge incoming = null;
        while (!current.contains(required.second())) {
            Edge outgoing = exitEdge(current, required, incoming);
            if (outgoing == null) {
                throw new IllegalStateException("No exit edge in the constraint crossing strip");
            }
            var owners = mesh.edges().get(outgoing);
            if (protectedEdges.contains(outgoing) || owners.size() != 2) {
                throw new IllegalArgumentException("Crossed boundary/protected edge " + outgoing);
            }
            crossed.addLast(outgoing);
            if (current.equals(owners.getFirst())) {
                current = owners.getLast();
            } else {
                current = owners.getFirst();
            }
            incoming = outgoing;
        }
        return crossed;
    }

    private static Triangle firstFace(MutableTriangulation mesh, Edge required) {
        for (Triangle triangle : mesh.faces()) {
            if (triangle.contains(required.first()) && exitEdge(triangle, required, null) != null) {
                return triangle;
            }
        }
        throw new IllegalStateException("Constraint does not enter any triangle");
    }

    private static Edge exitEdge(Triangle triangle, Edge required, Edge incoming) {
        for (Edge side : triangle.edges()) {
            if (!side.equals(incoming) && crosses(side, required)) {
                return side;
            }
        }
        return null;
    }

    private static boolean crosses(Edge first, Edge second) {
        return Planar.crossProperly(first.first(), first.second(), second.first(), second.second());
    }

    private static Edge tryFlip(MutableTriangulation mesh, Edge edge) {
        var owners = mesh.edges().get(edge);
        Triangle first = owners.getFirst();
        Triangle second = owners.getLast();
        Point2 firstOpposite = first.opposite(edge);
        Point2 secondOpposite = second.opposite(edge);
        Edge replacement = new Edge(firstOpposite, secondOpposite);
        if (!crosses(edge, replacement)) {
            return null;
        }
        mesh.remove(first);
        mesh.remove(second);
        mesh.add(new Triangle(firstOpposite, secondOpposite, edge.first()));
        mesh.add(new Triangle(firstOpposite, secondOpposite, edge.second()));
        return replacement;
    }
}

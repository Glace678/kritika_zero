package org.jfzr.physics.navigation;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.SplittableRandom;

import org.jfzr.physics.navigation.NavigationMesh.Edge;
import org.jfzr.physics.navigation.NavigationMesh.Triangle;

/** Compares finite fallback domain coverage and constraints with the normal builder. */
public final class Phase10NavigationFallbackRegression {
    private Phase10NavigationFallbackRegression() {
    }

    public static void main(String[] args) {
        SplittableRandom random = new SplittableRandom(3917319L);
        for (int index = 0; index < 500; index++) {
            compare(random.nextInt(2, 8), random.nextInt(1, 5), random.nextInt(2, 8));
        }
        System.out.println("500 independent exhaustive fallback builds passed");
    }

    private static void compare(double width, double height, double notch) {
        List<Point2> exterior = List.of(point(-12, -10), point(0, -10), point(12, -10), point(12, 10),
            point(notch + 1, 10), point(notch + 1, 7), point(notch, 7), point(notch, 10), point(-12, 10));
        List<Point2> hole = List.of(point(-width, -height), point(width, -height),
            point(width, height), point(-width, height));
        List<Edge> seams = List.of(new Edge(point(-12, -8), point(12, -8)),
            new Edge(point(-12, 0), point(-width, 0)), new Edge(point(width, 0), point(12, 0)));
        NavigationMesh normal = ConstrainedDelaunay.build(exterior, List.of(hole), seams);
        NavigationMesh exhaustive = ConstrainedDelaunay.build(exterior, List.of(hole), seams, true);
        if (!normal.constraints().equals(exhaustive.constraints())
            || !normal.boundaries().equals(exhaustive.boundaries())
            || area(normal) != area(exhaustive) || area(normal) != 480 - 3 - 4 * width * height) {
            throw new AssertionError("Fallback lost domain area or constraints");
        }
        auditFallback(exhaustive);
    }

    private static void auditFallback(NavigationMesh mesh) {
        List<Edge> indexed = List.copyOf(mesh.adjacency().keySet());
        for (int index = 0; index < indexed.size(); index++) {
            Edge edge = indexed.get(index);
            for (int earlier = 0; earlier < index; earlier++) {
                Edge other = indexed.get(earlier);
                if (Planar.crossProperly(edge.first(), edge.second(), other.first(), other.second())) {
                    throw new AssertionError("Fallback has intersecting edges");
                }
            }
            requireLegal(mesh, edge);
        }
        var vertices = new LinkedHashSet<Point2>();
        for (Edge edge : indexed) {
            vertices.add(edge.first());
            vertices.add(edge.second());
        }
        if (vertices.size() - indexed.size() + mesh.triangles().size() != 0) {
            throw new AssertionError("Wrong Euler characteristic for a connected disk with one hole");
        }
    }

    private static void requireLegal(NavigationMesh mesh, Edge edge) {
        List<Triangle> faces = mesh.adjacency().get(edge);
        if (faces.size() == 2 && !mesh.constraints().contains(edge)) {
            Triangle first = faces.getFirst();
            Point2 opposite = faces.getLast().opposite(edge);
            if (ExactPredicates.incircle(first.first(), first.second(), first.third(), opposite) > 0) {
                throw new AssertionError("Fallback has non-Delaunay free edge");
            }
        }
    }

    private static double area(NavigationMesh mesh) {
        double area = 0;
        for (Triangle face : mesh.triangles()) {
            Point2 left = face.first();
            Point2 right = face.second();
            Point2 top = face.third();
            area += ((right.x() - left.x()) * (top.y() - left.y())
                - (right.y() - left.y()) * (top.x() - left.x())) / 2;
        }
        return area;
    }

    private static Point2 point(double x, double y) {
        return new Point2(x, y);
    }
}

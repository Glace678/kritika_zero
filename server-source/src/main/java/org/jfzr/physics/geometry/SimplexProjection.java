// 【模块职责】枚举特征子集，求单纯形离原点最近点。
// 【上游入口与下游输出】Gjk 使用最近特征，Epa 使用严格内部判定。
// 【线程模型与不变量】不可用仿射子集应舍弃，但其边界子集必须参与。
// 【安全修改指南（供人类与轻量 AI 阅读）】改投影测试退化面、共线及严格内点。

package org.jfzr.physics.geometry;

import java.util.ArrayList;
import java.util.List;

/**
 * Closest-point projection on a simplex in metres. Enumerating all nonempty active
 * vertex subsets is a direct Voronoi decomposition, including degenerate simplices:
 * invalid affine projections are discarded and their boundary subsets still compete.
 */
final class SimplexProjection {
    private static final double SAFE_SCALE_MIN = 1e-70;
    private static final double SAFE_SCALE_MAX = 1e70;

    record Result(Vec3 point, List<Vec3> feature) {
    }

    private SimplexProjection() {
    }

    static Result closest(List<Vec3> vertices) {
        if (vertices.isEmpty()) {
            throw new IllegalArgumentException("empty simplex");
        }
        double scale = maxScale(vertices);
        if (scale == 0) {
            return new Result(Vec3.ZERO, List.of(vertices.getFirst()));
        }
        if (scale >= SAFE_SCALE_MIN && scale <= SAFE_SCALE_MAX) {
            return closestOn(vertices, vertices, 1.0);
        }
        return closestOn(vertices, scaleVertices(vertices, scale), scale);
    }

    private static Result closestOn(List<Vec3> original, List<Vec3> working, double scale) {
        Vec3 closestPoint = null;
        int closestMask = 0;
        double bestSquared = Double.POSITIVE_INFINITY;
        for (int mask = 1; mask < (1 << working.size()); mask++) {
            List<Vec3> feature = feature(working, mask);
            Vec3 candidate = projectAffineInterior(feature);
            if (candidate == null) {
                continue;
            }
            double squared = candidate.normSquared();
            if (squared < bestSquared) {
                closestPoint = candidate;
                closestMask = mask;
                bestSquared = squared;
            }
        }
        if (closestPoint == null) {
            throw new ArithmeticException("no finite simplex projection");
        }
        Vec3 resultPoint = scale == 1.0 ? closestPoint : unscalePoint(closestPoint, scale);
        return new Result(resultPoint, feature(original, closestMask));
    }

    private static double maxScale(List<Vec3> vertices) {
        double scale = 0;
        for (Vec3 vertex : vertices) {
            scale = Math.max(scale, vertex.maxAbsComponent());
        }
        return scale;
    }

    private static List<Vec3> scaleVertices(List<Vec3> vertices, double scale) {
        List<Vec3> scaled = new ArrayList<>(vertices.size());
        for (Vec3 vertex : vertices) {
            scaled.add(scaleDown(vertex, scale));
        }
        return scaled;
    }

    private static Vec3 scaleDown(Vec3 vertex, double scale) {
        return new Vec3(vertex.x() / scale, vertex.y() / scale, vertex.z() / scale);
    }

    private static Vec3 unscalePoint(Vec3 point, double scale) {
        double x = unscaleCoord(point.x(), scale);
        double y = unscaleCoord(point.y(), scale);
        double z = unscaleCoord(point.z(), scale);
        return new Vec3(x, y, z);
    }

    private static double unscaleCoord(double coord, double scale) {
        double value = coord * scale;
        if (!Double.isFinite(value)) {
            return Math.copySign(scale, coord);
        }
        return value;
    }

    private static List<Vec3> feature(List<Vec3> vertices, int mask) {
        List<Vec3> selected = new ArrayList<>(4);
        for (int index = 0; index < vertices.size(); index++) {
            if ((mask & (1 << index)) != 0) {
                selected.add(vertices.get(index));
            }
        }
        return selected;
    }

    private static Vec3 projectAffineInterior(List<Vec3> points) {
        return switch (points.size()) {
            case 1 -> points.getFirst();
            case 2 -> projectLine(points.get(0), points.get(1));
            case 3 -> projectPlane(points.get(0), points.get(1), points.get(2));
            case 4 -> projectVolume(points.get(0), points.get(1), points.get(2), points.get(3));
            default -> throw new IllegalArgumentException("unsupported simplex size");
        };
    }

    private static Vec3 projectLine(Vec3 anchor, Vec3 other) {
        Vec3 edge = other.minus(anchor);
        double squared = edge.normSquared();
        if (!(squared > 0) || !Double.isFinite(squared)) {
            return null;
        }
        double invSquared = 1 / squared;
        if (!Double.isFinite(invSquared)) {
            return null;
        }
        double weight = -anchor.dot(edge) / squared;
        if (!(weight > 0 && weight < 1)) {
            return null;
        }
        // (edge × (anchor × edge)) / |edge|² is the perpendicular part of anchor.
        return edge.cross(anchor.cross(edge)).times(invSquared);
    }

    private static Vec3 projectPlane(Vec3 anchor, Vec3 second, Vec3 third) {
        Vec3 edgeOne = second.minus(anchor);
        Vec3 edgeTwo = third.minus(anchor);
        Vec3 normal = edgeOne.cross(edgeTwo);
        double squared = normal.normSquared();
        if (!(squared > 0) || !Double.isFinite(squared)) {
            return null;
        }
        Vec3 toZero = anchor.times(-1);
        double weightOne = toZero.cross(edgeTwo).dot(normal) / squared;
        double weightTwo = edgeOne.cross(toZero).dot(normal) / squared;
        if (!(weightOne > 0 && weightTwo > 0 && weightOne + weightTwo < 1)) {
            return null;
        }
        double factor = anchor.dot(normal) / squared;
        if (!Double.isFinite(factor)) {
            return null;
        }
        return normal.times(factor);
    }

    private static Vec3 projectVolume(Vec3 anchor, Vec3 second, Vec3 third, Vec3 fourth) {
        if (containsOriginStrictly(anchor, second, third, fourth)) {
            return Vec3.ZERO;
        }
        return null;
    }

    static boolean containsOriginStrictly(Vec3 anchor, Vec3 second, Vec3 third, Vec3 fourth) {
        // The sign of each Cramer numerator is the volume with one vertex replaced by the origin.
        int sign = Orient3.sign(anchor, second, third, fourth);
        return sign != 0
                && Orient3.sign(Vec3.ZERO, second, third, fourth) == sign
                && Orient3.sign(anchor, Vec3.ZERO, third, fourth) == sign
                && Orient3.sign(anchor, second, Vec3.ZERO, fourth) == sign
                && Orient3.sign(anchor, second, third, Vec3.ZERO) == sign;
    }

    /** Minimum barycentric coefficient; negative infinity denotes a singular tetrahedron. */
    static double interiorMargin(Vec3 anchor, Vec3 second, Vec3 third, Vec3 fourth) {
        double scale = Math.max(
                Math.max(anchor.maxAbsComponent(), second.maxAbsComponent()),
                Math.max(third.maxAbsComponent(), fourth.maxAbsComponent()));
        if (scale == 0) {
            return Double.NEGATIVE_INFINITY;
        }
        if (scale < SAFE_SCALE_MIN || scale > SAFE_SCALE_MAX) {
            anchor = scaleDown(anchor, scale);
            second = scaleDown(second, scale);
            third = scaleDown(third, scale);
            fourth = scaleDown(fourth, scale);
        }
        Vec3 edgeOne = second.minus(anchor);
        Vec3 edgeTwo = third.minus(anchor);
        Vec3 edgeThree = fourth.minus(anchor);
        Vec3 toZero = anchor.times(-1);
        Vec3 twoCrossThree = edgeTwo.cross(edgeThree);
        double determinant = edgeOne.dot(twoCrossThree);
        if (determinant == 0 || !Double.isFinite(determinant)) {
            return Double.NEGATIVE_INFINITY;
        }
        // Cramer's rule writes 0 as the weighted sum of the four tetrahedron corners.
        double weightOne = toZero.dot(twoCrossThree) / determinant;
        double weightTwo = edgeOne.dot(toZero.cross(edgeThree)) / determinant;
        double weightThree = edgeOne.dot(edgeTwo.cross(toZero)) / determinant;
        double anchorWeight = ((1 - weightOne) - weightTwo) - weightThree;
        return Math.min(Math.min(anchorWeight, weightOne), Math.min(weightTwo, weightThree));
    }
}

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
        double maxAbs = maxAbs(vertices);
        int shift = 0;
        if (maxAbs > 0) {
            shift = -Math.getExponent(maxAbs);
        }
        List<Vec3> working = scaleVertices(vertices, shift);
        Vec3 closestPoint = null;
        int closestMask = 0;
        double bestNorm = Double.POSITIVE_INFINITY;
        for (int mask = 1; mask < (1 << working.size()); mask++) {
            List<Vec3> feature = feature(working, mask);
            Vec3 candidate = projectAffineInterior(feature);
            if (candidate == null) {
                continue;
            }
            double distance = candidate.norm();
            if (Double.isFinite(distance) && distance < bestNorm) {
                closestPoint = candidate;
                closestMask = mask;
                bestNorm = distance;
            }
        }
        if (closestPoint == null) {
            throw new ArithmeticException("no finite simplex projection");
        }
        return unscaleResult(closestPoint, shift, vertices, closestMask);
    }

    private static double maxAbs(List<Vec3> vertices) {
        double maxAbs = 0;
        for (Vec3 vertex : vertices) {
            maxAbs = Math.max(maxAbs, Math.abs(vertex.x()));
            maxAbs = Math.max(maxAbs, Math.abs(vertex.y()));
            maxAbs = Math.max(maxAbs, Math.abs(vertex.z()));
        }
        return maxAbs;
    }

    private static List<Vec3> scaleVertices(List<Vec3> vertices, int shift) {
        if (shift == 0) {
            return vertices;
        }
        List<Vec3> scaled = new ArrayList<>(vertices.size());
        for (Vec3 vertex : vertices) {
            scaled.add(new Vec3(
                    Math.scalb(vertex.x(), shift),
                    Math.scalb(vertex.y(), shift),
                    Math.scalb(vertex.z(), shift)));
        }
        return scaled;
    }

    private static Result unscaleResult(Vec3 closestPoint, int shift, List<Vec3> vertices, int closestMask) {
        List<Vec3> selected = feature(vertices, closestMask);
        if (shift == 0) {
            return new Result(closestPoint, selected);
        }
        double ux = Math.scalb(closestPoint.x(), -shift);
        double uy = Math.scalb(closestPoint.y(), -shift);
        double uz = Math.scalb(closestPoint.z(), -shift);
        if (Double.isFinite(ux) && Double.isFinite(uy) && Double.isFinite(uz)) {
            return new Result(new Vec3(ux, uy, uz), selected);
        }
        Vec3 nearest = selected.getFirst();
        double bestNorm = nearest.norm();
        for (int index = 1; index < selected.size(); index++) {
            Vec3 candidate = selected.get(index);
            double candidateNorm = candidate.norm();
            if (candidateNorm < bestNorm) {
                nearest = candidate;
                bestNorm = candidateNorm;
            }
        }
        return new Result(nearest, List.of(nearest));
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
        double weight = -anchor.dot(edge) / squared;
        if (!(weight > 0 && weight < 1)) {
            return null;
        }
        // (edge × (anchor × edge)) / |edge|² is the perpendicular part of anchor.
        Vec3 cross = edge.cross(anchor.cross(edge));
        double px = cross.x() / squared;
        double py = cross.y() / squared;
        double pz = cross.z() / squared;
        if (!Double.isFinite(px) || !Double.isFinite(py) || !Double.isFinite(pz)) {
            return null;
        }
        return new Vec3(px, py, pz);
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
        double scale = anchor.dot(normal) / squared;
        double px = normal.x() * scale;
        double py = normal.y() * scale;
        double pz = normal.z() * scale;
        if (!Double.isFinite(px) || !Double.isFinite(py) || !Double.isFinite(pz)) {
            return null;
        }
        return new Vec3(px, py, pz);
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
            int shift = -Math.getExponent(scale);
            anchor = new Vec3(Math.scalb(anchor.x(), shift), Math.scalb(anchor.y(), shift), Math.scalb(anchor.z(), shift));
            second = new Vec3(Math.scalb(second.x(), shift), Math.scalb(second.y(), shift), Math.scalb(second.z(), shift));
            third = new Vec3(Math.scalb(third.x(), shift), Math.scalb(third.y(), shift), Math.scalb(third.z(), shift));
            fourth = new Vec3(Math.scalb(fourth.x(), shift), Math.scalb(fourth.y(), shift), Math.scalb(fourth.z(), shift));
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

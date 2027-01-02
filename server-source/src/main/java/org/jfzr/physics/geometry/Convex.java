// 【模块职责】定义凸形支持映射、支撑局部半径和刚体运动。
// 【上游入口与下游输出】Gjk 与 ConservativeAdvancement 制作 Minkowski 差和运动查询。
// 【线程模型与不变量】支持点使用局部坐标，半径须包住所有绕枢轴的点。
// 【安全修改指南（供人类与轻量 AI 阅读）】加入形状需同时证明支持和保守半径，不只验证绘制。

package org.jfzr.physics.geometry;

import java.math.BigDecimal;
import java.util.List;

/**
 * Linear support oracles for local convex shapes in metres. The local origin is the
 * rotation pivot and radius encloses every shape point about that pivot.
 * Add new analytic shapes by specifying both support and a conservative pivot radius.
 */
public interface Convex {
    Vec3 support(Vec3 direction);

    double radius();

    record Box(Vec3 halfExtent) implements Convex {
        public Box {
            if (halfExtent.x() < 0 || halfExtent.y() < 0 || halfExtent.z() < 0) {
                throw new IllegalArgumentException("negative half extent");
            }
        }

        @Override
        public Vec3 support(Vec3 direction) {
            return new Vec3(
                    corner(halfExtent.x(), direction.x()),
                    corner(halfExtent.y(), direction.y()),
                    corner(halfExtent.z(), direction.z()));
        }

        private static double corner(double extent, double component) {
            if (component < 0) {
                return -extent;
            }
            return extent;
        }

        @Override
        public double radius() {
            return halfExtent.norm();
        }
    }

    record Capsule(Vec3 start, Vec3 end, double thickness) implements Convex {
        private static final double SAFE_SCALE_MIN = 1e-100;
        private static final double SAFE_SCALE_MAX = 1e100;

        public Capsule {
            if (!Double.isFinite(thickness) || thickness < 0) {
                throw new IllegalArgumentException("invalid capsule radius");
            }
        }

        @Override
        public Vec3 support(Vec3 direction) {
            double dirMax = direction.maxAbsComponent();
            if (dirMax == 0) {
                return start;
            }
            Vec3 endpoint = prefersEnd(direction, dirMax) ? end : start;
            if (thickness == 0) {
                return endpoint;
            }
            return endpoint.plus(direction.normalized().times(thickness));
        }

        private boolean prefersEnd(Vec3 direction, double dirMax) {
            double spanMax = Math.max(start.maxAbsComponent(), end.maxAbsComponent());
            if (spanMax == 0) {
                return false;
            }
            if (spanMax >= SAFE_SCALE_MIN && spanMax <= SAFE_SCALE_MAX
                    && dirMax >= SAFE_SCALE_MIN && dirMax <= SAFE_SCALE_MAX) {
                return end.minus(start).dot(direction) > 0;
            }
            int spanShift = -Math.getExponent(spanMax) - 1;
            int dirShift = -Math.getExponent(dirMax);
            double dx = Math.scalb(direction.x(), dirShift);
            double dy = Math.scalb(direction.y(), dirShift);
            double dz = Math.scalb(direction.z(), dirShift);
            double ex = Math.scalb(end.x(), spanShift) - Math.scalb(start.x(), spanShift);
            double ey = Math.scalb(end.y(), spanShift) - Math.scalb(start.y(), spanShift);
            double ez = Math.scalb(end.z(), spanShift) - Math.scalb(start.z(), spanShift);
            return (ex * dx + ey * dy) + ez * dz > 0;
        }

        @Override
        public double radius() {
            return Math.max(start.norm(), end.norm()) + thickness;
        }
    }

    final class Hull implements Convex {
        private static final double SAFE_SCALE_MIN = 1e-100;
        private static final double SAFE_SCALE_MAX = 1e100;

        private final List<Vec3> points;
        private final double radius;
        private final double maxAbsComponent;

        public Hull(List<Vec3> points) {
            this.points = List.copyOf(points);
            if (points.isEmpty()) {
                throw new IllegalArgumentException("empty hull");
            }
            double maximumRadius = 0;
            double maximumComponent = 0;
            for (Vec3 point : this.points) {
                maximumRadius = Math.max(maximumRadius, point.norm());
                maximumComponent = Math.max(maximumComponent, point.maxAbsComponent());
            }
            radius = maximumRadius;
            maxAbsComponent = maximumComponent;
        }

        @Override
        public Vec3 support(Vec3 direction) {
            double dirMax = direction.maxAbsComponent();
            if (dirMax == 0 || maxAbsComponent == 0) {
                return points.getFirst();
            }
            if (maxAbsComponent >= SAFE_SCALE_MIN && maxAbsComponent <= SAFE_SCALE_MAX
                    && dirMax >= SAFE_SCALE_MIN && dirMax <= SAFE_SCALE_MAX) {
                return supportFast(direction);
            }
            return supportScaled(direction, dirMax);
        }

        private Vec3 supportFast(Vec3 direction) {
            Vec3 farthest = points.getFirst();
            double farthestProjection = farthest.dot(direction);
            for (int index = 1; index < points.size(); index++) {
                Vec3 point = points.get(index);
                double projection = point.dot(direction);
                if (projection > farthestProjection) {
                    farthest = point;
                    farthestProjection = projection;
                }
            }
            return farthest;
        }

        private Vec3 supportScaled(Vec3 direction, double dirMax) {
            int dirShift = -Math.getExponent(dirMax);
            int pointShift = -Math.getExponent(maxAbsComponent);
            double dx = Math.scalb(direction.x(), dirShift);
            double dy = Math.scalb(direction.y(), dirShift);
            double dz = Math.scalb(direction.z(), dirShift);
            Vec3 farthest = points.getFirst();
            double farthestProjection = scaledDot(farthest, pointShift, dx, dy, dz);
            for (int index = 1; index < points.size(); index++) {
                Vec3 point = points.get(index);
                double projection = scaledDot(point, pointShift, dx, dy, dz);
                if (projection > farthestProjection) {
                    farthest = point;
                    farthestProjection = projection;
                }
            }
            return farthest;
        }

        private static double scaledDot(Vec3 point, int pointShift, double dx, double dy, double dz) {
            return (Math.scalb(point.x(), pointShift) * dx
                    + Math.scalb(point.y(), pointShift) * dy)
                    + Math.scalb(point.z(), pointShift) * dz;
        }

        @Override
        public double radius() {
            return radius;
        }
    }

    /** Constant linear velocity and a constant world rotation axis; time is in seconds. */
    record Motion(Convex shape, Vec3 origin, Vec3 velocity, Vec3 axis,
                  double initialAngle, double angularSpeed) {
        private static final BigDecimal TWO_PI_BD = new BigDecimal(
                "6.2831853071795864769252867665590057683943387987502116419498891846");

        public Motion {
            if (!Double.isFinite(initialAngle) || !Double.isFinite(angularSpeed)) {
                throw new IllegalArgumentException("invalid rotation");
            }
            axis = axis.normalized();
        }

        public static Motion fixed(Convex shape, Vec3 origin) {
            return new Motion(shape, origin, Vec3.ZERO, Vec3.X, 0, 0);
        }

        public Vec3 support(Vec3 worldDirection, double time) {
            Vec3 center = origin.plus(velocity.times(time));
            return center.plus(offsetSupport(worldDirection, time));
        }

        Vec3 offsetSupport(Vec3 worldDirection, double time) {
            if (!Double.isFinite(time)) {
                throw new IllegalArgumentException("non-finite time");
            }
            double angle = initialAngle + angularSpeed * time;
            if (!Double.isFinite(angle)) {
                angle = BigDecimal.valueOf(initialAngle)
                        .add(BigDecimal.valueOf(angularSpeed).multiply(BigDecimal.valueOf(time)))
                        .remainder(TWO_PI_BD)
                        .doubleValue();
            }
            if (angle == 0) {
                return shape.support(worldDirection);
            }
            double cosine = Math.cos(angle);
            double sine = Math.sin(angle);
            Vec3 localDirection = rotate(worldDirection, cosine, -sine);
            return rotate(shape.support(localDirection), cosine, sine);
        }

        private static final double SAFE_ROTATE_MIN = 1e-150;
        private static final double SAFE_ROTATE_MAX = 1e150;

        private Vec3 rotate(Vec3 vector, double cosine, double sine) {
            double maxAbs = vector.maxAbsComponent();
            if (maxAbs > SAFE_ROTATE_MAX || (maxAbs > 0 && maxAbs < SAFE_ROTATE_MIN)) {
                int shift = -Math.getExponent(maxAbs);
                Vec3 scaled = new Vec3(
                        Math.scalb(vector.x(), shift),
                        Math.scalb(vector.y(), shift),
                        Math.scalb(vector.z(), shift));
                Vec3 rotated = rodrigues(scaled, cosine, sine);
                return new Vec3(
                        Math.scalb(rotated.x(), -shift),
                        Math.scalb(rotated.y(), -shift),
                        Math.scalb(rotated.z(), -shift));
            }
            return rodrigues(vector, cosine, sine);
        }

        private Vec3 rodrigues(Vec3 vector, double cosine, double sine) {
            // Rodrigues rotation keeps axis-aligned components fixed.
            return vector.times(cosine)
                    .plus(axis.cross(vector).times(sine))
                    .plus(axis.times(axis.dot(vector) * (1 - cosine)));
        }
    }
}

// 【模块职责】计算三维有向体积行列式的符号。
// 【上游入口与下游输出】SimplexProjection 与 Epa 用于四面体朝向与拓扑。
// 【线程模型与不变量】误差界未决时用展开算术；符号不是距离。
// 【安全修改指南（供人类与轻量 AI 阅读）】禁止把退化面用随意阈值改成正向。

package org.jfzr.physics.geometry;

import java.math.BigDecimal;
import java.util.Arrays;

/**
 * Sign of det(B-A, C-A, D-A) for IEEE-754 binary64 vertices. Vertices are uniformly
 * power-of-two scaled into [-1, 1] without rounding error; a fast error filter handles
 * ordinary faces, expansion arithmetic resolves coplanarity exactly, and BigDecimal
 * handles extreme mixed-scale underflow on the cold path. This is a topology predicate,
 * not a distance.
 */
final class Orient3 {
    // Expansion words are read-only after construction; an empty expansion is exact zero.
    private static final double[] ZERO_EXPANSION = {};
    private static final double RELATIVE_GUARD = 0x1p-48;
    private static final double EXPANSION_SAFE_FLOOR = 0x1p-250;

    private Orient3() {
    }

    static int sign(Vec3 anchor, Vec3 second, Vec3 third, Vec3 probe) {
        double maxAbs = Math.max(
                Math.max(maxComponentAbs(anchor), maxComponentAbs(second)),
                Math.max(maxComponentAbs(third), maxComponentAbs(probe)));
        if (maxAbs == 0.0) {
            return 0;
        }
        int shift = -Math.getExponent(maxAbs) - 1;
        Vec3 scaledAnchor = scaleVector(anchor, shift);
        Vec3 scaledSecond = scaleVector(second, shift);
        Vec3 scaledThird = scaleVector(third, shift);
        Vec3 scaledProbe = scaleVector(probe, shift);
        if (hasScaleUnderflow(anchor, scaledAnchor)
                || hasScaleUnderflow(second, scaledSecond)
                || hasScaleUnderflow(third, scaledThird)
                || hasScaleUnderflow(probe, scaledProbe)) {
            return exactSignBigDecimal(anchor, second, third, probe);
        }
        return scaledSign(scaledAnchor, scaledSecond, scaledThird, scaledProbe);
    }

    private static int scaledSign(Vec3 anchor, Vec3 second, Vec3 third, Vec3 probe) {
        Vec3 firstEdge = second.minus(anchor);
        Vec3 secondEdge = third.minus(anchor);
        Vec3 thirdEdge = probe.minus(anchor);
        double determinant = firstEdge.cross(secondEdge).dot(thirdEdge);
        double secondTimesThirdX = Math.abs(secondEdge.y() * thirdEdge.z())
                + Math.abs(secondEdge.z() * thirdEdge.y());
        double secondTimesThirdY = Math.abs(secondEdge.z() * thirdEdge.x())
                + Math.abs(secondEdge.x() * thirdEdge.z());
        double secondTimesThirdZ = Math.abs(secondEdge.x() * thirdEdge.y())
                + Math.abs(secondEdge.y() * thirdEdge.x());
        double scale = Math.abs(firstEdge.x()) * secondTimesThirdX
                + Math.abs(firstEdge.y()) * secondTimesThirdY
                + Math.abs(firstEdge.z()) * secondTimesThirdZ;
        if (Math.abs(determinant) > RELATIVE_GUARD * scale && scale >= Double.MIN_NORMAL) {
            return signOf(determinant);
        }
        return exactSign(anchor, second, third, probe);
    }

    private static double maxComponentAbs(Vec3 vector) {
        return Math.max(Math.abs(vector.x()), Math.max(Math.abs(vector.y()), Math.abs(vector.z())));
    }

    private static Vec3 scaleVector(Vec3 vector, int shift) {
        return new Vec3(
                Math.scalb(vector.x(), shift),
                Math.scalb(vector.y(), shift),
                Math.scalb(vector.z(), shift));
    }

    private static boolean hasScaleUnderflow(Vec3 original, Vec3 scaled) {
        return isUnderflowed(original.x(), scaled.x())
                || isUnderflowed(original.y(), scaled.y())
                || isUnderflowed(original.z(), scaled.z());
    }

    private static boolean isUnderflowed(double original, double scaled) {
        return original != 0.0 && Math.abs(scaled) < EXPANSION_SAFE_FLOOR;
    }

    private static int exactSignBigDecimal(Vec3 anchor, Vec3 second, Vec3 third, Vec3 probe) {
        BigDecimal ax = new BigDecimal(anchor.x());
        BigDecimal ay = new BigDecimal(anchor.y());
        BigDecimal az = new BigDecimal(anchor.z());
        BigDecimal b1x = new BigDecimal(second.x()).subtract(ax);
        BigDecimal b1y = new BigDecimal(second.y()).subtract(ay);
        BigDecimal b1z = new BigDecimal(second.z()).subtract(az);
        BigDecimal b2x = new BigDecimal(third.x()).subtract(ax);
        BigDecimal b2y = new BigDecimal(third.y()).subtract(ay);
        BigDecimal b2z = new BigDecimal(third.z()).subtract(az);
        BigDecimal b3x = new BigDecimal(probe.x()).subtract(ax);
        BigDecimal b3y = new BigDecimal(probe.y()).subtract(ay);
        BigDecimal b3z = new BigDecimal(probe.z()).subtract(az);
        BigDecimal c0 = b2y.multiply(b3z).subtract(b2z.multiply(b3y));
        BigDecimal c1 = b2z.multiply(b3x).subtract(b2x.multiply(b3z));
        BigDecimal c2 = b2x.multiply(b3y).subtract(b2y.multiply(b3x));
        BigDecimal det = b1x.multiply(c0).add(b1y.multiply(c1)).add(b1z.multiply(c2));
        return det.signum();
    }

    private static int exactSign(Vec3 anchor, Vec3 second, Vec3 third, Vec3 probe) {
        double[][] first = exactVectorDifference(second, anchor);
        double[][] secondEdge = exactVectorDifference(third, anchor);
        double[][] thirdEdge = exactVectorDifference(probe, anchor);
        double[] determinant = ZERO_EXPANSION;
        for (int axis = 0; axis < 3; axis++) {
            int next = (axis + 1) % 3;
            int last = (axis + 2) % 3;
            double[] plus = multiply(secondEdge[next], thirdEdge[last]);
            double[] minus = multiply(secondEdge[last], thirdEdge[next]);
            determinant = addScaled(determinant, multiply(first[axis], plus), 1);
            determinant = addScaled(determinant, multiply(first[axis], minus), -1);
        }
        if (determinant.length == 0) {
            return 0;
        }
        return signOf(determinant[determinant.length - 1]);
    }

    private static double[][] exactVectorDifference(Vec3 left, Vec3 right) {
        double[][] result = new double[3][];
        for (int axis = 0; axis < 3; axis++) {
            result[axis] = difference(left.coordinate(axis), right.coordinate(axis));
        }
        return result;
    }

    /** TwoSum in the same order as grow([-right], left), without its temporary array. */
    private static double[] difference(double left, double right) {
        double word = -right;
        if (left == 0) {
            return new double[] {word};
        }
        double high = left + word;
        double wordRounded = high - left;
        double low = (left - (high - wordRounded)) + (word - wordRounded);
        if (low != 0) {
            return new double[] {low, high};
        }
        if (high == 0) {
            return ZERO_EXPANSION;
        }
        return new double[] {high};
    }

    private static double[] multiply(double[] left, double[] right) {
        double[] result = ZERO_EXPANSION;
        for (double leftTerm : left) {
            for (double rightTerm : right) {
                double high = leftTerm * rightTerm;
                double low = Math.fma(leftTerm, rightTerm, -high);
                result = grow(result, low);
                result = grow(result, high);
            }
        }
        return result;
    }

    private static double[] addScaled(double[] accumulator, double[] operand, int sign) {
        for (double term : operand) {
            accumulator = grow(accumulator, sign * term);
        }
        return accumulator;
    }

    private static double[] grow(double[] expansion, double tail) {
        if (tail == 0) {
            return expansion;
        }
        if (expansion.length == 0) {
            return new double[] {tail};
        }
        double[] result = new double[expansion.length + 1];
        int size = 0;
        for (double word : expansion) {
            double high = tail + word;
            double wordRounded = high - tail;
            double low = (tail - (high - wordRounded)) + (word - wordRounded);
            if (low != 0) {
                result[size++] = low;
            }
            tail = high;
        }
        if (tail != 0) {
            result[size++] = tail;
        }
        if (size == 0) {
            return ZERO_EXPANSION;
        }
        if (size == result.length) {
            return result;
        }
        return Arrays.copyOf(result, size);
    }

    private static int signOf(double value) {
        if (value > 0) {
            return 1;
        }
        if (value < 0) {
            return -1;
        }
        return 0;
    }
}

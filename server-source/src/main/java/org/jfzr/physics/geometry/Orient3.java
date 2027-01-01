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
        if (shift >= -1022 && shift <= 1023) {
            double factor = Math.scalb(1.0, shift);
            return evaluateScaled(anchor, second, third, probe,
                    anchor.x() * factor, anchor.y() * factor, anchor.z() * factor,
                    second.x() * factor, second.y() * factor, second.z() * factor,
                    third.x() * factor, third.y() * factor, third.z() * factor,
                    probe.x() * factor, probe.y() * factor, probe.z() * factor);
        }
        return evaluateScaled(anchor, second, third, probe,
                Math.scalb(anchor.x(), shift), Math.scalb(anchor.y(), shift), Math.scalb(anchor.z(), shift),
                Math.scalb(second.x(), shift), Math.scalb(second.y(), shift), Math.scalb(second.z(), shift),
                Math.scalb(third.x(), shift), Math.scalb(third.y(), shift), Math.scalb(third.z(), shift),
                Math.scalb(probe.x(), shift), Math.scalb(probe.y(), shift), Math.scalb(probe.z(), shift));
    }

    private static int evaluateScaled(
            Vec3 anchor, Vec3 second, Vec3 third, Vec3 probe,
            double sax, double say, double saz,
            double sbx, double sby, double sbz,
            double scx, double scy, double scz,
            double sdx, double sdy, double sdz) {
        if (hasScaleUnderflow(anchor, sax, say, saz)
                || hasScaleUnderflow(second, sbx, sby, sbz)
                || hasScaleUnderflow(third, scx, scy, scz)
                || hasScaleUnderflow(probe, sdx, sdy, sdz)) {
            return exactSignBigDecimal(anchor, second, third, probe);
        }
        return scaledSign(sax, say, saz, sbx, sby, sbz, scx, scy, scz, sdx, sdy, sdz);
    }

    private static int scaledSign(
            double sax, double say, double saz,
            double sbx, double sby, double sbz,
            double scx, double scy, double scz,
            double sdx, double sdy, double sdz) {
        double f0x = sbx - sax;
        double f0y = sby - say;
        double f0z = sbz - saz;
        double f1x = scx - sax;
        double f1y = scy - say;
        double f1z = scz - saz;
        double f2x = sdx - sax;
        double f2y = sdy - say;
        double f2z = sdz - saz;
        double crossX = f0y * f1z - f0z * f1y;
        double crossY = f0z * f1x - f0x * f1z;
        double crossZ = f0x * f1y - f0y * f1x;
        double determinant = (crossX * f2x + crossY * f2y) + crossZ * f2z;
        double secondTimesThirdX = Math.abs(f1y * f2z) + Math.abs(f1z * f2y);
        double secondTimesThirdY = Math.abs(f1z * f2x) + Math.abs(f1x * f2z);
        double secondTimesThirdZ = Math.abs(f1x * f2y) + Math.abs(f1y * f2x);
        double scale = Math.abs(f0x) * secondTimesThirdX
                + Math.abs(f0y) * secondTimesThirdY
                + Math.abs(f0z) * secondTimesThirdZ;
        if (Math.abs(determinant) > RELATIVE_GUARD * scale && scale >= Double.MIN_NORMAL) {
            return signOf(determinant);
        }
        return exactSign(
                new Vec3(sax, say, saz),
                new Vec3(sbx, sby, sbz),
                new Vec3(scx, scy, scz),
                new Vec3(sdx, sdy, sdz));
    }

    private static double maxComponentAbs(Vec3 vector) {
        return Math.max(Math.abs(vector.x()), Math.max(Math.abs(vector.y()), Math.abs(vector.z())));
    }

    private static boolean hasScaleUnderflow(Vec3 original, double sx, double sy, double sz) {
        return isUnderflowed(original.x(), sx)
                || isUnderflowed(original.y(), sy)
                || isUnderflowed(original.z(), sz);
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
        double[] determinant = new double[0];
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
            double[] rightTerm = new double[] {-right.coordinate(axis)};
            result[axis] = grow(rightTerm, left.coordinate(axis));
        }
        return result;
    }

    private static double[] multiply(double[] left, double[] right) {
        double[] result = new double[0];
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

// 【模块职责】返回有限二进制浮点坐标的转向、圆内行列式符号。
// 【上游入口与下游输出】Planar 与三角化使用快速误差过滤，不确定时调用 Expansion。
// 【线程模型与不变量】仅符号可靠；要求标准舍入且不能重排计算。
// 【安全修改指南（供人类与轻量 AI 阅读）】改过滤常数须复测近共线和近共圆实例。

package org.jfzr.physics.navigation;

import java.math.BigDecimal;

/**
 * Exact signs for finite binary64 points. Orientation has units length² and the
 * translated incircle determinant length⁴. Only signs are returned. Filter constants
 * depend on round-to-nearest binary64 without reassociation; do not use fast math.
 */
public final class ExactPredicates {
    private static final double UNIT_ROUNDOFF = 0x1.0p-53;
    private static final double ORIENTATION_BOUND = (3.0 + 16.0 * UNIT_ROUNDOFF) * UNIT_ROUNDOFF;
    private static final double INCIRCLE_BOUND = (10.0 + 96.0 * UNIT_ROUNDOFF) * UNIT_ROUNDOFF;
    private static final double MIN_SAFE = 0x1.0p-180;
    private static final double MAX_SAFE = 0x1.0p180;

    private ExactPredicates() {
    }

    public static int orient2d(Point2 first, Point2 second, Point2 third) {
        if (!safe(first) || !safe(second) || !safe(third)) {
            return decimalOrient(first, second, third);
        }
        double left = (first.x() - third.x()) * (second.y() - third.y());
        double right = (first.y() - third.y()) * (second.x() - third.x());
        double determinant = left - right;
        double errorBound = ORIENTATION_BOUND * (Math.abs(left) + Math.abs(right));
        if (Math.abs(determinant) > errorBound) {
            return sign(determinant);
        }
        ExactVector firstVector = new ExactVector(first, third);
        ExactVector secondVector = new ExactVector(second, third);
        return firstVector.cross(secondVector).sign();
    }

    public static int incircle(Point2 first, Point2 second, Point2 third, Point2 query) {
        if (!safe(first) || !safe(second) || !safe(third) || !safe(query)) {
            return decimalIncircle(first, second, third, query);
        }
        FilterVector firstVector = new FilterVector(first, query);
        FilterVector secondVector = new FilterVector(second, query);
        FilterVector thirdVector = new FilterVector(third, query);
        double determinant = firstVector.lift() * secondVector.cross(thirdVector)
            + secondVector.lift() * thirdVector.cross(firstVector)
            + thirdVector.lift() * firstVector.cross(secondVector);
        double permanent = firstVector.lift() * secondVector.crossMagnitude(thirdVector)
            + secondVector.lift() * thirdVector.crossMagnitude(firstVector)
            + thirdVector.lift() * firstVector.crossMagnitude(secondVector);
        if (Math.abs(determinant) > INCIRCLE_BOUND * permanent) {
            return sign(determinant);
        }
        return expansionIncircle(first, second, third, query);
    }

    private static int expansionIncircle(Point2 first, Point2 second, Point2 third, Point2 query) {
        ExactVector firstVector = new ExactVector(first, query);
        ExactVector secondVector = new ExactVector(second, query);
        ExactVector thirdVector = new ExactVector(third, query);
        Expansion firstTerm = firstVector.lift().multiply(secondVector.cross(thirdVector));
        Expansion secondTerm = secondVector.lift().multiply(thirdVector.cross(firstVector));
        Expansion thirdTerm = thirdVector.lift().multiply(firstVector.cross(secondVector));
        return firstTerm.add(secondTerm).add(thirdTerm).sign();
    }

    private static boolean safe(Point2 point) {
        return safe(point.x()) && safe(point.y());
    }

    private static boolean safe(double coordinate) {
        double magnitude = Math.abs(coordinate);
        return magnitude == 0.0 || (magnitude >= MIN_SAFE && magnitude <= MAX_SAFE);
    }

    private static int sign(double value) {
        if (value > 0.0) {
            return 1;
        }
        return -1;
    }

    private record FilterVector(double x, double y) {
        FilterVector(Point2 point, Point2 origin) {
            this(point.x() - origin.x(), point.y() - origin.y());
        }

        double cross(FilterVector other) {
            return x * other.y - y * other.x;
        }

        double crossMagnitude(FilterVector other) {
            return Math.abs(x * other.y) + Math.abs(y * other.x);
        }

        double lift() {
            return x * x + y * y;
        }
    }

    private record ExactVector(Expansion x, Expansion y) {
        ExactVector(Point2 point, Point2 origin) {
            this(Expansion.difference(point.x(), origin.x()), Expansion.difference(point.y(), origin.y()));
        }

        Expansion cross(ExactVector other) {
            return x.multiply(other.y).add(y.multiply(other.x).negate());
        }

        Expansion lift() {
            return x.multiply(x).add(y.multiply(y));
        }
    }

    private static int decimalOrient(Point2 first, Point2 second, Point2 third) {
        return new DecimalVector(first, third).cross(new DecimalVector(second, third)).signum();
    }

    private static int decimalIncircle(Point2 first, Point2 second, Point2 third, Point2 query) {
        DecimalVector firstVector = new DecimalVector(first, query);
        DecimalVector secondVector = new DecimalVector(second, query);
        DecimalVector thirdVector = new DecimalVector(third, query);
        BigDecimal firstTerm = firstVector.lift().multiply(secondVector.cross(thirdVector));
        BigDecimal secondTerm = secondVector.lift().multiply(thirdVector.cross(firstVector));
        BigDecimal thirdTerm = thirdVector.lift().multiply(firstVector.cross(secondVector));
        return firstTerm.add(secondTerm).add(thirdTerm).signum();
    }

    private record DecimalVector(BigDecimal x, BigDecimal y) {
        DecimalVector(Point2 point, Point2 origin) {
            // This constructor represents the exact input bits, not their decimal display text.
            this(new BigDecimal(point.x()).subtract(new BigDecimal(origin.x())),
                new BigDecimal(point.y()).subtract(new BigDecimal(origin.y())));
        }

        BigDecimal cross(DecimalVector other) {
            return x.multiply(other.y).subtract(y.multiply(other.x));
        }

        BigDecimal lift() {
            return x.multiply(x).add(y.multiply(y));
        }
    }
}

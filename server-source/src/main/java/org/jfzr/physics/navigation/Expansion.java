// 【模块职责】保存不重叠浮点展开以给几何行列式判符。
// 【上游入口与下游输出】ExactPredicates 传入数值组合，按展开本身求符号。
// 【线程模型与不变量】按绝对量有序加项；不得先舍入求和后再判符。
// 【安全修改指南（供人类与轻量 AI 阅读）】更改误差拆分前复测指数边界和消去。

package org.jfzr.physics.navigation;

import java.util.Arrays;

/**
 * Increasing-magnitude nonoverlapping binary64 expansions. Each element represents
 * one exact addend; never round the total to a double to obtain its sign.
 * The caller restricts exponents so products, splitting, and residuals stay in range.
 */
final class Expansion {
    private static final double SPLITTER = 134_217_729.0;
    private final double[] components;

    private Expansion(double[] components) {
        this.components = components;
    }

    private record Sum(double rounded, double error) {
    }

    private static Sum twoSum(double left, double right) {
        double rounded = left + right;
        double virtualRight = rounded - left;
        double virtualLeft = rounded - virtualRight;
        double error = (left - virtualLeft) + (right - virtualRight);
        return new Sum(rounded, error);
    }

    /** Precondition: abs(left) >= abs(right). */
    private static Sum fastTwoSum(double left, double right) {
        double rounded = left + right;
        double error = right - (rounded - left);
        return new Sum(rounded, error);
    }

    private static double highBits(double value) {
        double scaled = SPLITTER * value;
        return scaled - (scaled - value);
    }

    private static Sum twoProduct(double left, double right) {
        double rounded = left * right;
        double leftHigh = highBits(left);
        double rightHigh = highBits(right);
        double leftLow = left - leftHigh;
        double rightLow = right - rightHigh;
        double error = rounded - leftHigh * rightHigh;
        error -= leftLow * rightHigh;
        error -= leftHigh * rightLow;
        return new Sum(rounded, leftLow * rightLow - error);
    }

    static Expansion difference(double left, double right) {
        Sum sum = twoSum(left, -right);
        if (sum.error == 0.0) {
            return new Expansion(new double[] {sum.rounded});
        }
        return new Expansion(new double[] {sum.error, sum.rounded});
    }

    Expansion add(Expansion other) {
        double[] merged = mergeByMagnitude(other);
        double[] result = new double[merged.length];
        Sum carry = fastTwoSum(merged[1], merged[0]);
        int count = 0;
        for (int index = 2; index < merged.length; index++) {
            // Strip the low component before merging the two rounded accumulators.
            Sum lower = fastTwoSum(merged[index], carry.error);
            if (lower.error != 0.0) {
                result[count++] = lower.error;
            }
            carry = twoSum(carry.rounded, lower.rounded);
        }
        if (carry.error != 0.0) {
            result[count++] = carry.error;
        }
        return finish(result, count, carry.rounded);
    }

    private double[] mergeByMagnitude(Expansion other) {
        double[] merged = new double[components.length + other.components.length];
        int first = 0;
        int second = 0;
        for (int index = 0; index < merged.length; index++) {
            if (second == other.components.length || (first < components.length
                && Math.abs(components[first]) <= Math.abs(other.components[second]))) {
                merged[index] = components[first++];
            } else {
                merged[index] = other.components[second++];
            }
        }
        return merged;
    }

    Expansion negate() {
        double[] result = components.clone();
        for (int index = 0; index < result.length; index++) {
            result[index] = -result[index];
        }
        return new Expansion(result);
    }

    private Expansion scale(double factor) {
        double[] result = new double[components.length * 2];
        Sum initial = twoProduct(components[0], factor);
        int count = 0;
        if (initial.error != 0.0) {
            result[count++] = initial.error;
        }
        double accumulator = initial.rounded;
        for (int index = 1; index < components.length; index++) {
            Sum product = twoProduct(components[index], factor);
            Sum lower = twoSum(accumulator, product.error);
            if (lower.error != 0.0) {
                result[count++] = lower.error;
            }
            // The ordered input expansion makes the rounded product the larger term.
            Sum upper = fastTwoSum(product.rounded, lower.rounded);
            if (upper.error != 0.0) {
                result[count++] = upper.error;
            }
            accumulator = upper.rounded;
        }
        return finish(result, count, accumulator);
    }

    private static Expansion finish(double[] result, int count, double accumulator) {
        if (accumulator != 0.0 || count == 0) {
            result[count++] = accumulator;
        }
        return new Expansion(Arrays.copyOf(result, count));
    }

    Expansion multiply(Expansion other) {
        Expansion result = difference(0.0, 0.0);
        for (double component : other.components) {
            result = result.add(scale(component));
        }
        return result;
    }

    int sign() {
        double highest = components[components.length - 1];
        if (highest > 0.0) {
            return 1;
        }
        if (highest < 0.0) {
            return -1;
        }
        return 0;
    }
}

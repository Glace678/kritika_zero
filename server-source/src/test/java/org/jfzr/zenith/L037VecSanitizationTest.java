// 【模块职责】验证 Vec 缩放防溢出求模、非有限清洗、安全归一化、模长钳制与空引用检查。
// 【上游入口与下游输出】直接调用 org.jfzr.physics.Vec 静态工厂与实例原语并断言数值契约。
// 【线程模型与不变量】纯内存无状态单线程测试；断言结果始终有限且无除零 NaN 或上溢 Infinity。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅新增边界与回归断言，不修改 Vec.add/minus/scale 纯粹语义。

package org.jfzr.zenith;

import org.jfzr.physics.Vec;

public final class L037VecSanitizationTest {
  private static int assertions;

  private static void check(boolean valid, String label) {
    assertions++;
    if (!valid) {
      throw new AssertionError(label);
    }
  }

  private static void close(double actual, double expected, double tol, String label) {
    check(
        Double.isFinite(actual) && Math.abs(actual - expected) <= tol,
        label + ": expected " + expected + " got " + actual);
  }

  private static void expectNullPointer(Runnable action, String expectedMessage, String label) {
    assertions++;
    try {
      action.run();
    } catch (NullPointerException ex) {
      check(
          expectedMessage.equals(ex.getMessage()),
          label + ": expected message '" + expectedMessage + "' got '" + ex.getMessage() + "'");
      return;
    }
    throw new AssertionError(label + ": expected NullPointerException");
  }

  private static void testLengthAndOverflowProtection() {
    close(Vec.ZERO.length(), 0.0, 0.0, "zero vector length");
    close(new Vec(-0.0, 0.0, -0.0).length(), 0.0, 0.0, "negative zero vector length");
    close(new Vec(3.0, 4.0, 0.0).length(), 5.0, 1e-12, "3-4-0 length");
    close(new Vec(1.0, 2.0, 2.0).length(), 3.0, 1e-12, "1-2-2 length");
    close(new Vec(-2.0, 3.0, -6.0).length(), 7.0, 1e-12, "-2-3--6 length");

    double minLen = new Vec(Double.MIN_VALUE, 0.0, 0.0).length();
    check(minLen == Double.MIN_VALUE, "Double.MIN_VALUE axis length preserved");
    double minDiag = new Vec(Double.MIN_VALUE, Double.MIN_VALUE, Double.MIN_VALUE).length();
    check(Double.isFinite(minDiag) && minDiag > 0.0, "Double.MIN_VALUE diagonal finite positive");

    Vec largeExact = new Vec(1.0e308, 1.0e308, 1.0e308);
    double expectedExact = 1.0e308 * Math.sqrt(3.0);
    close(largeExact.length(), expectedExact, 1e294, "1e308 cube length exact and finite");

    Vec overflowCube = new Vec(1.5e308, 1.5e308, 1.5e308);
    check(Double.isFinite(overflowCube.length()), "1.5e308 cube length must be finite");
    check(overflowCube.length() == Double.MAX_VALUE, "1.5e308 cube length clamped to MAX_VALUE");

    Vec maxCube = new Vec(Double.MAX_VALUE, Double.MAX_VALUE, Double.MAX_VALUE);
    check(maxCube.length() == Double.MAX_VALUE, "MAX_VALUE cube length clamped to MAX_VALUE");
    check(new Vec(Double.MAX_VALUE, 0.0, 0.0).length() == Double.MAX_VALUE, "MAX_VALUE axis exact");
  }

  private static void testSanitize() {
    Vec allBad = Vec.sanitize(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY);
    check(allBad == Vec.ZERO, "all non-finite sanitizes to Vec.ZERO");

    Vec negZeros = Vec.sanitize(-0.0, -0.0, -0.0);
    check(negZeros == Vec.ZERO, "negative zeros sanitize to Vec.ZERO");

    Vec mixed = Vec.sanitize(Double.NaN, -3.5, Double.POSITIVE_INFINITY);
    check(mixed.equals(new Vec(0.0, -3.5, 0.0)), "mixed non-finite sanitizes only bad axes");

    Vec mixedNegInf = Vec.sanitize(2.25, Double.NEGATIVE_INFINITY, -4.5);
    check(mixedNegInf.equals(new Vec(2.25, 0.0, -4.5)), "negative infinity sanitizes to zero");

    Vec clean = Vec.sanitize(1.5, -2.5, 3.5);
    check(clean.equals(new Vec(1.5, -2.5, 3.5)), "finite components preserved by sanitize");
  }

  private static void testNormalizeOrZero() {
    check(Vec.ZERO.normalizeOrZero() == Vec.ZERO, "zero vector normalizes to Vec.ZERO");
    check(new Vec(-0.0, 0.0, -0.0).normalizeOrZero() == Vec.ZERO, "neg-zero normalizes to ZERO");

    Vec unit34 = new Vec(3.0, 4.0, 0.0).normalizeOrZero();
    close(unit34.x(), 0.6, 1e-12, "3-4-0 unit x");
    close(unit34.y(), 0.8, 1e-12, "3-4-0 unit y");
    close(unit34.z(), 0.0, 1e-12, "3-4-0 unit z");
    close(unit34.length(), 1.0, 1e-12, "3-4-0 unit length");

    Vec tiny = new Vec(Double.MIN_VALUE, 0.0, 0.0).normalizeOrZero();
    check(tiny.equals(new Vec(1.0, 0.0, 0.0)), "Double.MIN_VALUE normalizes without NaN");

    double invSqrt3 = 1.0 / Math.sqrt(3.0);
    Vec huge = new Vec(1.5e308, -1.5e308, 1.5e308).normalizeOrZero();
    close(huge.x(), invSqrt3, 1e-12, "1.5e308 cube normalized x");
    close(huge.y(), -invSqrt3, 1e-12, "1.5e308 cube normalized y");
    close(huge.z(), invSqrt3, 1e-12, "1.5e308 cube normalized z");
    close(huge.length(), 1.0, 1e-12, "1.5e308 cube normalized length");

    Vec maxNorm = new Vec(Double.MAX_VALUE, Double.MAX_VALUE, Double.MAX_VALUE).normalizeOrZero();
    close(maxNorm.x(), invSqrt3, 1e-12, "MAX_VALUE cube normalized x");
    close(maxNorm.length(), 1.0, 1e-12, "MAX_VALUE cube normalized length");
  }

  private static void testClampMagnitude() {
    Vec base = new Vec(3.0, 4.0, 0.0);
    check(Vec.ZERO.clampMagnitude(10.0) == Vec.ZERO, "zero clamp returns ZERO");
    check(base.clampMagnitude(0.0) == Vec.ZERO, "maxLen=0 returns ZERO");
    check(base.clampMagnitude(-5.0) == Vec.ZERO, "negative maxLen returns ZERO");
    check(base.clampMagnitude(Double.NaN) == Vec.ZERO, "NaN maxLen returns ZERO");
    check(base.clampMagnitude(Double.NEGATIVE_INFINITY) == Vec.ZERO, "-Inf maxLen returns ZERO");
    check(base.clampMagnitude(Double.POSITIVE_INFINITY) == base, "+Inf maxLen keeps original");
    check(base.clampMagnitude(10.0) == base, "within maxLen keeps original instance");

    Vec clamped = base.clampMagnitude(2.5);
    close(clamped.x(), 1.5, 1e-12, "clamped 3-4-0 x");
    close(clamped.y(), 2.0, 1e-12, "clamped 3-4-0 y");
    close(clamped.z(), 0.0, 1e-12, "clamped 3-4-0 z");
    close(clamped.length(), 2.5, 1e-12, "clamped 3-4-0 length");

    Vec huge = new Vec(1.5e308, 1.5e308, 1.5e308);
    Vec hugeClamped = huge.clampMagnitude(12.0);
    close(hugeClamped.length(), 12.0, 1e-11, "1.5e308 cube clamped to 12");
    close(hugeClamped.x(), 12.0 / Math.sqrt(3.0), 1e-11, "1.5e308 cube clamped x");

    Vec hugeToMax = huge.clampMagnitude(Double.MAX_VALUE);
    check(Double.isFinite(hugeToMax.x()), "1.5e308 cube clamped to MAX_VALUE finite");
    close(hugeToMax.x(), Double.MAX_VALUE / Math.sqrt(3.0), 1e294, "1.5e308 clamped to MAX_VALUE x");

    Vec maxToMin = new Vec(Double.MAX_VALUE, 0.0, 0.0).clampMagnitude(Double.MIN_VALUE);
    check(maxToMin.equals(new Vec(Double.MIN_VALUE, 0.0, 0.0)), "MAX_VALUE clamped to MIN_VALUE");

    Vec minUnclamped = new Vec(Double.MIN_VALUE, 0.0, 0.0);
    check(minUnclamped.clampMagnitude(Double.MAX_VALUE) == minUnclamped, "MIN_VALUE stays intact");
  }

  private static void testNullGuardsAndPureArithmetic() {
    Vec a = new Vec(1.0, -2.0, 3.0);
    Vec b = new Vec(4.0, 5.0, -6.0);
    expectNullPointer(() -> a.add(null), "vector", "add(null)");
    expectNullPointer(() -> a.minus(null), "vector", "minus(null)");
    check(a.add(b).equals(new Vec(5.0, 3.0, -3.0)), "add remains pure");
    check(a.minus(b).equals(new Vec(-3.0, -7.0, 9.0)), "minus remains pure");
    check(a.scale(2.0).equals(new Vec(2.0, -4.0, 6.0)), "scale remains pure");
  }

  private static void testPlanarAndOverflowProtection() {
    close(Vec.ZERO.planar(), 0.0, 0.0, "zero vector planar");
    close(new Vec(-0.0, 99.0, -0.0).planar(), 0.0, 0.0, "negative zero planar");
    close(new Vec(3.0, 99.0, 4.0).planar(), 5.0, 1e-12, "planar ignores y component");

    double minAxis = new Vec(Double.MIN_VALUE, 5.0, 0.0).planar();
    check(minAxis == Double.MIN_VALUE, "Double.MIN_VALUE planar axis preserved");
    double minDiag = new Vec(Double.MIN_VALUE, 0.0, Double.MIN_VALUE).planar();
    check(Double.isFinite(minDiag) && minDiag > 0.0, "Double.MIN_VALUE planar diagonal finite");

    double exactLarge = new Vec(1.0e308, 0.0, 1.0e308).planar();
    close(exactLarge, 1.0e308 * Math.sqrt(2.0), 1e294, "1e308 planar exact and finite");

    double overflowPlanar = new Vec(1.5e308, 0.0, 1.5e308).planar();
    check(Double.isFinite(overflowPlanar), "1.5e308 planar must be finite");
    check(overflowPlanar == Double.MAX_VALUE, "1.5e308 planar saturated to MAX_VALUE");

    double maxPlanar = new Vec(Double.MAX_VALUE, 0.0, Double.MAX_VALUE).planar();
    check(Double.isFinite(maxPlanar), "MAX_VALUE planar must be finite");
    check(maxPlanar == Double.MAX_VALUE, "MAX_VALUE planar saturated to MAX_VALUE");
  }

  public static void main(String[] args) {
    testLengthAndOverflowProtection();
    testSanitize();
    testNormalizeOrZero();
    testClampMagnitude();
    testNullGuardsAndPureArithmetic();
    testPlanarAndOverflowProtection();
    System.out.println("L037VecSanitizationTest PASS (" + assertions + " assertions)");
  }
}

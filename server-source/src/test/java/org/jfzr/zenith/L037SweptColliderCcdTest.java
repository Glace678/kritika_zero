package org.jfzr.zenith;

import java.util.Arrays;
import java.util.List;
import org.jfzr.physics.SweptColliderCCD;
import org.jfzr.physics.SweptColliderCCD.Box;
import org.jfzr.physics.SweptColliderCCD.Hit;
import org.jfzr.physics.Vec;

/** SweptColliderCCD 起始重叠最小分离轴（MTV）、贴面平行过滤与薄墙回归测试。 */
public final class L037SweptColliderCcdTest {
  private static int assertions;

  private L037SweptColliderCcdTest() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("断言失败: " + label);
    }
  }

  private static void close(double actual, double expected, String label) {
    check(
        Math.abs(actual - expected) < 1e-9,
        label + " 期望=" + expected + " 实际=" + actual);
  }

  private static void checkNormal(Vec normal, double ex, double ey, double ez, String label) {
    check(normal != null && !normal.equals(Vec.ZERO), label + " 法向不能为零向量");
    close(normal.length(), 1.0, label + " 单位长度");
    close(normal.x(), ex, label + " normal.x");
    close(normal.y(), ey, label + " normal.y");
    close(normal.z(), ez, label + " normal.z");
  }

  private static void expectNullPointer(Runnable action, String label) {
    assertions++;
    try {
      action.run();
    } catch (NullPointerException expected) {
      return;
    }
    throw new AssertionError("期望抛出 NullPointerException: " + label);
  }

  private static Vec v(double x, double y, double z) {
    return new Vec(x, y, z);
  }

  private static void testEmbeddedStationary() {
    Box wall = new Box(9, v(1.0, 0.0, 0.0), v(2.0, 2.0, 2.0));
    Hit leftBias = SweptColliderCCD.first(v(1.1, 1.0, 1.0), Vec.ZERO, Vec.ZERO, List.of(wall));
    check(leftBias != null && leftBias.id() == 9, "起始嵌入静止-靠左面应命中");
    close(leftBias.t(), 0.0, "起始嵌入静止-靠左面 t");
    checkNormal(leftBias.normal(), -1.0, 0.0, 0.0, "起始嵌入静止-靠左面 MTV");

    Hit rightBias = SweptColliderCCD.first(v(1.9, 1.0, 1.0), Vec.ZERO, Vec.ZERO, List.of(wall));
    check(rightBias != null && rightBias.id() == 9, "起始嵌入静止-靠右面应命中");
    close(rightBias.t(), 0.0, "起始嵌入静止-靠右面 t");
    checkNormal(rightBias.normal(), 1.0, 0.0, 0.0, "起始嵌入静止-靠右面 MTV");

    Hit topBias = SweptColliderCCD.first(v(1.5, 1.95, 1.0), Vec.ZERO, Vec.ZERO, List.of(wall));
    check(topBias != null && topBias.id() == 9, "起始嵌入静止-靠顶面应命中");
    close(topBias.t(), 0.0, "起始嵌入静止-靠顶面 t");
    checkNormal(topBias.normal(), 0.0, 1.0, 0.0, "起始嵌入静止-靠顶面 MTV");
  }

  private static void testEmbeddedMinValueStep() {
    Box wall = new Box(9, v(1.0, 0.0, 0.0), v(2.0, 2.0, 2.0));
    Hit posMin =
        SweptColliderCCD.first(v(1.1, 1.0, 1.0), v(Double.MIN_VALUE, 0.0, 0.0), Vec.ZERO, List.of(wall));
    check(posMin != null && posMin.id() == 9, "极小正步长应命中");
    close(posMin.t(), 0.0, "极小正步长 t");
    checkNormal(posMin.normal(), -1.0, 0.0, 0.0, "极小正步长 MTV");

    Hit negMin =
        SweptColliderCCD.first(
            v(1.9, 1.0, 1.0), v(-Double.MIN_VALUE, 0.0, 0.0), Vec.ZERO, List.of(wall));
    check(negMin != null && negMin.id() == 9, "极小负步长应命中");
    close(negMin.t(), 0.0, "极小负步长 t");
    checkNormal(negMin.normal(), 1.0, 0.0, 0.0, "极小负步长 MTV");
  }

  private static void testEmbeddedEscapeDirection() {
    Box wall = new Box(9, v(1.0, 0.0, 0.0), v(2.0, 2.0, 2.0));
    Hit escapeLeft =
        SweptColliderCCD.first(v(1.1, 1.0, 1.0), v(-1.0, 0.0, 0.0), Vec.ZERO, List.of(wall));
    check(escapeLeft != null && escapeLeft.id() == 9, "靠近左面逃离应命中 t=0");
    close(escapeLeft.t(), 0.0, "靠近左面逃离 t");
    checkNormal(escapeLeft.normal(), -1.0, 0.0, 0.0, "靠近左面逃离不应返回推入墙内法向");

    Hit escapeRight =
        SweptColliderCCD.first(v(1.9, 1.0, 1.0), v(1.0, 0.0, 0.0), Vec.ZERO, List.of(wall));
    check(escapeRight != null && escapeRight.id() == 9, "靠近右面逃离应命中 t=0");
    close(escapeRight.t(), 0.0, "靠近右面逃离 t");
    checkNormal(escapeRight.normal(), 1.0, 0.0, 0.0, "靠近右面逃离不应返回推入墙内法向");
  }

  private static void testTangentParallelSlide() {
    Box wall = new Box(9, v(1.0, 0.0, 0.0), v(1.05, 2.0, 2.0));
    Vec half = v(0.2, 0.0, 0.0);

    Hit slideAlongZ = SweptColliderCCD.first(v(0.8, 1.0, 1.0), v(0.0, 0.0, 1.0), half, List.of(wall));
    check(slideAlongZ == null, "贴左墙面沿 +Z 平行移动不应误判 t=0 碰撞");

    Hit slideAlongY = SweptColliderCCD.first(v(0.8, 1.0, 1.0), v(0.0, 0.5, 0.0), half, List.of(wall));
    check(slideAlongY == null, "贴左墙面沿 +Y 平行移动不应误判 t=0 碰撞");

    Hit slideRightFace =
        SweptColliderCCD.first(v(1.25, 1.0, 1.0), v(0.0, 0.0, -1.0), half, List.of(wall));
    check(slideRightFace == null, "贴右墙面沿 -Z 平行移动不应误判 t=0 碰撞");

    Hit pushIntoWall =
        SweptColliderCCD.first(v(0.8, 1.0, 1.0), v(0.5, 0.0, 0.0), half, List.of(wall));
    check(pushIntoWall != null && pushIntoWall.id() == 9, "贴墙面向墙内移动仍应立即命中");
    close(pushIntoWall.t(), 0.0, "贴墙面向墙内移动 t");
    checkNormal(pushIntoWall.normal(), -1.0, 0.0, 0.0, "贴墙面向墙内移动法向");
  }

  private static void testUltraHighSpeedThinWall() {
    Box thinThick = new Box(9, v(1.0, 0.0, 0.0), v(1.05, 2.0, 2.0));
    double speed = 1e16;
    Hit hit =
        SweptColliderCCD.first(v(0.0, 1.0, 1.0), v(speed, 0.0, 0.0), v(0.2, 0.0, 0.0), List.of(thinThick));
    check(hit != null && hit.id() == 9, "超高速穿薄墙(1e16)不应穿透");
    close(hit.t(), 0.8 / speed, "超高速穿薄墙 t");
    checkNormal(hit.normal(), -1.0, 0.0, 0.0, "超高速穿薄墙法向");

    Box zeroThin = new Box(11, v(1.0, 0.0, 0.0), v(1.0, 2.0, 2.0));
    Hit zeroHit =
        SweptColliderCCD.first(v(0.0, 1.0, 1.0), v(speed, 0.0, 0.0), Vec.ZERO, List.of(zeroThin));
    check(zeroHit != null && zeroHit.id() == 11, "超高速穿零厚薄墙(1e16)不应穿透");
    close(zeroHit.t(), 1.0 / speed, "超高速穿零厚薄墙 t");
    checkNormal(zeroHit.normal(), -1.0, 0.0, 0.0, "超高速穿零厚薄墙法向");
  }

  private static void testZeroThicknessPlaneBothDirections() {
    Box thin = new Box(11, v(1.0, 0.0, 0.0), v(1.0, 2.0, 2.0));
    Hit forward = SweptColliderCCD.first(v(1.0, 1.0, 1.0), v(1.0, 0.0, 0.0), Vec.ZERO, List.of(thin));
    check(forward != null && forward.id() == 11, "零厚薄面正向穿入应命中");
    close(forward.t(), 0.0, "零厚薄面正向穿入 t");
    checkNormal(forward.normal(), -1.0, 0.0, 0.0, "零厚薄面正向穿入法向");

    Hit backward =
        SweptColliderCCD.first(v(1.0, 1.0, 1.0), v(-1.0, 0.0, 0.0), Vec.ZERO, List.of(thin));
    check(backward != null && backward.id() == 11, "零厚薄面反向穿入应命中");
    close(backward.t(), 0.0, "零厚薄面反向穿入 t");
    checkNormal(backward.normal(), 1.0, 0.0, 0.0, "零厚薄面反向穿入法向");
  }

  private static void testNullValidation() {
    Box validBox = new Box(1, v(0.0, 0.0, 0.0), v(1.0, 1.0, 1.0));
    expectNullPointer(() -> new Box(1, null, v(1.0, 1.0, 1.0)), "Box min 为空");
    expectNullPointer(() -> new Box(1, v(0.0, 0.0, 0.0), null), "Box max 为空");
    expectNullPointer(
        () -> SweptColliderCCD.first(null, Vec.ZERO, Vec.ZERO, List.of(validBox)), "origin 为空");
    expectNullPointer(
        () -> SweptColliderCCD.first(Vec.ZERO, null, Vec.ZERO, List.of(validBox)), "delta 为空");
    expectNullPointer(
        () -> SweptColliderCCD.first(Vec.ZERO, Vec.ZERO, null, List.of(validBox)), "half 为空");
    expectNullPointer(
        () -> SweptColliderCCD.first(Vec.ZERO, Vec.ZERO, Vec.ZERO, null), "obstacles 为空");
    expectNullPointer(
        () -> SweptColliderCCD.first(Vec.ZERO, Vec.ZERO, Vec.ZERO, Arrays.asList(validBox, null)),
        "obstacles 含空元素");
  }

  public static void main(String[] args) {
    testEmbeddedStationary();
    testEmbeddedMinValueStep();
    testEmbeddedEscapeDirection();
    testTangentParallelSlide();
    testUltraHighSpeedThinWall();
    testZeroThicknessPlaneBothDirections();
    testNullValidation();
    System.out.println("L037SweptColliderCcdTest PASS assertions=" + assertions);
  }
}

// 【模块职责】验证 DojoSpace 的半径、起终点边界、空引用与 Point 安全求模/限幅前置守卫。
// 【上游入口与下游输出】独立回归测试入口，经反射调用包级私有 DojoSpace 与 Point 验证全部边界契约。
// 【线程模型与不变量】无外部状态依赖，不修改 DojoSpace 可见性，断言失败即以 AssertionError 终止。
// 【安全修改指南】修改 DojoSpace 几何守卫或 Point 向量运算后必须执行本回归与 DojoStaggerSightRegression。
package org.jfzr.zenith;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

public final class L033DojoSpaceBoundsTest {
  private static final Class<?> SPACE_CLASS;
  private static final Class<?> POINT_CLASS;
  private static final Constructor<?> SPACE_CTOR;
  private static final Constructor<?> POINT_CTOR;
  private static final Method WALL_METHOD;
  private static final Method FREE_METHOD;
  private static final Method SIGHT_METHOD;
  private static final Method NORM_METHOD;
  private static final Method LIMITED_METHOD;
  private static final Method X_METHOD;
  private static final Method Y_METHOD;
  private static final Method Z_METHOD;

  private static int assertions;

  static {
    try {
      SPACE_CLASS = Class.forName("org.jfzr.feature.dojo.DojoSpace");
      POINT_CLASS = Class.forName("org.jfzr.feature.dojo.DojoSpace$Point");
      SPACE_CTOR = SPACE_CLASS.getDeclaredConstructor();
      POINT_CTOR = POINT_CLASS.getDeclaredConstructor(double.class, double.class, double.class);
      WALL_METHOD = SPACE_CLASS.getDeclaredMethod("wall", boolean.class);
      FREE_METHOD = SPACE_CLASS.getDeclaredMethod("free", POINT_CLASS, POINT_CLASS, double.class);
      SIGHT_METHOD = SPACE_CLASS.getDeclaredMethod("sight", POINT_CLASS, POINT_CLASS);
      NORM_METHOD = POINT_CLASS.getDeclaredMethod("norm");
      LIMITED_METHOD = POINT_CLASS.getDeclaredMethod("limited", double.class);
      X_METHOD = POINT_CLASS.getDeclaredMethod("x");
      Y_METHOD = POINT_CLASS.getDeclaredMethod("y");
      Z_METHOD = POINT_CLASS.getDeclaredMethod("z");
      for (var accessible : new java.lang.reflect.AccessibleObject[] {
          SPACE_CTOR, POINT_CTOR, WALL_METHOD, FREE_METHOD, SIGHT_METHOD,
          NORM_METHOD, LIMITED_METHOD, X_METHOD, Y_METHOD, Z_METHOD}) {
        accessible.setAccessible(true);
      }
    } catch (ReflectiveOperationException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  private L033DojoSpaceBoundsTest() {}

  public static void main(String[] args) throws Exception {
    testInvalidRadiusRejected();
    testFromAndToBoundsChecked();
    testSightOutOfBoundsRejected();
    testNullEndpointsRejected();
    testValidBoundaryAndWallPreserved();
    testPointLimitedRejectsInvalidMaximum();
    testPointNormAndLimitedOverflowSafe();
    System.out.println("PASS L033DojoSpaceBoundsTest (" + assertions + " assertions)");
  }

  private static void testInvalidRadiusRejected() throws Exception {
    Object space = newSpace(true);
    Object left = point(1.0, 0.5, 0.0);
    Object right = point(3.0, 0.5, 0.0);
    Object safe = point(0.0, 0.5, 0.0);
    Object far = point(20.0, 0.5, 0.0);
    double[] invalidRadii = {
        Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, -0.5, -10.0, -Double.MIN_VALUE
    };
    for (double radius : invalidRadii) {
      require(!free(space, left, right, radius), "wall bypass must be rejected for radius=" + radius);
      require(!free(space, safe, safe, radius), "stationary move must be rejected for radius=" + radius);
      require(!free(space, safe, far, radius), "oob move must be rejected for radius=" + radius);
    }
    setWall(space, false);
    for (double radius : invalidRadii) {
      require(!free(space, safe, safe, radius), "wall-off move must reject invalid radius=" + radius);
    }
  }

  private static void testFromAndToBoundsChecked() throws Exception {
    Object space = newSpace(false);
    Object center = point(0.0, 1.0, 0.0);
    Object[] outOfBounds = {
        point(16.1, 1.0, 0.0),
        point(-16.1, 1.0, 0.0),
        point(15.7, 1.0, 0.0),
        point(0.0, 1.0, 15.7),
        point(0.0, 1.0, -15.7),
        point(0.0, -0.01, 0.0),
        point(0.0, 6.01, 0.0)
    };
    for (Object bad : outOfBounds) {
      require(!free(space, bad, center, 0.4), "out-of-bounds from must be rejected: " + bad);
      require(!free(space, center, bad, 0.4), "out-of-bounds to must be rejected: " + bad);
    }
  }

  private static void testSightOutOfBoundsRejected() throws Exception {
    Object center = point(0.0, 1.0, 0.0);
    Object[] outOfBounds = {
        point(1.0, -1.0, 0.0),
        point(3.0, -1.0, 0.0),
        point(0.0, 6.5, 0.0),
        point(100.0, 1.0, 0.0),
        point(-100.0, 1.0, 0.0),
        point(0.0, 1.0, 100.0),
        point(0.0, 1.0, -100.0)
    };
    for (boolean wall : new boolean[] {false, true}) {
      Object space = newSpace(wall);
      for (Object bad : outOfBounds) {
        require(!sight(space, bad, center),
            "sight must reject out-of-bounds a with wall=" + wall + ": " + bad);
        require(!sight(space, center, bad),
            "sight must reject out-of-bounds b with wall=" + wall + ": " + bad);
      }
      require(!sight(space, point(1.0, -1.0, 0.0), point(3.0, -1.0, 0.0)),
          "sight must reject underground wall-bypass pair with wall=" + wall);
      require(!sight(space, point(-100.0, 1.0, 0.0), point(100.0, 1.0, 0.0)),
          "sight must reject out-of-arena pair with wall=" + wall);
    }
    Object wallOff = newSpace(false);
    require(sight(wallOff, point(16.0, 0.0, -16.0), point(-16.0, 6.0, 16.0)),
        "sight on exact +-16 and y=[0,6] boundary must be allowed when wall=false");
  }

  private static void testNullEndpointsRejected() throws Exception {
    Object valid = point(0.0, 0.0, 0.0);
    for (boolean wall : new boolean[] {false, true}) {
      Object space = newSpace(wall);
      require(!free(space, null, valid, 0.4), "free(null, valid) must return false");
      require(!free(space, valid, null, 0.4), "free(valid, null) must return false");
      require(!free(space, null, null, 0.4), "free(null, null) must return false");
      require(!sight(space, null, valid), "sight(null, valid) must return false");
      require(!sight(space, valid, null), "sight(valid, null) must return false");
      require(!sight(space, null, null), "sight(null, null) must return false");
    }
  }

  private static void testValidBoundaryAndWallPreserved() throws Exception {
    Object space = newSpace(false);
    require(free(space, point(16.0, 0.0, -16.0), point(-16.0, 6.0, 16.0), 0.0),
        "radius=0 on exact +-16 and y=[0,6] boundary must be allowed");
    require(free(space, point(15.6, 0.0, -15.6), point(-15.6, 6.0, 15.6), 0.4),
        "exact +-(16 - radius) boundary must be allowed");

    setWall(space, true);
    Object beforeWall = point(1.5, 0.5, 0.0);
    Object afterWall = point(3.0, 0.5, 0.0);
    require(!free(space, beforeWall, afterWall, 0.0), "wall must block crossing at radius=0");
    require(!free(space, beforeWall, afterWall, 0.4), "wall must block crossing at radius=0.4");
    require(!sight(space, beforeWall, afterWall), "wall must block sightline");

    Object aroundA = point(1.5, 0.5, 1.6);
    Object aroundB = point(3.0, 0.5, 1.6);
    require(free(space, aroundA, aroundB, 0.4), "path around wall must be free");
    require(sight(space, aroundA, aroundB), "sightline around wall must be clear");

    Object overA = point(1.5, 2.5, 0.0);
    Object overB = point(3.0, 2.5, 0.0);
    require(free(space, overA, overB, 0.4), "path over wall must be free");
  }

  private static void testPointLimitedRejectsInvalidMaximum() throws Exception {
    Object vec = point(3.0, 4.0, 0.0);
    double[] invalidLimits = {-1.0, -1e-9, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY};
    for (double limit : invalidLimits) {
      expectIllegalArgument(() -> limited(vec, limit), "limited(" + limit + ")");
    }
    Object zeroed = limited(vec, 0.0);
    require(norm(zeroed) == 0.0, "limited(0.0) must return zero-length vector");
    Object unchanged = limited(vec, 10.0);
    require(unchanged.equals(vec), "limited(10.0) must keep shorter vector unchanged");
    Object capped = limited(vec, 2.5);
    require(Math.abs(x(capped) - 1.5) < 1e-12 && Math.abs(y(capped) - 2.0) < 1e-12,
        "limited(2.5) must scale proportionally without direction reversal");
  }

  private static void testPointNormAndLimitedOverflowSafe() throws Exception {
    Object zero = point(0.0, 0.0, 0.0);
    require(norm(zero) == 0.0, "norm(0,0,0) must be 0");

    Object huge = point(1e200, 1e200, 1e200);
    double hugeNorm = norm(huge);
    double expectedHuge = 1e200 * Math.sqrt(3.0);
    require(Double.isFinite(hugeNorm) && Math.abs(hugeNorm - expectedHuge) / expectedHuge < 1e-12,
        "norm(1e200,1e200,1e200) must not overflow to Infinity, got " + hugeNorm);

    Object clamped = limited(huge, 4.0);
    double clampedNorm = norm(clamped);
    require(Double.isFinite(clampedNorm) && Math.abs(clampedNorm - 4.0) < 1e-12,
        "limited(4.0) on huge vector must not zero out, got norm=" + clampedNorm);
    require(x(clamped) > 0 && y(clamped) > 0 && z(clamped) > 0,
        "limited(4.0) on positive huge vector must preserve positive direction");

    Object tiny = point(1e-200, 1e-200, 1e-200);
    double tinyNorm = norm(tiny);
    double expectedTiny = 1e-200 * Math.sqrt(3.0);
    require(tinyNorm > 0 && Math.abs(tinyNorm - expectedTiny) / expectedTiny < 1e-12,
        "norm(1e-200,1e-200,1e-200) must not underflow to 0, got " + tinyNorm);

    Object maxVec = point(Double.MAX_VALUE, Double.MAX_VALUE, Double.MAX_VALUE);
    Object maxClamped = limited(maxVec, 4.0);
    double expectedComp = 4.0 / Math.sqrt(3.0);
    double maxClampedNorm = norm(maxClamped);
    require(Double.isFinite(maxClampedNorm) && Math.abs(maxClampedNorm - 4.0) < 1e-12,
        "limited(4.0) on Double.MAX_VALUE vector must have norm 4.0, got " + maxClampedNorm);
    require(Math.abs(x(maxClamped) - expectedComp) < 1e-12
            && Math.abs(y(maxClamped) - expectedComp) < 1e-12
            && Math.abs(z(maxClamped) - expectedComp) < 1e-12,
        "limited(4.0) on Double.MAX_VALUE vector must preserve equal positive direction");

    Object signedMax = point(-Double.MAX_VALUE, Double.MAX_VALUE, -Double.MAX_VALUE);
    Object signedClamped = limited(signedMax, 4.0);
    require(Math.abs(x(signedClamped) + expectedComp) < 1e-12
            && Math.abs(y(signedClamped) - expectedComp) < 1e-12
            && Math.abs(z(signedClamped) + expectedComp) < 1e-12,
        "limited(4.0) on signed Double.MAX_VALUE vector must preserve component signs");

    Object subnormal = point(1e-320, 1e-320, 1e-320);
    Object subnormalClamped = limited(subnormal, 4.0);
    require(subnormalClamped.equals(subnormal),
        "limited(4.0) on subnormal tiny vector must keep it unchanged without underflow");
  }

  private static Object newSpace(boolean wallEnabled) throws Exception {
    Object space = SPACE_CTOR.newInstance();
    setWall(space, wallEnabled);
    return space;
  }

  private static void setWall(Object space, boolean enabled) throws Exception {
    WALL_METHOD.invoke(space, enabled);
  }

  private static Object point(double x, double y, double z) throws Exception {
    return POINT_CTOR.newInstance(x, y, z);
  }

  private static boolean free(Object space, Object from, Object to, double radius) throws Exception {
    return (boolean) FREE_METHOD.invoke(space, from, to, radius);
  }

  private static boolean sight(Object space, Object a, Object b) throws Exception {
    return (boolean) SIGHT_METHOD.invoke(space, a, b);
  }

  private static double norm(Object p) throws Exception {
    return (double) NORM_METHOD.invoke(p);
  }

  private static Object limited(Object p, double max) throws Exception {
    try {
      return LIMITED_METHOD.invoke(p, max);
    } catch (InvocationTargetException e) {
      if (e.getCause() instanceof RuntimeException runtime) {
        throw runtime;
      }
      throw e;
    }
  }

  private static double x(Object p) throws Exception {
    return (double) X_METHOD.invoke(p);
  }

  private static double y(Object p) throws Exception {
    return (double) Y_METHOD.invoke(p);
  }

  private static double z(Object p) throws Exception {
    return (double) Z_METHOD.invoke(p);
  }

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }

  private static void expectIllegalArgument(ThrowingAction action, String label) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      assertions++;
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException for " + label);
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
    assertions++;
  }
}

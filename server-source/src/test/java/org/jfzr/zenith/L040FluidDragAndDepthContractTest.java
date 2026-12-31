// 【模块职责】验证 FluidDragModel 参数校验统一性与 WaterZoneInteractionService.Zone.depth 边界钳制及抗溢出 IDW 契约。
// 【上游入口与下游输出】直接调用 FluidDragModel 与 WaterZoneInteractionService.Zone，断言异常语义与有限非负结果。
// 【线程模型与不变量】单线程无状态契约测试；非法入参统一抛 IllegalArgumentException("fluid input")，水深恒有限非负。
// 【安全修改指南（供人类与轻量 AI 阅读）】改动 FluidDragModel 或 Zone.depth 后必须重跑本契约测试与既有水体回归。

package org.jfzr.zenith;

import java.util.List;
import org.jfzr.physics.FluidDragModel;
import org.jfzr.physics.Vec;
import org.jfzr.physics.WaterZoneInteractionService.Zone;

public final class L040FluidDragAndDepthContractTest {
  private static int assertions;

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError(label);
    }
  }

  private static void expectFluidInputError(Runnable action, String label) {
    assertions++;
    try {
      action.run();
    } catch (IllegalArgumentException ex) {
      if (!"fluid input".equals(ex.getMessage())) {
        throw new AssertionError(
            label + ": expected message 'fluid input' got '" + ex.getMessage() + "'");
      }
      return;
    }
    throw new AssertionError(label + ": expected IllegalArgumentException");
  }

  private static void verifyFluidDragValidation() {
    expectFluidInputError(
        () -> FluidDragModel.effect(new Vec(0, -5, 0), Double.NaN),
        "effect short-circuit must not bypass NaN depth");
    expectFluidInputError(
        () -> FluidDragModel.effect(new Vec(0, -5, 0), -0.1),
        "effect short-circuit must not bypass negative depth");
    expectFluidInputError(
        () -> FluidDragModel.effect(new Vec(0, -5, 0), Double.POSITIVE_INFINITY),
        "effect short-circuit must not bypass infinite depth");
    expectFluidInputError(
        () -> FluidDragModel.effect(null, 0.5),
        "effect must reject null velocity with fluid input");

    expectFluidInputError(
        () -> FluidDragModel.attenuate(null, 0.5, 0.5, 0.1),
        "attenuate must reject null velocity with fluid input");
    expectFluidInputError(
        () -> FluidDragModel.attenuate(new Vec(1, 0, 0), Double.NaN, 0.5, 0.1),
        "attenuate must reject NaN depth");
    expectFluidInputError(
        () -> FluidDragModel.attenuate(new Vec(1, 0, 0), 0.5, Double.POSITIVE_INFINITY, 0.1),
        "attenuate must reject infinite drag");
    expectFluidInputError(
        () -> FluidDragModel.attenuate(new Vec(1, 0, 0), 0.5, 0.5, -0.01),
        "attenuate must reject negative seconds");

    Vec attenuated = FluidDragModel.attenuate(new Vec(1, 0, 0), 1e308, 1e308, 0.1);
    check(
        Double.isFinite(attenuated.x())
            && Double.isFinite(attenuated.y())
            && Double.isFinite(attenuated.z()),
        "attenuate large finite depth and drag must return finite vector");
    check(
        attenuated.x() >= 0.0 && attenuated.x() <= 1.0,
        "attenuate large finite input must attenuate within [0, 1]");

    Vec zeroDt = FluidDragModel.attenuate(new Vec(1, 2, 3), 1.2, Double.MAX_VALUE, 0.0);
    check(
        zeroDt.equals(new Vec(1, 2, 3)),
        "attenuate with zero seconds and extreme drag must not produce NaN");
  }

  private static void verifyRectangularDepthClamping() {
    Zone slopedRect =
        new Zone(
            "test_rect",
            List.of(
                new Vec(0, 0.1, 0),
                new Vec(1, 1.0, 0),
                new Vec(1, 1.0, 1),
                new Vec(0, 0.1, 1)),
            1.0,
            1.2,
            0.5);

    double outsideWest = slopedRect.depth(new Vec(-5, 0, 0.5));
    check(
        Double.isFinite(outsideWest) && outsideWest >= 0.0,
        "outside west point must return finite non-negative depth");
    check(
        Math.abs(outsideWest - 0.1) <= 1e-12,
        "outside west point must clamp u to 0.0 and return west edge depth");

    double outsideEast = slopedRect.depth(new Vec(10, 0, 0.5));
    check(
        Math.abs(outsideEast - 1.0) <= 1e-12,
        "outside east point must clamp u to 1.0 and return east edge depth");

    double center = slopedRect.depth(new Vec(0.5, 0, 0.5));
    check(
        Math.abs(center - 0.55) <= 1e-12,
        "interior bilinear interpolation must remain exact");
  }

  private static void verifyTriangleIdwOverflowResistance() {
    Zone triangle =
        new Zone(
            "test_tri",
            List.of(
                new Vec(0, 0.2, 0),
                new Vec(4, 0.6, 0),
                new Vec(0, 1.0, 4)),
            1.0,
            1.2,
            0.5);

    double farDepth = triangle.depth(new Vec(1e200, 0, 0));
    check(
        Double.isFinite(farDepth) && farDepth >= 0.0,
        "triangle depth at 1e200 must be finite and non-negative (not NaN)");
    check(
        farDepth >= 0.2 - 1e-12 && farDepth <= 1.0 + 1e-12,
        "triangle depth at 1e200 must lie within vertex depth convex hull");

    double atVertex = triangle.depth(new Vec(4.0, 0, 0.0));
    check(
        Math.abs(atVertex - 0.6) <= 1e-12,
        "point coinciding with vertex must return exact vertex depth");

    double nearCenter = triangle.depth(new Vec(1.0, 0, 1.0));
    check(
        Double.isFinite(nearCenter) && nearCenter >= 0.2 && nearCenter <= 1.0,
        "interior triangle IDW depth must be finite and within convex hull");
  }

  private static void verifyExtremeCoordinateAndDepthOverflowProtection() {
    Zone extremeRect =
        new Zone(
            "extreme_rect",
            List.of(
                new Vec(-1e308, 0.2, -1e308),
                new Vec(1e308, 0.8, -1e308),
                new Vec(1e308, 1.0, 1e308),
                new Vec(-1e308, 0.4, 1e308)),
            1.0,
            1.2,
            0.5);

    double rectCenter = extremeRect.depth(new Vec(0.0, 0.0, 0.0));
    check(
        Double.isFinite(rectCenter) && Math.abs(rectCenter - 0.6) <= 1e-12,
        "extreme span rectangle center must interpolate without Infinity/Infinity NaN");
    double rectCorner = extremeRect.depth(new Vec(1e308, 0.0, 1e308));
    check(
        Double.isFinite(rectCorner) && Math.abs(rectCorner - 1.0) <= 1e-12,
        "extreme span rectangle corner must return finite corner depth");
    double rectOutside = extremeRect.depth(new Vec(-1e308, 0.0, -1e308));
    check(
        Double.isFinite(rectOutside) && Math.abs(rectOutside - 0.2) <= 1e-12,
        "extreme span rectangle SW corner must return finite SW depth");

    Zone hugeDepthRect =
        new Zone(
            "huge_depth_rect",
            List.of(
                new Vec(0, Double.MAX_VALUE, 0),
                new Vec(4, Double.MAX_VALUE, 0),
                new Vec(4, Double.MAX_VALUE, 4),
                new Vec(0, Double.MAX_VALUE, 4)),
            1.0,
            1.2,
            0.5);
    double hugeRectDepth = hugeDepthRect.depth(new Vec(1.2, 0.0, 2.8));
    check(
        Double.isFinite(hugeRectDepth) && hugeRectDepth >= 0.0,
        "rectangular depth with Double.MAX_VALUE vertices must remain finite");

    Zone extremeIdw =
        new Zone(
            "extreme_idw",
            List.of(
                new Vec(-1e308, 1e308, -1e308),
                new Vec(1e308, 1e308, -1e308),
                new Vec(-1e308, 1e308, 1e308)),
            1.0,
            1.2,
            0.5);
    double extremeIdwDepth = extremeIdw.depth(new Vec(1e308, 0.0, 1e308));
    check(
        Double.isFinite(extremeIdwDepth) && extremeIdwDepth > 0.0,
        "IDW with extreme coordinates and 1e308 vertex depths must be finite (no NaN or Infinity)");

    Zone hugeDepthTri =
        new Zone(
            "huge_depth_tri",
            List.of(
                new Vec(0, 1e308, 0),
                new Vec(4, 1e308, 0),
                new Vec(0, 1e308, 4)),
            1.0,
            1.2,
            0.5);
    double nearOrigin = hugeDepthTri.depth(new Vec(0.01, 0.0, 0.01));
    check(
        Double.isFinite(nearOrigin) && nearOrigin > 0.0,
        "IDW near vertex with 1e308 depth must not overflow vertex.y * weight to Infinity");
    double exactCoincide = hugeDepthTri.depth(new Vec(0.0, 0.0, 0.0));
    check(
        exactCoincide == 1e308,
        "IDW exact vertex coincidence must still return exact vertex depth");

    Zone maxDepthTri =
        new Zone(
            "max_depth_tri",
            List.of(
                new Vec(0, Double.MAX_VALUE, 0),
                new Vec(4, Double.MAX_VALUE, 0),
                new Vec(2, Double.MAX_VALUE, 3)),
            1.0,
            1.2,
            0.5);
    double maxTriCenter = maxDepthTri.depth(new Vec(2.0, 0.0, 1.0));
    check(
        Double.isFinite(maxTriCenter) && maxTriCenter > 0.0,
        "IDW with Double.MAX_VALUE vertex depths must remain finite");
  }

  public static void main(String[] args) {
    verifyFluidDragValidation();
    verifyRectangularDepthClamping();
    verifyTriangleIdwOverflowResistance();
    verifyExtremeCoordinateAndDepthOverflowProtection();
    System.out.println("L040FluidDragAndDepthContractTest PASS (" + assertions + " assertions)");
  }
}

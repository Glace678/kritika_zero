// 【模块职责】提供点排序、共线线段和严格相交基础判定。
// 【上游入口与下游输出】MutableTriangulation 与 RingValidation 调用 ExactPredicates 的方向符号。
// 【线程模型与不变量】确定排序及严格相交与端点相接必须区分。
// 【安全修改指南（供人类与轻量 AI 阅读）】改相交前测试共线端点、重叠和真正横穿。

package org.jfzr.physics.navigation;

import java.util.Comparator;

/** Exact-sign planar intersection helpers shared by the mesh and path diagnostics. */
public final class Planar {
    static final Comparator<Point2> POINT_ORDER = Comparator.comparingDouble(Point2::x)
        .thenComparingDouble(Point2::y);

    private Planar() {
    }

    public static boolean onSegment(Point2 point, Point2 start, Point2 end) {
        return ExactPredicates.orient2d(start, end, point) == 0
            && point.x() >= Math.min(start.x(), end.x())
            && point.x() <= Math.max(start.x(), end.x())
            && point.y() >= Math.min(start.y(), end.y())
            && point.y() <= Math.max(start.y(), end.y());
    }

    public static boolean crossProperly(Point2 first, Point2 second, Point2 third, Point2 fourth) {
        return ExactPredicates.orient2d(first, second, third)
            * ExactPredicates.orient2d(first, second, fourth) < 0
            && ExactPredicates.orient2d(third, fourth, first)
            * ExactPredicates.orient2d(third, fourth, second) < 0;
    }
}

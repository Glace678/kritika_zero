// 【模块职责】表示导航平面坐标并提供两点距离。
// 【上游入口与下游输出】网格、漏斗与路径索引交换二维坐标，不包含水深。
// 【线程模型与不变量】值类型；坐标单位由调用者统一，不能混用贴图像素。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增几何等价判定须明确精度，不改现有顶点身份。

package org.jfzr.physics.navigation;

/** Planar navigation coordinate, in the same units as the input map. */
public record Point2(double x, double y) {
    public Point2 {
        if (!Double.isFinite(x) || !Double.isFinite(y)) {
            throw new IllegalArgumentException("Non-finite navigation coordinate");
        }
        if (x == 0.0) {
            x = 0.0;
        }
        if (y == 0.0) {
            y = 0.0;
        }
    }

    public double distance(Point2 other) {
        return Math.hypot(x - other.x, y - other.y);
    }
}

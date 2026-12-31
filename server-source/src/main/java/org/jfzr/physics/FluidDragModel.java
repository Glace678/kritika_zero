// 【模块职责】估算浅水对速度的衰减与可视效果分类。
// 【上游入口与下游输出】WaterZoneInteractionService 传入速度、深度、阻尼和时间，返回速度或能量。
// 【线程模型与不变量】无可变状态；模型结果不改变有效坐标。
// 【安全修改指南（供人类与轻量 AI 阅读）】改阻尼先复核深度为零和衰减方向。

package org.jfzr.physics;

public final class FluidDragModel {
  private FluidDragModel() {}

  public static Vec attenuate(Vec input, double depth, double drag, double seconds) {
    if (input == null
        || !Double.isFinite(depth)
        || !Double.isFinite(drag)
        || !Double.isFinite(seconds)
        || depth < 0
        || drag < 0
        || seconds < 0) {
      throw new IllegalArgumentException("fluid input");
    }

    double rate =
        (depth == 0 || drag == 0 || seconds == 0)
            ? 1.0
            : Math.exp(-drag * Math.min(1.2, depth) * seconds);
    return new Vec(input.x() * rate, input.y() * Math.sqrt(rate), input.z() * rate);
  }

  public static double energy(Vec v, double depth) {
    if (v == null || !Double.isFinite(depth) || depth < 0.0) {
      throw new IllegalArgumentException("fluid input");
    }

    return Math.min(
        1, Math.hypot(v.planar() * .09, Math.max(0, -v.y()) * .22) * Math.clamp(depth * 3, .2, 1));
  }

  public static String effect(Vec v, double depth) {
    double impactEnergy = energy(v, depth);
    if (v.y() < -3.5 || impactEnergy > .85) {
      return "water_impact_heavy";
    }

    return v.planar() >= 3.5 ? "water_step_sprint" : "water_step_walk";
  }
}

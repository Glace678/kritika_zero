package org.jfzr.physics;

public final class FluidDragModel {
  private FluidDragModel() {}

  public static Vec attenuate(Vec input, double depth, double drag, double seconds) {
    if (!Double.isFinite(depth + drag + seconds) || depth < 0 || drag < 0 || seconds < 0) {
      throw new IllegalArgumentException("fluid input");
    }

    double rate = Math.exp(-drag * Math.min(1.2, depth) * seconds);
    return new Vec(input.x() * rate, input.y() * Math.sqrt(rate), input.z() * rate);
  }

  public static double energy(Vec v, double depth) {
    return Math.min(
        1, Math.hypot(v.planar() * .09, Math.max(0, -v.y()) * .22) * Math.clamp(depth * 3, .2, 1));
  }

  public static String effect(Vec v, double depth) {
    if (v.y() < -3.5 || energy(v, depth) > .85) {
      return "water_impact_heavy";
    }

    return v.planar() >= 3.5 ? "water_step_sprint" : "water_step_walk";
  }
}

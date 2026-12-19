/*
 * 【模块职责】输出陪练真实 Fisher 核对输入、显式矩阵、求解与投影的逐步行。
 * 【上游入口与下游输出】由冷验三进程执行；独立数学验证器读取原始记录。
 * 【线程模型与不变量】不共享状态、不改真实账号；只通过生产策略的同一数值步。
 * 【安全修改指南】强偏、稀少和单招不是批准实服 NPC 行为，须保留非有限与维数负控。
 */
package org.jfzr.pvp.arena;

import java.util.Arrays;
import java.util.SplittableRandom;

public final class FisherPolicyEdgeRegression {
  private static void output(String tag, double[] prior, int direction) {
    var entry = FisherPolicy.step(prior, direction);
    System.out.printf("%s\t%d\t%s\t%s\t%s\t%s\t%.17g\t%s\t%.17g%n", tag, direction,
        Arrays.toString(entry.before()), Arrays.deepToString(entry.fisher()), Arrays.toString(entry.gradient()),
        Arrays.toString(entry.delta()), entry.mix(), Arrays.toString(entry.after()), entry.entropy());
    prior[0] = -1;
    if (entry.before()[0] < 0) {
      throw new AssertionError("mutable source escaped");
    }
  }

  private static void invalid(String label, double[] weights, int direction) {
    try {
      FisherPolicy.step(weights, direction);
      throw new AssertionError("accepted invalid " + label);
    } catch (IllegalArgumentException expected) {
      System.out.println("REJECT\t" + label);
    }
  }

  private static void requireDetachedState() {
    var policy = new FisherPolicy();
    var before = policy.current();
    try {
      policy.observe(3);
      throw new AssertionError("invalid practice direction");
    } catch (IllegalArgumentException expected) {
      if (!Arrays.equals(before, policy.current())) {
        throw new AssertionError("failed update mutated published policy");
      }
    }
    var entry = policy.observe(0);
    var published = policy.current();
    entry.after()[0] = Double.NaN;
    if (!Arrays.equals(published, policy.current())) {
      throw new AssertionError("returned trace can corrupt policy");
    }
  }

  public static void main(String[] args) {
    var rng = new SplittableRandom(Long.parseLong(args[0]));
    System.out.println("PID\t" + ProcessHandle.current().pid());
    requireDetachedState();
    invalid("nan", new double[] {Double.NaN, 0, 1}, 0);
    invalid("infinite", new double[] {Double.POSITIVE_INFINITY, 0, 1}, 0);
    invalid("negative", new double[] {-.1, .1, 1}, 0);
    invalid("incorrect-mass", new double[] {.2, .2, .2}, 0);
    invalid("only-one-defined-action", new double[] {1}, 0);
    invalid("missing", null, 0);
    invalid("unknown-direction", new double[] {.2, .3, .5}, 3);
    for (int action = 0; action < 3; action++) {
      output("single-active", new double[] {1, 0, 0}, action);
      output("rare", new double[] {1, Double.MIN_VALUE, 1e-250}, action);
      output("two-support", new double[] {0, .5, .5}, action);
      output("strong-bias", new double[] {.999, .0009, .0001}, action);
    }
    for (int item = 0; item < 256; item++) {
      double left = StrictMath.pow(rng.nextDouble(), 9);
      double center = StrictMath.pow(rng.nextDouble(), 9);
      double right = StrictMath.pow(rng.nextDouble(), 9);
      double sum = left + center + right;
      output("mixed", new double[] {left / sum, center / sum, right / sum}, rng.nextInt(3));
    }
  }
}

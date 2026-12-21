/*
 * 【模块职责】对本地陪练的三种招式计算 Fisher 自然梯度及最小熵投影。
 * 【上游入口与下游输出】陪练接收上一回合实际闪避方向；纯数值步支持核验已知初始概率。
 * 【线程模型与不变量】单练习房间顺序更新；缓冲不会改变已发布的策略。
 * 【安全修改指南】不把离线遥测解释为原游戏动作授权；修改须重新做独立线性系统对账。
 */
package org.jfzr.pvp.arena;

import java.util.Arrays;

public final class FisherPolicy {
  public static final double FLOOR = 0.9;
  public static final double DAMPING = 0.05;
  private static final int SIZE = 3;
  private static final double STEP = 0.45;
  private static final double MASS_TOLERANCE = 2e-14;
  // Preserve the mathematical floor across the few rounded log/multiply/add operations.
  private static final double PROJECTION_FLOOR = FLOOR + 8 * Math.ulp(FLOOR);
  private double[] policy = {1.0 / 3, 1.0 / 3, 1.0 / 3};

  public record Update(double[] before, double[][] fisher, double[] gradient, double[] delta,
      double mix, double[] after, double entropy) {}

  public double[] current() {
    return policy.clone();
  }

  public Update observe(int preferred) {
    var next = step(policy, preferred);
    policy = next.after().clone();
    return next;
  }

  public static Update step(double[] distribution, int preferred) {
    if (preferred < 0 || preferred >= SIZE) {
      throw new IllegalArgumentException("Unknown practice direction");
    }
    if (distribution == null || distribution.length != SIZE) {
      throw new IllegalArgumentException("Expected all three practice actions");
    }
    double[] before = distribution.clone();
    checkDistribution(before);
    double[][] fisher = covariance(before);
    double[] gradient = gradient(before, preferred);
    double[] delta = solve(fisher, gradient);
    double[] candidate = softmax(before, delta);
    double mix = projectionMix(candidate);
    double[] after = mixed(candidate, mix);
    checkDistribution(after);
    double entropy = entropy(after);
    if (!Double.isFinite(entropy) || entropy < FLOOR) {
      throw new IllegalStateException("Practice policy entropy underflow");
    }
    return new Update(before, fisher, gradient, delta, mix, after, entropy);
  }

  private static void checkDistribution(double[] values) {
    double mass = 0;
    for (double probability : values) {
      if (!Double.isFinite(probability) || probability < 0 || probability > 1) {
        throw new IllegalArgumentException("Invalid practice probability");
      }
      mass += probability;
    }
    if (Math.abs(mass - 1.0) > MASS_TOLERANCE) {
      throw new IllegalArgumentException("Practice probabilities are not normalized");
    }
  }

  private static double score(int outcome, int coefficient, double[] p) {
    return (outcome == coefficient ? 1.0 : 0.0) - p[coefficient];
  }

  private static double[] gradient(double[] p, int preferred) {
    double[] g = new double[SIZE];
    for (int i = 0; i < SIZE; i++) {
      g[i] = p[preferred] * score(preferred, i, p);
    }
    return g;
  }

  private static double[][] covariance(double[] p) {
    double[][] result = new double[SIZE][SIZE];
    for (int action = 0; action < SIZE; action++) {
      addOuter(result, p, action);
    }
    return result;
  }

  private static void addOuter(double[][] result, double[] p, int action) {
    for (int i = 0; i < SIZE; i++) {
      for (int j = 0; j < SIZE; j++) {
        result[i][j] += p[action] * score(action, i, p) * score(action, j, p);
      }
    }
  }

  private static double[][] cholesky(double[][] covariance) {
    double[][] lower = new double[SIZE][SIZE];
    for (int i = 0; i < SIZE; i++) {
      for (int j = 0; j <= i; j++) {
        double diagonal = i == j ? DAMPING : 0.0;
        double value = covariance[i][j] + diagonal - dot(lower[i], lower[j], j);
        lower[i][j] = i == j ? StrictMath.sqrt(value) : value / lower[j][j];
      }
    }
    return lower;
  }

  private static double dot(double[] a, double[] b, int size) {
    double value = 0;
    for (int i = 0; i < size; i++) {
      value += a[i] * b[i];
    }
    return value;
  }

  private static double[] solve(double[][] covariance, double[] g) {
    double[][] lower = cholesky(covariance);
    double[] intermediate = new double[SIZE];
    for (int i = 0; i < SIZE; i++) {
      intermediate[i] = (g[i] - dot(lower[i], intermediate, i)) / lower[i][i];
    }
    double[] result = new double[SIZE];
    for (int i = SIZE - 1; i >= 0; i--) {
      result[i] = (intermediate[i] - tail(lower, result, i)) / lower[i][i];
    }
    return result;
  }

  private static double tail(double[][] lower, double[] solved, int index) {
    double value = 0;
    for (int j = index + 1; j < SIZE; j++) {
      value += lower[j][index] * solved[j];
    }
    return value;
  }

  private static double[] softmax(double[] p, double[] delta) {
    double[] logits = new double[SIZE];
    for (int i = 0; i < SIZE; i++) {
      logits[i] = StrictMath.log(p[i]) + STEP * delta[i];
    }
    double max = Arrays.stream(logits).max().orElseThrow();
    double sum = 0;
    for (int i = 0; i < SIZE; i++) {
      logits[i] = StrictMath.exp(logits[i] - max);
      sum += logits[i];
    }
    for (int i = 0; i < SIZE; i++) {
      logits[i] /= sum;
    }
    return logits;
  }

  static double entropy(double[] p) {
    double h = 0;
    for (double probability : p) {
      // The continuous extension of -p log(p) at p = 0 is zero.
      if (probability != 0.0) {
        h -= probability * StrictMath.log(probability);
      }
    }
    return h;
  }

  private static double[] mixed(double[] p, double t) {
    double[] result = new double[SIZE];
    for (int i = 0; i < SIZE; i++) {
      result[i] = (1 - t) * p[i] + t / SIZE;
    }
    return result;
  }

  private static double projectionMix(double[] p) {
    if (entropy(p) >= PROJECTION_FLOOR) {
      return 0;
    }
    double low = 0;
    double high = 1;
    for (int i = 0; i < 56; i++) {
      double mid = (low + high) / 2;
      if (entropy(mixed(p, mid)) < PROJECTION_FLOOR) {
        low = mid;
      } else {
        high = mid;
      }
    }
    return high;
  }
}

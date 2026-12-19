/*
 * 【模块职责】对本地陪练的三种招式计算 Fisher 自然梯度及最小熵投影。
 * 【上游入口与下游输出】仅接收上一回合实际闪避方向，给出下回合的有界概率及计算回执。
 * 【线程模型与不变量】单练习房间顺序更新；缓冲不会改变已发布的策略。
 * 【安全修改指南】不把离线遥测解释为原游戏动作授权；修改须重新做独立线性系统对账。
 */
package org.jfzr.pvp.arena;

import java.util.Arrays;

final class FisherPolicy {
  static final double FLOOR = 0.9;
  static final double DAMPING = 0.05;
  private static final int SIZE = 3;
  private static final double STEP = 0.45;
  private double[] policy = {1.0 / 3, 1.0 / 3, 1.0 / 3};

  record Update(double[] before, double[][] fisher, double[] gradient, double[] delta,
      double mix, double[] after, double entropy) {}

  double[] current() {
    return policy.clone();
  }

  Update observe(int preferred) {
    if (preferred < 0 || preferred >= SIZE) {
      throw new IllegalArgumentException("Unknown practice direction");
    }
    double[] before = current();
    double[][] fisher = covariance(before);
    double[] gradient = gradient(before, preferred);
    double[] delta = solve(fisher, gradient);
    double[] candidate = softmax(before, delta);
    double mix = projectionMix(candidate);
    policy = mixed(candidate, mix);
    double entropy = entropy(policy);
    if (!Double.isFinite(entropy) || entropy < FLOOR) {
      throw new IllegalStateException("Practice policy entropy underflow");
    }
    return new Update(before, fisher, gradient, delta, mix, current(), entropy);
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
      h -= probability * StrictMath.log(probability);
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
    if (entropy(p) >= FLOOR) {
      return 0;
    }
    double low = 0;
    double high = 1;
    for (int i = 0; i < 56; i++) {
      double mid = (low + high) / 2;
      if (entropy(mixed(p, mid)) < FLOOR) {
        low = mid;
      } else {
        high = mid;
      }
    }
    return high;
  }
}

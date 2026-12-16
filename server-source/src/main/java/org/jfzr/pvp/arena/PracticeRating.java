/*
 * 【模块职责】离线双人练习天梯的 Glicko-2 参数与单个评定期更新。初值为 1500、350、0.06。
 * 【上游入口与下游输出】对局裁判传入同一期开始时的对手分与胜负，返回新值而不改原对象。
 * 【线程模型与不变量】调用者先冻结双方旧分，完成双边计算后再共同写入；不采用先手更新后的数值。
 * 【安全修改指南（供人类与轻量 AI 阅读）】单位换算只在边界进行，必须保留官方三局示例和休赛对照。
 */
package org.jfzr.pvp.arena;

import java.util.List;

public record PracticeRating(double points, double deviation, double volatility) {
  public static final int START = 1500;
  private static final double SCALE = 173.7178;
  private static final double TAU = 0.5;
  private static final double EPSILON = 1e-12;
  private static final double PI2 = StrictMath.PI * StrictMath.PI;

  public PracticeRating {
    if (!Double.isFinite(points) || !positive(deviation) || !positive(volatility)) {
      throw new IllegalArgumentException("non-finite rating or non-positive uncertainty");
    }
  }

  public enum Result {
    WIN(1.), DRAW(.5), LOSS(0.);

    final double score;

    Result(double score) {
      this.score = score;
    }
  }

  public record Game(PracticeRating opponent, Result result) {
    public Game {
      if (opponent == null || result == null) {
        throw new IllegalArgumentException("missing score");
      }
    }
  }

  public static PracticeRating initial() {
    return new PracticeRating(START, 350., .06);
  }

  private static boolean positive(double input) {
    return Double.isFinite(input) && input > 0.;
  }

  private static double square(double value) {
    return value * value;
  }

  private static double attenuation(double phi) {
    return 1. / StrictMath.sqrt(1. + 3. * square(phi) / PI2);
  }

  private record Likelihood(double origin, double sum, double change) {
    double evaluate(double x) {
      double variance = StrictMath.exp(x);
      double denominator = sum + variance;
      double numerator = variance * (change - denominator);
      double slope = numerator / (2. * square(denominator)) - (x - origin) / square(TAU);
      if (!Double.isFinite(slope)) {
        throw new ArithmeticException("invalid log-variance derivative");
      }
      return slope;
    }

    double solve() {
      // f 的两侧符号决定括区间。受界二分避免割线法在近平坦区域的抵消。
      if (evaluate(origin) == 0.) {
        return origin;
      }
      double low = origin;
      double high = origin;
      if (change > sum) {
        high = StrictMath.max(origin, StrictMath.log(change - sum));
      }
      for (int i = 1; i <= 128 && evaluate(low) < 0.; i++) {
        low = origin - i * TAU;
      }
      if (evaluate(low) < 0. || evaluate(high) > 0.) {
        throw new ArithmeticException("no volatility bracket");
      }
      for (int i = 0; i < 96; ++i) {
        double mid = low + .5 * (high - low);
        if (high - low <= EPSILON) {
          return mid;
        }
        if (evaluate(mid) < 0.) {
          high = mid;
        } else {
          low = mid;
        }
      }
      throw new ArithmeticException("volatility did not converge");
    }
  }

  public PracticeRating period(List<Game> games) {
    double phi = deviation / SCALE;
    if (games.isEmpty()) {
      return new PracticeRating(points, SCALE * StrictMath.hypot(phi, volatility), volatility);
    }
    double information = 0.;
    double residual = 0.;
    for (Game game : games) {
      double g = attenuation(game.opponent.deviation / SCALE);
      double score = g * (points - game.opponent.points) / SCALE;
      double tail = StrictMath.exp(-StrictMath.abs(score));
      double p = score >= 0. ? 1. / (1. + tail) : tail / (1. + tail);
      information += square(g) * tail / square(1. + tail);
      residual += g * (game.result.score - p);
    }
    if (!positive(information)) {
      throw new ArithmeticException("unresolvable period");
    }
    double variance = 1. / information;
    double delta = variance * residual;
    Likelihood model = new Likelihood(2. * StrictMath.log(volatility), square(phi) + variance, square(delta));
    double nextVolatility = StrictMath.exp(.5 * model.solve());
    double prior = square(phi) + square(nextVolatility);
    double posterior = 1. / (1. / prior + information);
    double nextPoints = points + SCALE * posterior * residual;
    return new PracticeRating(nextPoints, SCALE * StrictMath.sqrt(posterior), nextVolatility);
  }
}

/*
 * 【模块职责】用 Glickman 三局输入、互换对手、休赛和连续爆冷检查评分。
 * 【上游入口与下游输出】只调用 PracticeRating；独立打印新评分供跨语言复核。
 * 【线程模型与不变量】实例都是值，不依赖存档、顺序写入或默认地区格式。
 * 【安全修改指南（供人类与轻量 AI 阅读）】原例 tau=0.5，不得改用即时对手分冒充同一期更新。
 */
package org.jfzr.pvp.arena;

import java.util.List;
import org.jfzr.pvp.arena.PracticeRating.Game;
import org.jfzr.pvp.arena.PracticeRating.Result;

public final class RatingCheck {
  private static void same(double value, double expected, double limit) {
    if (!(StrictMath.abs(expected - value) <= limit)) {
      throw new AssertionError("expected " + expected + " but got " + value);
    }
  }

  private static void official() {
    var start = new PracticeRating(1500., 200., .06);
    var one = new Game(new PracticeRating(1400., 30., .06), Result.WIN);
    var two = new Game(new PracticeRating(1550., 100., .06), Result.LOSS);
    var three = new Game(new PracticeRating(1700., 300., .06), Result.LOSS);
    var answer = start.period(List.of(one, two, three));
    System.out.println(answer);
    // 公开算例把中间量先舍入到四位。上游公式保留 70 位十进制，以 Illinois 法独立重算。
    same(answer.points(), 1464.05067053908925, 1e-10);
    same(answer.deviation(), 151.516524124304315, 1e-10);
    same(answer.volatility(), .0599959844006778356, 1e-13);
    same(1500. - .2069 * 173.7178, 1464.06, .005);
    same(.8722 * 173.7178, 151.52, .005);
    var reversed = start.period(List.of(three, two, one));
    same(answer.points(), reversed.points(), 1e-10);
    same(answer.volatility(), reversed.volatility(), 1e-11);
  }

  public static void main(String[] args) {
    official();
    var start = PracticeRating.initial();
    var idle = start.period(List.of());
    same(idle.points(), 1500., 0.);
    same(idle.deviation(), StrictMath.sqrt(350. * 350. + StrictMath.pow(173.7178 * .06, 2)), 1e-10);
    var victory = start.period(List.of(new Game(start, Result.WIN)));
    var defeat = start.period(List.of(new Game(start, Result.LOSS)));
    same(victory.points() + defeat.points(), 3000., 1e-10);
    same(victory.volatility(), defeat.volatility(), 1e-14);
    var a = new PracticeRating(1000., 40., .06);
    var b = new PracticeRating(2300., 60., .06);
    var upset = a.period(List.of(new Game(b, Result.WIN)));
    if (!(upset.volatility() > a.volatility() && upset.points() > a.points())) {
      throw new AssertionError("upset did not increase uncertainty");
    }
    System.out.println("rating, reversal, inactivity, symmetry and upset verified");
  }
}

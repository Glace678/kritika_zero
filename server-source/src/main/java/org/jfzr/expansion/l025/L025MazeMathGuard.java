/* 【模块职责】为平行迷宫提供 32 位防溢出饱和积分累加与空 Buff 池安全抽取守卫。
 * 【上游入口与下游输出】供 PartyDungeonSync 与平行迷宫抽选调用；接收 ParallelMazeRules 与随机源，返回饱和积分或安全 Draw 列表。
 * 【线程模型与不变量】无状态纯静态工具类，线程安全；拒绝负积分与非正上限，空 buffs 时绝不调用 random.nextInt(0)。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 server-source/build.py 并执行 org.jfzr.expansion.L025MazeMathGuardTest 验证。
 */

package org.jfzr.expansion.l025;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.random.RandomGenerator;
import org.jfzr.world.stage.ParallelMazeRules;

public final class L025MazeMathGuard {
  private L025MazeMathGuard() {}

  /**
   * 饱和累加平行迷宫积分，使用 64 位中间和彻底避免 32 位有符号整数回绕为负。
   *
   * @param currentPoints 当前已确认积分（必须 >= 0）
   * @param gainedPoints 本次新增积分（必须 >= 0）
   * @param maxPoints 规则允许的积分上限（必须 > 0）
   * @return 截断至 [0, maxPoints] 的安全积分值
   * @throws IllegalArgumentException 当 currentPoints < 0、gainedPoints < 0 或 maxPoints <= 0 时抛出
   */
  public static int saturatingAddPoints(int currentPoints, int gainedPoints, int maxPoints) {
    if (currentPoints < 0) {
      throw new IllegalArgumentException("currentPoints must be >= 0: " + currentPoints);
    }
    if (gainedPoints < 0) {
      throw new IllegalArgumentException("gainedPoints must be >= 0: " + gainedPoints);
    }
    if (maxPoints <= 0) {
      throw new IllegalArgumentException("maxPoints must be > 0: " + maxPoints);
    }
    long sum = (long) currentPoints + (long) gainedPoints;
    return (int) Math.min((long) maxPoints, sum);
  }

  /**
   * 安全抽取一组平行迷宫刷怪规划：当 buffs 池非空时直接委托 ParallelMazeRules.drawGroup 保持完全等价；
   * 当 buffs 池为空时跳过 buff 抽选并输出空 Buff 列表，避免 random.nextInt(0) 抛出异常。
   */
  public static List<ParallelMazeRules.Draw> safeDrawGroup(
      ParallelMazeRules rules, RandomGenerator random) {
    Objects.requireNonNull(rules, "rules");
    Objects.requireNonNull(random, "random");
    if (!rules.buffs().isEmpty()) {
      return rules.drawGroup(random);
    }
    return drawGroupWithoutBuffs(rules, random);
  }

  private static List<ParallelMazeRules.Draw> drawGroupWithoutBuffs(
      ParallelMazeRules rules, RandomGenerator random) {
    int remaining = rules.budget().choose(random);
    var draws = new ArrayList<ParallelMazeRules.Draw>();
    while (remaining > 0) {
      int available = remaining;
      var valid = rules.ranks().values().stream()
          .filter(rank -> rank.weight() > 0 && rank.cost() <= available)
          .toList();
      if (valid.isEmpty()) {
        break;
      }
      ParallelMazeRules.Rank selected = selectWeightedRank(valid, random);
      draws.add(new ParallelMazeRules.Draw(selected, List.of()));
      remaining -= selected.cost();
    }
    if (draws.isEmpty()) {
      throw new IllegalStateException("No maze rank fits the configured budget");
    }
    return List.copyOf(draws);
  }

  private static ParallelMazeRules.Rank selectWeightedRank(
      List<ParallelMazeRules.Rank> valid, RandomGenerator random) {
    int total = 0;
    for (ParallelMazeRules.Rank candidate : valid) {
      total = Math.addExact(total, candidate.weight());
    }
    int roll = random.nextInt(total);
    for (ParallelMazeRules.Rank candidate : valid) {
      roll -= candidate.weight();
      if (roll < 0) {
        return candidate;
      }
    }
    throw new IllegalStateException("Invalid maze rank draw");
  }
}

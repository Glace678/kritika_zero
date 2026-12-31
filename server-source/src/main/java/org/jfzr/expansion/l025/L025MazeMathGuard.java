/* 【模块职责】为平行迷宫提供 32 位防溢出饱和积分累加与符合构造不变量的抽样委托守卫。
 * 【上游入口与下游输出】供 PartyDungeonSync 与平行迷宫抽选调用；接收 ParallelMazeRules 与随机源，返回饱和积分或 Draw 列表。
 * 【线程模型与不变量】无状态纯静态工具类，线程安全；拒绝负积分与非正上限，空 buffs 合法性由 ParallelMazeRules.<init> 构造期保证。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 server-source/build.py 并执行 org.jfzr.expansion.L025MazeMathGuardTest 验证。
 */

package org.jfzr.expansion.l025;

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
   * 安全抽取一组平行迷宫刷怪规划：校验非空参数后直接委托 {@link ParallelMazeRules#drawGroup(RandomGenerator)}。
   *
   * <p>前置不变量：{@code ParallelMazeRules.<init>} 已在构造期拒绝“可抽 Buff 档位（{@code buffChance > 0 &&
   * buffCount.maximum() > 0}）配空 {@code buffs} 池”的非法配置；对于合法空池（{@code buffChance == 0} 或
   * {@code buffCount.maximum() == 0}），{@code drawGroup} 不会触发 {@code random.nextInt(0)}。
   */
  public static List<ParallelMazeRules.Draw> safeDrawGroup(
      ParallelMazeRules rules, RandomGenerator random) {
    Objects.requireNonNull(rules, "rules");
    Objects.requireNonNull(random, "random");
    return rules.drawGroup(random);
  }
}

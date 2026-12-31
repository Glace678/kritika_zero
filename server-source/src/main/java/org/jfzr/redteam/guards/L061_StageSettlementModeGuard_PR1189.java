// 【模块职责】提供发包顺序无关的榜单权威评分与 DPS 计算胶囊，将榜单分值与经济防双发增量解耦。
// 【上游入口与下游输出】供 StageG12LifecycleBridge 与 L061 回归测试调用；输入服务端 RunMetrics 评分、关卡配置基准奖励与通关耗时，输出合法榜单分值与 DPS。
// 【线程模型与不变量】纯无状态静态方法，线程安全；输出恒满足 0<=scorePoint<=MAX_SCORE_POINT 与 0<=dps<=MAX_DPS，且无除零或整数溢出。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整评分优先级、回退下界或 DPS 分母后必须运行 L061_StageClearLootFuzzTest_PR1189 与 StageClearRewardsRegression。

package org.jfzr.redteam.guards;

import org.jfzr.feature.StageRankingStore;

public final class L061_StageSettlementModeGuard_PR1189 {
  private static final long SECTOR_SCORE_UNIT = 1000L;
  private static final long MIN_DPS_DURATION_MS = 1000L;

  private L061_StageSettlementModeGuard_PR1189() {}

  /**
   * 计算与 0x3BBF / 0x1B1D 发包顺序无关的榜单评分。
   * 优先采用服务端 RunMetrics 权威战斗评分；若历史记录缺失该评分（<= 0），
   * 则平滑回退至关卡配置基准通关奖励之和与 clearedSectors * 1000L 中的较大值。
   */
  public static int computeAuthoritativeRankScore(
      int authoritativeCombatScore,
      int clearedSectors,
      long baseClearExp,
      long baseClearGold) {
    if (authoritativeCombatScore > 0) {
      return Math.min(StageRankingStore.MAX_SCORE_POINT, authoritativeCombatScore);
    }
    long safeExp = Math.max(0L, baseClearExp);
    long safeGold = Math.max(0L, baseClearGold);
    long baseRewardSum = saturatedAdd(safeExp, safeGold);
    long sectorFloor = Math.max(1L, (long) clearedSectors) * SECTOR_SCORE_UNIT;
    long fallbackScore = Math.max(sectorFloor, baseRewardSum);
    return (int) Math.min(StageRankingStore.MAX_SCORE_POINT, fallbackScore);
  }

  /**
   * 根据权威榜单评分与通关耗时（毫秒）计算顺序无关的 DPS，避免除零与溢出。
   */
  public static long computeDps(int scorePoint, long clearTimeMs) {
    if (scorePoint <= 0) {
      return 0L;
    }
    int safeScore = Math.min(StageRankingStore.MAX_SCORE_POINT, scorePoint);
    if (clearTimeMs <= 0L) {
      return safeScore;
    }
    long safeDurationMs = Math.max(MIN_DPS_DURATION_MS, clearTimeMs);
    long scaled = (long) safeScore * 1000L;
    long dps = Math.max(1L, scaled / safeDurationMs);
    return Math.min(StageRankingStore.MAX_DPS, dps);
  }

  private static long saturatedAdd(long left, long right) {
    if (right > 0L && left > Long.MAX_VALUE - right) {
      return Long.MAX_VALUE;
    }
    return left + right;
  }
}

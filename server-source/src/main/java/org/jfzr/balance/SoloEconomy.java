// 【模块职责】计算单机出售回收价、强化费用和连续失败下的概率。
// 【上游入口与下游输出】TownShopSync 和 EnhanceService 取业务数值，EnhancementChain 只消费相同规则作离线分析。
// 【线程模型与不变量】纯计算、不写账；强化概率为万分单位，成交与材料扣除由调用方提交。
// 【安全修改指南（供人类与轻量 AI 阅读）】改费率需同时检查实际强化和 EnhancementChain 的失败、保底分布。

package org.jfzr.balance;

/** Symmetric with the small, independently written local client overlay. */
public final class SoloEconomy {
  public static final int HIGH_TIER_MIN_LEVEL = 15;
  public static final int MAX_ENHANCE_LEVEL = 20;
  private static final int BISECTION_STEPS = 64;
  private static final double[] HIGH_TIER_TARGETS = {0.065, 0.055, 0.045, 0.035, 0.025};
  private static final int[] HIGH_TIER_LIMITS = {22, 26, 32, 41, 58};
  private static final HighTierPrdProfile[] HIGH_TIER_PROFILES = buildHighTierProfiles();

  public record HighTierPrdProfile(double target, int cap, double slope) {
    public double chance(int misses) {
      if (misses < 0) {
        throw new IllegalArgumentException("Negative miss count: " + misses);
      }
      return misses >= cap - 1 ? 1.0 : Math.min(1.0, (misses + 1.0) * slope);
    }

    public int chanceBps(int misses) {
      return (int) Math.round(10000.0 * chance(misses));
    }
  }

  private SoloEconomy() {}

  private static HighTierPrdProfile[] buildHighTierProfiles() {
    HighTierPrdProfile[] profiles = new HighTierPrdProfile[HIGH_TIER_TARGETS.length];
    for (int i = 0; i < profiles.length; i++) {
      double target = HIGH_TIER_TARGETS[i];
      int cap = HIGH_TIER_LIMITS[i];
      profiles[i] = new HighTierPrdProfile(target, cap, solveHighTierSlope(target, cap));
    }
    return profiles;
  }

  private static double expectedAttempts(double slope, int cap) {
    if (slope <= 0.0) {
      return cap;
    }
    double mean = 1.0;
    int start = Math.min(cap - 1, (int) (1.0 / slope));
    for (int n = start; n >= 1; n--) {
      double q = 1.0 - n * slope;
      if (q > 0.0) {
        mean = Math.fma(q, mean, 1.0);
      }
    }
    return mean;
  }

  private static double solveHighTierSlope(double target, int cap) {
    if (cap < 1 || !(target > 0.0 && target <= 1.0) || Math.fma(target, cap, -1.0) < 0.0) {
      throw new IllegalArgumentException("Infeasible PRD target: target=" + target + ", cap=" + cap);
    }
    if (target == 1.0) {
      return 1.0;
    }
    double targetMean = 1.0 / target;
    double lo = 0.0;
    double hi = 1.0;
    for (int step = 0; step < BISECTION_STEPS; step++) {
      double mid = lo + (hi - lo) * 0.5;
      if (expectedAttempts(mid, cap) > targetMean) {
        lo = mid;
      } else {
        hi = mid;
      }
    }
    return lo + (hi - lo) * 0.5;
  }

  public static HighTierPrdProfile highTierPrdProfile(int level) {
    if (level < HIGH_TIER_MIN_LEVEL || level >= MAX_ENHANCE_LEVEL) {
      throw new IllegalArgumentException("Unsupported high-tier PRD level: " + level);
    }
    return HIGH_TIER_PROFILES[level - HIGH_TIER_MIN_LEVEL];
  }

  static int grade(String grade) {
    return switch (grade == null ? "" : grade.toUpperCase(java.util.Locale.ROOT)) {
      case "MIDDLE" -> 2;
      case "HIGH" -> 3;
      case "RARE", "RARE1", "RARE2", "RARE3" -> 4;
      case "LEGENDARY" -> 5;
      case "MYTH" -> 6;
      case "HEAVEN" -> 7;
      default -> 1;
    };
  }

  public static int sell(int level, String grade, String category) {
    int k =
        switch (category == null ? "" : category.toUpperCase(java.util.Locale.ROOT)) {
          case "COMMON", "CONSUME", "MATERIAL" -> 1;
          case "EQUIPMENT", "WEAPON", "ARMOR", "ACCESSORY" -> 2;
          default -> 0;
        };
    return k * Math.clamp(level, 1, 150) * grade(grade);
  }

  public static int enhanceFee(int level, int enhance) {
    int e = Math.clamp(enhance, 0, 20);
    return 10 + 2 * Math.clamp(level, 1, 150) + 5 * e * e;
  }

  public static int enhanceChance(int level, int misses) {
    if (level >= HIGH_TIER_MIN_LEVEL) {
      int clampedLevel = Math.min(level, MAX_ENHANCE_LEVEL - 1);
      int clampedMisses = Math.max(0, misses);
      return highTierPrdProfile(clampedLevel).chanceBps(clampedMisses);
    }
    int clampedLevel = Math.max(0, level);
    int clampedMisses = Math.clamp(misses, 0, 10);
    return Math.clamp(10000 - 420 * clampedLevel + 1000 * clampedMisses, 1800, 10000);
  }
}

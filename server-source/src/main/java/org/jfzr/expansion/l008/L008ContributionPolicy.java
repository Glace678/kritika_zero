// 【模块职责】定义团本三维有效贡献门槛策略（输出占比与下限、有效治疗占比与下限、机制交互积分）。
// 【上游入口与下游输出】L008RaidContributionLedger 与 L008RaidSettlementCoordinator 读取策略并判定成员资格。
// 【线程模型与不变量】不可变值对象，构造时严格校验占比区间与正数下限，杜绝 0/1 伤害蹭奖。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整默认阈值后运行 L008ContributionAndPendingLootTest 验证 1 伤与纯辅助用例。
package org.jfzr.expansion.l008;

public record L008ContributionPolicy(
    double minDamageShare,
    long minDamageFloor,
    double minHealShare,
    long minHealFloor,
    long minMechanicScore) {

  public static final double DEFAULT_MIN_DAMAGE_SHARE = 0.03;
  public static final long DEFAULT_MIN_DAMAGE_FLOOR = 100L;
  public static final double DEFAULT_MIN_HEAL_SHARE = 0.05;
  public static final long DEFAULT_MIN_HEAL_FLOOR = 100L;
  public static final long DEFAULT_MIN_MECHANIC_SCORE = 1L;

  public static final L008ContributionPolicy DEFAULT =
      new L008ContributionPolicy(
          DEFAULT_MIN_DAMAGE_SHARE,
          DEFAULT_MIN_DAMAGE_FLOOR,
          DEFAULT_MIN_HEAL_SHARE,
          DEFAULT_MIN_HEAL_FLOOR,
          DEFAULT_MIN_MECHANIC_SCORE);

  public L008ContributionPolicy {
    if (!Double.isFinite(minDamageShare) || minDamageShare < 0.0 || minDamageShare > 1.0) {
      throw new IllegalArgumentException("minDamageShare must be in [0.0, 1.0]");
    }
    if (!Double.isFinite(minHealShare) || minHealShare < 0.0 || minHealShare > 1.0) {
      throw new IllegalArgumentException("minHealShare must be in [0.0, 1.0]");
    }
    if (minDamageFloor < 1L || minHealFloor < 1L || minMechanicScore < 1L) {
      throw new IllegalArgumentException("Contribution floors and mechanic threshold must be >= 1");
    }
  }

  public boolean qualifiesDamage(long damageDealt, double damageShare) {
    return damageDealt >= minDamageFloor && damageShare >= minDamageShare;
  }

  public boolean qualifiesHeal(long effectiveHeal, double healShare) {
    return effectiveHeal >= minHealFloor && healShare >= minHealShare;
  }

  public boolean qualifiesMechanic(long mechanicScore) {
    return mechanicScore >= minMechanicScore;
  }

  public String evaluateReason(
      long damageDealt, double damageShare, long effectiveHeal, double healShare, long mechanicScore) {
    if (qualifiesDamage(damageDealt, damageShare)) {
      return "DAMAGE_QUALIFIED";
    }
    if (qualifiesHeal(effectiveHeal, healShare)) {
      return "HEAL_QUALIFIED";
    }
    if (qualifiesMechanic(mechanicScore)) {
      return "MECHANIC_QUALIFIED";
    }
    return "INSUFFICIENT_CONTRIBUTION";
  }

  public boolean isQualified(
      long damageDealt, double damageShare, long effectiveHeal, double healShare, long mechanicScore) {
    return qualifiesDamage(damageDealt, damageShare)
        || qualifiesHeal(effectiveHeal, healShare)
        || qualifiesMechanic(mechanicScore);
  }
}

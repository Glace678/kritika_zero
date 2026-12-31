// 【模块职责】定义团本三维有效贡献的阈值策略与资格判定规则。
// 【上游入口与下游输出】供 L008RaidContributionLedger_PR1007 与 L008RaidSettlementCoordinator_PR1007 复用，无持久化副作用。
// 【线程模型与不变量】不可变值对象，线程安全；所有比例阈值限制在 [0,1]，保底值与机制分不小于 1。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整默认阈值后运行 L008ContributionAndPendingLootTest_PR1007 核验防蹭奖与辅助免误杀。
package org.jfzr.expansion.l008;

/**
 * 团本三维有效贡献策略：满足「伤害达标 OR 有效治疗达标 OR 机制交互达标」任一条件即可通过判定。
 */
public record L008ContributionPolicy_PR1007(
    double minDamageShare,
    long minDamageFloor,
    double minHealShare,
    long minHealFloor,
    int minMechanicScore) {

  public static final double DEFAULT_MIN_DAMAGE_SHARE = 0.03d;
  public static final long DEFAULT_MIN_DAMAGE_FLOOR = 100L;
  public static final double DEFAULT_MIN_HEAL_SHARE = 0.05d;
  public static final long DEFAULT_MIN_HEAL_FLOOR = 100L;
  public static final int DEFAULT_MIN_MECHANIC_SCORE = 1;

  public static final L008ContributionPolicy_PR1007 DEFAULT =
      new L008ContributionPolicy_PR1007(
          DEFAULT_MIN_DAMAGE_SHARE,
          DEFAULT_MIN_DAMAGE_FLOOR,
          DEFAULT_MIN_HEAL_SHARE,
          DEFAULT_MIN_HEAL_FLOOR,
          DEFAULT_MIN_MECHANIC_SCORE);

  public L008ContributionPolicy_PR1007 {
    if (Double.isNaN(minDamageShare) || minDamageShare < 0.0d || minDamageShare > 1.0d) {
      throw new IllegalArgumentException("minDamageShare out of range [0,1]: " + minDamageShare);
    }
    if (Double.isNaN(minHealShare) || minHealShare < 0.0d || minHealShare > 1.0d) {
      throw new IllegalArgumentException("minHealShare out of range [0,1]: " + minHealShare);
    }
    if (minDamageFloor < 1L) {
      throw new IllegalArgumentException("minDamageFloor must be >= 1: " + minDamageFloor);
    }
    if (minHealFloor < 1L) {
      throw new IllegalArgumentException("minHealFloor must be >= 1: " + minHealFloor);
    }
    if (minMechanicScore < 1) {
      throw new IllegalArgumentException("minMechanicScore must be >= 1: " + minMechanicScore);
    }
  }

  public enum QualificationReason {
    DAMAGE,
    HEAL,
    MECHANIC,
    INSUFFICIENT
  }

  public boolean isEligible(
      long damageDealt,
      long totalDamage,
      long effectiveHeal,
      long totalHeal,
      int mechanicScore) {
    return evaluate(damageDealt, totalDamage, effectiveHeal, totalHeal, mechanicScore)
        != QualificationReason.INSUFFICIENT;
  }

  public QualificationReason evaluate(
      long damageDealt,
      long totalDamage,
      long effectiveHeal,
      long totalHeal,
      int mechanicScore) {
    if (qualifiesByDamage(damageDealt, totalDamage)) {
      return QualificationReason.DAMAGE;
    }
    if (qualifiesByHeal(effectiveHeal, totalHeal)) {
      return QualificationReason.HEAL;
    }
    if (mechanicScore >= minMechanicScore) {
      return QualificationReason.MECHANIC;
    }
    return QualificationReason.INSUFFICIENT;
  }

  private boolean qualifiesByDamage(long damageDealt, long totalDamage) {
    if (totalDamage <= 0L || damageDealt < minDamageFloor) {
      return false;
    }
    double share = (double) damageDealt / (double) totalDamage;
    return share >= minDamageShare;
  }

  private boolean qualifiesByHeal(long effectiveHeal, long totalHeal) {
    if (totalHeal <= 0L || effectiveHeal < minHealFloor) {
      return false;
    }
    double share = (double) effectiveHeal / (double) totalHeal;
    return share >= minHealShare;
  }
}

/* 【模块职责】L030 专项回归测试：校验 BuildcraftSynergyService 的 ArchetypeRule 加成合法性与属性累加有限性/上限钳制。
 * 【上游入口与下游输出】独立 main() 入口，纯内存测试 BuildcraftSynergyService，退出码 0 代表全部断言通过。
 * 【线程模型与不变量】无状态单进程断言，绝不访问数据库或磁盘资源。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整属性上限常量或 ArchetypeRule 校验规则时同步更新正反例断言。
 */

package org.jfzr.zenith;

import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.feature.zenith.BuildcraftSynergyService;
import org.jfzr.feature.zenith.BuildcraftSynergyService.ArchetypeActivation;
import org.jfzr.feature.zenith.BuildcraftSynergyService.ArchetypeRule;
import org.jfzr.feature.zenith.BuildcraftSynergyService.BuildSnapshot;
import org.jfzr.feature.zenith.BuildcraftSynergyService.Dimension;
import org.jfzr.feature.zenith.BuildcraftSynergyService.StatDelta;

public final class L030StatBoundsTest {
  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static void checkThrows(Class<? extends Throwable> expected, Runnable action, String msg) {
    try {
      action.run();
    } catch (Throwable t) {
      if (expected.isInstance(t)) {
        return;
      }
      throw new AssertionError(
          "FAIL (" + msg + "): expected " + expected.getSimpleName() + ", got " + t, t);
    }
    throw new AssertionError(
        "FAIL (" + msg + "): expected " + expected.getSimpleName() + " but succeeded");
  }

  public static void main(String[] args) {
    verifyMultiDimensionOverflowClamped();
    verifyActivatedBonusesOverflowClamped();
    verifyArchetypeRuleActivationBonusValidation();
    verifySanitizeSingleInvalidDimensionContract();
    System.out.println("L030_STAT_BOUNDS_TEST_PASSED");
  }

  private static void verifyMultiDimensionOverflowClamped() {
    BuildcraftSynergyService svc = new BuildcraftSynergyService();
    double huge = Double.MAX_VALUE / 1.5;
    StatDelta hugeDelta = new StatDelta(huge, huge, huge, huge);

    BuildSnapshot snap = svc.evaluateWithArchetypes(
        Map.of(Dimension.EQUIPMENT, hugeDelta, Dimension.ENHANCE, hugeDelta),
        null,
        List.of());

    check(Double.isFinite(snap.totalAttackPower())
        && snap.totalAttackPower() >= 0.0
        && snap.totalAttackPower() <= BuildcraftSynergyService.MAX_TOTAL_ATTACK_POWER,
        "totalAttackPower must be finite and within cap, got " + snap.totalAttackPower());
    check(Double.isFinite(snap.totalCritRate())
        && snap.totalCritRate() >= 0.0
        && snap.totalCritRate() <= BuildcraftSynergyService.MAX_CRIT_RATE,
        "totalCritRate must be finite and within cap, got " + snap.totalCritRate());
    check(Double.isFinite(snap.totalCritDamage())
        && snap.totalCritDamage() >= 0.0
        && snap.totalCritDamage() <= BuildcraftSynergyService.MAX_TOTAL_CRIT_DAMAGE,
        "totalCritDamage must be finite and within cap, got " + snap.totalCritDamage());
    check(Double.isFinite(snap.totalHp())
        && snap.totalHp() >= 0.0
        && snap.totalHp() <= BuildcraftSynergyService.MAX_TOTAL_HP,
        "totalHp must be finite and within cap, got " + snap.totalHp());
    check(snap.totalAttackPower() == BuildcraftSynergyService.MAX_TOTAL_ATTACK_POWER
        && snap.totalCritRate() == BuildcraftSynergyService.MAX_CRIT_RATE
        && snap.totalCritDamage() == BuildcraftSynergyService.MAX_TOTAL_CRIT_DAMAGE
        && snap.totalHp() == BuildcraftSynergyService.MAX_TOTAL_HP
        && snap.activeCombatDimensions() == 2,
        "Overflowing dimensions must clamp to exact safety caps with 2 active dims, got " + snap);
  }

  private static void verifyActivatedBonusesOverflowClamped() {
    BuildcraftSynergyService svc = new BuildcraftSynergyService();
    double huge = Double.MAX_VALUE / 1.5;
    StatDelta hugeDelta = new StatDelta(huge, huge, huge, huge);

    ArchetypeActivation actA = new ArchetypeActivation(
        "ARCH_A", "Arch A", true, 1, 1, 0, 0, hugeDelta);
    ArchetypeActivation actADup = new ArchetypeActivation(
        "arch_a", "Arch A Dup", true, 1, 1, 0, 0, hugeDelta);
    ArchetypeActivation actBInactive = new ArchetypeActivation(
        "ARCH_B", "Arch B Inactive", false, 0, 1, 0, 0, hugeDelta);

    BuildSnapshot snap = svc.evaluateWithArchetypes(
        Map.of(Dimension.GEM, hugeDelta),
        null,
        List.of(actA, actADup, actBInactive));

    check(Double.isFinite(snap.totalAttackPower())
        && snap.totalAttackPower() == BuildcraftSynergyService.MAX_TOTAL_ATTACK_POWER,
        "Combined dimension + archetype attackPower must clamp to cap");
    check(Double.isFinite(snap.totalCritRate())
        && snap.totalCritRate() == BuildcraftSynergyService.MAX_CRIT_RATE,
        "Combined dimension + archetype critRate must clamp to cap");
    check(Double.isFinite(snap.totalCritDamage())
        && snap.totalCritDamage() == BuildcraftSynergyService.MAX_TOTAL_CRIT_DAMAGE,
        "Combined dimension + archetype critDamage must clamp to cap");
    check(Double.isFinite(snap.totalHp())
        && snap.totalHp() == BuildcraftSynergyService.MAX_TOTAL_HP,
        "Combined dimension + archetype hp must clamp to cap");

    ArchetypeActivation actBActive = new ArchetypeActivation(
        "ARCH_B", "Arch B", true, 1, 1, 0, 0, hugeDelta);
    checkThrows(IllegalArgumentException.class,
        () -> svc.evaluateWithArchetypes(
            Map.of(Dimension.GEM, hugeDelta),
            null,
            List.of(actA, actBActive)),
        "Two distinct active archetypes must throw IllegalArgumentException");
  }

  private static void verifyArchetypeRuleActivationBonusValidation() {
    Set<String> items = Set.of("Equip_Sword");
    Set<String> skills = Set.of("Slash");

    checkThrows(IllegalArgumentException.class,
        () -> new ArchetypeRule("R_NULL", "Null", items, 1, skills, 1, null),
        "null activationBonus must throw IllegalArgumentException");
    checkThrows(IllegalArgumentException.class,
        () -> new ArchetypeRule("R_NAN_ATK", "NaN Atk", items, 1, skills, 1,
            new StatDelta(Double.NaN, 0.0, 0.0, 0.0)),
        "NaN attackPower must throw IllegalArgumentException");
    checkThrows(IllegalArgumentException.class,
        () -> new ArchetypeRule("R_NAN_CRIT", "NaN Crit", items, 1, skills, 1,
            new StatDelta(0.0, Double.NaN, 0.0, 0.0)),
        "NaN critRate must throw IllegalArgumentException");
    checkThrows(IllegalArgumentException.class,
        () -> new ArchetypeRule("R_INF_CD", "Inf CD", items, 1, skills, 1,
            new StatDelta(0.0, 0.0, Double.POSITIVE_INFINITY, 0.0)),
        "POSITIVE_INFINITY critDamage must throw IllegalArgumentException");
    checkThrows(IllegalArgumentException.class,
        () -> new ArchetypeRule("R_NINF_HP", "NegInf HP", items, 1, skills, 1,
            new StatDelta(0.0, 0.0, 0.0, Double.NEGATIVE_INFINITY)),
        "NEGATIVE_INFINITY hp must throw IllegalArgumentException");
    checkThrows(IllegalArgumentException.class,
        () -> new ArchetypeRule("R_NEG_ATK", "Neg Atk", items, 1, skills, 1,
            new StatDelta(-1.0, 0.0, 0.0, 0.0)),
        "Negative attackPower must throw IllegalArgumentException");
    checkThrows(IllegalArgumentException.class,
        () -> new ArchetypeRule("R_NEG_CRIT", "Neg Crit", items, 1, skills, 1,
            new StatDelta(0.0, -0.01, 0.0, 0.0)),
        "Negative critRate must throw IllegalArgumentException");
    checkThrows(IllegalArgumentException.class,
        () -> new ArchetypeRule("R_NEG_CD", "Neg CD", items, 1, skills, 1,
            new StatDelta(0.0, 0.0, -0.1, 0.0)),
        "Negative critDamage must throw IllegalArgumentException");
    checkThrows(IllegalArgumentException.class,
        () -> new ArchetypeRule("R_NEG_HP", "Neg HP", items, 1, skills, 1,
            new StatDelta(0.0, 0.0, 0.0, -10.0)),
        "Negative hp must throw IllegalArgumentException");
    checkThrows(IllegalArgumentException.class,
        () -> new ArchetypeRule("R_OVER_ATK", "Over Atk", items, 1, skills, 1,
            new StatDelta(BuildcraftSynergyService.MAX_TOTAL_ATTACK_POWER + 1.0, 0.0, 0.0, 0.0)),
        "attackPower exceeding cap must throw IllegalArgumentException");
    checkThrows(IllegalArgumentException.class,
        () -> new ArchetypeRule("R_OVER_CRIT", "Over Crit", items, 1, skills, 1,
            new StatDelta(0.0, BuildcraftSynergyService.MAX_CRIT_RATE + 0.01, 0.0, 0.0)),
        "critRate exceeding cap must throw IllegalArgumentException");
    checkThrows(IllegalArgumentException.class,
        () -> new ArchetypeRule("R_OVER_CD", "Over CD", items, 1, skills, 1,
            new StatDelta(0.0, 0.0, BuildcraftSynergyService.MAX_TOTAL_CRIT_DAMAGE + 0.1, 0.0)),
        "critDamage exceeding cap must throw IllegalArgumentException");
    checkThrows(IllegalArgumentException.class,
        () -> new ArchetypeRule("R_OVER_HP", "Over HP", items, 1, skills, 1,
            new StatDelta(0.0, 0.0, 0.0, BuildcraftSynergyService.MAX_TOTAL_HP + 1.0)),
        "hp exceeding cap must throw IllegalArgumentException");

    ArchetypeRule zeroRule = new ArchetypeRule("R_ZERO", "Zero", items, 1, skills, 1, StatDelta.ZERO);
    ArchetypeRule maxRule = new ArchetypeRule(
        "R_MAX", "Max", items, 1, skills, 1,
        new StatDelta(
            BuildcraftSynergyService.MAX_TOTAL_ATTACK_POWER,
            BuildcraftSynergyService.MAX_CRIT_RATE,
            BuildcraftSynergyService.MAX_TOTAL_CRIT_DAMAGE,
            BuildcraftSynergyService.MAX_TOTAL_HP));
    check(zeroRule.activationBonus().equals(StatDelta.ZERO), "Zero bonus rule must be allowed");
    check(maxRule.activationBonus().hp() == BuildcraftSynergyService.MAX_TOTAL_HP,
        "Exact cap bonus rule must be allowed");
  }

  private static void verifySanitizeSingleInvalidDimensionContract() {
    BuildcraftSynergyService svc = new BuildcraftSynergyService();
    BuildSnapshot snap = svc.evaluateWithArchetypes(
        Map.of(
            Dimension.ENHANCE,
            new StatDelta(-100.0, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)),
        null,
        List.of());
    check(snap.activeCombatDimensions() == 0
        && snap.totalAttackPower() == 0.0
        && snap.totalCritRate() == 0.0
        && snap.totalCritDamage() == 1.5
        && snap.totalHp() == 0.0,
        "Invalid single dimension must sanitize to 0 and not increment activeCombatDimensions: " + snap);
  }
}

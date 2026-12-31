/* 【模块职责】L030 流派激活不变量、大小写无关去重、互斥上限与规则直算回归测试。
 * 【上游入口与下游输出】独立 main() 入口，验证 BuildcraftSynergyService 防伪造激活、防叠层与流派切换原子清零。
 * 【线程模型与不变量】无状态纯单元测试，不触碰数据库或线上配置；退出码 0 代表全部断言通过。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整 ArchetypeActivation 不变量或互斥上限时同步扩展本测试正反例。
 */

package org.jfzr.zenith;

import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.feature.zenith.BuildcraftSynergyService;
import org.jfzr.feature.zenith.BuildcraftSynergyService.AppearanceSpec;
import org.jfzr.feature.zenith.BuildcraftSynergyService.ArchetypeActivation;
import org.jfzr.feature.zenith.BuildcraftSynergyService.ArchetypeRule;
import org.jfzr.feature.zenith.BuildcraftSynergyService.Dimension;
import org.jfzr.feature.zenith.BuildcraftSynergyService.OklabDye;
import org.jfzr.feature.zenith.BuildcraftSynergyService.StatDelta;

public final class L030ActivationIntegrityTest_PR954 {
  public static void main(String[] args) {
    testActivationInvariants();
    testCaseInsensitiveDeduplication();
    testEvaluateWithRulesAtomicSwitch();
    testConflictingActiveArchetypesRejected();
    System.out.println("[PASS] L030ActivationIntegrityTest_PR954 all checks passed");
  }

  private static void testActivationInvariants() {
    var validBonus = new StatDelta(1200.0, 0.08, 0.25, 3000.0);

    // Forged activation: activated=true with matchedItems=0 < requiredItems=5
    checkThrows(
        IllegalArgumentException.class,
        () -> new ArchetypeActivation("BLADE_STORM", "Blade Storm", true, 0, 5, 0, 0, validBonus),
        "Forged activation (matchedItems=0, requiredItems=5) must throw IllegalArgumentException");

    // Forged activation: matchedSkills < requiredSkills
    checkThrows(
        IllegalArgumentException.class,
        () -> new ArchetypeActivation("BLADE_STORM", "Blade Storm", true, 2, 2, 1, 2, validBonus),
        "Forged activation (matchedSkills < requiredSkills) must throw IllegalArgumentException");

    // Forged activation: activated=true with zero required conditions
    checkThrows(
        IllegalArgumentException.class,
        () -> new ArchetypeActivation("EMPTY_COND", "Empty", true, 0, 0, 0, 0, validBonus),
        "Activated archetype with no required items or skills must throw IllegalArgumentException");

    // Blank / null archetypeId
    checkThrows(
        IllegalArgumentException.class,
        () -> new ArchetypeActivation("   ", "Blank", false, 0, 1, 0, 0, StatDelta.ZERO),
        "Blank archetypeId must throw IllegalArgumentException");
    checkThrows(
        IllegalArgumentException.class,
        () -> new ArchetypeActivation(null, "Null", false, 0, 1, 0, 0, StatDelta.ZERO),
        "Null archetypeId must throw IllegalArgumentException");

    // Negative counts
    checkThrows(
        IllegalArgumentException.class,
        () -> new ArchetypeActivation("NEG", "Neg", false, -1, 1, 0, 0, StatDelta.ZERO),
        "Negative matchedItems must throw IllegalArgumentException");
    checkThrows(
        IllegalArgumentException.class,
        () -> new ArchetypeActivation("NEG", "Neg", false, 0, -1, 0, 0, StatDelta.ZERO),
        "Negative requiredItems must throw IllegalArgumentException");
    checkThrows(
        IllegalArgumentException.class,
        () -> new ArchetypeActivation("NEG", "Neg", false, 0, 0, -1, 0, StatDelta.ZERO),
        "Negative matchedSkills must throw IllegalArgumentException");
    checkThrows(
        IllegalArgumentException.class,
        () -> new ArchetypeActivation("NEG", "Neg", false, 0, 0, 0, -1, StatDelta.ZERO),
        "Negative requiredSkills must throw IllegalArgumentException");

    // Non-finite or negative appliedBonus injection
    checkThrows(
        IllegalArgumentException.class,
        () -> new ArchetypeActivation(
            "NAN_ATK", "NaN", true, 1, 1, 0, 0, new StatDelta(Double.NaN, 0.0, 0.0, 0.0)),
        "NaN appliedBonus must throw IllegalArgumentException");
    checkThrows(
        IllegalArgumentException.class,
        () -> new ArchetypeActivation(
            "INF_CRIT", "Inf", true, 1, 1, 0, 0,
            new StatDelta(100.0, Double.POSITIVE_INFINITY, 0.0, 0.0)),
        "Infinity appliedBonus must throw IllegalArgumentException");
    checkThrows(
        IllegalArgumentException.class,
        () -> new ArchetypeActivation(
            "NEG_HP", "NegHp", true, 1, 1, 0, 0, new StatDelta(100.0, 0.0, 0.0, -1.0)),
        "Negative appliedBonus must throw IllegalArgumentException");
    checkThrows(
        IllegalArgumentException.class,
        () -> new ArchetypeActivation(
            "INACTIVE_NAN", "InactiveNaN", false, 0, 1, 0, 0,
            new StatDelta(0.0, 0.0, Double.NEGATIVE_INFINITY, 0.0)),
        "Non-finite appliedBonus on inactive entry must throw IllegalArgumentException");

    // Inactive activation coerces valid bonus to StatDelta.ZERO and strips archetypeId
    var inactive = new ArchetypeActivation(" BLADE_STORM ", "Blade Storm", false, 0, 2, 0, 0, validBonus);
    check("BLADE_STORM".equals(inactive.archetypeId()), "archetypeId must be stripped");
    check(StatDelta.ZERO.equals(inactive.appliedBonus()),
        "Inactive ArchetypeActivation must coerce appliedBonus to StatDelta.ZERO");

    // Active activation with null bonus defaults to StatDelta.ZERO
    var nullBonusActive = new ArchetypeActivation("BLADE_STORM", "Blade Storm", true, 1, 1, 0, 0, null);
    check(StatDelta.ZERO.equals(nullBonusActive.appliedBonus()),
        "Null appliedBonus must normalize to StatDelta.ZERO");

    System.out.println("[PASS] ArchetypeActivation compact constructor invariants");
  }

  private static void testCaseInsensitiveDeduplication() {
    var synergy = new BuildcraftSynergyService();
    var bonus = new StatDelta(1500.0, 0.10, 0.20, 2000.0);

    var upper = new ArchetypeActivation("BLADE_STORM", "Blade Storm", true, 2, 2, 1, 1, bonus);
    var lower = new ArchetypeActivation("blade_storm", "Blade Storm", true, 2, 2, 1, 1, bonus);
    var mixed = new ArchetypeActivation(" Blade_Storm ", "Blade Storm", true, 2, 2, 1, 1, bonus);

    var snap = synergy.evaluateWithArchetypes(Map.of(), null, List.of(upper, lower, mixed));
    check(snap.totalAttackPower() == 1500.0,
        "BLADE_STORM and blade_storm must be deduplicated and applied only once, got "
            + snap.totalAttackPower());
    check(Math.abs(snap.totalCritRate() - 0.10) < 1e-9, "Crit rate must be applied only once");
    check(Math.abs(snap.totalCritDamage() - 1.70) < 1e-9, "Crit damage must be applied only once");
    check(snap.totalHp() == 2000.0, "HP must be applied only once");

    System.out.println("[PASS] Case-insensitive archetype deduplication");
  }

  private static void testEvaluateWithRulesAtomicSwitch() {
    var synergy = new BuildcraftSynergyService();
    var bladeRule = new ArchetypeRule(
        "BLADE_STORM",
        "Blade Storm",
        Set.of("Equip_Sword_Myth", "Equip_Ring_Tempest"),
        2,
        Set.of("Whirlwind"),
        1,
        new StatDelta(1200.0, 0.08, 0.25, 3000.0));
    var frostRule = new ArchetypeRule(
        "FROST_NOVA",
        "Frost Nova",
        Set.of("Equip_Staff_Glacier", "Equip_Amulet_Rime"),
        2,
        Set.of("IceLance"),
        1,
        new StatDelta(800.0, 0.15, 0.40, 1500.0));
    var rules = List.of(bladeRule, frostRule);

    var baseInputs = Map.of(
        Dimension.EQUIPMENT, new StatDelta(4000.0, 0.20, 0.30, 10000.0),
        Dimension.TRANSMOG_OKLAB_DYE, new StatDelta(99999.0, 0.9, 5.0, 99999.0));
    var appearance = new AppearanceSpec(
        "skin_a", new OklabDye(0.6, 0.1, -0.1), new OklabDye(0.8, -0.1, 0.1));

    // Equip BLADE_STORM
    var snapBlade = synergy.evaluateWithRules(
        baseInputs,
        appearance,
        Set.of("Equip_Sword_Myth", "Equip_Ring_Tempest"),
        Set.of("Whirlwind"),
        rules);
    check(snapBlade.totalAttackPower() == 5200.0 && snapBlade.totalHp() == 13000.0,
        "BLADE_STORM bonus must be active before switch");
    check(snapBlade.appearanceDecoupled() && snapBlade.dyeGamutValid(),
        "Appearance must remain decoupled in evaluateWithRules");

    // Switch to FROST_NOVA: BLADE_STORM bonus must be atomically cleared with no residue
    var snapFrost = synergy.evaluateWithRules(
        baseInputs,
        appearance,
        Set.of("Equip_Staff_Glacier", "Equip_Amulet_Rime"),
        Set.of("IceLance"),
        rules);
    check(snapFrost.totalAttackPower() == 4800.0 && snapFrost.totalHp() == 11500.0,
        "Switching to FROST_NOVA must atomically clear BLADE_STORM bonus, got atk="
            + snapFrost.totalAttackPower() + ", hp=" + snapFrost.totalHp());
    check(Math.abs(snapFrost.totalCritRate() - 0.35) < 1e-9,
        "Crit rate after switch must reflect only base + FROST_NOVA");

    // Unequip all archetype pieces: both bonuses must be zero
    var snapNone = synergy.evaluateWithRules(baseInputs, appearance, Set.of(), Set.of(), rules);
    check(snapNone.totalAttackPower() == 4000.0 && snapNone.totalHp() == 10000.0,
        "Unequipping all archetype items must leave only base stats");

    System.out.println("[PASS] evaluateWithRules atomic archetype switching");
  }

  private static void testConflictingActiveArchetypesRejected() {
    var synergy = new BuildcraftSynergyService();
    var bonusA = new StatDelta(1200.0, 0.08, 0.25, 3000.0);
    var bonusB = new StatDelta(800.0, 0.15, 0.40, 1500.0);

    var actA = new ArchetypeActivation("BLADE_STORM", "Blade Storm", true, 2, 2, 1, 1, bonusA);
    var actB = new ArchetypeActivation("FROST_NOVA", "Frost Nova", true, 2, 2, 1, 1, bonusB);
    var actBInactive = new ArchetypeActivation("FROST_NOVA", "Frost Nova", false, 0, 2, 0, 1, bonusB);

    // One active + one inactive is allowed
    var singleSnap = synergy.evaluateWithArchetypes(Map.of(), null, List.of(actA, actBInactive));
    check(singleSnap.totalAttackPower() == 1200.0,
        "Single active archetype alongside inactive archetype must succeed");

    // Two distinct active archetypes must be rejected
    checkThrows(
        IllegalArgumentException.class,
        () -> synergy.evaluateWithArchetypes(Map.of(), null, List.of(actA, actB)),
        "Multiple conflicting active archetypes in evaluateWithArchetypes must be rejected");

    // Simultaneously satisfying two distinct rules in evaluateWithRules must also be rejected
    var ruleA = new ArchetypeRule("BLADE_STORM", "Blade Storm", Set.of("Item_A"), 1, Set.of(), 0, bonusA);
    var ruleB = new ArchetypeRule("FROST_NOVA", "Frost Nova", Set.of("Item_B"), 1, Set.of(), 0, bonusB);
    checkThrows(
        IllegalArgumentException.class,
        () -> synergy.evaluateWithRules(
            Map.of(), null, Set.of("Item_A", "Item_B"), Set.of(), List.of(ruleA, ruleB)),
        "Multiple conflicting active archetypes in evaluateWithRules must be rejected");

    System.out.println("[PASS] Conflicting multi-archetype mutual exclusion");
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
  }

  private static void checkThrows(Class<? extends Throwable> expected, Runnable action, String message) {
    try {
      action.run();
    } catch (Throwable t) {
      if (expected.isInstance(t)) {
        return;
      }
      throw new AssertionError(
          message + " (expected " + expected.getSimpleName() + ", got " + t + ")", t);
    }
    throw new AssertionError(message + " (no exception thrown)");
  }
}

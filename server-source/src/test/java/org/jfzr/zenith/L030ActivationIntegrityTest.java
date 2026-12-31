package org.jfzr.zenith;

import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.feature.zenith.BuildcraftSynergyService;
import org.jfzr.feature.zenith.BuildcraftSynergyService.AppearanceSpec;
import org.jfzr.feature.zenith.BuildcraftSynergyService.ArchetypeActivation;
import org.jfzr.feature.zenith.BuildcraftSynergyService.ArchetypeRule;
import org.jfzr.feature.zenith.BuildcraftSynergyService.BuildSnapshot;
import org.jfzr.feature.zenith.BuildcraftSynergyService.Dimension;
import org.jfzr.feature.zenith.BuildcraftSynergyService.OklabDye;
import org.jfzr.feature.zenith.BuildcraftSynergyService.StatDelta;

public final class L030ActivationIntegrityTest {
  public static void main(String[] args) {
    var synergy = new BuildcraftSynergyService();
    verifyActivationInvariants();
    verifyCaseInsensitiveDedup(synergy);
    verifyConflictingActiveArchetypesRejected(synergy);
    verifyRuleSwitchAtomicallyClearsPreviousBonus(synergy);
    System.out.println("L030_ACTIVATION_INTEGRITY_TEST_PASSED");
  }

  private static void verifyActivationInvariants() {
    var bonus = new StatDelta(1200.0, 0.08, 0.25, 3000.0);

    // Forged activation: activated=true with matchedItems=0 < requiredItems=5
    checkThrows(
        IllegalArgumentException.class,
        () -> new ArchetypeActivation("BLADE_STORM", "Blade Storm", true, 0, 5, 0, 0, bonus),
        "activated=true with matchedItems=0 < requiredItems=5 must throw");

    // Forged activation: activated=true with requiredItems=0 && requiredSkills=0
    checkThrows(
        IllegalArgumentException.class,
        () -> new ArchetypeActivation("EMPTY_COND", "Empty Cond", true, 0, 0, 0, 0, bonus),
        "activated=true with zero requiredItems and zero requiredSkills must throw");

    // Forged activation: activated=true with matchedSkills < requiredSkills
    checkThrows(
        IllegalArgumentException.class,
        () -> new ArchetypeActivation("SKILL_SHORT", "Skill Short", true, 2, 2, 1, 2, bonus),
        "activated=true with matchedSkills < requiredSkills must throw");

    // Blank / null archetypeId
    checkThrows(
        IllegalArgumentException.class,
        () -> new ArchetypeActivation(null, "Null Id", false, 0, 1, 0, 0, StatDelta.ZERO),
        "null archetypeId must throw");
    checkThrows(
        IllegalArgumentException.class,
        () -> new ArchetypeActivation("   ", "Blank Id", false, 0, 1, 0, 0, StatDelta.ZERO),
        "blank archetypeId must throw");

    // Negative counts
    checkThrows(
        IllegalArgumentException.class,
        () -> new ArchetypeActivation("NEG_MI", "Neg", false, -1, 1, 0, 0, StatDelta.ZERO),
        "negative matchedItems must throw");
    checkThrows(
        IllegalArgumentException.class,
        () -> new ArchetypeActivation("NEG_RI", "Neg", false, 0, -1, 0, 0, StatDelta.ZERO),
        "negative requiredItems must throw");
    checkThrows(
        IllegalArgumentException.class,
        () -> new ArchetypeActivation("NEG_MS", "Neg", false, 0, 1, -1, 0, StatDelta.ZERO),
        "negative matchedSkills must throw");
    checkThrows(
        IllegalArgumentException.class,
        () -> new ArchetypeActivation("NEG_RS", "Neg", false, 0, 1, 0, -1, StatDelta.ZERO),
        "negative requiredSkills must throw");

    // Non-finite or negative appliedBonus components
    checkThrows(
        IllegalArgumentException.class,
        () -> new ArchetypeActivation(
            "NAN_BONUS", "NaN", true, 1, 1, 0, 0, new StatDelta(Double.NaN, 0, 0, 0)),
        "NaN appliedBonus must throw");
    checkThrows(
        IllegalArgumentException.class,
        () -> new ArchetypeActivation(
            "INF_BONUS", "Inf", true, 1, 1, 0, 0, new StatDelta(0, Double.POSITIVE_INFINITY, 0, 0)),
        "Infinity appliedBonus must throw");
    checkThrows(
        IllegalArgumentException.class,
        () -> new ArchetypeActivation(
            "NEG_BONUS", "Neg", true, 1, 1, 0, 0, new StatDelta(-10.0, 0, 0, 0)),
        "negative appliedBonus must throw");

    // Inactive activation normalizes archetypeId and zeroes appliedBonus
    var inactive = new ArchetypeActivation(" BLADE_STORM ", "Blade Storm", false, 0, 2, 0, 0, bonus);
    check("BLADE_STORM".equals(inactive.archetypeId()), "archetypeId must be stripped");
    check(StatDelta.ZERO.equals(inactive.appliedBonus()),
        "inactive ArchetypeActivation must force appliedBonus to StatDelta.ZERO");

    System.out.println("[PASS] ArchetypeActivation compact constructor invariants");
  }

  private static void verifyCaseInsensitiveDedup(BuildcraftSynergyService synergy) {
    var bonus = new StatDelta(1200.0, 0.08, 0.25, 3000.0);
    var upper = new ArchetypeActivation("BLADE_STORM", "Blade Storm", true, 2, 2, 1, 1, bonus);
    var lower = new ArchetypeActivation(" blade_storm ", "Blade Storm", true, 2, 2, 1, 1, bonus);
    var mixed = new ArchetypeActivation("Blade_Storm", "Blade Storm", true, 2, 2, 1, 1, bonus);

    BuildSnapshot snap = synergy.evaluateWithArchetypes(Map.of(), null, List.of(upper, lower, mixed));
    check(snap.totalAttackPower() == 1200.0, "Case-variant duplicate archetype must apply bonus only once");
    check(Math.abs(snap.totalCritRate() - 0.08) < 1e-9, "Crit rate must apply only once");
    check(Math.abs(snap.totalCritDamage() - 1.75) < 1e-9, "Crit damage must apply only once");
    check(snap.totalHp() == 3000.0, "HP must apply only once");

    System.out.println("[PASS] Case-insensitive archetype deduplication");
  }

  private static void verifyConflictingActiveArchetypesRejected(BuildcraftSynergyService synergy) {
    var bonusA = new StatDelta(1200.0, 0.08, 0.25, 3000.0);
    var bonusB = new StatDelta(900.0, 0.05, 0.15, 2000.0);
    var actA = new ArchetypeActivation("BLADE_STORM", "Blade Storm", true, 2, 2, 0, 0, bonusA);
    var actB = new ArchetypeActivation("FROST_LANCE", "Frost Lance", true, 2, 2, 0, 0, bonusB);

    checkThrows(
        IllegalArgumentException.class,
        () -> synergy.evaluateWithArchetypes(Map.of(), null, List.of(actA, actB)),
        "Multiple conflicting active archetypes must be rejected in evaluateWithArchetypes");

    var ruleA = new ArchetypeRule(
        "BLADE_STORM", "Blade Storm", Set.of("Sword_A"), 1, Set.of(), 0, bonusA);
    var ruleB = new ArchetypeRule(
        "FROST_LANCE", "Frost Lance", Set.of("Staff_B"), 1, Set.of(), 0, bonusB);
    checkThrows(
        IllegalArgumentException.class,
        () -> synergy.evaluateWithRules(
            Map.of(), null, Set.of("Sword_A", "Staff_B"), Set.of(), List.of(ruleA, ruleB)),
        "Multiple conflicting active archetypes must be rejected in evaluateWithRules");

    System.out.println("[PASS] Conflicting active archetypes rejected");
  }

  private static void verifyRuleSwitchAtomicallyClearsPreviousBonus(BuildcraftSynergyService synergy) {
    var base = Map.of(
        Dimension.EQUIPMENT, new StatDelta(4000.0, 0.20, 0.30, 10000.0),
        Dimension.TRANSMOG_OKLAB_DYE, new StatDelta(99999.0, 0.9, 5.0, 99999.0));
    var appearance = new AppearanceSpec(
        "skin_1", new OklabDye(0.6, 0.1, -0.1), new OklabDye(0.8, -0.1, 0.1));

    var bladeRule = new ArchetypeRule(
        "BLADE_STORM",
        "Blade Storm",
        Set.of("Equip_Sword_Myth", "Equip_Ring_Tempest"),
        2,
        Set.of("Whirlwind"),
        1,
        new StatDelta(1200.0, 0.08, 0.25, 3000.0));
    var frostRule = new ArchetypeRule(
        "FROST_LANCE",
        "Frost Lance",
        Set.of("Equip_Staff_Glacier", "Equip_Amulet_Rime"),
        2,
        Set.of("IceSpike"),
        1,
        new StatDelta(800.0, 0.04, 0.40, 5000.0));
    var rules = List.of(bladeRule, frostRule);

    // 1) Equip Blade Storm
    BuildSnapshot bladeSnap = synergy.evaluateWithRules(
        base,
        appearance,
        Set.of("Equip_Sword_Myth", "Equip_Ring_Tempest"),
        Set.of("Whirlwind"),
        rules);
    check(bladeSnap.totalAttackPower() == 5200.0 && bladeSnap.totalHp() == 13000.0,
        "Blade Storm bonus must apply");

    // 2) Switch to Frost Lance: Blade Storm bonus must be atomically cleared with no residual stacking
    BuildSnapshot frostSnap = synergy.evaluateWithRules(
        base,
        appearance,
        Set.of("Equip_Staff_Glacier", "Equip_Amulet_Rime"),
        Set.of("IceSpike"),
        rules);
    check(frostSnap.totalAttackPower() == 4800.0
            && frostSnap.totalHp() == 15000.0
            && Math.abs(frostSnap.totalCritRate() - 0.24) < 1e-9
            && Math.abs(frostSnap.totalCritDamage() - 2.20) < 1e-9
            && frostSnap.appearanceDecoupled()
            && frostSnap.dyeGamutValid(),
        "Switching to Frost Lance must atomically clear Blade Storm bonus");

    // 3) Unequip archetype pieces: returns cleanly to base stats
    BuildSnapshot baseSnap = synergy.evaluateWithRules(
        base, appearance, Set.of("Equip_Common_Blade"), Set.of(), rules);
    check(baseSnap.totalAttackPower() == 4000.0 && baseSnap.totalHp() == 10000.0,
        "Unequipping archetype pieces must clear all archetype bonuses");

    System.out.println("[PASS] evaluateWithRules atomic archetype switch");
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
          message + " (expected " + expected.getName() + ", got " + t.getClass().getName() + ")", t);
    }
    throw new AssertionError(message + " (expected " + expected.getName() + " to be thrown)");
  }
}

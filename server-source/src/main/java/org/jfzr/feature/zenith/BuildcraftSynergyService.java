/* 【模块职责】12 维 Buildcraft 配装属性汇总引擎，严格保证幻化外观与 Oklab 染色和战斗数值彻底解耦。
 * 【上游入口与下游输出】接收角色 12 维配装槽与外观染色通道，输出纯战斗数值快照与外观通道校验结果。
 * 【线程模型与不变量】无状态纯函数；修改 transmogId 或 Oklab (L,a,b) 绝不可改变任何战斗面板值。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增养成维度时只放进前 11 战斗维，严禁将第 12 外观维并入数值。
 */

package org.jfzr.feature.zenith;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public final class BuildcraftSynergyService {
  public static final int MAX_ACTIVE_ARCHETYPES = 1;
  public enum Dimension {
    EQUIPMENT(true),
    ENHANCE(true),
    IMPRINT(true),
    GEM(true),
    CREST(true),
    TALISMAN(true),
    ARTIFACT(true),
    EMBLEM(true),
    CARD(true),
    TITLE(true),
    PET(true),
    TRANSMOG_OKLAB_DYE(false);

    public final boolean affectsCombatStats;

    Dimension(boolean affectsCombatStats) {
      this.affectsCombatStats = affectsCombatStats;
    }
  }

  public record StatDelta(double attackPower, double critRate, double critDamage, double hp) {
    public static final StatDelta ZERO = new StatDelta(0.0, 0.0, 0.0, 0.0);
  }

  public record OklabDye(double l, double a, double b) {
    public boolean inSafeGamut() {
      return Double.isFinite(l) && Double.isFinite(a) && Double.isFinite(b)
          && l >= 0.0 && l <= 1.0 && Math.abs(a) <= 0.4 && Math.abs(b) <= 0.4;
    }
  }

  public record AppearanceSpec(String transmogItemId, OklabDye primaryDye, OklabDye accentDye) {}

  public record ArchetypeRule(
      String archetypeId,
      String displayName,
      Set<String> requiredItems,
      int minRequiredItems,
      Set<String> requiredSkills,
      int minRequiredSkills,
      StatDelta activationBonus) {
    public ArchetypeRule {
      if (archetypeId == null || archetypeId.isBlank()) {
        throw new IllegalArgumentException("ArchetypeRule archetypeId must be non-blank");
      }
      if (minRequiredItems < 0 || minRequiredSkills < 0) {
        throw new IllegalArgumentException("ArchetypeRule minRequiredItems and minRequiredSkills must be >= 0");
      }
      requiredItems = normalizeIds(requiredItems);
      requiredSkills = normalizeIds(requiredSkills);
      if (minRequiredItems > requiredItems.size()) {
        throw new IllegalArgumentException("minRequiredItems exceeds deduplicated requiredItems size");
      }
      if (minRequiredSkills > requiredSkills.size()) {
        throw new IllegalArgumentException("minRequiredSkills exceeds deduplicated requiredSkills size");
      }
    }
  }

  public record ArchetypeActivation(
      String archetypeId,
      String displayName,
      boolean activated,
      int matchedItems,
      int requiredItems,
      int matchedSkills,
      int requiredSkills,
      StatDelta appliedBonus) {
    public ArchetypeActivation {
      if (archetypeId == null || archetypeId.isBlank()) {
        throw new IllegalArgumentException("ArchetypeActivation archetypeId must be non-blank");
      }
      archetypeId = archetypeId.strip();
      if (matchedItems < 0 || requiredItems < 0 || matchedSkills < 0 || requiredSkills < 0) {
        throw new IllegalArgumentException("ArchetypeActivation item/skill counts must be >= 0");
      }
      if (activated) {
        boolean hasCondition = requiredItems > 0 || requiredSkills > 0;
        if (!hasCondition || matchedItems < requiredItems || matchedSkills < requiredSkills) {
          throw new IllegalArgumentException("Inconsistent ArchetypeActivation state");
        }
      }
      if (appliedBonus != null) {
        validateNonNegativeFiniteDelta(appliedBonus);
      }
      if (!activated || appliedBonus == null) {
        appliedBonus = StatDelta.ZERO;
      }
    }
  }

  public record BuildSnapshot(
      double totalAttackPower,
      double totalCritRate,
      double totalCritDamage,
      double totalHp,
      int activeCombatDimensions,
      boolean appearanceDecoupled,
      boolean dyeGamutValid) {}

  public BuildSnapshot evaluate(Map<Dimension, StatDelta> inputs, AppearanceSpec appearance) {
    return evaluateWithArchetypes(inputs, appearance, List.of());
  }

  public BuildSnapshot evaluateWithRules(
      Map<Dimension, StatDelta> inputs,
      AppearanceSpec appearance,
      Set<String> equippedItemIds,
      Set<String> equippedSkillIds,
      List<ArchetypeRule> rules) {
    List<ArchetypeActivation> activations =
        evaluateArchetypes(equippedItemIds, equippedSkillIds, rules);
    return evaluateWithArchetypes(inputs, appearance, activations);
  }

  public List<ArchetypeActivation> evaluateArchetypes(
      Set<String> equippedItemIds, Set<String> equippedSkillIds, List<ArchetypeRule> rules) {
    if (rules == null || rules.isEmpty()) {
      return List.of();
    }
    Set<String> items = normalizeIds(equippedItemIds);
    Set<String> skills = normalizeIds(equippedSkillIds);
    List<ArchetypeActivation> out = new ArrayList<>(rules.size());
    for (ArchetypeRule rule : rules) {
      if (rule == null) {
        throw new IllegalArgumentException("ArchetypeRule must not be null");
      }
      int reqItems = rule.minRequiredItems();
      int reqSkills = rule.minRequiredSkills();
      int matchedItems = countOverlap(items, rule.requiredItems());
      int matchedSkills = countOverlap(skills, rule.requiredSkills());
      boolean hasCondition = reqItems > 0 || reqSkills > 0;
      boolean activated = hasCondition && matchedItems >= reqItems && matchedSkills >= reqSkills;
      StatDelta bonus = activated ? sanitizeDelta(rule.activationBonus()) : StatDelta.ZERO;
      out.add(new ArchetypeActivation(
          rule.archetypeId(), rule.displayName(), activated,
          matchedItems, reqItems, matchedSkills, reqSkills, bonus));
    }
    return List.copyOf(out);
  }

  public BuildSnapshot evaluateWithArchetypes(
      Map<Dimension, StatDelta> inputs,
      AppearanceSpec appearance,
      List<ArchetypeActivation> activations) {
    double atk = 0.0;
    double crit = 0.0;
    double critDmg = 1.5;
    double hp = 0.0;
    int activeDims = 0;
    if (inputs != null && !inputs.isEmpty()) {
      for (Map.Entry<Dimension, StatDelta> e : inputs.entrySet()) {
        if (e.getKey() == null) {
          throw new IllegalArgumentException("Dimension key must not be null");
        }
        // Strictly ignore TRANSMOG_OKLAB_DYE even if caller mistakenly supplies non-zero StatDelta.
        if (!e.getKey().affectsCombatStats || e.getValue() == null) {
          continue;
        }
        StatDelta d = sanitizeDelta(e.getValue());
        if (!hasPositiveCombatStat(d)) {
          continue;
        }
        atk += d.attackPower();
        crit += d.critRate();
        critDmg += d.critDamage();
        hp += d.hp();
        activeDims++;
      }
    }
    if (activations != null) {
      StatDelta b = sumActivatedBonuses(activations);
      atk += b.attackPower();
      crit += b.critRate();
      critDmg += b.critDamage();
      hp += b.hp();
    }
    double cappedCrit = Math.min(1.0, crit);
    boolean dyeValid = appearance == null
        || (appearance.primaryDye() != null && appearance.primaryDye().inSafeGamut()
            && appearance.accentDye() != null && appearance.accentDye().inSafeGamut());
    return new BuildSnapshot(atk, cappedCrit, critDmg, hp, activeDims, true, dyeValid);
  }

  private static StatDelta sumActivatedBonuses(List<ArchetypeActivation> activations) {
    double atk = 0.0;
    double crit = 0.0;
    double critDmg = 0.0;
    double hp = 0.0;
    Set<String> appliedArchetypeIds = new LinkedHashSet<>();
    for (ArchetypeActivation act : activations) {
      if (act == null || !act.activated()) {
        continue;
      }
      String normalizedKey = act.archetypeId().strip().toUpperCase(Locale.ROOT);
      if (!appliedArchetypeIds.add(normalizedKey)) {
        continue;
      }
      if (appliedArchetypeIds.size() > MAX_ACTIVE_ARCHETYPES) {
        throw new IllegalArgumentException(
            "Active archetype count exceeds maximum allowed (" + MAX_ACTIVE_ARCHETYPES + "): "
                + appliedArchetypeIds);
      }
      StatDelta b = sanitizeDelta(act.appliedBonus());
      atk += b.attackPower();
      crit += b.critRate();
      critDmg += b.critDamage();
      hp += b.hp();
    }
    return new StatDelta(atk, crit, critDmg, hp);
  }

  static Set<String> normalizeIds(Set<String> raw) {
    if (raw == null || raw.isEmpty()) {
      return Set.of();
    }
    Set<String> out = new LinkedHashSet<>();
    for (String id : raw) {
      if (id != null && !id.isBlank()) {
        out.add(id.strip());
      }
    }
    return out.isEmpty() ? Set.of() : Collections.unmodifiableSet(out);
  }

  private static int countOverlap(Set<String> equipped, Set<String> required) {
    if (equipped == null || equipped.isEmpty()) {
      return 0;
    }
    Set<String> normalizedRequired = normalizeIds(required);
    if (normalizedRequired.isEmpty()) {
      return 0;
    }
    int count = 0;
    for (String id : normalizedRequired) {
      if (equipped.contains(id)) {
        count++;
      }
    }
    return count;
  }

  private static boolean hasPositiveCombatStat(StatDelta d) {
    return d.attackPower() > 0.0 || d.critRate() > 0.0 || d.critDamage() > 0.0 || d.hp() > 0.0;
  }

  private static StatDelta sanitizeDelta(StatDelta d) {
    if (d == null) {
      return StatDelta.ZERO;
    }
    return new StatDelta(
        nonNegativeFinite(d.attackPower()),
        nonNegativeFinite(d.critRate()),
        nonNegativeFinite(d.critDamage()),
        nonNegativeFinite(d.hp()));
  }

  private static void validateNonNegativeFiniteDelta(StatDelta d) {
    if (!isNonNegativeFinite(d.attackPower())
        || !isNonNegativeFinite(d.critRate())
        || !isNonNegativeFinite(d.critDamage())
        || !isNonNegativeFinite(d.hp())) {
      throw new IllegalArgumentException(
          "ArchetypeActivation appliedBonus components must be finite and >= 0");
    }
  }

  private static boolean isNonNegativeFinite(double value) {
    return Double.isFinite(value) && value >= 0.0;
  }

  private static double nonNegativeFinite(double value) {
    return Double.isFinite(value) && value > 0.0 ? value : 0.0;
  }
}

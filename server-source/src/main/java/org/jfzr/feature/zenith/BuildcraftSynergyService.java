/* 【模块职责】12 维 Buildcraft 配装属性汇总引擎，严格保证幻化外观与 Oklab 染色和战斗数值彻底解耦。
 * 【上游入口与下游输出】接收角色 12 维配装槽与外观染色通道，输出纯战斗数值快照与外观通道校验结果。
 * 【线程模型与不变量】无状态纯函数；修改 transmogId 或 Oklab (L,a,b) 绝不可改变任何战斗面板值。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增养成维度时只放进前 11 战斗维，严禁将第 12 外观维并入数值。
 */

package org.jfzr.feature.zenith;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.jfzr.feature.zenith.guides.StockBuildCatalog;

public final class BuildcraftSynergyService {
  public static final int MAX_ACTIVE_ARCHETYPES = 1;
  private static final Pattern SAFE_ID_PATTERN =
      Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}");

  public static boolean isValidNativeId(String id) {
    return id != null && SAFE_ID_PATTERN.matcher(id).matches();
  private static final Pattern VALID_ID_PATTERN =
      Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}");

  public static boolean isValidId(String id) {
    return id != null && VALID_ID_PATTERN.matcher(id).matches();
  }
  public static final double MAX_TOTAL_ATTACK_POWER = 1_000_000_000.0;
  public static final double MAX_TOTAL_CRIT_DAMAGE = 100.0;
  public static final double MAX_TOTAL_HP = 1_000_000_000.0;
  public static final double MAX_CRIT_RATE = 1.0;

  public static final int MAX_EQUIPPED_ITEMS = 64;
  public static final int MAX_EQUIPPED_SKILLS = 128;
  public static final int MAX_RULE_REQUIRED_IDS = 64;
  public static final int MAX_RULES = 64;
  public static final int MAX_ACTIVATIONS = 64;
  public static final int MAX_ID_LENGTH = 128;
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
      StatDelta activationBonus,
      String requiredClassId) {
    public ArchetypeRule(
        String archetypeId,
        String displayName,
        Set<String> requiredItems,
        int minRequiredItems,
        Set<String> requiredSkills,
        int minRequiredSkills,
        StatDelta activationBonus) {
      this(
          archetypeId,
          displayName,
          requiredItems,
          minRequiredItems,
          requiredSkills,
          minRequiredSkills,
          activationBonus,
          null);
    }

    public ArchetypeRule {
      if (archetypeId == null || archetypeId.isBlank() || !isValidId(archetypeId.strip())) {
        throw new IllegalArgumentException("ArchetypeRule archetypeId must be a valid original ID");
      }
      archetypeId = archetypeId.strip();
      if (!isValidNativeId(archetypeId)) {
        throw new IllegalArgumentException("ArchetypeRule archetypeId has invalid format: " + archetypeId);
      }
      if (requiredClassId != null) {
        requiredClassId = requiredClassId.strip();
        if (!isValidNativeId(requiredClassId)) {
          throw new IllegalArgumentException("ArchetypeRule requiredClassId has invalid format");
        }
      }
      if (archetypeId.strip().length() > MAX_ID_LENGTH) {
        throw new IllegalArgumentException(
            "ArchetypeRule archetypeId exceeds max length " + MAX_ID_LENGTH);
      }
      if (minRequiredItems < 0 || minRequiredSkills < 0) {
        throw new IllegalArgumentException("ArchetypeRule minRequiredItems and minRequiredSkills must be >= 0");
      }
      requiredItems = normalizeAndValidateIds(requiredItems, "requiredItems");
      requiredSkills = normalizeAndValidateIds(requiredSkills, "requiredSkills");
      requiredItems = normalizeValidatedIds(requiredItems, "requiredItems");
      requiredSkills = normalizeValidatedIds(requiredSkills, "requiredSkills");
      requiredItems = normalizeIds(requiredItems, MAX_RULE_REQUIRED_IDS, "requiredItems");
      requiredSkills = normalizeIds(requiredSkills, MAX_RULE_REQUIRED_IDS, "requiredSkills");
      if (minRequiredItems > requiredItems.size()) {
        throw new IllegalArgumentException("minRequiredItems exceeds deduplicated requiredItems size");
      }
      if (minRequiredSkills > requiredSkills.size()) {
        throw new IllegalArgumentException("minRequiredSkills exceeds deduplicated requiredSkills size");
      }
      if (requiredClassId != null) {
        String trimmedClass = requiredClassId.strip();
        if (!isValidId(trimmedClass)) {
          throw new IllegalArgumentException("ArchetypeRule requiredClassId must be a valid original ID");
        }
        requiredClassId = trimmedClass;
      if (activationBonus == null
          || !isWithinBonusBound(activationBonus.attackPower(), MAX_TOTAL_ATTACK_POWER)
          || !isWithinBonusBound(activationBonus.critRate(), MAX_CRIT_RATE)
          || !isWithinBonusBound(activationBonus.critDamage(), MAX_TOTAL_CRIT_DAMAGE)
          || !isWithinBonusBound(activationBonus.hp(), MAX_TOTAL_HP)) {
        throw new IllegalArgumentException(
            "ArchetypeRule activationBonus must be finite and non-negative within bounds");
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
        throw new IllegalArgumentException("ArchetypeActivation counts must be >= 0");
      }
      if (activated
          && ((requiredItems == 0 && requiredSkills == 0)
              || matchedItems < requiredItems
              || matchedSkills < requiredSkills)) {
        throw new IllegalArgumentException("Inconsistent ArchetypeActivation state");
      }
      if (appliedBonus != null && !isFiniteNonNegative(appliedBonus)) {
        throw new IllegalArgumentException("ArchetypeActivation appliedBonus must be finite and >= 0");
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
    if (equippedItemIds != null && equippedItemIds.size() > MAX_EQUIPPED_ITEMS) {
      throw new IllegalArgumentException("equippedItemIds exceeds max size " + MAX_EQUIPPED_ITEMS);
    }
    if (equippedSkillIds != null && equippedSkillIds.size() > MAX_EQUIPPED_SKILLS) {
      throw new IllegalArgumentException("equippedSkillIds exceeds max size " + MAX_EQUIPPED_SKILLS);
    }
    if (rules == null || rules.isEmpty()) {
      return List.of();
    }
    Set<String> items = normalizeIds(equippedItemIds);
    Set<String> skills = normalizeIds(equippedSkillIds);
    return evaluateNormalizedRules(items, skills, rules, null);
    return evaluateNormalized(null, items, skills, rules);
  }

  public List<ArchetypeActivation> evaluateArchetypesAuthoritative(
      String role,
      int characterLevel,
      Set<String> equippedItemIds,
      Set<String> equippedSkillIds,
      List<ArchetypeRule> rules,
      StockBuildCatalog catalog)
      throws SQLException {
    if (catalog == null) {
      throw new IllegalArgumentException("StockBuildCatalog must not be null");
    }
    if (!isValidNativeId(role) || !catalog.isClassRegistered(role)) {
      throw new IllegalArgumentException("unknown or ambiguous original class");
    }
    if (characterLevel < 1 || characterLevel > 150) {
      throw new IllegalArgumentException("invalid character level");
      StockBuildCatalog catalog) throws SQLException {
    if (catalog == null) {
      throw new IllegalArgumentException("StockBuildCatalog must not be null");
    }
    if (!isValidId(role) || !catalog.isClassRegistered(role)) {
      throw new IllegalArgumentException("unknown or invalid character class: " + role);
    }
    if (characterLevel < 1 || characterLevel > 150) {
      throw new IllegalArgumentException("characterLevel must be between 1 and 150");
    }
    if (rules == null || rules.isEmpty()) {
      return List.of();
    }
    Set<String> authItems =
        catalog.filterAuthoritativeItemsForClass(role, characterLevel, equippedItemIds);
    Set<String> authSkills = catalog.filterAuthoritativeSkillsForClass(role, equippedSkillIds);
    return evaluateNormalizedRules(authItems, authSkills, rules, role);
  }

  private static List<ArchetypeActivation> evaluateNormalizedRules(
      Set<String> items, Set<String> skills, List<ArchetypeRule> rules, String enforcedRole) {
    Set<String> items =
        catalog.filterAuthoritativeItemsForClass(role, characterLevel, equippedItemIds);
    Set<String> skills = catalog.filterAuthoritativeSkillsForClass(role, equippedSkillIds);
    return evaluateNormalized(role, items, skills, rules);
  }

  private List<ArchetypeActivation> evaluateNormalized(
      String role, Set<String> items, Set<String> skills, List<ArchetypeRule> rules) {
    if (rules.size() > MAX_RULES) {
      throw new IllegalArgumentException("rules exceeds max size " + MAX_RULES);
    }
    Set<String> items = normalizeIds(equippedItemIds, MAX_EQUIPPED_ITEMS, "equippedItemIds");
    Set<String> skills = normalizeIds(equippedSkillIds, MAX_EQUIPPED_SKILLS, "equippedSkillIds");
    Set<String> seenRuleIds = new HashSet<>(rules.size());
    List<ArchetypeActivation> out = new ArrayList<>(rules.size());
    for (ArchetypeRule rule : rules) {
      if (rule == null) {
        throw new IllegalArgumentException("ArchetypeRule must not be null");
      }
      String canonicalRuleId = rule.archetypeId().strip().toUpperCase(Locale.ROOT);
      if (!seenRuleIds.add(canonicalRuleId)) {
        throw new IllegalArgumentException("Duplicate archetypeId in rules: " + rule.archetypeId());
      }
      int reqItems = rule.minRequiredItems();
      int reqSkills = rule.minRequiredSkills();
      int matchedItems = countOverlap(items, rule.requiredItems());
      int matchedSkills = countOverlap(skills, rule.requiredSkills());
      boolean classMatched =
          enforcedRole == null
              || rule.requiredClassId() == null
              || rule.requiredClassId().equals(enforcedRole);
      boolean hasCondition = reqItems > 0 || reqSkills > 0;
      boolean activated =
          classMatched && hasCondition && matchedItems >= reqItems && matchedSkills >= reqSkills;
      boolean classMatches =
          role == null || rule.requiredClassId() == null || rule.requiredClassId().equals(role);
      boolean hasCondition = reqItems > 0 || reqSkills > 0;
      boolean activated =
          classMatches && hasCondition && matchedItems >= reqItems && matchedSkills >= reqSkills;
      StatDelta bonus = activated ? sanitizeDelta(rule.activationBonus()) : StatDelta.ZERO;
      out.add(new ArchetypeActivation(
          rule.archetypeId(), rule.displayName(), activated,
          matchedItems, reqItems, matchedSkills, reqSkills, bonus));
    }
    return List.copyOf(out);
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

  public BuildSnapshot evaluateWithArchetypes(
      Map<Dimension, StatDelta> inputs,
      AppearanceSpec appearance,
      List<ArchetypeActivation> activations) {
    if (activations != null && activations.size() > MAX_ACTIVATIONS) {
      throw new IllegalArgumentException("activations exceeds max size " + MAX_ACTIVATIONS);
    }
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
        atk = boundedAdd(atk, d.attackPower(), MAX_TOTAL_ATTACK_POWER);
        crit = boundedAdd(crit, d.critRate(), MAX_CRIT_RATE);
        critDmg = boundedAdd(critDmg, d.critDamage(), MAX_TOTAL_CRIT_DAMAGE);
        hp = boundedAdd(hp, d.hp(), MAX_TOTAL_HP);
        activeDims++;
      }
    }
    if (activations != null) {
      StatDelta b = sumActivatedBonuses(activations);
      atk = boundedAdd(atk, b.attackPower(), MAX_TOTAL_ATTACK_POWER);
      crit = boundedAdd(crit, b.critRate(), MAX_CRIT_RATE);
      critDmg = boundedAdd(critDmg, b.critDamage(), MAX_TOTAL_CRIT_DAMAGE);
      hp = boundedAdd(hp, b.hp(), MAX_TOTAL_HP);
    }
    boolean dyeValid = appearance == null
        || (appearance.primaryDye() != null && appearance.primaryDye().inSafeGamut()
            && appearance.accentDye() != null && appearance.accentDye().inSafeGamut());
    return new BuildSnapshot(atk, crit, critDmg, hp, activeDims, true, dyeValid);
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
      String key = act.archetypeId().strip().toUpperCase(Locale.ROOT);
      if (!appliedArchetypeIds.add(key)) {
        continue;
      }
      if (appliedArchetypeIds.size() > MAX_ACTIVE_ARCHETYPES) {
        throw new IllegalArgumentException(
            "Active archetypes exceed limit " + MAX_ACTIVE_ARCHETYPES + ": " + key);
      }
      StatDelta b = sanitizeDelta(act.appliedBonus());
      atk = boundedAdd(atk, b.attackPower(), MAX_TOTAL_ATTACK_POWER);
      crit = boundedAdd(crit, b.critRate(), MAX_CRIT_RATE);
      critDmg = boundedAdd(critDmg, b.critDamage(), MAX_TOTAL_CRIT_DAMAGE);
      hp = boundedAdd(hp, b.hp(), MAX_TOTAL_HP);
    }
    return new StatDelta(atk, crit, critDmg, hp);
  }

  private static Set<String> normalizeValidatedIds(Set<String> raw, String fieldName) {
    Set<String> normalized = normalizeIds(raw);
    for (String id : normalized) {
      if (!isValidId(id)) {
        throw new IllegalArgumentException(
            "ArchetypeRule " + fieldName + " contains invalid original ID: " + id);
      }
    }
    return normalized;
  }

  static Set<String> normalizeIds(Set<String> raw) {
  static Set<String> normalizeIds(Set<String> raw, int maxSize, String label) {
    if (raw == null || raw.isEmpty()) {
      return Set.of();
    }
    if (raw.size() > maxSize) {
      throw new IllegalArgumentException(label + " exceeds max size " + maxSize);
    }
    Set<String> out = new LinkedHashSet<>(raw.size());
    for (String id : raw) {
      if (id == null || id.isBlank()) {
        continue;
      }
      String stripped = id.strip();
      if (stripped.length() > MAX_ID_LENGTH) {
        throw new IllegalArgumentException(
            label + " contains id exceeding max length " + MAX_ID_LENGTH);
      }
      out.add(stripped);
    }
    return out.isEmpty() ? Set.of() : Collections.unmodifiableSet(out);
  }

  private static Set<String> normalizeAndValidateIds(Set<String> raw, String fieldName) {
    Set<String> normalized = normalizeIds(raw);
    for (String id : normalized) {
      if (!isValidNativeId(id)) {
        throw new IllegalArgumentException("ArchetypeRule " + fieldName + " contains invalid ID: " + id);
      }
    }
    return normalized;
  }

  private static int countOverlap(Set<String> equipped, Set<String> required) {
    if (equipped == null || equipped.isEmpty()) {
      return 0;
    }
    Set<String> normalizedRequired = normalizeIds(required);
    if (normalizedRequired.isEmpty()) {
  private static int countOverlap(Set<String> equipped, Set<String> normalizedRequired) {
    if (equipped == null || equipped.isEmpty()
        || normalizedRequired == null || normalizedRequired.isEmpty()) {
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

  private static boolean isFiniteNonNegative(StatDelta d) {
    return isFiniteNonNegative(d.attackPower())
        && isFiniteNonNegative(d.critRate())
        && isFiniteNonNegative(d.critDamage())
        && isFiniteNonNegative(d.hp());
  }

  private static boolean isFiniteNonNegative(double value) {
    return Double.isFinite(value) && value >= 0.0;
  }

  private static double nonNegativeFinite(double value) {
    return Double.isFinite(value) && value > 0.0 ? value : 0.0;
  }

  private static boolean isWithinBonusBound(double value, double max) {
    return Double.isFinite(value) && value >= 0.0 && value <= max;
  }

  private static double boundedAdd(double current, double delta, double max) {
    double sum = current + delta;
    if (!Double.isFinite(sum) || sum > max) {
      return max;
    }
    return sum < 0.0 ? 0.0 : sum;
  }
}

// 【模块职责】直接调用普通 PvE 伤害所有者，对同一技能、对手与条件做单项增量比较。
// 【上下游】只接受已选角色聚合快照或机主明示的假设面板；输出带单位的五维收益和暴击溢出。
// 【不变量】不改技能判定／冷却、不把冷却上限当实战 DPS、不把多段总倍率假装成实测接触。
// 【修改指南】新增词条须进入同一伤害计算器；无行情、原始技能计时或录制事件均不可填估值。
package org.jfzr.feature.zenith;

import java.sql.SQLException;
import java.util.*;
import org.jfzr.combat.*;
import org.jfzr.feature.zenith.guides.GuideDocument;
import org.jfzr.feature.zenith.guides.StockBuildCatalog;
import org.jfzr.game.PlayerStatusCalculator;

public final class BuildCoachService {
  private final DamageFormulaEngine engine;
  private static final int BINS = 16;

  public BuildCoachService(FormulaTables formula) {
    engine = new DamageFormulaEngine(formula);
  }

  public Map<String, Object> selected(
      PlayerStatusCalculator.Result selected,
      int level,
      DamageFormulaEngine.Actor target,
      SkillCast.Definition skill,
      int rank) {
    GuideDocument.require(
        selected != null && selected.values() != null, "valid player status required");
    GuideDocument.require(level >= 1 && level <= 150, "invalid character level");
    var own = new DamageFormulaEngine.Actor(level, true, "PLAYER", selected.values());
    return compare(own, target, skill, rank, "selected_equipment_projection");
  }

  public Map<String, Object> scenario(
      DamageFormulaEngine.Actor attacker,
      DamageFormulaEngine.Actor target,
      SkillCast.Definition skill,
      int rank) {
    return compare(attacker, target, skill, rank, "explicit_nonplayer_scenario");
  }

  public record ArchetypeDiagnosis(
      String archetypeId,
      boolean activated,
      List<String> matchedItems,
      List<String> missingItems,
      List<String> matchedSkills,
      List<String> missingSkills) {}

  public ArchetypeDiagnosis diagnoseArchetype(
      Set<String> equippedItems,
      Set<String> equippedSkills,
      BuildcraftSynergyService.ArchetypeRule rule) {
    GuideDocument.require(rule != null, "valid archetype rule required");
    Set<String> items = BuildcraftSynergyService.normalizeIds(equippedItems, BuildcraftSynergyService.MAX_EQUIPPED_ITEMS, "equippedItems");
    Set<String> skills = BuildcraftSynergyService.normalizeIds(equippedSkills, BuildcraftSynergyService.MAX_EQUIPPED_SKILLS, "equippedSkills");
    return buildDiagnosis(rule, items, skills, true);
  }

  public ArchetypeDiagnosis diagnoseArchetypeAuthoritative(
      String role,
      int characterLevel,
      Set<String> equippedItems,
      Set<String> equippedSkills,
      BuildcraftSynergyService.ArchetypeRule rule,
      StockBuildCatalog catalog)
      throws SQLException {
    GuideDocument.require(rule != null, "valid archetype rule required");
    GuideDocument.require(catalog != null, "stock build catalog required");
    Set<String> normalizedItems =
        BuildcraftSynergyService.normalizeIds(
            equippedItems, BuildcraftSynergyService.MAX_EQUIPPED_ITEMS, "equippedItems");
    Set<String> normalizedSkills =
        BuildcraftSynergyService.normalizeIds(
            equippedSkills, BuildcraftSynergyService.MAX_EQUIPPED_SKILLS, "equippedSkills");
    GuideDocument.require(
        BuildcraftSynergyService.isValidNativeId(role) && catalog.isClassRegistered(role),
        "unknown or ambiguous original class");
    GuideDocument.require(characterLevel >= 1 && characterLevel <= 150, "invalid character level");
    Set<String> authItems =
        catalog.filterAuthoritativeItemsForClass(role, characterLevel, normalizedItems);
    Set<String> authSkills = catalog.filterAuthoritativeSkillsForClass(role, normalizedSkills);
    boolean classMatched =
        rule.requiredClassId() == null || rule.requiredClassId().equals(role);
    return buildDiagnosis(rule, authItems, authSkills, classMatched);
  }

  private static ArchetypeDiagnosis buildDiagnosis(
      BuildcraftSynergyService.ArchetypeRule rule,
      Set<String> items,
      Set<String> skills,
      boolean classMatched) {
    List<String> matchedItems = partition(rule.requiredItems(), items, true);
    List<String> missingItems = partition(rule.requiredItems(), items, false);
    List<String> matchedSkills = partition(rule.requiredSkills(), skills, true);
    List<String> missingSkills = partition(rule.requiredSkills(), skills, false);
    int reqItems = rule.minRequiredItems();
    int reqSkills = rule.minRequiredSkills();
    boolean activated = classMatched
        && (reqItems > 0 || reqSkills > 0)
        && matchedItems.size() >= reqItems
        && matchedSkills.size() >= reqSkills;
    return new ArchetypeDiagnosis(
        rule.archetypeId(), activated, matchedItems, missingItems, matchedSkills, missingSkills);
  }

  private static List<String> partition(
      Set<String> normalizedRequired, Set<String> owned, boolean present) {
    if (normalizedRequired == null || normalizedRequired.isEmpty()) {
      return List.of();
    }
    List<String> out = new ArrayList<>();
    for (String id : normalizedRequired) {
      if (owned.contains(id) == present) {
        out.add(id);
      }
    }
    if (out.isEmpty()) {
      return List.of();
    }
    Collections.sort(out);
    return List.copyOf(out);
  }

  private static DamageFormulaEngine.Actor increased(
      DamageFormulaEngine.Actor old, String key, double baseline, double step) {
    var v = new HashMap<>(old.stats());
    v.put(key, v.getOrDefault(key, baseline) + step);
    return new DamageFormulaEngine.Actor(old.level(), old.player(), old.rank(), v);
  }

  private double expected(
      DamageFormulaEngine.Actor own,
      DamageFormulaEngine.Actor target,
      DamageFormulaEngine.Attack a) {
    double chance = engine.ordinaryCriticalChance(own, target), sum = 0;
    for (int i = 0; i < BINS; i++) {
      double f = (i + 0.5) / BINS;
      if (chance < 1) {
        sum += (1 - chance) * engine.roll(own, target, a, f, 1).amount();
      }
      if (chance > 0) {
        sum += chance * engine.roll(own, target, a, f, 0).amount();
      }
    }
    return sum / BINS;
  }

  private static Map<String, Object> marginal(
      double before, double after, double sec, String unit) {
    var out = new LinkedHashMap<String, Object>();
    out.put("unit", unit);
    out.put("expected_damage_difference", after - before);
    out.put("cooldown_only_dps_difference", sec > 0 ? (after - before) / sec : null);
    return out;
  }

  private Map<String, Object> compare(
      DamageFormulaEngine.Actor own,
      DamageFormulaEngine.Actor target,
      SkillCast.Definition skill,
      int rank,
      String origin) {
    GuideDocument.require(
        own != null && target != null && skill != null, "valid actors and skill required");
    GuideDocument.require(own.player() && !target.player(), "ordinary PvE only");
    double cooldown = skill.cooldown();
    GuideDocument.require(
        Double.isFinite(cooldown) && cooldown >= 0.0 && cooldown <= 86400.0,
        "finite skill cooldown required");
    GuideDocument.require(
        skill.hits() == 1,
        "this diagnostic needs one defined native hit; no mapped contacts supplied for multi-hit"
            + " skill");
    double powerRate = skill.rateAt(rank);
    GuideDocument.require(
        Double.isFinite(powerRate) && powerRate > 0.0, "positive finite skill rate required");
    var a =
        new DamageFormulaEngine.Attack(
            powerRate, false, false, skill.element(), skill.physical(), false, false, false);
    double rate = engine.ordinaryUncappedCriticalChance(own, target);
    double critOverflow = 100.0 * Math.max(0.0, rate - 1.0);
    GuideDocument.require(
        Double.isFinite(rate) && Double.isFinite(critOverflow), "finite critical chance required");
    double sec = skill.ordinaryCooldownNanos() / 1e9;
    double before = expected(own, target, a);
    var gradients = gradients(own, target, a, before, sec);
    var out = new LinkedHashMap<String, Object>();
    out.put("source", origin);
    out.put("skill_id", skill.id());
    out.put("rank", rank);
    out.put("spread_midpoints", BINS);
    out.put("effective_crit_chance", engine.ordinaryCriticalChance(own, target));
    out.put("crit_overflow_percentage_points", critOverflow);
    out.put("ordinary_cooldown_seconds", sec);
    out.put("expected_single_hit", before);
    out.put("cooldown_only_dps", sec > 0 ? before / sec : null);
    out.put("marginals", gradients);
    out.put("measured_combat_dps", null);
    out.put("verified_gold_route", null);
    out.put("rotation_from_replay", null);
    return out;
  }

  private Map<String, Object> gradients(
      DamageFormulaEngine.Actor own,
      DamageFormulaEngine.Actor target,
      DamageFormulaEngine.Attack a,
      double before,
      double sec) {
    var out = new LinkedHashMap<String, Object>();
    double atk = expected(increased(own, "AttackPower", 0, 1), target, a);
    double crit = expected(increased(own, "CriticalBonusRate", 0, .01), target, a);
    double cdmg = expected(increased(own, "CriticalDamageRate", 1.5, .01), target, a);
    out.put("attack", marginal(before, atk, sec, "+1 AttackPower"));
    out.put("crit", marginal(before, crit, sec, "+1 percentage point CriticalBonusRate"));
    out.put("crit_damage", marginal(before, cdmg, sec, "+0.01 CriticalDamageRate"));
    String rawElem = a.elemental() == null ? "" : a.elemental().strip();
    String attr = rawElem.isEmpty() ? "" : rawElem.split("\\s+")[0];
    double elem = before;
    if (!attr.isBlank() && !attr.equalsIgnoreCase("none")) {
      elem = expected(increased(own, "ElementalEnchant" + attr + "Level", 0, 1), target, a);
    }
    out.put(
        "element", marginal(before, elem, sec, "+1 first active native element level: " + attr));
    out.put(
        "cooldown",
        marginal(
            before,
            before,
            sec,
            "+1pp hypothetical CDR; ordinary cast reads fixed native cooldown, no gear CDR"
                + " channel"));
    return out;
  }
}

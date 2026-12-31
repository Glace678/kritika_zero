// 【模块职责】维护 L024 探索词缀与隐藏竞速词缀的不可变服务端白名单、互斥组、叠层与属性上限目录。
// 【上游入口与下游输出】供 L024ExplorationBuffGate_PR1064 只读查询，输出规范化 source 键、封顶属性增量与权威叠层上限。
// 【线程模型与不变量】构造后完全不可变、天然线程安全；所有规则数值均有限且严格受限于单属性与全局上限。
// 【修改后的验证入口】执行 python3 server-source/build.py 并运行 org.jfzr.expansion.L024ExplorationBuffGuardTest。

package org.jfzr.expansion.l024;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Immutable server-authoritative whitelist and ceiling catalog for L024 exploration buffs. */
public final class L024ExplorationBuffPolicy {
  public static final String CANONICAL_SOURCE_PREFIX = "l024:mutex:";
  public static final String CATEGORY_EXPLORATION = "L024_EXPLORATION";
  public static final String CATEGORY_SPEEDRUN = "L024_SPEEDRUN";
  private static final List<String> BOSS_PREFIXES = List.of("boss_", "raidboss_", "worldboss_");

  public record BuffRule(
      String effectId,
      String mutexGroup,
      boolean explorationEffect,
      String unlockEntryKey,
      String category,
      int maxStacks,
      long maxDurationMs,
      Map<String, Double> perStackDeltas,
      Map<String, Double> statCaps,
      boolean refreshOnStack) {
    public BuffRule {
      effectId = requireNonBlank(effectId, "effectId");
      mutexGroup = requireNonBlank(mutexGroup, "mutexGroup");
      category = category == null || category.isBlank() ? CATEGORY_EXPLORATION : category.strip();
      if (explorationEffect) {
        unlockEntryKey =
            unlockEntryKey == null || unlockEntryKey.isBlank() ? effectId : unlockEntryKey.strip();
      } else {
        unlockEntryKey = unlockEntryKey == null ? "" : unlockEntryKey.strip();
      }
      if (maxStacks < 1) {
        throw new IllegalArgumentException("maxStacks must be >= 1");
      }
      if (maxDurationMs <= 0L) {
        throw new IllegalArgumentException("maxDurationMs must be > 0");
      }
      perStackDeltas = copyFiniteMap(perStackDeltas, "perStackDeltas", false);
      statCaps = copyFiniteMap(statCaps, "statCaps", true);
      for (String statKey : perStackDeltas.keySet()) {
        if (!statCaps.containsKey(statKey)) {
          throw new IllegalArgumentException("statCaps missing key: " + statKey);
        }
      }
    }
  }

  private static final L024ExplorationBuffPolicy DEFAULT_POLICY = buildDefaultPolicy();

  private final Map<String, BuffRule> rulesById;
  private final Set<String> bossOnlyIds;
  private final Map<String, Double> globalStatCaps;

  private L024ExplorationBuffPolicy(
      Map<String, BuffRule> rulesById,
      Set<String> bossOnlyIds,
      Map<String, Double> globalStatCaps) {
    this.rulesById = Map.copyOf(rulesById);
    this.bossOnlyIds = Set.copyOf(bossOnlyIds);
    this.globalStatCaps = Map.copyOf(globalStatCaps);
  }

  public static L024ExplorationBuffPolicy defaultPolicy() {
    return DEFAULT_POLICY;
  }

  public static L024ExplorationBuffPolicy of(
      Collection<BuffRule> rules,
      Set<String> bossOnlyIds,
      Map<String, Double> globalStatCaps) {
    if (rules == null) {
      throw new IllegalArgumentException("rules must not be null");
    }
    Set<String> normalizedBossIds = normalizeBossIds(bossOnlyIds);
    Map<String, Double> validatedGlobalCaps =
        copyFiniteMap(globalStatCaps == null ? Map.of() : globalStatCaps, "globalStatCaps", true);
    Map<String, BuffRule> indexed = new LinkedHashMap<>();
    for (BuffRule rule : rules) {
      if (rule == null) {
        throw new IllegalArgumentException("rule must not be null");
      }
      if (matchesBossOnly(rule.effectId(), normalizedBossIds)) {
        throw new IllegalArgumentException("boss-only id cannot be whitelisted: " + rule.effectId());
      }
      if (indexed.putIfAbsent(rule.effectId(), rule) != null) {
        throw new IllegalArgumentException("duplicate effectId: " + rule.effectId());
      }
    }
    return new L024ExplorationBuffPolicy(indexed, normalizedBossIds, validatedGlobalCaps);
  }

  public static String canonicalSourceKey(String mutexGroup) {
    return CANONICAL_SOURCE_PREFIX + requireNonBlank(mutexGroup, "mutexGroup");
  }

  public boolean isBossOnly(String effectId) {
    if (effectId == null || effectId.isBlank()) {
      return false;
    }
    return matchesBossOnly(effectId.strip(), bossOnlyIds);
  }

  public Optional<BuffRule> findRule(String effectId) {
    if (effectId == null || effectId.isBlank()) {
      return Optional.empty();
    }
    return Optional.ofNullable(rulesById.get(effectId.strip()));
  }

  public boolean isWhitelistedPlayerEffect(String effectId) {
    if (effectId == null || effectId.isBlank()) {
      return false;
    }
    String normalized = effectId.strip();
    return !matchesBossOnly(normalized, bossOnlyIds) && rulesById.containsKey(normalized);
  }

  public double effectiveStatCap(BuffRule rule, String statKey) {
    Double ruleCap = rule.statCaps().get(statKey);
    if (ruleCap == null) {
      return 0.0;
    }
    Double globalCap = globalStatCaps.get(statKey);
    if (globalCap == null) {
      return ruleCap;
    }
    return Math.min(ruleCap, globalCap);
  }

  public Map<String, Double> clampTotalStatDeltas(BuffRule rule, int stacks) {
    int clampedStacks = Math.clamp(stacks, 1, rule.maxStacks());
    Map<String, Double> out = new LinkedHashMap<>();
    for (Map.Entry<String, Double> entry : rule.perStackDeltas().entrySet()) {
      double cap = effectiveStatCap(rule, entry.getKey());
      double scaled = entry.getValue() * clampedStacks;
      out.put(entry.getKey(), clampSigned(scaled, cap));
    }
    return Map.copyOf(out);
  }

  public Map<String, Double> authoritativePerStackDeltas(BuffRule rule) {
    Map<String, Double> out = new LinkedHashMap<>();
    for (Map.Entry<String, Double> entry : rule.perStackDeltas().entrySet()) {
      double cap = effectiveStatCap(rule, entry.getKey());
      double perStackCap = cap / rule.maxStacks();
      out.put(entry.getKey(), clampSigned(entry.getValue(), perStackCap));
    }
    return Map.copyOf(out);
  }

  private static double clampSigned(double value, double cap) {
    if (!Double.isFinite(value) || cap <= 0.0) {
      return 0.0;
    }
    if (value >= 0.0) {
      return Math.min(value, cap);
    }
    return Math.max(value, -cap);
  }

  private static boolean matchesBossOnly(String effectId, Set<String> bossIds) {
    String lower = effectId.toLowerCase(Locale.ROOT);
    if (bossIds.contains(lower)) {
      return true;
    }
    for (String prefix : BOSS_PREFIXES) {
      if (lower.startsWith(prefix)) {
        return true;
      }
    }
    return false;
  }

  private static Set<String> normalizeBossIds(Set<String> bossOnlyIds) {
    Set<String> out = new LinkedHashSet<>();
    if (bossOnlyIds == null) {
      return out;
    }
    for (String id : bossOnlyIds) {
      if (id != null && !id.isBlank()) {
        out.add(id.strip().toLowerCase(Locale.ROOT));
      }
    }
    return out;
  }

  private static String requireNonBlank(String value, String fieldName) {
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException(fieldName + " must not be null or blank");
    }
    return value.strip();
  }

  private static Map<String, Double> copyFiniteMap(
      Map<String, Double> source, String fieldName, boolean requirePositive) {
    if (source == null) {
      throw new IllegalArgumentException(fieldName + " must not be null");
    }
    Map<String, Double> out = new LinkedHashMap<>();
    for (Map.Entry<String, Double> entry : source.entrySet()) {
      String key = requireNonBlank(entry.getKey(), fieldName + ".key");
      Double value = entry.getValue();
      if (value == null || !Double.isFinite(value)) {
        throw new IllegalArgumentException(fieldName + " contains non-finite value for " + key);
      }
      if (requirePositive && value <= 0.0) {
        throw new IllegalArgumentException(fieldName + " must be > 0 for " + key);
      }
      out.put(key, value);
    }
    return Map.copyOf(out);
  }

  private static L024ExplorationBuffPolicy buildDefaultPolicy() {
    Map<String, Double> globalCaps = Map.of(
        "AttackSpeed", 0.15,
        "CriticalDamageRate", 0.30,
        "CriticalDamageRatePlusToMonster", 0.35,
        "AttackPower", 600.0,
        "MoveSpeed", 0.20);
    List<BuffRule> rules = List.of(
        new BuffRule(
            "L024_Explore_GaleStep_T1", "exploration.haste", true, "L024_Explore_GaleStep_T1",
            CATEGORY_EXPLORATION, 3, 30_000L,
            Map.of("AttackSpeed", 0.04, "MoveSpeed", 0.05),
            Map.of("AttackSpeed", 0.12, "MoveSpeed", 0.15), true),
        new BuffRule(
            "L024_Explore_GaleStep_T2", "exploration.haste", true, "L024_Explore_GaleStep_T2",
            CATEGORY_EXPLORATION, 2, 45_000L,
            Map.of("AttackSpeed", 0.075, "MoveSpeed", 0.08),
            Map.of("AttackSpeed", 0.15, "MoveSpeed", 0.16), true),
        new BuffRule(
            "L024_Explore_KeenEdge_T1", "exploration.offense", true, "L024_Explore_KeenEdge_T1",
            CATEGORY_EXPLORATION, 3, 30_000L,
            Map.of("CriticalDamageRate", 0.08, "AttackPower", 150.0),
            Map.of("CriticalDamageRate", 0.24, "AttackPower", 450.0), true),
        new BuffRule(
            "L024_Explore_KeenEdge_T2", "exploration.offense", true, "L024_Explore_KeenEdge_T2",
            CATEGORY_EXPLORATION, 2, 45_000L,
            Map.of("CriticalDamageRate", 0.15, "AttackPower", 300.0),
            Map.of("CriticalDamageRate", 0.30, "AttackPower", 600.0), true),
        new BuffRule(
            "L024_Speedrun_ApexFocus", "speedrun.hidden_affix", false, "",
            CATEGORY_SPEEDRUN, 2, 60_000L,
            Map.of("CriticalDamageRatePlusToMonster", 0.15, "AttackSpeed", 0.05),
            Map.of("CriticalDamageRatePlusToMonster", 0.30, "AttackSpeed", 0.10), true),
        new BuffRule(
            "L024_Speedrun_RelicSurge", "speedrun.hidden_affix", false, "",
            CATEGORY_SPEEDRUN, 1, 60_000L,
            Map.of("CriticalDamageRatePlusToMonster", 0.35, "AttackPower", 500.0),
            Map.of("CriticalDamageRatePlusToMonster", 0.35, "AttackPower", 500.0), true));
    Set<String> bossIds = Set.of(
        "Boss_Enrage_Berserk",
        "Boss_ArmorBreak_Aura",
        "WorldBoss_Apex_Frenzy",
        "RaidBoss_Annihilation_Overdrive");
    return of(rules, bossIds, globalCaps);
  }
}

// 【模块职责】维护 L024 探索词缀与隐藏竞速词缀的不可变服务端白名单、互斥组、叠层与属性上限目录。
// 【上游入口与下游输出】供 L024ExplorationBuffGate 只读查询，输出规范化 source 键、跨组封顶属性增量与权威叠层上限。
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
import java.util.concurrent.TimeUnit;
import org.jfzr.world.stage.SpecialTimeAttackCatalog.Award;
import org.jfzr.world.stage.SpecialTimeAttackCatalog.Rule;

/** Immutable server-authoritative whitelist and ceiling catalog for L024 exploration buffs. */
public final class L024ExplorationBuffPolicy {
  public static final String CANONICAL_SOURCE_PREFIX = "l024:mutex:";
  public static final String CATEGORY_EXPLORATION = "L024_EXPLORATION";
  public static final String CATEGORY_SPEEDRUN = "L024_SPEEDRUN";
  public static final String DEFAULT_TIME_ATTACK_GROUP = "default_time_attack";
  public static final String DEFAULT_EXPLORATION_GROUP = "exploration.catalog";
  public static final int DEFAULT_EXPLORATION_MAX_STACKS = 3;
  public static final long DEFAULT_EXPLORATION_DURATION_MS = 60_000L;

  public static final Map<String, Double> DEFAULT_GLOBAL_STAT_CAPS = Map.of(
      "AttackSpeed", 0.15,
      "CriticalDamageRate", 0.30,
      "CriticalDamageRatePlusToMonster", 0.35,
      "AttackPower", 600.0,
      "MoveSpeed", 0.20);

  public static final Set<String> DEFAULT_BOSS_ONLY_IDS = Set.of(
      "Boss_Enrage_Berserk",
      "Boss_ArmorBreak_Aura",
      "WorldBoss_Apex_Frenzy",
      "RaidBoss_Annihilation_Overdrive");

  private static final List<String> BOSS_PREFIXES = List.of(
      "boss_", "boss-", "raidboss", "worldboss");
  private static final Set<String> BOSS_EXACT_SEGMENTS = Set.of(
      "boss", "raidboss", "worldboss");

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
  private final Map<String, BuffRule> rulesByLowerId;
  private final Set<String> bossOnlyIds;
  private final Map<String, Double> globalStatCaps;

  private L024ExplorationBuffPolicy(
      Map<String, BuffRule> rulesById,
      Map<String, BuffRule> rulesByLowerId,
      Set<String> bossOnlyIds,
      Map<String, Double> globalStatCaps) {
    this.rulesById = Map.copyOf(rulesById);
    this.rulesByLowerId = Map.copyOf(rulesByLowerId);
    this.bossOnlyIds = Set.copyOf(bossOnlyIds);
    this.globalStatCaps = Map.copyOf(globalStatCaps);
  }

  /**
   * Returns a deterministic unit-test baseline / fallback fixture policy containing synthetic IDs.
   *
   * <p>Do NOT use this method for production wiring; production initialization must build a real
   * catalog policy via {@link #fromCatalogs}, {@link #fromSpecialTimeAttackRules}, or
   * {@link #fromScanCatalog}.
   */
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
    Map<String, BuffRule> indexedLower = new LinkedHashMap<>();
    for (BuffRule rule : rules) {
      if (rule == null) {
        throw new IllegalArgumentException("rule must not be null");
      }
      if (matchesBossOnly(rule.effectId(), normalizedBossIds)
          || !L024EffectPathPolicy.isPlayerAllowedEffect(normalizePathSeparators(rule.effectId()))) {
        throw new IllegalArgumentException(
            "boss-only or non-player id cannot be whitelisted: " + rule.effectId());
      }
      if (indexed.putIfAbsent(rule.effectId(), rule) != null) {
        throw new IllegalArgumentException("duplicate effectId: " + rule.effectId());
      }
      String lowerKey = normalizeLookupKey(rule.effectId());
      indexedLower.putIfAbsent(lowerKey, rule);
    }
    return new L024ExplorationBuffPolicy(indexed, indexedLower, normalizedBossIds, validatedGlobalCaps);
  }

  /**
   * Builds a dynamic whitelist policy from authoritative {@link Rule#buffs()} entries.
   * Any entry matching boss-only or non-player path policy is automatically filtered out.
   */
  public static L024ExplorationBuffPolicy fromSpecialTimeAttackRules(
      Map<String, Rule> rules,
      Map<String, Map<String, Double>> statDeltasByBuffId,
      Map<String, Double> globalStatCaps) {
    Map<String, Double> effectiveGlobalCaps = resolveGlobalCaps(globalStatCaps);
    Set<String> normalizedBossIds = normalizeBossIds(DEFAULT_BOSS_ONLY_IDS);
    Map<String, BuffRule> built = collectSpecialTimeAttackRules(
        rules, statDeltasByBuffId, effectiveGlobalCaps, normalizedBossIds);
    return of(built.values(), DEFAULT_BOSS_ONLY_IDS, effectiveGlobalCaps);
  }

  /**
   * Builds a dynamic whitelist policy from {@link L024SafeExplorationCatalogScanner.ScanCatalog},
   * indexing normalized lowercase {@code playerAllowedEffectPaths} and always supporting
   * {@link L024EffectPathPolicy#FALLBACK_EFFECT}.
   */
  public static L024ExplorationBuffPolicy fromScanCatalog(
      L024SafeExplorationCatalogScanner.ScanCatalog scanCatalog,
      Map<String, Map<String, Double>> statDeltasByEffectPath,
      Map<String, Double> globalStatCaps) {
    Map<String, Double> effectiveGlobalCaps = resolveGlobalCaps(globalStatCaps);
    Set<String> normalizedBossIds = normalizeBossIds(DEFAULT_BOSS_ONLY_IDS);
    Map<String, BuffRule> built = collectScanCatalogRules(
        scanCatalog, statDeltasByEffectPath, effectiveGlobalCaps, normalizedBossIds);
    return of(built.values(), DEFAULT_BOSS_ONLY_IDS, effectiveGlobalCaps);
  }

  /**
   * Builds a unified real-catalog policy merging {@link Rule#buffs()} and
   * {@link L024SafeExplorationCatalogScanner.ScanCatalog} under shared global stat caps and
   * boss-only exclusions.
   */
  public static L024ExplorationBuffPolicy fromCatalogs(
      Map<String, Rule> rules,
      L024SafeExplorationCatalogScanner.ScanCatalog scanCatalog,
      Map<String, Map<String, Double>> statDeltasById,
      Map<String, Double> globalStatCaps) {
    return fromCatalogs(rules, scanCatalog, statDeltasById, statDeltasById, globalStatCaps);
  }

  /**
   * Builds a unified real-catalog policy with separate stat-delta maps for time-attack buffs and
   * exploration effects.
   */
  public static L024ExplorationBuffPolicy fromCatalogs(
      Map<String, Rule> rules,
      L024SafeExplorationCatalogScanner.ScanCatalog scanCatalog,
      Map<String, Map<String, Double>> statDeltasByBuffId,
      Map<String, Map<String, Double>> statDeltasByEffectPath,
      Map<String, Double> globalStatCaps) {
    Map<String, Double> effectiveGlobalCaps = resolveGlobalCaps(globalStatCaps);
    Set<String> normalizedBossIds = normalizeBossIds(DEFAULT_BOSS_ONLY_IDS);
    Map<String, BuffRule> merged = new LinkedHashMap<>();
    merged.putAll(
        collectSpecialTimeAttackRules(
            rules, statDeltasByBuffId, effectiveGlobalCaps, normalizedBossIds));
    for (Map.Entry<String, BuffRule> entry :
        collectScanCatalogRules(
                scanCatalog, statDeltasByEffectPath, effectiveGlobalCaps, normalizedBossIds)
            .entrySet()) {
      merged.putIfAbsent(entry.getKey(), entry.getValue());
    }
    return of(merged.values(), DEFAULT_BOSS_ONLY_IDS, effectiveGlobalCaps);
  }

  public static String canonicalSourceKey(String mutexGroup) {
    return CANONICAL_SOURCE_PREFIX + requireNonBlank(mutexGroup, "mutexGroup");
  }

  public Map<String, BuffRule> rules() {
    return rulesById;
  }

  public Map<String, Double> globalStatCaps() {
    return globalStatCaps;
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
    String stripped = effectId.strip();
    BuffRule exact = rulesById.get(stripped);
    if (exact != null) {
      return Optional.of(exact);
    }
    return Optional.ofNullable(rulesByLowerId.get(normalizeLookupKey(stripped)));
  }

  public boolean isWhitelistedPlayerEffect(String effectId) {
    if (effectId == null || effectId.isBlank()) {
      return false;
    }
    String stripped = effectId.strip();
    if (matchesBossOnly(stripped, bossOnlyIds)
        || !L024EffectPathPolicy.isPlayerAllowedEffect(normalizePathSeparators(stripped))) {
      return false;
    }
    return rulesById.containsKey(stripped)
        || rulesByLowerId.containsKey(normalizeLookupKey(stripped));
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

  /**
   * Clamps total stat deltas for {@code rule} at {@code stacks} against both single-rule caps and
   * remaining cross-mutex-group global stat budgets.
   */
  public Map<String, Double> clampWithGlobalBudget(
      BuffRule rule, int stacks, Map<String, Double> otherActiveGroupDeltas) {
    Map<String, Double> otherPositive = new LinkedHashMap<>();
    Map<String, Double> otherNegative = new LinkedHashMap<>();
    if (otherActiveGroupDeltas != null) {
      for (Map.Entry<String, Double> entry : otherActiveGroupDeltas.entrySet()) {
        Double val = entry.getValue();
        if (val == null || !Double.isFinite(val)) {
          continue;
        }
        if (val > 0.0) {
          otherPositive.put(entry.getKey(), val);
        } else if (val < 0.0) {
          otherNegative.put(entry.getKey(), -val);
        }
      }
    }
    return clampWithGlobalBudget(rule, stacks, otherPositive, otherNegative);
  }

  /**
   * Clamps total stat deltas using separately aggregated positive and negative magnitudes from
   * other active mutex groups so opposing signs never mask same-sign global cap usage.
   */
  public Map<String, Double> clampWithGlobalBudget(
      BuffRule rule,
      int stacks,
      Map<String, Double> otherPositiveMagnitudes,
      Map<String, Double> otherNegativeMagnitudes) {
    Map<String, Double> desired = clampTotalStatDeltas(rule, stacks);
    if (desired.isEmpty() || globalStatCaps.isEmpty()) {
      return desired;
    }
    Map<String, Double> out = new LinkedHashMap<>(desired.size());
    for (Map.Entry<String, Double> entry : desired.entrySet()) {
      String statKey = entry.getKey();
      double desiredVal = entry.getValue();
      Double globalCap = globalStatCaps.get(statKey);
      if (globalCap == null) {
        out.put(statKey, desiredVal);
        continue;
      }
      double sameSignUsed;
      if (desiredVal >= 0.0) {
        sameSignUsed =
            otherPositiveMagnitudes == null
                ? 0.0
                : Math.max(0.0, otherPositiveMagnitudes.getOrDefault(statKey, 0.0));
      } else {
        sameSignUsed =
            otherNegativeMagnitudes == null
                ? 0.0
                : Math.max(0.0, otherNegativeMagnitudes.getOrDefault(statKey, 0.0));
      }
      double remainingBudget = Math.max(0.0, globalCap - sameSignUsed);
      out.put(statKey, clampSigned(desiredVal, remainingBudget));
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

  private static Map<String, BuffRule> collectSpecialTimeAttackRules(
      Map<String, Rule> rules,
      Map<String, Map<String, Double>> statDeltasByBuffId,
      Map<String, Double> globalCaps,
      Set<String> normalizedBossIds) {
    Map<String, BuffRule> out = new LinkedHashMap<>();
    if (rules == null || rules.isEmpty()) {
      return out;
    }
    Map<String, Map<String, Double>> lowerDeltas = indexLowerDeltas(statDeltasByBuffId);
    for (Rule rule : rules.values()) {
      if (rule == null) {
        continue;
      }
      String group = rule.group().isBlank() ? DEFAULT_TIME_ATTACK_GROUP : rule.group().strip();
      long durationMs = TimeUnit.HOURS.toMillis(rule.condition().hours());
      for (Award buff : rule.buffs()) {
        if (buff == null || buff.id() == null || buff.id().isBlank()) {
          continue;
        }
        String buffId = buff.id().strip();
        if (matchesBossOnly(buffId, normalizedBossIds)
            || !L024EffectPathPolicy.isPlayerAllowedEffect(normalizePathSeparators(buffId))) {
          continue;
        }
        BuffRule existing = out.get(buffId);
        int maxStacks = existing == null ? buff.count() : Math.max(existing.maxStacks(), buff.count());
        long maxDurationMs =
            existing == null ? durationMs : Math.max(existing.maxDurationMs(), durationMs);
        Map<String, Double> deltas = resolveDeltas(buffId, statDeltasByBuffId, lowerDeltas);
        Map<String, Double> caps = deriveRuleStatCaps(deltas, maxStacks, globalCaps);
        out.put(
            buffId,
            new BuffRule(
                buffId,
                group,
                false,
                "",
                CATEGORY_SPEEDRUN,
                maxStacks,
                maxDurationMs,
                deltas,
                caps,
                true));
      }
    }
    return out;
  }

  private static Map<String, BuffRule> collectScanCatalogRules(
      L024SafeExplorationCatalogScanner.ScanCatalog scanCatalog,
      Map<String, Map<String, Double>> statDeltasByEffectPath,
      Map<String, Double> globalCaps,
      Set<String> normalizedBossIds) {
    Map<String, BuffRule> out = new LinkedHashMap<>();
    Set<String> candidatePaths = new LinkedHashSet<>();
    if (scanCatalog != null && scanCatalog.playerAllowedEffectPaths() != null) {
      for (String path : scanCatalog.playerAllowedEffectPaths()) {
        if (path != null && !path.isBlank()) {
          candidatePaths.add(normalizeLookupKey(path));
        }
      }
    }
    candidatePaths.add(normalizeLookupKey(L024EffectPathPolicy.FALLBACK_EFFECT));

    Map<String, Map<String, Double>> lowerDeltas = indexLowerDeltas(statDeltasByEffectPath);
    for (String normalizedLowerPath : candidatePaths) {
      if (matchesBossOnly(normalizedLowerPath, normalizedBossIds)
          || !L024EffectPathPolicy.isPlayerAllowedEffect(normalizedLowerPath)) {
        continue;
      }
      Map<String, Double> deltas =
          resolveDeltas(normalizedLowerPath, statDeltasByEffectPath, lowerDeltas);
      Map<String, Double> caps =
          deriveRuleStatCaps(deltas, DEFAULT_EXPLORATION_MAX_STACKS, globalCaps);
      out.put(
          normalizedLowerPath,
          new BuffRule(
              normalizedLowerPath,
              DEFAULT_EXPLORATION_GROUP,
              true,
              normalizedLowerPath,
              CATEGORY_EXPLORATION,
              DEFAULT_EXPLORATION_MAX_STACKS,
              DEFAULT_EXPLORATION_DURATION_MS,
              deltas,
              caps,
              true));
    }
    return out;
  }

  private static Map<String, Double> resolveGlobalCaps(Map<String, Double> globalStatCaps) {
    if (globalStatCaps == null) {
      return DEFAULT_GLOBAL_STAT_CAPS;
    }
    return copyFiniteMap(globalStatCaps, "globalStatCaps", true);
  }

  private static Map<String, Map<String, Double>> indexLowerDeltas(
      Map<String, Map<String, Double>> source) {
    Map<String, Map<String, Double>> lower = new LinkedHashMap<>();
    if (source == null) {
      return lower;
    }
    for (Map.Entry<String, Map<String, Double>> entry : source.entrySet()) {
      if (entry.getKey() != null && !entry.getKey().isBlank() && entry.getValue() != null) {
        lower.putIfAbsent(normalizeLookupKey(entry.getKey()), entry.getValue());
      }
    }
    return lower;
  }

  private static Map<String, Double> resolveDeltas(
      String key,
      Map<String, Map<String, Double>> exactMap,
      Map<String, Map<String, Double>> lowerMap) {
    if (exactMap != null) {
      Map<String, Double> exact = exactMap.get(key);
      if (exact != null) {
        return copyFiniteMap(exact, "perStackDeltas", false);
      }
    }
    Map<String, Double> byLower = lowerMap.get(normalizeLookupKey(key));
    if (byLower != null) {
      return copyFiniteMap(byLower, "perStackDeltas", false);
    }
    return Map.of();
  }

  private static Map<String, Double> deriveRuleStatCaps(
      Map<String, Double> perStackDeltas, int maxStacks, Map<String, Double> globalCaps) {
    if (perStackDeltas.isEmpty()) {
      return Map.of();
    }
    Map<String, Double> caps = new LinkedHashMap<>(perStackDeltas.size());
    for (Map.Entry<String, Double> entry : perStackDeltas.entrySet()) {
      String statKey = entry.getKey();
      Double globalCap = globalCaps.get(statKey);
      double scaledMag = Math.abs(entry.getValue()) * maxStacks;
      double cap = globalCap != null ? globalCap : Math.max(scaledMag, 1e-6);
      caps.put(statKey, cap);
    }
    return Map.copyOf(caps);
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
    String normalized = normalizeLookupKey(effectId);
    if (bossIds.contains(normalized)) {
      return true;
    }
    for (String prefix : BOSS_PREFIXES) {
      if (normalized.startsWith(prefix)) {
        return true;
      }
    }
    String[] segments = normalized.split("/");
    for (int i = 0; i < segments.length; i++) {
      String seg = segments[i];
      String token = (i == segments.length - 1) ? stripExtension(seg) : seg;
      if (BOSS_EXACT_SEGMENTS.contains(token)) {
        return true;
      }
      for (String prefix : BOSS_PREFIXES) {
        if (token.startsWith(prefix)) {
          return true;
        }
      }
    }
    return false;
  }

  private static String stripExtension(String lowerFileName) {
    int dot = lowerFileName.lastIndexOf('.');
    return dot > 0 ? lowerFileName.substring(0, dot) : lowerFileName;
  }

  private static String normalizePathSeparators(String value) {
    return value.strip().replace('\\', '/');
  }

  private static String normalizeLookupKey(String value) {
    return normalizePathSeparators(value).toLowerCase(Locale.ROOT);
  }

  private static Set<String> normalizeBossIds(Set<String> bossOnlyIds) {
    Set<String> out = new LinkedHashSet<>();
    if (bossOnlyIds == null) {
      return out;
    }
    for (String id : bossOnlyIds) {
      if (id != null && !id.isBlank()) {
        out.add(normalizeLookupKey(id));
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
    return of(rules, DEFAULT_BOSS_ONLY_IDS, DEFAULT_GLOBAL_STAT_CAPS);
  }
}

// 【模块职责】根据职业、等级和角色属性计算副本推荐战斗力投影。
// 【上游入口与下游输出】ServerFrameCatalog、GuildSync、TownCombatPowerSync 调用，读取职业基值与战力权重表。
// 【线程模型与不变量】每次对传入属性计算；显示战力不代替实际伤害或进入许可。
// 【安全修改指南（供人类与轻量 AI 阅读）】改评分需用相同面板对照各显示入口，并核对暴击评级单位。

package org.jfzr.game;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.Database;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class StageCombatPowerCalculator {
  private static final Logger LOG = LoggerFactory.getLogger(StageCombatPowerCalculator.class);
  private static final int MAX_WARNED_DIMENSIONS = 256;
  private static final Set<String> WARNED_FALLBACKS = ConcurrentHashMap.newKeySet();
  private static final int FALLBACK_CRIT_MIN_LEVEL = 1;
  private static final int FALLBACK_CRIT_MAX_LEVEL = 150;
  private static final double FALLBACK_CRIT_MIN_RATING = 1000.0;
  private static final double FALLBACK_CRIT_MAX_RATING = 3000.0;

  private static final Map<String, Double> NATIVE_DEFAULTS =
      Map.of(
          "percent", 100.0,
          "primary_step", 20.0,
          "primary_linear", 5.0E-4,
          "primary_step_bonus", 0.03,
          "attack_factor", 1.0,
          "critical_BaseProbability", 1.0,
          "critical_DeltaPerValueDiff", 1.0,
          "critical_Min", 0.0,
          "critical_Max", 6.0);

  private static final Set<String> POSITIVE_REQUIRED_KEYS =
      Set.of("percent", "primary_step", "attack_factor");

  private final Database db;

  public StageCombatPowerCalculator(Database inputDb) {
    this.db = inputDb;
  }

  public record Breakdown(
      String primaryStatusId,
      double baseAttack,
      double primaryAdjustedAttack,
      double expectedCriticalFactor,
      double attackSpeedFactor,
      double damageFactor,
      float totalCombatPower,
      boolean usedFallback,
      boolean clamped) {}

  private record LookupValue<T>(T value, boolean fallback, List<String> reasons) {
    static <T> LookupValue<T> exact(T value) {
      return new LookupValue<>(value, false, List.of());
    }

    static <T> LookupValue<T> fallback(T value, String reason) {
      return new LookupValue<>(value, true, List.of(reason));
    }

    static <T> LookupValue<T> fallback(T value, List<String> reasons) {
      return new LookupValue<>(value, true, List.copyOf(reasons));
    }
  }

  private record Evaluation(Breakdown breakdown, List<String> fallbackReasons) {}

  public float calculate(String classId, int characterLevel, Map<String, Double> characterStats) {
    Evaluation evaluation = evaluate(classId, characterLevel, characterStats);
    Breakdown breakdown = evaluation.breakdown();
    if (breakdown.usedFallback()) {
      warnFallbackOnce(
          classId, characterLevel, evaluation.fallbackReasons(), breakdown.totalCombatPower());
    }
    return breakdown.totalCombatPower();
  }

  public float calculateAuthoritative(
      String classId, int characterLevel, Map<String, Double> characterStats) {
    Evaluation evaluation = evaluate(classId, characterLevel, characterStats);
    Breakdown breakdown = evaluation.breakdown();
    if (breakdown.usedFallback()) {
      warnFallbackOnce(
          classId, characterLevel, evaluation.fallbackReasons(), breakdown.totalCombatPower());
      throw new IllegalStateException(
          "Authoritative combat power requires complete native tables (classId="
              + classId
              + ", level="
              + characterLevel
              + ", fallbackReasons="
              + evaluation.fallbackReasons()
              + ")");
    }
    float total = breakdown.totalCombatPower();
    if (!Float.isFinite(total) || total < 0.0F) {
      throw new IllegalStateException(
          "Authoritative combat power produced invalid value: "
              + total
              + " (classId="
              + classId
              + ", level="
              + characterLevel
              + ")");
    }
    return total;
  }

  public Breakdown calculateBreakdown(
      String classId, int characterLevel, Map<String, Double> characterStats) {
    return evaluate(classId, characterLevel, characterStats).breakdown();
  }

  private Evaluation evaluate(
      String classId, int characterLevel, Map<String, Double> characterStats) {
    Map<String, Double> safeStats = characterStats == null ? Map.of() : characterStats;
    try (Connection connection = db.open()) {
      LookupValue<Map<String, Double>> settings = loadSettings(connection);
      LookupValue<String> primaryStatusId = loadPrimaryStatusId(connection, classId);
      LookupValue<Double> requiredCritical = loadRequiredCriticalRating(connection, characterLevel);
      List<String> reasons = collectFallbackReasons(settings, primaryStatusId, requiredCritical);
      Breakdown breakdown =
          combineCombatFactors(
              settings.value(),
              safeStats,
              primaryStatusId.value(),
              requiredCritical.value(),
              !reasons.isEmpty());
      return new Evaluation(breakdown, reasons);
    } catch (Exception failure) {
      throw new IllegalStateException("Calculate native combat power failed", failure);
    }
  }

  private static List<String> collectFallbackReasons(
      LookupValue<?> settings, LookupValue<?> primaryStatusId, LookupValue<?> requiredCritical) {
    List<String> reasons = new ArrayList<>(4);
    if (settings.fallback()) {
      reasons.addAll(settings.reasons());
    }
    if (primaryStatusId.fallback()) {
      reasons.addAll(primaryStatusId.reasons());
    }
    if (requiredCritical.fallback()) {
      reasons.addAll(requiredCritical.reasons());
    }
    return List.copyOf(reasons);
  }

  private static void warnFallbackOnce(
      String classId, int characterLevel, List<String> reasons, float fallbackPower) {
    for (String reason : reasons) {
      if (WARNED_FALLBACKS.size() < MAX_WARNED_DIMENSIONS && WARNED_FALLBACKS.add(reason)) {
        LOG.warn(
            "StageCombatPowerCalculator fallback triggered: reason={}, classId={}, level={}, fallbackPower={}",
            reason,
            classId,
            characterLevel,
            fallbackPower);
      }
    }
  }

  private static boolean hasRelation(Connection connection, String tableName) throws SQLException {
    String sql =
        "SELECT 1 FROM sqlite_schema WHERE name=? COLLATE NOCASE AND type IN ('table','view')";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setString(1, tableName);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static LookupValue<Map<String, Double>> loadSettings(Connection connection)
      throws SQLException {
    Map<String, Double> settings = new HashMap<>(NATIVE_DEFAULTS);
    if (!hasRelation(connection, "stage_combat_power_setting")) {
      return LookupValue.fallback(settings, "missing_table:stage_combat_power_setting");
    }
    Set<String> matchedRequiredKeys = new HashSet<>();
    Set<String> invalidReasons = new TreeSet<>();
    try (Statement statement = connection.createStatement();
        ResultSet rows =
            statement.executeQuery("SELECT key,value FROM stage_combat_power_setting")) {
      while (rows.next()) {
        applySettingRow(
            rows.getString(1), rows.getObject(2), settings, matchedRequiredKeys, invalidReasons);
      }
    }
    List<String> fallbackReasons = new ArrayList<>(invalidReasons);
    if (settings.get("critical_Min") > settings.get("critical_Max")) {
      settings.put("critical_Min", NATIVE_DEFAULTS.get("critical_Min"));
      settings.put("critical_Max", NATIVE_DEFAULTS.get("critical_Max"));
      fallbackReasons.add("invalid_setting_range:critical_Min>critical_Max");
    }
    if (matchedRequiredKeys.size() < NATIVE_DEFAULTS.size()) {
      Set<String> missingKeys = new TreeSet<>(NATIVE_DEFAULTS.keySet());
      missingKeys.removeAll(matchedRequiredKeys);
      fallbackReasons.add("missing_setting_keys:" + String.join(",", missingKeys));
    }
    return fallbackReasons.isEmpty()
        ? LookupValue.exact(settings)
        : LookupValue.fallback(settings, fallbackReasons);
  }

  private static void applySettingRow(
      String key,
      Object rawValue,
      Map<String, Double> settings,
      Set<String> matchedRequiredKeys,
      Set<String> invalidReasons) {
    if (key == null) {
      return;
    }
    boolean required = NATIVE_DEFAULTS.containsKey(key);
    Double parsed = parseFiniteSettingValue(rawValue);
    if (parsed == null || (POSITIVE_REQUIRED_KEYS.contains(key) && parsed <= 0.0)) {
      if (required) {
        settings.put(key, NATIVE_DEFAULTS.get(key));
        matchedRequiredKeys.remove(key);
        invalidReasons.add("invalid_setting:" + key);
      }
      return;
    }
    settings.put(key, parsed);
    if (required) {
      matchedRequiredKeys.add(key);
    }
  }

  private static Double parseFiniteSettingValue(Object raw) {
    double parsed;
    if (raw instanceof Number number) {
      parsed = number.doubleValue();
    } else if (raw instanceof String text) {
      String trimmed = text.trim();
      if (trimmed.isEmpty()) {
        return null;
      }
      try {
        parsed = Double.parseDouble(trimmed);
      } catch (NumberFormatException ex) {
        return null;
      }
    } else {
      return null;
    }
    return Double.isFinite(parsed) ? parsed : null;
  }

  private static LookupValue<String> loadPrimaryStatusId(Connection connection, String classId)
      throws SQLException {
    if (classId == null || classId.isBlank()) {
      return LookupValue.fallback("", "blank_class_id");
    }
    if (!hasRelation(connection, "ClassInfo")) {
      return LookupValue.fallback("", "missing_table:ClassInfo");
    }
    try (PreparedStatement findClassInfo =
        connection.prepareStatement(
            "SELECT BaseStatusId FROM ClassInfo WHERE Id=? ORDER BY row_id LIMIT 1")) {
      findClassInfo.setString(1, classId);
      try (ResultSet currentRows = findClassInfo.executeQuery()) {
        if (!currentRows.next()) {
          return LookupValue.fallback("", "missing_class_info:" + classId);
        }
        String baseStatusId = currentRows.getString(1);
        return LookupValue.exact(baseStatusId == null ? "" : baseStatusId);
      }
    }
  }

  private static LookupValue<Double> loadRequiredCriticalRating(
      Connection connection, int characterLevel) throws SQLException {
    if (!hasRelation(connection, "stage_combat_power_critical_requirement")) {
      return LookupValue.fallback(
          fallbackRequiredCriticalRating(characterLevel),
          "missing_table:stage_combat_power_critical_requirement");
    }
    try (PreparedStatement exact =
        connection.prepareStatement(
            "SELECT required_rating FROM stage_combat_power_critical_requirement WHERE level=?")) {
      exact.setInt(1, characterLevel);
      try (ResultSet rows = exact.executeQuery()) {
        if (rows.next()) {
          double value = rows.getDouble(1);
          if (!rows.wasNull() && Double.isFinite(value) && value > 0.0) {
            return LookupValue.exact(value);
          }
        }
      }
    }
    try (PreparedStatement nearest =
        connection.prepareStatement(
            "SELECT required_rating FROM stage_combat_power_critical_requirement"
                + " WHERE required_rating > 0 ORDER BY ABS(level - ?), level LIMIT 1")) {
      nearest.setInt(1, characterLevel);
      try (ResultSet rows = nearest.executeQuery()) {
        if (rows.next()) {
          double value = rows.getDouble(1);
          if (!rows.wasNull() && Double.isFinite(value) && value > 0.0) {
            return LookupValue.fallback(
                value, "nearest_critical_requirement:level=" + characterLevel);
          }
        }
      }
    }
    return LookupValue.fallback(
        fallbackRequiredCriticalRating(characterLevel),
        "missing_critical_requirement:level=" + characterLevel);
  }

  private static double fallbackRequiredCriticalRating(int characterLevel) {
    int clampedLevel =
        Math.max(FALLBACK_CRIT_MIN_LEVEL, Math.min(FALLBACK_CRIT_MAX_LEVEL, characterLevel));
    double progress =
        (double) (clampedLevel - FALLBACK_CRIT_MIN_LEVEL)
            / (FALLBACK_CRIT_MAX_LEVEL - FALLBACK_CRIT_MIN_LEVEL);
    double rating =
        FALLBACK_CRIT_MIN_RATING
            + progress * (FALLBACK_CRIT_MAX_RATING - FALLBACK_CRIT_MIN_RATING);
    return Math.max(FALLBACK_CRIT_MIN_RATING, Math.min(FALLBACK_CRIT_MAX_RATING, rating));
  }

  private static Breakdown combineCombatFactors(
      Map<String, Double> combatSettings,
      Map<String, Double> characterStats,
      String primaryStatusId,
      double requiredCriticalRating,
      boolean usedFallback) {
    double percentScale = positiveSetting(combatSettings, "percent", 100.0);
    double primaryStep = positiveSetting(combatSettings, "primary_step", 20.0);
    double primaryStatus =
        primaryStatusId != null && !primaryStatusId.isBlank()
            ? nonNegativeValue(characterStats, primaryStatusId)
            : 0.0;
    double baseAttack =
        safeFloor(nonNegativeValue(characterStats, "AttackPower") * setting(combatSettings, "attack_factor"));
    double primaryAdjustedAttack =
        computeAdjustedAttack(baseAttack, primaryStatus, primaryStep, combatSettings);
    double attackSpeedFactor = nonNegativeValue(characterStats, "AttackSpeed");
    double expectedCriticalFactor =
        computeExpectedCriticalFactor(
            combatSettings, characterStats, requiredCriticalRating, percentScale);
    double scaledDamageBonus = finiteValue(characterStats, "DamagePlusRate") * percentScale;
    double damageFactor = Math.max(0.0, (scaledDamageBonus + percentScale) / percentScale);
    double rawTotal =
        expectedCriticalFactor
            * primaryAdjustedAttack
            * attackSpeedFactor
            / percentScale
            * damageFactor;
    boolean clamped = !Double.isFinite(rawTotal) || rawTotal < 0.0 || rawTotal > Float.MAX_VALUE;
    float totalCombatPower = clampFloat(rawTotal);
    return new Breakdown(
        primaryStatusId == null ? "" : primaryStatusId,
        baseAttack,
        primaryAdjustedAttack,
        expectedCriticalFactor,
        attackSpeedFactor,
        damageFactor,
        totalCombatPower,
        usedFallback,
        clamped);
  }

  private static double computeAdjustedAttack(
      double baseAttack, double primaryStatus, double primaryStep, Map<String, Double> settings) {
    double wholePrimarySteps = Math.floor(primaryStatus / primaryStep);
    double primaryStepBonus =
        wholePrimarySteps * setting(settings, "primary_step_bonus")
            + primaryStatus * setting(settings, "primary_linear");
    double bonusAttack = safeFloor(Math.max(0.0, primaryStepBonus) * baseAttack);
    double sum = baseAttack + bonusAttack;
    return Double.isFinite(sum) ? sum : Double.MAX_VALUE;
  }

  private static double computeExpectedCriticalFactor(
      Map<String, Double> combatSettings,
      Map<String, Double> characterStats,
      double requiredCriticalRating,
      double percentScale) {
    double critBase = setting(combatSettings, "critical_BaseProbability");
    double critDelta = setting(combatSettings, "critical_DeltaPerValueDiff");
    double critMin = setting(combatSettings, "critical_Min");
    double critMax = Math.max(critMin, setting(combatSettings, "critical_Max"));
    double criticalBaseProbability = critBase;
    if (requiredCriticalRating > 0.0 && Double.isFinite(requiredCriticalRating)) {
      double critRating = safeFloor(nonNegativeValue(characterStats, "CriticalRating"));
      criticalBaseProbability =
          critBase + (critRating - requiredCriticalRating) / requiredCriticalRating * critDelta;
    }
    criticalBaseProbability = Math.max(critMin, Math.min(critMax, criticalBaseProbability));
    double scaledCriticalProbability =
        Math.max(0.0, criticalBaseProbability + finiteValue(characterStats, "CriticalBonusRate"))
            * percentScale;
    double combinedCriticalDamage =
        (finiteValue(characterStats, "CriticalDamageRate")
                + finiteValue(characterStats, "CriticalDamageRatePlusToMonster"))
            * percentScale;
    double expected =
        (combinedCriticalDamage - percentScale) * scaledCriticalProbability / percentScale
            + percentScale;
    return Double.isFinite(expected) ? Math.max(0.0, expected) : Double.MAX_VALUE;
  }

  private static double safeFloor(double value) {
    if (!Double.isFinite(value) || value <= 0.0) {
      return 0.0;
    }
    return Math.floor(value);
  }

  private static float clampFloat(double value) {
    if (Double.isNaN(value) || value <= 0.0) {
      return 0.0F;
    }
    if (value >= Float.MAX_VALUE) {
      return Float.MAX_VALUE;
    }
    return (float) value;
  }

  private static double finiteValue(Map<String, Double> lookup, String key) {
    Double raw = lookup.get(key);
    if (raw == null || !Double.isFinite(raw)) {
      return 0.0;
    }
    return raw;
  }

  private static double nonNegativeValue(Map<String, Double> lookup, String key) {
    return Math.max(0.0, finiteValue(lookup, key));
  }

  private static double setting(Map<String, Double> lookup, String key) {
    Double value = lookup.get(key);
    if (value != null && Double.isFinite(value)) {
      return value;
    }
    return NATIVE_DEFAULTS.getOrDefault(key, 0.0);
  }

  private static double positiveSetting(
      Map<String, Double> lookup, String key, double fallbackValue) {
    double value = setting(lookup, key);
    return value > 0.0 && Double.isFinite(value) ? value : fallbackValue;
  }
}

// 【模块职责】根据职业、等级和角色属性计算副本推荐战斗力投影。
// 【上游入口与下游输出】ServerFrameCatalog、GuildSync、TownCombatPowerSync 调用，读取职业基值与战力权重表。
// 【线程模型与不变量】每次对传入属性计算；显示战力不代替实际伤害或进入许可。
// 【安全修改指南（供人类与轻量 AI 阅读）】改评分需用相同面板对照各显示入口，并核对暴击评级单位。

package org.jfzr.game;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HashMap;
import java.util.Map;
import org.jfzr.data.Database;

public final class StageCombatPowerCalculator {
  private final Database db;

  public StageCombatPowerCalculator(Database inputDb) {
    this.db = inputDb;
  }

  public float calculate(String classId, int characterLevel, Map<String, Double> characterStats) {
    try (Connection connection = db.open()) {
      Map<String, Double> combatSettings = loadSettings(connection);
      String primaryStatusId = loadPrimaryStatusId(connection, classId);
      double requiredCriticalRating = loadRequiredCriticalRating(connection, characterLevel);
      return combineCombatFactors(
          combatSettings, characterStats, primaryStatusId, requiredCriticalRating);
    } catch (Exception failure) {
      throw new IllegalStateException("Calculate native combat power failed", failure);
    }
  }

  private static Map<String, Double> loadSettings(Connection connection)
      throws java.sql.SQLException {
    Map<String, Double> settings = new HashMap<>();

    try (Statement statement = connection.createStatement();
        ResultSet rows =
            statement.executeQuery("SELECT key,value FROM stage_combat_power_setting"); ) {
      while (rows.next()) {
        settings.put(rows.getString(1), rows.getDouble(2));
      }
    }
    return settings;
  }

  private static String loadPrimaryStatusId(Connection connection, String classId)
      throws java.sql.SQLException {
    try (PreparedStatement findClassInfo =
        connection.prepareStatement(
            "SELECT BaseStatusId FROM ClassInfo WHERE Id=? ORDER BY row_id LIMIT 1")) {
      findClassInfo.setString(1, classId);

      try (ResultSet currentRows = findClassInfo.executeQuery()) {
        if (!currentRows.next()) {
          throw new IllegalArgumentException("Unknown combat power class");
        }

        return currentRows.getString(1);
      }
    }
  }

  private static double loadRequiredCriticalRating(Connection connection, int characterLevel)
      throws java.sql.SQLException {
    try (PreparedStatement findStageCombatPowerCriticalRequirement =
        connection.prepareStatement(
            "SELECT required_rating FROM stage_combat_power_critical_requirement WHERE level=?")) {
      findStageCombatPowerCriticalRequirement.setInt(1, characterLevel);

      try (ResultSet localRows = findStageCombatPowerCriticalRequirement.executeQuery()) {
        if (!localRows.next()) {
          throw new IllegalArgumentException(
              "Missing critical rating requirement for level" + characterLevel);
        }

        return localRows.getDouble(1);
      }
    }
  }

  private static float combineCombatFactors(
      Map<String, Double> combatSettings,
      Map<String, Double> characterStats,
      String primaryStatusId,
      double requiredCriticalRating) {
    float percentScale = setting(combatSettings, "percent");
    float primaryStatus =
        primaryStatusId != null && !primaryStatusId.isBlank()
            ? value(characterStats, primaryStatusId)
            : 0.0F;
    int primaryAdjustedAttack = adjustedAttack(combatSettings, characterStats, primaryStatus);
    float scaledAttackSpeed = value(characterStats, "AttackSpeed") * percentScale;
    float scaledCriticalProbability =
        scaledCriticalProbability(combatSettings, characterStats, requiredCriticalRating, percentScale);
    float generalCriticalDamage = value(characterStats, "CriticalDamageRate") * percentScale;
    float monsterCriticalDamage =
        value(characterStats, "CriticalDamageRatePlusToMonster") * percentScale;
    float scaledDamageBonus = value(characterStats, "DamagePlusRate") * percentScale;
    float combinedCriticalDamage = generalCriticalDamage + monsterCriticalDamage;
    double expectedCriticalFactor =
        ((double) combinedCriticalDamage - (double) percentScale)
                * (double) scaledCriticalProbability
                / (double) percentScale
            + (double) percentScale;
    double damageFactor =
        ((double) scaledDamageBonus + (double) percentScale) / (double) percentScale;
    return (float)
        (expectedCriticalFactor
            * (double) primaryAdjustedAttack
            * ((double) scaledAttackSpeed / (double) percentScale)
            / (double) percentScale
            * damageFactor);
  }

  private static int adjustedAttack(Map<String, Double> combatSettings,
      Map<String, Double> characterStats, float primaryStatus) {
    int baseAttack =
        (int) (value(characterStats, "AttackPower") * setting(combatSettings, "attack_factor"));
    float primarySteps = primaryStatus / setting(combatSettings, "primary_step");
    float wholePrimarySteps = (float) Math.floor((double) primarySteps);
    float primaryStepBonus =
        (float)
            ((double) wholePrimarySteps * combatSettings.get("primary_step_bonus")
                + (double) primaryStatus * combatSettings.get("primary_linear"));
    return baseAttack + (int) ((double) primaryStepBonus * (double) baseAttack);
  }

  private static float scaledCriticalProbability(Map<String, Double> combatSettings,
      Map<String, Double> characterStats, double requiredCriticalRating, float percentScale) {
    double criticalBaseProbability =
        combatSettings.get("critical_BaseProbability")
            + ((double) ((int) value(characterStats, "CriticalRating")) - requiredCriticalRating)
                / requiredCriticalRating
                * combatSettings.get("critical_DeltaPerValueDiff");
    criticalBaseProbability =
        Math.max(
            combatSettings.get("critical_Min"),
            Math.min(combatSettings.get("critical_Max"), criticalBaseProbability));
    return (float)
            (Math.max(
                    0.0,
                    criticalBaseProbability + (double) value(characterStats, "CriticalBonusRate"))
                * (double) percentScale);
  }

  private static float value(Map<String, Double> lookup, String valueKey) {
    return lookup.getOrDefault(valueKey, 0.0).floatValue();
  }

  private static float setting(Map<String, Double> lookup, String settingKey) {
    Double amount = lookup.get(settingKey);
    if (amount == null || !Double.isFinite(amount)) {
      throw new IllegalStateException("Missing combat power setting" + settingKey);
    }
    return amount.floatValue();
  }
}

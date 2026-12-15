/*
 * 【模块职责】初始化副本战力判定使用的临界值曲线。
 * 【上游入口与下游输出】GameplayMigration 读 RequiredValueTable.lua，将常数和需求曲线写 stage_combat_power 表。
 * 【线程模型与不变量】曲线、设置与来源版本在同一事务；缺常量或曲线则失败。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用缺曲线及重复标记验证，不用猜值填补不完整计算。
 */
package org.jfzr.data;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Map;
import java.util.Map.Entry;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class StageCombatPowerMigration {
  private StageCombatPowerMigration() {}

  public static void apply(Database database, String applyKey) {
    Path path =
        (applyKey != null && !applyKey.isBlank()
                ? Path.of(applyKey)
                : database.file().getParent().resolve("../../Resource"))
            .toAbsolutePath()
            .normalize();

    try (Connection connection = database.open();
        Statement statement = connection.createStatement(); ) {
      connection.setAutoCommit(false);

      try {
        statement.execute(
            "CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT PRIMARY KEY,value REAL"
                + " NOT NULL,source TEXT NOT NULL)");
        statement.execute(
            "CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement(level INTEGER"
                + " PRIMARY KEY,required_rating REAL NOT NULL,source TEXT NOT NULL)");
        statement.execute(
            "CREATE TABLE IF NOT EXISTS stage_combat_power_import_state(source TEXT PRIMARY KEY)");

        try (ResultSet rows =
            statement.executeQuery(
                "SELECT 1 FROM stage_combat_power_import_state WHERE source='native0057F970-v1'")) {
          if (rows.next()) {
            connection.commit();
            return;
          }
        }

        importCombatPowerCurve(connection, path);

        statement.execute(
            "INSERT INTO stage_combat_power_import_state VALUES('native0057F970-v1')");
        connection.commit();
      } catch (Exception failure) {
        connection.rollback();
        throw failure;
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Import native combat power curve failed", currentFailure);
    }
  }

  private static void importCombatPowerCurve(Connection connection, Path path) throws Exception {
    try (PreparedStatement insertStageCombatPowerSetting =
        connection.prepareStatement(
            "INSERT OR IGNORE INTO stage_combat_power_setting VALUES(?,?,?)")) {
      for (Entry<String, Number> entry :
          Map.<String, Number>of(
                  "percent",
                  100.0,
                  "primary_step",
                  20.0,
                  "primary_linear",
                  5.0E-4F,
                  "primary_step_bonus",
                  0.03F,
                  "attack_factor",
                  1.0)
              .entrySet()) {
        insertStageCombatPowerSetting.setString(1, entry.getKey());
        insertStageCombatPowerSetting.setDouble(2, entry.getValue().doubleValue());
        insertStageCombatPowerSetting.setString(3, "native0057F970/0056BF30 and Actor defaults");
        insertStageCombatPowerSetting.addBatch();
      }

      byte[] allBytes =
          Files.readAllBytes(path.resolve("Common/Script/Formula/RequiredValueTable.lua"));
      String text =
          new String(
              allBytes,
              allBytes.length > 1 && allBytes[0] == -1 && allBytes[1] == -2
                  ? StandardCharsets.UTF_16LE
                  : StandardCharsets.UTF_8);
      Matcher matcher =
          Pattern.compile(
                  "(?m)^\\s*CriticalRating_(BaseProbability|DeltaPerValueDiff|Min|Max)\\s*=\\s*([-+0-9.eE]+)\\s*;")
              .matcher(text);

      int index;
      for (index = 0; matcher.find(); index++) {
        insertStageCombatPowerSetting.setString(1, "critical_" + matcher.group(1));
        insertStageCombatPowerSetting.setDouble(2, Double.parseDouble(matcher.group(2)));
        insertStageCombatPowerSetting.setString(3, "RequiredValueTable.lua");
        insertStageCombatPowerSetting.addBatch();
      }

      if (index != 4) {
        throw new IllegalStateException("Missing critical curve scalar literals");
      }

      insertStageCombatPowerSetting.executeBatch();

      importCriticalRequirements(connection, text);
    }
  }

  private static void importCriticalRequirements(Connection connection, String text)
      throws Exception {
    try (PreparedStatement insertStageCombatPowerCriticalRequirement =
        connection.prepareStatement(
            "INSERT OR IGNORE INTO stage_combat_power_critical_requirement VALUES(?,?,?)")) {
      Matcher currentMatcher =
          Pattern.compile("RequiredCriticalRatingList\\[(\\d+)\\]\\s*=\\s*([0-9.eE+-]+)\\s*;")
              .matcher(text);

      int currentIndex;
      for (currentIndex = 0; currentMatcher.find(); currentIndex++) {
        insertStageCombatPowerCriticalRequirement.setInt(
            1, Integer.parseInt(currentMatcher.group(1)));
        insertStageCombatPowerCriticalRequirement.setDouble(
            2, Double.parseDouble(currentMatcher.group(2)));
        insertStageCombatPowerCriticalRequirement.setString(3, "RequiredValueTable.lua");
        insertStageCombatPowerCriticalRequirement.addBatch();
      }

      if (currentIndex == 0) {
        throw new IllegalStateException("Missing critical curve");
      }

      insertStageCombatPowerCriticalRequirement.executeBatch();
    }
  }
}

/* 【模块职责】初始化副本战力判定使用的临界值曲线。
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
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.jfzr.data.dao.TransactionRollback;

public final class StageCombatPowerMigration {
  private StageCombatPowerMigration() {}

  private static final Map<String, Number> DEFAULTS = Map.of(
      "percent", 100.0,
      "primary_step", 20.0,
      "primary_linear", 5.0E-4F,
      "primary_step_bonus", 0.03F,
      "attack_factor", 1.0);
  private static final Set<String> CRITICAL_KEYS = Set.of(
      "critical_BaseProbability", "critical_DeltaPerValueDiff", "critical_Min", "critical_Max");
  private static final Pattern CRITICAL_SETTING = Pattern.compile(
      "(?m)^\\s*CriticalRating_(BaseProbability|DeltaPerValueDiff|Min|Max)\\s*=\\s*([-+0-9.eE]+)\\s*;");
  private static final Pattern CRITICAL_REQUIREMENT = Pattern.compile(
      "RequiredCriticalRatingList\\[(\\d+)\\]\\s*=\\s*([0-9.eE+-]+)\\s*;");

  public static void apply(Database database, String applyKey) {
    Path path = (applyKey != null && !applyKey.isBlank()
        ? Path.of(applyKey) : database.file().getParent().resolve("../../Resource"))
        .toAbsolutePath().normalize();
    try (var connection = database.open(); var statement = connection.createStatement()) {
      connection.setAutoCommit(false);
      try {
        restore(connection, statement, path);
        connection.commit();
      } catch (Exception failure) {
        TransactionRollback.connection(connection, failure);
        throw failure;
      }
    } catch (Exception failure) {
      throw new IllegalStateException("Import native combat power curve failed", failure);
    }
  }

  private static void restore(Connection connection, Statement statement, Path path) throws Exception {
    if (ready(statement)) {
      return;
    }
    createTables(statement);
    String text = readCurve(path);
    importSettings(connection, statement, text);
    importCriticalRequirements(connection, statement, text);
    statement.executeUpdate("INSERT OR IGNORE INTO stage_combat_power_import_state VALUES('native0057F970-v1')");
    if (!ready(statement)) {
      throw new SQLException("Combat power source marker or authored rule table is incomplete");
    }
  }

  private static boolean ready(Statement statement) throws SQLException {
    try (var rows = statement.executeQuery("""
        SELECT count(*) FROM sqlite_schema WHERE type='table' AND name COLLATE NOCASE IN
        ('stage_combat_power_setting','stage_combat_power_critical_requirement','stage_combat_power_import_state')
        """)) {
      rows.next();
      if (rows.getInt(1) != 3) {
        return false;
      }
    }
    try (var rows = statement.executeQuery("""
        SELECT EXISTS(SELECT 1 FROM stage_combat_power_import_state WHERE source='native0057F970-v1')
          AND (SELECT count(*) FROM stage_combat_power_setting WHERE key IN
              ('percent','primary_step','primary_linear','primary_step_bonus','attack_factor',
               'critical_BaseProbability','critical_DeltaPerValueDiff','critical_Min','critical_Max'))=9
          AND EXISTS(SELECT 1 FROM stage_combat_power_critical_requirement)
        """)) {
      rows.next();
      return rows.getInt(1) == 1;
    }
  }

  private static void createTables(Statement statement) throws SQLException {
    statement.execute("""
        CREATE TABLE IF NOT EXISTS stage_combat_power_setting(
          key TEXT PRIMARY KEY,value REAL NOT NULL,source TEXT NOT NULL)
        """);
    statement.execute("""
        CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement(
          level INTEGER PRIMARY KEY,required_rating REAL NOT NULL,source TEXT NOT NULL)
        """);
    statement.execute("CREATE TABLE IF NOT EXISTS stage_combat_power_import_state(source TEXT PRIMARY KEY)");
  }

  private static String readCurve(Path root) throws Exception {
    byte[] bytes = Files.readAllBytes(root.resolve("Common/Script/Formula/RequiredValueTable.lua"));
    return new String(bytes, bytes.length > 1 && bytes[0] == -1 && bytes[1] == -2
        ? StandardCharsets.UTF_16LE : StandardCharsets.UTF_8);
  }

  private static void batchSetting(PreparedStatement insert, String name, double value, String source)
      throws SQLException {
    insert.setString(1, name);
    insert.setDouble(2, value);
    insert.setString(3, source);
    insert.addBatch();
  }

  private static void importSettings(Connection connection, Statement statement, String text) throws Exception {
    var scalars = new HashSet<String>();
    try (var insert = connection.prepareStatement(
        "INSERT OR IGNORE INTO stage_combat_power_setting VALUES(?,?,?)")) {
      for (var entry : DEFAULTS.entrySet()) {
        batchSetting(insert, entry.getKey(), entry.getValue().doubleValue(),
            "native0057F970/0056BF30 and Actor defaults");
      }
      var matcher = CRITICAL_SETTING.matcher(text);
      int count = 0;
      while (matcher.find()) {
        String key = "critical_" + matcher.group(1);
        scalars.add(key);
        batchSetting(insert, key, Double.parseDouble(matcher.group(2)), "RequiredValueTable.lua");
        count++;
      }
      if (count != 4 || !scalars.equals(CRITICAL_KEYS)) {
        throw new IllegalStateException("Missing or repeated critical curve scalar literals");
      }
      insert.executeBatch();
    }
    scalars.addAll(DEFAULTS.keySet());
    try (var rows = statement.executeQuery("SELECT key FROM stage_combat_power_setting")) {
      while (rows.next()) {
        scalars.remove(rows.getString(1));
      }
    }
    if (!scalars.isEmpty()) {
      throw new SQLException("Missing authored combat power setting: " + scalars.iterator().next());
    }
  }

  private static void importCriticalRequirements(Connection connection, Statement statement, String text)
      throws Exception {
    var expected = new HashSet<Integer>();
    try (var insert = connection.prepareStatement(
        "INSERT OR IGNORE INTO stage_combat_power_critical_requirement VALUES(?,?,?)")) {
      var matcher = CRITICAL_REQUIREMENT.matcher(text);
      while (matcher.find()) {
        int level = Integer.parseInt(matcher.group(1));
        expected.add(level);
        insert.setInt(1, level);
        insert.setDouble(2, Double.parseDouble(matcher.group(2)));
        insert.setString(3, "RequiredValueTable.lua");
        insert.addBatch();
      }
      if (expected.isEmpty()) {
        throw new IllegalStateException("Missing critical curve");
      }
      insert.executeBatch();
    }
    try (var rows = statement.executeQuery("SELECT level FROM stage_combat_power_critical_requirement")) {
      while (rows.next()) {
        expected.remove(rows.getInt(1));
      }
    }
    if (!expected.isEmpty()) {
      throw new SQLException("Missing authored critical requirement level: " + expected.iterator().next());
    }
  }
}

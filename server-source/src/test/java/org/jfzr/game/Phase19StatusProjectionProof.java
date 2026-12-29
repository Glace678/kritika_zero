// 【职责】确认可选错误物品字段不会阻断同一件装备其他已知数值。
// 【输入】新建临时 SQLite 与自编装备，不读取玩家资料或发放物品。
// 【边界】核对原数值类型、金钱与所有者代码不变，未知字段不得贡献战斗能力。
// 【入口】运行 main 并指定一个新的临时数据库文件。
package org.jfzr.game;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentSnapshot;

public final class Phase19StatusProjectionProof {
  public static void main(String[] args) throws Exception {
    Path path = Path.of(args[0]);
    if (Files.exists(path)) {
      throw new IllegalArgumentException("new fixture required");
    }
    try (var db = new Database(path.toString())) {
      var stats = new HashMap<String, Double>();
      var types = Map.of("Armor", "Float", "Broken", "Float", "Flavor", "wstring", "AttackPower", "Float");
      var item = new EquipmentSnapshot.Item("HELMET", 1, 2, "Teaching", null, 0, 1, 1, "LOW", 1,
          1, Map.of("Armor", 6f, "Flavor", 50f, "Broken", Float.NaN),
          Map.of("UnknownBase", 1000f, "AttackPower", 4f), 1, 0, Map.of());
      new StatusItemProjection(db).apply(stats, Map.of(), types, item, 0);
      double armor = StatusItemProjection.effectiveItemStatus(db, item, 0, "Armor", 6f);
      double attack = StatusItemProjection.effectiveItemStatus(db, item, 0, "AttackPower", 4f);
      if (!stats.equals(Map.of("Armor", armor, "AttackPower", attack))) {
        throw new AssertionError("unsupported optional field changed the panel: " + stats);
      }
      System.out.println("Equipment: optional unknown/text/non-finite fields omitted; "
          + "independent real stats retained PASS");
      combatPower(db);
    }
  }

  private static void combatPower(Database db) throws Exception {
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, BaseStatusId TEXT)");
      sql.execute("INSERT INTO ClassInfo VALUES (1,'Fixture','Strength'),(2,'Fixture','Other'),(3,'NoPrimary',NULL)");
      sql.execute("CREATE TABLE stage_combat_power_setting(key TEXT PRIMARY KEY,value REAL NOT NULL,source TEXT NOT NULL)");
      sql.execute("CREATE TABLE stage_combat_power_critical_requirement(level INTEGER PRIMARY KEY,required_rating REAL NOT NULL,source TEXT NOT NULL)");
      sql.execute("INSERT INTO stage_combat_power_critical_requirement VALUES (1,10,'fixture')");
      sql.execute("""
          INSERT INTO stage_combat_power_setting VALUES
          ('percent',100,'fixture'),('attack_factor',1,'fixture'),('primary_step',10,'fixture'),
          ('primary_step_bonus',0.1,'fixture'),('primary_linear',0,'fixture'),
          ('critical_BaseProbability',0.1,'fixture'),('critical_DeltaPerValueDiff',0.2,'fixture'),
          ('critical_Min',0,'fixture'),('critical_Max',1,'fixture')
          """);
    }
    var power = new StageCombatPowerCalculator(db);
    var stats = Map.of("AttackPower", 100d, "AttackSpeed", 1d, "CriticalRating", 10d,
        "CriticalDamageRate", 1.5d, "Strength", 20d, "Other", 50d);
    assertPower(126f, power.calculate("Fixture", 1, stats));
    assertPower(105f, power.calculate("NoPrimary", 1, stats));
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("UPDATE stage_combat_power_setting SET value=2 WHERE key='attack_factor'");
    }
    assertPower(252f, power.calculate("Fixture", 1, stats));
    expectPowerFailure(power, "Unknown", 1, stats, "Unknown combat power class");
    expectPowerFailure(power, "Fixture", 2, stats, "Missing critical rating requirement for level2");
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("DELETE FROM stage_combat_power_setting");
    }
    expectPowerFailure(power, "Fixture", 1, stats, "Missing combat power settingpercent");
    System.out.println("Combat power: class ordering, null primary, fresh catalogue and missing rules PASS");
  }

  private static void assertPower(float expected, float actual) {
    if (Float.floatToIntBits(expected) != Float.floatToIntBits(actual)) {
      throw new AssertionError("combat power changed: " + expected + " vs " + actual);
    }
  }

  private static void expectPowerFailure(StageCombatPowerCalculator power, String role, int level,
      Map<String, Double> stats, String details) {
    try {
      power.calculate(role, level, stats);
    } catch (IllegalStateException expected) {
      if (expected.getCause() != null && details.equals(expected.getCause().getMessage())) {
        return;
      }
      throw expected;
    }
    throw new AssertionError("Missing authored combat rule did not fail: " + details);
  }

}

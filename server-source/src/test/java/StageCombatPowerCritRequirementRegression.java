// 【模块职责】验证暴击需求查询对 SQLite 数值存储类型与有限正值的统一过滤契约。
// 【上游入口与下游输出】独立运行于隔离临时 SQLite 库，直接验证 StageCombatPowerCalculator 的精确与最近邻查询。
// 【线程模型与不变量】单线程隔离执行，不接触真实存档，退出前清理临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】使用 javac --release 21 编译并执行 main，断言失败即抛 AssertionError。

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Comparator;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.game.StageCombatPowerCalculator;

public final class StageCombatPowerCritRequirementRegression {
  private static final double EXPECTED_VALID_POWER = 2000.0;

  private StageCombatPowerCritRequirementRegression() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("crit-req-sqlite-filter-");
    try {
      testValidNumericBaseline(tempDir);
      testCorruptedRowsDoNotTruncateNearestLookup(tempDir);
      testAllCorruptedTableFallsBackToMissing(tempDir);
      testStrictTextStorageClassRejected(tempDir);
      System.out.println("ALL PASS: StageCombatPowerCritRequirementRegression");
    } finally {
      deleteTree(tempDir);
    }
  }

  private static void testValidNumericBaseline(Path tempDir) throws Exception {
    Map<String, Double> stats = baselineStats();
    try (Database db = new Database(tempDir.resolve("valid-baseline.db").toString())) {
      seedBaseTables(db);
      exec(
          db,
          "CREATE TABLE stage_combat_power_critical_requirement("
              + "level INTEGER PRIMARY KEY, required_rating REAL NOT NULL, source TEXT NOT NULL)");
      exec(
          db,
          "INSERT INTO stage_combat_power_critical_requirement VALUES"
              + "(68, 2150, 'int-row'),"
              + "(69, 2150.0, 'real-row'),"
              + "(70, '2150.0', 'numeric-text-on-real-affinity'),"
              + "(71, 4.9e-324, 'double-min-value'),"
              + "(72, 1.7976931348623157e308, 'double-max-value')");

      var calc = new StageCombatPowerCalculator(db);
      for (int level : new int[] {68, 69, 70}) {
        var breakdown = calc.calculateBreakdown("WARRIOR", level, stats);
        check(!breakdown.usedFallback(), "level=" + level + " must not use fallback");
        float power = calc.calculateAuthoritative("WARRIOR", level, stats);
        checkApprox(power, EXPECTED_VALID_POWER, "level=" + level + " authoritative power");
      }

      var minBreakdown = calc.calculateBreakdown("WARRIOR", 71, stats);
      check(!minBreakdown.usedFallback(), "Double.MIN_VALUE row must match exactly");
      float minPower = calc.calculateAuthoritative("WARRIOR", 71, stats);
      checkApprox(minPower, 7000.0, "Double.MIN_VALUE authoritative power");

      var maxBreakdown = calc.calculateBreakdown("WARRIOR", 72, stats);
      check(!maxBreakdown.usedFallback(), "Double.MAX_VALUE row must match exactly");
      float maxPower = calc.calculateAuthoritative("WARRIOR", 72, stats);
      checkApprox(maxPower, 1000.0, "Double.MAX_VALUE authoritative power");
    }
    System.out.println("PASS: valid numeric baseline (INTEGER/REAL/REAL-affinity/extremes)");
  }

  private static void testCorruptedRowsDoNotTruncateNearestLookup(Path tempDir) throws Exception {
    String[][] cases =
        new String[][] {
          {"corrupted-text", "'corrupted_text'"},
          {"pos-infinity", "9e999"},
          {"neg-infinity", "-9e999"},
          {"numeric-prefix-text", "'500abc'"},
          {"blob-value", "X'353030'"},
          {"zero-value", "0.0"},
          {"negative-value", "-10.0"},
          {"null-value", "NULL"}
        };
    Map<String, Double> stats = baselineStats();
    for (String[] testCase : cases) {
      String label = testCase[0];
      String sqlLiteral = testCase[1];
      verifyDirtyRowSkipped(tempDir, label, sqlLiteral, stats);
    }
    System.out.println("PASS: corrupted rows isolated without truncating nearest lookup");
  }

  private static void verifyDirtyRowSkipped(
      Path tempDir, String label, String sqlLiteral, Map<String, Double> stats) throws Exception {
    try (Database db = new Database(tempDir.resolve("dirty-" + label + ".db").toString())) {
      seedBaseTables(db);
      exec(
          db,
          "CREATE TABLE stage_combat_power_critical_requirement("
              + "level INTEGER PRIMARY KEY, required_rating REAL, source TEXT NOT NULL)");
      exec(
          db,
          "INSERT INTO stage_combat_power_critical_requirement VALUES"
              + "(69, 2150.0, 'valid-69'),"
              + "(70, "
              + sqlLiteral
              + ", 'dirty-70')");

      var calc = new StageCombatPowerCalculator(db);
      for (int queryLevel : new int[] {70, 71}) {
        var breakdown = calc.calculateBreakdown("WARRIOR", queryLevel, stats);
        check(
            breakdown.usedFallback(),
            label + " lv=" + queryLevel + " must report usedFallback=true");
        checkApprox(
            breakdown.totalCombatPower(),
            EXPECTED_VALID_POWER,
            label + " lv=" + queryLevel + " must hit valid lv=69");
        expectIllegalState(
            () -> calc.calculateAuthoritative("WARRIOR", queryLevel, stats),
            "nearest_critical_requirement:level=" + queryLevel,
            label + " lv=" + queryLevel + " calculateAuthoritative");
      }
    }
  }

  private static void testAllCorruptedTableFallsBackToMissing(Path tempDir) throws Exception {
    Map<String, Double> stats = baselineStats();
    try (Database db = new Database(tempDir.resolve("all-dirty.db").toString())) {
      seedBaseTables(db);
      exec(
          db,
          "CREATE TABLE stage_combat_power_critical_requirement("
              + "level INTEGER PRIMARY KEY, required_rating REAL NOT NULL, source TEXT NOT NULL)");
      exec(
          db,
          "INSERT INTO stage_combat_power_critical_requirement VALUES"
              + "(69, 'corrupted_text', 'dirty-text'),"
              + "(70, 9e999, 'dirty-pos-inf'),"
              + "(71, '500abc', 'dirty-prefix')");

      var calc = new StageCombatPowerCalculator(db);
      var breakdown = calc.calculateBreakdown("WARRIOR", 70, stats);
      check(breakdown.usedFallback(), "all-corrupted table must report usedFallback=true");
      expectIllegalState(
          () -> calc.calculateAuthoritative("WARRIOR", 70, stats),
          "missing_critical_requirement:level=70",
          "all-corrupted table must report missing_critical_requirement:level=70");
    }
    System.out.println("PASS: all-corrupted table falls back to missing_critical_requirement");
  }

  private static void testStrictTextStorageClassRejected(Path tempDir) throws Exception {
    Map<String, Double> stats = baselineStats();
    try (Database db = new Database(tempDir.resolve("text-affinity.db").toString())) {
      seedBaseTables(db);
      exec(
          db,
          "CREATE TABLE stage_combat_power_critical_requirement("
              + "level INTEGER PRIMARY KEY, required_rating TEXT NOT NULL, source TEXT NOT NULL)");
      exec(
          db,
          "INSERT INTO stage_combat_power_critical_requirement VALUES"
              + "(70, '2150.0', 'strict-text-row')");

      var calc = new StageCombatPowerCalculator(db);
      for (int queryLevel : new int[] {70, 71}) {
        var breakdown = calc.calculateBreakdown("WARRIOR", queryLevel, stats);
        check(
            breakdown.usedFallback(),
            "TEXT storage class lv=" + queryLevel + " must be rejected");
        expectIllegalState(
            () -> calc.calculateAuthoritative("WARRIOR", queryLevel, stats),
            "missing_critical_requirement:level=" + queryLevel,
            "TEXT storage class lv=" + queryLevel + " must not parse string");
      }
    }
    System.out.println("PASS: strict TEXT storage class rejected for exact and nearest queries");
  }

  private static Map<String, Double> baselineStats() {
    return Map.of(
        "AttackPower", 1000.0,
        "Strength", 0.0,
        "AttackSpeed", 1.0,
        "CriticalRating", 2150.0,
        "CriticalBonusRate", 0.0,
        "CriticalDamageRate", 2.0,
        "CriticalDamageRatePlusToMonster", 0.0,
        "DamagePlusRate", 0.0);
  }

  private static void seedBaseTables(Database db) throws Exception {
    exec(
        db,
        "CREATE TABLE stage_combat_power_setting(key TEXT PRIMARY KEY, value REAL NOT NULL)");
    exec(
        db,
        "INSERT INTO stage_combat_power_setting VALUES"
            + "('percent',100.0),('primary_step',20.0),('primary_linear',0.0005),"
            + "('primary_step_bonus',0.03),('attack_factor',1.0),"
            + "('critical_BaseProbability',1.0),('critical_DeltaPerValueDiff',1.0),"
            + "('critical_Min',0.0),('critical_Max',6.0)");
    exec(db, "CREATE TABLE ClassInfo(row_id INT, Id TEXT, BaseStatusId TEXT)");
    exec(db, "INSERT INTO ClassInfo VALUES(1, 'WARRIOR', 'Strength')");
  }

  private static void expectIllegalState(Runnable action, String expectedToken, String context) {
    try {
      action.run();
      throw new AssertionError(context + ": expected IllegalStateException");
    } catch (IllegalStateException expected) {
      String msg = expected.getMessage();
      check(
          msg != null && msg.contains(expectedToken),
          context + ": expected message containing '" + expectedToken + "', got: " + msg);
    }
  }

  private static void checkApprox(double actual, double expected, String context) {
    check(
        Math.abs(actual - expected) < 0.01,
        context + ": expected " + expected + ", got " + actual);
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteTree(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}

// 【模块职责】验证掉落、经验、评分与账本四模块的数值边界、空值、溢出与文件安全守卫。
// 【上游入口与下游输出】独立运行于内存 SQLite 与临时目录；不触碰线上数据库或外部私有资源。
// 【线程模型与不变量】单线程顺序执行；每项边界测试后清理临时文件并验证异常契约。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整平衡守卫阈值或异常类型后需同步更新并重跑本回归。

package org.jfzr.balance;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.SplittableRandom;

/** Targeted regression for SoloLootPolicy, SoloProgressionPolicy, RunMetrics, and StageLedger. */
public final class LootProgressionMetricsGuardsRegression {
  private LootProgressionMetricsGuardsRegression() {}

  public static void main(String[] args) throws Exception {
    verifySoloLootPolicyGuards();
    verifySoloProgressionPolicyGuards();
    verifyRunMetricsGuards();
    verifyStageLedgerGuards();
    System.out.println("PASS: SoloLootPolicy, SoloProgressionPolicy, RunMetrics, StageLedger guards");
  }

  private static void verifySoloLootPolicyGuards() throws Exception {
    try (var db = DriverManager.getConnection("jdbc:sqlite::memory:")) {
      initLootSchema(db);
      verifyLootRollStatsRejection(db, "ATK", null, 10.0);
      verifyLootRollStatsRejection(db, "ATK", 10.0, null);
      verifyLootRollStatsRejection(db, "DEF", -5.0, 10.0);
      verifyLootRollStatsRejection(db, "   ", 1.0, 10.0);
      verifyLootRollStatsValid(db);

      var rng = new SplittableRandom(42L);
      var ticket = SoloLootPolicy.ticket(rng, WorldTuning.DEFAULT, 3, 4, Integer.MAX_VALUE, true);
      require(ticket.guaranteed(), "expected guaranteed boss ticket at MAX_VALUE misses");
      require(SoloLootPolicy.premium(ticket.grade()), "expected premium grade for guaranteed ticket");

      SoloLootPolicy.record(db, 101L, Integer.MAX_VALUE, false, 10);
      require(SoloLootPolicy.misses(db, 101L) == 9, "expected saturated pity misses == 9");
      SoloLootPolicy.record(db, 101L, 9, true, 10);
      require(SoloLootPolicy.misses(db, 101L) == 0, "expected pity reset to 0 on success");
      expectThrows(
          IllegalArgumentException.class,
          () -> SoloLootPolicy.record(db, 101L, 0, false, 0),
          "expected IllegalArgumentException for non-positive ceiling");
    }
  }

  private static void initLootSchema(Connection db) throws SQLException {
    try (var stmt = db.createStatement()) {
      stmt.execute(
          "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ItemLevel TEXT,"
              + " EquipInfo_EquipCategory TEXT, EquipInfo_LimitLevel TEXT,"
              + " StatusCondition_key TEXT, src_file TEXT)");
      stmt.execute(
          "INSERT INTO ItemInfo VALUES(1,'TPL_1','10','SWORD','(1, 70)',NULL,"
              + "'Item/Equipment_Random.xml')");
      stmt.execute("CREATE TABLE class_equip_category(class_type TEXT, category TEXT)");
      stmt.execute("INSERT INTO class_equip_category VALUES('1','SWORD')");
      stmt.execute(
          "CREATE TABLE ItemGrade(Id TEXT, BonusItemLevel TEXT, src_file TEXT)");
      stmt.execute("INSERT INTO ItemGrade VALUES('LEGENDARY','0','Item/ItemGrade.xml')");
      stmt.execute(
          "CREATE TABLE stage_settlement_template_status("
              + "item_id TEXT, status_key TEXT, weight REAL)");
      stmt.execute(
          "CREATE TABLE equipment_level_status(status_key TEXT, level INTEGER, factor REAL)");
      stmt.execute(
          "CREATE TABLE solo_loot_pity("
              + "character_id INTEGER PRIMARY KEY, misses INTEGER NOT NULL CHECK(misses>=0))");
    }
  }

  private static void verifyLootRollStatsRejection(
      Connection db, String key, Double weight, Double factor) throws SQLException {
    seedRollStatRow(db, key, weight, factor);
    var policy = new SoloLootPolicy();
    var ticket = new SoloLootPolicy.Ticket("LEGENDARY", true, false);
    var gear = policy.pick(db, new SoloLootPolicy.Owner(10, 1), 10, ticket, new SplittableRandom(7));
    require(gear == null, "expected null gear for dirty stat row: " + key + "/" + weight + "/" + factor);
  }

  private static void verifyLootRollStatsValid(Connection db) throws SQLException {
    seedRollStatRow(db, "ATK", 2.5, 10.0);
    var policy = new SoloLootPolicy();
    var ticket = new SoloLootPolicy.Ticket("LEGENDARY", true, false);
    var gear = policy.pick(db, new SoloLootPolicy.Owner(10, 1), 10, ticket, new SplittableRandom(7));
    require(gear != null && Double.valueOf(25.0).equals(gear.stats().get("ATK")),
        "expected valid gear with ATK=25.0");
  }

  private static void seedRollStatRow(Connection db, String key, Double weight, Double factor)
      throws SQLException {
    try (var stmt = db.createStatement()) {
      stmt.execute("DELETE FROM stage_settlement_template_status");
      stmt.execute("DELETE FROM equipment_level_status");
    }
    try (var ins =
        db.prepareStatement(
            "INSERT INTO stage_settlement_template_status(item_id,status_key,weight) VALUES('TPL_1',?,?)")) {
      ins.setString(1, key);
      if (weight == null) {
        ins.setNull(2, java.sql.Types.DOUBLE);
      } else {
        ins.setDouble(2, weight);
      }
      ins.executeUpdate();
    }
    if (factor != null) {
      try (var ins =
          db.prepareStatement(
              "INSERT INTO equipment_level_status(status_key,level,factor) VALUES(?,10,?)")) {
        ins.setString(1, key);
        ins.setDouble(2, factor);
        ins.executeUpdate();
      }
    }
  }

  private static void verifySoloProgressionPolicyGuards() throws Exception {
    expectThrows(
        IllegalArgumentException.class,
        () -> SoloProgressionPolicy.kill(100L, 10000L, 10, 10, 70, 0, WorldTuning.DEFAULT),
        "expected IllegalArgumentException for global=0");
    expectThrows(
        IllegalArgumentException.class,
        () -> SoloProgressionPolicy.kill(100L, 10000L, 10, 10, 70, -1, WorldTuning.DEFAULT),
        "expected IllegalArgumentException for global=-1");
    expectThrows(
        IllegalArgumentException.class,
        () -> SoloProgressionPolicy.kill(100L, 10000L, 10, 10, 70, 1, null),
        "expected IllegalArgumentException for null WorldTuning");

    try (var db = DriverManager.getConnection("jdbc:sqlite::memory:")) {
      initProgressionSchema(db);
      verifyMaxLevelParsing(db);
      verifyDueOnKillOverflow(db);
    }
  }

  private static void initProgressionSchema(Connection db) throws SQLException {
    try (var stmt = db.createStatement()) {
      stmt.execute("CREATE TABLE gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
      stmt.execute("CREATE TABLE character_exp_curve(level INTEGER PRIMARY KEY, required_exp INTEGER)");
      stmt.execute(
          "CREATE TABLE character_exp_event("
              + "character_id INTEGER, source TEXT, event_key TEXT)");
      stmt.execute(
          "CREATE TABLE quest_rule_definition(quest_id TEXT PRIMARY KEY, category TEXT, level INTEGER)");
    }
    SoloProgressionPolicy.init(db, true);
  }

  private static void verifyMaxLevelParsing(Connection db) throws SQLException {
    setSetting(db, "progression.max_level", "corrupted_text");
    expectThrows(
        SQLException.class,
        () -> SoloProgressionPolicy.maxLevel(db),
        "expected SQLException for corrupted_text max_level");

    setSetting(db, "progression.max_level", "0");
    expectThrows(
        SQLException.class,
        () -> SoloProgressionPolicy.maxLevel(db),
        "expected SQLException for zero max_level");

    setSetting(db, "progression.max_level", " 70 ");
    require(SoloProgressionPolicy.maxLevel(db) == 70, "expected trimmed max_level == 70");
  }

  private static void verifyDueOnKillOverflow(Connection db) throws Exception {
    setSetting(db, "progression.max_level", "70");
    setSetting(db, "progression.experience_multiplier", "1");
    try (var stmt = db.createStatement()) {
      stmt.execute("INSERT INTO character_exp_curve VALUES(10, " + (Long.MAX_VALUE / 2L) + ")");
      stmt.execute("INSERT INTO quest_rule_definition VALUES('Q1', 'MAIN', 10)");
      stmt.execute("INSERT INTO character_exp_event VALUES(7, 'quest', 'quest:Q1:done')");
    }
    expectThrows(
        ArithmeticException.class,
        () -> SoloProgressionPolicy.dueOnKill(db, 7L, 10, 10, 100L, WorldTuning.DEFAULT),
        "expected ArithmeticException on dueOnKill quest bonus multiplication overflow");
  }

  private static void setSetting(Connection db, String key, String value) throws SQLException {
    try (var stmt =
        db.prepareStatement(
            "INSERT INTO gameplay_setting(key,value) VALUES(?,?)"
                + " ON CONFLICT(key) DO UPDATE SET value=excluded.value")) {
      stmt.setString(1, key);
      stmt.setString(2, value);
      stmt.executeUpdate();
    }
  }

  private static void verifyRunMetricsGuards() throws Exception {
    expectThrows(
        IllegalArgumentException.class,
        () -> new RunMetrics.Weights(1e20, 1.0),
        "expected IllegalArgumentException for oversized weight");
    expectThrows(
        IllegalArgumentException.class,
        () -> new RunMetrics.Weights(1.0, RunMetrics.Weights.MAX_WEIGHT + 1.0),
        "expected IllegalArgumentException for simultaneous > MAX_WEIGHT");

    verifyRunMetricsFileGuards();
    verifyRunMetricsSnapshotSaturation();
  }

  private static void verifyRunMetricsFileGuards() throws Exception {
    Path tempRoot = Files.createTempDirectory("run-metrics-guards-");
    try {
      Path formulaDir = tempRoot.resolve("Common/Script/Formula");
      Files.createDirectories(formulaDir);
      Path validScript = tempRoot.resolve("real_score.lua");
      String lua =
          "function CalculateScore(avgChainkill, avgMultikill)\n"
              + "  return avgChainkill * 0.2 + avgMultikill * 0.3\n"
              + "end\n";
      Files.writeString(validScript, lua, StandardCharsets.ISO_8859_1);

      Path formulaFile = formulaDir.resolve("ScoreFomula.lua");
      Files.createSymbolicLink(formulaFile, validScript);
      expectThrows(
          IllegalStateException.class,
          () -> RunMetrics.Weights.load(tempRoot),
          "expected IllegalStateException for symlink ScoreFomula.lua");

      Files.delete(formulaFile);
      String oversized = lua + " ".repeat(65 * 1024);
      Files.writeString(formulaFile, oversized, StandardCharsets.ISO_8859_1);
      expectThrows(
          IllegalStateException.class,
          () -> RunMetrics.Weights.load(tempRoot),
          "expected IllegalStateException for oversized ScoreFomula.lua");

      Files.writeString(formulaFile, lua, StandardCharsets.ISO_8859_1);
      var loaded = RunMetrics.Weights.load(tempRoot);
      require(loaded.chain() == 0.2 && loaded.simultaneous() == 0.3,
          "expected valid lua weights 0.2 / 0.3");
    } finally {
      deleteRecursively(tempRoot);
    }
  }

  private static void verifyRunMetricsSnapshotSaturation() {
    var metrics = new RunMetrics();
    long now = 1_000_000L;
    for (int i = 0; i < 200; i++) {
      metrics.kill(now + i * 1_000_000L);
    }
    var weights = new RunMetrics.Weights(RunMetrics.Weights.MAX_WEIGHT, RunMetrics.Weights.MAX_WEIGHT);
    var snapshot = metrics.snapshot(weights, 1_000L, 3);
    require(snapshot.score() > 0 && "SSS".equals(snapshot.tier()),
        "expected positive SSS snapshot for high score and difficulty, got " + snapshot);
  }

  private static void verifyStageLedgerGuards() {
    require(StageLedger.net(1000L, " 0.25 ") == 1250L, "expected trimmed net bonus == 1250");
    require(StageLedger.net(1000L, "   ") == 1000L, "expected blank rate == base");
    expectThrows(
        IllegalArgumentException.class,
        () -> StageLedger.net(1000L, "1000"),
        "expected IllegalArgumentException for rate=1000");
    expectThrows(
        IllegalArgumentException.class,
        () -> StageLedger.net(1000L, "-2.0"),
        "expected IllegalArgumentException for rate=-2.0");
  }

  private static void deleteRecursively(Path root) throws Exception {
    try (var stream = Files.walk(root)) {
      var paths = stream.sorted((a, b) -> b.compareTo(a)).toList();
      for (Path path : paths) {
        Files.deleteIfExists(path);
      }
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void expectThrows(
      Class<? extends Throwable> expected, ThrowingRunnable action, String message) {
    try {
      action.run();
    } catch (Throwable ex) {
      if (expected.isInstance(ex)) {
        return;
      }
      throw new AssertionError(message + " (got " + ex + ")", ex);
    }
    throw new AssertionError(message + " (no exception thrown)");
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}

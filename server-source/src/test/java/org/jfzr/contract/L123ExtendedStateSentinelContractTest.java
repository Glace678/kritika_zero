/* 【模块职责】L123 扩展状态不变量哨兵正反样本与缺表边界契约测试，验证角色成长、技能等级与团本战利品 5 条规则及既有哨兵委托。
 * 【上游入口与下游输出】独立 main 入口在临时 SQLite 库执行完整启动迁移并驱动 L123ExtendedStateInvariantSentinel；全绿打印汇总，失败抛 AssertionError。
 * 【线程模型与不变量】每次用例使用隔离临时 SQLite 库，零修改生产代码与真实存档；覆盖空表通过、正样本通过、5 类负样本单项与合并拦截及缺表严格/非严格边界。
 * 【安全修改指南（供人类与轻量 AI 阅读）】经 build.py 编译主类后使用 JDK 21 javac+java 运行本测试；新增扩展规则时同步补齐对应负向注入断言。
 */

package org.jfzr.contract;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;
import java.util.Set;
import org.jfzr.balance.SoloBalance;
import org.jfzr.balance.SoloQuality;
import org.jfzr.contract.L123ExtendedStateInvariantSentinel.Report;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.FeatureSchema;
import org.jfzr.pvp.RaidInstanceService;

public final class L123ExtendedStateSentinelContractTest {
  private static final long ACCOUNT_ID = 1L;
  private static final long CHAR_ID = 101L;
  private static final double MAX_SENTINEL_MS = 100.0;

  @FunctionalInterface
  private interface FaultInjector {
    void inject(Database db) throws Exception;
  }

  private L123ExtendedStateSentinelContractTest() {}

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("l123-ext-state-sentinel-");
    String resRoot = resolveResourceRoot();
    try {
      verifyEmptyTablesPass(workDir.resolve("empty.db"), resRoot);
      verifyPositiveValidRecordsPass(workDir.resolve("positive.db"), resRoot);
      int individualNegatives = verifyFiveIndividualNegatives(workDir, resRoot);
      verifyCombinedFiveFaults(workDir.resolve("combined-neg.db"), resRoot);
      verifyBaseSentinelDelegation(workDir.resolve("base-delegation.db"), resRoot);
      verifyMissingRaidTableModes(workDir.resolve("schema-only.db"));
      System.out.printf(
          "PASS L123ExtendedStateSentinelContractTest individualNegatives=%d combined=5%n",
          individualNegatives);
    } finally {
      cleanupDirectory(workDir);
    }
  }

  private static void verifyEmptyTablesPass(Path dbPath, String resRoot) throws Exception {
    try (Database db = openMigratedDb(dbPath, resRoot)) {
      Report report = L123ExtendedStateInvariantSentinel.assertAll(db);
      require(report.ok(), "empty migrated DB must pass");
      require(report.skippedTables().isEmpty(), "expected no skipped tables: " + report.skippedTables());
      require(report.elapsedMs() < MAX_SENTINEL_MS, "sentinel too slow: " + report.elapsedMs());
      System.out.printf(
          "PASS [EmptyTables] tables=%d skipped=%d elapsed=%.2fms%n",
          report.scannedTables(), report.skippedTables().size(), report.elapsedMs());
    }
  }

  private static void verifyPositiveValidRecordsPass(Path dbPath, String resRoot) throws Exception {
    try (Database db = openMigratedDb(dbPath, resRoot)) {
      seedValidRecords(db);
      Report dbReport = L123ExtendedStateInvariantSentinel.assertAll(db);
      require(dbReport.ok(), "valid records must pass Database inspect");
      require(dbReport.skippedTables().isEmpty(), "no tables should be skipped");
      try (Connection conn = db.open()) {
        Report connReport = L123ExtendedStateInvariantSentinel.assertAll(conn);
        require(connReport.ok(), "valid records must pass Connection inspect");
        require(connReport.skippedTables().isEmpty(), "no tables should be skipped on Connection");
      }
      System.out.printf(
          "PASS [PositiveValidRecords] tables=%d elapsed=%.2fms%n",
          dbReport.scannedTables(), dbReport.elapsedMs());
    }
  }

  private static int verifyFiveIndividualNegatives(Path workDir, String resRoot) throws Exception {
    int count = 0;
    count += verifySingleNegative(
        workDir.resolve("neg-char-level.db"),
        resRoot,
        "Neg1-CharacterLevelZero",
        db -> execSql(db, "UPDATE game_character SET level = 0 WHERE id = ?", CHAR_ID),
        "INVALID_CHARACTER_LEVEL",
        "table=game_character",
        "owner=" + CHAR_ID,
        "level=0");
    count += verifySingleNegative(
        workDir.resolve("neg-char-exp.db"),
        resRoot,
        "Neg2-CharacterExpNegative",
        db -> execSql(db, "UPDATE game_character SET exp = -1 WHERE id = ?", CHAR_ID),
        "NEGATIVE_CHARACTER_EXP",
        "table=game_character",
        "owner=" + CHAR_ID,
        "exp=-1");
    count += verifySingleNegative(
        workDir.resolve("neg-skill-level.db"),
        resRoot,
        "Neg3-SkillLevelZero",
        db -> execSql(db, "UPDATE character_skill SET level = 0 WHERE character_id = ?", CHAR_ID),
        "INVALID_SKILL_LEVEL",
        "table=character_skill",
        "owner=" + CHAR_ID,
        "level=0");
    count += verifySingleNegative(
        workDir.resolve("neg-raid-gold.db"),
        resRoot,
        "Neg4-RaidGoldRewardNegative",
        db -> execSql(db, "UPDATE raid_loot_log SET gold_reward = -5 WHERE character_id = ?", CHAR_ID),
        "NEGATIVE_RAID_GOLD_REWARD",
        "table=raid_loot_log",
        "owner=" + CHAR_ID,
        "gold_reward=-5");
    count += verifySingleNegative(
        workDir.resolve("neg-raid-dia.db"),
        resRoot,
        "Neg5-RaidDiaRewardNegative",
        db -> execSql(db, "UPDATE raid_loot_log SET dia_reward = -1 WHERE character_id = ?", CHAR_ID),
        "NEGATIVE_RAID_DIA_REWARD",
        "table=raid_loot_log",
        "owner=" + CHAR_ID,
        "dia_reward=-1");
    return count;
  }

  private static int verifySingleNegative(
      Path dbPath, String resRoot, String label, FaultInjector injector, String... expectedTokens)
      throws Exception {
    try (Database db = openMigratedDb(dbPath, resRoot)) {
      seedValidRecords(db);
      injector.inject(db);
      Report report = L123ExtendedStateInvariantSentinel.inspect(db);
      require(
          report.violations().size() == 1,
          label + " expected exactly 1 violation, got " + report.violations());
      try {
        L123ExtendedStateInvariantSentinel.assertAll(db);
        throw new AssertionError(label + ": expected assertAll to reject violation");
      } catch (AssertionError expected) {
        String msg = expected.getMessage();
        for (String token : expectedTokens) {
          require(msg != null && msg.contains(token), label + " missing [" + token + "] in: " + msg);
        }
        System.out.printf("PASS [%s] intercepted expected violation%n", label);
        return 1;
      }
    }
  }

  private static void verifyCombinedFiveFaults(Path dbPath, String resRoot) throws Exception {
    try (Database db = openMigratedDb(dbPath, resRoot)) {
      seedValidRecords(db);
      execSql(db, "UPDATE game_character SET level = 0, exp = -1 WHERE id = ?", CHAR_ID);
      execSql(db, "UPDATE character_skill SET level = 0 WHERE character_id = ?", CHAR_ID);
      execSql(
          db,
          "UPDATE raid_loot_log SET gold_reward = -5, dia_reward = -1 WHERE character_id = ?",
          CHAR_ID);

      L123InvariantSentinel.Report baseOnly = L123InvariantSentinel.inspect(db);
      require(
          baseOnly.ok() && baseOnly.violations().isEmpty(),
          "baseline sentinel unexpectedly flagged extended faults: " + baseOnly.violations());

      Report extended = L123ExtendedStateInvariantSentinel.inspect(db);
      require(!extended.ok(), "extended sentinel must fail on combined 5 faults");
      require(
          extended.violations().size() == 5,
          "expected exactly 5 violations, got " + extended.violations().size()
              + ": " + extended.violations());
      String rendered = formatViolations(extended);
      require(rendered.contains("level=0"), "missing level=0 in " + rendered);
      require(rendered.contains("exp=-1"), "missing exp=-1 in " + rendered);
      require(rendered.contains("INVALID_SKILL_LEVEL"), "missing INVALID_SKILL_LEVEL in " + rendered);
      require(rendered.contains("gold_reward=-5"), "missing gold_reward=-5 in " + rendered);
      require(rendered.contains("dia_reward=-1"), "missing dia_reward=-1 in " + rendered);
      System.out.println("PASS [CombinedFiveFaults] captured all 5 violations (baseline had 0)");
    }
  }

  private static void verifyBaseSentinelDelegation(Path dbPath, String resRoot) throws Exception {
    try (Database db = openMigratedDb(dbPath, resRoot)) {
      seedValidRecords(db);
      execSql(db, "UPDATE game_character SET gold = -99 WHERE id = ?", CHAR_ID);
      Report report = L123ExtendedStateInvariantSentinel.inspect(db);
      require(!report.ok(), "delegated base currency fault must fail");
      require(
          report.violations().size() == 1
              && "NEGATIVE_CURRENCY".equals(report.violations().get(0).kind()),
          "expected delegated NEGATIVE_CURRENCY, got " + report.violations());
      System.out.println("PASS [BaseDelegation] preserved L123InvariantSentinel currency check");
    }
  }

  private static void verifyMissingRaidTableModes(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      db.applySchema();
      Set<String> required = L123ExtendedStateInvariantSentinel.DEFAULT_REQUIRED_TABLES;

      Report strictReport = L123ExtendedStateInvariantSentinel.inspect(db, required, true);
      require(!strictReport.ok(), "strict mode must reject missing raid_loot_log");
      require(
          strictReport.violations().size() == 1
              && "MISSING_REQUIRED_TABLE".equals(strictReport.violations().get(0).kind())
              && "raid_loot_log".equals(strictReport.violations().get(0).table()),
          "strict mode expected MISSING_REQUIRED_TABLE for raid_loot_log, got "
              + strictReport.violations());
      try {
        L123ExtendedStateInvariantSentinel.assertAll(db, required, true);
        throw new AssertionError("strict assertAll must throw when raid_loot_log is missing");
      } catch (AssertionError expected) {
        require(
            expected.getMessage() != null && expected.getMessage().contains("raid_loot_log"),
            "missing table name in strict AssertionError: " + expected.getMessage());
      }

      Report lenientReport = L123ExtendedStateInvariantSentinel.inspect(db, required, false);
      require(lenientReport.ok(), "non-strict mode should pass when no data violations exist");
      require(
          lenientReport.skippedTables().contains("raid_loot_log"),
          "non-strict mode must explicitly record raid_loot_log in skippedTables: "
              + lenientReport.skippedTables());
      System.out.println("PASS [MissingRaidTableModes] strict=fail non-strict=explicit-skip");
    }
  }

  private static Database openMigratedDb(Path dbPath, String resRoot) throws SQLException {
    Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()));
    try {
      db.applySchema();
      SoloQuality.activate(db);
      EquipmentMigration.apply(db, resRoot);
      ensureGameplayPrerequisiteTables(db);
      FeatureSchema.apply(db, resRoot);
      RaidInstanceService.configureEntryRequirement(new P12WaveStateDao(db), "RgRd01", 60, 10000L);
      return db;
    } catch (RuntimeException | Error failure) {
      db.close();
      throw failure;
    }
  }

  private static void ensureGameplayPrerequisiteTables(Database db) throws SQLException {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS character_fatigue(character_id INTEGER PRIMARY KEY,"
              + "business_day TEXT NOT NULL,base_spent INTEGER NOT NULL DEFAULT 0"
              + " CHECK(base_spent>=0),membership_spent INTEGER NOT NULL DEFAULT 0"
              + " CHECK(membership_spent>=0))");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER NOT NULL,"
              + "quest_id TEXT NOT NULL,status_key TEXT NOT NULL,value REAL NOT NULL DEFAULT 0,"
              + "PRIMARY KEY(character_id,quest_id,status_key))");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS game_guild(id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "name TEXT NOT NULL UNIQUE,level INTEGER NOT NULL DEFAULT 1,"
              + "novice INTEGER NOT NULL DEFAULT 0)");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS guild_member(guild_id INTEGER NOT NULL,"
              + "character_id INTEGER NOT NULL,PRIMARY KEY(guild_id,character_id))");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS CashOptionTable(row_id INTEGER PRIMARY KEY,"
              + "Id TEXT,CashOptionId TEXT,Item_row_id INTEGER)");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY,"
              + "Id TEXT,Name_cn TEXT,Grade TEXT,EquipInfo_EquipPart TEXT,src_file TEXT)");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS ItemPackageInfo(row_id INTEGER PRIMARY KEY,Id TEXT)");
    }
  }

  private static void seedValidRecords(Database db) throws SQLException {
    execSql(
        db,
        "INSERT INTO account(id, login, cash_point) VALUES(?, 'extHero', 1000)",
        ACCOUNT_ID);
    execSql(
        db,
        "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, exp, gold, dia) "
            + "VALUES(?, ?, 0, 'ExtHero', 11, 60, 12345, 50000, 200)",
        CHAR_ID,
        ACCOUNT_ID);
    execSql(
        db,
        "INSERT INTO character_skill(character_id, skill_id, level, source) "
            + "VALUES(?, 'WARRIOR_SLASH_01', 5, 'learned')",
        CHAR_ID);
    execSql(
        db,
        "INSERT INTO raid_loot_log(raid_serial, region_id, week_key, character_id, "
            + "gold_reward, dia_reward, item_id, granted_at) "
            + "VALUES(1, 'RgRd01', '2026-W01', ?, 2000, 50, 'BossCore', 1700000000)",
        CHAR_ID);
  }

  private static String resolveResourceRoot() {
    Path local = Path.of("resource-minimal").toAbsolutePath();
    if (Files.isDirectory(local)) {
      return local.toString();
    }
    Path parent = Path.of("../resource-minimal").toAbsolutePath().normalize();
    return Files.isDirectory(parent) ? parent.toString() : null;
  }

  private static String formatViolations(Report report) {
    StringBuilder sb = new StringBuilder();
    for (L123InvariantSentinel.Violation v : report.violations()) {
      sb.append(v.format()).append('\n');
    }
    return sb.toString();
  }

  private static void execSql(Database db, String sql, Object... args) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      ps.executeUpdate();
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void cleanupDirectory(Path dir) {
    try (var stream = Files.walk(dir)) {
      stream
          .sorted((a, b) -> b.compareTo(a))
          .forEach(L123ExtendedStateSentinelContractTest::deleteQuietly);
    } catch (Exception ex) {
      System.err.println("cleanup warning: " + ex.getMessage());
    }
  }

  private static void deleteQuietly(Path path) {
    try {
      Files.deleteIfExists(path);
    } catch (Exception ex) {
      System.err.println("delete warning: " + path + ": " + ex.getMessage());
    }
  }
}

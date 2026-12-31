// 【模块职责】固化 L124 旧库迁移契约矩阵，锁定 CashOptionTable 与触发器前置缺表诊断边界。
// 【上游入口与下游输出】独立测试入口加载 l124_v01/v03 夹具，验证 Database/EquipmentMigration/QuestDao 与 FeatureSchema 行为。
// 【线程模型与不变量】全程使用独立临时 SQLite 库，不写入生产路径，单次运行严格控制在 20 秒预算内。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行 javac 编译后直接执行 main，校验全矩阵与独立探针输出。

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;
import org.jfzr.data.dao.QuestDao;
import org.jfzr.feature.FeatureSchema;

public final class L124LegacySchemaCompatMatrixTest {
  private static final long MAX_BUDGET_MS = 20_000L;
  private static final String CAUSE_SDB_MISSING = "SDB_STATIC_TABLE_MISSING";
  private static final String CAUSE_TRIGGER_MISSING = "GAMEPLAY_MIGRATION_TRIGGER_TARGET_MISSING";

  private static final String DDL_CHARACTER_FATIGUE =
      "CREATE TABLE IF NOT EXISTS character_fatigue("
          + "character_id INTEGER PRIMARY KEY,"
          + "business_day TEXT NOT NULL,"
          + "base_spent INTEGER NOT NULL DEFAULT 0 CHECK(base_spent>=0),"
          + "membership_spent INTEGER NOT NULL DEFAULT 0 CHECK(membership_spent>=0))";

  private static final String DDL_QUEST_PERMANENT_STAT =
      "CREATE TABLE IF NOT EXISTS character_quest_permanent_stat("
          + "character_id INTEGER NOT NULL,"
          + "status_key TEXT NOT NULL,"
          + "value INTEGER NOT NULL DEFAULT 0,"
          + "PRIMARY KEY(character_id,status_key))";

  private static final String DDL_GUILD_MEMBER =
      "CREATE TABLE IF NOT EXISTS guild_member("
          + "character_id INTEGER PRIMARY KEY,"
          + "guild_id INTEGER NOT NULL,"
          + "grade TEXT NOT NULL,"
          + "memo TEXT NOT NULL DEFAULT '',"
          + "title TEXT NOT NULL DEFAULT '',"
          + "contribution INTEGER NOT NULL DEFAULT 0,"
          + "coin INTEGER NOT NULL DEFAULT 0,"
          + "joined_at INTEGER NOT NULL)";

  private static final String DDL_GAME_GUILD =
      "CREATE TABLE IF NOT EXISTS game_guild("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
          + "guild_id TEXT NOT NULL UNIQUE,"
          + "promotion TEXT NOT NULL DEFAULT '',"
          + "master_character_id INTEGER,"
          + "level INTEGER NOT NULL DEFAULT 1,"
          + "capacity INTEGER NOT NULL,"
          + "novice INTEGER NOT NULL DEFAULT 0,"
          + "hidden INTEGER NOT NULL DEFAULT 0,"
          + "notice_title TEXT NOT NULL DEFAULT '',"
          + "notice_content TEXT NOT NULL DEFAULT '',"
          + "notice_writer TEXT NOT NULL DEFAULT '',"
          + "notice_time INTEGER NOT NULL DEFAULT 0,"
          + "created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)";

  private static final List<String> MINIMAL_SDB_TABLES =
      List.of(
          "CREATE TABLE IF NOT EXISTS ItemInfo("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, Name TEXT, Name_cn TEXT,"
              + " Grade TEXT, EquipInfo_EquipPart TEXT, src_file TEXT)",
          "CREATE TABLE IF NOT EXISTS CashOptionTable("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, CashOptionId TEXT, Item_row_id INTEGER)",
          "CREATE TABLE IF NOT EXISTS ItemPackageInfo(Id TEXT)");

  private record Diagnostic(String category, String missingTable, String rootMessage) {}

  private static int assertions;

  private L124LegacySchemaCompatMatrixTest() {}

  public static void main(String[] args) throws Exception {
    long startNanos = System.nanoTime();
    runLegacyFixtureMatrixCase("l124_v01_bare_genesis.sql", 101L, false);
    runLegacyFixtureMatrixCase("l124_v03_pre_quest_notice_and_type.sql", 103L, true);
    runStandaloneTriggerProbe(
        "probe_missing_character_fatigue",
        List.of(DDL_QUEST_PERMANENT_STAT, DDL_GUILD_MEMBER, DDL_GAME_GUILD),
        "character_fatigue",
        "p3_guild_fatigue_i");
    runStandaloneTriggerProbe(
        "probe_missing_character_quest_permanent_stat",
        List.of(DDL_CHARACTER_FATIGUE, DDL_GUILD_MEMBER, DDL_GAME_GUILD),
        "character_quest_permanent_stat",
        "p3_rev_character_quest_permanent_stat_INSERT");
    runStandaloneTriggerProbe(
        "probe_missing_guild_member",
        List.of(DDL_CHARACTER_FATIGUE, DDL_QUEST_PERMANENT_STAT, DDL_GAME_GUILD),
        "guild_member",
        "p3_rev_guild_member_INSERT");
    runFullPrerequisiteControl();

    long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
    check(elapsedMs <= MAX_BUDGET_MS, "全矩阵耗时超预算: " + elapsedMs + "ms > " + MAX_BUDGET_MS + "ms");
    System.out.printf(
        Locale.ROOT,
        "[L124] PASS assertions=%d elapsed_ms=%d budget_ms=%d%n",
        assertions,
        elapsedMs,
        MAX_BUDGET_MS);
  }

  private static void runLegacyFixtureMatrixCase(
      String fixtureName, long expectedCharId, boolean hasLegacyQuestRow) throws Exception {
    Path tempDir = Files.createTempDirectory("l124-matrix-");
    try {
      Path dbFile = tempDir.resolve(fixtureName.replace(".sql", ".db"));
      try (Database db = new Database(dbFile.toString())) {
        executeSqlScript(db, loadFixtureSql(fixtureName));
        check(!tableExists(db, "CashOptionTable"), fixtureName + " 应保持不含 CashOptionTable");

        db.applySchema();
        check(
            tableColumns(db, "game_character").contains("delete_at"),
            fixtureName + " applySchema 后应具备 game_character.delete_at");
        check(
            characterExists(db, expectedCharId),
            fixtureName + " applySchema 后历史角色行应无损保留");

        EquipmentMigration.apply(db);
        check(tableExists(db, "character_equipment"), fixtureName + " 应创建 character_equipment");
        check(tableExists(db, "character_inventory"), fixtureName + " 应创建 character_inventory");
        check(
            tableExists(db, "equipment_instance_status"),
            fixtureName + " 应创建 equipment_instance_status");

        verifyQuestDaoCompatibility(db, fixtureName, expectedCharId, hasLegacyQuestRow);
        installGameplayTriggerTables(db);
        check(!tableExists(db, "CashOptionTable"), fixtureName + " 诊断前仍应不含 CashOptionTable");

        Diagnostic diag = probeFeatureSchemaFailure(db, fixtureName);
        check(
            CAUSE_SDB_MISSING.equals(diag.category()),
            fixtureName + " 应归类为 SDB 静态表缺失，实际: " + diag);
        check(
            "CashOptionTable".equals(diag.missingTable()),
            fixtureName + " 应精准定位 CashOptionTable，实际: " + diag);
        printDiagnostic(fixtureName, diag);
      }
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyQuestDaoCompatibility(
      Database db, String fixtureName, long charId, boolean hasLegacyQuestRow) throws Exception {
    QuestDao questDao = new QuestDao(db);
    Set<String> questCols = tableColumns(db, "character_quest");
    check(questCols.contains("on_notice"), fixtureName + " QuestDao 后应补齐 on_notice");
    check(questCols.contains("notice_order"), fixtureName + " QuestDao 后应补齐 notice_order");
    if (hasLegacyQuestRow) {
      String state = questDao.stateOf(charId, "Ep01_Q001_Legacy");
      check(
          QuestDao.ACCEPTED.equals(state),
          fixtureName + " 历史任务行状态应保持 ACCEPTED，实际: " + state);
      questDao.setNotice(charId, "Ep01_Q001_Legacy", true, 1);
      check(
          questDao.noticeList(charId).contains("Ep01_Q001_Legacy"),
          fixtureName + " QuestDao 通知栏读写应正常");
    } else {
      check(questDao.statesOf(charId).isEmpty(), fixtureName + " 初始角色任务列表应为空");
    }
  }

  private static void runStandaloneTriggerProbe(
      String probeName,
      List<String> installedGameplayTables,
      String expectedMissingTable,
      String expectedAbsentTrigger)
      throws Exception {
    Path tempDir = Files.createTempDirectory("l124-probe-");
    try {
      Path dbFile = tempDir.resolve(probeName + ".db");
      try (Database db = new Database(dbFile.toString())) {
        db.applySchema();
        EquipmentMigration.apply(db);
        executeStatements(db, installedGameplayTables);
        executeStatements(db, MINIMAL_SDB_TABLES);
        check(!tableExists(db, expectedMissingTable), probeName + " 预期缺失表不应存在");

        Diagnostic diag = probeFeatureSchemaFailure(db, probeName);
        check(
            CAUSE_TRIGGER_MISSING.equals(diag.category()),
            probeName + " 应归类为上游触发器目标表缺失，实际: " + diag);
        check(
            expectedMissingTable.equals(diag.missingTable()),
            probeName + " 应精准定位缺失表 " + expectedMissingTable + "，实际: " + diag);
        check(
            !triggerExists(db, expectedAbsentTrigger),
            probeName + " 失败回滚后不应残留触发器 " + expectedAbsentTrigger);
        check(!tableExists(db, "cash_product"), probeName + " 失败回滚后不应残留 cash_product");
        printDiagnostic(probeName, diag);
      }
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void runFullPrerequisiteControl() throws Exception {
    Path tempDir = Files.createTempDirectory("l124-control-");
    try {
      Path dbFile = tempDir.resolve("full_prereqs_control.db");
      try (Database db = new Database(dbFile.toString())) {
        db.applySchema();
        EquipmentMigration.apply(db);
        installGameplayTriggerTables(db);
        executeStatements(db, MINIMAL_SDB_TABLES);

        FeatureSchema.apply(db);
        check(tableExists(db, "cash_product"), "全前置正对照应成功创建 cash_product");
        check(triggerExists(db, "p3_guild_fatigue_i"), "全前置正对照应创建 p3_guild_fatigue_i");
        check(
            triggerExists(db, "p3_rev_character_quest_permanent_stat_INSERT"),
            "全前置正对照应创建 p3_rev_character_quest_permanent_stat_INSERT");
        check(
            triggerExists(db, "p3_rev_guild_member_INSERT"),
            "全前置正对照应创建 p3_rev_guild_member_INSERT");
        System.out.println("[L124] CONTROL full_prereqs_control status=OK");
      }
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static Diagnostic probeFeatureSchemaFailure(Database db, String label) {
    try {
      FeatureSchema.apply(db);
      throw new AssertionError(label + " 预期触发 FeatureSchema 缺表异常，但实际成功返回");
    } catch (IllegalStateException expected) {
      check(
          expected.getMessage() != null
              && expected.getMessage().contains("[feature] schema migration failed"),
          label + " 外层异常消息不匹配: " + expected.getMessage());
      Throwable root = rootCause(expected);
      check(root instanceof SQLException, label + " 根因应为 SQLException，实际: " + root);
      String msg = root.getMessage() == null ? "" : root.getMessage();
      return classifyMissingTable(msg);
    }
  }

  private static Diagnostic classifyMissingTable(String message) {
    String lower = message.toLowerCase(Locale.ROOT);
    check(lower.contains("no such table"), "异常消息未包含 no such table: " + message);
    if (lower.contains("cashoptiontable")) {
      return new Diagnostic(CAUSE_SDB_MISSING, "CashOptionTable", message);
    }
    if (lower.contains("character_fatigue")) {
      return new Diagnostic(CAUSE_TRIGGER_MISSING, "character_fatigue", message);
    }
    if (lower.contains("character_quest_permanent_stat")) {
      return new Diagnostic(CAUSE_TRIGGER_MISSING, "character_quest_permanent_stat", message);
    }
    if (lower.contains("guild_member")) {
      return new Diagnostic(CAUSE_TRIGGER_MISSING, "guild_member", message);
    }
    return new Diagnostic("UNKNOWN_MISSING_TABLE", "unknown", message);
  }

  private static void installGameplayTriggerTables(Database db) throws SQLException {
    executeStatements(
        db,
        List.of(
            DDL_CHARACTER_FATIGUE, DDL_QUEST_PERMANENT_STAT, DDL_GUILD_MEMBER, DDL_GAME_GUILD));
  }

  private static String loadFixtureSql(String fixtureName) throws IOException {
    try (InputStream stream =
        L124LegacySchemaCompatMatrixTest.class.getResourceAsStream("/" + fixtureName)) {
      if (stream != null) {
        return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
      }
    }
    List<Path> candidates =
        List.of(
            Path.of("server-source/src/test/resources", fixtureName),
            Path.of("src/test/resources", fixtureName));
    for (Path path : candidates) {
      if (Files.isRegularFile(path)) {
        return Files.readString(path, StandardCharsets.UTF_8);
      }
    }
    throw new IOException("找不到 L124 夹具文件: " + fixtureName);
  }

  private static void executeSqlScript(Database db, String script) throws SQLException {
    List<String> statements = new ArrayList<>();
    StringBuilder current = new StringBuilder();
    for (String line : script.split("\\R")) {
      String trimmed = line.trim();
      if (trimmed.isEmpty() || trimmed.startsWith("--")) {
        continue;
      }
      current.append(line).append('\n');
      if (trimmed.endsWith(";")) {
        String sql = current.toString().trim();
        statements.add(sql.substring(0, sql.length() - 1));
        current.setLength(0);
      }
    }
    if (!current.toString().trim().isEmpty()) {
      statements.add(current.toString().trim());
    }
    executeStatements(db, statements);
  }

  private static void executeStatements(Database db, List<String> statements) throws SQLException {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      for (String sql : statements) {
        stmt.execute(sql);
      }
    }
  }

  private static boolean tableExists(Database db, String tableName) throws SQLException {
    return sqliteMasterExists(db, "table", tableName);
  }

  private static boolean triggerExists(Database db, String triggerName) throws SQLException {
    return sqliteMasterExists(db, "trigger", triggerName);
  }

  private static boolean sqliteMasterExists(Database db, String type, String name)
      throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type=? AND name=? COLLATE NOCASE";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, type);
      ps.setString(2, name);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static Set<String> tableColumns(Database db, String tableName) throws SQLException {
    Set<String> columns = new HashSet<>();
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("PRAGMA table_info(\"" + tableName + "\")")) {
      while (rs.next()) {
        columns.add(rs.getString("name").toLowerCase(Locale.ROOT));
      }
    }
    return columns;
  }

  private static boolean characterExists(Database db, long charId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT 1 FROM game_character WHERE id=?")) {
      ps.setLong(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static Throwable rootCause(Throwable error) {
    Throwable current = error;
    while (current.getCause() != null && current.getCause() != current) {
      current = current.getCause();
    }
    return current;
  }

  private static void printDiagnostic(String caseName, Diagnostic diag) {
    System.out.printf(
        Locale.ROOT,
        "[L124] DIAG case=%s category=%s missing_table=%s detail=%s%n",
        caseName,
        diag.category(),
        diag.missingTable(),
        diag.rootMessage());
  }

  private static void check(boolean condition, String message) {
    assertions++;
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteRecursively(Path root) throws IOException {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}

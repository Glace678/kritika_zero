/* 【模块职责】验证 SDB 业务视图依赖表前置校验、单视图失败聚合与旧视图回滚保留。
 * 【上游入口与下游输出】独立 main 入口在临时 SQLite 库中调用 RelationBuilder 与 SdbRelationLayout.VIEWS。
 * 【线程模型与不变量】单线程离线回归；每次执行后数据库连接租约归零，不触碰真实资源库。
 * 【安全修改指南（供人类与轻量 AI 阅读）】覆盖缺列严格拦截、部分库跳过、单视图失败隔离与 ViewSpec 表清单校验。
 */
package org.jfzr.data.sdb;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jfzr.data.Database;

public final class SdbViewPrecheckRegression {
  private static final Pattern TABLE_REF_PATTERN =
      Pattern.compile("\\b(?:FROM|JOIN)\\s+([A-Za-z_][A-Za-z0-9_]*)\\b", Pattern.CASE_INSENSITIVE);

  private SdbViewPrecheckRegression() {}

  public static void main(String[] args) throws Exception {
    Path workspace = Files.createTempDirectory("sdb-view-precheck-");
    verifyMissingColumnTriggersStrictFailure(workspace.resolve("missing-column.db"));
    verifyPartialCatalogSkipsMissingTableViews(workspace.resolve("partial-catalog.db"));
    verifySingleViewFailureIsolationAndOldViewRetention(workspace.resolve("view-isolation.db"));
    verifyViewSpecMetadataCompleteness();
    System.out.println("PASS SdbViewPrecheckRegression");
  }

  private static void verifyMissingColumnTriggersStrictFailure(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      try (Connection conn = db.open(); var stmt = conn.createStatement()) {
        stmt.execute("CREATE TABLE Npc (Id TEXT)");
        stmt.execute("CREATE TABLE NamedNpc (Id TEXT)");
      }
      var report = new RelationBuilder(db).build();
      requireZeroLeases(db, "missing column build");
      require(
          report.views() == 0 && report.failedStages() == 1 && report.hasFailures(),
          "expected views=0 and failedStages=1 on column-deficient v_npc: " + report);
      requireBuildStrictThrows(db, "missing column buildStrict");
    }
  }

  private static void verifyPartialCatalogSkipsMissingTableViews(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      try (Connection conn = db.open(); var stmt = conn.createStatement()) {
        stmt.execute("CREATE TABLE Alpha (row_id INTEGER PRIMARY KEY, Id TEXT)");
        stmt.execute("CREATE TABLE ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT)");
      }
      var report = new RelationBuilder(db).buildStrict();
      requireZeroLeases(db, "partial catalog buildStrict");
      require(
          report.views() == 0 && report.failedStages() == 0 && !report.hasFailures(),
          "expected partial catalog to skip views with zero failures: " + report);
    }
  }

  private static void verifySingleViewFailureIsolationAndOldViewRetention(Path dbPath)
      throws Exception {
    try (var db = new Database(dbPath.toString())) {
      seedIsolationFixture(db);
      var report = new RelationBuilder(db).build();
      requireZeroLeases(db, "view isolation build");
      require(
          report.views() >= 1 && report.failedStages() == 1 && report.hasFailures(),
          "expected v_npc committed and v_npc_village failed: " + report);
      require(
          scalar(db, "SELECT COUNT(*) FROM v_npc") == 2,
          "expected v_npc to be queryable with 2 rows");
      require(
          scalar(db, "SELECT prev FROM v_npc_village") == 99,
          "expected pre-existing v_npc_village to be preserved after rollback");
      requireBuildStrictThrows(db, "view isolation buildStrict");
    }
  }

  private static void seedIsolationFixture(Database db) throws SQLException {
    try (Connection conn = db.open(); var stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE Npc ("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, Name TEXT, Name_cn TEXT, "
              + "NickName_cn TEXT, Rank TEXT, Level INTEGER, BaseNpcId TEXT)");
      stmt.execute(
          "INSERT INTO Npc VALUES (1, 'NPC_1', 'N1', '怪物1', '绰号1', 'NORMAL', 10, '')");
      stmt.execute(
          "CREATE TABLE NamedNpc ("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, Name TEXT, Name_cn TEXT, "
              + "NickName_cn TEXT, Rank TEXT, BaseNpcId TEXT)");
      stmt.execute(
          "INSERT INTO NamedNpc VALUES (2, 'NAMED_1', 'M1', '首领1', '绰号2', 'BOSS', 'NPC_1')");
      stmt.execute("CREATE TABLE FixedNpcInfo (Id TEXT)");
      stmt.execute("CREATE TABLE StageInfo (Id TEXT)");
      stmt.execute("CREATE VIEW v_npc_village AS SELECT 99 AS prev");
    }
  }

  private static void verifyViewSpecMetadataCompleteness() {
    require(
        SdbRelationLayout.VIEWS.size() == 15,
        "expected 15 ViewSpec entries, got: " + SdbRelationLayout.VIEWS.size());
    for (SdbRelationLayout.ViewSpec spec : SdbRelationLayout.VIEWS) {
      require(
          spec.name() != null && !spec.name().isBlank(),
          "blank view name in ViewSpec: " + spec);
      require(
          spec.requiredTables() != null && !spec.requiredTables().isEmpty(),
          "empty requiredTables for view " + spec.name());
      Set<String> declared = new LinkedHashSet<>(spec.requiredTables());
      Set<String> referenced = extractReferencedTables(spec.sql());
      require(
          declared.equals(referenced),
          "requiredTables mismatch for "
              + spec.name()
              + ": declared="
              + declared
              + ", referenced="
              + referenced);
    }
  }

  private static Set<String> extractReferencedTables(String sql) {
    Set<String> tables = new LinkedHashSet<>();
    Matcher matcher = TABLE_REF_PATTERN.matcher(sql);
    while (matcher.find()) {
      tables.add(matcher.group(1));
    }
    return tables;
  }

  private static void requireBuildStrictThrows(Database db, String phase) {
    IllegalStateException caught = null;
    try {
      new RelationBuilder(db).buildStrict();
    } catch (IllegalStateException expected) {
      caught = expected;
    }
    require(caught != null, "buildStrict did not throw in phase: " + phase);
    requireZeroLeases(db, phase);
  }

  private static long scalar(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        var stmt = conn.createStatement();
        var rows = stmt.executeQuery(sql)) {
      return rows.next() ? rows.getLong(1) : 0L;
    }
  }

  private static void requireZeroLeases(Database db, String phase) {
    int[] counts = db.openLeaseCounts();
    require(
        counts[0] == 0 && counts[1] == 0 && counts[2] == 0,
        "non-zero database leases after " + phase + ": " + Arrays.toString(counts));
  }

  private static void require(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError(reason);
    }
  }
}

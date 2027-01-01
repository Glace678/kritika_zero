/* 【模块职责】验证 RelationBuilder 视图前置缺表跳过、缺列失败拦截、单视图回滚隔离与 ViewSpec 元数据完整性。
 * 【上游入口与下游输出】独立 main 入口在临时 SQLite 库中调用 RelationBuilder.build / buildStrict。
 * 【线程模型与不变量】单线程离线回归；每次校验后数据库连接租约必须归零。
 * 【安全修改指南（供人类与轻量 AI 阅读）】运行 RelationBuilderViewFailureRegression 核验全部 5 类视图场景。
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
import org.jfzr.data.sdb.SdbRelationLayout.ViewSpec;

public final class RelationBuilderViewFailureRegression {
  private static final Pattern TABLE_REF_PATTERN =
      Pattern.compile("\\b(?:FROM|JOIN)\\s+([A-Za-z_][A-Za-z0-9_]*)", Pattern.CASE_INSENSITIVE);

  private RelationBuilderViewFailureRegression() {}

  public static void main(String[] args) throws Exception {
    Path workspace = Files.createTempDirectory("sdb-view-precheck-");
    verifyMissingColumnBlockedByStrict(workspace.resolve("missing-column.db"));
    verifyPartialCatalogSkipsMissingTables(workspace.resolve("partial-catalog.db"));
    verifyDanglingViewDroppedWhenRequiredTableRemoved(workspace.resolve("dangling-view.db"));
    verifySingleViewFailureIsolationAndOldViewPreserved(workspace.resolve("isolation.db"));
    verifySqlitePrefixTableIncludedAndSystemTableExcluded(workspace.resolve("sqlite-prefix.db"));
    verifyViewSpecMetadataIntegrity();
    System.out.println("PASS RelationBuilderViewFailureRegression");
  }

  private static void verifyMissingColumnBlockedByStrict(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      try (Connection conn = db.open(); var stmt = conn.createStatement()) {
        stmt.execute("CREATE TABLE Npc (Id TEXT)");
        stmt.execute("CREATE TABLE NamedNpc (Id TEXT)");
      }
      var report = new RelationBuilder(db).build();
      requireZeroLeases(db, "missing-column build");
      require(report.views() == 0, "缺列基础表不应提交任何视图: " + report);
      require(report.failedStages() == 1 && report.hasFailures(),
          "缺列基础表应计入 1 个视图失败阶段: " + report);
      requireBuildStrictThrows(db, "missing-column buildStrict");
    }
  }

  private static void verifyPartialCatalogSkipsMissingTables(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      try (Connection conn = db.open(); var stmt = conn.createStatement()) {
        stmt.execute("CREATE TABLE Alpha (row_id INTEGER PRIMARY KEY, Id TEXT)");
        stmt.execute("CREATE TABLE ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT)");
      }
      var report = new RelationBuilder(db).buildStrict();
      requireZeroLeases(db, "partial-catalog buildStrict");
      require(report.views() == 0, "部分库缺表应跳过全部视图: " + report);
      require(report.failedStages() == 0 && !report.hasFailures(),
          "部分库缺表不应计入失败阶段: " + report);
    }
  }

  private static void verifyDanglingViewDroppedWhenRequiredTableRemoved(Path dbPath)
      throws Exception {
    try (var db = new Database(dbPath.toString())) {
      try (Connection conn = db.open(); var stmt = conn.createStatement()) {
        stmt.execute(
            "CREATE TABLE FixedNpcInfo ("
                + "row_id INTEGER PRIMARY KEY, Id TEXT, Name_cn TEXT, VillageId TEXT)");
        stmt.execute("INSERT INTO FixedNpcInfo VALUES (1, 'NPC_VILLAGE_1', '村长', 'STAGE_1')");
        stmt.execute("CREATE TABLE StageInfo (row_id INTEGER PRIMARY KEY, Id TEXT, Name_cn TEXT)");
        stmt.execute("INSERT INTO StageInfo VALUES (10, 'STAGE_1', '新手村')");
      }

      var initialReport = new RelationBuilder(db).buildStrict();
      requireZeroLeases(db, "dangling-view seed buildStrict");
      require(initialReport.views() == 1, "初始全表应提交 v_npc_village: " + initialReport);
      require(
          scalar(db, "SELECT COUNT(*) FROM sqlite_master WHERE type='view' AND name='v_npc_village'")
              == 1L,
          "初始构建后 sqlite_master 应存在 v_npc_village");

      try (Connection conn = db.open(); var stmt = conn.createStatement()) {
        stmt.execute("DROP TABLE StageInfo");
      }

      var rebuildReport = new RelationBuilder(db).buildStrict();
      requireZeroLeases(db, "dangling-view rebuild buildStrict");
      require(rebuildReport.views() == 0, "缺少 StageInfo 后不应重新提交任何视图: " + rebuildReport);
      require(
          rebuildReport.failedStages() == 0 && !rebuildReport.hasFailures(),
          "缺表跳过并清理悬空视图不应计入失败阶段: " + rebuildReport);
      require(
          scalar(db, "SELECT COUNT(*) FROM sqlite_master WHERE type='view' AND name='v_npc_village'")
              == 0L,
          "缺少 StageInfo 重建后 sqlite_master 不应残留悬空视图 v_npc_village");
    }
  }

  private static void verifySingleViewFailureIsolationAndOldViewPreserved(Path dbPath)
      throws Exception {
    try (var db = new Database(dbPath.toString())) {
      seedCompleteNpcTables(db);
      try (Connection conn = db.open(); var stmt = conn.createStatement()) {
        stmt.execute("CREATE TABLE FixedNpcInfo (Id TEXT)");
        stmt.execute("CREATE TABLE StageInfo (Id TEXT)");
        stmt.execute("CREATE VIEW v_npc_village AS SELECT 99 AS prev");
      }

      var report = new RelationBuilder(db).build();
      requireZeroLeases(db, "isolation build");
      require(report.views() >= 1, "独立视图 v_npc 应正常提交: " + report);
      require(report.failedStages() == 1 && report.hasFailures(),
          "v_npc_village 失败应汇总为 1 个失败阶段: " + report);
      require(scalar(db, "SELECT COUNT(*) FROM v_npc") == 2L,
          "成功提交的 v_npc 应可正常查询全部 2 行");
      require(scalar(db, "SELECT prev FROM v_npc_village") == 99L,
          "失败视图回滚后必须保留既有可用 v_npc_village");
      requireBuildStrictThrows(db, "isolation buildStrict");
    }
  }

  private static void seedCompleteNpcTables(Database db) throws SQLException {
    try (Connection conn = db.open(); var stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE Npc ("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, Name TEXT, Name_cn TEXT, "
              + "NickName_cn TEXT, Rank TEXT, Level INTEGER, BaseNpcId TEXT)");
      stmt.execute(
          "INSERT INTO Npc VALUES (1, 'NPC_1', 'Goblin', '哥布林', '', 'NORMAL', 5, '')");
      stmt.execute(
          "CREATE TABLE NamedNpc ("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, Name TEXT, Name_cn TEXT, "
              + "NickName_cn TEXT, Rank TEXT, BaseNpcId TEXT)");
      stmt.execute(
          "INSERT INTO NamedNpc VALUES (2, 'NAMED_1', 'Boss', '首领', '狂暴', 'BOSS', 'NPC_1')");
    }
  }

  private static void verifySqlitePrefixTableIncludedAndSystemTableExcluded(Path dbPath)
      throws Exception {
    try (var db = new Database(dbPath.toString())) {
      try (Connection conn = db.open(); var stmt = conn.createStatement()) {
        stmt.execute(
            "CREATE TABLE sqliteCustom ("
                + "row_id INTEGER PRIMARY KEY, Id TEXT, _parent_type TEXT, _parent_row_id INTEGER)");
        stmt.execute("INSERT INTO sqliteCustom VALUES (1, 'SQLITE_CUSTOM_1', 'ParentType', 10)");
        stmt.execute(
            "CREATE TABLE normalCustom ("
                + "row_id INTEGER PRIMARY KEY, Id TEXT, _parent_type TEXT, _parent_row_id INTEGER)");
        stmt.execute("INSERT INTO normalCustom VALUES (1, 'NORMAL_CUSTOM_1', 'ParentType', 10)");
        stmt.execute("CREATE TABLE AutoSeqSeed (id INTEGER PRIMARY KEY AUTOINCREMENT, label TEXT)");
        stmt.execute("INSERT INTO AutoSeqSeed (label) VALUES ('seed')");
      }

      for (int run = 1; run <= 2; run++) {
        var report = new RelationBuilder(db).buildStrict();
        requireZeroLeases(db, "sqlite-prefix buildStrict run " + run);
        require(
            report.failedStages() == 0 && !report.hasFailures(),
            "sqlite-prefix 第 " + run + " 次构建不应失败: " + report);
        assertSqlitePrefixTableArtifacts(db, run);
      }
    }
  }

  private static void assertSqlitePrefixTableArtifacts(Database db, int run) throws SQLException {
    try (Connection conn = db.open()) {
      require(SdbRelationSql.tableExists(conn, "sqlite_sequence"),
          "run " + run + ": sqlite_sequence 应存在");
      require(SdbRelationSql.hasColumn(conn, "sqliteCustom", "_parent_table"),
          "run " + run + ": sqliteCustom 应新增 _parent_table 列");
      require(SdbRelationSql.hasColumn(conn, "normalCustom", "_parent_table"),
          "run " + run + ": normalCustom 应新增 _parent_table 列");
      require(!SdbRelationSql.hasColumn(conn, "sqlite_sequence", "_parent_table"),
          "run " + run + ": sqlite_sequence 不应被添加 _parent_table 列");
    }
    for (String index : new String[] {
        "idx_sqliteCustom_Id", "idx_sqliteCustom_parent",
        "idx_normalCustom_Id", "idx_normalCustom_parent"}) {
      require(
          scalar(db, "SELECT COUNT(*) FROM sqlite_master WHERE type='index' AND name='" + index + "'")
              == 1L,
          "run " + run + ": 应存在索引 " + index);
    }
    require(
        scalar(db, "SELECT COUNT(*) FROM sqlite_master WHERE type='index' AND tbl_name='sqlite_sequence'")
            == 0L,
        "run " + run + ": sqlite_sequence 不应被创建索引");
  }

  private static void verifyViewSpecMetadataIntegrity() {
    require(SdbRelationLayout.VIEWS.size() == 15,
        "SdbRelationLayout.VIEWS 应包含 15 个业务视图，实际为 " + SdbRelationLayout.VIEWS.size());
    var seenNames = new LinkedHashSet<String>();
    for (ViewSpec spec : SdbRelationLayout.VIEWS) {
      require(spec.name() != null && !spec.name().isBlank(), "视图名不能为空");
      require(seenNames.add(spec.name()), "存在重复视图名: " + spec.name());
      require(spec.requiredTables() != null && !spec.requiredTables().isEmpty(),
          "视图缺少 requiredTables 声明: " + spec.name());
      var declared = new LinkedHashSet<>(spec.requiredTables());
      require(declared.size() == spec.requiredTables().size(),
          "视图 requiredTables 存在重复项: " + spec.name());
      Set<String> referenced = extractReferencedTables(spec.sql());
      require(declared.equals(referenced),
          "视图 " + spec.name() + " 声明表 " + declared + " 与 SQL 引用表 " + referenced + " 不一致");
    }
  }

  private static Set<String> extractReferencedTables(String sql) {
    var tables = new LinkedHashSet<String>();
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
    require(caught != null, phase + " 未按预期抛出 IllegalStateException");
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
        phase + " 后存在未释放数据库连接租约: " + Arrays.toString(counts));
  }

  private static void require(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError(reason);
    }
  }
}

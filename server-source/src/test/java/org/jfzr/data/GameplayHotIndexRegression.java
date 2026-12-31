// 【模块职责】用 SQLite 实际查询计划验证普通热点索引的修复和无关索引保留。
// 【上下游】正式 GameplayMigration.ensureHotQueryIndexes，临时普通数据或已证明的隔离静态表。
// 【不变量】错误顺序与部分索引可重建；不删唯一约束、他表同名对象或任何业务行。
// 【复核】冷建/重复、实际 SEARCH 计划、两个错误布局与唯一/他表名控制。
package org.jfzr.data;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

public final class GameplayHotIndexRegression {
  private static final String INDEX = "idx_class_skill_code_src";
  private static final List<String> WANTED = List.of("class_code", "source", "sort_idx");
  private GameplayHotIndexRegression() {}

  public static void main(String[] args) throws Exception {
    if (args[0].equals("stage-prepare")) {
      StageIdentityIndexRegression.prepare(Path.of(args[1]));
      return;
    }
    if (args[0].equals("stage-actual")) {
      StageIdentityIndexRegression.measure(Path.of(args[1]), args[2]);
      return;
    }
    if (args[0].equals("real-static")) {
      realStatic(Path.of(args[1]));
      return;
    }
    run(args[0]);
  }

  public static void runAll() throws Exception {
    for (String mode : List.of("order", "partial", "unique", "foreign")) {
      run(mode);
    }
  }

  private static void run(String mode) throws Exception {
    Path folder = Files.createTempDirectory("ordinary-hot-index-");
    try (var db = new Database(folder.resolve("regression.db").toString())) {
      seed(db);
      configure(db, mode);
      GameplayMigration.ensureHotQueryIndexes(db);
      GameplayMigration.ensureHotQueryIndexes(db);
      if (mode.equals("unique") || mode.equals("foreign")) {
        verifyPreserved(db, mode);
      } else {
        verifyQuery(db, "SELECT sort_idx FROM class_skill WHERE class_code=? AND source='NORMAL' "
            + "ORDER BY sort_idx", "BLUE", INDEX);
        require(columns(db, INDEX).equals(WANTED), "ordinary wrong index order: " + columns(db, INDEX));
      }
      require(count(db, "SELECT count(*) FROM class_skill") == 400, "ordinary row count changed");
      require(count(db, "SELECT count(*) FROM sqlite_schema WHERE type='index' AND "
          + "name='idx_skill_owner_class'") == 1, "independent optional index missing");
      System.out.println("PASS ordinary hot index " + mode);
    }
  }

  private static void seed(Database db) throws SQLException {
    execute(db, "CREATE TABLE class_skill(class_code TEXT,source TEXT,sort_idx INTEGER)",
        "CREATE TABLE Skill(OwnerClassType TEXT)",
        "CREATE TABLE independent_source(other INTEGER)",
        "WITH RECURSIVE seq(n) AS (VALUES(1) UNION ALL SELECT n+1 FROM seq WHERE n<400) "
            + "INSERT INTO class_skill SELECT CASE WHEN n%3=0 THEN 'BLUE' ELSE 'RED' END,'NORMAL',n FROM seq");
  }

  private static void configure(Database db, String mode) throws SQLException {
    String create = switch (mode) {
      case "order" -> "CREATE INDEX " + INDEX + " ON class_skill(sort_idx,class_code,source)";
      case "partial" -> "CREATE INDEX " + INDEX
          + " ON class_skill(class_code,source,sort_idx) WHERE class_code='RED'";
      case "unique" -> "CREATE UNIQUE INDEX " + INDEX + " ON class_skill(sort_idx)";
      case "foreign" -> "CREATE INDEX " + INDEX + " ON independent_source(other)";
      default -> throw new IllegalArgumentException(mode);
    };
    execute(db, create);
  }

  private static void verifyPreserved(Database db, String mode) throws SQLException {
    List<String> expected = mode.equals("unique") ? List.of("sort_idx") : List.of("other");
    require(columns(db, INDEX).equals(expected), "unrelated constraint or index replaced");
    if (mode.equals("unique")) {
      require(count(db, "SELECT [unique] FROM pragma_index_list('class_skill') WHERE name='" + INDEX + "'") == 1,
          "unique business constraint must remain");
    }
  }

  private static List<String> columns(Database db, String index) throws SQLException {
    try (var connection = db.open();
        var statement = connection.createStatement();
        var rs = statement.executeQuery("PRAGMA index_info('" + index + "')")) {
      var columns = new ArrayList<String>();
      while (rs.next()) {
        columns.add(rs.getString("name").toLowerCase(java.util.Locale.ROOT));
      }
      return columns;
    }
  }

  private static void verifyQuery(Database db, String sql, String argument, String index)
      throws SQLException {
    try (var connection = db.open(); var statement = connection.prepareStatement("EXPLAIN QUERY PLAN " + sql)) {
      statement.setString(1, argument);
      try (var plan = statement.executeQuery()) {
        boolean correct = false;
        while (plan.next()) {
          String text = plan.getString("detail");
          System.out.println("EXPLAIN ordinary " + text);
          correct |= text.contains("SEARCH") && text.contains(index);
        }
        require(correct, "ordinary index not selected automatically: " + index);
      }
    }
  }

  private static void realStatic(Path path) throws Exception {
    try (var db = new Database(path.toString())) {
      require(count(db, "SELECT count(*) FROM Skill") == 995, "real private skill projection count");
      require(count(db, "SELECT count(*) FROM StageInfo") == 591, "real private stage projection count");
      GameplayMigration.ensureHotQueryIndexes(db);
      GameplayMigration.ensureHotQueryIndexes(db);
      verifyQuery(db, "SELECT row_id FROM Skill WHERE OwnerClassType=?", sample(db, "Skill", "OwnerClassType"),
          "idx_skill_owner_class");
      verifyQuery(db, "SELECT row_id FROM StageInfo WHERE StageType=?", sample(db, "StageInfo", "StageType"),
          "idx_stageinfo_type");
      System.out.println("PASS real static 995 Skill and 591 StageInfo ordinary query plans");
    }
  }

  private static String sample(Database db, String table, String field) throws SQLException {
    String sql = "SELECT " + field + " FROM " + table + " WHERE " + field + " IS NOT NULL LIMIT 1";
    try (var connection = db.open();
        var statement = connection.createStatement();
        var row = statement.executeQuery(sql)) {
      require(row.next(), "no actual static key");
      return row.getString(1);
    }
  }

  private static int count(Database db, String sql) throws SQLException {
    try (var connection = db.open();
        var statement = connection.createStatement();
        var row = statement.executeQuery(sql)) {
      require(row.next(), "ordinary missing result");
      return row.getInt(1);
    }
  }

  private static void execute(Database db, String... sql) throws SQLException {
    try (var connection = db.open(); var statement = connection.createStatement()) {
      for (String command : sql) {
        statement.execute(command);
      }
    }
  }

  private static void require(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError(reason);
    }
  }
}

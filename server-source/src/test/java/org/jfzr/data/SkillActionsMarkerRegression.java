// 【模块职责】验证普通技能历史迁移不得漏写或改写已发生的转职重置边界。
// 【上游入口与下游输出】现役 SkillActionsMigration 和新建的合成 SQLite。
// 【线程模型与不变量】重试与独立正常对照一致，已保存的游标和其他角色不变。
// 【安全修改指南】只注入自有虚构角色，不使用任何玩家存档。
package org.jfzr.data;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Map;
import java.util.TreeMap;

public final class SkillActionsMarkerRegression {
  private static final Map<Long, Long> INITIAL = Map.of(22L, 999L);
  private static final Map<Long, Long> FILLED = Map.of(11L, 2L, 22L, 999L, 33L, 0L);

  public static void main(String[] args) throws Exception {
    Path db = Path.of(args[0]);
    if (Files.exists(db)) {
      throw new AssertionError("fresh owned synthetic DB required");
    }
    try (var database = new Database(db.toString())) {
      seed(database);
      if (!"ordinary".equals(args[1])) {
        rejected(database, args[1]);
      }
      normal(database);
    }
    try (var reopened = new Database(db.toString())) {
      require(markers(reopened).equals(Map.of(11L, 3L, 22L, 999L, 33L, 0L)), "reopened marker");
    }
    System.out.println("PASS synthetic skill history missing write rollback/retry and exact future promotion");
  }

  private static void seed(Database db) throws SQLException {
    try (var c = db.open();
        var sql = c.createStatement()) {
      sql.execute("CREATE TABLE character_class_change(character_id INTEGER,created_at TEXT)");
      sql.execute("CREATE TABLE character_skill_spending(id INTEGER PRIMARY KEY,character_id INTEGER,created_at TEXT)");
      sql.execute("CREATE TABLE character_skill_reset_mark(character_id INTEGER PRIMARY KEY,last_id INTEGER NOT NULL)");
      sql.execute("""
          INSERT INTO character_class_change VALUES
            (11,'2026-01-02'),(11,'2026-01-04'),(22,'2026-01-02'),(33,'2026-01-01')
          """);
      sql.execute("""
          INSERT INTO character_skill_spending VALUES
            (1,11,'2026-01-01'),(2,11,'2026-01-03'),(3,11,'2026-01-05'),
            (4,22,'2026-01-01'),(5,44,'2026-01-01')
          """);
      sql.execute("INSERT INTO character_skill_reset_mark VALUES(22,999)");
    }
  }

  private static void rejected(Database db, String mode) throws SQLException {
    try (var c = db.open();
        var sql = c.createStatement()) {
      String which = switch (mode) {
        case "ignore" -> """
            BEFORE INSERT ON character_skill_reset_mark WHEN NEW.character_id=33
            BEGIN SELECT RAISE(IGNORE); END
            """;
        case "rewrite" -> """
            AFTER INSERT ON character_skill_reset_mark WHEN NEW.character_id=33
            BEGIN UPDATE character_skill_reset_mark SET last_id=17 WHERE character_id=33; END
            """;
        default -> throw new AssertionError(mode);
      };
      sql.execute("CREATE TRIGGER faulty_marker " + which);
    }
    boolean rejected = false;
    try {
      SkillActionsMigration.apply(db);
    } catch (IllegalStateException failure) {
      rejected = failure.getCause() instanceof SQLException
          && failure.getCause().getMessage().contains("historical skill reset marker");
    }
    require(rejected, "incomplete marker migration reported success");
    require(markers(db).equals(INITIAL), "partial historical markers escaped transaction");
    try (var c = db.open();
        var sql = c.createStatement();
        var rows = sql.executeQuery("SELECT count(*) FROM sqlite_schema WHERE name='skill_reset_on_promotion'")) {
      require(rows.next() && rows.getInt(1) == 0, "partial trigger installation escaped transaction");
    }
    try (var c = db.open();
        var sql = c.createStatement()) {
      sql.execute("DROP TRIGGER faulty_marker");
    }
  }

  private static void normal(Database db) throws SQLException {
    SkillActionsMigration.apply(db);
    require(markers(db).equals(FILLED), "history boundary or existing marker changed");
    SkillActionsMigration.apply(db);
    require(markers(db).equals(FILLED), "warm retry altered receipt");
    try (var c = db.open();
        var sql = c.createStatement()) {
      sql.execute("INSERT INTO character_class_change VALUES(11,'2026-01-06')");
    }
    require(markers(db).equals(Map.of(11L, 3L, 22L, 999L, 33L, 0L)), "new promotion boundary");
  }

  private static Map<Long, Long> markers(Database db) throws SQLException {
    var result = new TreeMap<Long, Long>();
    try (var c = db.open();
        var sql = c.createStatement();
        var rows = sql.executeQuery("SELECT character_id,last_id FROM character_skill_reset_mark")) {
      while (rows.next()) {
        result.put(rows.getLong(1), rows.getLong(2));
      }
    }
    return result;
  }

  private static void require(boolean result, String message) {
    if (!result) {
      throw new AssertionError(message);
    }
  }
}

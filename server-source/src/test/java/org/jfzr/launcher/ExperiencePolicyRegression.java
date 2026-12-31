// 【模块职责】验证自有经验档位在普通SQLite写失败时保留原有配置，重试可持久生效。
// 【上游入口与下游输出】用新建隔离库直接执行正式 ExperiencePolicy.get/set。
// 【线程模型与不变量】不修改经验公式；拒绝无落盘成功，异常不能留下部分配置或破坏其他键。
// 【验证】正常模式测试默认、坏值原样保留及1–20档，六SQL故障模式测试回滚、重试和重开。
package org.jfzr.launcher;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.Database;

public final class ExperiencePolicyRegression {
  private static final String KEY = "progression.experience_multiplier";
  private ExperiencePolicyRegression() {}

  public static void main(String[] args) throws Exception {
    Path path = Path.of(args[1]);
    if (Files.exists(path)) {
      throw new IllegalArgumentException("Expected a new isolated settings database");
    }
    try (var db = new Database(path.toString());
        var connection = db.open();
        var sql = connection.createStatement()) {
      sql.execute("CREATE TABLE gameplay_setting(key TEXT PRIMARY KEY,value TEXT,source TEXT)");
      sql.execute("INSERT INTO gameplay_setting VALUES('other','unchanged','fixture')");
      if (args[0].equals("normal")) {
        normal(connection, sql);
      } else {
        failure(connection, sql, args[0]);
      }
    }
    try (var db = new Database(path.toString()); var connection = db.open()) {
      check(ExperiencePolicy.get(connection) == 7, "normal persisted setting after reopening");
    }
  }

  private static void normal(Connection connection, Statement sql) throws Exception {
    check(ExperiencePolicy.get(connection) == 3, "missing setting keeps default");
    sql.execute("INSERT INTO gameplay_setting VALUES('" + KEY + "','old setting','fixture')");
    var before = rows(sql);
    check(ExperiencePolicy.get(connection) == 3 && rows(sql).equals(before),
        "invalid setting read must not rewrite data");
    for (int value = 1; value <= 20; value++) {
      int previous = ExperiencePolicy.setMultiplier(connection, value, "127.0.0.1");
      check(previous == (value == 1 ? 3 : value - 1), "reported previous multiplier");
      check(ExperiencePolicy.get(connection) == value, "existing valid setting behavior");
    }
    before = rows(sql);
    rejectValue(connection, 0);
    rejectValue(connection, 21);
    check(rows(sql).equals(before), "invalid requested value changed persisted settings");
    ExperiencePolicy.set(connection, 7);
    check(rows(sql).equals(List.of("other|unchanged|fixture", KEY + "|7|fixture")),
        "source and unrelated setting unchanged");
  }

  private static void rejectValue(Connection connection, int value) throws Exception {
    try {
      ExperiencePolicy.set(connection, value);
      throw new AssertionError("out-of-range value accepted");
    } catch (IllegalArgumentException expected) {
      check(!expected.getMessage().isBlank(), "missing validation explanation");
    }
  }

  private static void failure(Connection connection, Statement sql, String mode) throws Exception {
    boolean update = mode.startsWith("update");
    if (update) {
      ExperiencePolicy.set(connection, 5);
    }
    var before = rows(sql);
    sql.execute("CREATE TRIGGER fail_experience " + fault(mode));
    try {
      ExperiencePolicy.set(connection, 7);
      throw new AssertionError("Experience setting fault returned success: " + mode);
    } catch (SQLException expected) {
      check(expected.getMessage().startsWith("Experience setting"), "wrong write failure");
    }
    check(rows(sql).equals(before), "failed settings write escaped its transaction");
    sql.execute("DROP TRIGGER fail_experience");
    ExperiencePolicy.set(connection, 7);
    check(ExperiencePolicy.get(connection) == 7 && rows(sql).size() == 2,
        "normal retry exact setting with other key unchanged");
    check(rows(sql).contains("other|unchanged|fixture"), "unrelated setting was changed");
  }

  private static String fault(String mode) {
    return switch (mode) {
      case "insert-ignore" -> "BEFORE INSERT ON gameplay_setting WHEN NEW.key='" + KEY
          + "' BEGIN SELECT RAISE(IGNORE); END";
      case "insert-rewrite" -> "AFTER INSERT ON gameplay_setting WHEN NEW.key='" + KEY
          + "' BEGIN UPDATE gameplay_setting SET value='3' WHERE key=NEW.key; END";
      case "insert-delete" -> "AFTER INSERT ON gameplay_setting WHEN NEW.key='" + KEY
          + "' BEGIN DELETE FROM gameplay_setting WHERE key=NEW.key; END";
      case "update-ignore" -> "BEFORE UPDATE ON gameplay_setting WHEN NEW.key='" + KEY
          + "' BEGIN SELECT RAISE(IGNORE); END";
      case "update-rewrite" -> "AFTER UPDATE ON gameplay_setting WHEN NEW.key='" + KEY
          + "' BEGIN UPDATE gameplay_setting SET value='3' WHERE key=NEW.key; END";
      case "update-delete" -> "AFTER UPDATE ON gameplay_setting WHEN NEW.key='" + KEY
          + "' BEGIN DELETE FROM gameplay_setting WHERE key=NEW.key; END";
      default -> throw new IllegalArgumentException(mode);
    };
  }

  private static List<String> rows(Statement sql) throws SQLException {
    var result = new ArrayList<String>();
    try (var row = sql.executeQuery("SELECT key,value,source FROM gameplay_setting ORDER BY key")) {
      while (row.next()) {
        result.add(row.getString(1) + "|" + row.getString(2) + "|" + row.getString(3));
      }
    }
    return List.copyOf(result);
  }

  private static void check(boolean valid, String detail) {
    if (!valid) {
      throw new AssertionError(detail);
    }
  }
}

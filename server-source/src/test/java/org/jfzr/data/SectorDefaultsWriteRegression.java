// 【模块职责】核对原Sector01静态默认段完整值、温热无写入及忽略写入故障。
// 【上游与输出】正常GameplayMigration方法；自造SQLite以及独立零玩家静态库。
// 【不变量】不改关卡段数值、原有不同种类段、原用户库；失败保持调用者事务可回滚。
// 【修改指南】实际SQL总变化次数和精确字段，不冒称整个服务端启动性能。
package org.jfzr.data;

import java.lang.reflect.InvocationTargetException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.HexFormat;
import java.nio.charset.StandardCharsets;

public final class SectorDefaultsWriteRegression {
  private static final String TABLE = "CREATE TABLE sector_frame_segment(stage_id TEXT NOT NULL,"
      + "sector_id TEXT NOT NULL,kind TEXT NOT NULL,frame_lo INTEGER NOT NULL,frame_hi INTEGER NOT NULL,"
      + "source TEXT NOT NULL,PRIMARY KEY(stage_id,sector_id,kind))";

  private static void require(boolean value, String detail) {
    if (!value) {
      throw new AssertionError(detail);
    }
  }

  private static void refresh(Connection connection) throws Exception {
    var method = GameplayMigration.class.getDeclaredMethod("registerSector01ReturnSegments", Connection.class);
    method.setAccessible(true);
    try {
      method.invoke(null, connection);
    } catch (InvocationTargetException failure) {
      if (failure.getCause() instanceof SQLException sql) {
        throw sql;
      }
      throw failure;
    }
  }

  private static int scalar(Connection connection, String sql) throws SQLException {
    try (var statement = connection.createStatement();
        var rows = statement.executeQuery(sql)) {
      require(rows.next(), "one result");
      return rows.getInt(1);
    }
  }

  private static String data(Connection connection) throws Exception {
    var digest = MessageDigest.getInstance("SHA-256");
    try (var statement = connection.createStatement();
        var rows = statement.executeQuery("SELECT stage_id,sector_id,kind,frame_lo,frame_hi,source"
            + " FROM sector_frame_segment ORDER BY stage_id,sector_id,kind")) {
      while (rows.next()) {
        for (int column = 1; column <= 6; column++) {
          digest.update(rows.getString(column).getBytes(StandardCharsets.UTF_8));
          digest.update((byte) 0);
        }
      }
    }
    return HexFormat.of().formatHex(digest.digest());
  }

  private static int changes(Connection connection) throws Exception {
    int first = scalar(connection, "SELECT total_changes()");
    refresh(connection);
    return scalar(connection, "SELECT total_changes()") - first;
  }

  private static void run(Connection db, String side) throws Exception {
    boolean modern = side.equals("new");
    int first = changes(db);
    int count = scalar(db, "SELECT count(*) FROM sector_frame_segment");
    require(scalar(db, "SELECT count(*) FROM sector_frame_segment WHERE sector_id='Sector01'"
        + " AND source='derived-sector01-return'") == 10, "all ten ordinary records");
    String expected = data(db);
    int warm = changes(db);
    require(expected.equals(data(db)), "exact warm values");
    require(warm == (modern ? 0 : 10), "warm SQLite writes");
    try (var statement = db.createStatement()) {
      statement.execute("UPDATE sector_frame_segment SET frame_lo=0 WHERE stage_id='Ep01Stage01'"
          + " AND sector_id='Sector01' AND kind='pre'");
    }
    int repair = changes(db);
    require(repair == (modern ? 1 : 10), "only changed row was written");
    require(expected.equals(data(db)), "exact repaired values");
    System.out.printf("SECTOR_DEFAULTS_ROWS %d %s%n", count, expected);
    System.out.printf("SECTOR_DEFAULTS_WRITES first=%d warm=%d repair=%d%n", first, warm, repair);
  }

  private static void ignoredWrite(String side) throws Exception {
    try (var db = DriverManager.getConnection("jdbc:sqlite::memory:");
        var statement = db.createStatement()) {
      statement.execute(TABLE);
      statement.execute("CREATE TRIGGER reject_one BEFORE INSERT ON sector_frame_segment"
          + " WHEN NEW.stage_id='Ep01Stage01' AND NEW.kind='pre' BEGIN SELECT RAISE(IGNORE); END");
      db.setAutoCommit(false);
      boolean refused = false;
      try {
        refresh(db);
      } catch (SQLException failure) {
        refused = true;
      }
      if (side.equals("new")) {
        require(refused, "ignored required insert is not success");
        db.rollback();
        require(scalar(db, "SELECT count(*) FROM sector_frame_segment") == 0, "all rows rolled back");
      } else {
        require(!refused && scalar(db, "SELECT count(*) FROM sector_frame_segment") == 9,
            "old transaction silently left missing ordinary rule");
        db.rollback();
      }
      System.out.println("SECTOR_DEFAULTS_IGNORED_REFUSED " + refused);
    }
  }

  public static void main(String[] args) throws Exception {
    String side = args[0];
    try (var db = DriverManager.getConnection("jdbc:sqlite::memory:");
        var statement = db.createStatement()) {
      statement.execute(TABLE);
      run(db, side);
    }
    ignoredWrite(side);
    Path path = Path.of(args[1]).toAbsolutePath().normalize();
    require(Files.isRegularFile(path) && !Files.isSymbolicLink(path)
        && path.getFileName().toString().equals("static-only.db")
        && path.getParent().getFileName().toString().startsWith("owned-sector-defaults-"),
        "independently copied static fixture");
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + path)) {
      require(scalar(db, "SELECT count(*) FROM account") == 0
          && scalar(db, "SELECT count(*) FROM game_character") == 0, "no player records");
      db.setAutoCommit(false);
      run(db, side);
      db.rollback();
    }
  }
}

/*
 * 【模块职责】把静态索引与逐条原 SQL、旧扇区读取器作交叉验证，不生成角色，不保存玩家数据。
 * 【上游入口与下游输出】zenith_stage_entry.py 传无玩家静态种子，只读校对重复行、缺列和全部扇区。
 * 【线程模型与不变量】每次 JVM 独立读库；另用内存库覆盖导入差异，关闭连接后继续验证快照。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新列必须验证文本父键、排序与空值；不可删除旧查询对照。
 */
package org.jfzr.game;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import org.jfzr.protocol.SdbSectorReader;

public final class StageEntryIndexRegression {
  private StageEntryIndexRegression() {}

  static void check(boolean value, String reason) {
    if (!value) {
      throw new AssertionError(reason);
    }
  }

  private static void edges() throws SQLException {
    StageEntryIndex index;
    try (var connection = DriverManager.getConnection("jdbc:sqlite::memory:");
        var statement = connection.createStatement()) {
      check(StageEntryIndex.read(connection) == null, "empty db");
      statement.execute("CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Level TEXT,"
          + " RandomSector_Enable TEXT, IsStageLevelByPlayer TEXT, StageType TEXT, MaxDailyPlayCount TEXT)");
      check(StageEntryIndex.read(connection) == null, "missing sector table");
      statement.execute("CREATE TABLE Sector(row_id INTEGER PRIMARY KEY, Id TEXT,"
          + " _parent_table TEXT, _parent_row_id TEXT)");
      check(StageEntryIndex.read(connection) == null, "empty import");
      statement.execute("INSERT INTO StageInfo VALUES(2,'St','12.7','true','false','STAGE',' 5 '),"
          + "(1,'St','9.2','false','false','VILLAGE','7'),(3,'X','invalid','TrUe','true','STAGE',NULL),"
          + "(4,NULL,'99','true','true','STAGE','9'),(5,'Blank','   ',NULL,NULL,NULL,NULL)");
      statement.execute("INSERT INTO Sector VALUES(1,'Entry','StageInfo','2'),(2,'Entry','StageInfo','1'),"
          + "(3,'Other','StageInfo','2'),(4,'Bad','StageInfo','01'),(5,'Wrong','Other','1'),"
          + "(6,NULL,'StageInfo','1'),(7,'Absent','StageInfo','4')");
      index = StageEntryIndex.read(connection);
      check(index.sectorId("St", "Entry") == 2, "stage order before sector order");
      check(index.sectorId("St", "Other") == 3, "later parent remains reachable");
      check(index.sectorId("St", "Bad") < 0, "must not cast textual child id");
      check(index.sectorId("St", "Wrong") < 0 && index.sectorId("st", "Entry") < 0, "wrong scope");
      check(index.sectorId("St", null) < 0, "SQL null");
      statement.execute("DROP TABLE StageInfo");
      statement.execute("CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT COLLATE NOCASE)");
      check(StageEntryIndex.read(connection) == null, "unexpected collation");
    }
    var first = new StageEntryIndex.Header(false, false, 9, "VILLAGE", "7");
    check(index.lookup("St").equals(first), "first row wins");
    check(index.lookup("X").randomSectors() && index.lookup("X").playerLevel(), "boolean flags");
    check(index.lookup("X").level() == 0 && index.lookup("Blank").level() == 0, "malformed levels");
  }

  private static int headers(Connection db, StageEntryIndex index) throws SQLException {
    String first = "SELECT RandomSector_Enable,IsStageLevelByPlayer,Level,StageType,MaxDailyPlayCount"
        + " FROM StageInfo WHERE Id=? ORDER BY row_id LIMIT 1";
    int count = 0;
    try (var query = db.createStatement();
        var all = query.executeQuery("SELECT DISTINCT Id FROM StageInfo WHERE Id IS NOT NULL");
        var original = db.prepareStatement(first)) {
      while (all.next()) {
        String stage = all.getString(1);
        original.setString(1, stage);
        try (var row = original.executeQuery()) {
          check(row.next(), "missing original stage header");
          var contract = new StageEntryIndex.Header(Boolean.parseBoolean(row.getString(1)),
              Boolean.parseBoolean(row.getString(2)), (int) row.getDouble(3), row.getString(4), row.getString(5));
          check(contract.equals(index.lookup(stage)), "header fields " + stage);
          count++;
        }
      }
    }
    return count;
  }

  private static int verifySectors(Connection database, StageEntryIndex index) throws SQLException {
    String sectors = "SELECT i.Id,s.Id FROM Sector s JOIN StageInfo i"
        + " ON s._parent_table='StageInfo' AND s._parent_row_id=CAST(i.row_id AS TEXT)"
        + " WHERE i.Id IS NOT NULL AND s.Id IS NOT NULL ORDER BY i.row_id,s.row_id";
    int count = 0;
    try (var statement = database.createStatement(); var all = statement.executeQuery(sectors)) {
      while (all.next()) {
        String stage = all.getString(1);
        String sector = all.getString(2);
        long original = SdbSectorReader.sectorRowId(database, stage, sector);
        check(original >= 0 && index.sectorId(stage, sector) == original, "sector binding " + stage);
        count++;
      }
    }
    return count;
  }

  public static void main(String[] args) throws Exception {
    edges();
    Path seed = Path.of(args[0]).toAbsolutePath();
    check(seed.getFileName().toString().equals("static-only.db"), "expected an isolated static seed");
    check(Files.isRegularFile(seed) && seed.toRealPath().equals(seed), "invalid seed");
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + seed.toUri() + "?mode=ro&immutable=1")) {
      long start = System.nanoTime();
      var index = StageEntryIndex.read(db);
      long duration = System.nanoTime() - start;
      check(index != null, "snapshot not activated");
      int groups = headers(db, index);
      int sectors = verifySectors(db, index);
      check(groups > 0 && sectors > 0, "no static data");
      System.out.println("ENTRY_STATIC " + ProcessHandle.current().pid() + " " + groups + " " + sectors
          + " " + duration);
    }
  }
}

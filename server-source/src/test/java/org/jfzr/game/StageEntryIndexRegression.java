/* 【模块职责】把静态索引与逐条原 SQL、旧扇区读取器作交叉验证，不生成角色，不保存玩家数据。
 * 【上游入口与下游输出】zenith_stage_entry.py 传无玩家静态种子，只读校对重复行、缺列和全部扇区。
 * 【线程模型与不变量】每次 JVM 独立读库；另用内存库覆盖导入差异，关闭连接后继续验证快照。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新列必须验证文本父键、排序与空值；不可删除旧查询对照。
 */

package org.jfzr.game;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jfzr.data.Database;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.protocol.SdbSectorReader;
import org.jfzr.protocol.WaveSpawner;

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

  private static void verifySqlLevelValues() throws SQLException {
    try (var db = DriverManager.getConnection("jdbc:sqlite::memory:"); var stmt = db.createStatement()) {
      createStageTables(stmt);
      var spellings = java.util.List.of("12junk", "0x1.ap2", "Infinity", "4.9e1extra", "   -7.3", "junk");
      for (int row = 0; row < spellings.size(); row++) {
        try (var insert = db.prepareStatement("INSERT INTO StageInfo(row_id,Id,Level) VALUES(?,?,?)")) {
          insert.setInt(1, row + 1);
          insert.setString(2, "stage" + row);
          insert.setString(3, spellings.get(row));
          insert.executeUpdate();
        }
      }
      var index = StageEntryIndex.read(db);
      check(headers(db, index) == spellings.size(), "every numeric spelling follows the normal SQLite reader");
    }
  }

  private static void createStageTables(Statement sql) throws SQLException {
    sql.execute("CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY,Id TEXT,Level TEXT,RandomSector_Enable TEXT,"
        + "IsStageLevelByPlayer TEXT,StageType TEXT,MaxDailyPlayCount TEXT,"
        + "StartingPosition TEXT,StartingRectangle TEXT,StartingSectorId TEXT)");
    sql.execute("CREATE TABLE Sector(row_id INTEGER PRIMARY KEY,Id TEXT,_parent_table TEXT,"
        + "_parent_row_id TEXT,SectorCenterPosition TEXT)");
  }

  private static Object call(Method method, Object target, Object[] arguments) throws Throwable {
    try {
      return method.invoke(target, arguments);
    } catch (InvocationTargetException cause) {
      throw cause.getCause();
    }
  }

  private static Statement watchHeaderRead(Statement statement, AtomicBoolean pending) {
    return (Statement) Proxy.newProxyInstance(Statement.class.getClassLoader(), new Class<?>[]{Statement.class},
        (proxy, method, arguments) -> {
          var result = call(method, statement, arguments);
          if (method.getName().equals("executeQuery")
              && arguments[0].toString().contains("FROM StageInfo t LEFT JOIN")) {
            pending.set(true);
          }
          return result;
        });
  }

  // The independent WAL writer commits strictly after header rows close and before the next real SQL query.
  private static Connection afterHeader(Connection db, Connection writer, AtomicBoolean switched) {
    var pending = new AtomicBoolean();
    return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
        (proxy, method, arguments) -> {
          if (!method.getName().equals("createStatement")) {
            return call(method, db, arguments);
          }
          if (pending.getAndSet(false) && switched.compareAndSet(false, true)) {
            try (var update = writer.createStatement()) {
              update.executeUpdate("UPDATE StageInfo SET Level='9',StartingPosition='(9,9)' WHERE Id='one'");
            }
          }
          return watchHeaderRead((Statement) call(method, db, arguments), pending);
        });
  }

  private static void verifyReadGeneration(Path directory, boolean coherent) throws Exception {
    Path file = directory.toRealPath().resolve("catalog-generation.db");
    check(Files.notExists(file), "a new test database is required");
    try (var owner = new Database(file.toString());
        var reader = owner.open();
        var writer = DriverManager.getConnection("jdbc:sqlite:" + file); var sql = reader.createStatement()) {
      sql.execute("PRAGMA journal_mode=WAL");
      createStageTables(sql);
      sql.execute("INSERT INTO StageInfo(row_id,Id,Level,StartingPosition,StartingSectorId)"
          + " VALUES(1,'one','5','(1,1)','entry')");
      sql.execute("INSERT INTO Sector VALUES(1,'entry','StageInfo','1','(0,3,0)')");
      var switched = new AtomicBoolean();
      var observed = afterHeader(reader, writer, switched);
      var stageInfos = new StageInfoDao(owner);
      var index = readGeneration(observed, stageInfos, coherent);
      check(switched.get(), "second client did not commit between catalog reads");
      int firstLevel = index.lookup("one").level();
      float firstX = stageInfos.startingPosition("one")[0];
      System.out.printf("STAGE_READ_GENERATION level=%d spawn=%.0f%n", firstLevel, firstX);
      check(firstLevel == 5 && firstX == 1, "mixed header and spawn generations");
      try (var later = owner.open()) {
        var fresh = new StageInfoDao(owner);
        check(readGeneration(later, fresh, coherent).lookup("one").level() == 9
            && fresh.startingPosition("one")[0] == 9, "next snapshot must see the committed update");
      }
    }
  }

  private static StageEntryIndex readGeneration(Connection reader, StageInfoDao stageInfos, boolean coherent)
      throws Exception {
    if (coherent) {
      var method = GameCatalogIndexes.class.getDeclaredMethod(
          "preloadStageProjection", Connection.class, StageInfoDao.class);
      return (StageEntryIndex) method.invoke(null, reader, stageInfos);
    }
    // Exact former production call sequence, on the original DAO and real JDBC connection.
    var index = StageEntryIndex.read(reader);
    stageInfos.preloadExploration(reader);
    if (index != null) {
      stageInfos.preloadStartingPositions(reader);
    }
    return index;
  }

  private static void verifyLiveStageLevels(Path directory) throws Exception {
    Path file = directory.resolve("only-catalog-and-test-character.db");
    check(Files.notExists(file), "own empty stage-rule database required");
    try (var db = new Database(file.toString());
        var connection = db.open();
        var sql = connection.createStatement()) {
      createStageTables(sql);
      sql.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY,level INTEGER)");
      sql.execute("INSERT INTO game_character VALUES(17,37),(23,0)");
      var levels = new StageInfoDao(db);
      verifyFixedSpellings(connection, levels);
      sql.execute("INSERT INTO StageInfo(row_id,Id,Level,IsStageLevelByPlayer)"
          + " VALUES(99,'scaled','999','TRUE')");
      check(levels.stageLevel("scaled") == 999 && levels.effectiveStageLevel("scaled", 17) == 37,
          "player-scaled rule ignored the selected test character");
      verifyInvalidRole(levels, 23);
      verifyInvalidRole(levels, 410);
      check(levels.stageLevel(null) == 0 && levels.stageLevel("no-stage") == 0
          && levels.effectiveStageLevel("no-stage", 17) == 0 && levels.stageByRowId(410) == null,
          "missing stage is not a valid row");
      System.out.println("STAGE_LEVELS 11 fixed spellings, 2 missing roles, 1 valid scaled role, missing stages");
    }
  }

  private static void verifyFixedSpellings(Connection connection, StageInfoDao levels) throws Exception {
    String[] spellings = {null, "", "   ", "-7.3", "0x1.ap2", "3e2", "Infinity",
        "-Infinity", "NaN", "12junk", "19"};
    int[] expected = {0, 0, 0, -7, 6, 300, Integer.MAX_VALUE, Integer.MIN_VALUE, 0, 0, 19};
    String sql = "INSERT INTO StageInfo(row_id,Id,Level,IsStageLevelByPlayer) VALUES(?,?,?,'false')";
    try (var insert = connection.prepareStatement(sql)) {
      for (int row = 0; row < spellings.length; row++) {
        String stage = "owned-" + row;
        insert.setInt(1, row + 1);
        insert.setString(2, stage);
        insert.setString(3, spellings[row]);
        insert.executeUpdate();
        int effective = levels.effectiveStageLevel(stage, 17);
        check(stage.equals(levels.stageByRowId(row + 1)), "selected row identity");
        check(levels.stageLevel(stage) == expected[row] && effective == expected[row],
            "stored fixed base and effective level differ for " + spellings[row]);
      }
    }
  }

  private static void verifyInvalidRole(StageInfoDao levels, int role) {
    try {
      levels.effectiveStageLevel("scaled", role);
      throw new AssertionError("missing/zero-level test character accepted");
    } catch (IllegalStateException rejected) {
      check("Stage level requires a selected character".equals(rejected.getMessage()),
          "lost the stage rule cause");
    }
  }

  public static void main(String[] args) throws Exception {
    if (args.length == 3 && "--ordinary-levels".equals(args[0])) {
      WaveSpawner.bindResourceRoot(args[2]);
      verifyLiveStageLevels(Path.of(args[1]));
      return;
    }
    if (args.length == 2 && args[0].startsWith("--stage-projection-")) {
      verifyReadGeneration(Path.of(args[1]), args[0].equals("--stage-projection-snapshot"));
      return;
    }
    edges();
    verifySqlLevelValues();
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

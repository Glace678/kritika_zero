// 【模块职责】普通副本离开据点的 SQLite 实际落盘、错误文本和返回点隔离测试。
// 【上游入口】原 Phase18GuildEquipmentParity 的同一普通出发测试模式。
// 【不变量】只使用新合成库，不读取玩家、原版客户端或系统输入。
// 【复核】保留原受控触发器、错误值和下一次真实写入。
package org.jfzr.data.dao;

import java.nio.file.Path;
import org.jfzr.data.Database;

final class StageDepartureRegression {
  private StageDepartureRegression() {}

  private static void departureSchema(Database db) throws Exception {
    sql(db, "CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY,Id TEXT,StageType TEXT)",
        "CREATE TABLE Sector(_parent_table TEXT,_parent_row_id TEXT,Id TEXT)",
        "CREATE TABLE character_dungeon_entry(id INTEGER PRIMARY KEY,character_id INTEGER,stage_id TEXT,"
            + "difficulty TEXT,origin_village TEXT,origin_sector TEXT,origin_x REAL,origin_y REAL,origin_z REAL)",
        "CREATE TABLE write_log(note TEXT)", "INSERT INTO StageInfo VALUES(1,'Harbor','VILLAGE'),(2,'Field','STAGE')",
        "INSERT INTO Sector VALUES('StageInfo','1','Pier'),('StageInfo','2','Gate')");
  }

  static void verify(Path folder, String mode) throws Exception {
    try (var db = new Database(folder.resolve("departure.sqlite").toString())) {
      departureSchema(db);
      var service = new StageLicenseDao(db);
      var hit = new StageLicenseDao.ReturnPoint(77, "Harbor", "Pier", 1.25f, 0f, -2.5f);
      service.recordEntry(77, "Trial", "Normal", "Harbor", hit);
      check(hit.equals(service.latestOriginPoint(77, "Harbor")), "unchanged authored departure");
      check(service.latestOriginPoint(78, "Harbor") == null, "another role's return point");
      if (!mode.equals("departure-text")) {
        rejectedDeparture(db, service);
      }
      sql(db, "UPDATE character_dungeon_entry SET origin_x='not-a-number'");
      check(service.latestOriginPoint(77, "Harbor") == null, "malformed SQLite text became a real zero");
      service.recordEntry(77, "Trial", "Normal", "Harbor", hit);
      check(hit.equals(service.latestOriginPoint(77, "Harbor")), "valid next departure not recovered");
      var invalidStage = new StageLicenseDao.ReturnPoint(77, "Field", "Gate", 1, 2, 3);
      service.recordEntry(77, "Trial", "Normal", "Field", invalidStage);
      check(service.latestOriginPoint(77, "Harbor") == null, "borrowed an older point across villages");
      check(service.latestOriginPoint(77, "Field") == null, "accepted a non-village sector");
      System.out.println("DEPARTURE real SQLite: finite origin, ignored write+side effects, text, retry, "
          + "owners and sectors");
    }
  }

  private static void rejectedDeparture(Database db, StageLicenseDao service) throws Exception {
    sql(db, "CREATE TRIGGER skip_entry BEFORE INSERT ON character_dungeon_entry "
        + "BEGIN INSERT INTO write_log VALUES('late'); SELECT RAISE(IGNORE); END");
    try {
      service.recordEntry(77, "Trial", "Normal", "Field");
      throw new AssertionError("ignored departure reported as recorded");
    } catch (IllegalStateException failure) {
      check(failure.getCause() instanceof java.sql.SQLException, "lost departure failure");
    }
    check(count(db, "SELECT count(*) FROM write_log") == 0, "unrecorded departure committed a side effect");
    check("Harbor".equals(service.latestOriginVillage(77)), "previous village lost");
    sql(db, "DROP TRIGGER skip_entry");
  }

  private static void sql(Database db, String... commands) throws Exception {
    try (var connection = db.open(); var query = connection.createStatement()) {
      for (String command : commands) {
        query.execute(command);
      }
    }
  }

  private static int count(Database db, String sql) throws Exception {
    try (var connection = db.open();
        var query = connection.createStatement();
        var rows = query.executeQuery(sql)) {
      check(rows.next(), "missing fixture row");
      return rows.getInt(1);
    }
  }

  private static void check(boolean okay, String reason) {
    if (!okay) {
      throw new AssertionError(reason);
    }
  }
}

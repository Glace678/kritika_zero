// 【模块职责】由原正常Database/SdbImporter入口验证真实关卡父表与重复修复。
// 【上游与输出】仅独立原始静态XML投影；原生产JOIN应可完整返回所有Sector。
// 【不变量】零玩家、原行不更新、根父表NULL、实际父row_id与来源文件一致。
// 【修改指南】普通首次导入与已有盖章旧库升级必须真实可运行，不替代原版游戏。
package org.jfzr.data.sdb;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import org.jfzr.data.Database;

public final class SdbParentTablesRegression {
  private static void require(boolean valid, String reason) {
    if (!valid) {
      throw new AssertionError(reason);
    }
  }

  private static Path station(String argument) {
    Path path = Path.of(argument).toAbsolutePath().normalize();
    require(path.getFileName().toString().equals("static-only.db")
        && path.getParent().getFileName().toString().startsWith("owned-stage-parent-")
        && !Files.isSymbolicLink(path), "fresh or copied private static projection");
    return path;
  }

  private static int scalar(Database database, String sql) throws SQLException {
    try (var connection = database.open();
        var statement = connection.createStatement();
        var rows = statement.executeQuery(sql)) {
      require(rows.next(), "one ordinary static row");
      return rows.getInt(1);
    }
  }

  private static void verify(Database database) throws SQLException {
    require(scalar(database, "SELECT count(*) FROM account") == 0
        && scalar(database, "SELECT count(*) FROM game_character") == 0, "no player rows");
    int stages = scalar(database, "SELECT count(*) FROM StageInfo");
    int sectors = scalar(database, "SELECT count(*) FROM Sector");
    require(stages > 500 && sectors > 1800, "actual complete authored stage projection");
    require(scalar(database, "SELECT count(*) FROM StageInfo WHERE _parent_table IS NULL") == stages,
        "ordinary roots remain null");
    int joined = scalar(database, "SELECT count(*) FROM Sector s JOIN StageInfo t"
        + " ON s._parent_table='StageInfo' AND s._parent_row_id=CAST(t.row_id AS TEXT)"
        + " WHERE s.src_file=t.src_file");
    require(joined == sectors, "ordinary same-source StageInfo/Sector parent query");
    System.out.println("SDB_PARENT_TABLES_REAL " + stages + " " + sectors + " " + joined);
  }

  public static void main(String[] args) throws Exception {
    Path path = station(args[1]);
    try (var database = new Database(path.toString())) {
      database.applySchema();
      if (args[0].equals("fresh")) {
        new SdbImporter(database).importAll(Path.of(args[2]));
      }
      verify(database);
      database.applySchema();
      int version = scalar(database, "PRAGMA schema_version");
      database.applySchema();
      require(scalar(database, "PRAGMA schema_version") == version, "warm schema unchanged");
      verify(database);
    }
  }
}

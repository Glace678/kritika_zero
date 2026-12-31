// 【模块职责】验证已盖章静态父表迁移的原子性、旧值保留以及未盖章隔离。
// 【上游与输出】实际Database.applySchema、SdbImporter自造最小静态XML，以及指定独立真实静态副本。
// 【不变量】未盖章数据不动、旧明确父表不重写、源字段冲突和跨源父记录拒收，同事务回滚。
// 【修改指南】不操作任意既有数据库，真实副本需固定私有目录和静态文件名。
package org.jfzr.data.sdb;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import org.jfzr.data.Database;

public final class SdbParentTablesBoundaryRegression {
  private static final String META = "row_id INTEGER PRIMARY KEY,src_file TEXT,"
      + "_parent_type TEXT,_parent_row_id TEXT,_ordinal TEXT";

  private static void require(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError(reason);
    }
  }

  private static void execute(Database database, String... sql) throws SQLException {
    try (var connection = database.open();
        var statement = connection.createStatement()) {
      for (String query : sql) {
        statement.execute(query);
      }
    }
  }

  private static int count(Database database, String sql) throws SQLException {
    try (var connection = database.open();
        var statement = connection.createStatement();
        var rows = statement.executeQuery(sql)) {
      require(rows.next(), "one scalar");
      return rows.getInt(1);
    }
  }

  private static void seed(Database database, String childColumns) throws SQLException {
    execute(database, "CREATE TABLE sdb_source_import_state(source_file TEXT PRIMARY KEY,sha256 TEXT)",
        "INSERT INTO sdb_source_import_state VALUES('a.xml','owned-a'),('b.xml','owned-b')",
        "CREATE TABLE sdb_source_field_map(table_name TEXT,raw_path TEXT,column_name TEXT)",
        "CREATE TABLE Parent(" + META + ")",
        "INSERT INTO Parent VALUES(1,'a.xml','','0','0'),(2,'b.xml','','0','0')",
        "CREATE TABLE Child(" + META + childColumns + ")");
  }

  private static void preservation(Path directory) throws Exception {
    try (var database = new Database(directory.resolve("preserve.db").toString())) {
      seed(database, ",_parent_table TEXT");
      execute(database, "INSERT INTO Child VALUES"
          + "(1,'a.xml','Apple::Sdb::Parent','1','0',NULL),"
          + "(2,'a.xml','Apple::Sdb::Parent','1','1','OwnedExplicit'),"
          + "(3,'uncommitted.xml','Apple::Sdb::Parent','1','0',NULL)",
          "CREATE TABLE Uncommitted(" + META + ")",
          "INSERT INTO Uncommitted VALUES(1,'uncommitted.xml','Apple::Sdb::Parent','1','0')");
      database.applySchema();
      require(count(database, "SELECT count(*) FROM Child WHERE row_id=1 AND _parent_table='Parent'") == 1,
          "one committed row populated");
      require(count(database, "SELECT count(*) FROM Child WHERE row_id=2 AND _parent_table='OwnedExplicit'") == 1,
          "explicit value preserved");
      require(count(database, "SELECT count(*) FROM Child WHERE row_id=3 AND _parent_table IS NULL") == 1,
          "uncommitted row untouched");
      require(count(database, "SELECT count(*) FROM pragma_table_info('Uncommitted') WHERE name='_parent_table'") == 0,
          "unstamped table untouched");
      require(count(database, "SELECT count(*) FROM Parent WHERE _parent_table IS NULL") == 2,
          "root remains null");
      int version = count(database, "PRAGMA schema_version");
      database.applySchema();
      require(version == count(database, "PRAGMA schema_version"), "warm no schema rewrite");
    }
  }

  private static void expectFailure(Database database) throws Exception {
    boolean failed = false;
    try {
      database.applySchema();
    } catch (IllegalStateException expected) {
      failed = true;
    }
    require(failed, "invalid existing parent layout must refuse");
    require(count(database, "SELECT count(*) FROM sqlite_schema WHERE name='sdb_source_parent_layout'") == 0,
        "migration marker not saved on failure");
    require(count(database, "SELECT count(*) FROM pragma_table_info('AAChild') WHERE name='_parent_table'") == 0,
        "earlier valid table schema rolled back");
  }

  private static void failure(Path directory, String kind) throws Exception {
    try (var database = new Database(directory.resolve(kind + ".db").toString())) {
      seed(database, kind.equals("collision") ? ",_parent_table TEXT" : "");
      execute(database, "CREATE TABLE AAChild(" + META + ")",
          "INSERT INTO AAChild VALUES(1,'a.xml','Apple::Sdb::Parent','1','0')");
      if (kind.equals("collision")) {
        execute(database, "INSERT INTO Child VALUES(1,'a.xml','Apple::Sdb::Parent','1','0','authored raw')",
            "INSERT INTO sdb_source_field_map VALUES('Child','rawSource','_parent_table')");
      } else {
        String link = kind.equals("cross-source") ? "2" : "999";
        execute(database, "INSERT INTO Child VALUES(1,'a.xml','Apple::Sdb::Parent','" + link + "','0')");
      }
      expectFailure(database);
    }
  }

  private static void fresh(Path directory) throws Exception {
    Path xml = Files.createDirectory(directory.resolve("xml"));
    Files.writeString(xml.resolve("own.xml"), """
        <allm><Items type="array">
          <item type="Apple::Sdb::Parent"><Id type="string" value="first"/>
            <_parent_table type="string" value="authored raw"/>
            <Children type="array"><item type="Apple::Sdb::Child"><Id type="string" value="one"/></item></Children>
          </item>
          <item type="Apple::Sdb::PARENT"><Id type="string" value="second"/>
            <Children type="array"><item type="Apple::Sdb::Child"><Id type="string" value="two"/></item></Children>
          </item>
        </Items></allm>
        """);
    try (var database = new Database(directory.resolve("fresh.db").toString())) {
      database.applySchema();
      new SdbImporter(database).importAll(xml);
      require(count(database, "SELECT count(*) FROM Child WHERE _parent_table='Parent'") == 2,
          "physical canonical case preserved");
      require(count(database, "SELECT count(*) FROM Parent WHERE _parent_table IS NULL") == 2,
          "new authored roots remain null");
      require(count(database, "SELECT count(*) FROM Parent WHERE f__parent_table='authored raw'") == 1,
          "new real raw field mapped independently");
    }
  }

  private static void normal(String argument) throws Exception {
    Path path = Path.of(argument).toAbsolutePath().normalize();
    require(Files.isRegularFile(path) && !Files.isSymbolicLink(path)
        && path.getFileName().toString().equals("static-only.db")
        && path.getParent().getFileName().toString().startsWith("owned-stage-parent-boundary-"),
        "only private static test copy");
    try (var database = new Database(path.toString())) {
      require(count(database, "SELECT count(*) FROM account") == 0
          && count(database, "SELECT count(*) FROM game_character") == 0, "zero players");
      database.applySchema();
      System.out.println("SDB_PARENT_BOUNDARY_NORMAL");
    }
  }

  public static void main(String[] args) throws Exception {
    if (args.length == 1) {
      normal(args[0]);
      return;
    }
    Path directory = Files.createTempDirectory("sdb-owned-parent-boundary-");
    preservation(directory);
    fresh(directory);
    for (String kind : new String[]{"missing", "cross-source", "collision"}) {
      failure(directory, kind);
    }
    System.out.println("SDB_PARENT_BOUNDARY_SYNTHETIC five controls");
  }
}

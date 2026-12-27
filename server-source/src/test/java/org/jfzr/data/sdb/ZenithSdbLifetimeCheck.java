/* 【模块职责】验证导入批次的收尾失败不会掩盖原错，合成 XML 回放与事务回滚可重试。
 * 【上游入口与下游输出】直接运行 SdbImporter.importAll，并在新建空库中独立查询行和来源标记。
 * 【线程模型与不变量】独占临时目录，真实 SQLite 事务；测试结束核对借出句柄为零。
 * 【安全修改指南（供人类与轻量 AI 阅读）】保留原始解析异常、后续释放异常及日志顺序；不接收游戏库路径。
 */

package org.jfzr.data.sdb;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import org.jfzr.data.Database;

public final class ZenithSdbLifetimeCheck {
  private ZenithSdbLifetimeCheck() {}

  private static void expect(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError(label);
    }
  }

  private static void allClosers() {
    var parser = new IOException("parse");
    var first = new SQLException("first");
    var second = new SQLException("second");
    var order = new StringBuilder();
    AutoCloseable partA = () -> {
      order.append("A");
      throw first;
    };
    AutoCloseable partB = () -> {
      order.append("B");
      throw second;
    };
    AutoCloseable partC = () -> order.append("C");
    var items = List.of(partA, partB, partC);
    try (AutoCloseable pending = () -> SdbImporter.closeStatements(items)) {
      throw parser;
    } catch (Exception error) {
      expect(error == parser && error.getSuppressed().length == 1, "parse failure hidden");
      expect(error.getSuppressed()[0] == first, "first release failure hidden");
      expect(first.getSuppressed().length == 1 && first.getSuppressed()[0] == second, "second lost");
      expect(order.toString().equals("ABC"), "not all closed");
    }
  }

  private static int count(Database db, String table) throws SQLException {
    try (var connection = db.open();
        var statement = connection.createStatement();
        var row = statement.executeQuery("SELECT count(*) FROM " + table)) {
      expect(row.next(), "empty count");
      return row.getInt(1);
    }
  }

  private static void apply(Database db, String ddl) throws SQLException {
    try (var connection = db.open(); var statement = connection.createStatement()) {
      statement.execute(ddl);
    }
  }

  private static void checkCounts(Database db, int rows) throws SQLException {
    expect(count(db, "ProjectionSample") == rows, "unexpected number of equipment rows");
    expect(count(db, "sdb_source_import_state") == rows, "table and provenance disagree");
    for (int handles : db.openLeaseCounts()) {
      expect(handles == 0, "borrowed handles after import");
    }
  }

  private static void importTwice(Database db, Path source) throws Exception {
    var importer = new SdbImporter(db);
    String doc = "<root><item type=\"Trial::ProjectionSample\"><Id value=\"sample\"/></item></root>";
    var original = source.resolve("first.xml");
    Files.writeString(original, doc);
    importer.importAll(source);
    importer.importAll(source);
    checkCounts(db, 1);

    apply(db, "CREATE TRIGGER reject_stamp BEFORE INSERT ON sdb_source_import_state "
        + "BEGIN SELECT RAISE(ABORT,'rollback source'); END");
    Files.writeString(source.resolve("second.xml"), doc.replace("sample", "second"));
    try {
      importer.importAll(source);
      throw new AssertionError("expected provenance failure");
    } catch (IllegalStateException failure) {
      expect(failure.getCause() instanceof SQLException, "wrong provenance error");
      expect(failure.getCause().getMessage().contains("rollback source"), "wrong constraint");
    }
    checkCounts(db, 1);
    apply(db, "DROP TRIGGER reject_stamp");
    importer.importAll(source);
    checkCounts(db, 2);
    Files.writeString(original, doc.replace("sample", "changed"));
    try {
      importer.importAll(source);
      throw new AssertionError("changed source was silently reused");
    } catch (IllegalStateException expected) {
      expect(expected.getCause().getMessage().startsWith("Changed catalog"), "unexpected catalog error");
    }
    checkCounts(db, 2);
  }

  private static long number(Database db, String sql) throws SQLException {
    try (var connection = db.open();
        var statement = connection.createStatement();
        var row = statement.executeQuery(sql)) {
      expect(row.next(), "empty scalar");
      return row.getLong(1);
    }
  }

  private static void parentRollbackReport(Path folder) throws Exception {
    try (var db = new Database(folder.resolve("parent-only.db").toString())) {
      apply(db, "CREATE TABLE Child(row_id INTEGER PRIMARY KEY,_parent_type,_parent_row_id)");
      apply(db, "INSERT INTO Child VALUES(1,'Source::Parent','7')");
      // An old ordinary table happens to occupy the intended index name.
      apply(db, "CREATE TABLE idx_Child_parent(previous_value)");
      apply(db, "INSERT INTO idx_Child_parent VALUES(42)");
      var builder = new RelationBuilder(db);
      var failed = builder.build();
      expect(number(db, "SELECT COUNT(*) FROM pragma_table_info('Child') WHERE name='_parent_table'") == 0,
          "failed parent batch left a partial column");
      expect(number(db, "SELECT previous_value FROM idx_Child_parent") == 42, "existing table overwritten");
      expect(failed.parentTables() == 0 && failed.parentIndexes() == 0,
          "failed parent transaction reported a column or index that never committed");
      apply(db, "DROP TABLE idx_Child_parent");
      var recovered = builder.build();
      expect(recovered.parentTables() == 1 && recovered.parentIndexes() == 1, "retry counts");
      expect(number(db, "SELECT COUNT(*) FROM sqlite_schema WHERE type='index' AND name='idx_Child_parent'") == 1,
          "missing real index after retry");
      expect(number(db, "SELECT COUNT(*) FROM Child WHERE _parent_table='Parent'") == 1,
          "source owner was not filled");
      apply(db, "UPDATE Child SET _parent_table='curated'");
      var repeat = builder.build();
      expect(repeat.parentTables() == 0 && repeat.parentIndexes() == 1, "unchanged batch counts");
      expect(number(db, "SELECT COUNT(*) FROM Child WHERE _parent_table='curated'") == 1, "lost curated owner");
    }
  }

  private static void relationReplacement(Database db) throws Exception {
    apply(db, "CREATE TABLE CashOptionTable(Id TEXT, Item_row_id INTEGER)");
    apply(db, "INSERT INTO CashOptionTable VALUES('present',17),('orphan',28)");
    apply(db, "CREATE TABLE ItemInfo(Id TEXT)");
    apply(db, "INSERT INTO ItemInfo VALUES('present')");
    apply(db, "CREATE VIEW v_shop AS SELECT 314 AS previous");

    var builder = new RelationBuilder(db);
    var first = builder.build();
    long retained = number(db, "SELECT COUNT(*) FROM CashOptionTable WHERE Item_row_id IN (17,28)");
    boolean savedView = number(db, "SELECT COUNT(*) FROM sqlite_master WHERE type='view' "
        + "AND name='v_shop' AND sql LIKE '%314%'") == 1;
    System.out.printf("RELATIONS interrupted retained=%d savedView=%s preparedViews=%d%n",
        retained, savedView, first.views());
    expect(retained == 2, "one failed pointer class erased existing mappings");
    expect(savedView && number(db, "SELECT previous FROM v_shop") == 314,
        "SQLite accepted an unusable replacement for the prior view");
    expect(first.views() == 0, "unqueryable views counted as rebuilt");

    apply(db, "ALTER TABLE ItemInfo ADD COLUMN row_id INTEGER");
    apply(db, "UPDATE ItemInfo SET row_id=9 WHERE Id='present'");
    apply(db, "INSERT INTO ItemInfo VALUES('present',31)");
    for (int pass = 0; pass < 2; pass++) {
      builder.build();
      expect(number(db, "SELECT Item_row_id FROM CashOptionTable WHERE Id='present'") == 9,
          "valid retry must use first target in declared order");
      expect(number(db, "SELECT count(*) FROM CashOptionTable WHERE Id='orphan' AND Item_row_id IS NULL") == 1,
          "stale mapping retained after a successful replacement");
      expect(number(db, "SELECT previous FROM v_shop") == 314, "later rebuild lost working view");
    }
    System.out.println("RELATIONS retry twice matched=9 orphan=NULL savedView=314");
  }

  private static void separateSourceCommits(Path folder) throws Exception {
    Path inputs = Files.createDirectory(folder.resolve("three-sources"));
    String first = "<root><item type=\"Trial::ProjectionSample\"><Id value=\"first\"/></item></root>";
    try (var db = new Database(folder.resolve("three-only.db").toString())) {
      var importer = new SdbImporter(db);
      expect(importer.importAll(inputs).isEmpty(), "empty directory changed its result");
      expect(number(db, "SELECT count(*) FROM sqlite_schema WHERE name='sdb_source_import_state'") == 0,
          "empty import wrote metadata");
      Files.writeString(inputs.resolve("01.xml"), first);
      Files.writeString(inputs.resolve("02.xml"), "<root><item>");
      Files.writeString(inputs.resolve("03.xml"), first.replace("first", "third"));
      try {
        importer.importAll(inputs);
        throw new AssertionError("invalid middle source was accepted");
      } catch (IllegalStateException failed) {
        expect(failed.getMessage().endsWith("02.xml"), "wrong failing source");
      }
      checkCounts(db, 1);
      expect(number(db, "SELECT count(*) FROM ProjectionSample WHERE Id='first'") == 1,
          "the last committed source was not preserved");
      Files.writeString(inputs.resolve("02.xml"), first.replace("first", "second"));
      importer.importAll(inputs);
      importer.importAll(inputs);
      checkCounts(db, 3);
      expect(number(db, "SELECT count(DISTINCT Id) FROM ProjectionSample") == 3,
          "ordinary retry duplicated or skipped a source");
    }
  }

  private static void classifiedShops(Path directory) throws Exception {
    var file = directory.resolve("only-shop-definitions.db");
    expect(Files.notExists(file), "shop fixture requires a new isolated database");
    try (var db = new Database(file.toString())) {
      apply(db, "CREATE TABLE ShopInfo(row_id INTEGER PRIMARY KEY,Id TEXT,src_file TEXT,Region TEXT,IsCanonical INTEGER)");
      apply(db, "INSERT INTO ShopInfo(row_id,Id,src_file) VALUES(1,'A','base.xml'),(2,'A','Shop_CN_1.xml'),"
          + "(3,'A','Shop_CN_2.xml'),(4,'a','other.xml'),(5,NULL,'base.xml'),(6,NULL,'Shop_CN.xml'),"
          + "(7,'','empty_CN.xml'),(8,'B','base.xml')");
      apply(db, "CREATE TABLE marks_seen(id INTEGER)");
      apply(db, "CREATE TRIGGER record_classification AFTER UPDATE OF IsCanonical ON ShopInfo"
          + " BEGIN INSERT INTO marks_seen VALUES(NEW.row_id); END");
      var builder = new RelationBuilder(db);
      for (int pass = 1; pass <= 2; pass++) {
        builder.build();
        verifyClassifiedRows(db);
        expect(number(db, "SELECT count(*) FROM marks_seen") == 16L * pass,
            "classification changed the observable reset and rowwise update count");
      }
      System.out.println("CLASSIFIED_SHOPS 8 rows, 5 canonical, two rebuilds produce 32 observed updates");
    }
  }

  private static void verifyClassifiedRows(Database db) throws Exception {
    int[] selected = {0, 1, 0, 1, 0, 1, 1, 1};
    String[] regions = {"BASE", "CN", "CN", "BASE", "BASE", "CN", "CN", "BASE"};
    String sorted = "SELECT row_id,Region,IsCanonical FROM ShopInfo ORDER BY row_id";
    try (var connection = db.open();
        var query = connection.createStatement();
        var rows = query.executeQuery(sorted)) {
      for (int row = 0; row < regions.length; row++) {
        expect(rows.next() && rows.getInt(1) == row + 1 && regions[row].equals(rows.getString(2))
            && selected[row] == rows.getInt(3), "shop source or canonical tie order changed at " + row);
      }
      expect(!rows.next(), "unrelated shop row was inserted");
    }
  }

  public static void main(String[] args) throws Exception {
    if (args.length == 2 && "--ordinary-shops".equals(args[0])) {
      classifiedShops(Path.of(args[1]));
      return;
    }
    expect(args.length == 1, "dedicated scratch folder required");
    allClosers();
    var folder = Files.createTempDirectory(Path.of(args[0]), "catalog-");
    parentRollbackReport(folder);
    separateSourceCommits(folder);
    try (var db = new Database(folder.resolve("only.db").toString())) {
      importTwice(db, Files.createDirectory(folder.resolve("inputs")));
      relationReplacement(db);
    }
    System.out.println("SDB: stable rows 1/1/2/2, all handles returned, 2 suppressed causes preserved");
  }
}

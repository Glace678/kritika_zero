// 【模块职责】核对普通自有消耗品静态目录初次写盘的完整性与失败回滚。
// 【上游入口与下游输出】调用已有静态目录导入入口，输出隔离 SQLite 精确断言。
// 【线程模型与不变量】仅手写临时静态表；既有定义不覆盖；失败不发布完成标记。
// 【安全修改指南（供人类与轻量 AI 阅读）】不读取真实角色或修复日志；同时测正常重复来源。
import java.lang.reflect.InvocationTargetException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

public final class ConsumableCatalogAtomicRegression {
  private ConsumableCatalogAtomicRegression() {}

  public static void main(String[] args) throws Exception {
    run(args[0]);
  }

  private static void run(String mode) throws Exception {
    Path root = Files.createTempDirectory("owned-consumable-catalog-");
    writeSources(root);
    try (var connection = DriverManager.getConnection("jdbc:sqlite::memory:");
        var sql = connection.createStatement()) {
      prepare(sql);
      if (mode.equals("covered-xml")) {
        require(importAndCommit(connection, sql, root), "initial seed failed");
        checkCoveredSources(connection, sql, root);
        System.out.println("PASS populated consumables: two encodings, late XML errors, retry");
        return;
      }
      if (!mode.equals("normal")) {
        String trigger = failureTrigger(mode);
        sql.execute(trigger);
        require(!importAndCommit(connection, sql, root), "old false successful import: " + mode);
        require(count(sql, "consumable_item_definition") == 1
            && count(sql, "consumable_package_definition") == 1
            && count(sql, "gameplay_import_state") == 0, "failed import leaked static writes");
        require(value(sql, "SELECT definition_xml FROM consumable_item_definition").equals("local-item"),
            "existing local definition overwritten on rollback");
        sql.execute("DROP TRIGGER owned_failure");
      }
      require(importAndCommit(connection, sql, root), "normal import or retry failed");
      verifyComplete(sql);
      System.out.println("PASS ordinary consumable catalog atomic " + mode);
    } finally {
      for (String name : List.of("items.xml", "other.xml", "pack.xml")) {
        Files.deleteIfExists(root.resolve(name));
      }
      Files.deleteIfExists(root);
    }
  }

  private static void checkCoveredSources(Connection connection, Statement sql, Path root) throws Exception {
    for (String name : List.of("items.xml", "pack.xml")) {
      Path file = root.resolve(name);
      String original = Files.readString(file);
      var charset = name.equals("items.xml") ? java.nio.charset.StandardCharsets.UTF_8
          : java.nio.charset.StandardCharsets.UTF_16LE;
      sql.execute("DELETE FROM gameplay_import_state");
      Files.writeString(file, "\ufeff" + original + "<unfinished>", charset);
      require(!importAndCommit(connection, sql, root, org.xml.sax.SAXParseException.class),
          "fully populated catalog accepted an unfinished XML tail: " + name);
      require(count(sql, "gameplay_import_state") == 0, "failed XML issued an import receipt");
      require(count(sql, "consumable_item_definition") == 2
          && count(sql, "consumable_package_definition") == 2, "a failed covered source changed rows");
      Files.writeString(file, "\ufeff" + original, charset);
      require(importAndCommit(connection, sql, root), "valid covered source did not recover: " + name);
      verifyComplete(sql);
    }
  }

  private static void writeSources(Path root) throws Exception {
    Files.writeString(root.resolve("items.xml"), """
        <allm><Items><item type="Apple::ItemInfo"><Id value="existing_item"/>
          <UsableInfo value="existing-source"/></item>
          <item type="Apple::ItemInfo"><Id value="new_item"/><UsableInfo value="first"/></item>
          <item type="Apple::ItemInfo"><Id value="new_item"/><UsableInfo value="duplicate"/></item>
        </Items></allm>
        """);
    Files.writeString(root.resolve("other.xml"), """
        <allm><Items><item type="Apple::ItemInfo"><Id value="new_item"/>
          <UsableInfo value="wrong-file"/></item></Items></allm>
        """);
    Files.writeString(root.resolve("pack.xml"), """
        <allm><Packages><item type="Apple::Sdb::ItemPackageInfo"><Id value="existing_package"/></item>
          <item type="Apple::Sdb::ItemPackageInfo"><Id value="new_package"/><Count value="3"/></item>
        </Packages></allm>
        """);
  }

  private static void prepare(Statement sql) throws SQLException {
    for (String statement : List.of(
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,src_file TEXT,UsableInfo_UseEffect TEXT)",
        "CREATE TABLE ItemPackageInfo(row_id INTEGER PRIMARY KEY,Id TEXT,src_file TEXT)",
        "CREATE TABLE consumable_item_definition(item_id TEXT PRIMARY KEY,definition_xml TEXT,source TEXT)",
        "CREATE TABLE consumable_package_definition(package_id TEXT PRIMARY KEY,definition_xml TEXT,source TEXT)",
        "CREATE TABLE gameplay_import_state(source TEXT PRIMARY KEY,stamp TEXT)",
        "INSERT INTO ItemInfo VALUES(1,'existing_item','items.xml','x'),(2,'new_item','items.xml','x')",
        "INSERT INTO ItemInfo VALUES(3,'new_item','other.xml','x')",
        "INSERT INTO ItemPackageInfo VALUES(1,'existing_package','pack.xml'),(2,'new_package','pack.xml')",
        "INSERT INTO consumable_item_definition VALUES('existing_item','local-item','local')",
        "INSERT INTO consumable_package_definition VALUES('existing_package','local-package','local')")) {
      sql.execute(statement);
    }
  }

  private static String failureTrigger(String mode) {
    return switch (mode) {
      case "item-ignore" -> "CREATE TRIGGER owned_failure BEFORE INSERT ON consumable_item_definition "
          + "WHEN NEW.item_id='new_item' BEGIN SELECT RAISE(IGNORE); END";
      case "item-rewrite" -> "CREATE TRIGGER owned_failure AFTER INSERT ON consumable_item_definition "
          + "WHEN NEW.item_id='new_item' BEGIN UPDATE consumable_item_definition "
          + "SET definition_xml='rewritten' WHERE item_id=NEW.item_id; END";
      case "package-ignore" -> "CREATE TRIGGER owned_failure BEFORE INSERT ON consumable_package_definition "
          + "WHEN NEW.package_id='new_package' BEGIN SELECT RAISE(IGNORE); END";
      case "package-rewrite" -> "CREATE TRIGGER owned_failure AFTER INSERT ON consumable_package_definition "
          + "WHEN NEW.package_id='new_package' BEGIN UPDATE consumable_package_definition "
          + "SET source='rewritten' WHERE package_id=NEW.package_id; END";
      case "marker-ignore" -> "CREATE TRIGGER owned_failure BEFORE INSERT ON gameplay_import_state "
          + "BEGIN SELECT RAISE(IGNORE); END";
      case "marker-rewrite" -> "CREATE TRIGGER owned_failure AFTER INSERT ON gameplay_import_state "
          + "BEGIN UPDATE gameplay_import_state SET stamp='rewritten' WHERE source=NEW.source; END";
      default -> throw new IllegalArgumentException("unknown mode");
    };
  }

  private static boolean importAndCommit(Connection connection, Statement sql, Path root) throws Exception {
    return importAndCommit(connection, sql, root, SQLException.class);
  }

  private static boolean importAndCommit(Connection connection, Statement sql, Path root,
      Class<? extends Exception> expected) throws Exception {
    var entry = org.jfzr.data.ConsumableMigration.class.getDeclaredMethod(
        "importCanonicalConsumables", Connection.class, Statement.class, Path.class);
    entry.setAccessible(true);
    connection.setAutoCommit(false);
    try {
      entry.invoke(null, connection, sql, root);
      connection.commit();
      return true;
    } catch (InvocationTargetException failure) {
      connection.rollback();
      require(expected.isInstance(failure.getCause()), "unexpected static failure: " + failure.getCause());
      return false;
    } finally {
      connection.setAutoCommit(true);
    }
  }

  private static void verifyComplete(Statement sql) throws SQLException {
    require(count(sql, "consumable_item_definition") == 2
        && count(sql, "consumable_package_definition") == 2
        && count(sql, "gameplay_import_state") == 1, "missing normal definitions");
    String item = value(sql, "SELECT definition_xml FROM consumable_item_definition WHERE item_id='new_item'");
    require(item.contains("first") && !item.contains("duplicate") && !item.contains("wrong-file"),
        "first source/duplicate resolution changed");
    require(value(sql, "SELECT source FROM consumable_item_definition WHERE item_id='new_item'").equals("items.xml")
        && value(sql, "SELECT source FROM consumable_package_definition WHERE package_id='new_package'")
            .equals("pack.xml"), "source readback changed");
    require(value(sql, "SELECT definition_xml FROM consumable_item_definition WHERE item_id='existing_item'")
        .equals("local-item"), "existing local item changed");
    require(value(sql, "SELECT definition_xml FROM consumable_package_definition WHERE package_id='existing_package'")
        .equals("local-package"), "existing local package changed");
    require(value(sql, "SELECT stamp FROM gameplay_import_state").equals(
        "Canonical complete UsableInfo and ItemPackageInfo trees"), "wrong marker readback");
  }

  private static int count(Statement sql, String table) throws SQLException {
    return Integer.parseInt(value(sql, "SELECT count(*) FROM " + table));
  }

  private static String value(Statement sql, String query) throws SQLException {
    try (var rows = sql.executeQuery(query)) {
      require(rows.next(), "missing query result");
      return rows.getString(1);
    }
  }

  private static void require(boolean ok, String description) {
    if (!ok) {
      throw new AssertionError(description);
    }
  }
}

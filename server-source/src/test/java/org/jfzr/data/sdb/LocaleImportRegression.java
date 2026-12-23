/* 【模块职责】直接验证真实词典导入、宿主自定义值保留和带分隔符的静态文本。
 * 【上下游】命令行传正常资源根、全新临时 SQLite 路径和模式，调用原生 Locale 和 LocalizeImporter。
 * 【边界】拒绝打开任何既有库；只写本次新建的微型剧情文本测试表。
 * 【验证】full 模式可对旧版本；cold 模式额外验证缺表冷启动与热启动不会覆盖定制译名。
 */
package org.jfzr.data.sdb;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.data.Locale;

public final class LocaleImportRegression {
  private LocaleImportRegression() {}

  public static void main(String[] args) throws Exception {
    if (args.length != 3 || !List.of("full", "cold", "absent").contains(args[0])) {
      throw new IllegalArgumentException("full|cold|absent <original Resource> <new temporary database>");
    }
    Path root = Path.of(args[1]).toRealPath();
    Path destination = Path.of(args[2]).toAbsolutePath();
    Files.createFile(destination);
    var database = new Database(destination.toString());
    try {
      if (args[0].equals("absent")) {
        verifyMissingSource(database, root);
        return;
      }
      if (args[0].equals("cold")) {
        require(!Locale.isLoaded(), "cold test must start before the normal dictionary loader");
        LocaleTextCatalog.ensurePresent(database, root.toString());
        require(Locale.isLoaded(), "cold initialization did not read the original dictionary");
      } else {
        Locale.load(root.toString());
      }
      var keys = Locale.entries().keySet().stream()
          .filter(key -> !key.isEmpty() && key.indexOf('|') < 0 && !Locale.zh(key).isEmpty())
          .sorted().limit(2).toList();
      require(keys.size() == 2, "actual source dictionary not populated");
      String first = keys.get(0);
      String next = keys.get(1);
      if (args[0].equals("cold")) {
        verifyCold(database, root, first);
      }
      verifyColumns(database, first, next);
      System.out.printf("PASS normal locale import entries=%d controlledRows=8 mode=%s%n",
          Locale.size(), args[0]);
    } finally {
      database.close();
    }
  }

  private static void verifyMissingSource(Database database, Path root) throws Exception {
    require(!Locale.isLoaded(), "missing-source control requires a fresh JVM");
    try {
      LocaleTextCatalog.ensurePresent(database, root.toString());
      throw new AssertionError("missing dictionary was accepted");
    } catch (IllegalStateException expected) {
      require(expected.getMessage().contains("without original translations"), "unexpected failure");
    }
    try (var connection = database.open(); var sql = connection.createStatement();
        var rows = sql.executeQuery("SELECT 1 FROM sqlite_schema WHERE name='locale_text'")) {
      require(!rows.next(), "created an empty table despite missing source");
    }
    System.out.println("PASS missing source: clear diagnostic, no empty static table published");
  }

  private static void verifyCold(Database database, Path root, String key) throws Exception {
    try (var connection = database.open();
        var edit = connection.prepareStatement("UPDATE locale_text SET zh='stage-local' WHERE key=?")) {
      edit.setString(1, key);
      require(edit.executeUpdate() == 1, "missing official translation");
    }
    LocaleTextCatalog.ensurePresent(database, root.resolve("definitely-not-a-resource").toString());
    try (var connection = database.open();
        var read = connection.prepareStatement("SELECT zh FROM locale_text WHERE key=?")) {
      read.setString(1, key);
      try (var rows = read.executeQuery()) {
        require(rows.next() && "stage-local".equals(rows.getString(1)), "normal restart overwrote a custom translation");
      }
    }
  }

  private static void verifyColumns(Database database, String first, String next) throws Exception {
    String unknown = "PHASE22.MissingOrdinaryLocaleKey";
    require(Locale.zh(unknown) == null, "unexpected original fixture key");
    var names = List.of(first, first + "|" + next, first + "||" + next, first + "|" + unknown,
        "", unknown, first + "|" + next, first);
    try (var connection = database.open(); var sql = connection.createStatement()) {
      sql.execute("CREATE TABLE locale_example (Name TEXT, Name_cn TEXT)");
      sql.execute("CREATE TABLE character_status_def (status_key TEXT, cn_name TEXT)");
      try (var insert = connection.prepareStatement("INSERT INTO locale_example VALUES (?,?)")) {
        for (int index = 0; index < names.size(); index++) {
          insert.setString(1, names.get(index));
          insert.setString(2, index == 6 ? "user-custom" : null);
          insert.addBatch();
        }
        insert.executeBatch();
      }
    }
    var report = new LocalizeImporter(database).localizeAll();
    String firstText = Locale.zh(first), nextText = Locale.zh(next);
    var expected = Arrays.asList(firstText, firstText + "|" + nextText, firstText + "||" + nextText,
        null, null, null, "user-custom", firstText);
    try (var connection = database.open(); var sql = connection.createStatement();
        var rows = sql.executeQuery("SELECT Name_cn FROM locale_example ORDER BY rowid")) {
      for (String value : expected) {
        require(rows.next() && java.util.Objects.equals(rows.getString(1), value), "translated row mismatch");
      }
      require(!rows.next() && report.tables() == 1 && report.columns() == 1 && report.rowsFilled() == 5,
          "incorrect row count");
    }
  }

  private static void require(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError(reason);
    }
  }
}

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
    if (args.length == 1 && args[0].equals("--empty-key-deferred")) {
      verifyEmptyKeyDeferred(Files.createTempDirectory("owned-empty-locale-key-"));
      return;
    }
    if (args.length == 1 && args[0].equals("--multi-root")) {
      verifyMultiLocaleRoot(Files.createTempDirectory("owned-locale-roots-"));
      return;
    }
    if (args.length == 1 && args[0].equals("--shared-dictionary-values")) {
      verifySharedValues(Files.createTempDirectory("owned-shared-dictionary-"));
      return;
    }
    if (args.length == 1 && args[0].equals("--small-dictionary")) {
      verifySmallDictionary(Files.createTempDirectory("owned-small-locale-"), false);
      return;
    }
    if (args.length == 1 && args[0].equals("--small-dictionary-warm")) {
      verifySmallDictionary(Files.createTempDirectory("owned-small-locale-warm-"), true);
      return;
    }
    if (args.length == 2 && args[0].equals("--dictionary-digest")) {
      verifyDictionaryDigest(args[1]);
      return;
    }
    if (args.length == 2 && args[0].equals("--catalog-write-fault")) {
      verifyCatalogWriteFault(Files.createTempDirectory("owned-locale-catalog-"), args[1]);
      return;
    }
    if (args.length == 1 && args[0].equals("--empty-existing-missing")) {
      verifyEmptyExistingMissing(Files.createTempDirectory("owned-empty-existing-locale-"));
      return;
    }
    verifyImport(args);
  }

  private static void verifyImport(String[] args) throws Exception {
    if (args.length != 3
        || !List.of("full", "cold", "cold-empty", "absent", "source-switch", "cold-race").contains(args[0])) {
      throw new IllegalArgumentException(
          "full|cold|cold-empty|absent|source-switch|cold-race <original Resource> <new temporary database>");
    }
    Path root = Path.of(args[1]).toRealPath();
    Path destination = Path.of(args[2]).toAbsolutePath();
    Files.createFile(destination);
    var database = new Database(destination.toString());
    try {
      if (args[0].equals("cold-race")) {
        verifyConcurrentInstall(database, root);
        return;
      }
      if (args[0].equals("source-switch")) {
        verifyRootSwitch(database, root, destination.getParent());
        return;
      }
      if (args[0].equals("absent")) {
        verifyMissingSource(database, root);
        return;
      }
      boolean cold = args[0].equals("cold") || args[0].equals("cold-empty");
      if (args[0].equals("cold-empty")) {
        emptyLocaleTable(database);
      }
      if (cold) {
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
      if (cold) {
        verifyCold(database, root, first);
      }
      verifyColumns(database, first, next);
      System.out.printf("PASS normal locale import entries=%d controlledRows=8 mode=%s%n",
          Locale.size(), args[0]);
    } finally {
      database.close();
    }
  }

  private static final String OWNED_TRANSLATION = "Phase22.OwnedMultiRoot";

  private static void writeLocale(Path root, String tag, String text) throws Exception {
    Path directory = Files.createDirectories(root.resolve("Common/Database"));
    Files.writeString(directory.resolve("FontConfig_" + tag + ".txt"),
        "tr \"" + OWNED_TRANSLATION + "\" = \"" + text + "\"\n");
  }

  private static void verifyEmptyKeyDeferred(Path root) throws Exception {
    writeLocale(root, "zh-Hans", "initial");
    Locale.preloadAsync(root.toString());
    require(Locale.zh(null) == null && Locale.zh("") == null, "empty key contract");
    // A lookup with no key must not consume the selected deferred map.
    writeLocale(root, "zh-Hans", "before-first-real-key");
    require("before-first-real-key".equals(Locale.zh(OWNED_TRANSLATION)),
        "empty lookup loaded the deferred dictionary");
    for (String tag : Locale.SUPPORTED_LOCALES) {
      String mixed = " " + tag.toUpperCase(java.util.Locale.ROOT) + " ";
      require(tag.equals(Locale.normalizeTag(mixed)), "case-insensitive locale " + tag);
    }
    require("zh-Hans".equals(Locale.normalizeTag(null))
        && "zh-Hans".equals(Locale.normalizeTag("  ")), "default locale");
    try {
      Locale.normalizeTag("not-a-locale");
      throw new AssertionError("unsupported locale accepted");
    } catch (IllegalArgumentException expected) {
      require(expected.getMessage().contains("not-a-locale"), "unsupported locale diagnostic");
    }
    System.out.println("PASS empty key leaves deferred dictionary intact and all 16 tags normalize");
  }

  private static void verifyMultiLocaleRoot(Path workspace) throws Exception {
    Path first = workspace.resolve("first"), second = workspace.resolve("second");
    writeLocale(first, "zh-Hans", "first-zh");
    writeLocale(first, "en-EN", "first-en");
    writeLocale(second, "zh-Hans", "second-zh");
    writeLocale(second, "en-EN", "second-en");
    Locale.preloadAsync(first.toString());
    require(Locale.reloadLocale(first.toString(), "en-EN") == 1, "first locale did not load");
    require("first-en".equals(Locale.text("en-EN", OWNED_TRANSLATION)), "first English missing");
    require("first-zh".equals(Locale.zh(OWNED_TRANSLATION)), "first Chinese missing");
    Locale.preloadAsync(second.toString());
    require(Locale.loadEntries(workspace.resolve("absent").toString()).isEmpty(), "unexpected absent source");
    require("second-zh".equals(Locale.text("en-EN", OWNED_TRANSLATION)),
        "Stale translated language crossed the selected resource root");
    require(Locale.reloadLocale(second.toString(), "en-EN") == 1, "second locale did not load");
    require("second-en".equals(Locale.text("en-EN", OWNED_TRANSLATION)), "second English missing");
    Locale.reloadLocale(first.toString(), "en-EN");
    require("first-en".equals(Locale.text("en-EN", OWNED_TRANSLATION)), "explicit English root did not switch");
    require("first-zh".equals(Locale.zh(OWNED_TRANSLATION)), "explicit reload mixed two resource roots");
    Locale.loadEntries(second.toString());
    require("second-zh".equals(Locale.text("en-EN", OWNED_TRANSLATION)), "explicit Chinese source mixed language");
    System.out.println("PASS ordinary multi-language resource-root ownership");
  }

  private static void verifySharedValues(Path root) throws Exception {
    Path directory = Files.createDirectories(root.resolve("Common/Database"));
    Files.writeString(directory.resolve("FontConfig_zh-Hans.txt"), """
        tr "same-first" = "ordinary repeated translation"
        tr "same-second" = "ordinary repeated translation"
        tr "changed" = "old text"
        tr "changed" = "last text"
        unrecognized comment
        tr "empty" = ""
        """);
    var entries = Locale.loadEntries(root.toString());
    require(entries.size() == 4 && entries.get("same-first").equals(entries.get("same-second"))
        && "last text".equals(entries.get("changed")) && "".equals(entries.get("empty")), "changed text");
    require(entries.get("same-first") == entries.get("same-second"),
        "equal dictionary text occupies separate retained value objects");
    System.out.println("PASS shared exact dictionary values, last-key wins and empty text");
  }

  private static void verifySmallDictionary(Path root, boolean warmed) throws Exception {
    writeLocale(root, "en-EN", "test-value");
    if (warmed) {
      Locale.reloadLocale(root.toString(), "en-EN");
      require("test-value".equals(Locale.text("en-EN", OWNED_TRANSLATION)), "warm dictionary missing");
    }
    var allocator = java.lang.management.ManagementFactory.getPlatformMXBean(
        com.sun.management.ThreadMXBean.class);
    long thread = Thread.currentThread().threadId();
    long before = allocator.getThreadAllocatedBytes(thread);
    require(Locale.reloadLocale(root.toString(), "en-EN") == 1, "small locale did not load");
    long after = allocator.getThreadAllocatedBytes(thread);
    require("test-value".equals(Locale.text("en-EN", OWNED_TRANSLATION)), "incorrect small locale text");
    require(before >= 0 && after >= before, "allocation counter unavailable");
    System.out.println("OWNED_SMALL_DICTIONARY_ALLOCATED_BYTES=" + (after - before));
  }

  private static void verifyDictionaryDigest(String root) throws Exception {
    var entries = Locale.loadEntries(root);
    require(!entries.isEmpty(), "missing original dictionary");
    var digest = java.security.MessageDigest.getInstance("SHA-256");
    try (var sink = new java.io.DataOutputStream(
        new java.security.DigestOutputStream(java.io.OutputStream.nullOutputStream(), digest))) {
      for (String key : entries.keySet().stream().sorted().toList()) {
        writeText(sink, key);
        writeText(sink, entries.get(key));
      }
    }
    System.out.printf("OWNED_DICTIONARY entries=%d sha256=%s%n",
        entries.size(), java.util.HexFormat.of().formatHex(digest.digest()));
  }

  private static void writeText(java.io.DataOutputStream sink, String text) throws Exception {
    byte[] bytes = text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    sink.writeInt(bytes.length);
    sink.write(bytes);
  }

  private static void verifyConcurrentInstall(Database db, Path root) throws Exception {
    require(!Locale.isLoaded(), "cold race needs a new process");
    try (var first = db.open(); var tx = new org.jfzr.feature.WriteTxn(first)) {
      var importing = java.util.concurrent.CompletableFuture.runAsync(
          () -> LocaleTextCatalog.ensurePresent(db, root.toString()));
      long stop = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(8);
      while (!Locale.isLoaded() && System.nanoTime() < stop) {
        Thread.sleep(1);
      }
      require(Locale.isLoaded(), "second importer did not finish reading its source");
      try (var sql = first.createStatement()) {
        sql.execute("CREATE TABLE locale_text(key TEXT PRIMARY KEY,zh TEXT)");
        sql.execute("INSERT INTO locale_text VALUES('Phase22.SourceSwitch','admin-first')");
      }
      tx.commit();
      importing.get(12, java.util.concurrent.TimeUnit.SECONDS);
      try (var query = first.createStatement();
          var row = query.executeQuery("SELECT zh FROM locale_text WHERE key='Phase22.SourceSwitch'")) {
        require(row.next() && "admin-first".equals(row.getString(1)),
            "concurrent cold import overwrote installed text");
      }
    }
    System.out.println("PASS independent SQLite write transaction preserved first installed translation");
  }

  private static void verifyRootSwitch(Database database, Path first, Path workspace) throws Exception {
    String key = "Phase22.SourceSwitch";
    Locale.load(first.toString());
    require("first".equals(Locale.zh(key)), "initial root missing");
    Path second = Files.createDirectory(workspace.resolve("second-resource"));
    Path file = Files.createDirectories(second.resolve("Common/Database")).resolve("FontConfig_zh-Hans.txt");
    try {
      LocaleTextCatalog.ensurePresent(database, second.toString());
      throw new AssertionError("the wrong dictionary silently initialized this database");
    } catch (IllegalStateException expected) {
      require(expected.getMessage().contains("without original translations"), "wrong missing-source error");
    }
    require("first".equals(Locale.zh(key)), "failed import changed the active dictionary");
    Locale.preloadAsync(second.toString());
    require(Locale.zh(key) == null, "selecting a missing source reused the previous runtime text");
    Files.writeString(file, "tr \"" + key + "\" = \"second\"\n");
    LocaleTextCatalog.ensurePresent(database, second.toString());
    try (var sql = database.open(); var read = sql.prepareStatement("SELECT zh FROM locale_text WHERE key=?")) {
      read.setString(1, key);
      try (var row = read.executeQuery()) {
        require(row.next() && "second".equals(row.getString(1)), "import used the earlier resource root");
      }
    }
    require("second".equals(Locale.zh(key)), "normal lookup remained on the earlier source");
    System.out.println("PASS both roots, missing source, subsequent source install, and stored translation");
  }

  private static void emptyLocaleTable(Database database) throws Exception {
    try (var connection = database.open(); var sql = connection.createStatement()) {
      sql.execute("CREATE TABLE locale_text(key TEXT PRIMARY KEY,zh TEXT)");
    }
  }

  private static void verifyEmptyExistingMissing(Path root) throws Exception {
    try (var database = new Database(root.resolve("owned.db").toString())) {
      emptyLocaleTable(database);
      try {
        LocaleTextCatalog.ensurePresent(database, root.toString());
        throw new AssertionError("empty existing locale catalog accepted without source");
      } catch (IllegalStateException expected) {
        require(expected.getMessage().contains("without original translations"), "missing source diagnostic");
      }
      try (var connection = database.open()) {
        require(catalogRows(connection).isEmpty(), "empty existing catalog was fabricated");
      }
    }
    System.out.println("PASS preexisting empty catalog rejects missing original dictionary atomically");
  }

  private static void verifyMissingSource(Database database, Path root) throws Exception {
    require(!Locale.isLoaded(), "missing-source control requires a fresh JVM");
    try {
      LocaleTextCatalog.ensurePresent(database, root.toString());
      throw new AssertionError("missing dictionary was accepted");
    } catch (IllegalStateException expected) {
      require(expected.getMessage().contains("without original translations"), "unexpected failure");
    }
    try (var connection = database.open();
        var sql = connection.createStatement();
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
        require(rows.next() && "stage-local".equals(rows.getString(1)),
            "normal restart overwrote a custom translation");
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
    try (var connection = database.open();
        var sql = connection.createStatement();
        var rows = sql.executeQuery("SELECT Name_cn FROM locale_example ORDER BY rowid")) {
      for (String value : expected) {
        require(rows.next() && java.util.Objects.equals(rows.getString(1), value), "translated row mismatch");
      }
      require(!rows.next() && report.tables() == 1 && report.columns() == 1 && report.rowsFilled() == 5,
          "incorrect row count");
    }
  }

  private static final java.util.Map<String, String> EXPECTED_CATALOG = java.util.Map.of(
      "existing", "更新后的文字\nA|B", "new", "新翻译", "empty", "");

  private static void verifyCatalogWriteFault(Path root, String fault) throws Exception {
    Path destination = Files.createFile(root.resolve("owned-static.db"));
    var database = new Database(destination.toString());
    try (var connection = database.open(); var sql = connection.createStatement()) {
      sql.execute("CREATE TABLE locale_text(key TEXT PRIMARY KEY,zh TEXT)");
      sql.execute("INSERT INTO locale_text VALUES('existing','old'),('custom','keep me')");
      sql.execute(catalogTrigger(fault));
      boolean failed = false;
      try {
        LocaleTextCatalog.write(connection, EXPECTED_CATALOG);
      } catch (java.sql.SQLException failure) {
        failed = true;
      }
      require(failed, "catalog returned success despite " + fault);
      require(catalogRows(connection).equals(java.util.Map.of("existing", "old", "custom", "keep me")),
          "partially committed damaged translations");
      sql.execute("DROP TRIGGER owned_fault");
      LocaleTextCatalog.write(connection, EXPECTED_CATALOG);
      var expected = new java.util.HashMap<>(EXPECTED_CATALOG);
      expected.put("custom", "keep me");
      require(catalogRows(connection).equals(expected), "normal retry changed or missed text");
      LocaleTextCatalog.write(connection, EXPECTED_CATALOG);
      require(catalogRows(connection).equals(expected), "ordinary repeat changed text");
    } finally {
      database.close();
    }
    try (var reopened = new Database(destination.toString()); var connection = reopened.open()) {
      require(catalogRows(connection).get("existing").equals(EXPECTED_CATALOG.get("existing")),
          "normal translation missing after reopening");
    }
    System.out.println("PASS atomic catalog " + fault + ", rollback/retry/repeat/reopen");
  }

  private static String catalogTrigger(String fault) {
    return switch (fault) {
      case "ignore-insert" ->
          "CREATE TRIGGER owned_fault BEFORE INSERT ON locale_text WHEN NEW.key='new' "
              + "BEGIN SELECT RAISE(IGNORE); END";
      case "ignore-update" ->
          "CREATE TRIGGER owned_fault BEFORE UPDATE ON locale_text WHEN NEW.key='existing' "
              + "BEGIN SELECT RAISE(IGNORE); END";
      case "rewrite-insert" ->
          "CREATE TRIGGER owned_fault AFTER INSERT ON locale_text WHEN NEW.key='new' "
              + "BEGIN UPDATE locale_text SET zh='wrong' WHERE key=NEW.key; END";
      case "rewrite-update" ->
          "CREATE TRIGGER owned_fault AFTER UPDATE ON locale_text WHEN NEW.key='existing' "
              + "BEGIN UPDATE locale_text SET zh='wrong' WHERE key=NEW.key; END";
      case "remove-after-insert" ->
          "CREATE TRIGGER owned_fault AFTER INSERT ON locale_text WHEN NEW.key='new' "
              + "BEGIN DELETE FROM locale_text WHERE key=NEW.key; END";
      case "abort" ->
          "CREATE TRIGGER owned_fault BEFORE INSERT ON locale_text WHEN NEW.key='new' "
              + "BEGIN SELECT RAISE(ABORT, 'ordinary write failure'); END";
      default -> throw new IllegalArgumentException(fault);
    };
  }

  private static java.util.Map<String, String> catalogRows(java.sql.Connection connection)
      throws java.sql.SQLException {
    var result = new java.util.HashMap<String, String>();
    try (var sql = connection.createStatement(); var rows = sql.executeQuery("SELECT key,zh FROM locale_text")) {
      while (rows.next()) {
        result.put(rows.getString(1), rows.getString(2));
      }
    }
    return result;
  }

  private static void require(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError(reason);
    }
  }
}

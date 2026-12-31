/* 【模块职责】验证 LocalizeImporter 空键/缺列安全降级与 LocaleTextCatalog 空参/残缺表结构校验。
 * 【上下游】独立 main 入口在临时 SQLite 库中调用 LocalizeImporter 与 LocaleTextCatalog，不依赖真实资源库。
 * 【线程/不变量】单线程离线回归；空 status_key 不抛 NPE、缺列返回 0、残缺 locale_text 立即熔断、合法空表原样保留。
 * 【验证入口】编译 server.jar 后运行 org.jfzr.zenith.L048LocalizeSafetyTest。
 */
package org.jfzr.zenith;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.Objects;
import org.jfzr.data.Database;
import org.jfzr.data.Locale;
import org.jfzr.data.sdb.LocaleTextCatalog;
import org.jfzr.data.sdb.LocalizeImporter;

public final class L048LocalizeSafetyTest {
  private L048LocalizeSafetyTest() {}

  public static void main(String[] args) throws Exception {
    Path workspace = Files.createTempDirectory("l048-localize-safety-");
    Path resourceRoot = writeSyntheticLocale(workspace.resolve("resource"));
    Locale.load(resourceRoot.toString());

    verifyConstructorNullDatabase();
    verifyNullAndBlankStatusKeys(workspace.resolve("null-status-keys.db"));
    verifyMissingStatusDefCnNameColumn(workspace.resolve("missing-cn-name.db"));
    verifyMissingStatusDefKeyColumn(workspace.resolve("missing-status-key.db"));
    verifyCorruptedLocaleTextMissingZh(workspace.resolve("corrupted-missing-zh.db"), resourceRoot);
    verifyCorruptedLocaleTextMissingKey(workspace.resolve("corrupted-missing-key.db"), resourceRoot);
    verifyCorruptedLocaleTextNoPk(workspace.resolve("corrupted-no-pk.db"), resourceRoot);
    verifyCorruptedLocaleTextCompositePk(workspace.resolve("corrupted-composite-pk.db"), resourceRoot);
    verifyValidUniqueKeyLocaleTextAccepted(workspace.resolve("valid-unique-key.db"), resourceRoot);
    verifyValidEmptyLocaleTextPreserved(workspace.resolve("valid-empty-locale.db"), resourceRoot);
    verifyEnsurePresentInvalidArgs(workspace.resolve("invalid-args.db"), resourceRoot);
    verifyPurePipeNotMisclassified(workspace.resolve("pure-pipe.db"));
    verifyPartialPipedKeysStillTranslated(workspace.resolve("partial-pipe.db"));

    System.out.println("PASS L048LocalizeSafetyTest");
  }

  private static Path writeSyntheticLocale(Path root) throws Exception {
    Path dir = Files.createDirectories(root.resolve("Common/Database"));
    String content =
        "tr \"Probe.ItemName\" = \"测试道具\"\n"
            + "tr \"UiAs.Enum.StatusType.StatusType.DIRECT_STAT\" = \"直接属性\"\n"
            + "tr \"UiAs.Enum.StatusType.StatusType.MAX_HP_BONUS\" = \"最大生命加成\"\n";
    Files.writeString(dir.resolve("FontConfig_zh-Hans.txt"), content);
    return root;
  }

  private static void verifyConstructorNullDatabase() {
    NullPointerException caught = null;
    try {
      new LocalizeImporter(null);
    } catch (NullPointerException expected) {
      caught = expected;
    }
    require(caught != null, "LocalizeImporter(null) 必须抛出 NullPointerException");
    require(
        "database must not be null".equals(caught.getMessage()),
        "LocalizeImporter(null) 异常信息不符合预期: " + caught.getMessage());
  }

  private static void verifyNullAndBlankStatusKeys(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      try (Connection conn = db.open(); var stmt = conn.createStatement()) {
        stmt.execute("CREATE TABLE character_status_def (id INTEGER PRIMARY KEY, status_key TEXT, cn_name TEXT)");
        stmt.execute("INSERT INTO character_status_def VALUES (1, NULL, NULL)");
        stmt.execute("INSERT INTO character_status_def VALUES (2, '', NULL)");
        stmt.execute("INSERT INTO character_status_def VALUES (3, '   ', NULL)");
        stmt.execute("INSERT INTO character_status_def VALUES (4, 'DIRECT_STAT', NULL)");
        stmt.execute("INSERT INTO character_status_def VALUES (5, 'MaxHpBonus', NULL)");
      }
      var report = new LocalizeImporter(db).localizeAll();
      require(report.rowsFilled() == 2, "应仅填充 2 条有效状态行，实际: " + report);
      require(queryString(db, "SELECT cn_name FROM character_status_def WHERE id = 1") == null, "NULL status_key 不应填充");
      require(queryString(db, "SELECT cn_name FROM character_status_def WHERE id = 2") == null, "空串 status_key 不应填充");
      require(queryString(db, "SELECT cn_name FROM character_status_def WHERE id = 3") == null, "空白 status_key 不应填充");
      require(
          "直接属性".equals(queryString(db, "SELECT cn_name FROM character_status_def WHERE id = 4")),
          "DIRECT_STAT 应直接命中译文");
      require(
          "最大生命加成".equals(queryString(db, "SELECT cn_name FROM character_status_def WHERE id = 5")),
          "MaxHpBonus 应经由 snake 转换命中译文");
    }
  }

  private static void verifyMissingStatusDefCnNameColumn(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      try (Connection conn = db.open(); var stmt = conn.createStatement()) {
        stmt.execute("CREATE TABLE character_status_def (status_key TEXT)");
        stmt.execute("INSERT INTO character_status_def VALUES ('DIRECT_STAT')");
        stmt.execute("CREATE TABLE item_demo (Name TEXT)");
        stmt.execute("INSERT INTO item_demo VALUES ('Probe.ItemName')");
      }
      var report = new LocalizeImporter(db).localizeAll();
      require(
          report.tables() == 1 && report.columns() == 1 && report.rowsFilled() == 1,
          "缺少 cn_name 列时应安全降级跳过并继续本地化其他表，实际: " + report);
      require(
          "测试道具".equals(queryString(db, "SELECT Name_cn FROM item_demo LIMIT 1")),
          "其他正常表仍应完成本地化");
    }
  }

  private static void verifyMissingStatusDefKeyColumn(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      try (Connection conn = db.open(); var stmt = conn.createStatement()) {
        stmt.execute("CREATE TABLE character_status_def (cn_name TEXT)");
        stmt.execute("INSERT INTO character_status_def VALUES (NULL)");
        stmt.execute("CREATE TABLE item_demo (Name TEXT)");
        stmt.execute("INSERT INTO item_demo VALUES ('Probe.ItemName')");
      }
      var report = new LocalizeImporter(db).localizeAll();
      require(
          report.tables() == 1 && report.columns() == 1 && report.rowsFilled() == 1,
          "缺少 status_key 列时应安全降级跳过并继续本地化其他表，实际: " + report);
      require(
          "测试道具".equals(queryString(db, "SELECT Name_cn FROM item_demo LIMIT 1")),
          "其他正常表仍应完成本地化");
    }
  }

  private static void verifyCorruptedLocaleTextMissingZh(Path dbPath, Path resourceRoot) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      try (Connection conn = db.open(); var stmt = conn.createStatement()) {
        stmt.execute("CREATE TABLE locale_text (key TEXT PRIMARY KEY)");
      }
      assertCorruptedSchemaRejected(db, resourceRoot.toString(), "缺少 zh 列");
    }
  }

  private static void verifyCorruptedLocaleTextMissingKey(Path dbPath, Path resourceRoot) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      try (Connection conn = db.open(); var stmt = conn.createStatement()) {
        stmt.execute("CREATE TABLE locale_text (zh TEXT)");
      }
      assertCorruptedSchemaRejected(db, resourceRoot.toString(), "缺少 key 列");
    }
  }

  private static void verifyCorruptedLocaleTextNoPk(Path dbPath, Path resourceRoot) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      try (Connection conn = db.open(); var stmt = conn.createStatement()) {
        stmt.execute("CREATE TABLE locale_text (key TEXT, zh TEXT)");
      }
      assertMissingKeyConstraintRejected(db, resourceRoot.toString(), "无主键 locale_text");
    }
  }

  private static void verifyCorruptedLocaleTextCompositePk(Path dbPath, Path resourceRoot)
      throws Exception {
    try (var db = new Database(dbPath.toString())) {
      try (Connection conn = db.open(); var stmt = conn.createStatement()) {
        stmt.execute("CREATE TABLE locale_text (key TEXT, zh TEXT, PRIMARY KEY (key, zh))");
      }
      assertMissingKeyConstraintRejected(db, resourceRoot.toString(), "复合主键 locale_text");
    }
  }

  private static void assertMissingKeyConstraintRejected(
      Database db, String resourceRoot, String label) {
    IllegalStateException ensureCaught = null;
    try {
      LocaleTextCatalog.ensurePresent(db, resourceRoot);
    } catch (IllegalStateException expected) {
      ensureCaught = expected;
    }
    require(ensureCaught != null, label + " 在 ensurePresent 必须触发 IllegalStateException");
    require(
        ensureCaught.getMessage() != null
            && ensureCaught.getMessage().contains("PRIMARY KEY")
            && ensureCaught.getMessage().contains("UNIQUE"),
        label + " ensurePresent 异常信息缺少修复提示: " + ensureCaught.getMessage());

    IllegalStateException importCaught = null;
    try {
      new LocalizeImporter(db).localizeAll();
    } catch (IllegalStateException expected) {
      importCaught = expected;
    }
    require(importCaught != null, label + " 在 localizeAll 必须触发 IllegalStateException");
    require(
        importCaught.getMessage() != null
            && importCaught.getMessage().contains("PRIMARY KEY")
            && importCaught.getMessage().contains("UNIQUE"),
        label + " localizeAll 异常信息缺少修复提示: " + importCaught.getMessage());
  }

  private static void verifyValidUniqueKeyLocaleTextAccepted(Path dbPath, Path resourceRoot)
      throws Exception {
    try (var db = new Database(dbPath.toString())) {
      try (Connection conn = db.open(); var stmt = conn.createStatement()) {
        stmt.execute("CREATE TABLE locale_text (id INTEGER PRIMARY KEY, key TEXT UNIQUE, zh TEXT)");
        stmt.execute("CREATE TABLE item_demo (Name TEXT)");
        stmt.execute("INSERT INTO item_demo VALUES ('Probe.ItemName')");
      }
      LocaleTextCatalog.ensurePresent(db, resourceRoot.toString());
      require(queryLong(db, "SELECT COUNT(*) FROM locale_text") == 0L, "单列 UNIQUE 空表在 ensurePresent 应原样保留");
      var report = new LocalizeImporter(db).localizeAll();
      require(
          report.tables() == 1 && report.columns() == 1 && report.rowsFilled() == 1,
          "单列 UNIQUE(key) 表应被 localizeAll 正常接受，实际: " + report);
      require(
          "测试道具".equals(queryString(db, "SELECT Name_cn FROM item_demo LIMIT 1")),
          "单列 UNIQUE(key) 表应正常完成本地化");
    }
  }

  private static void verifyPurePipeNotMisclassified(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      try (Connection conn = db.open(); var stmt = conn.createStatement()) {
        stmt.execute("CREATE TABLE pipe_only (Name TEXT)");
        stmt.execute("INSERT INTO pipe_only VALUES ('|')");
        stmt.execute("INSERT INTO pipe_only VALUES ('||')");
        stmt.execute("INSERT INTO pipe_only VALUES ('|||')");
      }
      var report = new LocalizeImporter(db).localizeAll();
      require(
          report.tables() == 0 && report.columns() == 0 && report.rowsFilled() == 0,
          "纯分隔符表不应命中本地化，实际: " + report);
      require(!hasColumn(db, "pipe_only", "Name_cn"), "纯分隔符表不应新增 Name_cn 列");
    }
  }

  private static void verifyPartialPipedKeysStillTranslated(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      try (Connection conn = db.open(); var stmt = conn.createStatement()) {
        stmt.execute("CREATE TABLE partial_pipe (id INTEGER PRIMARY KEY, Name TEXT)");
        stmt.execute("INSERT INTO partial_pipe VALUES (1, 'Probe.ItemName|')");
        stmt.execute("INSERT INTO partial_pipe VALUES (2, '|Probe.ItemName')");
        stmt.execute("INSERT INTO partial_pipe VALUES (3, '|')");
      }
      var report = new LocalizeImporter(db).localizeAll();
      require(
          report.tables() == 1 && report.columns() == 1 && report.rowsFilled() == 2,
          "含真实键的拼接串应正常翻译且忽略纯分隔符行，实际: " + report);
      require(
          "测试道具|".equals(queryString(db, "SELECT Name_cn FROM partial_pipe WHERE id = 1")),
          "Probe.ItemName| 应翻译为 测试道具|");
      require(
          "|测试道具".equals(queryString(db, "SELECT Name_cn FROM partial_pipe WHERE id = 2")),
          "|Probe.ItemName 应翻译为 |测试道具");
      require(
          queryString(db, "SELECT Name_cn FROM partial_pipe WHERE id = 3") == null,
          "同表中的纯分隔符行不应被翻译");
    }
  }

  private static void assertCorruptedSchemaRejected(Database db, String resourceRoot, String label) {
    IllegalStateException caught = null;
    try {
      LocaleTextCatalog.ensurePresent(db, resourceRoot);
    } catch (IllegalStateException expected) {
      caught = expected;
    }
    require(caught != null, label + " 的残缺 locale_text 必须触发 IllegalStateException");
    require(
        caught.getMessage() != null
            && caught.getMessage().contains("Corrupted locale_text schema: missing required columns key/zh"),
        label + " 熔断异常信息不匹配: " + caught.getMessage());
  }

  private static void verifyValidEmptyLocaleTextPreserved(Path dbPath, Path resourceRoot) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      try (Connection conn = db.open(); var stmt = conn.createStatement()) {
        stmt.execute("CREATE TABLE locale_text (key TEXT PRIMARY KEY, zh TEXT)");
      }
      LocaleTextCatalog.ensurePresent(db, resourceRoot.toString());
      require(queryLong(db, "SELECT COUNT(*) FROM locale_text") == 0L, "合法空 locale_text 表必须原样保留");
    }
  }

  private static void verifyEnsurePresentInvalidArgs(Path dbPath, Path resourceRoot) throws Exception {
    assertEnsurePresentIllegalArg(null, resourceRoot.toString(), "database=null");
    try (var db = new Database(dbPath.toString())) {
      assertEnsurePresentIllegalArg(db, null, "resourceRoot=null");
      assertEnsurePresentIllegalArg(db, "", "resourceRoot=''");
      assertEnsurePresentIllegalArg(db, "   ", "resourceRoot='   '");
    }
  }

  private static void assertEnsurePresentIllegalArg(Database db, String resourceRoot, String label) {
    IllegalArgumentException caught = null;
    try {
      LocaleTextCatalog.ensurePresent(db, resourceRoot);
    } catch (IllegalArgumentException expected) {
      caught = expected;
    }
    require(caught != null, "ensurePresent(" + label + ") 必须抛出 IllegalArgumentException");
  }

  private static String queryString(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        var stmt = conn.createStatement();
        var rows = stmt.executeQuery(sql)) {
      return rows.next() ? rows.getString(1) : null;
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        var stmt = conn.createStatement();
        var rows = stmt.executeQuery(sql)) {
      return rows.next() ? rows.getLong(1) : -1L;
    }
  }

  private static boolean hasColumn(Database db, String table, String column) throws Exception {
    try (Connection conn = db.open();
        var stmt = conn.createStatement();
        var rows = stmt.executeQuery("PRAGMA table_info(" + table + ")")) {
      while (rows.next()) {
        if (column.equalsIgnoreCase(rows.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }

  private static void require(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError(Objects.requireNonNull(reason));
    }
  }
}

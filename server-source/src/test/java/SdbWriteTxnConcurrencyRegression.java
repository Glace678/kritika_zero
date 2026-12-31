// 【模块职责】验证 SDB 五处 WriteTxn 写事务在 WAL 并发写竞争与故障注入回滚下的正确性。
// 【上游入口与下游输出】仅操作临时 SQLite 库、XML 与词典夹具；不触碰生产数据库或原始资源。
// 【线程模型与不变量】后台线程持 BEGIN IMMEDIATE 写锁 150ms，主线程并发执行五处路径均等待提交且零 SQLITE_BUSY_SNAPSHOT。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持并发锁同步与故障触发器确定性，避免依赖时间竞态偶然通过。

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.data.Database;
import org.jfzr.data.Locale;
import org.jfzr.data.sdb.LocalizeImporter;
import org.jfzr.data.sdb.RelationBuilder;
import org.jfzr.data.sdb.SdbImporter;

public final class SdbWriteTxnConcurrencyRegression {
  private static final long LOCK_HOLD_MS = 150L;

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("sdb_write_txn_regression_");
    verifyConcurrentWalWrites(tempDir);
    verifySdbImporterRollbackOnMalformedXml(tempDir);
    verifySdbImporterRollbackOnSqlFailure(tempDir);
    verifyLocalizeImporterRollback(tempDir);
    verifyRelationBuilderRollback(tempDir);
    System.out.println("PASS: SdbWriteTxnConcurrencyRegression all checks passed");
  }

  private static void verifyConcurrentWalWrites(Path tempDir) throws Exception {
    Path xmlDir = Files.createDirectory(tempDir.resolve("concurrent_xml"));
    writeShopSampleXml(xmlDir.resolve("01_shop_CN.xml"));
    Path localeRoot = createLocaleFixture(tempDir.resolve("locale_root"));
    Locale.load(localeRoot.toString());

    try (Database db = new Database(tempDir.resolve("concurrent_wal.db").toString())) {
      exec(
          db,
          "CREATE TABLE concurrent_heartbeat (id INTEGER PRIMARY KEY AUTOINCREMENT, tag TEXT NOT NULL)",
          "CREATE TABLE character_status_def (status_key TEXT PRIMARY KEY, cn_name TEXT)",
          "INSERT INTO character_status_def(status_key, cn_name) VALUES('ATTACK_POWER', NULL), ('MaxHp', '')");

      long importWaitMs =
          runUnderWriteLock(
              db,
              "during_import",
              () -> {
                var results = new SdbImporter(db).importAll(xmlDir);
                check(!results.isEmpty(), "SdbImporter.importAll should import records");
              });
      check(
          queryLong(db, "SELECT COUNT(*) FROM ShopInfo") == 2L,
          "ShopInfo committed under concurrent write");
      check(
          queryLong(db, "SELECT COUNT(*) FROM SellItem") == 2L,
          "SellItem committed under concurrent write");
      check(
          queryLong(db, "SELECT COUNT(*) FROM sdb_source_import_state") == 1L,
          "sdb_source_import_state committed under concurrent write");

      long localizeWaitMs =
          runUnderWriteLock(
              db,
              "during_localize",
              () -> {
                var report = new LocalizeImporter(db).localizeAll();
                check(report.tables() >= 1, "LocalizeImporter should localize at least one table");
                check(report.rowsFilled() >= 3, "LocalizeImporter should localize table + status defs");
              });
      check(
          "测试商店".equals(queryString(db, "SELECT Name_cn FROM ShopInfo WHERE Id='SHOP_1'")),
          "ShopInfo.Name_cn localized under concurrent write");
      check(
          "攻击力".equals(queryString(db, "SELECT cn_name FROM character_status_def WHERE status_key='ATTACK_POWER'")),
          "character_status_def direct key localized under concurrent write");
      check(
          "最大生命".equals(queryString(db, "SELECT cn_name FROM character_status_def WHERE status_key='MaxHp'")),
          "character_status_def snake key localized under concurrent write");

      long relationWaitMs =
          runUnderWriteLock(
              db,
              "during_relation",
              () -> {
                var report = new RelationBuilder(db).buildStrict();
                check(report.failedStages() == 0, "RelationBuilder.buildStrict had failed stages");
                check(report.pointerRows() >= 1, "RelationBuilder should resolve contextual SellItem");
              });
      check(
          "CN".equals(queryString(db, "SELECT Region FROM ShopInfo WHERE Id='SHOP_1'")),
          "buildDerived populated ShopInfo.Region");
      check(
          queryLong(db, "SELECT IsCanonical FROM ShopInfo WHERE Id='SHOP_1'") == 1L,
          "buildDerived populated ShopInfo.IsCanonical");
      check(queryLong(db, "SELECT COUNT(*) FROM ShopInfo source JOIN ShopInfo catalog"
          + " ON catalog.row_id=source.SellItems_row_id WHERE source.Id='SHOP_2' AND catalog.Id='SHOP_1'") == 1L,
          "shop delegation must resolve to the other canonical catalog");
      check(
          queryLong(db, "SELECT COUNT(*) FROM SellItem WHERE RowKind='GOODS'") == 1L,
          "buildDerived populated SellItem GOODS");
      check(
          queryLong(db, "SELECT COUNT(*) FROM SellItem WHERE RowKind='LIMIT' AND SellItemRef_row_id IS NOT NULL")
              == 1L,
          "buildContextualSellItem resolved SellItemRef_row_id");
      check(
          queryLong(db, "SELECT COUNT(*) FROM concurrent_heartbeat") == 3L,
          "All 3 concurrent writer heartbeats committed");
      System.out.println(
          "  [OK] WAL concurrent WriteTxn waits succeeded (import="
              + importWaitMs
              + "ms, localize="
              + localizeWaitMs
              + "ms, relation="
              + relationWaitMs
              + "ms)");
    }
  }

  private static void verifySdbImporterRollbackOnMalformedXml(Path tempDir) throws Exception {
    Path xmlDir = Files.createDirectory(tempDir.resolve("bad_xml"));
    Files.writeString(
        xmlDir.resolve("01_good.xml"),
        "<root><item type=\"Apple::Sdb::SampleEntry\"><Id value=\"GOOD_1\"/></item></root>");
    Files.writeString(
        xmlDir.resolve("02_broken.xml"),
        "<root><item type=\"Apple::Sdb::SampleEntry\"><Id value=\"BAD_1\"/>");

    try (Database db = new Database(tempDir.resolve("sdb_bad_xml.db").toString())) {
      SdbImporter importer = new SdbImporter(db);
      try {
        importer.importAll(xmlDir);
        throw new AssertionError("Expected SdbImporter to fail on malformed 02_broken.xml");
      } catch (IllegalStateException expected) {
        check(
            expected.getMessage().contains("SDB import stopped at 02_broken.xml"),
            "Unexpected error message: " + expected.getMessage());
      }
      check(
          queryLong(db, "SELECT COUNT(*) FROM SampleEntry WHERE Id='GOOD_1'") == 1L,
          "First valid XML file must remain committed");
      check(
          queryLong(db, "SELECT COUNT(*) FROM SampleEntry WHERE Id='BAD_1'") == 0L,
          "Malformed second XML file must not leave partial rows");
      check(
          queryLong(db, "SELECT COUNT(*) FROM sdb_source_import_state WHERE source_file='01_good.xml'") == 1L,
          "First file state must remain committed");
      check(
          queryLong(db, "SELECT COUNT(*) FROM sdb_source_import_state WHERE source_file='02_broken.xml'") == 0L,
          "Second file state must not be stamped");
      check(importer.tables().contains("SampleEntry"), "Committed table retained in memory snapshot");
    }
    System.out.println("  [OK] SdbImporter malformed XML rollback preserves 1st file and rolls back 2nd");
  }

  private static void verifySdbImporterRollbackOnSqlFailure(Path tempDir) throws Exception {
    Path xmlDir = Files.createDirectory(tempDir.resolve("sql_fail_xml"));
    Files.writeString(
        xmlDir.resolve("01_good.xml"),
        "<root><item type=\"Apple::Sdb::SampleEntry\"><Id value=\"GOOD_1\"/></item></root>");
    Files.writeString(
        xmlDir.resolve("02_sql_fail.xml"),
        "<root>"
            + "<item type=\"Apple::Sdb::SampleEntry\"><Id value=\"PARTIAL_1\"/></item>"
            + "<item type=\"Apple::Sdb::SecondOnlyTable\"><Id value=\"UNCOMMITTED_TABLE\"/></item>"
            + "</root>");

    try (Database db = new Database(tempDir.resolve("sdb_sql_fail.db").toString())) {
      // Pre-create metadata table and attach trigger that aborts stamping the 2nd file AFTER rows were inserted.
      exec(
          db,
          "CREATE TABLE sdb_source_import_state (source_file TEXT PRIMARY KEY, sha256 TEXT NOT NULL)",
          "CREATE TRIGGER fail_second_file BEFORE INSERT ON sdb_source_import_state "
              + "WHEN NEW.source_file = '02_sql_fail.xml' "
              + "BEGIN SELECT RAISE(ABORT, 'injected stamp failure'); END");
      SdbImporter importer = new SdbImporter(db);
      try {
        importer.importAll(xmlDir);
        throw new AssertionError("Expected SdbImporter to fail on injected SQL trigger");
      } catch (IllegalStateException expected) {
        check(
            expected.getMessage().contains("SDB import stopped at 02_sql_fail.xml"),
            "Unexpected error message: " + expected.getMessage());
      }
      check(
          queryLong(db, "SELECT COUNT(*) FROM SampleEntry WHERE Id='GOOD_1'") == 1L,
          "First file row remains committed");
      check(
          queryLong(db, "SELECT COUNT(*) FROM SampleEntry WHERE Id='PARTIAL_1'") == 0L,
          "Second file row inserted before failure must be rolled back");
      check(
          queryLong(db, "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='SecondOnlyTable'")
              == 0L,
          "Second file DDL must be rolled back");
      check(
          !importer.tables().contains("SecondOnlyTable"),
          "In-memory rows snapshot must roll back SecondOnlyTable");
    }
    System.out.println("  [OK] SdbImporter SQL failure rolls back DB writes and in-memory snapshot");
  }

  private static void verifyLocalizeImporterRollback(Path tempDir) throws Exception {
    Path localeRoot = createLocaleFixture(tempDir.resolve("locale_rollback_root"));
    Locale.load(localeRoot.toString());

    // 1) localizeAndCommit rollback
    try (Database db = new Database(tempDir.resolve("localize_table_rollback.db").toString())) {
      exec(
          db,
          "CREATE TABLE NoteTable (row_id INTEGER PRIMARY KEY, Name TEXT, Name_cn TEXT)",
          "INSERT INTO NoteTable(row_id, Name, Name_cn) VALUES(1, 'SHOP_NAME_KEY', NULL), (2, 'SHOP_NAME_KEY|STATUS_KEY', NULL)",
          "CREATE TRIGGER fail_piped_update BEFORE UPDATE ON NoteTable "
              + "WHEN OLD.row_id = 2 AND NEW.Name_cn IS NOT NULL "
              + "BEGIN SELECT RAISE(ABORT, 'injected localizeTable failure'); END");
      try {
        new LocalizeImporter(db).localizeAll();
        throw new AssertionError("Expected LocalizeImporter.localizeAll to fail on NoteTable trigger");
      } catch (IllegalStateException expected) {
        check(
            expected.getMessage().contains("Localization transaction failed for table NoteTable"),
            "Unexpected localizeAndCommit error: " + expected.getMessage());
      }
      check(
          queryLong(db, "SELECT COUNT(*) FROM NoteTable WHERE Name_cn IS NOT NULL") == 0L,
          "Row 1 direct update must be rolled back when row 2 piped update fails");
    }

    // 2) localizeStatusDefs rollback
    try (Database db = new Database(tempDir.resolve("localize_status_rollback.db").toString())) {
      exec(
          db,
          "CREATE TABLE character_status_def (status_key TEXT PRIMARY KEY, cn_name TEXT)",
          "INSERT INTO character_status_def(status_key, cn_name) VALUES('ATTACK_POWER', NULL), ('MaxHp', NULL)",
          "CREATE TRIGGER fail_snake_status BEFORE UPDATE ON character_status_def "
              + "WHEN OLD.status_key = 'MaxHp' AND NEW.cn_name IS NOT NULL "
              + "BEGIN SELECT RAISE(ABORT, 'injected localizeStatusDefs failure'); END");
      try {
        new LocalizeImporter(db).localizeAll();
        throw new AssertionError("Expected LocalizeImporter.localizeAll to fail on status trigger");
      } catch (IllegalStateException expected) {
        check(
            expected.getMessage().contains("Localization transaction failed for table character_status_def"),
            "Unexpected localizeStatusDefs error: " + expected.getMessage());
      }
      check(
          queryLong(db, "SELECT COUNT(*) FROM character_status_def WHERE cn_name IS NOT NULL") == 0L,
          "Direct status_key update must be rolled back when snake update fails");
    }
    System.out.println("  [OK] LocalizeImporter table and status_def failure rollbacks verified");
  }

  private static void verifyRelationBuilderRollback(Path tempDir) throws Exception {
    // 1) buildDerived rollback: ShopInfo updated, then SellItem update fails -> ShopInfo changes rolled back
    Path xmlDir1 = Files.createDirectory(tempDir.resolve("rel_derived_xml"));
    writeShopSampleXml(xmlDir1.resolve("01_shop_CN.xml"));
    try (Database db = new Database(tempDir.resolve("rel_derived_rollback.db").toString())) {
      new SdbImporter(db).importAll(xmlDir1);
      exec(
          db,
          "ALTER TABLE SellItem ADD COLUMN RowKind TEXT",
          "CREATE TRIGGER fail_derived_sellitem BEFORE UPDATE OF RowKind ON SellItem "
              + "BEGIN SELECT RAISE(ABORT, 'injected buildDerived failure'); END");
      try {
        new RelationBuilder(db).buildStrict();
        throw new AssertionError("Expected RelationBuilder.buildStrict to fail on buildDerived trigger");
      } catch (IllegalStateException expected) {
        check(
            expected.getMessage().contains("失败阶段"),
            "Unexpected RelationBuilder error: " + expected.getMessage());
      }
      check(
          !hasColumn(db, "ShopInfo", "Region"),
          "ShopInfo.Region DDL/updates in buildDerived must be rolled back");
      check(
          queryLong(db, "SELECT COUNT(*) FROM SellItem WHERE RowKind IS NOT NULL") == 0L,
          "SellItem.RowKind must remain NULL after buildDerived rollback");
    }

    // 2) buildContextualSellItem rollback: Shop_row_id updated, then SellItemRef_shop_id fails -> rolled back
    Path xmlDir2 = Files.createDirectory(tempDir.resolve("rel_ctx_xml"));
    writeShopSampleXml(xmlDir2.resolve("01_shop_CN.xml"));
    try (Database db = new Database(tempDir.resolve("rel_ctx_rollback.db").toString())) {
      new SdbImporter(db).importAll(xmlDir2);
      exec(
          db,
          "ALTER TABLE SellItem ADD COLUMN Shop_row_id INTEGER",
          "ALTER TABLE SellItem ADD COLUMN SellItemRef_row_id INTEGER",
          "ALTER TABLE SellItem ADD COLUMN SellItemRef_shop_id TEXT",
          "CREATE TRIGGER fail_ctx_sellitem BEFORE UPDATE OF SellItemRef_shop_id ON SellItem "
              + "BEGIN SELECT RAISE(ABORT, 'injected buildContextualSellItem failure'); END");
      try {
        new RelationBuilder(db).buildStrict();
        throw new AssertionError(
            "Expected RelationBuilder.buildStrict to fail on buildContextualSellItem trigger");
      } catch (IllegalStateException expected) {
        check(
            expected.getMessage().contains("失败阶段"),
            "Unexpected RelationBuilder error: " + expected.getMessage());
      }
      check(
          queryLong(db, "SELECT COUNT(*) FROM SellItem WHERE Shop_row_id IS NOT NULL") == 0L,
          "SellItem.Shop_row_id update must be rolled back when SellItemRef_shop_id fails");
    }
    System.out.println("  [OK] RelationBuilder buildDerived and buildContextualSellItem rollbacks verified");
  }

  private static long runUnderWriteLock(Database db, String tag, ThrowingRunnable action)
      throws Exception {
    CountDownLatch lockAcquired = new CountDownLatch(1);
    AtomicReference<Throwable> writerFailure = new AtomicReference<>();
    Thread writer =
        new Thread(
            () -> {
              try (Connection con = db.open();
                  Statement st = con.createStatement()) {
                st.execute("BEGIN IMMEDIATE");
                st.execute("INSERT INTO concurrent_heartbeat(tag) VALUES('" + tag + "')");
                lockAcquired.countDown();
                Thread.sleep(LOCK_HOLD_MS);
                st.execute("COMMIT");
              } catch (Throwable failure) {
                writerFailure.set(failure);
                lockAcquired.countDown();
              }
            },
            "wal-lock-holder-" + tag);
    writer.start();
    check(lockAcquired.await(5, TimeUnit.SECONDS), "Background writer failed to acquire lock");
    long started = System.currentTimeMillis();
    action.run();
    long elapsed = System.currentTimeMillis() - started;
    writer.join(5000);
    check(!writer.isAlive(), "Background writer thread did not finish");
    if (writerFailure.get() != null) {
      throw new AssertionError("Background writer failed", writerFailure.get());
    }
    return elapsed;
  }

  private static void writeShopSampleXml(Path target) throws Exception {
    String xml =
        "<root>"
            + "<item type=\"Apple::Sdb::ShopInfo\">"
            + "<Id value=\"SHOP_1\"/>"
            + "<Name value=\"SHOP_NAME_KEY\"/>"
            + "<ShopType value=\"NORMAL\"/>"
            + "<TargetVillage value=\"V1\"/>"
            + "<ArenaId value=\"\"/>"
            + "<SellItems><Id value=\"\"/></SellItems>"
            + "<item type=\"Apple::Sdb::SellItem\">"
            + "<Id value=\"GOODS_1\"/>"
            + "<SellItemId value=\"\"/>"
            + "</item>"
            + "</item>"
            + "<item type=\"Apple::Sdb::ShopInfo\"><Id value=\"SHOP_2\"/>"
            + "<ShopType value=\"NORMAL\"/><TargetVillage value=\"V2\"/><ArenaId value=\"\"/>"
            + "<SellItems><Id value=\"SHOP_1\"/></SellItems></item>"
            + "<item type=\"Apple::Sdb::LimitedNpcShopItemInfo\">"
            + "<Id value=\"SHOP_1\"/>"
            + "<item type=\"Apple::Sdb::SellItem\">"
            + "<Id value=\"LIMIT_1\"/>"
            + "<SellItemId value=\"GOODS_1\"/>"
            + "</item>"
            + "</item>"
            + "</root>";
    Files.writeString(target, xml);
  }

  private static Path createLocaleFixture(Path root) throws Exception {
    Path dbDir = Files.createDirectories(root.resolve("Common").resolve("Database"));
    String content =
        "tr \"SHOP_NAME_KEY\" = \"测试商店\"\n"
            + "tr \"STATUS_KEY\" = \"状态\"\n"
            + "tr \"UiAs.Enum.StatusType.StatusType.ATTACK_POWER\" = \"攻击力\"\n"
            + "tr \"UiAs.Enum.StatusType.StatusType.MAX_HP\" = \"最大生命\"\n";
    Files.writeString(dbDir.resolve("FontConfig_zh-Hans.txt"), content);
    return root;
  }

  private static boolean hasColumn(Database db, String table, String column) throws Exception {
    try (Connection con = db.open();
        Statement st = con.createStatement();
        ResultSet rs = st.executeQuery("PRAGMA table_info(\"" + table + "\")")) {
      while (rs.next()) {
        if (column.equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }

  private static void exec(Database db, String... sqls) throws Exception {
    try (Connection con = db.open();
        Statement st = con.createStatement()) {
      for (String sql : sqls) {
        st.execute(sql);
      }
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection con = db.open();
        Statement st = con.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "Expected row for: " + sql);
      return rs.getLong(1);
    }
  }

  private static String queryString(Database db, String sql) throws Exception {
    try (Connection con = db.open();
        Statement st = con.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "Expected row for: " + sql);
      return rs.getString(1);
    }
  }

  private static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError("FAILED: " + message);
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }
}

/* 【模块职责】验证 SDB 本地化与派生关系构建的事务原子性、受保护回滚与缺表兼容。
 * 【上游入口与下游输出】独立 main 入口在临时 SQLite 库中调用 LocalizeImporter 与 RelationBuilder。
 * 【线程模型与不变量】单线程离线回归；每次失败后脏更新必须为 0 且数据库连接租约归零。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅操作临时目录中的合成表，不触碰真实资源库或存档。
 */
package org.jfzr.data.sdb;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Arrays;
import org.jfzr.data.Database;
import org.jfzr.data.Locale;

public final class SdbTransactionAtomicityRegression {
  private static final int SNAKE_ROWS = 504;

  private SdbTransactionAtomicityRegression() {}

  public static void main(String[] args) throws Exception {
    Path workspace = Files.createTempDirectory("sdb-txn-atomicity-");
    Path resourceRoot = writeSyntheticLocale(workspace.resolve("resource"));
    Locale.load(resourceRoot.toString());

    verifyLocalizeAndCommitPreservesPrimaryFailure(workspace.resolve("localize-rollback.db"));
    verifyStatusDefsBatchRollbackAndRecovery(workspace.resolve("status-defs.db"));
    verifyMissingStatusDefsTable(workspace.resolve("missing-status-defs.db"));
    verifyMetadataTablesExcludedFromLocalization(workspace.resolve("metadata-filter.db"));
    verifyLikeWildcardEscapePreservesSdbPrefixedBusinessTables(
        workspace.resolve("like-escape-filter.db"));
    verifySdbImporterRollbackCleansMemoryCache(workspace);
    verifyRelationBuilderRollbackAndRecovery(workspace.resolve("relation-builder.db"));
    verifyIndexIdsRollbackAndPointerDecoupling(workspace.resolve("index-ids-rollback.db"));
    verifyPipedLocalizationRefreshOnDictUpdate(workspace, resourceRoot);

    System.out.println("PASS SdbTransactionAtomicityRegression");
  }

  private static Path writeSyntheticLocale(Path root) throws Exception {
    Path dir = Files.createDirectories(root.resolve("Common/Database"));
    var content = new StringBuilder();
    content.append("tr \"Probe.ItemName\" = \"测试道具\"\n");
    content.append("tr \"KEY_TEST\" = \"测试键值\"\n");
    content.append("tr \"UiAs.Enum.StatusType.StatusType.DIRECT_STAT\" = \"直接属性\"\n");
    for (int i = 1; i <= SNAKE_ROWS; i++) {
      String suffix = String.format("%03d", i);
      content
          .append("tr \"UiAs.Enum.StatusType.StatusType.STAT_KEY")
          .append(suffix)
          .append("\" = \"属性")
          .append(suffix)
          .append("\"\n");
    }
    Files.writeString(dir.resolve("FontConfig_zh-Hans.txt"), content.toString());
    return root;
  }

  private static void verifyLocalizeAndCommitPreservesPrimaryFailure(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      try (Connection conn = db.open(); var stmt = conn.createStatement()) {
        stmt.execute("CREATE TABLE locale_probe (row_id INTEGER PRIMARY KEY, src_file TEXT, Name TEXT, Name_cn TEXT)");
        stmt.execute("INSERT INTO locale_probe VALUES (1, 'locale_probe.xml', 'Probe.ItemName', NULL)");
        stmt.execute(
            "CREATE TRIGGER trg_probe_rollback BEFORE UPDATE ON locale_probe BEGIN "
                + "SELECT RAISE(ROLLBACK, 'forced_trigger_rollback'); END");
      }

      IllegalStateException caught = null;
      try {
        new LocalizeImporter(db).localizeAll();
      } catch (IllegalStateException expected) {
        caught = expected;
      }
      require(caught != null, "localizeAndCommit did not throw on trigger rollback");
      require(
          caught.getCause() != null
              && caught.getCause().getMessage() != null
              && caught.getCause().getMessage().contains("forced_trigger_rollback"),
          "primary trigger failure was masked: " + caught);
      require(
          scalar(db, "SELECT COUNT(*) FROM locale_probe WHERE Name_cn IS NOT NULL") == 0,
          "dirty row remained after localizeAndCommit rollback");
      requireZeroLeases(db, "localizeAndCommit failure");
    }
  }

  private static void verifyStatusDefsBatchRollbackAndRecovery(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      seedStatusDefs(db);
      try (Connection conn = db.open(); var stmt = conn.createStatement()) {
        stmt.execute(
            "CREATE TRIGGER trg_abort_501 BEFORE UPDATE ON character_status_def "
                + "WHEN NEW.status_key = 'StatKey501' BEGIN "
                + "SELECT RAISE(ABORT, 'abort_at_501'); END");
      }

      IllegalStateException caught = null;
      try {
        new LocalizeImporter(db).localizeAll();
      } catch (IllegalStateException expected) {
        caught = expected;
      }
      require(caught != null, "localizeStatusDefs did not throw on 501st row failure");
      require(
          caught.getMessage().contains("character_status_def"),
          "unexpected exception message: " + caught.getMessage());
      require(
          caught.getCause() != null
              && caught.getCause().getMessage() != null
              && caught.getCause().getMessage().contains("abort_at_501"),
          "original failure cause lost: " + caught);
      require(
          scalar(db, "SELECT COUNT(*) FROM character_status_def WHERE cn_name IS NOT NULL") == 0,
          "partial status_def updates leaked after 501st row abort");
      requireZeroLeases(db, "localizeStatusDefs failure");

      try (Connection conn = db.open(); var stmt = conn.createStatement()) {
        stmt.execute("DROP TRIGGER trg_abort_501");
      }
      var report = new LocalizeImporter(db).localizeAll();
      require(
          scalar(db, "SELECT COUNT(*) FROM character_status_def WHERE cn_name IS NOT NULL")
              == SNAKE_ROWS + 1L,
          "expected all 505 status_def rows updated after trigger removal");
      require(report.rowsFilled() == SNAKE_ROWS + 1L, "unexpected report rowsFilled: " + report);
      requireZeroLeases(db, "localizeStatusDefs recovery");
    }
  }

  private static void seedStatusDefs(Database db) throws SQLException {
    try (Connection conn = db.open(); var stmt = conn.createStatement()) {
      stmt.execute("CREATE TABLE character_status_def (status_key TEXT PRIMARY KEY, cn_name TEXT)");
      try (var insert =
          conn.prepareStatement("INSERT INTO character_status_def(status_key, cn_name) VALUES (?, NULL)")) {
        insert.setString(1, "DIRECT_STAT");
        insert.addBatch();
        for (int i = 1; i <= SNAKE_ROWS; i++) {
          insert.setString(1, String.format("StatKey%03d", i));
          insert.addBatch();
        }
        insert.executeBatch();
      }
    }
  }

  private static void verifyMissingStatusDefsTable(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      try (Connection conn = db.open(); var stmt = conn.createStatement()) {
        stmt.execute("CREATE TABLE item_demo (row_id INTEGER PRIMARY KEY, src_file TEXT, Name TEXT)");
        stmt.execute("INSERT INTO item_demo VALUES (1, 'item_demo.xml', 'Probe.ItemName')");
      }
      var report = new LocalizeImporter(db).localizeAll();
      require(report.tables() == 1 && report.columns() == 1 && report.rowsFilled() == 1,
          "unexpected report without character_status_def: " + report);
      require(
          scalar(db, "SELECT COUNT(*) FROM item_demo WHERE Name_cn = '测试道具'") == 1,
          "normal table localization failed when character_status_def is absent");
      requireZeroLeases(db, "missing character_status_def");
    }
  }

  private static void verifyMetadataTablesExcludedFromLocalization(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      try (Connection conn = db.open(); var stmt = conn.createStatement()) {
        stmt.execute("CREATE TABLE sdb_type_map (parent_type TEXT PRIMARY KEY, table_name TEXT)");
        stmt.execute("INSERT INTO sdb_type_map VALUES ('T', 'KEY_TEST')");
        stmt.execute("CREATE TABLE item_demo (row_id INTEGER PRIMARY KEY, src_file TEXT, Name TEXT)");
        stmt.execute("INSERT INTO item_demo VALUES (1, 'item_demo.xml', 'KEY_TEST')");
      }
      var report = new LocalizeImporter(db).localizeAll();
      require(report.tables() == 1, "expected only item_demo localized, got: " + report);
      require(
          !hasColumn(db, "sdb_type_map", "table_name_cn"),
          "sdb_type_map must not be polluted with table_name_cn");
      require(
          scalar(db, "SELECT COUNT(*) FROM item_demo WHERE Name_cn = '测试键值'") == 1,
          "item_demo should still be localized");
      requireZeroLeases(db, "metadata exclusion");
    }
  }

  private static void verifyLikeWildcardEscapePreservesSdbPrefixedBusinessTables(Path dbPath)
      throws Exception {
    try (var db = new Database(dbPath.toString())) {
      try (Connection conn = db.open(); var stmt = conn.createStatement()) {
        stmt.execute("CREATE TABLE sdb_meta (Name TEXT)");
        stmt.execute("INSERT INTO sdb_meta VALUES ('KEY_TEST')");
        stmt.execute("CREATE TABLE SDB_extra (Name TEXT)");
        stmt.execute("INSERT INTO SDB_extra VALUES ('KEY_TEST')");
        stmt.execute("CREATE TABLE SdbDemo (row_id INTEGER PRIMARY KEY, src_file TEXT, Name TEXT)");
        stmt.execute("INSERT INTO SdbDemo VALUES (1, 'sdb_demo.xml', 'KEY_TEST')");
        stmt.execute("CREATE TABLE SqliteDemo (row_id INTEGER PRIMARY KEY, src_file TEXT, Name TEXT)");
        stmt.execute("INSERT INTO SqliteDemo VALUES (1, 'sqlite_demo.xml', 'KEY_TEST')");
        stmt.execute(
            "CREATE TABLE NormalDemo (row_id INTEGER PRIMARY KEY AUTOINCREMENT, src_file TEXT, Name TEXT)");
        stmt.execute("INSERT INTO NormalDemo (src_file, Name) VALUES ('normal_demo.xml', 'KEY_TEST')");
      }
      var report = new LocalizeImporter(db).localizeAll();
      require(
          report.tables() == 3,
          "预期仅 SdbDemo、SqliteDemo 与 NormalDemo 参与本地化，实际: " + report);
      require(
          hasColumn(db, "SdbDemo", "Name_cn")
              && scalar(db, "SELECT COUNT(*) FROM SdbDemo WHERE Name_cn = '测试键值'") == 1,
          "SdbDemo 应生成并填充 Name_cn 列");
      require(
          hasColumn(db, "SqliteDemo", "Name_cn")
              && scalar(db, "SELECT COUNT(*) FROM SqliteDemo WHERE Name_cn = '测试键值'") == 1,
          "SqliteDemo 应生成并填充 Name_cn 列");
      require(
          hasColumn(db, "NormalDemo", "Name_cn")
              && scalar(db, "SELECT COUNT(*) FROM NormalDemo WHERE Name_cn = '测试键值'") == 1,
          "NormalDemo 应生成并填充 Name_cn 列");
      require(!hasColumn(db, "sdb_meta", "Name_cn"), "内部元数据表 sdb_meta 不应生成 Name_cn 列");
      require(!hasColumn(db, "SDB_extra", "Name_cn"), "大小写混合元数据表 SDB_extra 不应生成 Name_cn 列");
      require(
          !hasColumn(db, "sqlite_sequence", "name_cn"),
          "SQLite 内部表 sqlite_sequence 不应生成 name_cn 列");
      requireZeroLeases(db, "like wildcard escape filter");
    }
  }

  private static void verifySdbImporterRollbackCleansMemoryCache(Path workspace) throws Exception {
    Path srcDir = Files.createDirectories(workspace.resolve("sdb-rollback-src"));
    Files.writeString(
        srcDir.resolve("01-ok.xml"),
        "<root><item type=\"Trial::Alpha\"><Id value=\"a1\"/></item></root>");
    Files.writeString(
        srcDir.resolve("02-fail.xml"),
        "<root><item type=\"Trial::Alpha\"><Id value=\"a2\"/><Extra value=\"e2\"/></item>"
            + "<item type=\"Trial::Beta\"><Id value=\"b1\"/></item></root>");
    Path dbPath = workspace.resolve("sdb-rollback.db");
    try (var db = new Database(dbPath.toString())) {
      try (Connection conn = db.open(); var stmt = conn.createStatement()) {
        stmt.execute(
            "CREATE TABLE sdb_source_import_state (source_file TEXT PRIMARY KEY, sha256 TEXT NOT NULL)");
        stmt.execute(
            "CREATE TRIGGER trg_fail_second_sdb BEFORE INSERT ON sdb_source_import_state "
                + "WHEN NEW.source_file = '02-fail.xml' BEGIN "
                + "SELECT RAISE(ABORT, 'forced_sdb_rollback'); END");
      }
      var importer = new SdbImporter(db);
      boolean failed = false;
      try {
        importer.importAll(srcDir);
      } catch (IllegalStateException expected) {
        failed = true;
      }
      require(failed, "expected second SDB file import to fail");
      require(
          importer.tables().equals(java.util.Set.of("Alpha")),
          "rolled-back Beta table leaked into SdbImporter memory cache: " + importer.tables());
      require(!hasColumn(db, "Alpha", "Extra"), "rolled-back Alpha.Extra column leaked to DB");
      require(
          scalar(db, "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='Beta'") == 0,
          "rolled-back Beta table leaked to DB");
      try (Connection conn = db.open(); var stmt = conn.createStatement()) {
        stmt.execute("DROP TRIGGER trg_fail_second_sdb");
      }
      importer.importAll(srcDir);
      require(
          importer.tables().equals(java.util.Set.of("Alpha", "Beta")),
          "retry import did not register Alpha and Beta: " + importer.tables());
      require(hasColumn(db, "Alpha", "Extra"), "retry import missed Alpha.Extra column");
      require(scalar(db, "SELECT COUNT(*) FROM Beta") == 1, "retry import missed Beta row");
      requireZeroLeases(db, "sdb importer rollback recovery");
    }
  }

  private static void verifyRelationBuilderRollbackAndRecovery(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      seedShopTables(db);
      verifyBuildDerivedRollback(db);
      verifyContextualSellItemRollback(db);
      verifyRelationBuilderSuccess(db);
    }
  }

  private static void seedShopTables(Database db) throws SQLException {
    try (Connection conn = db.open(); var stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE ShopInfo ("
              + "row_id INTEGER PRIMARY KEY, "
              + "Id TEXT, "
              + "src_file TEXT, "
              + "ShopType TEXT, "
              + "TargetVillage TEXT, "
              + "ArenaId TEXT, "
              + "SellItems_Id TEXT)");
      stmt.execute(
          "INSERT INTO ShopInfo (row_id, Id, src_file, ShopType, TargetVillage, ArenaId, SellItems_Id) "
              + "VALUES (1, 'SHOP_A', 'Shop_BASE.xml', 'NORMAL', 'V1', '', '')");
      stmt.execute(
          "INSERT INTO ShopInfo (row_id, Id, src_file, ShopType, TargetVillage, ArenaId, SellItems_Id) "
              + "VALUES (2, 'SHOP_A', 'Shop_CN.xml', 'NORMAL', 'V1', '', '')");

      stmt.execute(
          "CREATE TABLE LimitedNpcShopItemInfo "
              + "(row_id INTEGER PRIMARY KEY, Id TEXT, Shop_row_id INTEGER)");
      stmt.execute("INSERT INTO LimitedNpcShopItemInfo VALUES (10, 'SHOP_A', 2)");

      stmt.execute(
          "CREATE TABLE SellItem ("
              + "row_id INTEGER PRIMARY KEY, "
              + "Id TEXT, "
              + "SellItemId TEXT, "
              + "_parent_type TEXT, "
              + "_parent_row_id TEXT, "
              + "_parent_table TEXT)");
      stmt.execute(
          "INSERT INTO SellItem VALUES "
              + "(100, 'ITEM_1', NULL, 'Apple::Sdb::ShopInfo', '2', 'ShopInfo')");
      stmt.execute(
          "INSERT INTO SellItem VALUES "
              + "(101, 'LIMIT_1', 'ITEM_1', 'Apple::Sdb::LimitedNpcShopItemInfo', '10', 'LimitedNpcShopItemInfo')");
    }
  }

  private static void verifyBuildDerivedRollback(Database db) throws SQLException {
    try (Connection conn = db.open(); var stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TRIGGER trg_fail_derived BEFORE UPDATE ON SellItem BEGIN "
              + "SELECT RAISE(ABORT, 'fail_derived'); END");
    }

    var failed = new RelationBuilder(db).build();
    requireZeroLeases(db, "buildDerived failure");
    require(failed.failedStages() >= 1 && failed.hasFailures(),
        "expected buildDerived failure to be recorded in report: " + failed);
    require(
        !hasColumn(db, "ShopInfo", "Region") && !hasColumn(db, "ShopInfo", "IsCanonical"),
        "ShopInfo derived columns leaked after buildDerived rollback");
    require(
        !hasColumn(db, "SellItem", "RowKind"),
        "SellItem RowKind leaked after buildDerived rollback");

    try (Connection conn = db.open(); var stmt = conn.createStatement()) {
      stmt.execute("DROP TRIGGER trg_fail_derived");
    }
  }

  private static void verifyContextualSellItemRollback(Database db) throws SQLException {
    try (Connection conn = db.open(); var stmt = conn.createStatement()) {
      stmt.execute("ALTER TABLE SellItem ADD COLUMN Shop_row_id INTEGER");
      stmt.execute("ALTER TABLE SellItem ADD COLUMN SellItemRef_shop_id TEXT");
      stmt.execute("ALTER TABLE SellItem ADD COLUMN SellItemRef_row_id INTEGER");
      stmt.execute(
          "CREATE TRIGGER trg_fail_contextual BEFORE UPDATE OF SellItemRef_row_id ON SellItem "
              + "BEGIN SELECT RAISE(ABORT, 'fail_contextual'); END");
    }

    var failed = new RelationBuilder(db).build();
    requireZeroLeases(db, "buildContextualSellItem failure");
    require(failed.failedStages() == 1 && failed.hasFailures(),
        "expected buildContextualSellItem failure to be recorded in report: " + failed);
    require(
        scalar(db, "SELECT COUNT(*) FROM ShopInfo WHERE IsCanonical = 1 AND Region = 'CN'") == 1,
        "buildDerived should commit independently before buildContextualSellItem fails");
    require(
        scalar(
                db,
                "SELECT COUNT(*) FROM SellItem WHERE Shop_row_id IS NOT NULL "
                    + "OR SellItemRef_shop_id IS NOT NULL OR SellItemRef_row_id IS NOT NULL")
            == 0,
        "SellItem contextual updates leaked after buildContextualSellItem rollback");

    try (Connection conn = db.open(); var stmt = conn.createStatement()) {
      stmt.execute("DROP TRIGGER trg_fail_contextual");
    }
  }

  private static void verifyRelationBuilderSuccess(Database db) throws SQLException {
    var report = new RelationBuilder(db).build();
    requireZeroLeases(db, "RelationBuilder success");
    require(
        scalar(db, "SELECT COUNT(*) FROM ShopInfo WHERE Region = 'CN' AND IsCanonical = 1") == 1,
        "canonical CN shop not marked");
    require(
        scalar(db, "SELECT COUNT(*) FROM ShopInfo WHERE Region = 'BASE' AND IsCanonical = 0") == 1,
        "non-canonical BASE shop not marked");
    require(
        scalar(db, "SELECT COUNT(*) FROM SellItem WHERE RowKind = 'GOODS' AND Shop_row_id = 2")
            == 1,
        "GOODS SellItem row mismatch");
    require(
        scalar(
                db,
                "SELECT COUNT(*) FROM SellItem WHERE RowKind = 'LIMIT' AND Shop_row_id = 2 "
                    + "AND SellItemRef_shop_id = 'SHOP_A' AND SellItemRef_row_id = 100")
            == 1,
        "LIMIT SellItem contextual pointer mismatch");
    require(report.pointerRows() >= 1, "expected resolved contextual SellItem count >= 1: " + report);
    require(report.failedStages() == 0 && !report.hasFailures(),
        "expected zero failedStages on clean build: " + report);
  }

  private static void verifyIndexIdsRollbackAndPointerDecoupling(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      seedIndexIdsConflictDb(db);

      var failed = new RelationBuilder(db).build();
      requireZeroLeases(db, "indexIds conflict");
      require(
          !hasIndex(db, "idx_Alpha_Id") && !hasIndex(db, "idx_ItemInfo_Id"),
          "preceding Id indexes leaked as half-committed DDL after idx_Beta_Id conflict");
      require(
          scalar(db, "SELECT marker FROM idx_Beta_Id") == 77,
          "conflicting idx_Beta_Id table was corrupted");
      require(failed.idIndexes() == 0, "failed indexIds should report 0 indexes: " + failed);
      require(
          failed.pointerColumns() == SdbRelationLayout.POINTERS.size(),
          "POINTERS stage was skipped after indexIds failure: " + failed);
      require(
          failed.pointerRows() >= 1
              && scalar(db, "SELECT Item_row_id FROM ExchangeItem WHERE row_id = 1") == 10,
          "valid pointer ExchangeItem.Item_row_id was not populated after indexIds failure");
      require(
          failed.failedStages() == 1 && failed.hasFailures(),
          "expected failedStages == 1 after indexIds conflict: " + failed);

      requireBuildStrictThrows(db);

      try (Connection conn = db.open(); var stmt = conn.createStatement()) {
        stmt.execute("DROP TABLE idx_Beta_Id");
      }
      var recovered = new RelationBuilder(db).buildStrict();
      requireZeroLeases(db, "indexIds recovery");
      require(
          hasIndex(db, "idx_Alpha_Id")
              && hasIndex(db, "idx_Beta_Id")
              && hasIndex(db, "idx_ItemInfo_Id"),
          "expected all Id indexes present after recovery");
      require(
          recovered.failedStages() == 0 && !recovered.hasFailures(),
          "expected zero failedStages after recovery: " + recovered);
    }
  }

  private static void seedIndexIdsConflictDb(Database db) throws SQLException {
    try (Connection conn = db.open(); var stmt = conn.createStatement()) {
      stmt.execute("CREATE TABLE Alpha (row_id INTEGER PRIMARY KEY, Id TEXT)");
      stmt.execute("INSERT INTO Alpha VALUES (1, 'A_1')");
      stmt.execute("CREATE TABLE Beta (row_id INTEGER PRIMARY KEY, Id TEXT)");
      stmt.execute("INSERT INTO Beta VALUES (1, 'B_1')");
      // Inject B1 naming collision: an existing table occupies idx_Beta_Id.
      stmt.execute("CREATE TABLE idx_Beta_Id (marker INTEGER)");
      stmt.execute("INSERT INTO idx_Beta_Id VALUES (77)");
      // Seed a valid POINTERS pair (ExchangeItem.ItemId -> ItemInfo.Id) to verify decoupling.
      stmt.execute("CREATE TABLE ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT)");
      stmt.execute("INSERT INTO ItemInfo VALUES (10, 'ITEM_OK')");
      stmt.execute("CREATE TABLE ExchangeItem (row_id INTEGER PRIMARY KEY, ItemId TEXT)");
      stmt.execute("INSERT INTO ExchangeItem VALUES (1, 'ITEM_OK')");
    }
  }

  private static void verifyPipedLocalizationRefreshOnDictUpdate(
      Path workspace, Path baselineResourceRoot) throws Exception {
    Path dictRoot = Files.createDirectories(workspace.resolve("piped-refresh-locale"));
    Path dictFile =
        Files.createDirectories(dictRoot.resolve("Common/Database"))
            .resolve("FontConfig_zh-Hans.txt");
    Files.writeString(
        dictFile,
        "tr \"KEY_SINGLE\" = \"单列旧译\"\n"
            + "tr \"KEY_A\" = \"甲旧\"\n"
            + "tr \"KEY_B\" = \"乙旧\"\n"
            + "tr \"KEY_A|KEY_EXACT\" = \"整串直译旧\"\n"
            + "tr \"KEY_EXACT\" = \"拆分误译旧\"\n");
    try (var db = new Database(workspace.resolve("piped-refresh.db").toString())) {
      seedPipedRefreshTable(db);
      Locale.reloadLocale(dictRoot.toString(), "zh-Hans");
      new LocalizeImporter(db).localizeAll();
      assertPipedRefreshValues(db, "单列旧译", "甲旧|乙旧", "整串直译旧");

      Files.writeString(
          dictFile,
          "tr \"KEY_SINGLE\" = \"单列新译\"\n"
              + "tr \"KEY_A\" = \"甲新\"\n"
              + "tr \"KEY_B\" = \"乙新\"\n"
              + "tr \"KEY_A|KEY_EXACT\" = \"整串直译新\"\n"
              + "tr \"KEY_EXACT\" = \"拆分误译新\"\n");
      Locale.reloadLocale(dictRoot.toString(), "zh-Hans");
      new LocalizeImporter(db).localizeAll();
      assertPipedRefreshValues(db, "单列新译", "甲新|乙新", "整串直译新");
      requireZeroLeases(db, "piped localization rerun refresh");
    } finally {
      Locale.load(baselineResourceRoot.toString());
    }
  }

  private static void seedPipedRefreshTable(Database db) throws SQLException {
    try (Connection conn = db.open(); var stmt = conn.createStatement()) {
      stmt.execute("CREATE TABLE piped_probe (row_id INTEGER PRIMARY KEY, src_file TEXT, Name TEXT, Desc TEXT)");
      stmt.execute("INSERT INTO piped_probe VALUES (1, 'piped_probe.xml', 'KEY_SINGLE', 'KEY_A|KEY_B')");
      stmt.execute("INSERT INTO piped_probe VALUES (2, 'piped_probe.xml', 'KEY_SINGLE', 'KEY_A|KEY_B')");
      stmt.execute("INSERT INTO piped_probe VALUES (3, 'piped_probe.xml', 'KEY_SINGLE', 'KEY_A|KEY_EXACT')");
    }
  }

  private static void assertPipedRefreshValues(
      Database db, String expectedName, String expectedPiped, String expectedDirect)
      throws SQLException {
    require(
        scalar(db, "SELECT COUNT(*) FROM piped_probe WHERE Name_cn = '" + expectedName + "'") == 3,
        "普通列未刷新为预期译文: " + expectedName);
    require(
        scalar(
                db,
                "SELECT COUNT(*) FROM piped_probe WHERE row_id IN (1, 2) AND Desc_cn = '"
                    + expectedPiped
                    + "'")
            == 2,
        "管道多值列未同步刷新为预期译文: " + expectedPiped);
    require(
        scalar(
                db,
                "SELECT COUNT(*) FROM piped_probe WHERE row_id = 3 AND Desc_cn = '"
                    + expectedDirect
                    + "'")
            == 1,
        "整串精确命中管道列被误覆盖，预期: " + expectedDirect);
  }

  private static void requireBuildStrictThrows(Database db) {
    IllegalStateException strictFailure = null;
    try {
      new RelationBuilder(db).buildStrict();
    } catch (IllegalStateException expected) {
      strictFailure = expected;
    }
    require(strictFailure != null, "buildStrict did not throw when failedStages > 0");
    requireZeroLeases(db, "buildStrict failure");
  }

  private static boolean hasIndex(Database db, String indexName) throws SQLException {
    return scalar(
            db,
            "SELECT COUNT(*) FROM sqlite_master WHERE type='index' AND name='" + indexName + "'")
        > 0;
  }

  private static boolean hasColumn(Database db, String table, String column) throws SQLException {
    try (Connection conn = db.open();
        var stmt = conn.createStatement();
        var rows = stmt.executeQuery("PRAGMA table_info(\"" + table + "\")")) {
      while (rows.next()) {
        if (column.equals(rows.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }

  private static long scalar(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        var stmt = conn.createStatement();
        var rows = stmt.executeQuery(sql)) {
      return rows.next() ? rows.getLong(1) : 0L;
    }
  }

  private static void requireZeroLeases(Database db, String phase) {
    int[] counts = db.openLeaseCounts();
    require(
        counts[0] == 0 && counts[1] == 0 && counts[2] == 0,
        "non-zero database leases after " + phase + ": " + Arrays.toString(counts));
  }

  private static void require(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError(reason);
    }
  }
}

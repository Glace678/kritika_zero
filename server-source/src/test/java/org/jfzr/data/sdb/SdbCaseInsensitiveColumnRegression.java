/* 【模块职责】验证 SDB 补列与本地化在 SQLite ASCII 大小写变体列场景下的幂等性与无冲突回填。
 * 【上游入口与下游输出】独立 main 入口在临时 SQLite 库中调用 SdbRelationSql、RelationBuilder 与 LocalizeImporter。
 * 【线程模型与不变量】单线程离线回归；不产生重复列异常、不污染非 ASCII 判等、且连接租约归零。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅操作临时目录中的合成表，不触碰真实资源库或存档。
 */
package org.jfzr.data.sdb;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.data.Locale;

public final class SdbCaseInsensitiveColumnRegression {
  private SdbCaseInsensitiveColumnRegression() {}

  public static void main(String[] args) throws Exception {
    Path workspace = Files.createTempDirectory("sdb-case-column-");
    Path resourceRoot = writeSyntheticLocale(workspace.resolve("resource"));
    Locale.load(resourceRoot.toString());

    verifyAsciiMatchingRules();
    verifyParentColumnCaseCollision(workspace.resolve("parent-case.db"));
    verifyDerivedAndPointerColumnCaseCollision(workspace.resolve("derived-pointer-case.db"));
    verifyLocalizeColumnCaseCollision(workspace.resolve("localize-case.db"));

    System.out.println("PASS SdbCaseInsensitiveColumnRegression");
  }

  private static Path writeSyntheticLocale(Path root) throws Exception {
    Path dir = Files.createDirectories(root.resolve("Common/Database"));
    String content =
        "tr \"Probe.ItemName\" = \"测试道具\"\n"
            + "tr \"Probe.ItemTitle\" = \"测试标题\"\n"
            + "tr \"Probe.ExistingCnKey\" = \"不应被二次翻译\"\n";
    Files.writeString(dir.resolve("FontConfig_zh-Hans.txt"), content);
    return root;
  }

  private static void verifyAsciiMatchingRules() {
    List<String> cols = List.of("_Parent_Table", "Name_CN", "Ä_Col", "I_Col");
    require(SdbRelationSql.hasColumn(cols, "_parent_table"), "ASCII case variant should match");
    require(SdbRelationSql.hasColumn(cols, "name_cn"), "ASCII case variant should match");
    require(!SdbRelationSql.hasColumn(cols, "ä_col"), "non-ASCII Ä must not match ä");
    require(!SdbRelationSql.hasColumn(cols, "\u0131_col"), "Turkish dotless ı must not match I");
    require(!SdbRelationSql.hasColumn(cols, "\u0130_col"), "Turkish dotted İ must not match I");
    require(SdbRelationSql.asciiEndsWith("Name_CN", "_cn"), "Name_CN should match _cn suffix");
    require(SdbRelationSql.asciiEndsWith("Name_Cn", "_cn"), "Name_Cn should match _cn suffix");
    require(!SdbRelationSql.asciiEndsWith("Name_cn", "_c\u00f1"), "non-ASCII suffix must not match");
  }

  private static void verifyParentColumnCaseCollision(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      try (Connection conn = db.open(); var stmt = conn.createStatement()) {
        stmt.execute(
            "CREATE TABLE SampleChild ("
                + "row_id INTEGER PRIMARY KEY, "
                + "_parent_type TEXT, "
                + "_parent_row_id TEXT, "
                + "_Parent_Table TEXT)");
        stmt.execute("INSERT INTO SampleChild VALUES (1, 'Apple::Sdb::ShopInfo', '2', NULL)");
      }

      var first = new RelationBuilder(db).buildStrict();
      require(first.failedStages() == 0 && !first.hasFailures(), "first build failed: " + first);
      require(first.parentTables() == 0, "expected no duplicate _parent_table added: " + first);
      require(
          scalar(db, "SELECT COUNT(*) FROM SampleChild WHERE _Parent_Table = 'ShopInfo'") == 1,
          "_Parent_Table was not backfilled");
      requireZeroLeases(db, "parent case collision first build");

      var second = new RelationBuilder(db).buildStrict();
      require(second.failedStages() == 0 && !second.hasFailures(), "second build failed: " + second);
      require(
          scalar(db, "SELECT COUNT(*) FROM SampleChild WHERE _Parent_Table = 'ShopInfo'") == 1,
          "_Parent_Table lost value on idempotent rebuild");
      requireZeroLeases(db, "parent case collision second build");
    }
  }

  private static void verifyDerivedAndPointerColumnCaseCollision(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      seedCaseVariantDerivedAndPointerTables(db);

      var first = new RelationBuilder(db).buildStrict();
      require(first.failedStages() == 0 && !first.hasFailures(), "derived/pointer build failed: " + first);
      assertDerivedAndPointerValues(db);
      requireZeroLeases(db, "derived/pointer case collision first build");

      var second = new RelationBuilder(db).buildStrict();
      require(second.failedStages() == 0 && !second.hasFailures(), "derived/pointer rebuild failed: " + second);
      assertDerivedAndPointerValues(db);
      requireZeroLeases(db, "derived/pointer case collision second build");
    }
  }

  private static void seedCaseVariantDerivedAndPointerTables(Database db) throws SQLException {
    try (Connection conn = db.open(); var stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE ShopInfo ("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT, ShopType TEXT, "
              + "TargetVillage TEXT, ArenaId TEXT, SellItems_Id TEXT, "
              + "region TEXT, iscanonical INTEGER)");
      stmt.execute(
          "INSERT INTO ShopInfo VALUES "
              + "(1, 'SHOP_A', 'Shop_BASE.xml', 'NORMAL', '', '', NULL, NULL, NULL)");
      stmt.execute(
          "INSERT INTO ShopInfo VALUES "
              + "(2, 'SHOP_A', 'Shop_CN.xml', 'NORMAL', '', '', NULL, NULL, NULL)");

      stmt.execute(
          "CREATE TABLE LimitedNpcShopItemInfo "
              + "(row_id INTEGER PRIMARY KEY, Id TEXT, Shop_row_id INTEGER)");
      stmt.execute("INSERT INTO LimitedNpcShopItemInfo VALUES (10, 'SHOP_A', 2)");

      stmt.execute(
          "CREATE TABLE SellItem ("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, SellItemId TEXT, OutputItemId TEXT, "
              + "Price_Gold INTEGER, OutputItemStackCount INTEGER, RequiredLevelRange TEXT, "
              + "RequiredTierAttackPowerRange TEXT, Probability REAL, AppearStagesInfo_Stages TEXT, "
              + "ItemCategory TEXT, VisibleClassType TEXT, LimitCount INTEGER, ResetDay INTEGER, "
              + "IsAccount TEXT, _parent_type TEXT, _parent_row_id TEXT, _Parent_Table TEXT, "
              + "rowkind TEXT, shop_row_id INTEGER, sellitemref_row_id INTEGER, sellitemref_shop_id TEXT)");
      stmt.execute(
          "INSERT INTO SellItem VALUES "
              + "(100, 'ITEM_1', NULL, 'ITEM_OK', 100, 1, '', '', 1.0, '', '', '', 0, 0, 'false', "
              + "'Apple::Sdb::ShopInfo', '2', NULL, NULL, NULL, NULL, NULL)");
      stmt.execute(
          "INSERT INTO SellItem VALUES "
              + "(101, 'LIMIT_1', 'ITEM_1', NULL, 0, 1, '', '', 1.0, '', '', '', 5, 1, 'false', "
              + "'Apple::Sdb::LimitedNpcShopItemInfo', '10', NULL, NULL, NULL, NULL, NULL)");

      stmt.execute(
          "CREATE TABLE ItemInfo ("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, Name_cn TEXT, Grade TEXT, ItemLevel INTEGER)");
      stmt.execute("INSERT INTO ItemInfo VALUES (10, 'ITEM_OK', '测试道具', 'RARE', 1)");
      stmt.execute(
          "CREATE TABLE ExchangeItem (row_id INTEGER PRIMARY KEY, ItemId TEXT, item_row_id INTEGER)");
      stmt.execute("INSERT INTO ExchangeItem VALUES (1, 'ITEM_OK', NULL)");
    }
  }

  private static void assertDerivedAndPointerValues(Database db) throws SQLException {
    require(
        scalar(db, "SELECT COUNT(*) FROM ShopInfo WHERE region = 'CN' AND iscanonical = 1") == 1,
        "ShopInfo case-variant derived columns not populated");
    require(
        scalar(db, "SELECT COUNT(*) FROM SellItem WHERE rowkind = 'GOODS' AND shop_row_id = 2") == 1,
        "SellItem GOODS case-variant columns not populated");
    require(
        scalar(
                db,
                "SELECT COUNT(*) FROM SellItem WHERE rowkind = 'LIMIT' AND shop_row_id = 2 "
                    + "AND sellitemref_shop_id = 'SHOP_A' AND sellitemref_row_id = 100")
            == 1,
        "SellItem LIMIT contextual case-variant columns not populated");
    require(
        scalar(db, "SELECT item_row_id FROM ExchangeItem WHERE row_id = 1") == 10,
        "ExchangeItem case-variant pointer column not populated");
  }

  private static void verifyLocalizeColumnCaseCollision(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      try (Connection conn = db.open(); var stmt = conn.createStatement()) {
        stmt.execute(
            "CREATE TABLE sdb_source_field_map ("
                + "table_name TEXT COLLATE NOCASE NOT NULL, "
                + "raw_path TEXT NOT NULL, "
                + "column_name TEXT COLLATE NOCASE NOT NULL, "
                + "PRIMARY KEY(table_name, raw_path), UNIQUE(table_name, column_name))");
        stmt.execute(
            "INSERT INTO sdb_source_field_map VALUES ('ITEM_CASE_DEMO', 'Name', 'Name')");
        stmt.execute("CREATE TABLE item_case_demo (Name TEXT, Name_CN TEXT, Title TEXT)");
        stmt.execute("INSERT INTO item_case_demo VALUES ('Probe.ItemName', 'Probe.ExistingCnKey', 'Probe.ItemTitle')");
      }

      var first = new LocalizeImporter(db).localizeAll();
      require(first.tables() == 1 && first.columns() == 2 && first.rowsFilled() == 2,
          "unexpected localize report on first run: " + first);
      assertLocalizedCaseTable(db);
      requireZeroLeases(db, "localize case collision first run");

      var second = new LocalizeImporter(db).localizeAll();
      require(second.tables() == 1 && second.columns() == 2 && second.rowsFilled() == 2,
          "unexpected localize report on second run: " + second);
      assertLocalizedCaseTable(db);
      requireZeroLeases(db, "localize case collision second run");
    }
  }

  private static void assertLocalizedCaseTable(Database db) throws SQLException {
    try (Connection conn = db.open()) {
      List<String> cols = SdbRelationSql.columnsOf(conn, "item_case_demo");
      require(
          cols.equals(List.of("Name", "Name_CN", "Title", "Title_cn")),
          "unexpected columns after localization: " + cols);
    }
    require(
        scalar(db, "SELECT COUNT(*) FROM item_case_demo WHERE Name_CN = '测试道具' AND Title_cn = '测试标题'")
            == 1,
        "localized values were not written to Name_CN and Title_cn");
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

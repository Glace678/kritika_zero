/* 【模块职责】验证 RelationBuilder 缺表缺列安全跳过、正整数父行键过滤、自引用指针环路检测与 SQL 标识符/列类型加固。
 * 【上游入口与下游输出】独立 main 入口在临时 SQLite 库中调用 RelationBuilder 与 SdbRelationSql。
 * 【线程模型与不变量】单线程离线回归；环路检测触发事务回滚，每次校验后数据库连接租约必须归零。
 * 【安全修改指南（供人类与轻量 AI 阅读）】运行 L048RelationResilienceTest 核验 POC-05 至 POC-08 及 SQL 安全防线。
 */
package org.jfzr.zenith;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Arrays;
import org.jfzr.data.Database;
import org.jfzr.data.sdb.RelationBuilder;
import org.jfzr.data.sdb.SdbRelationSql;

public final class L048RelationResilienceTest {
  private L048RelationResilienceTest() {}

  public static void main(String[] args) throws Exception {
    Path workspace = Files.createTempDirectory("l048-relation-resilience-");
    verifySellItemWithoutShopTablesSkipsSafely(workspace.resolve("poc05-partial-sellitem.db"));
    verifyMinimalSellItemMissingParentTableSkipsSafely(workspace.resolve("poc06-min-sellitem.db"));
    verifySellItemMissingParentTableDoesNotRollbackShopInfo(
        workspace.resolve("poc06-sellitem-no-rollback.db"));
    verifyMinimalShopInfoMissingSrcFileSkipsSafely(workspace.resolve("poc06-min-shopinfo.db"));
    verifyMissingIsCanonicalSkipsFilteredLookupAndFallsBack(
        workspace.resolve("poc06-missing-iscanonical-pointer.db"));
    verifyCaseInsensitivePointerLookupAndMissingRowIdGuards(
        workspace.resolve("poc06-case-and-rowid-guards.db"));
    verifyMalformedParentRowIdsRejected(workspace.resolve("poc07-bad-parent-row-id.db"));
    verifyNpcSelfLoopBlockedAndRolledBack(workspace.resolve("poc08-npc-self-loop.db"));
    verifyNpcTwoNodeCycleBlockedAndRolledBack(workspace.resolve("poc08-npc-two-cycle.db"));
    verifyNpcAcyclicChainSucceeds(workspace.resolve("poc08-npc-acyclic.db"));
    verifySqlIdentifierLiteralAndColumnTypeGuards(workspace.resolve("sql-guards.db"));
    System.out.println("PASS L048RelationResilienceTest");
  }

  private static void verifySellItemWithoutShopTablesSkipsSafely(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      try (Connection conn = db.open(); var stmt = conn.createStatement()) {
        stmt.execute(
            "CREATE TABLE SellItem ("
                + "row_id INTEGER PRIMARY KEY, Id TEXT, SellItemId TEXT, "
                + "_parent_type TEXT, _parent_row_id TEXT, _parent_table TEXT)");
        stmt.execute(
            "INSERT INTO SellItem VALUES (1, 'ITEM_1', NULL, 'Apple::Sdb::ShopInfo', '2', 'ShopInfo')");
      }
      var report = new RelationBuilder(db).buildStrict();
      requireZeroLeases(db, "poc05 partial SellItem");
      require(report.failedStages() == 0 && !report.hasFailures(),
          "缺少 LimitedNpcShopItemInfo/ShopInfo 时 buildStrict 应安全跳过: " + report);
      require(scalar(db, "SELECT COUNT(*) FROM SellItem WHERE RowKind = 'GOODS'") == 1L,
          "仅含 SellItem 时 RowKind 应正常回填为 GOODS");
    }
  }

  private static void verifyMinimalSellItemMissingParentTableSkipsSafely(Path dbPath)
      throws Exception {
    try (var db = new Database(dbPath.toString())) {
      try (Connection conn = db.open(); var stmt = conn.createStatement()) {
        stmt.execute("CREATE TABLE SellItem (row_id INTEGER PRIMARY KEY, Id TEXT)");
        stmt.execute("INSERT INTO SellItem VALUES (1, 'ITEM_ONLY')");
      }
      var report = new RelationBuilder(db).buildStrict();
      requireZeroLeases(db, "poc06 minimal SellItem");
      require(report.failedStages() == 0 && !report.hasFailures(),
          "简化 SellItem 缺 _parent_table 时 buildStrict 不应失败: " + report);
    }
  }

  private static void verifyMinimalShopInfoMissingSrcFileSkipsSafely(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      try (Connection conn = db.open(); var stmt = conn.createStatement()) {
        stmt.execute("CREATE TABLE ShopInfo (row_id INTEGER PRIMARY KEY, Id TEXT)");
        stmt.execute("INSERT INTO ShopInfo VALUES (1, 'SHOP_ONLY')");
      }
      var report = new RelationBuilder(db).buildStrict();
      requireZeroLeases(db, "poc06 minimal ShopInfo");
      require(report.failedStages() == 0 && !report.hasFailures(),
          "简化 ShopInfo 缺 src_file 时 buildStrict 不应失败: " + report);
    }
  }

  private static void verifySellItemMissingParentTableDoesNotRollbackShopInfo(Path dbPath)
      throws Exception {
    try (var db = new Database(dbPath.toString())) {
      try (Connection conn = db.open(); var stmt = conn.createStatement()) {
        stmt.execute("CREATE TABLE ShopInfo (row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT)");
        stmt.execute("INSERT INTO ShopInfo VALUES (1, 'SHOP_1', 'Shop_BASE.xml')");
        stmt.execute("INSERT INTO ShopInfo VALUES (2, 'SHOP_1', 'Shop_CN.xml')");
        stmt.execute("CREATE TABLE SellItem (row_id INTEGER PRIMARY KEY, Id TEXT)");
        stmt.execute("INSERT INTO SellItem VALUES (10, 'ITEM_ONLY')");
      }
      var report = new RelationBuilder(db).build();
      requireZeroLeases(db, "poc06 SellItem missing _parent_table with ShopInfo");
      require(hasColumn(db, "ShopInfo", "IsCanonical") && hasColumn(db, "ShopInfo", "Region"),
          "SellItem 缺 _parent_table 不应回滚同事务的 ShopInfo.IsCanonical/Region");
      require(scalar(db, "SELECT COUNT(*) FROM ShopInfo WHERE Region = 'CN' AND IsCanonical = 1") == 1L,
          "ShopInfo 规范行分类结果应成功提交");
      require(!hasColumn(db, "SellItem", "RowKind"),
          "SellItem 缺 _parent_table 时应跳过 RowKind 填充");
      require(report.failedStages() == 1,
          "仅应因 v_shop 视图缺列记录 1 个失败阶段，派生列阶段不应失败: " + report);
    }
  }

  private static void verifyMissingIsCanonicalSkipsFilteredLookupAndFallsBack(Path dbPath)
      throws Exception {
    try (var db = new Database(dbPath.toString())) {
      try (Connection conn = db.open(); var stmt = conn.createStatement()) {
        stmt.execute(
            "CREATE TABLE ShopInfo (row_id INTEGER PRIMARY KEY, Id TEXT, SellItems_Id TEXT)");
        stmt.execute("INSERT INTO ShopInfo VALUES (1, 'SHOP_A', 'SHOP_A')");
        stmt.execute("CREATE TABLE LimitedNpcShopItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT)");
        stmt.execute("INSERT INTO LimitedNpcShopItemInfo VALUES (20, 'SHOP_A')");
        stmt.execute("CREATE TABLE FixedNpcInfo (row_id INTEGER PRIMARY KEY, Id TEXT, ShopId TEXT)");
        stmt.execute("INSERT INTO FixedNpcInfo VALUES (30, 'NPC_1', 'SHOP_A')");
      }
      var report = new RelationBuilder(db).buildStrict();
      requireZeroLeases(db, "poc06 missing IsCanonical pointer fallback");
      require(report.failedStages() == 0 && !report.hasFailures(),
          "ShopInfo 缺 src_file 导致无 IsCanonical 列时 buildStrict 应零失败通过: " + report);
      require(
          scalar(db, "SELECT COUNT(*) FROM FixedNpcInfo WHERE Shop_row_id = 20 AND Shop_table = 'LimitedNpcShopItemInfo'")
              == 1L,
          "跳过缺少 IsCanonical 的 ShopInfo lookup 后，FixedNpcInfo 应继续回退命中 LimitedNpcShopItemInfo");
      require(
          scalar(db, "SELECT COUNT(*) FROM LimitedNpcShopItemInfo WHERE Shop_row_id IS NOT NULL") == 0L,
          "缺少 IsCanonical 时 LimitedNpcShopItemInfo.Shop_row_id 应安全保持为空");
      require(
          scalar(db, "SELECT COUNT(*) FROM ShopInfo WHERE SellItems_row_id IS NOT NULL") == 0L,
          "缺少 IsCanonical 时 ShopInfo.SellItems_row_id 应安全保持为空");
    }
  }

  private static void verifyCaseInsensitivePointerLookupAndMissingRowIdGuards(Path dbPath)
      throws Exception {
    try (var db = new Database(dbPath.toString())) {
      try (Connection conn = db.open(); var stmt = conn.createStatement()) {
        stmt.execute("CREATE TABLE ItemInfo (ROW_ID INTEGER PRIMARY KEY, id TEXT)");
        stmt.execute("INSERT INTO ItemInfo VALUES (7, 'ITEM_CASE')");
        stmt.execute("CREATE TABLE ExchangeItem (row_id INTEGER PRIMARY KEY, itemid TEXT)");
        stmt.execute("INSERT INTO ExchangeItem VALUES (1, 'ITEM_CASE')");
        stmt.execute("CREATE TABLE FixedNpcInfo (Id TEXT)");
        stmt.execute("INSERT INTO FixedNpcInfo VALUES ('NPC_NO_ROWID')");
        stmt.execute("CREATE TABLE FixedNpc (row_id INTEGER PRIMARY KEY, Id TEXT)");
        stmt.execute("INSERT INTO FixedNpc VALUES (2, 'NPC_NO_ROWID')");
        stmt.execute("CREATE TABLE Npc (Id TEXT, BaseNpcId TEXT)");
        stmt.execute("INSERT INTO Npc VALUES ('NPC_SELF', 'NPC_SELF')");
      }
      var report = new RelationBuilder(db).buildStrict();
      requireZeroLeases(db, "poc06 case-insensitive and missing row_id guards");
      require(report.failedStages() == 0 && !report.hasFailures(),
          "大小写变体列与缺 row_id 目标/自引用表场景下 buildStrict 应零失败通过: " + report);
      require(
          scalar(db, "SELECT Item_row_id FROM ExchangeItem WHERE row_id = 1") == 7L,
          "大小写无关列校验应正常解析 ExchangeItem.itemid -> ItemInfo.id");
      require(
          scalar(db, "SELECT COUNT(*) FROM FixedNpc WHERE Info_row_id IS NOT NULL") == 0L,
          "目标表 FixedNpcInfo 缺 row_id 时应安全跳过查找");
      require(
          scalar(db, "SELECT COUNT(*) FROM Npc WHERE BaseNpc_row_id IS NOT NULL") == 0L,
          "自引用源表 Npc 缺 row_id 时应安全跳过查找与环路检测");
    }
  }

  private static void verifyMalformedParentRowIdsRejected(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      seedShopAndMalformedSellItems(db);
      var report = new RelationBuilder(db).buildStrict();
      requireZeroLeases(db, "poc07 malformed _parent_row_id");
      require(report.failedStages() == 0 && !report.hasFailures(),
          "畸形 _parent_row_id 场景不应导致 buildStrict 失败: " + report);

      require(
          scalar(db, "SELECT COUNT(*) FROM SellItem WHERE row_id = 100 AND _parent_table = 'ShopInfo' AND Shop_row_id = 2")
              == 1L,
          "合法正整数 _parent_row_id='2' 应正常绑定 _parent_table 与 Shop_row_id");
      require(
          scalar(
                  db,
                  "SELECT COUNT(*) FROM SellItem WHERE row_id IN (101, 102, 103, 104, 105)"
                      + " AND (_parent_table IS NOT NULL OR Shop_row_id IS NOT NULL)")
              == 0L,
          "负数、零、空串与非数字 _parent_row_id 不应写入 _parent_table 或 Shop_row_id");
    }
  }

  private static void seedShopAndMalformedSellItems(Database db) throws SQLException {
    try (Connection conn = db.open(); var stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE ShopInfo (row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT, "
              + "ShopType TEXT, TargetVillage TEXT, ArenaId TEXT, SellItems_Id TEXT)");
      stmt.execute(
          "INSERT INTO ShopInfo VALUES (2, 'SHOP_OK', 'Shop_CN.xml', 'NORMAL', 'V1', '', '')");
      stmt.execute(
          "CREATE TABLE LimitedNpcShopItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT, Shop_row_id INTEGER)");
      stmt.execute("INSERT INTO LimitedNpcShopItemInfo VALUES (10, 'SHOP_OK', 2)");
      stmt.execute(
          "CREATE TABLE SellItem ("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, SellItemId TEXT, "
              + "_parent_type TEXT, _parent_row_id TEXT)");
      stmt.execute("INSERT INTO SellItem VALUES (100, 'VALID', NULL, 'Apple::Sdb::ShopInfo', '2')");
      stmt.execute("INSERT INTO SellItem VALUES (101, 'NEG', NULL, 'Apple::Sdb::ShopInfo', '-999')");
      stmt.execute(
          "INSERT INTO SellItem VALUES (102, 'TEXT', NULL, 'Apple::Sdb::ShopInfo', 'not_a_num')");
      stmt.execute("INSERT INTO SellItem VALUES (103, 'ZERO', NULL, 'Apple::Sdb::ShopInfo', '0')");
      stmt.execute("INSERT INTO SellItem VALUES (104, 'EMPTY', NULL, 'Apple::Sdb::ShopInfo', '')");
      stmt.execute(
          "INSERT INTO SellItem VALUES (105, 'MIXED', NULL, 'Apple::Sdb::ShopInfo', '2abc')");
    }
  }

  private static void verifyNpcSelfLoopBlockedAndRolledBack(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      try (Connection conn = db.open(); var stmt = conn.createStatement()) {
        stmt.execute("CREATE TABLE Npc (row_id INTEGER PRIMARY KEY, Id TEXT, BaseNpcId TEXT)");
        stmt.execute("INSERT INTO Npc VALUES (1, 'NPC_SELF', 'NPC_SELF')");
      }
      requireBuildStrictThrows(db, "poc08 npc self-loop");
      require(!hasColumn(db, "Npc", "BaseNpc_row_id"),
          "自环检测回滚后不应残留 BaseNpc_row_id 列");
    }
  }

  private static void verifyNpcTwoNodeCycleBlockedAndRolledBack(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      try (Connection conn = db.open(); var stmt = conn.createStatement()) {
        stmt.execute(
            "CREATE TABLE Npc ("
                + "row_id INTEGER PRIMARY KEY, Id TEXT, BaseNpcId TEXT, BaseNpc_row_id INTEGER)");
        stmt.execute("INSERT INTO Npc VALUES (1, 'NPC_A', 'NPC_B', NULL)");
        stmt.execute("INSERT INTO Npc VALUES (2, 'NPC_B', 'NPC_A', NULL)");
      }
      requireBuildStrictThrows(db, "poc08 npc 2-node cycle");
      require(scalar(db, "SELECT COUNT(*) FROM Npc WHERE BaseNpc_row_id IS NOT NULL") == 0L,
          "二元环回滚后 Npc.BaseNpc_row_id 必须保持全空");
    }
  }

  private static void verifyNpcAcyclicChainSucceeds(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      try (Connection conn = db.open(); var stmt = conn.createStatement()) {
        stmt.execute("CREATE TABLE Npc (row_id INTEGER PRIMARY KEY, Id TEXT, BaseNpcId TEXT)");
        stmt.execute("INSERT INTO Npc VALUES (1, 'NPC_ROOT', '')");
        stmt.execute("INSERT INTO Npc VALUES (2, 'NPC_MID', 'NPC_ROOT')");
        stmt.execute("INSERT INTO Npc VALUES (3, 'NPC_LEAF', 'NPC_MID')");
      }
      var report = new RelationBuilder(db).buildStrict();
      requireZeroLeases(db, "poc08 npc acyclic");
      require(report.failedStages() == 0 && !report.hasFailures(),
          "无环 NPC 继承链应通过 buildStrict: " + report);
      require(scalar(db, "SELECT BaseNpc_row_id FROM Npc WHERE row_id = 3") == 2L
              && scalar(db, "SELECT BaseNpc_row_id FROM Npc WHERE row_id = 2") == 1L,
          "无环 NPC 继承链指针值不正确");
    }
  }

  private static void verifySqlIdentifierLiteralAndColumnTypeGuards(Path dbPath) throws Exception {
    requireIllegalArgument(() -> SdbRelationSql.quote(null), "quote(null)");
    requireIllegalArgument(() -> SdbRelationSql.quote(""), "quote(empty)");
    requireIllegalArgument(() -> SdbRelationSql.quote("bad\0ident"), "quote(NUL)");
    require("\"a\"\"b\"".equals(SdbRelationSql.quote("a\"b")), "quote 应正确转义双引号");

    require("'O''Reilly'".equals(SdbRelationSql.quoteLiteral("O'Reilly")),
        "quoteLiteral 应正确转义单引号");
    requireIllegalArgument(() -> SdbRelationSql.quoteLiteral(null), "quoteLiteral(null)");
    requireIllegalArgument(() -> SdbRelationSql.quoteLiteral("x\0y"), "quoteLiteral(NUL)");

    try (var db = new Database(dbPath.toString()); Connection conn = db.open()) {
      try (var stmt = conn.createStatement()) {
        stmt.execute("CREATE TABLE Probe (row_id INTEGER PRIMARY KEY)");
      }
      requireIllegalArgument(
          () -> SdbRelationSql.addColumn(conn, "Probe", "c1", null), "addColumn(null type)");
      requireIllegalArgument(
          () -> SdbRelationSql.addColumn(conn, "Probe", "c1", "TEXT; DROP TABLE Probe"),
          "addColumn(sql injection type)");
      requireIllegalArgument(
          () -> SdbRelationSql.addColumn(conn, "Probe", "c1", "VARCHAR"),
          "addColumn(non-whitelist type)");

      SdbRelationSql.addColumn(conn, "Probe", "col_text", "TEXT");
      SdbRelationSql.addColumn(conn, "Probe", "col_int", "integer");
      SdbRelationSql.addColumn(conn, "Probe", "col_real", "REAL");
      SdbRelationSql.addColumn(conn, "Probe", "col_blob", "BLOB");
      SdbRelationSql.addColumn(conn, "Probe", "col_num", "NUMERIC");
    }
  }

  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void requireIllegalArgument(ThrowingRunnable action, String label) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    } catch (Exception unexpected) {
      throw new AssertionError(label + " 应抛出 IllegalArgumentException，实际为: " + unexpected);
    }
    throw new AssertionError(label + " 未抛出 IllegalArgumentException");
  }

  private static void requireBuildStrictThrows(Database db, String phase) {
    IllegalStateException caught = null;
    try {
      new RelationBuilder(db).buildStrict();
    } catch (IllegalStateException expected) {
      caught = expected;
    }
    require(caught != null, phase + " 未按预期触发 buildStrict 熔断");
    requireZeroLeases(db, phase);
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
        phase + " 后存在未释放数据库连接租约: " + Arrays.toString(counts));
  }

  private static void require(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError(reason);
    }
  }
}

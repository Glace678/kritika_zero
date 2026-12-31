/* 【模块职责】验证 RelationBuilder 重建 SellItem 上下文指针时隔离普通商品父表并重置失效限购引用。
 * 【上游入口与下游输出】独立 main 入口在临时 SQLite 库中调用 RelationBuilder.build / buildStrict。
 * 【线程模型与不变量】单线程离线回归；每次构建后连接租约归零，重跑保持幂等且不污染普通商品行。
 * 【安全修改指南（供人类与轻量 AI 阅读）】运行 RelationBuilderSellItemPollutionRegression 核验串店隔离、脏库自愈与重跑清零。
 */
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Comparator;
import org.jfzr.data.Database;
import org.jfzr.data.sdb.RelationBuilder;

public final class RelationBuilderSellItemPollutionRegression {
  private static int assertions;

  private RelationBuilderSellItemPollutionRegression() {}

  public static void main(String[] args) throws Exception {
    Path workspace = Files.createTempDirectory("relation-sellitem-pollution-");
    try {
      verifyGoodsRowIdCollisionIsolationAndSelfHeal(workspace.resolve("collision.db"));
      verifyLimitResolutionAndClearIdempotency(workspace.resolve("idempotency.db"));
      System.out.println(
          "PASS RelationBuilderSellItemPollutionRegression (" + assertions + " assertions)");
    } finally {
      deleteRecursively(workspace);
    }
  }

  private static void verifyGoodsRowIdCollisionIsolationAndSelfHeal(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      seedCollisionSchema(db);
      var first = new RelationBuilder(db).buildStrict();
      requireZeroLeases(db, "collision first build");
      require(!first.hasFailures(), "collision first build 不应存在失败阶段: " + first);

      assertSellItemState(db, 1L, "GOODS", 1L, null, null);
      assertSellItemState(db, 2L, "GOODS", 1L, null, null);
      assertIndexesExist(db);

      // 模拟历史脏库已被旧版本写入污染值，重跑 buildStrict 应自动清零自愈。
      try (Connection conn = db.open(); var stmt = conn.createStatement()) {
        stmt.executeUpdate(
            "UPDATE SellItem SET SellItemRef_shop_id = 'SHOP_LIMITED_X', SellItemRef_row_id = 999"
                + " WHERE row_id = 1");
      }
      var healed = new RelationBuilder(db).buildStrict();
      requireZeroLeases(db, "collision heal build");
      require(!healed.hasFailures(), "collision heal build 不应存在失败阶段: " + healed);
      assertSellItemState(db, 1L, "GOODS", 1L, null, null);
      assertSellItemState(db, 2L, "GOODS", 1L, null, null);
    }
  }

  private static void verifyLimitResolutionAndClearIdempotency(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      seedSameShopSchema(db);
      var initial = new RelationBuilder(db).build();
      requireZeroLeases(db, "limit initial build");
      require(!initial.hasFailures(), "limit initial build 不应存在失败阶段: " + initial);

      assertSellItemState(db, 1L, "GOODS", 1L, null, null);
      assertSellItemState(db, 2L, "LIMIT", 1L, "SHOP_SAME", 1L);
      require(
          resolvedLimitCount(db) == 1L,
          "初始同店限购解析计数应为 1，实际为 " + resolvedLimitCount(db));

      clearSellItemIdAndVerifyReset(db, "''", "empty string");
      restoreLimitAndVerify(db);
      clearSellItemIdAndVerifyReset(db, "NULL", "null");
      restoreLimitAndVerify(db);

      // 指向不存在商品时同样应将 SellItemRef_row_id 重置为 NULL。
      try (Connection conn = db.open(); var stmt = conn.createStatement()) {
        stmt.executeUpdate("UPDATE SellItem SET SellItemId = 'MISSING_GOODS' WHERE row_id = 2");
      }
      var missing = new RelationBuilder(db).build();
      requireZeroLeases(db, "limit missing target build");
      require(!missing.hasFailures(), "limit missing target build 不应存在失败阶段: " + missing);
      assertSellItemState(db, 2L, "LIMIT", 1L, "SHOP_SAME", null);
      require(resolvedLimitCount(db) == 0L, "指向缺失商品时同店解析计数应为 0");
      assertIndexesExist(db);
    }
  }

  private static void clearSellItemIdAndVerifyReset(Database db, String sqlValue, String label)
      throws Exception {
    try (Connection conn = db.open(); var stmt = conn.createStatement()) {
      stmt.executeUpdate("UPDATE SellItem SET SellItemId = " + sqlValue + " WHERE row_id = 2");
    }
    var rerun = new RelationBuilder(db).build();
    requireZeroLeases(db, "limit clear " + label);
    require(!rerun.hasFailures(), "limit clear " + label + " 不应存在失败阶段: " + rerun);
    assertSellItemState(db, 2L, "LIMIT", 1L, "SHOP_SAME", null);
    require(
        resolvedLimitCount(db) == 0L,
        "清空 SellItemId(" + label + ") 后同店解析计数应归 0，实际为 " + resolvedLimitCount(db));
  }

  private static void restoreLimitAndVerify(Database db) throws Exception {
    try (Connection conn = db.open(); var stmt = conn.createStatement()) {
      stmt.executeUpdate("UPDATE SellItem SET SellItemId = 'GOODS_1' WHERE row_id = 2");
    }
    var restored = new RelationBuilder(db).build();
    requireZeroLeases(db, "limit restore");
    require(!restored.hasFailures(), "limit restore 不应存在失败阶段: " + restored);
    assertSellItemState(db, 2L, "LIMIT", 1L, "SHOP_SAME", 1L);
    require(resolvedLimitCount(db) == 1L, "恢复 SellItemId 后同店解析计数应回到 1");
  }

  private static void seedCollisionSchema(Database db) throws SQLException {
    try (Connection conn = db.open(); var stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE ShopInfo ("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT, "
              + "ShopType TEXT, TargetVillage TEXT, ArenaId TEXT, SellItems_Id TEXT)");
      stmt.execute(
          "INSERT INTO ShopInfo VALUES (1, 'SHOP_NORMAL', 'ShopInfo.xml', 'NORMAL', '', '', '')");
      stmt.execute(
          "CREATE TABLE LimitedNpcShopItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT)");
      stmt.execute("INSERT INTO LimitedNpcShopItemInfo VALUES (1, 'SHOP_LIMITED_X')");
      stmt.execute(
          "CREATE TABLE SellItem ("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, SellItemId TEXT, "
              + "_parent_type TEXT, _parent_row_id TEXT)");
      stmt.execute(
          "INSERT INTO SellItem VALUES (1, 'GOODS_1', '', 'Apple::Sdb::ShopInfo', '1')");
      stmt.execute(
          "INSERT INTO SellItem VALUES (2, 'GOODS_2', 'GOODS_1', 'Apple::Sdb::ShopInfo', '1')");
    }
  }

  private static void seedSameShopSchema(Database db) throws SQLException {
    try (Connection conn = db.open(); var stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE ShopInfo ("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT, "
              + "ShopType TEXT, TargetVillage TEXT, ArenaId TEXT, SellItems_Id TEXT)");
      stmt.execute(
          "INSERT INTO ShopInfo VALUES (1, 'SHOP_SAME', 'ShopInfo_CN.xml', 'NORMAL', '', '', '')");
      stmt.execute(
          "CREATE TABLE LimitedNpcShopItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT)");
      stmt.execute("INSERT INTO LimitedNpcShopItemInfo VALUES (1, 'SHOP_SAME')");
      stmt.execute(
          "CREATE TABLE SellItem ("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, SellItemId TEXT, "
              + "_parent_type TEXT, _parent_row_id TEXT)");
      stmt.execute(
          "INSERT INTO SellItem VALUES (1, 'GOODS_1', '', 'Apple::Sdb::ShopInfo', '1')");
      stmt.execute(
          "INSERT INTO SellItem VALUES ("
              + "2, 'LIM_1', 'GOODS_1', 'Apple::Sdb::LimitedNpcShopItemInfo', '1')");
    }
  }

  private static void assertSellItemState(
      Database db,
      long rowId,
      String expectedRowKind,
      Long expectedShopRowId,
      String expectedRefShopId,
      Long expectedRefRowId)
      throws SQLException {
    String sql =
        "SELECT RowKind, Shop_row_id, SellItemRef_shop_id, SellItemRef_row_id"
            + " FROM SellItem WHERE row_id = ?";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, rowId);
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), "SellItem 缺少 row_id=" + rowId);
        String rowKind = rs.getString(1);
        Long shopRowId = rs.getObject(2) == null ? null : rs.getLong(2);
        String refShopId = rs.getString(3);
        Long refRowId = rs.getObject(4) == null ? null : rs.getLong(4);
        require(
            java.util.Objects.equals(expectedRowKind, rowKind),
            "row_id=" + rowId + " RowKind 预期 " + expectedRowKind + " 实际 " + rowKind);
        require(
            java.util.Objects.equals(expectedShopRowId, shopRowId),
            "row_id=" + rowId + " Shop_row_id 预期 " + expectedShopRowId + " 实际 " + shopRowId);
        require(
            java.util.Objects.equals(expectedRefShopId, refShopId),
            "row_id="
                + rowId
                + " SellItemRef_shop_id 预期 "
                + expectedRefShopId
                + " 实际 "
                + refShopId);
        require(
            java.util.Objects.equals(expectedRefRowId, refRowId),
            "row_id=" + rowId + " SellItemRef_row_id 预期 " + expectedRefRowId + " 实际 " + refRowId);
      }
    }
  }

  private static void assertIndexesExist(Database db) throws SQLException {
    require(
        scalar(
                db,
                "SELECT COUNT(*) FROM sqlite_master WHERE type='index'"
                    + " AND name='idx_SellItem_Shop_row_id'")
            == 1L,
        "缺少索引 idx_SellItem_Shop_row_id");
    require(
        scalar(
                db,
                "SELECT COUNT(*) FROM sqlite_master WHERE type='index'"
                    + " AND name='idx_SellItem_SellItemRef_row_id'")
            == 1L,
        "缺少索引 idx_SellItem_SellItemRef_row_id");
  }

  private static long resolvedLimitCount(Database db) throws SQLException {
    return scalar(
        db, "SELECT COUNT(*) FROM SellItem WHERE RowKind = 'LIMIT' AND SellItemRef_row_id IS NOT NULL");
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
    assertions++;
  }

  private static void deleteRecursively(Path root) throws IOException {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}

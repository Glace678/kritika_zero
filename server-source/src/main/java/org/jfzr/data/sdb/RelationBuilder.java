/* 【模块职责】在已导入静态表上重建父级、引用和业务视图。
 * 【上游入口与下游输出】Bootstrap 与 ServerEntry 运行 build，返回各类补齐数量。
 * 【线程模型与不变量】分类构建分批事务；单视图替换原子，某个视图失败不代表前序全部回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用缺目标表、冲突 Id 和无法建立视图反例，不能把日志当完整性证明。
 */

package org.jfzr.data.sdb;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import static org.jfzr.data.sdb.SdbRelationSql.*;
import static org.jfzr.data.sdb.SdbRelationLayout.POINTERS;
import static org.jfzr.data.sdb.SdbRelationLayout.VIEWS;
import org.jfzr.data.sdb.SdbRelationLayout.Pointer;
import org.jfzr.data.sdb.SdbRelationLayout.ViewSpec;
import java.util.LinkedHashSet;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.data.dao.TransactionRollback;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class RelationBuilder {
  private static final Logger log = LoggerFactory.getLogger(RelationBuilder.class);
  private final Database db;

  public RelationBuilder(Database inputDb) {
    this.db = inputDb;
  }

  private record ParentCounts(int addedColumns, int indexedTables, int failedStages) {}
  private record PointerCounts(int idIndexes, int definitions, long resolvedRows, int failedStages) {}
  private record ViewCounts(int committed, int failedStages) {}

  public Report build() {
    long started = System.currentTimeMillis();
    int failedStages = 0;
    ParentCounts parents = rebuildParents();
    failedStages += parents.failedStages();
    try {
      buildDerived();
    } catch (Exception failure) {
      failedStages++;
      log.warn("重建派生列失败: {}", failure.toString());
    }
    PointerCounts pointers = rebuildPointers();
    failedStages += pointers.failedStages();
    long resolvedRows = pointers.resolvedRows();
    try {
      resolvedRows += buildContextualSellItem();
    } catch (Exception failure) {
      failedStages++;
      log.warn("重建商品上下文指针失败: {}", failure.toString());
    }
    ViewCounts views = rebuildViews();
    failedStages += views.failedStages();
    var report = new Report(parents.addedColumns(), parents.indexedTables(), pointers.definitions(),
        resolvedRows, pointers.idIndexes(), views.committed(), failedStages);
    long elapsedMs = System.currentTimeMillis() - started;
    if (failedStages > 0) {
      log.warn("关系重建完成（存在 {} 个失败阶段）：{}（{} ms）", failedStages, report, elapsedMs);
    } else {
      log.info("关系重建完成：{}（{} ms）", report, elapsedMs);
    }
    return report;
  }

  public Report buildStrict() {
    Report report = build();
    if (report.failedStages() > 0) {
      throw new IllegalStateException(
          "关系重建存在 " + report.failedStages() + " 个失败阶段: " + report);
    }
    return report;
  }

  private PointerCounts rebuildPointers() {
    try (Connection connection = db.open()) {
      int idIndexes = 0;
      int failedStages = 0;
      try {
        idIndexes = indexIds(connection);
      } catch (Exception failure) {
        failedStages++;
        log.warn("重建 Id 索引失败: {}", failure.toString());
      }
      return fillPointers(connection, idIndexes, failedStages);
    } catch (Exception failure) {
      log.warn("重建外键/索引失败: {}", failure.toString());
      return new PointerCounts(0, 0, 0, 1);
    }
  }

  private static PointerCounts fillPointers(
      Connection connection, int idIndexes, int failedStages) {
    long resolvedRows = 0;
    boolean pointerFailed = false;
    for (Pointer pointer : POINTERS) {
      long rows = rebuildPointer(connection, pointer);
      if (rows < 0) {
        pointerFailed = true;
      } else {
        resolvedRows += rows;
      }
    }
    int totalFailures = failedStages + (pointerFailed ? 1 : 0);
    return new PointerCounts(idIndexes, POINTERS.size(), resolvedRows, totalFailures);
  }

  private static long rebuildPointer(Connection connection, Pointer pointer) {
    try {
      return SdbRelationPointers.fill(connection, pointer);
    } catch (Exception failure) {
      log.warn("指针 {}.{} 失败: {}", pointer.table(), pointer.column(), failure.toString());
      return -1L;
    }
  }

  private enum ViewOutcome {
    COMMITTED,
    SKIPPED,
    FAILED
  }

  private ViewCounts rebuildViews() {
    int committed = 0;
    boolean viewFailed = false;
    try (Connection connection = db.open()) {
      for (ViewSpec view : VIEWS) {
        ViewOutcome outcome = rebuildView(connection, view);
        if (outcome == ViewOutcome.COMMITTED) {
          committed++;
        } else if (outcome == ViewOutcome.FAILED) {
          viewFailed = true;
        }
      }
      return new ViewCounts(committed, viewFailed ? 1 : 0);
    } catch (Exception failure) {
      log.warn("重建视图失败: {}", failure.toString());
      return new ViewCounts(committed, 1);
    }
  }

  private static ViewOutcome rebuildView(Connection connection, ViewSpec spec) {
    try {
      List<String> missingTables = missingRequiredTables(connection, spec.requiredTables());
      if (!missingTables.isEmpty()) {
        dropView(connection, spec.name());
        log.debug(
            "视图 {} 跳过重建并清理既有视图（缺少依赖表: {}）",
            spec.name(),
            String.join(", ", missingTables));
        return ViewOutcome.SKIPPED;
      }
      replaceView(connection, spec.name(), spec.sql());
      return ViewOutcome.COMMITTED;
    } catch (Exception failure) {
      log.warn("视图 {} 创建失败: {}", spec.name(), failure.toString());
      return ViewOutcome.FAILED;
    }
  }

  private static List<String> missingRequiredTables(
      Connection connection, List<String> requiredTables) throws SQLException {
    var missing = new ArrayList<String>();
    for (String table : requiredTables) {
      if (!tableExists(connection, table)) {
        missing.add(table);
      }
    }
    return missing;
  }

  private static void dropView(Connection connection, String name) throws SQLException {
    try (var tx = new org.jfzr.feature.WriteTxn(connection);
        Statement statement = connection.createStatement()) {
      statement.executeUpdate("DROP VIEW IF EXISTS " + quote(name));
      tx.commit();
    }
  }

  private static void replaceView(Connection connection, String name, String definition)
      throws SQLException {
    try (var tx = new org.jfzr.feature.WriteTxn(connection);
        Statement statement = connection.createStatement()) {
      statement.executeUpdate("DROP VIEW IF EXISTS " + quote(name));
      statement.executeUpdate(definition);
      // SQLite defers view column/table resolution until the first query.
      try (var resolved = statement.executeQuery("SELECT * FROM " + quote(name) + " LIMIT 0")) {
        resolved.getMetaData();
      }
      tx.commit();
    }
  }

  private ParentCounts rebuildParents() {
    try (Connection connection = db.open(); var tx = new org.jfzr.feature.WriteTxn(connection)) {
      try (var ddl = connection.createStatement()) {
        ddl.executeUpdate("CREATE TABLE IF NOT EXISTS sdb_type_map (parent_type TEXT PRIMARY KEY, table_name TEXT)");
      }
      var tables = tablesWithColumns(connection, "_parent_type", "_parent_row_id");
      storeParentTypes(connection, tables);
      int added = 0;
      int indexed = 0;
      for (String table : tables) {
        if (addParentColumn(connection, table)) {
          added++;
        }
        if (indexChildren(connection, table)) {
          indexed++;
        }
      }
      tx.commit();
      return new ParentCounts(added, indexed, 0);
    } catch (Exception failure) {
      log.warn("重建父键失败: {}", failure.toString());
      return new ParentCounts(0, 0, 1);
    }
  }

  private static void storeParentTypes(Connection connection, List<String> tables) throws SQLException {
    var types = new LinkedHashSet<String>();
    for (String table : tables) {
      String query = "SELECT DISTINCT _parent_type FROM " + quote(table)
          + " WHERE _parent_type IS NOT NULL AND _parent_type <> ''";
      try (var read = connection.createStatement(); var values = read.executeQuery(query)) {
        while (values.next()) {
          types.add(values.getString(1));
        }
      }
    }
    String sql = "INSERT INTO sdb_type_map(parent_type,table_name) VALUES(?,?) "
        + "ON CONFLICT(parent_type) DO UPDATE SET table_name=excluded.table_name";
    try (var insert = connection.prepareStatement(sql)) {
      for (String type : types) {
        insert.setString(1, type);
        insert.setString(2, SdbImporter.tableNameOf(type, "?"));
        insert.addBatch();
      }
      insert.executeBatch();
    }
  }

  private static boolean addParentColumn(Connection connection, String table) throws SQLException {
    if (hasColumn(connection, table, "_parent_table")) {
      return false;
    }
    try (var ddl = connection.createStatement()) {
      ddl.executeUpdate("ALTER TABLE " + quote(table) + " ADD COLUMN _parent_table TEXT");
    }
    return true;
  }

  private static boolean indexChildren(Connection connection, String name) throws SQLException {
    String table = quote(name);
    String linked = positiveParentRowIdSql("_parent_row_id");
    if (scalar(connection, "SELECT EXISTS(SELECT 1 FROM " + table + " WHERE " + linked + ")") == 0) {
      return false;
    }
    String match = "SELECT m.table_name FROM sdb_type_map m WHERE m.parent_type=" + table + "._parent_type";
    try (var statement = connection.createStatement()) {
      // Only fill unresolved rows. Preserve curated mappings already present.
      statement.executeUpdate("UPDATE " + table + " SET _parent_table=(" + match + ")"
          + " WHERE _parent_table IS NULL AND " + linked + " AND EXISTS(" + match + ")");
      statement.executeUpdate("CREATE INDEX IF NOT EXISTS " + quote("idx_" + name + "_parent")
          + " ON " + table + " (_parent_table, _parent_row_id)");
    }
    return true;
  }

  private void buildDerived() throws Exception {
    try (var connection = db.open()) {
      connection.setAutoCommit(false);
      try {
        if (hasAllColumns(connection, "ShopInfo", "row_id", "Id", "src_file")) {
          classifyShops(connection);
        } else if (tableExists(connection, "ShopInfo")) {
          log.debug("跳过 ShopInfo 规范行分类（缺少必需列 row_id/Id/src_file）");
        }
        if (hasAllColumns(connection, "SellItem", "_parent_table")) {
          updateSellItemRowKind(connection);
        } else if (tableExists(connection, "SellItem")) {
          log.debug("跳过 SellItem RowKind 回填（缺少必需列 _parent_table）");
        }
        connection.commit();
      } catch (Exception failure) {
        TransactionRollback.connection(connection, failure);
        throw failure;
      }
    }
  }

  private static void updateSellItemRowKind(Connection connection) throws Exception {
    addColumn(connection, "SellItem", "RowKind", "TEXT");
    try (var statement = connection.createStatement()) {
      statement.executeUpdate(
          "UPDATE SellItem SET RowKind = CASE"
              + " WHEN _parent_table = 'LimitedNpcShopItemInfo' THEN 'LIMIT' ELSE 'GOODS' END");
    }
  }

  private static final String CN_SHOP_FILE_PREDICATE = "src_file LIKE '%\\_CN%' ESCAPE '\\'";

  private record ShopChoice(long row, boolean canonical) {}

  private static void classifyShops(Connection connection) throws Exception {
    addColumn(connection, "ShopInfo", "Region", "TEXT");
    addColumn(connection, "ShopInfo", "IsCanonical", "INTEGER");
    try (var sql = connection.createStatement()) {
      sql.executeUpdate(
          "UPDATE ShopInfo SET Region = CASE WHEN "
              + CN_SHOP_FILE_PREDICATE
              + " THEN 'CN' ELSE 'BASE' END");
      sql.executeUpdate("UPDATE ShopInfo SET IsCanonical = 0");
    }
    var choices = selectShops(connection);
    try (var update = connection.prepareStatement("UPDATE ShopInfo SET IsCanonical = ? WHERE row_id = ?")) {
      for (var shop : choices) {
        update.setLong(1, shop.canonical() ? 1 : 0);
        update.setLong(2, shop.row());
        update.addBatch();
      }
      update.executeBatch();
    }
    long canonical = scalar(connection, "SELECT COUNT(*) FROM ShopInfo WHERE IsCanonical = 1");
    log.info("  商店规范行: {}/{}（Region 已标）", canonical, choices.size());
  }

  private static List<ShopChoice> selectShops(Connection connection) throws SQLException {
    String sql =
        "SELECT row_id, Id FROM ShopInfo ORDER BY Id, ("
            + CN_SHOP_FILE_PREDICATE
            + ") DESC, row_id";
    var choices = new ArrayList<ShopChoice>();
    var seen = new HashSet<String>();
    try (var query = connection.createStatement(); var rows = query.executeQuery(sql)) {
      while (rows.next()) {
        choices.add(new ShopChoice(rows.getLong(1), seen.add(rows.getString(2))));
      }
    }
    return choices;
  }

  private long buildContextualSellItem() throws Exception {
    try (Connection connection = this.db.open()) {
      if (!hasContextualSellItemSchema(connection)) {
        log.debug("跳过 SellItem 商品上下文指针重建（缺少依赖表或必需列）");
        return 0L;
      }

      connection.setAutoCommit(false);
      try {
        populateContextualSellItem(connection);
        long currentScalar =
            scalar(connection, "SELECT COUNT(*) FROM SellItem WHERE RowKind = 'GOODS'");
        long localScalar =
            scalar(connection, "SELECT COUNT(*) FROM SellItem WHERE RowKind = 'LIMIT'");
        long scalar2 =
            scalar(
                connection,
                "SELECT COUNT(*) FROM SellItem WHERE RowKind = 'LIMIT' AND SellItemRef_row_id IS NOT NULL");
        connection.commit();
        log.info(
            "  SellItem: \u5546\u54c1={} \u9650\u8d2d={}\uff08\u540c\u5e97\u89e3\u6790 {}\uff09",
            new Object[] {currentScalar, localScalar, scalar2});
        return scalar2;
      } catch (Exception failure) {
        TransactionRollback.connection(connection, failure);
        throw failure;
      }
    }
  }

  private static boolean hasContextualSellItemSchema(Connection connection) throws SQLException {
    return hasAllColumns(
            connection, "SellItem", "row_id", "Id", "SellItemId",
            "_parent_table", "_parent_type", "_parent_row_id", "RowKind")
        && hasAllColumns(connection, "LimitedNpcShopItemInfo", "row_id", "Id", "Shop_row_id")
        && hasAllColumns(connection, "ShopInfo", "row_id", "Id", "IsCanonical");
  }

  private static void populateContextualSellItem(Connection connection) throws Exception {
    addColumn(connection, "SellItem", "Shop_row_id", "INTEGER");
    addColumn(connection, "SellItem", "SellItemRef_row_id", "INTEGER");
    addColumn(connection, "SellItem", "SellItemRef_shop_id", "TEXT");
    String validParent = positiveParentRowIdSql("_parent_row_id");
    String validChildParent = positiveParentRowIdSql("si._parent_row_id");

    try (Statement statement = connection.createStatement()) {
      statement.executeUpdate(
          "UPDATE SellItem SET Shop_row_id = CASE WHEN " + validParent
              + " THEN CASE WHEN _parent_table = 'ShopInfo' THEN CAST(_parent_row_id AS INTEGER)"
              + " ELSE (SELECT l.Shop_row_id FROM LimitedNpcShopItemInfo l"
              + " WHERE l.row_id = CAST(SellItem._parent_row_id AS INTEGER)) END ELSE NULL END");
      statement.executeUpdate(
          "UPDATE SellItem SET SellItemRef_shop_id = CASE WHEN " + validParent
              + " THEN (SELECT l.Id FROM LimitedNpcShopItemInfo l"
              + " WHERE l.row_id = CAST(SellItem._parent_row_id AS INTEGER)) ELSE NULL END");
      statement.executeUpdate(
          "UPDATE SellItem SET SellItemRef_row_id = ("
              + "SELECT si.row_id FROM SellItem si"
              + " JOIN ShopInfo sp ON CAST(si._parent_row_id AS INTEGER) = sp.row_id"
              + " WHERE si._parent_type = 'Apple::Sdb::ShopInfo' AND " + validChildParent
              + " AND sp.Id = SellItem.SellItemRef_shop_id AND si.Id = SellItem.SellItemId"
              + " ORDER BY (sp.IsCanonical = 1) DESC, si.row_id LIMIT 1)"
              + " WHERE SellItemId IS NOT NULL AND SellItemId <> ''");
      statement.executeUpdate(
          "CREATE INDEX IF NOT EXISTS idx_SellItem_Shop_row_id ON SellItem (Shop_row_id)");
      statement.executeUpdate(
          "CREATE INDEX IF NOT EXISTS idx_SellItem_SellItemRef_row_id ON SellItem (SellItemRef_row_id)");
    }
  }

  public static record Report(
      int parentTables,
      int parentIndexes,
      int pointerColumns,
      long pointerRows,
      int idIndexes,
      int views,
      int failedStages) {
    public Report(
        int parentTables,
        int parentIndexes,
        int pointerColumns,
        long pointerRows,
        int idIndexes,
        int views) {
      this(parentTables, parentIndexes, pointerColumns, pointerRows, idIndexes, views, 0);
    }

    public boolean hasFailures() {
      return this.failedStages > 0;
    }

    @Override
    public String toString() {
      String summary =
          this.parentTables
              + " \u7236\u952e\u8868 / "
              + this.parentIndexes
              + " \u7236\u952e\u7d22\u5f15 / "
              + this.pointerColumns
              + " \u6307\u9488\u5217 / "
              + this.pointerRows
              + " \u5f15\u7528\u884c / "
              + this.idIndexes
              + " Id \u7d22\u5f15 / "
              + this.views
              + " \u89c6\u56fe";
      return this.failedStages > 0
          ? summary + " / " + this.failedStages + " \u5931\u8d25\u9636\u6bb5"
          : summary;
    }
  }
}

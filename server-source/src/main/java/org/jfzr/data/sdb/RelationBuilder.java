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
import java.util.LinkedHashSet;
import java.util.List;
import org.jfzr.data.Database;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class RelationBuilder {
  private static final Logger log = LoggerFactory.getLogger(RelationBuilder.class);
  private final Database db;

  public RelationBuilder(Database inputDb) {
    this.db = inputDb;
  }

  public RelationBuilder.Report build() {
    long currentTimeMillis = System.currentTimeMillis();
    int[] numbers = new int[] {0, 0};
    int pointerColumns = 0;
    long pointerRows = 0L;
    int number = 0;
    int currentNumber = 0;

    try {
      this.buildParentTable(numbers);
    } catch (Exception failure) {
      log.warn("\u91cd\u5efa\u7236\u952e\u5931\u8d25: {}", failure.toString());
    }

    try {
      this.buildDerived();
    } catch (Exception currentFailure) {
      log.warn("\u91cd\u5efa\u6d3e\u751f\u5217\u5931\u8d25: {}", currentFailure.toString());
    }

    try (Connection connection = this.db.open()) {
      number = indexIds(connection);
      pointerColumns = POINTERS.size();

      for (Pointer pointer : POINTERS) {
        try {
          pointerRows += SdbRelationPointers.fill(connection, pointer);
        } catch (Exception localFailure) {
          log.debug(
              "\u6307\u9488 {} \u5931\u8d25: {}",
              pointer.table() + "." + pointer.column(),
              localFailure.toString());
        }
      }
    } catch (Exception failure2) {
      log.warn("\u91cd\u5efa\u5916\u952e/\u7d22\u5f15\u5931\u8d25: {}", failure2.toString());
    }

    try {
      pointerRows += this.buildContextualSellItem();
    } catch (Exception failure3) {
      log.warn(
          "\u91cd\u5efa\u5546\u54c1\u4e0a\u4e0b\u6587\u6307\u9488\u5931\u8d25: {}",
          failure3.toString());
    }

    try (Connection currentConnection = this.db.open()) {
      for (String[] parts : VIEWS) {
        try {
          replaceView(currentConnection, parts[0], parts[1]);
          currentNumber++;
        } catch (Exception failure4) {
          log.warn("\u89c6\u56fe {} \u521b\u5efa\u5931\u8d25: {}", parts[0], failure4.toString());
        }
      }
    } catch (Exception failure5) {
      log.warn("\u91cd\u5efa\u89c6\u56fe\u5931\u8d25: {}", failure5.toString());
    }

    RelationBuilder.Report report =
        new RelationBuilder.Report(
            numbers[0], numbers[1], pointerColumns, pointerRows, number, currentNumber);
    log.info(
        "\u5173\u7cfb\u91cd\u5efa\u5b8c\u6210\uff1a{}\uff08{} ms\uff09",
        report,
        System.currentTimeMillis() - currentTimeMillis);
    return report;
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

  private void buildParentTable(int[] numbers) throws Exception {
    try (Connection connection = this.db.open()) {
      connection.setAutoCommit(false);

      try (Statement statement = connection.createStatement()) {
        statement.executeUpdate(
            "CREATE TABLE IF NOT EXISTS sdb_type_map (parent_type TEXT PRIMARY KEY, table_name TEXT)");
      }

      var entries = tablesWithColumns(connection, "_parent_type", "_parent_row_id");
      var members = new LinkedHashSet<String>();

      for (String text : entries) {
        try (Statement currentStatement = connection.createStatement();
            ResultSet rows =
                currentStatement.executeQuery(
                    "SELECT DISTINCT _parent_type FROM "
                        + quote(text)
                        + " WHERE _parent_type IS NOT NULL AND _parent_type <> ''")) {
          while (rows.next()) {
            members.add(rows.getString(1));
          }
        }
      }

      try (PreparedStatement insertSdbTypeMap =
          connection.prepareStatement(
              "INSERT INTO sdb_type_map(parent_type, table_name) VALUES (?,?) ON CONFLICT(parent_type) DO UPDATE SET table_name=excluded.table_name")) {
        for (String currentText : members) {
          insertSdbTypeMap.setString(1, currentText);
          insertSdbTypeMap.setString(2, SdbImporter.tableNameOf(currentText, "?"));
          insertSdbTypeMap.addBatch();
        }

        insertSdbTypeMap.executeBatch();
      }

      for (String localText : entries) {
        var currentEntries = columnsOf(connection, localText);
        if (!currentEntries.contains("_parent_table")) {
          try (Statement localStatement = connection.createStatement()) {
            localStatement.executeUpdate(
                "ALTER TABLE " + quote(localText) + " ADD COLUMN _parent_table TEXT");
          }

          numbers[0]++;
        }

        long currentScalar =
            scalar(
                connection,
                "SELECT COUNT(*) FROM "
                    + quote(localText)
                    + " WHERE _parent_row_id IS NOT NULL AND _parent_row_id NOT IN ('0','')");
        if (currentScalar != 0L) {
          try (Statement statement2 = connection.createStatement()) {
            // Existing parent mappings may be curated; fill only newly imported, unresolved
            // children.
            statement2.executeUpdate(
                "UPDATE "
                    + quote(localText)
                    + " SET _parent_table=(SELECT m.table_name FROM sdb_type_map m WHERE m.parent_type="
                    + quote(localText)
                    + "._parent_type) WHERE _parent_table IS NULL AND _parent_row_id IS NOT NULL"
                    + " AND _parent_row_id NOT IN ('0','') AND EXISTS(SELECT 1 FROM sdb_type_map m WHERE m.parent_type="
                    + quote(localText)
                    + "._parent_type)");
            statement2.executeUpdate(
                "CREATE INDEX IF NOT EXISTS "
                    + quote("idx_" + localText + "_parent")
                    + " ON "
                    + quote(localText)
                    + " (_parent_table, _parent_row_id)");
            numbers[1]++;
          }
        }
      }

      connection.commit();
    }
  }

  private void buildDerived() throws Exception {
    try (Connection connection = this.db.open()) {
      connection.setAutoCommit(false);
      if (tableExists(connection, "ShopInfo")) {
        addColumn(connection, "ShopInfo", "Region", "TEXT");
        addColumn(connection, "ShopInfo", "IsCanonical", "INTEGER");

        try (Statement statement = connection.createStatement()) {
          statement.executeUpdate(
              "UPDATE ShopInfo SET Region = CASE WHEN src_file LIKE '%_CN%' THEN 'CN' ELSE 'BASE' END");
          statement.executeUpdate("UPDATE ShopInfo SET IsCanonical = 0");
        }

        var entries = new ArrayList<long[]>();

        try (Statement currentStatement = connection.createStatement();
            ResultSet rows =
                currentStatement.executeQuery(
                    "SELECT row_id, Id FROM ShopInfo ORDER BY Id, (src_file LIKE '%_CN%') DESC, row_id")) {
          var members = new HashSet<String>();

          while (rows.next()) {
            long identifier = rows.getLong(1);
            String text = rows.getString(2);
            entries.add(new long[] {identifier, members.add(text) ? 1L : 0L});
          }
        }

        try (PreparedStatement updateShopInfo =
            connection.prepareStatement("UPDATE ShopInfo SET IsCanonical = ? WHERE row_id = ?")) {
          for (long[] ids : entries) {
            updateShopInfo.setLong(1, ids[1]);
            updateShopInfo.setLong(2, ids[0]);
            updateShopInfo.addBatch();
          }

          updateShopInfo.executeBatch();
        }

        long currentScalar =
            scalar(connection, "SELECT COUNT(*) FROM ShopInfo WHERE IsCanonical = 1");
        log.info(
            "  \u5546\u5e97\u89c4\u8303\u884c: {}/{}\uff08Region \u5df2\u6807\uff09",
            currentScalar,
            entries.size());
      }

      if (tableExists(connection, "SellItem")) {
        addColumn(connection, "SellItem", "RowKind", "TEXT");

        try (Statement localStatement = connection.createStatement()) {
          localStatement.executeUpdate(
              "UPDATE SellItem SET RowKind = CASE WHEN _parent_table = 'LimitedNpcShopItemInfo' THEN 'LIMIT' ELSE 'GOODS' END");
        }
      }

      connection.commit();
    }
  }

  private long buildContextualSellItem() throws Exception {
    long identifier = 0L;

    try (Connection connection = this.db.open()) {
      if (!tableExists(connection, "SellItem")) {
        return 0L;
      }

      connection.setAutoCommit(false);
      addColumn(connection, "SellItem", "Shop_row_id", "INTEGER");
      addColumn(connection, "SellItem", "SellItemRef_row_id", "INTEGER");
      addColumn(connection, "SellItem", "SellItemRef_shop_id", "TEXT");

      try (Statement statement = connection.createStatement()) {
        statement.executeUpdate(
            "UPDATE SellItem SET Shop_row_id = CASE WHEN _parent_table = 'ShopInfo' THEN CAST(_parent_row_id AS INTEGER) ELSE (SELECT l.Shop_row_id FROM LimitedNpcShopItemInfo l WHERE l.row_id = CAST(SellItem._parent_row_id AS INTEGER)) END");
        statement.executeUpdate(
            "UPDATE SellItem SET SellItemRef_shop_id = (SELECT l.Id FROM LimitedNpcShopItemInfo l WHERE l.row_id = CAST(SellItem._parent_row_id AS INTEGER))");
        statement.executeUpdate(
            "UPDATE SellItem SET SellItemRef_row_id = (SELECT si.row_id FROM SellItem si JOIN ShopInfo sp ON CAST(si._parent_row_id AS INTEGER) = sp.row_id WHERE si._parent_type = 'Apple::Sdb::ShopInfo'   AND sp.Id = SellItem.SellItemRef_shop_id   AND si.Id = SellItem.SellItemId ORDER BY (sp.IsCanonical = 1) DESC, si.row_id LIMIT 1) WHERE SellItemId IS NOT NULL AND SellItemId <> ''");
        statement.executeUpdate(
            "CREATE INDEX IF NOT EXISTS idx_SellItem_Shop_row_id ON SellItem (Shop_row_id)");
        statement.executeUpdate(
            "CREATE INDEX IF NOT EXISTS idx_SellItem_SellItemRef_row_id ON SellItem (SellItemRef_row_id)");
      }

      connection.commit();
      long currentScalar =
          scalar(connection, "SELECT COUNT(*) FROM SellItem WHERE RowKind = 'GOODS'");
      long localScalar =
          scalar(connection, "SELECT COUNT(*) FROM SellItem WHERE RowKind = 'LIMIT'");
      long scalar2 =
          scalar(
              connection,
              "SELECT COUNT(*) FROM SellItem WHERE RowKind = 'LIMIT' AND SellItemRef_row_id IS NOT NULL");
      log.info(
          "  SellItem: \u5546\u54c1={} \u9650\u8d2d={}\uff08\u540c\u5e97\u89e3\u6790 {}\uff09",
          new Object[] {currentScalar, localScalar, scalar2});
      identifier = scalar2;
    }

    return identifier;
  }

  public static record Report(
      int parentTables,
      int parentIndexes,
      int pointerColumns,
      long pointerRows,
      int idIndexes,
      int views) {
    @Override
    public String toString() {
      return this.parentTables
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
    }
  }
}

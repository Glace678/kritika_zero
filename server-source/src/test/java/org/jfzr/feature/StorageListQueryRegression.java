// 【职责】通过生产结构升级与清单查询验证保存箱的分页、归属与自动索引。
// 【上下游】Windows W03 自有临时 SQLite；不给正式账号发道具。
// 【不变量】分页与总条数来自同一查询快照，遗留库先补列后建索引。
// 【复核】对空页、多角色、已领状态、旧标签和普通排序执行 EXPLAIN QUERY PLAN。
package org.jfzr.feature;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import org.jfzr.data.Database;

public final class StorageListQueryRegression {
  private static void expected(boolean condition, String name) {
    if (!condition) {
      throw new AssertionError(name);
    }
  }

  private static void historicalSchema(Statement sql) throws Exception {
    sql.execute("CREATE TABLE account(id INTEGER PRIMARY KEY)");
    sql.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY)");
    sql.execute("CREATE TABLE character_inventory(id INTEGER PRIMARY KEY)");
    sql.execute("""
        CREATE TABLE character_cash_storage(
          id INTEGER PRIMARY KEY,character_id INTEGER NOT NULL,item_row_id INTEGER NOT NULL,item_id TEXT,
          product_id TEXT,status TEXT NOT NULL,purchased_at TEXT,claimed_at TEXT)
        """);
  }

  private static void seed(Statement sql) throws Exception {
    sql.execute("""
        INSERT INTO character_cash_storage(id,character_id,item_row_id,status,tab,slot_index)
        VALUES(11,7,1,'STORED','PURCHASE',2),(12,7,1,'STORED','ACCOUNT',3),(13,7,1,'STORED','purchase',1),
          (14,7,1,'STORED',' ',4),(15,7,1,'STORED','EVENT',0),(16,7,1,'STORED','event',0),
          (17,7,1,'CLAIMED','ACCOUNT',1),(18,8,1,'STORED','ACCOUNT',1),(19,7,1,'STORED','unknown',0)
        """);
  }

  private static void plan(Connection connection) throws Exception {
    try (var query = connection.prepareStatement("EXPLAIN QUERY PLAN " + InventoryStorageStore.STORED_IN_ORDER)) {
      query.setInt(1, 7);
      StringBuilder explain = new StringBuilder();
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          explain.append(rows.getString("detail")).append('\n');
        }
      }
      String actual = explain.toString();
      System.out.print(actual);
      expected(actual.contains("idx_cash_storage_order") && !actual.contains("TEMP B-TREE"), "storage page plan");
    }
  }

  private static List<Long> ids(InventoryStorageStore.StoragePage page) {
    return page.entries().stream().map(FeatureDb.StorageRow::id).toList();
  }

  private static void pages(FeatureDb inventory) {
    var account = StorageTab.forList(1);
    var first = InventoryStorageStore.page(inventory, 7, account, 0, 2);
    var next = InventoryStorageStore.page(inventory, 7, account, 2, 2);
    var last = InventoryStorageStore.page(inventory, 7, account, 4_000_000_000L, 2);
    expected(first.total() == 4 && ids(first).equals(List.of(14L, 12L)), "first mixed account page");
    expected(next.total() == 4 && ids(next).equals(List.of(11L, 13L)), "second mixed account page");
    expected(last.total() == 4 && last.entries().isEmpty(), "late page still reports the real total");
    expected(ids(InventoryStorageStore.page(inventory, 7, StorageTab.EVENT, 0, 50)).equals(List.of(15L, 16L)),
        "historical event spelling");
    expected(ids(InventoryStorageStore.page(inventory, 8, account, 0, 50)).equals(List.of(18L)), "other role");
  }

  public static void main(String[] args) throws Exception {
    try (var db = new Database(Path.of(args[0]).toString()); var connection = db.open()) {
      try (var sql = connection.createStatement()) {
        historicalSchema(sql);
      }
      FeatureStorageLayout.createTables(connection);
      FeatureStorageLayout.addColumns(connection);
      FeatureStorageLayout.addColumns(connection);
      try (var sql = connection.createStatement()) {
        seed(sql);
      }
      plan(connection);
      var inventory = new FeatureDb(db);
      pages(inventory);
      try (var sql = connection.createStatement()) {
        sql.execute("INSERT INTO character_cash_storage(character_id,item_row_id,status,tab,slot_index)"
            + " VALUES(70,1,'STORED','PURCHASE',0),(70,1,'STORED','PURCHASE',2),(70,1,'STORED','PURCHASE',0)");
      }
      expected(inventory.nextSlotIndex(connection, 70, "PURCHASE") == 1, "duplicate slot masked first gap");
    }
    System.out.println("PASS storage schema upgrade, indexed stable list, category and late page");
  }
}

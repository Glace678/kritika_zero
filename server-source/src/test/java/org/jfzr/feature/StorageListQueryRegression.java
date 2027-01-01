// 【职责】验证保存箱的分页与索引，以及商城积分流水的全局排序、归属和翻页。
// 【上下游】Windows W03 自有临时 SQLite；不给正式账号发道具。
// 【不变量】分页与总条数来自同一查询快照，遗留库先补列后建索引。
// 【复核】对空页、多角色、已领状态、旧标签和普通排序执行 EXPLAIN QUERY PLAN。
package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;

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

  private static FeatureDb.StorageRow order(List<FeatureDb.StorageRow> rows, long id) {
    return rows.stream().filter(row -> row.id() == id).findFirst().orElseThrow();
  }

  private static void writeAndReadLogicalSlots(FeatureDb inventory) {
    long first = inventory.addStorage(79, 1, "Ore", "store", "purchase", 1);
    long second = inventory.addStorage(79, 1, "Ore", "store", "ACCOUNT", 1);
    long third = inventory.addStorage(79, 1, "Ore", "store", " ", 1);
    long event = inventory.addStorage(79, 1, "Ore", "store", "eVeNt", 1);
    var rows = inventory.storage(79, true);
    var firstSlot = order(rows, first);
    var account = order(rows, second);
    var blank = order(rows, third);
    var other = order(rows, event);
    expected(firstSlot.slotIndex() == 0 && account.slotIndex() == 1 && blank.slotIndex() == 2,
        "historical account spellings received overlapping live storage slots");
    expected(other.slotIndex() == 0 && other.tab().equals("eVeNt"), "different page or durable label changed");
    expected(inventory.markClaimed(second, 79), "could not free the middle slot");
    long fill = inventory.addStorage(79, 1, "Ore", "store", "aCcOuNt", 1);
    var replacement = order(inventory.storage(79, true), fill);
    expected(replacement.slotIndex() == 1 && replacement.tab().equals("aCcOuNt"),
        "first free alias slot not reused");
    long privateId = inventory.addStorage(79, 1, "Ore", "store", "PRIVATE", 1);
    var privateOrder = order(inventory.storage(79, true), privateId);
    expected(privateOrder.slotIndex() == 0 && privateOrder.tab().equals("PRIVATE"), "extension label changed");
  }

  private static void semanticClaimResults() {
    for (var entry : java.util.Map.of("OK", 0, "INVENTORY_FULL", 1, "NO_ITEM", 2,
        "ALREADY_RECEIVE", 4, "TRANSFER_FAILED", 2).entrySet()) {
      var result = new FeatureService.Result(entry.getKey().equals("OK"), entry.getKey(), "different text", 0);
      expected(FeatureStorageRequests.claimWireCode(result) == entry.getValue(),
          "claim depended on translated text");
    }
  }

  private static void freeSlotPlan(Connection connection) throws Exception {
    String explain = "EXPLAIN QUERY PLAN " + InventoryStorageStore.OCCUPIED_SLOTS;
    try (var query = connection.prepareStatement(explain)) {
      query.setInt(1, 79);
      try (var rows = query.executeQuery()) {
        expected(rows.next(), "missing first free slot plan");
        String plan = rows.getString("detail");
        System.out.println(plan);
        expected(plan.contains("idx_cash_storage_slots") && !plan.contains("TEMP B-TREE") && !rows.next(),
            "first free slot did not use its ordered covering index");
      }
    }
  }

  private static void pointHistoryPages(Path directory) throws Exception {
    Path fixture = Files.createTempFile(directory, "point-history-", ".db");
    try (var db = new Database(fixture.toString()); var connection = db.open()) {
      var dao = new P12WaveStateDao(db);
      P12EntitlementTransactions.ensurePointLedgerSchema(dao);
      try (var sql = connection.createStatement()) {
        sql.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER, delete_at INTEGER)");
        sql.execute("INSERT INTO game_character VALUES (7,70,NULL),(8,80,NULL)");
        sql.execute("""
            WITH RECURSIVE seq(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM seq WHERE n < 240)
            INSERT INTO p12_cashshop_point_ledger(ledger_id,purchase_log_id,account_id,character_id,
                spent_points,rebate_points,status,created_at,claimed_at)
            SELECT n,n,70,7,80,4,CASE WHEN n=1 THEN 'CLAIMED' ELSE 'PENDING' END,
                n,CASE WHEN n=1 THEN 1000 ELSE 0 END FROM seq
            """);
        sql.execute("""
            INSERT INTO p12_cashshop_point_history(history_id,account_id,character_id,event_type,
                points,balance_after,created_at) VALUES (701,70,7,'CLAIMED',4,1004,1000),
                (702,80,8,'CLAIMED',7,1070,9000)
            """);
      }
      var newest = P12EntitlementTransactions.loadPointListEntries(dao, 7, 0, 2);
      expected(newest.stream().map(P12EntitlementTransactions.PointListRow::entryId).toList()
          .equals(List.of(701L, 1L)), "older purchase claimed recently missing from first page");
      var later = P12EntitlementTransactions.loadPointListEntries(dao, 7, 205, 2);
      expected(later.stream().map(P12EntitlementTransactions.PointListRow::entryId).toList()
          .equals(List.of(37L, 36L)), "later point-history page was truncated");
    } finally {
      Files.deleteIfExists(fixture);
    }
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
      writeAndReadLogicalSlots(inventory);
      semanticClaimResults();
      freeSlotPlan(connection);
      try (var sql = connection.createStatement()) {
        sql.execute("INSERT INTO character_cash_storage(character_id,item_row_id,status,tab,slot_index)"
            + " VALUES(70,1,'STORED','PURCHASE',0),(70,1,'STORED','PURCHASE',2),(70,1,'STORED','PURCHASE',0)");
      }
      expected(inventory.nextSlotIndex(connection, 70, "PURCHASE") == 1, "duplicate slot masked first gap");
    }
    pointHistoryPages(Path.of(args[0]).toAbsolutePath().getParent());
    System.out.println("PASS storage schema upgrade, indexed stable list, category and late page");
  }
}

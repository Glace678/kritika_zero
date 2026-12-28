// 【职责】验证 FeatureDb.itemTab 与 maxStack 在正常目录、缺失行及 SQL 故障时的契约。
// 【上下游】隔离临时 SQLite 夹具 -> FeatureDb.itemTab / maxStack；不触碰真实存档或网络。
// 【不变量】缺失行与空/非正叠加上限维持既有回退语义；底层 SQLException 必须抛出带 itemRowId 与 cause 的 IllegalStateException。
// 【复核】运行本地编译并执行本回归与 InventoryCreditRegression。
package org.jfzr.feature;

import java.nio.file.Path;
import java.sql.SQLException;
import org.jfzr.data.Database;

public final class InventoryBagStoreSqlErrorRegression {
  private InventoryBagStoreSqlErrorRegression() {}

  public static void main(String[] args) throws Exception {
    try (Database db = new Database(Path.of(args[0]).toString())) {
      seedCatalog(db);
      FeatureDb inventory = new FeatureDb(db);
      verifyNormalAndMissingRows(inventory);
      dropCatalog(db);
      verifySqlFailurePropagation(inventory);
    }
    System.out.println("PASS InventoryBagStore.itemTab and maxStack normal, missing-row, and SQL-failure contracts");
  }

  private static void seedCatalog(Database db) throws SQLException {
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,InventoryTab TEXT,MaxStackCount TEXT)");
      sql.execute("""
          INSERT INTO ItemInfo(row_id,InventoryTab,MaxStackCount) VALUES
            (1,'BAG','25'),
            (2,'EQUIP',NULL),
            (3,'CONSUME','   '),
            (4,'MATERIAL','not-a-number'),
            (5,'QUEST','0'),
            (6,'ETC','-5'),
            (7,NULL,'10')
          """);
    }
  }

  private static void verifyNormalAndMissingRows(FeatureDb inventory) {
    require("BAG".equals(inventory.itemTab(1)), "expected BAG tab for row 1");
    require(inventory.itemTab(7) == null, "expected null tab for NULL InventoryTab");
    require(inventory.itemTab(9999) == null, "expected null tab for missing row_id");

    require(inventory.maxStack(1) == 25, "expected maxStack 25 for row 1");
    require(inventory.maxStack(2) == 1, "expected maxStack 1 for NULL MaxStackCount");
    require(inventory.maxStack(3) == 1, "expected maxStack 1 for blank MaxStackCount");
    require(inventory.maxStack(4) == 1, "expected maxStack 1 for non-numeric MaxStackCount");
    require(inventory.maxStack(5) == 1, "expected maxStack 1 for zero MaxStackCount");
    require(inventory.maxStack(6) == 1, "expected maxStack 1 for negative MaxStackCount");
    require(inventory.maxStack(7) == 10, "expected maxStack 10 for row 7");
    require(inventory.maxStack(9999) == 1, "expected maxStack 1 for missing row_id");
  }

  private static void dropCatalog(Database db) throws SQLException {
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("DROP TABLE ItemInfo");
    }
  }

  private static void verifySqlFailurePropagation(FeatureDb inventory) {
    expectSqlIllegalState(42L, "itemTab", () -> inventory.itemTab(42L));
    expectSqlIllegalState(84L, "maxStack", () -> inventory.maxStack(84L));
  }

  private static void expectSqlIllegalState(long itemRowId, String label, Runnable call) {
    try {
      call.run();
      throw new AssertionError(label + " swallowed SQLException for row " + itemRowId);
    } catch (IllegalStateException failure) {
      require(failure.getMessage() != null && failure.getMessage().contains(String.valueOf(itemRowId)),
          label + " exception message missing itemRowId " + itemRowId + ": " + failure.getMessage());
      require(failure.getCause() instanceof SQLException,
          label + " exception cause is not SQLException: " + failure.getCause());
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}

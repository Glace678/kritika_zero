// 【模块职责】确认 SQLite 背包槽只占真实有效整数格，异常字段不能冒充别的格。
// 【上游入口】现有 InventoryCreditRegression 与全新内存数据库，不接触玩家。
// 【不变量】同角色同袋正常格、穿戴和其它角色过滤不变。
// 【复核】显式断言真实 SQLite 大整数和非整数值不会被 JDBC 截断为合法格。
package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.List;
import org.jfzr.data.Database;

public final class InventorySlotTypeCases {
  private InventorySlotTypeCases() {}

  public static void main(String[] args) throws Exception {
    if (args.length == 2 && args[0].equals("snapshot")) {
      checkSnapshot(Path.of(args[1]));
      return;
    }
    verify(args[0]);
  }

  static void check() throws Exception {
    for (String mode : List.of("ordinary", "wide", "fraction", "text")) {
      verify(mode);
    }
  }

  private static void checkSnapshot(Path file) throws Exception {
    if (Files.exists(file)) {
      throw new IllegalArgumentException("Provide a new isolated inventory SQLite file");
    }
    try (var db = new Database(file.toString())) {
      seedSnapshot(db);
      verifySnapshot(db);
    }
  }

  private static void seedSnapshot(Database db) throws Exception {
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("PRAGMA journal_mode=WAL");
      sql.execute("""
          CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id INT,
            slot_index INT,tab INT,item_row_id INT,item_id TEXT,stack_count INT,equipped INT,option_choice TEXT)
          """);
      sql.execute("INSERT INTO character_inventory VALUES(1,7,0,1,42,'Ore',3,0,'old'),"
          + "(2,8,1,1,43,'Other',6,0,NULL)");
    }
  }

  private static void verifySnapshot(Database db) throws Exception {
    var inventory = new FeatureDb(db);
    var original = new FeatureDb.InvRow(1, 0, 1, 42, "Ore", 3, false, "old");
    var updated = new FeatureDb.InvRow(1, 4, 1, 42, "Ore", 9, false, "new");
    try (var read = db.open()) {
      read.setAutoCommit(false);
      establishSnapshot(read);
      try (var writer = db.open(); var sql = writer.createStatement()) {
        sql.execute("UPDATE character_inventory SET slot_index=4,stack_count=9,option_choice='new' WHERE id=1");
      }
      var observed = readRestoreRows(inventory, read);
      System.out.println("OWNED_RESTORE_SNAPSHOT " + observed);
      if (!observed.equals(List.of(original))) {
        throw new AssertionError("Bag list and instance details cannot belong to different snapshots");
      }
      read.commit();
      if (!inventory.inventory(7).equals(List.of(updated))) {
        throw new AssertionError("A subsequent inventory read must see the committed update");
      }
    }
  }

  private static void establishSnapshot(Connection read) throws Exception {
    try (var sql = read.createStatement();
        var row = sql.executeQuery("SELECT stack_count FROM character_inventory WHERE id=1")) {
      if (!row.next() || row.getInt(1) != 3) {
        throw new AssertionError("Fixture did not establish its initial read snapshot");
      }
    }
  }

  @SuppressWarnings("unchecked")
  private static List<FeatureDb.InvRow> readRestoreRows(
      FeatureDb inventory, Connection snapshot) throws Exception {
    // The same compiled regression can demonstrate the previous sender's separate-connection path.
    try {
      var method = FeatureDb.class.getDeclaredMethod("inventory", Connection.class, long.class);
      return (List<FeatureDb.InvRow>) method.invoke(inventory, snapshot, 7L);
    } catch (NoSuchMethodException historical) {
      return inventory.inventory(7);
    }
  }

  private static void verify(String mode) throws Exception {
    try (var db = DriverManager.getConnection("jdbc:sqlite::memory:");
        var sql = db.createStatement()) {
      sql.execute("CREATE TABLE inventory_tab_map(code TEXT,tab_value INTEGER,scope TEXT)");
      sql.execute("INSERT INTO inventory_tab_map VALUES('BAG',1,'ACCOUNT')");
      sql.execute("CREATE TABLE character_inventory(character_id INTEGER,tab INTEGER,equipped INTEGER,slot_index INTEGER)");
      sql.execute("INSERT INTO character_inventory VALUES(8,1,0,0),(7,2,0,0),(7,1,1,0),(7,1,0,-1)");
      String value = switch (mode) {
        case "ordinary" -> "0";
        case "wide" -> "4294967296";
        case "fraction" -> "0.5";
        case "text" -> "'not-a-slot'";
        default -> throw new IllegalArgumentException(mode);
      };
      sql.execute("INSERT INTO character_inventory VALUES(7,1,0," + value + ")");
      int actual = InventoryBagStore.freeSlot(db, 7, 1);
      int expected = mode.equals("ordinary") ? 1 : 0;
      System.out.printf("OWNED_SLOT_TYPE %s actual=%d expected=%d%n", mode, actual, expected);
      if (actual != expected) {
        throw new AssertionError("An invalid slot must not occupy a different real cell");
      }
    }
  }
}

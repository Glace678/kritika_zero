// 【模块职责】确认 SQLite 背包槽只占真实有效整数格，异常字段不能冒充别的格。
// 【上游入口】现有 InventoryCreditRegression 与全新内存数据库，不接触玩家。
// 【不变量】同角色同袋正常格、穿戴和其它角色过滤不变。
// 【复核】显式断言真实 SQLite 大整数和非整数值不会被 JDBC 截断为合法格。
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.DriverManager;
import java.util.List;

public final class InventorySlotTypeCases {
  private InventorySlotTypeCases() {}

  public static void main(String[] args) throws Exception {
    verify(args[0]);
  }

  static void check() throws Exception {
    for (String mode : List.of("ordinary", "wide", "fraction", "text")) {
      verify(mode);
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

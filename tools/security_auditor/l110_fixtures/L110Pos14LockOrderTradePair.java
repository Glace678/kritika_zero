package org.jfzr.l110.fixtures;

import java.sql.Connection;
import java.sql.PreparedStatement;
import org.jfzr.data.Database;
import org.jfzr.feature.WriteTxn;

/** 正样本 14：跨 1 跳辅助方法的金币与背包表写序倒置（game_character <-> character_inventory）。 */
public final class L110Pos14LockOrderTradePair {
  public void purchaseFlow(Database db, long charId, long price, String itemId) throws Exception {
    try (Connection conn = db.open();
        WriteTxn tx = new WriteTxn(conn)) {
      deductGoldHelper(conn, charId, price);
      addItemHelper(conn, charId, itemId);
      tx.commit();
    }
  }

  public void refundFlow(Database db, long charId, long price, String itemId) throws Exception {
    try (Connection conn = db.open();
        WriteTxn tx = new WriteTxn(conn)) {
      addItemHelper(conn, charId, itemId);
      deductGoldHelper(conn, charId, -price);
      tx.commit();
    }
  }

  private static void deductGoldHelper(Connection conn, long charId, long delta) throws Exception {
    try (PreparedStatement ps = conn.prepareStatement("UPDATE game_character SET gold = gold - ? WHERE id=?")) {
      ps.setLong(1, delta);
      ps.setLong(2, charId);
      ps.executeUpdate();
    }
  }

  private static void addItemHelper(Connection conn, long charId, String itemId) throws Exception {
    try (PreparedStatement ps = conn.prepareStatement(
        "INSERT INTO character_inventory(character_id, item_id, stack_count) VALUES(?,?,1)")) {
      ps.setLong(1, charId);
      ps.setString(2, itemId);
      ps.executeUpdate();
    }
  }
}

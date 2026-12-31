package org.jfzr.l110.fixtures;

import java.sql.PreparedStatement;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels;

/** 负样本 18：两个方法均按一致的表顺序（game_character -> character_inventory）写入（无写序倒置，安全）。 */
public final class L110Neg18ConsistentLockOrder {
  public void pathA(Database db, long charId, String itemId) throws Exception {
    TradeModels.runImmediate(db, conn -> {
      try (PreparedStatement p1 = conn.prepareStatement("UPDATE game_character SET gold = gold - 10 WHERE id=?")) {
        p1.setLong(1, charId);
        p1.executeUpdate();
      }
      try (PreparedStatement p2 = conn.prepareStatement(
          "INSERT INTO character_inventory(character_id, item_id, stack_count) VALUES(?,?,1)")) {
        p2.setLong(1, charId);
        p2.setString(2, itemId);
        p2.executeUpdate();
      }
      return null;
    });
  }

  public void pathB(Database db, long charId, String itemId) throws Exception {
    TradeModels.runImmediate(db, conn -> {
      try (PreparedStatement p1 = conn.prepareStatement("UPDATE game_character SET gold = gold - 20 WHERE id=?")) {
        p1.setLong(1, charId);
        p1.executeUpdate();
      }
      try (PreparedStatement p2 = conn.prepareStatement(
          "INSERT INTO character_inventory(character_id, item_id, stack_count) VALUES(?,?,2)")) {
        p2.setLong(1, charId);
        p2.setString(2, itemId);
        p2.executeUpdate();
      }
      return null;
    });
  }
}

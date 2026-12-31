package org.jfzr.l110.fixtures;

import java.sql.Connection;
import java.sql.PreparedStatement;
import org.jfzr.data.Database;
import org.jfzr.feature.SqliteTx;

/** 负样本 06：使用 SqliteTx.withTransaction 包裹多步金币与背包写入（安全）。 */
public final class L110Neg06SqliteTxWithTransaction {
  public boolean buyItemAtomic(Database db, long charId, long price, String itemId) throws Exception {
    try (Connection conn = db.open()) {
      return SqliteTx.withTransaction(conn, c -> {
        try (PreparedStatement p1 = c.prepareStatement(
            "UPDATE game_character SET gold = gold - ? WHERE id=? AND gold >= ?")) {
          p1.setLong(1, price);
          p1.setLong(2, charId);
          p1.setLong(3, price);
          if (p1.executeUpdate() != 1) {
            return false;
          }
        }
        try (PreparedStatement p2 = c.prepareStatement(
            "INSERT INTO character_inventory(character_id, item_id, stack_count) VALUES(?,?,1)")) {
          p2.setLong(1, charId);
          p2.setString(2, itemId);
          p2.executeUpdate();
        }
        return true;
      });
    }
  }
}

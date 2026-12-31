package org.jfzr.l110.fixtures;

import java.sql.Connection;
import java.sql.PreparedStatement;
import org.jfzr.data.Database;
import org.jfzr.feature.SqliteTx;

/** 正样本 04：跨两个独立 SqliteTx.withTransaction 拆单写金币与背包。 */
public final class L110Pos04SplitTxGoldAndItem {
  public void buyItemSplitTx(Database db, long charId, long price, String itemId) throws Exception {
    try (Connection c1 = db.open()) {
      SqliteTx.withTransaction(c1, conn -> {
        try (PreparedStatement ps = conn.prepareStatement(
            "UPDATE game_character SET gold = gold - ? WHERE id=? AND gold >= ?")) {
          ps.setLong(1, price);
          ps.setLong(2, charId);
          ps.setLong(3, price);
          return ps.executeUpdate();
        }
      });
    }
    try (Connection c2 = db.open()) {
      SqliteTx.withTransaction(c2, conn -> {
        try (PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO character_inventory(character_id, item_id, stack_count) VALUES(?,?,1)")) {
          ps.setLong(1, charId);
          ps.setString(2, itemId);
          return ps.executeUpdate();
        }
      });
    }
  }
}

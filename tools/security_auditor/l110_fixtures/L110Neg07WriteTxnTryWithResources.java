package org.jfzr.l110.fixtures;

import java.sql.Connection;
import java.sql.PreparedStatement;
import org.jfzr.data.Database;
import org.jfzr.feature.WriteTxn;

/** 负样本 07：使用 try-with-resources WriteTxn 包裹多语句写入（安全）。 */
public final class L110Neg07WriteTxnTryWithResources {
  public void replaceSlotAtomic(Database db, long charId, int slot, String itemId) throws Exception {
    try (Connection conn = db.open();
        WriteTxn tx = new WriteTxn(conn)) {
      try (PreparedStatement del = conn.prepareStatement(
          "DELETE FROM character_inventory WHERE character_id=? AND slot_index=?")) {
        del.setLong(1, charId);
        del.setInt(2, slot);
        del.executeUpdate();
      }
      try (PreparedStatement ins = conn.prepareStatement(
          "INSERT INTO character_inventory(character_id, slot_index, item_id) VALUES(?,?,?)")) {
        ins.setLong(1, charId);
        ins.setInt(2, slot);
        ins.setString(3, itemId);
        ins.executeUpdate();
      }
      tx.commit();
    }
  }
}

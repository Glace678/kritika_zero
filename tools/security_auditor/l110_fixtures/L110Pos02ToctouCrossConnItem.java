package org.jfzr.l110.fixtures;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import org.jfzr.data.Database;

/** 正样本 02：跨两次独立 db.open() 连接先查后改背包物品（跨连接 TOCTOU）。 */
public final class L110Pos02ToctouCrossConnItem {
  public void consumeStackCrossConn(Database db, long charId, int slotIndex, int amount) throws Exception {
    int current = 0;
    try (Connection readConn = db.open();
        PreparedStatement ps = readConn.prepareStatement(
            "SELECT stack_count FROM character_inventory WHERE character_id=? AND slot_index=?")) {
      ps.setLong(1, charId);
      ps.setInt(2, slotIndex);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          current = rs.getInt(1);
        }
      }
    }
    if (current >= amount) {
      try (Connection writeConn = db.open();
          PreparedStatement upd = writeConn.prepareStatement(
              "UPDATE character_inventory SET stack_count=? WHERE character_id=? AND slot_index=?")) {
        upd.setInt(1, current - amount);
        upd.setLong(2, charId);
        upd.setInt(3, slotIndex);
        upd.executeUpdate();
      }
    }
  }
}

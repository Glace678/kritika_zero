package org.jfzr.l110.fixtures;

import java.sql.Connection;
import java.sql.PreparedStatement;
import org.jfzr.data.Database;

/** 负样本 03：单语句条件删除指定背包槽位（安全）。 */
public final class L110Neg03SingleStmtDelete {
  public int clearSlotSafe(Database db, long charId, int slotIndex) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "DELETE FROM character_inventory WHERE character_id=? AND slot_index=?")) {
      ps.setLong(1, charId);
      ps.setInt(2, slotIndex);
      return ps.executeUpdate();
    }
  }
}

package org.jfzr.l110.fixtures;

import java.sql.Connection;
import java.sql.PreparedStatement;
import org.jfzr.data.Database;

/** 负样本 02：单语句条件守卫扣金币（原子单语句，安全）。 */
public final class L110Neg02SingleStmtGuardedGold {
  public boolean deductGoldSafe(Database db, long charId, long cost) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "UPDATE game_character SET gold = gold - ? WHERE id=? AND gold >= ?")) {
      ps.setLong(1, cost);
      ps.setLong(2, charId);
      ps.setLong(3, cost);
      return ps.executeUpdate() == 1;
    }
  }
}

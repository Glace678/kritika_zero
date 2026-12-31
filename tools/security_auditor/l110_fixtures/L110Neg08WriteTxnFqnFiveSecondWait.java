package org.jfzr.l110.fixtures;

import java.sql.Connection;
import java.sql.PreparedStatement;
import org.jfzr.data.Database;

/** 负样本 08：使用全限定名 org.jfzr.feature.WriteTxn.withFiveSecondWait（安全）。 */
public final class L110Neg08WriteTxnFqnFiveSecondWait {
  public void grantRewardAtomic(Database db, long charId, long gold) throws Exception {
    try (Connection conn = db.open();
        var tx = org.jfzr.feature.WriteTxn.withFiveSecondWait(conn)) {
      try (PreparedStatement ps = conn.prepareStatement(
          "UPDATE game_character SET gold = gold + ? WHERE id=?")) {
        ps.setLong(1, gold);
        ps.setLong(2, charId);
        ps.executeUpdate();
      }
      tx.commit();
    }
  }
}

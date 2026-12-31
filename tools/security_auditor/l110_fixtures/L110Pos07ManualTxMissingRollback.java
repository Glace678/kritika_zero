package org.jfzr.l110.fixtures;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import org.jfzr.data.Database;

/** 正样本 07：手工 setAutoCommit(false) 事务缺失 rollback() 异常回滚。 */
public final class L110Pos07ManualTxMissingRollback {
  public void updateWalletNoRollback(Database db, long charId, long delta) {
    try (Connection conn = db.open()) {
      conn.setAutoCommit(false);
      try (PreparedStatement ps = conn.prepareStatement("UPDATE game_character SET gold = gold + ? WHERE id=?")) {
        ps.setLong(1, delta);
        ps.setLong(2, charId);
        ps.executeUpdate();
      }
      conn.commit();
    } catch (SQLException failure) {
      throw new IllegalStateException("Wallet update failed", failure);
    }
  }
}

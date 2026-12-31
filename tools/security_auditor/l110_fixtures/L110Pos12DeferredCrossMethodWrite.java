package org.jfzr.l110.fixtures;

import java.sql.Connection;
import java.sql.PreparedStatement;
import org.jfzr.data.Database;
import org.jfzr.data.dao.TransactionRollback;

/** 正样本 12：setAutoCommit(false) 后经 1 跳辅助方法执行写入（跨方法 DEFERRED 写升级）。 */
public final class L110Pos12DeferredCrossMethodWrite {
  public void syncEscrowDeferred(Database db, long escrowId, String state) throws Exception {
    try (Connection conn = db.open()) {
      conn.setAutoCommit(false);
      try {
        updateEscrowRow(conn, escrowId, state);
        conn.commit();
      } catch (Exception failure) {
        TransactionRollback.connection(conn, failure);
        throw failure;
      }
    }
  }

  private static void updateEscrowRow(Connection conn, long escrowId, String state) throws Exception {
    try (PreparedStatement ps = conn.prepareStatement("UPDATE trade_escrow SET state=? WHERE escrow_id=?")) {
      ps.setString(1, state);
      ps.setLong(2, escrowId);
      ps.executeUpdate();
    }
  }
}

package org.jfzr.l110.fixtures;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import org.jfzr.data.Database;

/** 正样本 08：手工 setAutoCommit(false) 事务中在 commit 前提前 return 未回滚。 */
public final class L110Pos08ManualTxEarlyReturn {
  public long readSnapshotEarlyReturn(Database db, long charId) throws Exception {
    try (Connection conn = db.open()) {
      conn.setAutoCommit(false);
      try (PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
        ps.setLong(1, charId);
        try (ResultSet rs = ps.executeQuery()) {
          if (!rs.next()) {
            return -1L;
          }
          long amount = rs.getLong(1);
          conn.commit();
          return amount;
        }
      } catch (Exception failure) {
        conn.rollback();
        throw failure;
      }
    }
  }
}

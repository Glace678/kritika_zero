package org.jfzr.l110.fixtures;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import org.jfzr.data.Database;
import org.jfzr.data.dao.TransactionRollback;

/** 负样本 17：只读 WAL 快照使用 setAutoCommit(false) + rollback 兜底且无写入（安全）。 */
public final class L110Neg17ReadOnlyDeferredSnapshot {
  public long readOnlySnapshotSafe(Database db, long charId) throws Exception {
    try (Connection conn = db.open()) {
      conn.setAutoCommit(false);
      try {
        long gold = 0L;
        try (PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
          ps.setLong(1, charId);
          try (ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
              gold = rs.getLong(1);
            }
          }
        }
        conn.commit();
        return gold;
      } catch (Exception failure) {
        TransactionRollback.connection(conn, failure);
        throw failure;
      }
    }
  }
}

package org.jfzr.l110.fixtures;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import org.jfzr.data.Database;
import org.jfzr.data.dao.TransactionRollback;

/** 正样本 10：使用 setAutoCommit(false)（DEFERRED）先读后写引发 WAL 写升级冲突。 */
public final class L110Pos10DeferredSetAutoCommitWrite {
  public void upgradeWriteInDeferredTx(Database db, long charId, long delta) throws Exception {
    try (Connection conn = db.open()) {
      conn.setAutoCommit(false);
      try {
        long balance = 0L;
        try (PreparedStatement sel = conn.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
          sel.setLong(1, charId);
          try (ResultSet rs = sel.executeQuery()) {
            if (rs.next()) {
              balance = rs.getLong(1);
            }
          }
        }
        try (PreparedStatement upd = conn.prepareStatement("UPDATE game_character SET gold=? WHERE id=?")) {
          upd.setLong(1, balance + delta);
          upd.setLong(2, charId);
          upd.executeUpdate();
        }
        conn.commit();
      } catch (Exception failure) {
        TransactionRollback.connection(conn, failure);
        throw failure;
      }
    }
  }
}

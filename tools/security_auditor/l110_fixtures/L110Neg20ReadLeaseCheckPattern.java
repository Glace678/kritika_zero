package org.jfzr.l110.fixtures;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import org.jfzr.data.Database;
import org.jfzr.feature.WriteTxn;

/** 负样本 20：使用 WriteTxn 写初始化并配合只读连接租约查询（安全）。 */
public final class L110Neg20ReadLeaseCheckPattern {
  public int initAndQueryLease(Database db, int key) throws Exception {
    try (Connection conn = db.open();
        WriteTxn tx = new WriteTxn(conn);
        PreparedStatement ins = conn.prepareStatement("INSERT OR IGNORE INTO lease_probe(k) VALUES(?)")) {
      ins.setInt(1, key);
      ins.executeUpdate();
      tx.commit();
    }
    try (Connection readConn = db.open();
        PreparedStatement sel = readConn.prepareStatement("SELECT k FROM lease_probe WHERE k=?")) {
      sel.setInt(1, key);
      try (ResultSet rs = sel.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }
}

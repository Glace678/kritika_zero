package org.jfzr.fixtures;

import java.sql.Connection;
import java.sql.SQLException;
import org.jfzr.feature.WriteTxn;

/** P5 正样本 1：同一类内两个事务方法直接以相反顺序写入双表。 */
public final class P5DirectReversePairFixture {
  public void debitThenGrant(Connection conn, long uid) throws SQLException {
    try (WriteTxn tx = new WriteTxn(conn)) {
      conn.prepareStatement("UPDATE p5_wallet SET gold = gold - 10 WHERE id = ?").executeUpdate();
      conn.prepareStatement("INSERT INTO p5_ledger(uid, amount) VALUES(?, 10)").executeUpdate();
      tx.commit();
    }
  }

  public void grantThenDebit(Connection conn, long uid) throws SQLException {
    try (WriteTxn tx = new WriteTxn(conn)) {
      conn.prepareStatement("INSERT INTO p5_ledger(uid, amount) VALUES(?, -10)").executeUpdate();
      conn.prepareStatement("UPDATE p5_wallet SET gold = gold + 10 WHERE id = ?").executeUpdate();
      tx.commit();
    }
  }
}

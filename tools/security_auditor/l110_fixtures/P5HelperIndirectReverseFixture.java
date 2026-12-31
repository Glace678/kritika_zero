package org.jfzr.fixtures;

import java.sql.Connection;
import java.sql.SQLException;
import org.jfzr.feature.WriteTxn;

/** P5 正样本 2：经 1-2 跳同类辅助方法间接形成反向双表写入。 */
public final class P5HelperIndirectReverseFixture {
  public void buyOrder(Connection conn, long uid) throws SQLException {
    try (WriteTxn tx = new WriteTxn(conn)) {
      conn.prepareStatement("UPDATE p5_account SET cash_point = cash_point - 50 WHERE id = ?")
          .executeUpdate();
      deliverStorageStep(conn, uid);
      tx.commit();
    }
  }

  public void refundOrder(Connection conn, long uid) throws SQLException {
    try (WriteTxn tx = new WriteTxn(conn)) {
      deliverStorageStep(conn, uid);
      refundAccountStep(conn, uid);
      tx.commit();
    }
  }

  private void deliverStorageStep(Connection conn, long uid) throws SQLException {
    writeStorageRow(conn, uid);
  }

  private void writeStorageRow(Connection conn, long uid) throws SQLException {
    conn.prepareStatement(
            "INSERT INTO" + " p5_cash_storage(character_id, product_id) VALUES(?, 'SKU_1')")
        .executeUpdate();
  }

  private void refundAccountStep(Connection conn, long uid) throws SQLException {
    conn.prepareStatement("UPDATE p5_account SET cash_point = cash_point + 50 WHERE id = ?")
        .executeUpdate();
  }
}

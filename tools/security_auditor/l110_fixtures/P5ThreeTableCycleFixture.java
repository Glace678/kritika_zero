package org.jfzr.fixtures;

import java.sql.Connection;
import java.sql.SQLException;
import org.jfzr.feature.WriteTxn;

/** P5 正样本 3：三表有向环 A -> B -> C -> A（无任何 2-节点直接倒置）。 */
public final class P5ThreeTableCycleFixture {
  public void stepAB(Connection conn) throws SQLException {
    try (WriteTxn tx = new WriteTxn(conn)) {
      conn.prepareStatement("UPDATE p5_alpha SET v = v + 1 WHERE id = 1").executeUpdate();
      conn.prepareStatement("UPDATE p5_beta SET v = v + 1 WHERE id = 1").executeUpdate();
      tx.commit();
    }
  }

  public void stepBC(Connection conn) throws SQLException {
    try (WriteTxn tx = new WriteTxn(conn)) {
      conn.prepareStatement("UPDATE p5_beta SET v = v + 1 WHERE id = 1").executeUpdate();
      conn.prepareStatement("UPDATE p5_gamma SET v = v + 1 WHERE id = 1").executeUpdate();
      tx.commit();
    }
  }

  public void stepCA(Connection conn) throws SQLException {
    try (WriteTxn tx = new WriteTxn(conn)) {
      conn.prepareStatement("UPDATE p5_gamma SET v = v + 1 WHERE id = 1").executeUpdate();
      conn.prepareStatement("UPDATE p5_alpha SET v = v + 1 WHERE id = 1").executeUpdate();
      tx.commit();
    }
  }
}

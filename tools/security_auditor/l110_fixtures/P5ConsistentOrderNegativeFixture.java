package org.jfzr.fixtures;

import java.sql.Connection;
import java.sql.SQLException;
import org.jfzr.feature.WriteTxn;

/** P5 负样本：所有事务与辅助方法严格遵循相同表写序 A -> B -> C，并含注释与异常干扰词。 */
public final class P5ConsistentOrderNegativeFixture {
  // 注释干扰：UPDATE p5_safe_c SET x=1; UPDATE p5_safe_a SET x=1;
  /* 块注释干扰：DELETE FROM p5_safe_b WHERE id=1; INSERT INTO p5_safe_a(id) VALUES(1); */
  public void pathOne(Connection conn) throws SQLException {
    try (WriteTxn tx = new WriteTxn(conn)) {
      conn.prepareStatement("UPDATE p5_safe_a SET v = v + 1 WHERE id = 1").executeUpdate();
      updateBAndC(conn);
      tx.commit();
    } catch (SQLException ex) {
      throw new IllegalStateException("update failed: did not insert into values or delete from cache", ex);
    }
  }

  public void pathTwo(Connection conn) throws SQLException {
    try (WriteTxn tx = new WriteTxn(conn)) {
      conn.prepareStatement("INSERT INTO p5_safe_a(id, v) VALUES(1, 2)").executeUpdate();
      conn.prepareStatement("UPDATE p5_safe_b SET v = 2 WHERE id = 1").executeUpdate();
      conn.prepareStatement("DELETE FROM p5_safe_c WHERE id = 1").executeUpdate();
      tx.commit();
    }
  }

  private void updateBAndC(Connection conn) throws SQLException {
    conn.prepareStatement("UPDATE p5_safe_b SET v = v + 1 WHERE id = 1").executeUpdate();
    conn.prepareStatement("INSERT INTO p5_safe_c(id, v) VALUES(1, 1)").executeUpdate();
  }
}

// 【模块职责】L110 P3 合成正样本：手工事务 catch 块缺失 rollback() 与裸 BEGIN 缺失 ROLLBACK。
// 【上游入口与下游输出】供 test_l110_tx_atomicity_audit.py 静态扫描校验。
// 【线程模型与不变量】合成夹具不参与编译或运行，仅覆盖手工事务缺失回滚模式。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持行号与方法结构稳定，避免破坏断言。
package fixtures.l110;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

public final class P3MissingCatchRollbackFixture {
  interface Db {
    Connection open() throws SQLException;
  }

  public void readWithoutRollback(Db db) {
    try (Connection conn = db.open()) {
      conn.setAutoCommit(false);
      try (Statement st = conn.createStatement()) {
        st.executeQuery("SELECT 1");
      }
      conn.commit();
    } catch (SQLException failure) {
      throw new IllegalStateException("Read failed without rollback", failure);
    }
  }

  public void bareBeginWithoutRollback(Db db) {
    try (Connection conn = db.open();
        Statement tx = conn.createStatement()) {
      tx.execute("BEGIN");
      tx.execute("COMMIT");
    } catch (Exception failure) {
      throw new IllegalStateException("Bare BEGIN failed without ROLLBACK", failure);
    }
  }

  public void writeWithoutRollback(Db db) {
    try (Connection conn = db.open()) {
      conn.setAutoCommit(false);
      try (var ps = conn.prepareStatement("UPDATE ledger SET amount = 1 WHERE id = 1")) {
        ps.executeUpdate();
      }
      conn.commit();
    } catch (SQLException failure) {
      throw new IllegalStateException("Write failed without rollback", failure);
    }
  }
}

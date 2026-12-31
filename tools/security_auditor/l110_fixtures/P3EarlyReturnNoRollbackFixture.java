// 【模块职责】L110 P3 合成正样本：setAutoCommit(false) 至 commit() 之间提前 return 漏 rollback。
// 【上游入口与下游输出】供 test_l110_tx_atomicity_audit.py 静态扫描校验。
// 【线程模型与不变量】合成夹具不参与编译或运行，覆盖多分支提前 return 跳过终结。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持提前 return 分支与 commit() 相对位置。
package fixtures.l110;

import java.sql.Connection;
import java.sql.SQLException;

public final class P3EarlyReturnNoRollbackFixture {
  interface Db {
    Connection open() throws SQLException;
  }

  public String snapshotWithEarlyReturns(Db db, boolean missingTable, boolean emptyRow) {
    try (Connection conn = db.open()) {
      conn.setAutoCommit(false);
      if (missingTable) {
        return "NO_TABLE";
      }
      if (emptyRow) {
        return "EMPTY";
      }
      conn.commit();
      return "OK";
    } catch (SQLException failure) {
      throw new IllegalStateException("Snapshot failed", failure);
    }
  }
}

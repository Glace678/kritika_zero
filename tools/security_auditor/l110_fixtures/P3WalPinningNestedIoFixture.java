// 【模块职责】L110 P3 合成正样本：手工事务内嵌套开启第二连接与网络发包（WAL 钉住风险）。
// 【上游入口与下游输出】供 test_l110_tx_atomicity_audit.py 静态扫描校验 HIGH 级告警。
// 【线程模型与不变量】模拟 BackpackSender.sendAll 的跨连接查询并发包模式。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持 setAutoCommit(false) 到 commit() 区间结构。
package fixtures.l110;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

public final class P3WalPinningNestedIoFixture {
  interface Db {
    Connection open() throws SQLException;
  }

  interface InventoryDb {
    List<String> inventory(long characterId);
  }

  public int sendAllInsideTx(Db db, InventoryDb featureDb, Object session, long characterId) {
    int count = 0;
    try (Connection currentConnection = db.open()) {
      currentConnection.setAutoCommit(false);
      for (String item : featureDb.inventory(characterId)) {
        if (sendPacket(session, item, currentConnection)) {
          count++;
        }
      }
      currentConnection.commit();
      return count;
    } catch (SQLException failure) {
      throw new IllegalStateException("Send all failed", failure);
    }
  }

  private boolean sendPacket(Object session, String item, Connection conn) {
    return session != null && item != null && conn != null;
  }
}

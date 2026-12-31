// 【模块职责】L110 合成正样本：自动提交连接上连续执行 DELETE + INSERT 拆步写。
// 【上游入口与下游输出】供 test_l110_tx_atomicity_audit.py 验证 AUTOCOMMIT_MULTI_DML 与资产表 CRITICAL 升级。
// 【线程模型与不变量】仅作静态审计回归夹具，不参与服务端编译或运行。
// 【安全修改指南】保持无事务双 DML 结构，不得添加 WriteTxn 或 setAutoCommit(false)。
package org.jfzr.audit.fixture;

import java.sql.Connection;
import java.sql.PreparedStatement;

final class PositiveAutocommitDeleteInsert {
  private interface Db {
    Connection open() throws Exception;
  }

  private final Db db;

  PositiveAutocommitDeleteInsert(Db db) {
    this.db = db;
  }

  void replaceInventorySlot(long characterId, int slotIndex, String itemId) throws Exception {
    try (Connection conn = db.open()) {
      try (PreparedStatement del =
          conn.prepareStatement(
              "DELETE FROM character_inventory WHERE character_id=? AND slot_index=?")) {
        del.setLong(1, characterId);
        del.setInt(2, slotIndex);
        del.executeUpdate();
      }
      try (PreparedStatement ins =
          conn.prepareStatement(
              "INSERT INTO character_inventory(character_id, slot_index, item_id) VALUES(?,?,?)")) {
        ins.setLong(1, characterId);
        ins.setInt(2, slotIndex);
        ins.setString(3, itemId);
        ins.executeUpdate();
      }
    }
  }
}

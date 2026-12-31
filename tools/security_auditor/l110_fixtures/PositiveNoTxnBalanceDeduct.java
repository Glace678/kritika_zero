// 【模块职责】L110 合成正样本：同连接无事务先 SELECT 余额判断再执行未守卫 UPDATE 扣款。
// 【上游入口与下游输出】供 test_l110_tx_atomicity_audit.py 验证 AUTOCOMMIT_READ_CHECK_WRITE 与资产表 CRITICAL 升级。
// 【线程模型与不变量】仅作静态审计回归夹具，不参与服务端编译或运行。
// 【安全修改指南】保持无事务读检写反模式，不得给 UPDATE 添加 WHERE cash_point >= ? 守卫。
package org.jfzr.audit.fixture;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;

final class PositiveNoTxnBalanceDeduct {
  private interface Db {
    Connection open() throws Exception;
  }

  private final Db db;

  PositiveNoTxnBalanceDeduct(Db db) {
    this.db = db;
  }

  boolean deductWithoutTxn(long accountId, int price) throws Exception {
    try (Connection conn = db.open()) {
      int balance = 0;
      try (PreparedStatement sel =
          conn.prepareStatement("SELECT cash_point FROM account WHERE id=?")) {
        sel.setLong(1, accountId);
        try (ResultSet rs = sel.executeQuery()) {
          if (rs.next()) {
            balance = rs.getInt(1);
          }
        }
      }
      if (balance < price) {
        return false;
      }
      try (PreparedStatement upd =
          conn.prepareStatement("UPDATE account SET cash_point = cash_point - ? WHERE id=?")) {
        upd.setInt(1, price);
        upd.setLong(2, accountId);
        return upd.executeUpdate() == 1;
      }
    }
  }
}

// 【模块职责】L110 合成负样本：单连接单语句条件守卫 UPDATE 与 ON CONFLICT DO NOTHING。
// 【上游入口与下游输出】供 test_l110_tx_atomicity_audit.py 验证单语句原子守卫过滤器 0% 误报。
// 【线程模型与不变量】仅作静态审计回归夹具，不参与服务端编译或运行。
// 【安全修改指南】保持单连接单条原子守卫 DML，验证全部进入 filtered_guards 且不产生高危告警。
package org.jfzr.audit.fixture;

import java.sql.Connection;
import java.sql.PreparedStatement;

final class NegativeSingleStmtGuard {
  private interface Db {
    Connection open() throws Exception;
  }

  private final Db db;

  NegativeSingleStmtGuard(Db db) {
    this.db = db;
  }

  boolean atomicDeductCash(long accountId, int cost) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "UPDATE account SET cash_point = cash_point - ? WHERE id=? AND cash_point >= ?")) {
      ps.setInt(1, cost);
      ps.setLong(2, accountId);
      ps.setInt(3, cost);
      return ps.executeUpdate() == 1;
    }
  }

  boolean atomicMarkClaimed(long orderId, long characterId) throws Exception {
    String sql =
        "UPDATE character_cash_storage SET status='CLAIMED'"
            + " WHERE id=? AND character_id=? AND status='STORED'";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, orderId);
      ps.setLong(2, characterId);
      return ps.executeUpdate() == 1;
    }
  }

  boolean atomicRecordRewardOnce(long characterId, int step) throws Exception {
    String sql =
        "INSERT INTO character_vip_reward(character_id, step) VALUES(?, ?)"
            + " ON CONFLICT(character_id, step) DO NOTHING";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setInt(2, step);
      return ps.executeUpdate() == 1;
    }
  }
}

// 【模块职责】L110 合成正样本：跨连接先 SELECT gold 后 UPDATE 扣款 TOCTOU。
// 【上游入口与下游输出】供 test_l110_tx_atomicity_audit.py 验证 CROSS_CONNECTION_TOCTOU 与资产表 CRITICAL 升级。
// 【线程模型与不变量】仅作静态审计回归夹具，不参与服务端编译或运行。
// 【安全修改指南】保持跨连接先读后写反模式，不得加入事务包裹或单语句守卫。
package org.jfzr.audit.fixture;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;

final class PositiveCrossConnGoldToctou {
  private interface Db {
    Connection open() throws Exception;
  }

  private final Db db;

  PositiveCrossConnGoldToctou(Db db) {
    this.db = db;
  }

  boolean spendGoldCrossConn(long characterId, long cost) throws Exception {
    long currentGold = 0L;
    try (Connection readConn = db.open();
        PreparedStatement ps = readConn.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          currentGold = rs.getLong(1);
        }
      }
    }
    if (currentGold < cost) {
      return false;
    }
    try (Connection writeConn = db.open();
        PreparedStatement ps =
            writeConn.prepareStatement("UPDATE game_character SET gold = ? WHERE id=?")) {
      ps.setLong(1, currentGold - cost);
      ps.setLong(2, characterId);
      return ps.executeUpdate() == 1;
    }
  }
}

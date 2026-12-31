// 【模块职责】L110 合成负样本：WriteTxn（含全限定名）内重检状态与 INSERT OR IGNORE WHERE EXISTS 兜底。
// 【上游入口与下游输出】供 test_l110_tx_atomicity_audit.py 验证 WriteTxn 内重检与全限定名事务构造 0% 误报。
// 【线程模型与不变量】仅作静态审计回归夹具，不参与服务端编译或运行。
// 【安全修改指南】保持二阶段事务内重检与 FQN WriteTxn 构造模式，确保不产生 CRITICAL/HIGH 告警。
package org.jfzr.audit.fixture;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;

final class NegativeWriteTxnRecheck {
  private interface Db {
    Connection open() throws Exception;
  }

  private final Db db;

  NegativeWriteTxnRecheck(Db db) {
    this.db = db;
  }

  boolean spendGoldWithFqnWriteTxnRecheck(long characterId, long cost) throws Exception {
    try (Connection preConn = db.open();
        PreparedStatement pre = preConn.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
      pre.setLong(1, characterId);
      try (ResultSet rs = pre.executeQuery()) {
        if (!rs.next() || rs.getLong(1) < cost) {
          return false;
        }
      }
    }
    try (Connection conn = db.open();
        var tx = new org.jfzr.feature.WriteTxn(conn)) {
      long freshGold = 0L;
      try (PreparedStatement sel = conn.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
        sel.setLong(1, characterId);
        try (ResultSet rs = sel.executeQuery()) {
          if (!rs.next() || rs.getLong(1) < cost) {
            return false;
          }
          freshGold = rs.getLong(1);
        }
      }
      try (PreparedStatement upd = conn.prepareStatement("UPDATE game_character SET gold=? WHERE id=?")) {
        upd.setLong(1, freshGold - cost);
        upd.setLong(2, characterId);
        upd.executeUpdate();
      }
      tx.commit();
      return true;
    }
  }

  void attendWithInsertIgnoreExistsGuard(long characterId, String dayKey) throws Exception {
    try (Connection preConn = db.open();
        PreparedStatement pre =
            preConn.prepareStatement(
                "SELECT 1 FROM guild_member WHERE character_id=? AND NOT EXISTS("
                    + "SELECT 1 FROM p3_guild_attendance WHERE cid=? AND day=?)")) {
      pre.setLong(1, characterId);
      pre.setLong(2, characterId);
      pre.setString(3, dayKey);
      try (ResultSet rs = pre.executeQuery()) {
        if (!rs.next()) {
          return;
        }
      }
    }
    try (Connection conn = db.open();
        var tx = new org.jfzr.feature.WriteTxn(conn);
        PreparedStatement ins =
            conn.prepareStatement(
                "INSERT OR IGNORE INTO p3_guild_attendance(cid, day) SELECT ?, ? WHERE EXISTS("
                    + "SELECT 1 FROM guild_member WHERE character_id=?)")) {
      ins.setLong(1, characterId);
      ins.setString(2, dayKey);
      ins.setLong(3, characterId);
      if (ins.executeUpdate() == 1) {
        try (PreparedStatement xp =
            conn.prepareStatement("UPDATE p3_guild_xp SET xp = xp + 10 WHERE gid=?")) {
          xp.setLong(1, characterId);
          xp.executeUpdate();
        }
      }
      tx.commit();
    }
  }
}

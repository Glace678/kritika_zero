// 【模块职责】保存并核对幸运活动的 SQLite 结果，不决定抽取规则、费用或奖励。
// 【上下游】ContractLuckyEngine 在已有 WriteTxn 内调用；成功时返回持久化数据，否则整笔回滚。
// 【不变量】活动配置来自现役引擎，两个计数渠道独立，收据使用当前角色和同一事务。
// 【复核】ContractLuckyReceiptRegression 的正常、忽略写入、重写及重试用例。
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.SQLException;

final class LuckyStateStore {
  private LuckyStateStore() {}

  record DrawTotals(int score, int count) {}

  static DrawTotals totals(Connection connection, int owner, boolean lantern) throws SQLException {
    String fields = lantern ? "lantern_score,lantern_draws" : "score,draw_count";
    try (var query = connection.prepareStatement("SELECT " + fields + " FROM e2_lucky_state WHERE character_id=?")) {
      query.setInt(1, owner);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new SQLException("Lucky character state was not stored");
        }
        return new DrawTotals(rows.getInt(1), rows.getInt(2));
      }
    }
  }

  static void updateDraw(Connection connection, int owner, boolean lantern, DrawTotals before,
      int gain, long now) throws SQLException {
    String assignments = lantern ? "lantern_draws=lantern_draws+1,lantern_score=lantern_score+?"
        : "draw_count=draw_count+1,score=score+?";
    ContractAndLuckyService.requireWrite(connection, "store lucky draw",
        "UPDATE e2_lucky_state SET " + assignments + ",event_active=1,updated_at=? WHERE character_id=?",
        gain, now, owner);
    String columns = lantern ? "lantern_draws=? AND lantern_score=?" : "draw_count=? AND score=?";
    requireMirror(connection, owner, columns + " AND event_active=1 AND updated_at=?",
        Math.addExact(before.count(), 1), Math.addExact(before.score(), gain), now);
  }

  static void chooseNumber(Connection connection, int owner, int number, long now) throws SQLException {
    ContractAndLuckyService.requireWrite(connection, "store lucky number",
        "UPDATE e2_lucky_state SET lucky_number=?,event_active=1,updated_at=? WHERE character_id=?",
        number, now, owner);
    requireMirror(connection, owner, "lucky_number=? AND event_active=1 AND updated_at=?", number, now);
  }

  static void requireExpired(Connection conn, int owner, int round, long now) throws SQLException {
    requireMirror(conn, owner, "event_active=0 AND updated_at=? AND EXISTS"
        + " (SELECT 1 FROM e2_lucky_affix_state a WHERE a.character_id=e2_lucky_state.character_id"
        + " AND a.expired_round_id=? AND a.updated_at=?)", now, round, now);
  }

  static void requireAffix(Connection conn, int owner, int fixed, int mask, String slots,
      int seed, int rerolls, int rewardRerolls, int flags, long now) throws SQLException {
    requireMirror(conn, owner, "affix_fixed=? AND affix_lock_mask=? AND affix_slots=? AND affix_seed=?"
        + " AND reroll_count=? AND reward_reroll_count=? AND jackpot_flags=? AND event_active=1 AND updated_at=?",
        fixed, mask, slots, seed, rerolls, rewardRerolls, flags, now);
  }

  private static void requireMirror(Connection connection, int owner, String fields, Object... values)
      throws SQLException {
    String sql = "SELECT 1 FROM e2_lucky_state WHERE character_id=? AND " + fields;
    try (var query = connection.prepareStatement(sql)) {
      query.setInt(1, owner);
      for (int index = 0; index < values.length; index++) {
        query.setObject(index + 2, values[index]);
      }
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new SQLException("Lucky state differs from its transaction receipt");
        }
      }
    }
  }
}

/*
 * 【模块职责】将普通副本实际到账的正金币记入主账。
 * 【上游入口与下游输出】StageSettlementDao 核验完整关卡收据后调用；金币由 system:stage_clear 转给角色。
 * 【线程模型与不变量】必须使用原领奖写事务；同一角色和副本运行仅有一次到账，不另行变更钱包。
 * 【安全修改指南】不为经验、付费点数或物品记假金币；历史、重领、零额度及回退模式不补录。
 */
package org.jfzr.economy.zenith;

import java.sql.Connection;
import java.sql.SQLException;
import org.jfzr.protocol.StageSettlementCodec;

public final class StageGoldJournal {
  private StageGoldJournal() {}

  public static void record(
      Connection connection, long owner, String run, long before, long after, long expected)
      throws SQLException {
    long actual = Math.subtractExact(after, before);
    if (actual != expected || actual <= 0) {
      throw new SQLException("Unbalanced unified stage gold");
    }
    var ledger = new UnifiedGameLedgerRepository(
        connection, StageSettlementCodec.REQUEST, "stage:ordinary-gold:" + owner + ":" + run);
    ledger.grant(owner, "stage_clear", "GOLD", 0, actual, after);
  }
}

// 【模块职责】补齐金钻交易所买单 Outcome 到协议 Result 码的严格 fail-closed 映射胶囊（L078）。
// 【上游入口与下游输出】供 P12CashExchange.handleCashExchangeBuyGold 与 R2 靶场复用；输出 0=成功、1=失败。
// 【线程模型与不变量】无状态纯函数及组合守卫；NOT_APPLICABLE、REJECTED、null 均严禁映射为 Result=0。
// 【安全修改指南】修改后执行 python3 server-source/build.py 与 L078_CashExchangeReplayR2Test，不改存量文件。

package org.jfzr.redteam.guards;

import java.util.Objects;
import java.util.function.Supplier;
import org.jfzr.feature.P12StockSaveBridge;

public final class L078_CashExchangeOutcomeGuard {
  public static final int RESULT_OK = L078_CashExchangeReplayGuard.RESULT_OK;
  public static final int RESULT_REJECTED = L078_CashExchangeReplayGuard.ERR_EXCHANGE_REJECTED;

  private L078_CashExchangeOutcomeGuard() {}

  public static int mapBuyOutcomeToResult(P12StockSaveBridge.Outcome outcome) {
    if (outcome == P12StockSaveBridge.Outcome.COMMITTED) {
      return RESULT_OK;
    }
    return RESULT_REJECTED;
  }

  public static int executeBuyOutcomeGuarded(
      L078_CashExchangeReplayGuard replayGuard,
      long buyerAccountId,
      long orderId,
      long requestedGold,
      String requestNonce,
      Supplier<P12StockSaveBridge.Outcome> buyAction) {
    Objects.requireNonNull(buyAction, "buyAction");
    L078_CashExchangeReplayGuard guard =
        replayGuard != null ? replayGuard : L078_CashExchangeReplayGuard.shared();
    L078_CashExchangeReplayGuard.GuardLease lease =
        guard.tryAcquire(buyerAccountId, orderId, requestedGold, requestNonce);
    if (!lease.allowed()) {
      return RESULT_REJECTED;
    }
    boolean committed = false;
    try {
      int result = mapBuyOutcomeToResult(buyAction.get());
      committed = result == RESULT_OK;
      return result;
    } finally {
      guard.complete(lease, committed);
    }
  }
}

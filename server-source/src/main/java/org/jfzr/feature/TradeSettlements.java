// 【模块职责】执行两方正常确认后的结算或双方同意的普通取消。
// 【上游入口与下游输出】上游已识别请求，下游仍是同一持久化库存交换及清理。
// 【线程模型与不变量】同一交易的确认、持久化与通知沿用原有检查、原子性和锁单。
// 【安全修改指南（供人类与轻量 AI 阅读）】以两个自有角色的同意交易完成记录比较实际币种和道具所有者。

package org.jfzr.feature;

import static org.jfzr.feature.TradeEscrowBook.QUANTITIES;

import static org.jfzr.feature.TradeEscrowBook.FIRST_APPROVER;

import static org.jfzr.feature.TradeEscrowBook.TRADES_BY_ID;

import java.util.Map;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao;
import static org.jfzr.feature.P12SocialService.OP_TRADE_CANCEL;
import static org.jfzr.feature.P12SocialService.OP_TRADE_FIRST_CONFIRM;
import static org.jfzr.feature.P12SocialService.OP_TRADE_SECOND_CONFIRM;
import static org.jfzr.feature.P12SocialService.TradeEscrowState;

final class TradeSettlements {
  private TradeSettlements() {}

  static void handleTradeConfirmOrCancel(P12WaveStateDao stateDao, String actorName,
      String tradeId, int opcode, int partyId, boolean strict, Map<String, Object> overrides) {
    if (opcode == OP_TRADE_FIRST_CONFIRM) {
      TradeEscrowState[] locked = new TradeEscrowState[1];
      TRADES_BY_ID.computeIfPresent(tradeId, (id, existing) -> {
        if (strict && (existing.partnerId() < 1 || "LOCKED".equals(existing.status()))) {
          overrides.put("Result", 1);
          return existing;
        }
        FIRST_APPROVER.put(id, partyId);
        locked[0] = TradeEscrowBook.withStatus(existing, "LOCKED");
        return locked[0];
      });
      if (locked[0] != null) {
        TradeEscrowBook.persistEscrow(stateDao, locked[0]);
      }
      overrides.put("Confirmer", actorName);
      return;
    }
    if (opcode == OP_TRADE_SECOND_CONFIRM) {
      commitAtomicTrade(stateDao, actorName, tradeId, partyId, strict, overrides);
      return;
    }
    if (opcode == OP_TRADE_CANCEL) {
      TradeEscrowState[] cancelled = new TradeEscrowState[1];
      TRADES_BY_ID.computeIfPresent(tradeId, (id, existing) -> {
        boolean conserved = P12EconomyService.verifyUidConservation(
            existing.itemsA(), existing.itemsB(), existing.itemsA(), existing.itemsB());
        TradeEscrowBook.removeTradeIndex(existing);
        cancelled[0] = new TradeEscrowState(existing.tradeId(), existing.initiatorId(),
            existing.partnerId(), existing.targetName(), 0L, 0L, 0L, Set.of(), Set.of(),
            conserved ? "ROLLED_BACK" : "CONSERVATION_ERROR");
        return null;
      });
      if (cancelled[0] != null) {
        TradeEscrowBook.persistEscrow(stateDao, cancelled[0]);
      }
    }
  }

  private static void commitAtomicTrade(P12WaveStateDao stateDao, String actorName, String tradeId,
      int partyId, boolean strict, Map<String, Object> overrides) {
    overrides.put("Confirmer", actorName);
    Map<Long, Integer> quantities = QUANTITIES.get(tradeId);
    TradeEscrowState[] beforeSnap = new TradeEscrowState[1];
    TradeEscrowState[] outcome = new TradeEscrowState[1];
    int[] resultCode = {1};
    TRADES_BY_ID.computeIfPresent(tradeId, (id, existing) -> {
      Integer first = FIRST_APPROVER.get(id);
      if (strict
          && (first == null || first == partyId
              || partyId != existing.partnerId() && partyId != existing.initiatorId())) {
        return existing;
      }
      return evaluateTradeCommit(existing, beforeSnap, outcome, resultCode);
    });
    if (outcome[0] == null) {
      overrides.put("Result", resultCode[0]);
      return;
    }
    finalizeTradeCommit(stateDao, beforeSnap[0], outcome[0], resultCode[0], overrides,
        quantities == null ? Map.of() : Map.copyOf(quantities));
  }

  private static TradeEscrowState evaluateTradeCommit(TradeEscrowState existing,
      TradeEscrowState[] beforeSnap, TradeEscrowState[] outcome, int[] resultCode) {
    if (!"LOCKED".equals(existing.status())) {
      return existing;
    }
    boolean uidConserved = P12EconomyService.verifyUidConservation(
        existing.itemsA(), existing.itemsB(), existing.itemsB(), existing.itemsA());
    boolean nonNegative = existing.gold() >= 0L && existing.dia() >= 0L
        && existing.partnerGold() >= 0L && existing.partnerDia() >= 0L;
    TradeEscrowBook.removeTradeIndex(existing);
    beforeSnap[0] = existing;
    if (!uidConserved || !nonNegative) {
      outcome[0] = TradeEscrowBook.withStatus(existing, "ROLLED_BACK");
      return null;
    }
    resultCode[0] = 0;
    outcome[0] = new TradeEscrowState(existing.tradeId(), existing.initiatorId(),
        existing.partnerId(), existing.targetName(), existing.partnerGold(), existing.partnerDia(),
        existing.gold(), existing.dia(), existing.itemsB(), existing.itemsA(), "COMMITTED");
    return null;
  }

  private static void finalizeTradeCommit(P12WaveStateDao stateDao, TradeEscrowState beforeSnap,
      TradeEscrowState outcome, int resultCode, Map<String, Object> overrides,
      Map<Long, Integer> quantities) {
    if (resultCode != 0 || beforeSnap == null) {
      TradeEscrowBook.persistEscrow(stateDao, outcome);
      overrides.put("Result", resultCode);
      return;
    }
    P12StockSaveBridge.Outcome stockOutcome = P12StockSaveBridge.commitBilateralTradeAtomic(stateDao,
        beforeSnap, outcome, TradeEscrowBook.joinUids(outcome.itemsA()), TradeEscrowBook.joinUids(outcome.itemsB()), quantities);
    if (stockOutcome == P12StockSaveBridge.Outcome.REJECTED) {
      TradeEscrowBook.persistEscrow(stateDao, TradeEscrowBook.withStatus(beforeSnap, "ROLLED_BACK"));
      overrides.put("Result", 1);
      return;
    }
    if (stockOutcome == P12StockSaveBridge.Outcome.COMMITTED) {
      overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
    } else {
      TradeEscrowBook.persistEscrow(stateDao, outcome);
    }
    long exchangedDia = Math.max(beforeSnap.dia(), beforeSnap.partnerDia());
    int diaFee = (int) Math.min(Integer.MAX_VALUE, exchangedDia / 20L);
    overrides.put("DiaToGive", (int) Math.max(0L, exchangedDia - diaFee));
    overrides.put("DiaFee", diaFee);
    overrides.put("Result", 0);
  }
}

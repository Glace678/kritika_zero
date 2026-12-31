// 【模块职责】更新被双方看到的交易报价、答复、金币与道具条目。
// 【上游入口与下游输出】由原交易分发器调用，金额和角色照原有规则进入同一份交易记录。
// 【线程模型与不变量】每次仍按同一交易号原子更新；不自行发物或生成虚拟成交。
// 【安全修改指南（供人类与轻量 AI 阅读）】用普通双方的报价及正常确认比对顺序、数量和交易结果。

package org.jfzr.feature;

import static org.jfzr.feature.TradeEscrowBook.PENDING_BY_TARGET;

import static org.jfzr.feature.TradeEscrowBook.LOCKED_SNAPSHOT_HASH;
import static org.jfzr.feature.TradeEscrowBook.TRADES_BY_ID;

import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.PacketReader;
import static org.jfzr.feature.P12SocialService.TradeEscrowState;

final class TradeOfferEdits {
  private TradeOfferEdits() {}

  static void handleTradeBegin(P12WaveStateDao stateDao, int partyId, String actorName,
      byte[] body, Map<String, Object> overrides) {
    String target = P12WireDecoders.tryReadWideStringAt(body, 0);
    String safeTarget = target.isEmpty() ? "Partner" : target;
    if (isSelfTarget(stateDao, partyId, actorName, safeTarget)) {
      overrides.put("Result", 1);
      return;
    }
    TradeEscrowState previous = TradeEscrowBook.currentTrade(partyId);
    if (previous != null) {
      if ("LOCKED".equals(previous.status()) || "COMMITTED".equals(previous.status())) {
        overrides.put("Result", 1);
        return;
      }
      TradeEscrowBook.removeTrade(previous);
      TradeEscrowBook.persistEscrow(stateDao, TradeEscrowBook.withStatus(previous, "ROLLED_BACK"));
    }
    String tradeId = "tr-" + partyId + "-" + UUID.randomUUID();
    TradeEscrowState escrow = new TradeEscrowState(
        tradeId, partyId, 0, safeTarget, 0L, 0L, 0L, 0L, Set.of(), Set.of(), "PENDING");
    TRADES_BY_ID.put(tradeId, escrow);
    if (PENDING_BY_TARGET.putIfAbsent(safeTarget, tradeId) != null) {
      TRADES_BY_ID.remove(tradeId, escrow);
      overrides.put("Result", 1);
      return;
    }
    TradeEscrowBook.storeTrade(escrow);
    TradeEscrowBook.persistEscrow(stateDao, escrow);
    overrides.put("Requester", actorName);
    overrides.put("Target", safeTarget);
  }

  private static boolean isSelfTarget(
      P12WaveStateDao stateDao, int partyId, String actorName, String safeTarget) {
    if (safeTarget.equals(actorName)) {
      return true;
    }
    if (stateDao == null) {
      return false;
    }
    String charName = P12StockSaveBridge.resolveCharacterName(stateDao, partyId);
    return !charName.isEmpty() && safeTarget.equals(charName);
  }

  static void handleTradeAnswer(P12WaveStateDao stateDao, int partyId, String tradeId,
      byte[] body, Map<String, Object> overrides) {
    if (tradeId == null || tradeId.isEmpty()) {
      overrides.put("Result", 1);
      return;
    }
    int answerResult =
        body != null && body.length >= 4 ? P12WireDecoders.readIntAt(body, 0) : 0;
    TradeEscrowState[] snapshot = new TradeEscrowState[1];
    TRADES_BY_ID.computeIfPresent(tradeId, (id, existing) -> {
      boolean invitedPartner = "PENDING".equals(existing.status())
          && existing.partnerId() > 0
          && partyId == existing.partnerId()
          && partyId != existing.initiatorId();
      if (!invitedPartner) {
        overrides.put("Result", 1);
        return existing;
      }
      if (answerResult != 0) {
        TradeEscrowBook.removeTradeIndex(existing);
        snapshot[0] = TradeEscrowBook.withStatus(existing, "ROLLED_BACK");
        return null;
      }
      TradeEscrowBook.bumpVersion(id);
      TradeEscrowState opened = TradeEscrowBook.withStatus(existing, "OPEN");
      snapshot[0] = opened;
      return opened;
    });
    if (snapshot[0] == null) {
      overrides.putIfAbsent("Result", 1);
      return;
    }
    TradeEscrowBook.persistEscrow(stateDao, snapshot[0]);
  }

  static TradeEscrowState appendEscrowItem(
      TradeEscrowState existing, boolean isPartner, long itemUid) {
    TradeEscrowBook.clearResolvedActor();
    if (existing == null || !isEditableStatus(existing.status())) {
      return existing;
    }
    Set<Long> nextA = existing.itemsA();
    Set<Long> nextB = existing.itemsB();
    if (isPartner) {
      LinkedHashSet<Long> updatedB = new LinkedHashSet<>(existing.itemsB());
      updatedB.add(itemUid);
      nextB = Set.copyOf(updatedB);
    } else {
      LinkedHashSet<Long> updatedA = new LinkedHashSet<>(existing.itemsA());
      updatedA.add(itemUid);
      nextA = Set.copyOf(updatedA);
    }
    TradeEscrowBook.OFFER_UPDATED_MS.put(existing.tradeId(), System.currentTimeMillis());
    TradeEscrowBook.bumpVersion(existing.tradeId());
    LOCKED_SNAPSHOT_HASH.remove(existing.tradeId());
    return new TradeEscrowState(existing.tradeId(), existing.initiatorId(), existing.partnerId(),
        existing.targetName(), existing.gold(), existing.dia(), existing.partnerGold(),
        existing.partnerDia(), nextA, nextB, "ESCROW");
  }

  private static boolean isEditableStatus(String status) {
    return "OPEN".equals(status) || "ESCROW".equals(status);
  }

  static void handleTradePutGold(P12WaveStateDao stateDao, int partyId, String tradeId,
      byte[] body, Map<String, Object> overrides) {
    TradeEscrowBook.clearResolvedActor();
    int rawGold = body != null && body.length >= 4 ? (int) new PacketReader(body).u32() : 0;
    int rawDia = 0;
    if (body != null && body.length >= 8) {
      PacketReader reader = new PacketReader(body);
      reader.u32();
      rawDia = (int) reader.u32();
    }
    if (rawGold < 0 || rawDia < 0 || tradeId == null || tradeId.isEmpty()) {
      overrides.put("Result", 1);
      overrides.put("Gold", 0);
      overrides.put("Dia", 0);
      return;
    }
    long safeGold = rawGold;
    long safeDia = rawDia;
    TradeEscrowState[] snapshot = new TradeEscrowState[1];
    TRADES_BY_ID.computeIfPresent(tradeId, (id, existing) -> {
      boolean isParticipant = partyId == existing.initiatorId()
          || (existing.partnerId() > 0 && partyId == existing.partnerId());
      boolean editable = "OPEN".equals(existing.status()) || "ESCROW".equals(existing.status());
      if (!isParticipant || !editable) {
        overrides.put("Result", 1);
        return existing;
      }
      boolean isPartner = existing.partnerId() != 0 && partyId == existing.partnerId();
      long nextGoldA = isPartner ? existing.gold() : safeGold;
      long nextGoldB = isPartner ? safeGold : existing.partnerGold();
      long nextDiaA = isPartner ? existing.dia() : safeDia;
      long nextDiaB = isPartner ? safeDia : existing.partnerDia();
      TradeEscrowBook.OFFER_UPDATED_MS.put(id, System.currentTimeMillis());
      TradeEscrowBook.bumpVersion(id);
      LOCKED_SNAPSHOT_HASH.remove(id);
      snapshot[0] = new TradeEscrowState(existing.tradeId(), existing.initiatorId(),
          existing.partnerId(), existing.targetName(), nextGoldA, nextDiaA, nextGoldB, nextDiaB,
          existing.itemsA(), existing.itemsB(), "ESCROW");
      return snapshot[0];
    });
    if (snapshot[0] == null) {
      overrides.put("Result", 1);
      overrides.put("Gold", 0);
      overrides.put("Dia", 0);
      return;
    }
    TradeEscrowBook.persistEscrow(stateDao, snapshot[0]);
    overrides.put("Gold", (int) safeGold);
    overrides.put("Dia", (int) safeDia);
  }
}

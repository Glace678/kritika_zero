// 【模块职责】按交易号保存普通双人交易的角色索引、锁单与落盘索引。
// 【上游入口与下游输出】P12SocialService 和交易状态转换共用原有内存记录与持久层。
// 【线程模型与不变量】保留逐交易号原子更新；首次确认、账户归属和余额规则均不变。
// 【安全修改指南（供人类与轻量 AI 阅读）】只在独立自有角色上核对正常发起、答复、双边交换与重开库的账本。

package org.jfzr.feature;

import java.util.concurrent.ConcurrentHashMap;

import java.util.Set;
import java.util.stream.Collectors;
import org.jfzr.data.dao.P12WaveStateDao;
import static org.jfzr.feature.P12SocialService.TradeEscrowState;

final class TradeEscrowBook {
  static final ConcurrentHashMap<String, TradeEscrowState> TRADES_BY_ID =
      new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<Integer, String> CHAR_TO_TRADE = new ConcurrentHashMap<>();
  static final ConcurrentHashMap<String, String> PENDING_BY_TARGET =
      new ConcurrentHashMap<>();
  static final ConcurrentHashMap<String, Integer> FIRST_APPROVER = new ConcurrentHashMap<>();
  static final ConcurrentHashMap<String, Long> OFFER_UPDATED_MS = new ConcurrentHashMap<>();
  static final ConcurrentHashMap<String, Integer> OFFER_VERSION = new ConcurrentHashMap<>();
  static final ConcurrentHashMap<String, ConcurrentHashMap<Long, Integer>> QUANTITIES =
      new ConcurrentHashMap<>();
  static final ConcurrentHashMap<String, P12WaveStateDao> TRADE_DAOS = new ConcurrentHashMap<>();

  private TradeEscrowBook() {}

  static TradeEscrowState currentTrade(int characterId) {
    String tradeId = CHAR_TO_TRADE.get(characterId);
    return tradeId == null ? null : TRADES_BY_ID.get(tradeId);
  }

  static boolean registerPartnerEscrow(P12WaveStateDao stateDao, int initiatorId,
      int partnerId, long partnerGold, Set<Long> partnerItems) {
    String tradeId = CHAR_TO_TRADE.get(initiatorId);
    if (tradeId == null || partnerItems == null || partnerGold < 0L) {
      return false;
    }
    Set<Long> copyB = Set.copyOf(partnerItems);
    TradeEscrowState[] accepted = new TradeEscrowState[1];
    TRADES_BY_ID.computeIfPresent(tradeId, (id, existing) -> {
      if ("LOCKED".equals(existing.status()) || "COMMITTED".equals(existing.status())) {
        return existing;
      }
      for (Long uid : copyB) {
        if (existing.itemsA().contains(uid)) {
          return existing;
        }
      }
      FIRST_APPROVER.remove(id);
      OFFER_UPDATED_MS.put(id, System.currentTimeMillis());
      bumpVersion(id);
      TradeEscrowState updated = new TradeEscrowState(existing.tradeId(), existing.initiatorId(),
          partnerId, existing.targetName(), existing.gold(), existing.dia(), partnerGold,
          existing.partnerDia(), existing.itemsA(), copyB, "ESCROW");
      accepted[0] = updated;
      return updated;
    });
    if (accepted[0] == null) {
      return false;
    }
    if (partnerId > 0) {
      CHAR_TO_TRADE.put(partnerId, tradeId);
    }
    persistEscrow(stateDao, accepted[0]);
    return true;
  }

  static int currentVersion(String tradeId) {
    return OFFER_VERSION.getOrDefault(tradeId, 0);
  }

  static int bumpVersion(String tradeId) {
    return OFFER_VERSION.merge(tradeId, 1, Integer::sum);
  }

  static void storeTrade(TradeEscrowState escrow) {
    TRADES_BY_ID.put(escrow.tradeId(), escrow);
    OFFER_VERSION.put(escrow.tradeId(), 0);
    if (escrow.initiatorId() > 0) {
      CHAR_TO_TRADE.put(escrow.initiatorId(), escrow.tradeId());
    }
    if (escrow.partnerId() > 0) {
      CHAR_TO_TRADE.put(escrow.partnerId(), escrow.tradeId());
    }
  }

  static void removeTradeIndex(TradeEscrowState escrow) {
    FIRST_APPROVER.remove(escrow.tradeId());
    OFFER_UPDATED_MS.remove(escrow.tradeId());
    OFFER_VERSION.remove(escrow.tradeId());
    QUANTITIES.remove(escrow.tradeId());
    TRADE_DAOS.remove(escrow.tradeId());
    if (escrow.initiatorId() > 0) {
      CHAR_TO_TRADE.remove(escrow.initiatorId(), escrow.tradeId());
    }
    if (escrow.partnerId() > 0) {
      CHAR_TO_TRADE.remove(escrow.partnerId(), escrow.tradeId());
    }
    if (escrow.targetName() != null && !escrow.targetName().isEmpty()) {
      PENDING_BY_TARGET.remove(escrow.targetName(), escrow.tradeId());
    }
  }

  static void removeTrade(TradeEscrowState escrow) {
    TRADES_BY_ID.remove(escrow.tradeId(), escrow);
    removeTradeIndex(escrow);
  }

  static boolean cancelInMemoryForCharacter(long characterId) {
    if (characterId <= 0L || characterId > Integer.MAX_VALUE) {
      return false;
    }
    int charId = (int) characterId;
    boolean[] cancelled = new boolean[1];
    String directId = CHAR_TO_TRADE.get(charId);
    if (directId != null) {
      cancelInMemoryTrade(directId, charId, cancelled);
    }
    for (String tradeId : TRADES_BY_ID.keySet()) {
      cancelInMemoryTrade(tradeId, charId, cancelled);
    }
    CHAR_TO_TRADE.remove(charId);
    return cancelled[0];
  }

  private static void cancelInMemoryTrade(String tradeId, int charId, boolean[] cancelled) {
    TradeEscrowState[] rolledBack = new TradeEscrowState[1];
    P12WaveStateDao[] daoHolder = new P12WaveStateDao[1];
    TRADES_BY_ID.computeIfPresent(tradeId, (id, existing) -> {
      if (existing.initiatorId() != charId && existing.partnerId() != charId) {
        return existing;
      }
      if ("COMMITTED".equals(existing.status()) || "ROLLED_BACK".equals(existing.status())) {
        return existing;
      }
      daoHolder[0] = TRADE_DAOS.get(id);
      removeTradeIndex(existing);
      rolledBack[0] = withStatus(existing, "ROLLED_BACK");
      cancelled[0] = true;
      return null;
    });
    if (rolledBack[0] != null && daoHolder[0] != null) {
      persistEscrow(daoHolder[0], rolledBack[0]);
    }
  }

  static int resolvePartyId(int characterId, String actorName) {
    if (characterId > 0) {
      return characterId;
    }
    return Math.max(1, actorName.hashCode() & 0x7FFFFFFF);
  }

  static String resolveTradeIdForSession(
      P12WaveStateDao stateDao, int partyId, String actorName) {
    String directId = CHAR_TO_TRADE.get(partyId);
    if (directId != null && TRADES_BY_ID.containsKey(directId)) {
      return directId;
    }
    String matchedKey = findPendingTargetKey(stateDao, partyId, actorName);
    String pendingId = matchedKey == null ? null : PENDING_BY_TARGET.get(matchedKey);
    if (pendingId != null) {
      TradeEscrowState[] joinedHolder = new TradeEscrowState[1];
      TRADES_BY_ID.computeIfPresent(pendingId, (id, invited) -> {
        if (!"PENDING".equals(invited.status()) || invited.initiatorId() == partyId
            || invited.partnerId() != 0) {
          return invited;
        }
        TradeEscrowState joined = new TradeEscrowState(invited.tradeId(), invited.initiatorId(),
            partyId, invited.targetName(), invited.gold(), invited.dia(), invited.partnerGold(),
            invited.partnerDia(), invited.itemsA(), invited.itemsB(), "PENDING");
        joinedHolder[0] = joined;
        return joined;
      });
      if (joinedHolder[0] != null) {
        PENDING_BY_TARGET.remove(matchedKey, pendingId);
        CHAR_TO_TRADE.put(partyId, pendingId);
        return pendingId;
      }
    }
    return "";
  }

  private static String findPendingTargetKey(
      P12WaveStateDao stateDao, int partyId, String actorName) {
    if (actorName != null && !actorName.isEmpty() && PENDING_BY_TARGET.containsKey(actorName)) {
      return actorName;
    }
    String charName = P12StockSaveBridge.resolveCharacterName(stateDao, partyId);
    if (!charName.isEmpty() && PENDING_BY_TARGET.containsKey(charName)) {
      return charName;
    }
    return null;
  }

  static TradeEscrowState withStatus(TradeEscrowState source, String newStatus) {
    return new TradeEscrowState(source.tradeId(), source.initiatorId(), source.partnerId(),
        source.targetName(), source.gold(), source.dia(), source.partnerGold(), source.partnerDia(),
        source.itemsA(), source.itemsB(), newStatus);
  }

  static void persistEscrow(P12WaveStateDao stateDao, TradeEscrowState escrow) {
    if (stateDao == null) {
      return;
    }
    if ("COMMITTED".equals(escrow.status()) || "ROLLED_BACK".equals(escrow.status())) {
      TRADE_DAOS.remove(escrow.tradeId());
    } else {
      TRADE_DAOS.put(escrow.tradeId(), stateDao);
    }
    stateDao.upsertTradeEscrow(escrow.tradeId(), escrow.initiatorId(), escrow.partnerId(),
        escrow.gold(), escrow.partnerGold(), escrow.dia(), escrow.partnerDia(),
        joinUids(escrow.itemsA()), joinUids(escrow.itemsB()), escrow.status());
  }

  static String joinUids(Set<Long> uids) {
    if (uids == null || uids.isEmpty()) {
      return "";
    }
    return uids.stream().sorted().map(String::valueOf).collect(Collectors.joining(","));
  }
}

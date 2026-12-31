// 【模块职责】在双人交易确认或取消时划拨、退还货币和物品。
// 【上游入口与下游输出】TradeTransactionService 传入会话及事务连接；返回实收余额或退款总量。
// 【线程模型与不变量】不自行开事务，保留 UID、双向余额与手续费守恒检查。
// 【安全修改指南】变更结算顺序或金额后复跑普通双向托管、取消与结算回归。
package org.jfzr.economy;

import static org.jfzr.economy.TradeEscrowStore.loadCurrencies;
import static org.jfzr.economy.TradeEscrowStore.loadEscrowedItems;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.TradeModels.EscrowedItem;
import org.jfzr.economy.TradeModels.EscrowedItemSpec;
import org.jfzr.economy.TradeModels.SettlementResult;
import org.jfzr.economy.TradeModels.TradeSession;
import org.jfzr.economy.TradeModels.TradeCurrency;
import org.jfzr.economy.zenith.TradeJournal;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;

/** Moves or returns escrow exclusively on the session owner's existing SQLite transaction. */
final class TradeSettlement {
  private static final String TRADE_REFUND_MAIL_KIND = "TRADE";

  private TradeSettlement() {}

  private record Wallet(long gold, long diamonds) {
    static Wallet read(Connection conn, long character) throws SQLException {
      return new Wallet(TradeModels.readCharacterCurrency(conn, character, "gold"),
          TradeModels.readCharacterCurrency(conn, character, "dia"));
    }

    Wallet credit(Connection conn, long character, long fee) throws SQLException {
      return new Wallet(TradeModels.adjustCharacterCurrency(conn, character, "gold", gold),
          TradeModels.adjustCharacterCurrency(conn, character, "dia", diamonds - fee));
    }

    boolean empty() {
      return gold == 0 && diamonds == 0;
    }
  }

  private record Offers(Wallet initiator, Wallet partner) {
    static Offers read(Connection conn, TradeSession session) throws SQLException {
      var held = loadCurrencies(conn, session.tradeId(), true);
      return new Offers(offeredBy(held, session.initiatorId()), offeredBy(held, session.partnerId()));
    }

    private static Wallet offeredBy(List<TradeCurrency> held, long owner) {
      long gold = 0;
      long diamonds = 0;
      for (var row : held) {
        if (row.ownerId() != owner) {
          continue;
        }
        if ("GOLD".equals(row.asset())) {
          gold = row.amount();
        } else if ("DIA".equals(row.asset())) {
          diamonds = row.amount();
        }
      }
      return new Wallet(gold, diamonds);
    }
  }

  record Refund(int items, long gold, long diamonds) {}

  static SettlementResult commit(Connection conn, TradeSession session) throws Exception {
    var items = loadEscrowedItems(conn, session.tradeId(), "HELD");
    var offers = Offers.read(conn, session);
    if (items.isEmpty() && offers.initiator().empty() && offers.partner().empty()) {
      throw new IllegalArgumentException("Cannot commit empty trade");
    }
    Set<Long> seenOriginal = new HashSet<>();
    for (var item : items) {
      if (!seenOriginal.add(item.itemUid())) {
        throw new IllegalStateException("UID conservation failure: " + item.itemUid());
      }
    }
    Set<Long> expectedUids = new HashSet<>();
    List<TradeJournal.TransferredItem> transferred = new ArrayList<>(items.size());
    int toPartner = 0;
    for (var item : items) {
      EscrowedItemSpec resolved =
          TradeModels.resolveNonCollidingUid(conn, item.escrowId(), toSpec(item));
      if (!expectedUids.add(resolved.itemUid())) {
        throw new IllegalStateException("UID conservation failure: " + resolved.itemUid());
      }
      boolean fromInitiator = item.ownerId() == session.initiatorId();
      long target = fromInitiator ? session.partnerId() : session.initiatorId();
      TradeModels.insertRestoredItem(conn, target, resolved);
      transferred.add(new TradeJournal.TransferredItem(
          item.ownerId(), target, resolved.itemId(), resolved.itemUid(), resolved.stackCount()));
      if (target == session.partnerId()) {
        toPartner++;
      }
    }
    Set<Long> after = new HashSet<>();
    for (long uid : expectedUids) {
      if (TradeModels.inventoryHasUid(conn, uid)) {
        after.add(uid);
      }
    }
    if (!expectedUids.equals(after) || after.size() != items.size()) {
      throw new IllegalStateException("UID conservation mismatch after swap");
    }
    EconomyTransaction.change(conn,
        "UPDATE trade_escrow_items SET state='SETTLED' WHERE trade_id=? AND state='HELD'",
        session.tradeId());
    return settleCurrency(conn, session, offers, items.size() - toPartner, toPartner, transferred);
  }

  private static SettlementResult settleCurrency(Connection conn, TradeSession session, Offers offers,
      int toInitiator, int toPartner, List<TradeJournal.TransferredItem> transferred)
      throws SQLException {
    long initiator = session.initiatorId();
    long partner = session.partnerId();
    Wallet initBefore = Wallet.read(conn, initiator);
    Wallet partnerBefore = Wallet.read(conn, partner);
    long initFee = TradeTransactionService.calculateDiaFee(offers.initiator().diamonds());
    long partnerFee = TradeTransactionService.calculateDiaFee(offers.partner().diamonds());
    Wallet initAfter = offers.partner().credit(conn, initiator, partnerFee);
    Wallet partnerAfter = offers.initiator().credit(conn, partner, initFee);
    long expectedGold = initBefore.gold() + partnerBefore.gold() + offers.initiator().gold()
        + offers.partner().gold();
    long expectedDiamonds = initBefore.diamonds() + partnerBefore.diamonds()
        + offers.initiator().diamonds() + offers.partner().diamonds();
    if (expectedGold != initAfter.gold() + partnerAfter.gold()
        || expectedDiamonds != initAfter.diamonds() + partnerAfter.diamonds() + initFee + partnerFee) {
      throw new IllegalStateException("Currency conservation violation in trade " + session.tradeId());
    }
    EconomyTransaction.change(conn,
        "UPDATE trade_escrow_currency SET state='SETTLED' WHERE trade_id=? AND state='HELD'",
        session.tradeId());
    if (UnifiedGameLedgerRepository.enabled()) {
      long[] offerInit = {offers.initiator().gold(), offers.initiator().diamonds()};
      long[] offerPartner = {offers.partner().gold(), offers.partner().diamonds()};
      long[] startInit = {initBefore.gold() + offerInit[0], initBefore.diamonds() + offerInit[1]};
      long[] startPartner = {
          partnerBefore.gold() + offerPartner[0], partnerBefore.diamonds() + offerPartner[1]};
      long[] endInit = {initAfter.gold(), initAfter.diamonds()};
      long[] endPartner = {partnerAfter.gold(), partnerAfter.diamonds()};
      TradeJournal.recordLiveSettlement(conn, session.tradeId(), initiator, partner,
          offerInit, offerPartner, startInit, startPartner, endInit, endPartner, transferred);
    }
    return new SettlementResult(session.tradeId(), "COMMITTED", initAfter.gold(), partnerAfter.gold(),
        initAfter.diamonds(), partnerAfter.diamonds(), initFee + partnerFee, toInitiator, toPartner);
  }

  static TradeSession returnSession(Connection conn, TradeSession session) throws Exception {
    refund(conn, session);
    return TradeEscrowStore.loadSession(conn, session.tradeId());
  }

  static Refund refund(Connection conn, TradeSession session) throws Exception {
    String tradeId = session.tradeId();
    var items = loadEscrowedItems(conn, tradeId, "HELD");
    for (var item : items) {
      restoreEscrowedItem(conn, tradeId, item);
    }
    EconomyTransaction.change(conn,
        "UPDATE trade_escrow_items SET state='RETURNED' WHERE trade_id=? AND state='HELD'", tradeId);
    long gold = 0;
    long diamonds = 0;
    for (var row : loadCurrencies(conn, tradeId, true)) {
      boolean isGold = "GOLD".equals(row.asset());
      if (row.amount() > 0) {
        refundCurrencyOrMail(conn, tradeId, row.ownerId(), row.asset(), row.amount());
      }
      if (isGold) {
        gold = Math.addExact(gold, row.amount());
      } else {
        diamonds = Math.addExact(diamonds, row.amount());
      }
    }
    EconomyTransaction.change(conn,
        "UPDATE trade_escrow_currency SET state='RETURNED' WHERE trade_id=? AND state='HELD'", tradeId);
    EconomyTransaction.change(conn,
        "UPDATE trade_sessions SET status='ROLLED_BACK',version=version+1,updated_at=? WHERE trade_id=?",
        Instant.now().getEpochSecond(), tradeId);
    return new Refund(items.size(), gold, diamonds);
  }

  private static void refundCurrencyOrMail(
      Connection conn, String tradeId, long ownerId, String asset, long amount) throws SQLException {
    if (amount <= 0L) {
      return;
    }
    boolean isGold = "GOLD".equals(asset);
    String column = isGold ? "gold" : "dia";
    long current = TradeModels.readCharacterCurrency(conn, ownerId, column);
    if (amount <= (long) Integer.MAX_VALUE - current) {
      TradeModels.adjustCharacterCurrency(conn, ownerId, column, amount);
      return;
    }
    if (amount > Integer.MAX_VALUE) {
      throw new IllegalArgumentException("Refund currency exceeds wallet limit: " + amount);
    }
    String sourceKey = "trade-refund-currency:" + tradeId + ":" + ownerId + ":" + asset;
    int goldMail = isGold ? Math.toIntExact(amount) : 0;
    long diaMail = isGold ? 0L : amount;
    MailService.deliverCurrencyMail(
        conn, ownerId, sourceKey, "交易取消退回",
        "钱包已达上限，已将交易托管货币退回至系统邮件。",
        goldMail, diaMail, 0L, MailService.DEFAULT_SENDER, TRADE_REFUND_MAIL_KIND);
  }

  private static void restoreEscrowedItem(Connection conn, String tradeId, EscrowedItem item)
      throws Exception {
    EscrowedItemSpec spec = toSpec(item);
    int remaining = TradeModels.tryMergeRestoredStack(conn, item.ownerId(), spec);
    if (remaining <= 0) {
      return;
    }
    EscrowedItemSpec leftover =
        remaining == spec.stackCount() ? spec : withStackCount(spec, remaining);
    EscrowedItemSpec resolved =
        TradeModels.resolveNonCollidingUid(conn, item.escrowId(), leftover);
    try {
      TradeModels.insertRestoredItem(conn, item.ownerId(), resolved);
    } catch (RewardInventory.Full bagFull) {
      EscrowedItemSpec mailSafe =
          TradeModels.resolveNonCollidingUidForMail(conn, item.escrowId(), resolved);
      String sourceKey = "trade-refund:" + tradeId + ":" + item.escrowId();
      MailService.deliverEscrowedItem(
          conn, item.ownerId(), sourceKey, "交易取消退回",
          "背包已满，已将交易托管物品退回至系统邮件。", 0, 0L, 0L,
          MailService.DEFAULT_SENDER, TRADE_REFUND_MAIL_KIND, mailSafe);
    }
  }

  private static EscrowedItemSpec withStackCount(EscrowedItemSpec spec, int stackCount) {
    return new EscrowedItemSpec(spec.itemUid(), spec.originUid(), spec.itemId(), spec.itemRowId(),
        spec.grade(), spec.durability(), stackCount, spec.enhanceLevel(), spec.optionChoice(),
        spec.tab(), spec.originSlot());
  }

  private static EscrowedItemSpec toSpec(EscrowedItem item) {
    return new EscrowedItemSpec(item.itemUid(), item.originUid(), item.itemId(), item.itemRowId(),
        item.grade(), item.durability(), item.stackCount(), item.enhanceLevel(), item.optionChoice(),
        item.tab(), item.originSlot());
  }
}

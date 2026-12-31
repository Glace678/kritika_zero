// 逐挂牌立即事务：无竞价退件、得标寄送与孤儿处理，只有实际完成的挂牌才计入汇总。
package org.jfzr.feature;

import static org.jfzr.feature.AuctionEscrowUids.resolveAuctionUidForMail;
import static org.jfzr.feature.AuctionListingStore.*;
import static org.jfzr.feature.AuctionPrices.checkAbnormalPriceHardBlock;
import static org.jfzr.feature.AuctionPrices.recordAbnormalPriceBlocked;
import static org.jfzr.feature.Phase9Auction.AUCTION_SENDER;
import static org.jfzr.feature.Phase9Auction.calculateFee;
import static org.jfzr.feature.Phase9Auction.installSchema;
import static org.jfzr.feature.Phase9Auction.requireEnabled;
import static org.jfzr.feature.Phase9Endgame.*;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.TradeModels.EscrowedItemSpec;
import org.jfzr.economy.zenith.AuctionEscrow;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.Phase9Auction.ExpiryReport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class AuctionExpiry {
  private AuctionExpiry() {}

  private static final Logger log = LoggerFactory.getLogger(AuctionExpiry.class);
  private static final int MATERIAL_EXPIRY_BATCH_LIMIT = 100;

  private record SingleOutcome(
      int returned, int won, long fee, P12MarketAudit.AbnormalPriceBlockedException blockedAudit) {
    static final SingleOutcome NONE = new SingleOutcome(0, 0, 0L, null);

    SingleOutcome(int returned, int won, long fee) {
      this(returned, won, fee, null);
    }
  }

  static ExpiryReport settle(Database db, long nowSec) throws Exception {
    requireEnabled();
    installSchema(db);
    long cursor = 0L;
    int returned = 0;
    int won = 0;
    long fees = 0L;
    while (true) {
      List<Expiring> page;
      try (Connection readConn = db.open()) {
        page = expiredAfter(readConn, nowSec, cursor);
      }
      if (page.isEmpty()) {
        returned += AuctionEscrow.expireListings(db, nowSec, MATERIAL_EXPIRY_BATCH_LIMIT);
        sweepExpiredCashExchangeSafely(db, nowSec);
        if (won > 0) {
          P12MarketAudit.clearArbitrageCache(db);
        }
        return new ExpiryReport(returned, won, fees);
      }
      for (Expiring candidate : page) {
        cursor = candidate.listingId();
        SingleOutcome outcome = settleCandidateSafely(db, candidate, nowSec);
        returned += outcome.returned();
        won += outcome.won();
        fees += outcome.fee();
      }
    }
  }

  private static void sweepExpiredCashExchangeSafely(Database db, long nowSec) {
    long nowMillis =
        nowSec > 0L && nowSec <= Long.MAX_VALUE / 1_000L
            ? nowSec * 1_000L
            : System.currentTimeMillis();
    try {
      int expired = P12CashExchange.expireStaleOrdersIfDue(db, nowMillis);
      if (expired > 0) {
        log.info("Settled {} expired cash exchange orders during auction expiry tick", expired);
      }
    } catch (RuntimeException failure) {
      log.warn("Cash exchange periodic expiry sweep failed: {}", failure.getMessage(), failure);
    }
  }

  private static SingleOutcome settleCandidateSafely(Database db, Expiring candidate, long nowSec) {
    try {
      SingleOutcome outcome =
          TradeModels.runImmediate(db, conn -> settleSingleExpired(conn, candidate.listingId(), nowSec));
      if (outcome.blockedAudit() != null) {
        recordAbnormalPriceBlocked(db, outcome.blockedAudit());
      }
      return outcome;
    } catch (Exception failure) {
      log.warn(
          "Auction expiry settlement failed: listingId={} sellerId={} bidderId={} itemUid={} reason={}",
          candidate.listingId(), candidate.sellerId(), candidate.currentBidderId(),
          candidate.itemUid(), failure.getMessage(), failure);
      return SingleOutcome.NONE;
    }
  }

  private static SingleOutcome settleSingleExpired(Connection conn, long listingId, long nowSec)
      throws SQLException {
    Expiring listing = loadActiveExpiring(conn, listingId, nowSec);
    if (listing == null) {
      return SingleOutcome.NONE;
    }
    SingleOutcome result = listing.currentBidderId() == 0L
        ? settleUnbidExpired(conn, listing)
        : settleBidExpired(conn, listing, nowSec);
    AuctionHistory.requireStatus(conn, listingId, result.won() == 0 ? "EXPIRED" : "SOLD");
    return result;
  }

  private static SingleOutcome settleUnbidExpired(Connection conn, Expiring listing) throws SQLException {
    AuctionHistory.transition(conn, listing.listingId(), "EXPIRED");
    if (!characterExists(conn, listing.sellerId())) {
      discardEscrowMetadata(conn, listing.itemUid());
      log.warn("Auction expired listing orphan seller: listingId={} sellerId={} itemUid={}",
          listing.listingId(), listing.sellerId(), listing.itemUid());
      return SingleOutcome.NONE;
    }
    EscrowedItemSpec spec = loadListingSpec(conn, listing.listingId());
    EscrowedItemSpec mailSafe = resolveAuctionUidForMail(conn, listing.listingId(), spec);
    MailService.deliverEscrowedItem(
        conn, listing.sellerId(), "auction:expire:" + listing.listingId(), "拍卖到期退回",
        "您的拍卖物品已到期未售出，请及时领取。", 0, 0L, 0L, AUCTION_SENDER, "AUCTION", mailSafe);
    return new SingleOutcome(1, 0, 0L);
  }

  private static SingleOutcome settleBidExpired(Connection conn, Expiring listing, long nowSec)
      throws SQLException {
    boolean bidderActive = isCharacterActive(conn, listing.currentBidderId());
    boolean sellerExists = characterExists(conn, listing.sellerId());
    if (bidderActive) {
      return settleWonExpired(conn, listing, sellerExists, nowSec);
    }
    SingleOutcome outcome = expireBidListing(
        conn, listing, sellerExists, null,
        "拍卖因竞拍方状态异常流拍，已退回您的竞价金币。",
        "您的拍卖物品已到期未售出，请及时领取。",
        null);
    if (sellerExists) {
      log.warn("Auction expired orphan bidder reservation: listingId={} sellerId={} bidderId={} itemUid={} reservedBid={}",
          listing.listingId(), listing.sellerId(), listing.currentBidderId(),
          listing.itemUid(), listing.currentBid());
    } else {
      log.warn("Auction expired orphan seller and bidder: listingId={} sellerId={} bidderId={} itemUid={} reservedBid={}",
          listing.listingId(), listing.sellerId(), listing.currentBidderId(),
          listing.itemUid(), listing.currentBid());
    }
    return outcome;
  }

  private static SingleOutcome expireBidListing(
      Connection conn, Expiring listing, boolean sellerExists, EscrowedItemSpec preloadedSpec,
      String refundContent, String returnContent,
      P12MarketAudit.AbnormalPriceBlockedException blockedAudit) throws SQLException {
    AuctionHistory.transition(conn, listing.listingId(), "EXPIRED");
    AuctionHistory.closeBid(conn, listing.listingId(), listing.currentBidderId(), listing.currentBid(), "EXPIRED");
    settleExpiredBidReservation(conn, listing, refundContent);
    if (sellerExists) {
      EscrowedItemSpec spec = preloadedSpec != null
          ? preloadedSpec
          : loadListingSpec(conn, listing.listingId());
      EscrowedItemSpec mailSafe = resolveAuctionUidForMail(conn, listing.listingId(), spec);
      MailService.deliverEscrowedItem(
          conn, listing.sellerId(), "auction:expire:" + listing.listingId(), "拍卖到期退回",
          returnContent, 0, 0L, 0L, AUCTION_SENDER, "AUCTION", mailSafe);
      log.warn("Auction expired orphan bidder reservation: listingId={} sellerId={} bidderId={} itemUid={} reservedBid={}",
          listing.listingId(), listing.sellerId(), listing.currentBidderId(),
          mailSafe.itemUid(), listing.currentBid());
      return new SingleOutcome(1, 0, 0L, blockedAudit);
    }
    discardEscrowMetadata(conn, listing.itemUid());
    return new SingleOutcome(0, 0, 0L, blockedAudit);
  }

  private static void settleExpiredBidReservation(
      Connection conn, Expiring listing, String refundContent) throws SQLException {
    if (listing.currentBid() <= 0L) {
      return;
    }
    if (characterExists(conn, listing.currentBidderId())) {
      MailService.deliverCurrencyMail(
          conn, listing.currentBidderId(), "auction:bid-expire-refund:" + listing.listingId(),
          "拍卖流拍竞价退回", refundContent,
          Math.toIntExact(listing.currentBid()), 0L, 0L, AUCTION_SENDER, "AUCTION");
      return;
    }
    if (UnifiedGameLedgerRepository.enabled()) {
      var ledger = new UnifiedGameLedgerRepository(
          conn, 0x057B, "auction:orphan-bid:" + listing.listingId());
      ledger.forfeitToOrphanEscrow(
          "escrow:auction:bid:" + listing.listingId(), "GOLD", listing.currentBid());
    }
  }

  private static SingleOutcome settleWonExpired(
      Connection conn, Expiring listing, boolean sellerExists, long nowSec) throws SQLException {
    EscrowedItemSpec spec = loadListingSpec(conn, listing.listingId());
    P12MarketAudit.AbnormalPriceBlockedException blocked = checkAbnormalPriceHardBlock(
        conn, "AUCTION_BID_WIN", listing.listingId(), listing.sellerId(),
        listing.currentBidderId(), spec.itemId(), listing.currentBid(), spec.stackCount());
    if (blocked != null) {
      log.warn(
          "Auction won expiry hard-blocked by abnormal price: listingId={} sellerId={} bidderId={} itemId={} bid={} ref={} ratio={}",
          listing.listingId(), listing.sellerId(), listing.currentBidderId(),
          blocked.itemId(), listing.currentBid(), blocked.referencePrice(), blocked.deviationRatio());
      return expireBidListing(
          conn, listing, sellerExists, spec,
          "拍卖因成交价异常触发风控拦截流拍，已退回您的竞价金币。",
          "您的拍卖物品因成交价异常触发风控拦截已流拍，请及时领取。",
          blocked);
    }
    AuctionHistory.transition(conn, listing.listingId(), "SOLD");
    long fee = calculateFee(listing.currentBid(), listing.feeBps());
    long net = Math.subtractExact(listing.currentBid(), fee);
    AuctionHistory.closeBid(conn, listing.listingId(), listing.currentBidderId(), listing.currentBid(), "WON");
    EscrowedItemSpec mailSafe = resolveAuctionUidForMail(conn, listing.listingId(), spec);
    MailService.deliverEscrowedItem(
        conn, listing.currentBidderId(), "auction:win:" + listing.listingId(), "竞拍成功",
        "恭喜您赢得竞拍，请查收附件物品。", 0, 0L, 0L, AUCTION_SENDER, "AUCTION", mailSafe);
    if (sellerExists) {
      if (net > 0L) {
        MailService.deliverCurrencyMail(
            conn, listing.sellerId(), "auction:proceeds:" + listing.listingId(), "拍卖售出结算",
            "您的物品已成交，扣除手续费后收益已随信寄出。", Math.toIntExact(net), 0L, 0L, AUCTION_SENDER, "AUCTION");
      }
    } else {
      if (net > 0L && UnifiedGameLedgerRepository.enabled()) {
        var ledger = new UnifiedGameLedgerRepository(
            conn, 0x057B, "auction:orphan-proceeds:" + listing.listingId());
        ledger.forfeitToOrphanEscrow(
            "escrow:auction:proceeds:" + listing.listingId(), "GOLD", net);
      }
      log.warn("Auction sold orphan seller proceeds forfeited to orphan escrow: listingId={} sellerId={} bidderId={} itemUid={} netProceeds={} fee={}",
          listing.listingId(), listing.sellerId(), listing.currentBidderId(),
          listing.itemUid(), net, fee);
    }
    AuctionHistory.recordFee(conn, listing.listingId(), listing.currentBid(), fee, net, nowSec);
    P12MarketAudit.auditAuctionDealPrice(
        conn, "AUCTION_BID_WIN", listing.listingId(), listing.sellerId(),
        listing.currentBidderId(), spec.itemId(), listing.currentBid(), spec.stackCount(),
        nowSec, false);
    return new SingleOutcome(0, 1, fee);
  }
}

// 历史单位成交价与竞拍审计，只读最近二十笔；原阈值和频道语义不变。
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.Phase9Auction.Listing;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class AuctionPrices {
  private AuctionPrices() {}

  private static final Logger log = LoggerFactory.getLogger(AuctionPrices.class);
  private static final int PRICE_HISTORY_WINDOW = 20;

  static void recordAbnormalPriceBlocked(
      Database db, P12MarketAudit.AbnormalPriceBlockedException blocked) {
    P12MarketAudit.recordAuditEvent(
        db, "ABNORMAL_PRICE", blocked.channel(), blocked.refId(),
        blocked.sellerId(), blocked.buyerId(), blocked.itemId(),
        blocked.unitPrice(), blocked.referencePrice(), blocked.deviationRatio(), true,
        "hard-blocked by price deviation threshold");
  }

  private record PriceDeviation(long unitPrice, long referencePrice, double ratio) {}

  private static PriceDeviation inspectPriceDeviation(
      Connection conn, String itemId, long grossPrice, int stackCount) throws SQLException {
    if (itemId == null || itemId.isBlank() || grossPrice <= 0L
        || !TradeModels.tableExists(conn, "p12_market_deal_history")) {
      return null;
    }
    long referencePrice = queryReferenceUnitPrice(conn, itemId);
    if (referencePrice <= 0L) {
      return null;
    }
    long unitPrice = Math.max(1L, grossPrice / Math.max(1, stackCount));
    double ratio = Math.max(
        (double) unitPrice / (double) referencePrice,
        (double) referencePrice / (double) unitPrice);
    return new PriceDeviation(unitPrice, referencePrice, ratio);
  }

  static P12MarketAudit.AbnormalPriceBlockedException checkAbnormalPriceHardBlock(
      Connection conn, String channel, long refId, long sellerId, long buyerId,
      String itemId, long grossPrice, int stackCount) throws SQLException {
    PriceDeviation dev = inspectPriceDeviation(conn, itemId, grossPrice, stackCount);
    if (dev == null) {
      return null;
    }
    double blockThreshold = P12MarketAudit.hardBlockPriceRatio();
    if (blockThreshold > 0.0 && dev.ratio() >= blockThreshold) {
      log.warn(
          "[market-audit] event=ABNORMAL_PRICE_BLOCK channel={} refId={} item={} unit={} ref={} ratio={}",
          channel, refId, itemId, dev.unitPrice(), dev.referencePrice(), dev.ratio());
      return new P12MarketAudit.AbnormalPriceBlockedException(
          channel, refId, sellerId, buyerId, itemId,
          dev.unitPrice(), dev.referencePrice(), dev.ratio());
    }
    return null;
  }

  static void checkBidAbnormalPrice(
      Connection conn, Listing listing, long bidderId, long bidAmount, long nowSec)
      throws SQLException {
    PriceDeviation dev = inspectPriceDeviation(conn, listing.itemId(), bidAmount, listing.stackCount());
    if (dev == null) {
      return;
    }
    double blockThreshold = P12MarketAudit.hardBlockPriceRatio();
    if (blockThreshold > 0.0 && dev.ratio() >= blockThreshold) {
      log.warn(
          "[market-audit] event=ABNORMAL_PRICE_BLOCK channel=AUCTION_BID refId={} item={} unit={} ref={} ratio={}",
          listing.listingId(), listing.itemId(), dev.unitPrice(), dev.referencePrice(), dev.ratio());
      throw new P12MarketAudit.AbnormalPriceBlockedException(
          "AUCTION_BID", listing.listingId(), listing.sellerId(), bidderId,
          listing.itemId(), dev.unitPrice(), dev.referencePrice(), dev.ratio());
    }
    double warnThreshold = P12MarketAudit.abnormalPriceRatio();
    if (warnThreshold > 0.0 && dev.ratio() >= warnThreshold) {
      log.warn(
          "[market-audit] event=ABNORMAL_PRICE channel=AUCTION_BID refId={} item={} unit={} ref={} ratio={}",
          listing.listingId(), listing.itemId(), dev.unitPrice(), dev.referencePrice(), dev.ratio());
      P12MarketAudit.recordAuditEventInTx(
          conn, "ABNORMAL_PRICE", "AUCTION_BID", listing.listingId(),
          listing.sellerId(), bidderId, listing.itemId(),
          dev.unitPrice(), dev.referencePrice(), dev.ratio(),
          false, "price deviation exceeded warning threshold", nowSec);
    }
  }

  private static long queryReferenceUnitPrice(Connection conn, String itemId) throws SQLException {
    String sql =
        "SELECT AVG(unit_price) FROM ("
            + "SELECT unit_price FROM p12_market_deal_history WHERE item_id = ?"
            + " ORDER BY deal_id DESC LIMIT " + PRICE_HISTORY_WINDOW + ")";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next() || rs.getObject(1) == null) {
          return 0L;
        }
        return Math.max(0L, Math.round(rs.getDouble(1)));
      }
    }
  }
}

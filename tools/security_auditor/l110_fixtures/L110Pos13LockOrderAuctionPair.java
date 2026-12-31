package org.jfzr.l110.fixtures;

import java.sql.Connection;
import java.sql.PreparedStatement;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels;

/** 正样本 13：拍卖竞价与买断之间多表写序倒置（auction_bids <-> auction_listings）。 */
public final class L110Pos13LockOrderAuctionPair {
  public void bidFirst(Database db, long listingId, long bidderId, long amount) throws Exception {
    TradeModels.runImmediate(db, conn -> {
      try (PreparedStatement p1 = conn.prepareStatement(
          "INSERT INTO auction_bids(listing_id, bidder_id, bid_amount) VALUES(?,?,?)")) {
        p1.setLong(1, listingId);
        p1.setLong(2, bidderId);
        p1.setLong(3, amount);
        p1.executeUpdate();
      }
      try (PreparedStatement p2 = conn.prepareStatement(
          "UPDATE auction_listings SET current_bid=? WHERE listing_id=?")) {
        p2.setLong(1, amount);
        p2.setLong(2, listingId);
        p2.executeUpdate();
      }
      return null;
    });
  }

  public void buyoutFirst(Database db, long listingId) throws Exception {
    TradeModels.runImmediate(db, conn -> {
      try (PreparedStatement p1 = conn.prepareStatement(
          "UPDATE auction_listings SET status='SOLD' WHERE listing_id=?")) {
        p1.setLong(1, listingId);
        p1.executeUpdate();
      }
      try (PreparedStatement p2 = conn.prepareStatement(
          "UPDATE auction_bids SET status='WON' WHERE listing_id=?")) {
        p2.setLong(1, listingId);
        p2.executeUpdate();
      }
      return null;
    });
  }
}

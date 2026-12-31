package org.jfzr.l110.fixtures;

import java.sql.PreparedStatement;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels;

/** 正样本 05：跨两个独立 TradeModels.runImmediate 拆单结算拍卖与发信。 */
public final class L110Pos05SplitTxAuctionSettle {
  public void settleAuctionSplit(Database db, long listingId, long sellerId, long proceeds) throws Exception {
    TradeModels.runImmediate(db, conn -> {
      try (PreparedStatement ps = conn.prepareStatement(
          "UPDATE auction_listings SET status='SOLD' WHERE listing_id=? AND status='ACTIVE'")) {
        ps.setLong(1, listingId);
        return ps.executeUpdate();
      }
    });
    TradeModels.runImmediate(db, conn -> {
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT INTO character_mail(character_id, title, gold) VALUES(?, 'auction', ?)")) {
        ps.setLong(1, sellerId);
        ps.setLong(2, proceeds);
        return ps.executeUpdate();
      }
    });
  }
}

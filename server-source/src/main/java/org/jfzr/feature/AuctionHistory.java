// 【职责】同一拍卖事务内记录真实出价、结束状态与成交费用。
// 【上下游】Phase9Auction 在既有 SQLite 写事务内调用；不自行提交。
// 【不变量】一份活动出价对应一笔资金预留，手续费和挂牌状态必须确实写入。
// 【验证】故障注入只发生于新隔离夹具，正常报价及费率保持不变。
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.SQLException;
import static org.jfzr.feature.Phase9Endgame.exec;
import static org.jfzr.feature.Phase9Endgame.one;

final class AuctionHistory {
  private AuctionHistory() {}

  static void openBid(Connection conn, long listing, long bidder, long amount, long time)
      throws SQLException {
    String insert = "INSERT INTO auction_bids(listing_id,bidder_id,bid_amount,created_at,status)"
        + " VALUES(?,?,?,?,'ACTIVE')";
    String stored = "SELECT count(*) FROM auction_bids WHERE listing_id=? AND bidder_id=?"
        + " AND bid_amount=? AND created_at=? AND status='ACTIVE'";
    if (exec(conn, insert, listing, bidder, amount, time) != 1
        || one(conn, stored, listing, bidder, amount, time) != 1 || activeCount(conn, listing) != 1) {
      throw new SQLException("Auction active bid was not stored");
    }
  }

  static void closeBid(Connection conn, long listing, long bidder, long amount, String status)
      throws SQLException {
    String update = "UPDATE auction_bids SET status=? WHERE listing_id=? AND bidder_id=?"
        + " AND bid_amount=? AND status='ACTIVE'";
    String stored = "SELECT count(*) FROM auction_bids WHERE listing_id=? AND bidder_id=?"
        + " AND bid_amount=? AND status=?";
    if (exec(conn, update, status, listing, bidder, amount) != 1
        || one(conn, stored, listing, bidder, amount, status) != 1 || activeCount(conn, listing) != 0) {
      throw new SQLException("Auction bid ending was not stored");
    }
  }

  private static long activeCount(Connection conn, long listing) throws SQLException {
    return one(conn, "SELECT count(*) FROM auction_bids WHERE listing_id=? AND status='ACTIVE'", listing);
  }

  static void recordFee(Connection conn, long listing, long gross, long fee, long net, long time)
      throws SQLException {
    String insert = "INSERT INTO auction_fee_ledger(listing_id,gross_price,fee_amount,net_proceeds,settled_at)"
        + " VALUES(?,?,?,?,?)";
    String stored = "SELECT count(*) FROM auction_fee_ledger WHERE listing_id=? AND gross_price=?"
        + " AND fee_amount=? AND net_proceeds=? AND settled_at=?";
    if (exec(conn, insert, listing, gross, fee, net, time) != 1
        || one(conn, stored, listing, gross, fee, net, time) != 1) {
      throw new SQLException("Auction fee ledger was not stored");
    }
  }

  static void transition(Connection conn, long listing, String status) throws SQLException {
    String update = "UPDATE auction_listings SET status=? WHERE listing_id=? AND status='ACTIVE'";
    if (exec(conn, update, status, listing) != 1) {
      throw new SQLException("Auction expiry state was not stored");
    }
  }

  static void requireStatus(Connection conn, long listing, String status) throws SQLException {
    String sql = "SELECT count(*) FROM auction_listings WHERE listing_id=? AND status=?";
    if (one(conn, sql, listing, status) != 1) {
      throw new SQLException("Auction listing status was not stored");
    }
  }
}

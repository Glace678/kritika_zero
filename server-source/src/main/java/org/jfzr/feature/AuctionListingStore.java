// 【职责】集中玩家拍卖表布局、精确行投影和物品托管读取，不拥有事务。
// 【输入输出】Phase9Auction/AuctionMarket 的已打开连接 → 挂牌、物品与目录行。
// 【不变量】始终按完整字段顺序恢复，查询失败不伪造空挂牌或物品。
// 【修改指南】修改 SELECT 列序或字段时运行真实 SQLite 的普通拍卖及到期回归。
package org.jfzr.feature;

import java.sql.*;
import java.util.*;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.TradeModels.EscrowedItemSpec;
import org.jfzr.feature.Phase9Auction.Listing;

final class AuctionListingStore {
  private AuctionListingStore() {}

  record MarketMeta(String category, int level) {}

  static void ensureSchema(Connection conn) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS auction_listings ("
              + "listing_id INTEGER PRIMARY KEY AUTOINCREMENT, seller_id INTEGER NOT NULL,"
              + "item_uid INTEGER NOT NULL, origin_uid INTEGER NOT NULL, item_id TEXT NOT NULL,"
              + "item_row_id INTEGER NOT NULL, category TEXT NOT NULL, grade TEXT NOT NULL,"
              + "durability REAL NOT NULL, item_level INTEGER NOT NULL DEFAULT 0,"
              + "stack_count INTEGER NOT NULL CHECK(stack_count>0),"
              + "enhance_level INTEGER NOT NULL DEFAULT 0, option_choice TEXT,"
              + "tab INTEGER NOT NULL, origin_slot INTEGER NOT NULL,"
              + "buyout_price INTEGER NOT NULL CHECK(buyout_price>=0),"
              + "start_bid INTEGER NOT NULL DEFAULT 0 CHECK(start_bid>=0),"
              + "current_bid INTEGER NOT NULL DEFAULT 0 CHECK(current_bid>=0),"
              + "current_bidder_id INTEGER NOT NULL DEFAULT 0,"
              + "fee_bps INTEGER NOT NULL DEFAULT 500,"
              + "created_at INTEGER NOT NULL, expires_at INTEGER NOT NULL,"
              + "status TEXT NOT NULL CHECK(status IN ('ACTIVE','SOLD','CANCELLED','EXPIRED')),"
              + "CHECK(buyout_price>0 OR start_bid>0))");
      stmt.execute(
          "CREATE UNIQUE INDEX IF NOT EXISTS ux_auction_active_uid "
              + "ON auction_listings(item_uid) WHERE status='ACTIVE'");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS auction_bids ("
              + "bid_id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "listing_id INTEGER NOT NULL REFERENCES auction_listings(listing_id),"
              + "bidder_id INTEGER NOT NULL, bid_amount INTEGER NOT NULL CHECK(bid_amount>0),"
              + "created_at INTEGER NOT NULL,"
              + "status TEXT NOT NULL CHECK(status IN ('ACTIVE','OUTBID','WON','REFUNDED','EXPIRED')))");
      ensureAuctionBidsAllowsExpired(conn, stmt);
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS auction_fee_ledger ("
              + "listing_id INTEGER PRIMARY KEY REFERENCES auction_listings(listing_id),"
              + "gross_price INTEGER NOT NULL, fee_amount INTEGER NOT NULL,"
              + "net_proceeds INTEGER NOT NULL, settled_at INTEGER NOT NULL)");
    }
  }

  static final String LISTING_COLS =
      "listing_id,seller_id,item_uid,item_id,category,grade,item_level,stack_count,"
          + "enhance_level,tab,buyout_price,start_bid,current_bid,current_bidder_id,"
          + "fee_bps,created_at,expires_at,status";

  static Listing loadListing(Connection conn, long listingId) throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(
        "SELECT " + LISTING_COLS + " FROM auction_listings WHERE listing_id=?")) {
      stmt.setLong(1, listingId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Auction listing not found: " + listingId);
        }
        return mapListing(rows);
      }
    }
  }

  static EscrowedItemSpec loadListingSpec(Connection conn, long listingId) throws SQLException {
    String sql = "SELECT item_uid,origin_uid,item_id,item_row_id,grade,durability,stack_count,"
        + "enhance_level,option_choice,tab,origin_slot FROM auction_listings WHERE listing_id=?";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, listingId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new SQLException("Auction listing escrow missing: " + listingId);
        }
        return new EscrowedItemSpec(rows.getLong(1), rows.getLong(2), rows.getString(3),
            rows.getLong(4), rows.getString(5), rows.getDouble(6), rows.getInt(7),
            rows.getInt(8), rows.getString(9), rows.getInt(10), rows.getInt(11));
      }
    }
  }

  static MarketMeta readItemMarketMeta(Connection conn, long rowId, String itemId)
      throws SQLException {
    String sql = "SELECT COALESCE(MarketCategory,''),COALESCE(ItemLevel,0) "
        + "FROM ItemInfo WHERE row_id=? AND Id=? LIMIT 1";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, rowId);
      stmt.setString(2, itemId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown item definition: " + itemId);
        }
        return new MarketMeta(rows.getString(1), rows.getInt(2));
      }
    }
  }

  record Expiring(
      long listingId, long sellerId, long itemUid, long currentBidderId, long currentBid, int feeBps) {}

  // Close each cursor before settling rows in per-listing transactions, keeping at most 128 entries in memory.
  static List<Expiring> expiredAfter(Connection conn, long now, long afterId) throws SQLException {
    String sql = "SELECT listing_id,seller_id,item_uid,current_bidder_id,current_bid,fee_bps"
        + " FROM auction_listings"
        + " WHERE status='ACTIVE' AND expires_at<=? AND listing_id>? ORDER BY listing_id LIMIT 128";
    var page = new ArrayList<Expiring>();
    try (var query = conn.prepareStatement(sql)) {
      query.setLong(1, now);
      query.setLong(2, afterId);
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          page.add(new Expiring(rows.getLong(1), rows.getLong(2), rows.getLong(3),
              rows.getLong(4), rows.getLong(5), rows.getInt(6)));
        }
      }
    }
    return page;
  }

  static Expiring loadActiveExpiring(Connection conn, long listingId, long now) throws SQLException {
    String sql = "SELECT listing_id,seller_id,item_uid,current_bidder_id,current_bid,fee_bps"
        + " FROM auction_listings WHERE listing_id=? AND status='ACTIVE' AND expires_at<=?";
    try (var query = conn.prepareStatement(sql)) {
      query.setLong(1, listingId);
      query.setLong(2, now);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return new Expiring(rows.getLong(1), rows.getLong(2), rows.getLong(3),
            rows.getLong(4), rows.getLong(5), rows.getInt(6));
      }
    }
  }

  private static final String[] ESCROW_METADATA_TABLES = {
      "economy_escrow_enchants",
      "economy_escrow_pity",
      "economy_escrow_dye",
      "economy_escrow_instance_status",
      "economy_escrow_jewel_sockets",
      "economy_escrow_star_engrave",
      "economy_escrow_star_engrave_pieces",
      "economy_escrow_base_status"
  };

  /** Returns true only when the character row exists and is not soft-deleted. */
  static boolean isCharacterActive(Connection conn, long characterId) throws SQLException {
    if (characterId <= 0L) {
      return false;
    }
    try (var query = conn.prepareStatement(
        "SELECT 1 FROM game_character WHERE id=? AND delete_at IS NULL LIMIT 1")) {
      query.setLong(1, characterId);
      try (var rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  /** Returns true when the character row exists (including soft-deleted grace period), false if hard-deleted. */
  static boolean characterExists(Connection conn, long characterId) throws SQLException {
    if (characterId <= 0L) {
      return false;
    }
    try (var query = conn.prepareStatement("SELECT 1 FROM game_character WHERE id=? LIMIT 1")) {
      query.setLong(1, characterId);
      try (var rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  static void discardEscrowMetadata(Connection conn, long itemUid) throws SQLException {
    if (itemUid <= 0L) {
      return;
    }
    for (String table : ESCROW_METADATA_TABLES) {
      if (!TradeModels.tableExists(conn, table)) {
        continue;
      }
      try (PreparedStatement stmt =
          conn.prepareStatement("DELETE FROM " + table + " WHERE item_uid=?")) {
        stmt.setLong(1, itemUid);
        stmt.executeUpdate();
      }
    }
  }

  static boolean isSameAccount(Connection conn, long sellerId, long buyerId) throws SQLException {
    return P12MarketAudit.isSameAccount(conn, sellerId, buyerId);
  }
  private static void ensureAuctionBidsAllowsExpired(Connection conn, Statement stmt)
      throws SQLException {
    String ddl = null;
    try (ResultSet rows = stmt.executeQuery(
        "SELECT sql FROM sqlite_master WHERE type='table' AND name='auction_bids'")) {
      if (rows.next()) {
        ddl = rows.getString(1);
      }
    }
    if (ddl == null || ddl.contains("'EXPIRED'")) {
      return;
    }
    stmt.execute(
        "CREATE TABLE auction_bids_v2 ("
            + "bid_id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "listing_id INTEGER NOT NULL REFERENCES auction_listings(listing_id),"
            + "bidder_id INTEGER NOT NULL, bid_amount INTEGER NOT NULL CHECK(bid_amount>0),"
            + "created_at INTEGER NOT NULL,"
            + "status TEXT NOT NULL CHECK(status IN ('ACTIVE','OUTBID','WON','REFUNDED','EXPIRED')))");
    stmt.execute(
        "INSERT INTO auction_bids_v2(bid_id,listing_id,bidder_id,bid_amount,created_at,status) "
            + "SELECT bid_id,listing_id,bidder_id,bid_amount,created_at,status FROM auction_bids");
    stmt.execute("DROP TABLE auction_bids");
    stmt.execute("ALTER TABLE auction_bids_v2 RENAME TO auction_bids");
  }

  static List<Listing> queryListings(Connection conn, String sql, String prefix, int limit)
      throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      if (prefix.isEmpty()) {
        stmt.setInt(1, limit);
      } else {
        stmt.setString(1, prefix + "%");
        stmt.setInt(2, limit);
      }
      return readListings(stmt);
    }
  }

  static List<Listing> readListings(PreparedStatement stmt) throws SQLException {
    var out = new ArrayList<Listing>();
    try (ResultSet rows = stmt.executeQuery()) {
      while (rows.next()) {
        out.add(mapListing(rows));
      }
    }
    return List.copyOf(out);
  }

  static Listing mapListing(ResultSet row) throws SQLException {
    return new Listing(
        row.getLong(1), row.getLong(2), row.getLong(3), row.getString(4), row.getString(5),
        row.getString(6), row.getInt(7), row.getInt(8), row.getInt(9), row.getInt(10),
        row.getLong(11), row.getLong(12), row.getLong(13), row.getLong(14), row.getInt(15),
        row.getLong(16), row.getLong(17), row.getString(18));
  }
}

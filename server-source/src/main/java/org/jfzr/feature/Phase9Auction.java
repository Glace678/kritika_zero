// 【职责】玩家拍卖挂牌、竞价、买断、到期和退回的事务；费率与金币守恒在此定义。
// 【输入输出】业务入口提交 SQLite 托管物品与金币；查询资料由 AuctionListingStore 提供。
// 【不变量】同一竞买人的已付出价抵扣后续出价或买断，其他人的出价必须退还；整笔同时提交。
// 【修改指南】修改成交顺序时运行 PhaseDEconomyRegression 的普通拍卖及退款守恒回归。

package org.jfzr.feature;

import static org.jfzr.feature.Phase9Endgame.*;
import static org.jfzr.feature.AuctionListingStore.*;
import java.sql.*;
import java.util.*;
import org.jfzr.data.Database;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.TradeModels.EscrowedItemSpec;

/**
 * Full-category player auction exchange with atomic SQLite escrow, fee accounting,
 * bidding/buyout settlement, cancellation, and expired-listing mail returns via MailService.
 */
public final class Phase9Auction {
  public static final String AUCTION_ENABLED_PROP = "jfzr.p9.auction.enabled";
  public static final String AUCTION_FEE_BPS_PROP = "jfzr.p9.auction.feeBps";
  private static final int DEFAULT_FEE_BPS = 500;
  private static final int MAX_FEE_BPS = 5000;
  static final int MAX_ACTIVE_LISTINGS = 32;
  private static final String AUCTION_SENDER = "拍卖行";

  public record Listing(
      long listingId,
      long sellerId,
      long itemUid,
      String itemId,
      String category,
      String grade,
      int itemLevel,
      int stackCount,
      int enhanceLevel,
      int tab,
      long buyoutPrice,
      long startBid,
      long currentBid,
      long currentBidderId,
      int feeBps,
      long createdAt,
      long expiresAt,
      String status) {}

  public record Settlement(
      long listingId,
      long buyerId,
      long sellerId,
      long grossPrice,
      long fee,
      long netProceeds,
      long refundedBidderId,
      long refundedAmount,
      String status) {}

  public record ExpiryReport(int expiredReturned, int wonSettled, long totalFees) {}

  public static boolean isEnabled() {
    return Boolean.parseBoolean(System.getProperty(AUCTION_ENABLED_PROP, "true"));
  }

  public static int feeBps() {
    int raw = Integer.getInteger(AUCTION_FEE_BPS_PROP, DEFAULT_FEE_BPS);
    return Math.max(0, Math.min(MAX_FEE_BPS, raw));
  }

  public static long calculateFee(long gross, int bps) {
    if (gross <= 0L || bps <= 0) {
      return 0L;
    }
    int safeBps = Math.min(MAX_FEE_BPS, bps);
    return (gross / 10_000L) * safeBps + (gross % 10_000L) * safeBps / 10_000L;
  }

  static void requireEnabled() {
    if (!isEnabled()) {
      throw new IllegalStateException("Auction house is disabled");
    }
  }
  record Product(
      long id,
      String seller,
      String category,
      String item,
      int level,
      int grade,
      long price,
      int stock,
      long expires) {}

  record View(
      List<Product> rows,
      int pages,
      long id,
      int contracts,
      long price,
      int quantity,
      double mean,
      long minimum) {
    static View none() {
      return new View(List.of(), 0, 0, 0, 0, 0, 0, 0);
    }
  }

  private Phase9Auction() {}

  public static void installSchema(Database db) throws Exception {
    TradeModels.runImmediate(
        db,
        conn -> {
          ensureSchema(conn);
          return null;
        });
  }

  public static Listing listItem(
      Database db, long sellerId, int tab, int slotIndex, int count,
      long buyoutPrice, long startBid, int durationDays, long nowSec) throws Exception {
    requireEnabled();
    if (sellerId <= 0L || count <= 0 || buyoutPrice < 0L || startBid < 0L
        || (buyoutPrice == 0L && startBid == 0L)
        || (buyoutPrice > 0L && startBid >= buyoutPrice)
        || durationDays < 1 || durationDays > 7) {
      throw new IllegalArgumentException("Invalid auction listing parameters");
    }
    long duration = durationDays * 86_400L;
    return TradeModels.runImmediate(
        db,
        conn -> {
          ensureSchema(conn);
          long listingId = insertFullListing(
              conn, sellerId, tab, slotIndex, count, buyoutPrice, startBid, duration, nowSec);
          return loadListing(conn, listingId);
        });
  }

  static long insertFullListing(
      Connection conn, long sellerId, int tab, int slotIndex, int count,
      long buyoutPrice, long startBid, long durationSec, long nowSec) throws SQLException {
    // Both the actual bid and buyout paths represent accepted prices as signed 32-bit gold.
    if (buyoutPrice > Integer.MAX_VALUE || startBid > Integer.MAX_VALUE) {
      throw new IllegalArgumentException("Auction price exceeds the supported wallet amount");
    }
    long activeCount = one(
        conn, "SELECT count(*) FROM auction_listings WHERE seller_id=? AND status='ACTIVE'", sellerId);
    require(activeCount < MAX_ACTIVE_LISTINGS);
    EscrowedItemSpec spec =
        TradeModels.extractItemForEscrow(conn, sellerId, tab, slotIndex, count, 0L);
    var meta = readItemMarketMeta(conn, spec.itemRowId(), spec.itemId());
    require(!meta.category().isBlank() && !"NONE".equalsIgnoreCase(meta.category()));
    String sql =
        "INSERT INTO auction_listings(seller_id,item_uid,origin_uid,item_id,item_row_id,category,"
            + "grade,durability,item_level,stack_count,enhance_level,option_choice,tab,origin_slot,"
            + "buyout_price,start_bid,current_bid,current_bidder_id,fee_bps,created_at,expires_at,status) "
            + "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,0,0,?,?,?,'ACTIVE') RETURNING listing_id";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, sellerId);
      stmt.setLong(2, spec.itemUid());
      stmt.setLong(3, spec.originUid());
      stmt.setString(4, spec.itemId());
      stmt.setLong(5, spec.itemRowId());
      stmt.setString(6, meta.category());
      stmt.setString(7, spec.grade());
      stmt.setDouble(8, spec.durability());
      stmt.setInt(9, meta.level());
      stmt.setInt(10, spec.stackCount());
      stmt.setInt(11, spec.enhanceLevel());
      stmt.setString(12, spec.optionChoice());
      stmt.setInt(13, spec.tab());
      stmt.setInt(14, spec.originSlot());
      stmt.setLong(15, buyoutPrice);
      stmt.setLong(16, startBid);
      stmt.setInt(17, feeBps());
      stmt.setLong(18, nowSec);
      stmt.setLong(19, Math.addExact(nowSec, durationSec));
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new SQLException("Failed to create auction listing");
        }
        return rows.getLong(1);
      }
    }
  }

  public static Listing placeBid(
      Database db, long bidderId, long listingId, long bidAmount, long nowSec) throws Exception {
    requireEnabled();
    if (bidderId <= 0L || listingId <= 0L || bidAmount <= 0L || bidAmount > Integer.MAX_VALUE) {
      throw new IllegalArgumentException("Invalid auction bid");
    }
    return TradeModels.runImmediate(
        db, conn -> executeBid(conn, bidderId, listingId, bidAmount, nowSec));
  }

  private static Listing executeBid(
      Connection conn, long bidderId, long listingId, long bidAmount, long nowSec)
      throws SQLException {
    ensureSchema(conn);
    Listing listing = loadListing(conn, listingId);
    require("ACTIVE".equals(listing.status()) && nowSec < listing.expiresAt() && bidderId != listing.sellerId());
    require(listing.buyoutPrice() == 0L || bidAmount < listing.buyoutPrice());
    long minBid = listing.currentBid() > 0L
        ? Math.addExact(listing.currentBid(), 1L)
        : Math.max(1L, listing.startBid());
    require(bidAmount >= minBid);
    collectPrice(conn, listing, bidderId, bidAmount);
    if (listing.currentBidderId() > 0L && listing.currentBid() > 0L) {
      exec(conn, "UPDATE auction_bids SET status='OUTBID' WHERE listing_id=? AND status='ACTIVE'", listingId);
    }
    exec(conn,
        "INSERT INTO auction_bids(listing_id,bidder_id,bid_amount,created_at,status) VALUES(?,?,?,?,'ACTIVE')",
        listingId, bidderId, bidAmount, nowSec);
    require(exec(conn,
        "UPDATE auction_listings SET current_bid=?,current_bidder_id=? "
            + "WHERE listing_id=? AND status='ACTIVE' AND current_bid=?",
        bidAmount, bidderId, listingId, listing.currentBid()) == 1);
    return loadListing(conn, listingId);
  }

  /** Credits gold to wallet when within the 32-bit cap, otherwise delivers currency mail in-txn. */
  private static void creditGoldOrMail(
      Connection conn, long recipientId, long amount, String sourceKey, String title, String content)
      throws SQLException {
    if (amount <= 0L) {
      return;
    }
    long current = TradeModels.readCharacterCurrency(conn, recipientId, "gold");
    if (amount <= (long) Integer.MAX_VALUE - current) {
      TradeModels.adjustCharacterCurrency(conn, recipientId, "gold", amount);
      return;
    }
    MailService.deliverCurrencyMail(
        conn, recipientId, sourceKey, title, content, Math.toIntExact(amount), 0L, 0L,
        AUCTION_SENDER, "AUCTION");
  }

  /** The current high bidder already paid their reservation; another buyer pays the full price. */
  private static void collectPrice(Connection conn, Listing listing, long buyer, long price)
      throws SQLException {
    long previous = listing.currentBid();
    long holder = listing.currentBidderId();
    if (holder == buyer) {
      TradeModels.adjustCharacterCurrency(conn, buyer, "gold", -(price - previous));
      return;
    }
    TradeModels.adjustCharacterCurrency(conn, buyer, "gold", -price);
    if (holder > 0 && previous > 0) {
      creditGoldOrMail(
          conn, holder, previous, "auction:refund:" + listing.listingId() + ":" + previous,
          "拍卖竞价退回", "您的竞价已被超越，因钱包余额已达上限，退回金币已随信寄出。");
    }
  }

  public static Settlement buyout(Database db, long buyerId, long listingId, long nowSec)
      throws Exception {
    requireEnabled();
    if (buyerId <= 0L || listingId <= 0L) {
      throw new IllegalArgumentException("Invalid auction buyout");
    }
    return TradeModels.runImmediate(
        db, conn -> executeBuyout(conn, buyerId, listingId, nowSec));
  }

  static Settlement executeBuyout(
      Connection conn, long buyerId, long listingId, long nowSec) throws Exception {
    ensureSchema(conn);
    Listing listing = loadListing(conn, listingId);
    require("ACTIVE".equals(listing.status()) && nowSec < listing.expiresAt()
        && buyerId != listing.sellerId() && listing.buyoutPrice() > 0L
        && listing.buyoutPrice() <= Integer.MAX_VALUE);
    require(exec(conn,
        "UPDATE auction_listings SET status='SOLD' WHERE listing_id=? AND status='ACTIVE'",
        listingId) == 1);
    long fee = calculateFee(listing.buyoutPrice(), listing.feeBps());
    long net = Math.subtractExact(listing.buyoutPrice(), fee);
    collectPrice(conn, listing, buyerId, listing.buyoutPrice());
    creditGoldOrMail(
        conn, listing.sellerId(), net, "auction:buyout-proceeds:" + listingId,
        "拍卖售出结算", "您的物品已被一口价买断，因钱包余额已达上限，扣除手续费后收益已随信寄出。");
    boolean otherBidder = listing.currentBidderId() > 0L && listing.currentBidderId() != buyerId;
    if (listing.currentBid() > 0L) {
      String bidStatus = otherBidder ? "REFUNDED" : "WON";
      exec(conn, "UPDATE auction_bids SET status=? WHERE listing_id=? AND status='ACTIVE'",
          bidStatus, listingId);
    }
    EscrowedItemSpec spec = loadListingSpec(conn, listingId);
    TradeModels.insertRestoredItem(conn, buyerId, spec);
    exec(conn,
        "INSERT INTO auction_fee_ledger(listing_id,gross_price,fee_amount,net_proceeds,settled_at) VALUES(?,?,?,?,?)",
        listingId, listing.buyoutPrice(), fee, net, nowSec);
    long refundId = otherBidder ? listing.currentBidderId() : 0L;
    long refundAmount = otherBidder ? listing.currentBid() : 0L;
    return new Settlement(listingId, buyerId, listing.sellerId(), listing.buyoutPrice(),
        fee, net, refundId, refundAmount, "SOLD");
  }

  public static Listing cancelListing(Database db, long sellerId, long listingId, long nowSec)
      throws Exception {
    requireEnabled();
    if (sellerId <= 0L || listingId <= 0L) {
      throw new IllegalArgumentException("Invalid auction cancellation");
    }
    return TradeModels.runImmediate(db, conn -> executeCancel(conn, sellerId, listingId));
  }

  static Listing executeCancel(
      Connection conn, long sellerId, long listingId) throws Exception {
    ensureSchema(conn);
    Listing listing = loadListing(conn, listingId);
    require("ACTIVE".equals(listing.status()) && listing.sellerId() == sellerId
        && listing.currentBidderId() == 0L);
    require(exec(conn,
        "UPDATE auction_listings SET status='CANCELLED' WHERE listing_id=? AND status='ACTIVE' AND current_bidder_id=0",
        listingId) == 1);
    EscrowedItemSpec spec = loadListingSpec(conn, listingId);
    try {
      TradeModels.insertRestoredItem(conn, sellerId, spec);
    } catch (org.jfzr.data.dao.RewardInventory.Full bagFull) {
      MailService.deliverEscrowedItem(
          conn, sellerId, "auction:cancel:" + listingId, "拍卖取消退回",
          "背包已满，已将取消挂牌的物品退回至邮件。", 0, 0L, 0L, AUCTION_SENDER, "AUCTION", spec);
    }
    return loadListing(conn, listingId);
  }

  public static ExpiryReport settleExpiredListings(Database db, long nowSec) throws Exception {
    requireEnabled();
    return TradeModels.runImmediate(db, conn -> executeExpiry(conn, nowSec));
  }

  private static ExpiryReport executeExpiry(Connection conn, long nowSec) throws SQLException {
    ensureSchema(conn);
    long cursor = 0;
    int returned = 0;
    int won = 0;
    long fees = 0L;
    while (true) {
      var page = expiredAfter(conn, nowSec, cursor);
      if (page.isEmpty()) {
        return new ExpiryReport(returned, won, fees);
      }
      for (var listing : page) {
        cursor = listing.listingId();
        if (listing.currentBidderId() == 0L) {
          returned += returnExpired(conn, listing);
          continue;
        }
        long fee = settleWonExpired(conn, listing, nowSec);
        if (fee >= 0L) {
          won++;
          fees += fee;
        }
      }
    }
  }

  private static int returnExpired(Connection conn, Expiring listing) throws SQLException {
    String sql = "UPDATE auction_listings SET status='EXPIRED' WHERE listing_id=? AND status='ACTIVE'";
    if (exec(conn, sql, listing.listingId()) != 1) {
      return 0;
    }
    EscrowedItemSpec spec = loadListingSpec(conn, listing.listingId());
    MailService.deliverEscrowedItem(
        conn, listing.sellerId(), "auction:expire:" + listing.listingId(), "拍卖到期退回",
        "您的拍卖物品已到期未售出，请及时领取。", 0, 0L, 0L, AUCTION_SENDER, "AUCTION", spec);
    return 1;
  }

  private static long settleWonExpired(Connection conn, Expiring listing, long nowSec) throws SQLException {
    if (exec(conn, "UPDATE auction_listings SET status='SOLD' WHERE listing_id=? AND status='ACTIVE'",
        listing.listingId()) != 1) {
      return -1L;
    }
    long fee = calculateFee(listing.currentBid(), listing.feeBps());
    long net = Math.subtractExact(listing.currentBid(), fee);
    exec(conn, "UPDATE auction_bids SET status='WON' WHERE listing_id=? AND status='ACTIVE'", listing.listingId());
    EscrowedItemSpec spec = loadListingSpec(conn, listing.listingId());
    MailService.deliverEscrowedItem(
        conn, listing.currentBidderId(), "auction:win:" + listing.listingId(), "竞拍成功",
        "恭喜您赢得竞拍，请查收附件物品。", 0, 0L, 0L, AUCTION_SENDER, "AUCTION", spec);
    MailService.deliverCurrencyMail(
        conn, listing.sellerId(), "auction:proceeds:" + listing.listingId(), "拍卖售出结算",
        "您的物品已成交，扣除手续费后收益已随信寄出。", Math.toIntExact(net), 0L, 0L, AUCTION_SENDER, "AUCTION");
    exec(conn,
        "INSERT INTO auction_fee_ledger(listing_id,gross_price,fee_amount,net_proceeds,settled_at) VALUES(?,?,?,?,?)",
        listing.listingId(), listing.currentBid(), fee, net, nowSec);
    return fee;
  }

  public static Listing getListing(Database db, long listingId) throws Exception {
    try (Connection conn = db.open()) {
      ensureSchema(conn);
      return loadListing(conn, listingId);
    }
  }

  public static List<Listing> listActive(Database db, String categoryPrefix, int limit) throws Exception {
    int safeLimit = Math.max(1, Math.min(256, limit));
    String prefix = categoryPrefix == null ? "" : categoryPrefix.trim();
    try (Connection conn = db.open()) {
      ensureSchema(conn);
      String sql = "SELECT " + LISTING_COLS + " FROM auction_listings WHERE status='ACTIVE' "
          + (prefix.isEmpty() ? "" : "AND category LIKE ? ") + "ORDER BY listing_id LIMIT ?";
      return queryListings(conn, sql, prefix, safeLimit);
    }
  }

  public static List<Listing> listBySeller(Database db, long sellerId) throws Exception {
    try (Connection conn = db.open()) {
      ensureSchema(conn);
      String sql = "SELECT " + LISTING_COLS
          + " FROM auction_listings WHERE seller_id=? ORDER BY listing_id DESC LIMIT 64";
      try (PreparedStatement stmt = conn.prepareStatement(sql)) {
        stmt.setLong(1, sellerId);
        return readListings(stmt);
      }
    }
  }

}

// 【职责】玩家拍卖挂牌、竞价、买断、到期和退回的事务；费率与金币守恒在此定义。
// 【输入输出】业务入口提交 SQLite 托管物品与金币；查询资料由 AuctionListingStore 提供。
// 【不变量】同一竞买人的已付出价抵扣后续出价或买断，其他人的出价必须退还；整笔同时提交。
// 【修改指南】修改成交顺序时运行 PhaseDEconomyRegression 的普通拍卖及退款守恒回归。

package org.jfzr.feature;

import static org.jfzr.feature.Phase9Endgame.*;
import static org.jfzr.feature.AuctionListingStore.*;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import org.jfzr.data.Database;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.TradeModels.EscrowedItemSpec;
import org.jfzr.economy.zenith.AuctionEscrow;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Full-category player auction exchange with atomic SQLite escrow, fee accounting,
 * bidding/buyout settlement, cancellation, and expired-listing mail returns via MailService.
 */
public final class Phase9Auction {
  private static final Logger log = LoggerFactory.getLogger(Phase9Auction.class);
  public static final String AUCTION_ENABLED_PROP = "jfzr.p9.auction.enabled";
  public static final String AUCTION_FEE_BPS_PROP = "jfzr.p9.auction.feeBps";
  private static final int DEFAULT_FEE_BPS = 500;
  private static final int MAX_FEE_BPS = 5000;
  static final int MAX_ACTIVE_LISTINGS = 32;
  private static final int MATERIAL_EXPIRY_BATCH_LIMIT = 100;
  private static final int MATERIAL_EXPIRY_MAX_BATCHES = 200;
  private static final int PRICE_HISTORY_WINDOW = 20;
  private static final String AUCTION_SENDER = "拍卖行";
  private static final String[] ESCROW_METADATA_SNAPSHOT_TABLES = {
    "economy_escrow_enchants",
    "economy_escrow_pity",
    "economy_escrow_dye",
    "economy_escrow_instance_status",
    "economy_escrow_jewel_sockets",
    "economy_escrow_star_engrave",
    "economy_escrow_star_engrave_pieces",
    "economy_escrow_base_status",
    "economy_escrow_dice_reforge"
  };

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
    long q = gross / 10_000L;
    long r = gross % 10_000L;
    long remNum = r * safeBps;
    long fee = q * safeBps + (remNum + 9_999L) / 10_000L;
    return Math.min(gross, Math.max(1L, fee));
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
      long expires,
      int enhanceLevel,
      double durability,
      String optionChoice,
      Map<Integer, String> enchants) {
    Product {
      optionChoice = optionChoice == null ? "" : optionChoice;
      enchants = enchants == null ? Map.of() : Map.copyOf(enchants);
    }
  }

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

  static long countActiveListingsAcrossTables(Connection conn, long sellerId) throws SQLException {
    return countActiveListingsAcrossTables(conn, sellerId, Instant.now().getEpochSecond());
  }

  static long countActiveListingsAcrossTables(Connection conn, long sellerId, long nowSec)
      throws SQLException {
    long active = 0L;
    if (TradeModels.tableExists(conn, "auction_listings")) {
      active += one(
          conn,
          "SELECT count(*) FROM auction_listings WHERE seller_id=? AND status='ACTIVE' AND expires_at>?",
          sellerId, nowSec);
    }
    if (TradeModels.tableExists(conn, "p9_trades")) {
      active += one(
          conn,
          "SELECT count(*) FROM p9_trades WHERE owner=? AND qty>0 AND expires>?",
          sellerId, nowSec);
    }
    return active;
  }

  static long insertFullListing(
      Connection conn, long sellerId, int tab, int slotIndex, int count,
      long buyoutPrice, long startBid, long durationSec, long nowSec) throws SQLException {
    // Both the actual bid and buyout paths represent accepted prices as signed 32-bit gold.
    if (buyoutPrice > Integer.MAX_VALUE || startBid > Integer.MAX_VALUE) {
      throw new IllegalArgumentException("Auction price exceeds the supported wallet amount");
    }
    require(countActiveListingsAcrossTables(conn, sellerId, nowSec) < MAX_ACTIVE_LISTINGS);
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
    try {
      return TradeModels.runImmediate(
          db, conn -> executeBid(conn, bidderId, listingId, bidAmount, nowSec));
    } catch (P12MarketAudit.SameAccountTradeException blocked) {
      P12MarketAudit.recordAuditEvent(
          db, "SAME_ACCOUNT_BLOCK", blocked.channel(), blocked.refId(),
          blocked.sellerId(), blocked.buyerId(), "", 0L, 0L, 0.0, true,
          "same-account auction bid blocked");
      throw blocked;
    } catch (P12MarketAudit.AbnormalPriceBlockedException blocked) {
      recordAbnormalPriceBlocked(db, blocked);
      throw blocked;
    }
  }

  private static Listing executeBid(
      Connection conn, long bidderId, long listingId, long bidAmount, long nowSec)
      throws SQLException {
    ensureSchema(conn);
    Listing listing = loadListing(conn, listingId);
    require("ACTIVE".equals(listing.status()) && nowSec < listing.expiresAt());
    if (AuctionListingStore.isSameAccount(conn, listing.sellerId(), bidderId)) {
      P12MarketAudit.logSameAccountBlocked(conn, "AUCTION_BID", listing.sellerId(), bidderId, listingId);
      throw new P12MarketAudit.SameAccountTradeException(
          "AUCTION_BID", listingId, listing.sellerId(), bidderId);
    }
    require(listing.buyoutPrice() == 0L || bidAmount < listing.buyoutPrice());
    long minBid = listing.currentBid() > 0L
        ? Math.addExact(listing.currentBid(), 1L)
        : Math.max(1L, listing.startBid());
    require(bidAmount >= minBid);
    checkBidAbnormalPrice(conn, listing, bidderId, bidAmount, nowSec);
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
    try {
      Settlement settlement = TradeModels.runImmediate(
          db, conn -> executeBuyout(conn, buyerId, listingId, nowSec));
      P12MarketAudit.clearArbitrageCache(db);
      return settlement;
    } catch (P12MarketAudit.SameAccountTradeException blocked) {
      P12MarketAudit.recordAuditEvent(
          db, "SAME_ACCOUNT_BLOCK", blocked.channel(), blocked.refId(),
          blocked.sellerId(), blocked.buyerId(), "", 0L, 0L, 0.0, true,
          "same-account auction buyout blocked");
      throw blocked;
    } catch (P12MarketAudit.AbnormalPriceBlockedException blocked) {
      recordAbnormalPriceBlocked(db, blocked);
      throw blocked;
    }
  }

  private static void recordAbnormalPriceBlocked(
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

  private static P12MarketAudit.AbnormalPriceBlockedException checkAbnormalPriceHardBlock(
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

  private static void checkBidAbnormalPrice(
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

  static Settlement executeBuyout(
      Connection conn, long buyerId, long listingId, long nowSec) throws Exception {
    ensureSchema(conn);
    Listing listing = loadListing(conn, listingId);
    require("ACTIVE".equals(listing.status()) && nowSec < listing.expiresAt()
        && listing.buyoutPrice() > 0L
        && listing.buyoutPrice() <= Integer.MAX_VALUE);
    if (AuctionListingStore.isSameAccount(conn, listing.sellerId(), buyerId)) {
      P12MarketAudit.logSameAccountBlocked(conn, "AUCTION_BUYOUT", listing.sellerId(), buyerId, listingId);
      throw new P12MarketAudit.SameAccountTradeException(
          "AUCTION_BUYOUT", listingId, listing.sellerId(), buyerId);
    }
    P12MarketAudit.auditAuctionDealPrice(
        conn, "AUCTION_BUYOUT", listingId, listing.sellerId(), buyerId,
        listing.itemId(), listing.buyoutPrice(), listing.stackCount(), nowSec, true);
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
    EscrowedItemSpec resolved = resolveAuctionUid(conn, listingId, spec);
    TradeModels.insertRestoredItem(conn, buyerId, resolved);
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
    EscrowedItemSpec resolved = resolveAuctionUid(conn, listingId, spec);
    try {
      TradeModels.insertRestoredItem(conn, sellerId, resolved);
    } catch (org.jfzr.data.dao.RewardInventory.Full bagFull) {
      EscrowedItemSpec mailSafe = resolveAuctionUidForMail(conn, listingId, resolved);
      MailService.deliverEscrowedItem(
          conn, sellerId, "auction:cancel:" + listingId, "拍卖取消退回",
          "背包已满，已将取消挂牌的物品退回至邮件。", 0, 0L, 0L, AUCTION_SENDER, "AUCTION", mailSafe);
    }
    return loadListing(conn, listingId);
  }

  private static EscrowedItemSpec resolveAuctionUid(
      Connection conn, long listingId, EscrowedItemSpec spec) throws SQLException {
    EscrowedItemSpec resolved = TradeModels.reallocateUidIfColliding(conn, spec);
    if (resolved.itemUid() != spec.itemUid()) {
      int updated = exec(
          conn,
          "UPDATE auction_listings SET item_uid=? WHERE listing_id=?",
          resolved.itemUid(), listingId);
      if (updated != 1) {
        throw new IllegalStateException("Failed to reallocate colliding auction UID: " + listingId);
      }
      log.warn(
          "Reallocated colliding auction listing UID: listingId={} oldUid={} newUid={}",
          listingId, spec.itemUid(), resolved.itemUid());
    }
    return resolved;
  }

  private static EscrowedItemSpec resolveAuctionUidForMail(
      Connection conn, long listingId, EscrowedItemSpec spec) throws SQLException {
    if (!TradeModels.mailHasHeldUid(conn, spec.itemUid())) {
      return spec;
    }
    long nextUid;
    do {
      nextUid = TradeModels.allocateSplitUid(conn);
    } while (isUidOccupiedForMail(conn, nextUid));
    rekeyEscrowMetadata(conn, spec.itemUid(), nextUid);
    int updated = exec(
        conn,
        "UPDATE auction_listings SET item_uid=? WHERE listing_id=?",
        nextUid, listingId);
    if (updated != 1) {
      throw new IllegalStateException("Failed to reallocate colliding auction mail UID: " + listingId);
    }
    log.warn(
        "Reallocated colliding auction mail UID: listingId={} oldUid={} newUid={}",
        listingId, spec.itemUid(), nextUid);
    return new EscrowedItemSpec(
        nextUid, spec.originUid(), spec.itemId(), spec.itemRowId(), spec.grade(),
        spec.durability(), spec.stackCount(), spec.enhanceLevel(), spec.optionChoice(),
        spec.tab(), spec.originSlot());
  }

  private static boolean isUidOccupiedForMail(Connection conn, long uid) throws SQLException {
    return TradeModels.inventoryHasUid(conn, uid)
        || TradeModels.mailHasHeldUid(conn, uid)
        || tableHasUid(conn, "trade_escrow_items",
            "SELECT 1 FROM trade_escrow_items WHERE item_uid=? AND state='HELD' LIMIT 1", uid)
        || tableHasUid(conn, "auction_listings",
            "SELECT 1 FROM auction_listings WHERE item_uid=? AND status='ACTIVE' LIMIT 1", uid)
        || hasEscrowMetadataSnapshot(conn, uid);
  }

  private static boolean hasEscrowMetadataSnapshot(Connection conn, long uid) throws SQLException {
    for (String table : ESCROW_METADATA_SNAPSHOT_TABLES) {
      if (tableHasUid(conn, table, "SELECT 1 FROM " + table + " WHERE item_uid=? LIMIT 1", uid)) {
        return true;
      }
    }
    return false;
  }

  private static void rekeyEscrowMetadata(Connection conn, long oldUid, long newUid)
      throws SQLException {
    for (String table : ESCROW_METADATA_SNAPSHOT_TABLES) {
      if (TradeModels.tableExists(conn, table)) {
        exec(conn, "UPDATE " + table + " SET item_uid=? WHERE item_uid=?", newUid, oldUid);
      }
    }
  }

  private static boolean tableHasUid(Connection conn, String table, String sql, long uid)
      throws SQLException {
    if (!TradeModels.tableExists(conn, table)) {
      return false;
    }
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, uid);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }

  private record SingleOutcome(
      int returned, int won, long fee, P12MarketAudit.AbnormalPriceBlockedException blockedAudit) {
    static final SingleOutcome NONE = new SingleOutcome(0, 0, 0L, null);

    SingleOutcome(int returned, int won, long fee) {
      this(returned, won, fee, null);
    }
  }

  public static ExpiryReport settleExpiredListings(Database db, long nowSec) throws Exception {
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
        returned += drainExpiredMaterialEscrow(db, nowSec);
        returned += drainExpiredLegacyTrades(db, nowSec);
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

  private record LegacyExpired(long oid, long owner, String item, int qty) {}

  private static int drainExpiredMaterialEscrow(Database db, long nowSec) throws SQLException {
    int totalReturned = 0;
    for (int batch = 0; batch < MATERIAL_EXPIRY_MAX_BATCHES; batch++) {
      int batchReturned = AuctionEscrow.expireListings(db, nowSec, MATERIAL_EXPIRY_BATCH_LIMIT);
      totalReturned += batchReturned;
      if (batchReturned < MATERIAL_EXPIRY_BATCH_LIMIT) {
        break;
      }
    }
    return totalReturned;
  }

  private static int drainExpiredLegacyTrades(Database db, long nowSec) throws SQLException {
    int totalReturned = 0;
    long afterOid = 0L;
    for (int batch = 0; batch < MATERIAL_EXPIRY_MAX_BATCHES; batch++) {
      List<Long> oids = loadExpiredLegacyOids(db, nowSec, afterOid, MATERIAL_EXPIRY_BATCH_LIMIT);
      if (oids.isEmpty()) {
        break;
      }
      for (long oid : oids) {
        afterOid = oid;
        totalReturned += settleLegacyCandidateSafely(db, oid, nowSec);
      }
      if (oids.size() < MATERIAL_EXPIRY_BATCH_LIMIT) {
        break;
      }
    }
    return totalReturned;
  }

  private static List<Long> loadExpiredLegacyOids(
      Database db, long nowSec, long afterOid, int limit) throws SQLException {
    try (Connection readConn = db.open()) {
      if (!TradeModels.tableExists(readConn, "p9_trades")) {
        return List.of();
      }
      boolean hasEscrow = TradeModels.tableExists(readConn, "economy_auction_escrow");
      String sql = hasEscrow
          ? "SELECT t.oid FROM p9_trades t WHERE t.qty>0 AND t.expires<=? AND t.oid>? "
              + "AND NOT EXISTS (SELECT 1 FROM economy_auction_escrow e WHERE e.oid=t.oid) "
              + "ORDER BY t.oid LIMIT ?"
          : "SELECT t.oid FROM p9_trades t WHERE t.qty>0 AND t.expires<=? AND t.oid>? "
              + "ORDER BY t.oid LIMIT ?";
      var oids = new ArrayList<Long>();
      try (PreparedStatement ps = readConn.prepareStatement(sql)) {
        ps.setLong(1, nowSec);
        ps.setLong(2, afterOid);
        ps.setInt(3, limit);
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            oids.add(rs.getLong(1));
          }
        }
      }
      return oids;
    }
  }

  private static int settleLegacyCandidateSafely(Database db, long oid, long nowSec) {
    try {
      return TradeModels.runImmediate(db, conn -> settleSingleLegacyExpired(conn, oid, nowSec));
    } catch (Exception failure) {
      log.warn("Legacy p9_trades expiry settlement failed: oid={} reason={}",
          oid, failure.getMessage(), failure);
      return 0;
    }
  }

  private static int settleSingleLegacyExpired(Connection conn, long oid, long nowSec)
      throws Exception {
    LegacyExpired row = loadExpiredLegacyRow(conn, oid, nowSec);
    if (row == null) {
      return 0;
    }
    int deleted = exec(
        conn,
        "DELETE FROM p9_trades WHERE oid=? AND owner=? AND qty=? AND expires<=?",
        row.oid(), row.owner(), row.qty(), nowSec);
    if (deleted != 1) {
      return 0;
    }
    if (!characterExists(conn, row.owner())) {
      log.warn("Legacy p9_trades expired for missing seller: oid={} owner={} item={} qty={}",
          row.oid(), row.owner(), row.item(), row.qty());
      return 0;
    }
    Phase9MarketActivities.deliverPurchasedItem(
        conn,
        row.owner(),
        "auction:legacy-expire:" + row.oid(),
        row.item(),
        row.qty(),
        "拍卖到期退回",
        "您的拍卖物品已到期未售出，请及时领取。");
    return 1;
  }

  private static LegacyExpired loadExpiredLegacyRow(Connection conn, long oid, long nowSec)
      throws SQLException {
    boolean hasEscrow = TradeModels.tableExists(conn, "economy_auction_escrow");
    String sql = hasEscrow
        ? "SELECT t.owner,t.item,t.qty FROM p9_trades t WHERE t.oid=? AND t.qty>0 AND t.expires<=? "
            + "AND NOT EXISTS (SELECT 1 FROM economy_auction_escrow e WHERE e.oid=t.oid)"
        : "SELECT t.owner,t.item,t.qty FROM p9_trades t WHERE t.oid=? AND t.qty>0 AND t.expires<=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, oid);
      ps.setLong(2, nowSec);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new LegacyExpired(oid, rs.getLong(1), rs.getString(2), rs.getInt(3));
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
    if (listing.currentBidderId() == 0L) {
      return settleUnbidExpired(conn, listing);
    }
    return settleBidExpired(conn, listing, nowSec);
  }

  private static SingleOutcome settleUnbidExpired(Connection conn, Expiring listing) throws SQLException {
    if (exec(conn, "UPDATE auction_listings SET status='EXPIRED' WHERE listing_id=? AND status='ACTIVE'",
        listing.listingId()) != 1) {
      return SingleOutcome.NONE;
    }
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
    if (exec(conn, "UPDATE auction_listings SET status='EXPIRED' WHERE listing_id=? AND status='ACTIVE'",
        listing.listingId()) != 1) {
      return SingleOutcome.NONE;
    }
    exec(conn, "UPDATE auction_bids SET status='EXPIRED' WHERE listing_id=? AND status='ACTIVE'",
        listing.listingId());
    settleExpiredBidReservation(conn, listing, refundContent);
    if (sellerExists) {
      EscrowedItemSpec spec = preloadedSpec != null
          ? preloadedSpec
          : loadListingSpec(conn, listing.listingId());
      EscrowedItemSpec mailSafe = resolveAuctionUidForMail(conn, listing.listingId(), spec);
      MailService.deliverEscrowedItem(
          conn, listing.sellerId(), "auction:expire:" + listing.listingId(), "拍卖到期退回",
          returnContent, 0, 0L, 0L, AUCTION_SENDER, "AUCTION", mailSafe);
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
    if (exec(conn, "UPDATE auction_listings SET status='SOLD' WHERE listing_id=? AND status='ACTIVE'",
        listing.listingId()) != 1) {
      return SingleOutcome.NONE;
    }
    long fee = calculateFee(listing.currentBid(), listing.feeBps());
    long net = Math.subtractExact(listing.currentBid(), fee);
    exec(conn, "UPDATE auction_bids SET status='WON' WHERE listing_id=? AND status='ACTIVE'", listing.listingId());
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
    exec(conn,
        "INSERT INTO auction_fee_ledger(listing_id,gross_price,fee_amount,net_proceeds,settled_at) VALUES(?,?,?,?,?)",
        listing.listingId(), listing.currentBid(), fee, net, nowSec);
    P12MarketAudit.auditAuctionDealPrice(
        conn, "AUCTION_BID_WIN", listing.listingId(), listing.sellerId(),
        listing.currentBidderId(), spec.itemId(), listing.currentBid(), spec.stackCount(),
        nowSec, false);
    return new SingleOutcome(0, 1, fee);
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

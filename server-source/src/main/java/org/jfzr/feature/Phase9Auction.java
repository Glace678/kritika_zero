/* 【模块职责】对照真实材料目录完成挂牌和查询，委托单账本处理玩家拍卖托管。
 * 【上游入口与下游输出】由 Phase9Expansion.trade 接收 0x7373、0x9E6C、0x3356；返回玩家订单结果。
 * 【线程模型与不变量】使用原 P9 写连接；完整库存模式不再把已售材料记入影子货物表。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增材料资格时复测 ZenithLedgerRegression 以及 Phase9RoundTwoRegression。
 */

package org.jfzr.feature;

import static org.jfzr.feature.Phase9Endgame.*;
import java.sql.*;
import java.util.*;
import org.jfzr.data.Database;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.TradeModels.EscrowedItemSpec;
import org.jfzr.protocol.Phase9Wire.Request;
import org.jfzr.economy.zenith.AuctionEscrow;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.util.InventoryTabIndex;

/**
 * Full-category player auction exchange with atomic SQLite escrow, fee accounting,
 * bidding/buyout settlement, cancellation, and expired-listing mail returns via MailService.
 */
public final class Phase9Auction {
  public static final String AUCTION_ENABLED_PROP = "jfzr.p9.auction.enabled";
  public static final String AUCTION_FEE_BPS_PROP = "jfzr.p9.auction.feeBps";
  private static final int DEFAULT_FEE_BPS = 500;
  private static final int MAX_FEE_BPS = 5000;
  private static final int MAX_ACTIVE_LISTINGS = 32;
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
    return Math.min(gross, Math.multiplyExact(gross, safeBps) / 10_000L);
  }

  private static void requireEnabled() {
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

  private final Phase9Endgame game;
  private final long owner, now;

  Phase9Auction(Phase9Endgame game) {
    this.game = game;
    owner = game.who;
    now = game.now();
  }

  private record Entry(String item, int qty, long row, int tab, int enhance, String option) {}

  private Entry entry(Connection connection, int tab, int slot) throws SQLException {
    require(tab >= 0 && tab <= 16 && slot >= 0 && slot < 4096);
    String sql =
        "SELECT v.item_id,v.stack_count,v.id,v.tab,COALESCE(v.enhance_level,0),"
            + "v.option_choice,i.BindType,i.InventoryTab,COALESCE(i.MarketCategory,'') "
            + "FROM character_inventory v JOIN ItemInfo i ON i.Id=v.item_id "
            + "WHERE v.character_id=? AND v.tab=? AND v.slot_index=? AND v.equipped=0 "
            + "AND v.stack_count>0 AND v.expire_time IS NULL "
            + "ORDER BY i.row_id LIMIT 2";
    try (var statement = connection.prepareStatement(sql)) {
      statement.setLong(1, owner);
      statement.setInt(2, tab);
      statement.setInt(3, slot);
      try (var rows = statement.executeQuery()) {
        require(rows.next());
        String bind = rows.getString(7);
        String invTab = rows.getString(8);
        String cat = rows.getString(9);
        require(TradeModels.isTradable(bind, invTab) && !cat.isBlank() && !"NONE".equalsIgnoreCase(cat));
        return new Entry(
            rows.getString(1), rows.getInt(2), rows.getLong(3),
            rows.getInt(4), rows.getInt(5), rows.getString(6));
      }
    }
  }

  static boolean usesStock(Connection connection) throws SQLException {
    return AuctionEscrow.useStock(connection);
  }

  int stockTrade(Connection connection, Request request) throws Exception {
    requireEnabled();
    try {
      int opcode = request.shape().opcode();
      if (opcode == 0x7373) {
        return register(connection, request);
      }
      long oid = request.oid(0);
      require(oid < 0 && oid != Long.MIN_VALUE && (opcode == 0x9E6C || opcode == 0x3356));
      boolean cancel = opcode == 0x9E6C;
      return AuctionEscrow.settle(connection, owner, -oid, cancel ? 0 : request.i(1), now, cancel);
    } catch (BusinessRejectionException rejected) {
      throw new IllegalArgumentException("Auction settlement refused", rejected);
    }
  }

  int register(Connection connection, Request request) throws Exception {
    requireEnabled();
    int n = request.i(5), period = request.i(4);
    long price = request.oid(3);
    require(n > 0 && n <= 12 && price >= 1 && price <= 1_000_000 && period >= 0 && period < 3);
    var currentEntry = entry(connection, request.i(1), request.i(2));
    require(
        currentEntry.qty() >= n
            && one(connection, "SELECT count(*) FROM p9_trades WHERE owner=? AND qty>0", owner)
                < MAX_ACTIVE_LISTINGS);
    long duration = new long[] {86400, 172800, 259200}[period];
    boolean legacyMaterial = currentEntry.tab() == InventoryTabIndex.of("MATERIAL_TAB")
        && currentEntry.item().startsWith("Material_")
        && currentEntry.enhance() == 0
        && currentEntry.option() == null;
    if (usesStock(connection) && legacyMaterial) {
      return AuctionEscrow.register(
          connection, owner, currentEntry.row(), n, price, Math.addExact(now, duration));
    }
    if (!legacyMaterial) {
      ensureSchema(connection);
      insertFullListing(connection, owner, currentEntry.tab(), request.i(2), n, price, 0L, duration, now);
      return 1;
    }
    deductLegacyRow(connection, currentEntry, n);
    return exec(
        connection,
        "INSERT INTO p9_trades(owner,item,qty,price,expires) VALUES(?,?,?,?,?)",
        owner, currentEntry.item(), n, price, now + duration);
  }

  private void deductLegacyRow(Connection connection, Entry currentEntry, int n) throws SQLException {
    if (n == currentEntry.qty()) {
      require(exec(connection,
          "DELETE FROM character_inventory WHERE id=? AND character_id=? AND stack_count=?",
          currentEntry.row(), owner, currentEntry.qty()) == 1);
      return;
    }
    require(exec(connection,
        "UPDATE character_inventory SET stack_count=stack_count-? WHERE id=? AND character_id=? AND stack_count=?",
        n, currentEntry.row(), owner, currentEntry.qty()) == 1);
  }

  private List<Product> products(Connection connection, boolean mine) throws SQLException {
    String sql =
        "WITH offers AS (SELECT -t.oid AS id,g.name AS seller,t.item,t.price,t.qty AS stock,t.expires"
            + " FROM p9_trades t JOIN game_character g ON t.owner=g.id"
            + " WHERE (?=1 AND t.owner=?) OR (?=0 AND t.expires>?)"
            + " UNION ALL SELECT oid,'P9',item,price,stock,(epoch+1)*1800 FROM p9_market WHERE epoch=? AND ?=0)"
            + " SELECT o.id,o.seller,o.item,o.price,o.stock,o.expires,coalesce(i.MarketCategory,''),coalesce(i.ItemLevel,0),i.Grade"
            + " FROM offers o JOIN ItemInfo i ON i.rowid=(SELECT min(rowid) FROM ItemInfo WHERE Id=o.item)"
            + " WHERE o.stock>0 ORDER BY o.id LIMIT 256";
    var out = new ArrayList<Product>();
    try (var statement = connection.prepareStatement(sql)) {
      int own = mine ? 1 : 0;
      statement.setInt(1, own);
      statement.setLong(2, owner);
      statement.setInt(3, own);
      statement.setLong(4, now);
      statement.setLong(5, now / 1800);
      statement.setInt(6, own);
      try (var currentRows = statement.executeQuery()) {
        while (currentRows.next()) {
          int grade =
              List.of("LOW", "MIDDLE", "HIGH", "RARE", "LEGENDARY", "MYTH")
                  .indexOf(Objects.toString(currentRows.getString(9), "LOW"));
          out.add(
              new Product(
                  currentRows.getLong(1),
                  currentRows.getString(2),
                  currentRows.getString(7),
                  currentRows.getString(3),
                  currentRows.getInt(8),
                  Math.max(0, grade),
                  currentRows.getLong(4),
                  currentRows.getInt(5),
                  currentRows.getLong(6)));
        }
      }
    }
    appendFullAuctionProducts(connection, mine, out);
    return out;
  }

  private void appendFullAuctionProducts(Connection conn, boolean mine, List<Product> out)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "auction_listings")) {
      return;
    }
    String sql = "SELECT -1000000000 - a.listing_id, COALESCE(g.name,''), a.category, a.item_id,"
        + " a.item_level, a.grade, CASE WHEN a.buyout_price>0 THEN a.buyout_price ELSE a.start_bid END,"
        + " a.stack_count, a.expires_at FROM auction_listings a"
        + " JOIN game_character g ON g.id=a.seller_id WHERE a.status='ACTIVE'"
        + " AND ((?=1 AND a.seller_id=?) OR (?=0 AND a.expires_at>?)) ORDER BY a.listing_id LIMIT 128";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      int own = mine ? 1 : 0;
      stmt.setInt(1, own);
      stmt.setLong(2, owner);
      stmt.setInt(3, own);
      stmt.setLong(4, now);
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          int grade = List.of("LOW", "MIDDLE", "HIGH", "RARE", "LEGENDARY", "MYTH")
              .indexOf(Objects.toString(rows.getString(6), "LOW"));
          out.add(new Product(rows.getLong(1), rows.getString(2), rows.getString(3),
              rows.getString(4), rows.getInt(5), Math.max(0, grade),
              rows.getLong(7), rows.getInt(8), rows.getLong(9)));
        }
      }
    }
  }

  private static View stats(List<Product> all, String item, long id, long asking, int qty) {
    var prices =
        all.stream()
            .filter(inputProduct -> item.equals(inputProduct.item()))
            .mapToLong(Product::price)
            .summaryStatistics();
    return new View(
        List.of(),
        0,
        id,
        (int) prices.getCount(),
        asking,
        qty,
        prices.getAverage(),
        prices.getCount() > 0 ? prices.getMin() : 0);
  }

  private static boolean visible(Product inputProduct, Request request) {
    String term = request.text(8).trim().toLowerCase(Locale.ROOT);
    String key = inputProduct.item().toLowerCase(Locale.ROOT);
    return (request.text(2).isEmpty() || inputProduct.category().startsWith(request.text(2)))
        && (request.i(3) <= 0 || inputProduct.grade() == request.i(3))
        && (request.i(4) <= 0 || inputProduct.level() >= request.i(4))
        && (request.i(5) <= 0 || inputProduct.level() <= request.i(5))
        && (request.i(6) <= 0 && request.map(10).isEmpty())
        && (term.isEmpty() || (request.i(11) != 0 ? key.contains(term) : term.equals(key)));
  }

  private static View page(List<Product> list, int page, int size) {
    int pages = (list.size() + size - 1) / size;
    int start = Math.min(list.size(), size * (page - 1)), end = Math.min(list.size(), start + size);
    return new View(List.copyOf(list.subList(start, end)), pages, 0, 0, 0, 0, 0, 0);
  }

  View lookup(Request request) throws Exception {
    requireEnabled();
    int op = request.shape().opcode();
    if (op != 0x3894) {
      game.market();
    }

    return game.read(
        connection -> {
          if (op == 0x3894 && !hasOwnListings(connection)) {
            return View.none();
          }

          var all = products(connection, op == 0x3894);
          if (op == 0x3894) {
            return page(all, 1, 32);
          }
          if (op == 0xB1CA) {
            return productStatsById(all, request.i(0));
          }
          if (op == 0x5D37) {
            var currentEntry = entry(connection, request.i(0), request.i(1));
            return stats(all, currentEntry.item(), 0, 0, currentEntry.qty());
          }
          return filterAndSort(all, request);
        });
  }

  private boolean hasOwnListings(Connection connection) throws SQLException {
    if (one(connection, "SELECT count(*) FROM p9_trades WHERE owner=? AND qty>0", owner) > 0) {
      return true;
    }
    return TradeModels.tableExists(connection, "auction_listings")
        && one(connection, "SELECT count(*) FROM auction_listings WHERE seller_id=? AND status='ACTIVE'", owner) > 0;
  }

  private static View productStatsById(List<Product> all, int productId) {
    for (var currentProduct : all) {
      if (currentProduct.id() == productId) {
        return stats(
            all, currentProduct.item(), currentProduct.id(),
            currentProduct.price(), currentProduct.stock());
      }
    }
    throw new IllegalArgumentException("expired product");
  }

  private static View filterAndSort(List<Product> all, Request request) {
    int size = request.i(0), number = request.i(1);
    require(size >= 1 && size <= 24 && number >= 1 && number <= 4096
        && request.i(9) >= 0 && request.i(9) <= 3);
    all.removeIf(inputProduct -> !visible(inputProduct, request));
    Comparator<Product> sort = request.i(9) < 2
        ? Comparator.comparingLong(Product::price)
        : Comparator.comparingInt(Product::level);
    all.sort((request.i(9) % 2 == 1 ? sort.reversed() : sort).thenComparingLong(Product::id));
    return page(all, number, size);
  }

  public static void installSchema(Database db) throws Exception {
    TradeModels.runImmediate(
        db,
        conn -> {
          ensureSchema(conn);
          return null;
        });
  }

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
              + "status TEXT NOT NULL CHECK(status IN ('ACTIVE','OUTBID','WON','REFUNDED')))");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS auction_fee_ledger ("
              + "listing_id INTEGER PRIMARY KEY REFERENCES auction_listings(listing_id),"
              + "gross_price INTEGER NOT NULL, fee_amount INTEGER NOT NULL,"
              + "net_proceeds INTEGER NOT NULL, settled_at INTEGER NOT NULL)");
    }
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

  private static long insertFullListing(
      Connection conn, long sellerId, int tab, int slotIndex, int count,
      long buyoutPrice, long startBid, long durationSec, long nowSec) throws SQLException {
    long activeCount = one(
        conn, "SELECT count(*) FROM auction_listings WHERE seller_id=? AND status='ACTIVE'", sellerId);
    require(activeCount < MAX_ACTIVE_LISTINGS);
    EscrowedItemSpec spec =
        TradeModels.extractItemForEscrow(conn, sellerId, tab, slotIndex, count, 0L);
    String[] meta = readItemMarketMeta(conn, spec.itemRowId(), spec.itemId());
    require(!meta[0].isBlank() && !"NONE".equalsIgnoreCase(meta[0]));
    int level = Integer.parseInt(meta[1]);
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
      stmt.setString(6, meta[0]);
      stmt.setString(7, spec.grade());
      stmt.setDouble(8, spec.durability());
      stmt.setInt(9, level);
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
    if (bidderId <= 0L || listingId <= 0L || bidAmount <= 0L) {
      throw new IllegalArgumentException("Invalid auction bid");
    }
    return TradeModels.runImmediate(
        db, conn -> executeBid(conn, bidderId, listingId, bidAmount, nowSec));
  }

  private static Listing executeBid(
      Connection conn, long bidderId, long listingId, long bidAmount, long nowSec)
      throws SQLException {
    ensureSchema(conn);
    Listing l = loadListing(conn, listingId);
    require("ACTIVE".equals(l.status()) && nowSec < l.expiresAt() && bidderId != l.sellerId());
    require(l.buyoutPrice() == 0L || bidAmount < l.buyoutPrice());
    long minBid = l.currentBid() > 0L ? Math.addExact(l.currentBid(), 1L) : Math.max(1L, l.startBid());
    require(bidAmount >= minBid);
    TradeModels.adjustCharacterCurrency(conn, bidderId, "gold", -bidAmount);
    if (l.currentBidderId() > 0L && l.currentBid() > 0L) {
      TradeModels.adjustCharacterCurrency(conn, l.currentBidderId(), "gold", l.currentBid());
      exec(conn, "UPDATE auction_bids SET status='OUTBID' WHERE listing_id=? AND status='ACTIVE'", listingId);
    }
    exec(conn,
        "INSERT INTO auction_bids(listing_id,bidder_id,bid_amount,created_at,status) VALUES(?,?,?,?,'ACTIVE')",
        listingId, bidderId, bidAmount, nowSec);
    require(exec(conn,
        "UPDATE auction_listings SET current_bid=?,current_bidder_id=? "
            + "WHERE listing_id=? AND status='ACTIVE' AND current_bid=?",
        bidAmount, bidderId, listingId, l.currentBid()) == 1);
    return loadListing(conn, listingId);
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

  private static Settlement executeBuyout(
      Connection conn, long buyerId, long listingId, long nowSec) throws Exception {
    ensureSchema(conn);
    Listing l = loadListing(conn, listingId);
    require("ACTIVE".equals(l.status()) && nowSec < l.expiresAt()
        && buyerId != l.sellerId() && l.buyoutPrice() > 0L);
    require(exec(conn,
        "UPDATE auction_listings SET status='SOLD' WHERE listing_id=? AND status='ACTIVE'",
        listingId) == 1);
    long fee = calculateFee(l.buyoutPrice(), l.feeBps());
    long net = Math.subtractExact(l.buyoutPrice(), fee);
    TradeModels.adjustCharacterCurrency(conn, buyerId, "gold", -l.buyoutPrice());
    TradeModels.adjustCharacterCurrency(conn, l.sellerId(), "gold", net);
    long refundId = l.currentBidderId();
    long refundAmt = l.currentBid();
    if (refundId > 0L && refundAmt > 0L) {
      TradeModels.adjustCharacterCurrency(conn, refundId, "gold", refundAmt);
      exec(conn, "UPDATE auction_bids SET status='REFUNDED' WHERE listing_id=? AND status='ACTIVE'", listingId);
    }
    EscrowedItemSpec spec = loadListingSpec(conn, listingId);
    TradeModels.insertRestoredItem(conn, buyerId, spec);
    exec(conn,
        "INSERT INTO auction_fee_ledger(listing_id,gross_price,fee_amount,net_proceeds,settled_at) VALUES(?,?,?,?,?)",
        listingId, l.buyoutPrice(), fee, net, nowSec);
    return new Settlement(listingId, buyerId, l.sellerId(), l.buyoutPrice(), fee, net, refundId, refundAmt, "SOLD");
  }

  public static Listing cancelListing(Database db, long sellerId, long listingId, long nowSec)
      throws Exception {
    requireEnabled();
    if (sellerId <= 0L || listingId <= 0L) {
      throw new IllegalArgumentException("Invalid auction cancellation");
    }
    return TradeModels.runImmediate(
        db, conn -> executeCancel(conn, sellerId, listingId, nowSec));
  }

  private static Listing executeCancel(
      Connection conn, long sellerId, long listingId, long nowSec) throws Exception {
    ensureSchema(conn);
    Listing l = loadListing(conn, listingId);
    require("ACTIVE".equals(l.status()) && l.sellerId() == sellerId && l.currentBidderId() == 0L);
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
    var expired = new ArrayList<Listing>();
    try (PreparedStatement stmt = conn.prepareStatement(
        "SELECT " + LISTING_COLS + " FROM auction_listings WHERE status='ACTIVE' AND expires_at<=? ORDER BY listing_id")) {
      stmt.setLong(1, nowSec);
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          expired.add(mapListing(rows));
        }
      }
    }
    int returned = 0, won = 0;
    long fees = 0L;
    for (Listing l : expired) {
      if (l.currentBidderId() == 0L) {
        if (exec(conn, "UPDATE auction_listings SET status='EXPIRED' WHERE listing_id=? AND status='ACTIVE'",
            l.listingId()) != 1) continue;
        EscrowedItemSpec spec = loadListingSpec(conn, l.listingId());
        MailService.deliverEscrowedItem(
            conn, l.sellerId(), "auction:expire:" + l.listingId(), "拍卖到期退回",
            "您的拍卖物品已到期未售出，请及时领取。", 0, 0L, 0L, AUCTION_SENDER, "AUCTION", spec);
        returned++;
      } else {
        long fee = settleWonExpired(conn, l, nowSec);
        if (fee >= 0L) {
          won++;
          fees += fee;
        }
      }
    }
    return new ExpiryReport(returned, won, fees);
  }

  private static long settleWonExpired(Connection conn, Listing l, long nowSec) throws SQLException {
    if (exec(conn, "UPDATE auction_listings SET status='SOLD' WHERE listing_id=? AND status='ACTIVE'",
        l.listingId()) != 1) {
      return -1L;
    }
    long fee = calculateFee(l.currentBid(), l.feeBps());
    long net = Math.subtractExact(l.currentBid(), fee);
    exec(conn, "UPDATE auction_bids SET status='WON' WHERE listing_id=? AND status='ACTIVE'", l.listingId());
    EscrowedItemSpec spec = loadListingSpec(conn, l.listingId());
    MailService.deliverEscrowedItem(
        conn, l.currentBidderId(), "auction:win:" + l.listingId(), "竞拍成功",
        "恭喜您赢得竞拍，请查收附件物品。", 0, 0L, 0L, AUCTION_SENDER, "AUCTION", spec);
    MailService.deliverCurrencyMail(
        conn, l.sellerId(), "auction:proceeds:" + l.listingId(), "拍卖售出结算",
        "您的物品已成交，扣除手续费后收益已随信寄出。", (int) net, 0L, 0L, AUCTION_SENDER, "AUCTION");
    exec(conn,
        "INSERT INTO auction_fee_ledger(listing_id,gross_price,fee_amount,net_proceeds,settled_at) VALUES(?,?,?,?,?)",
        l.listingId(), l.currentBid(), fee, net, nowSec);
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
      var out = new ArrayList<Listing>();
      try (PreparedStatement stmt = conn.prepareStatement(
          "SELECT " + LISTING_COLS + " FROM auction_listings WHERE seller_id=? ORDER BY listing_id DESC LIMIT 64")) {
        stmt.setLong(1, sellerId);
        try (ResultSet rows = stmt.executeQuery()) {
          while (rows.next()) out.add(mapListing(rows));
        }
      }
      return List.copyOf(out);
    }
  }

  private static final String LISTING_COLS =
      "listing_id,seller_id,item_uid,item_id,category,grade,item_level,stack_count,"
          + "enhance_level,tab,buyout_price,start_bid,current_bid,current_bidder_id,"
          + "fee_bps,created_at,expires_at,status";

  private static Listing loadListing(Connection conn, long listingId) throws SQLException {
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

  private static EscrowedItemSpec loadListingSpec(Connection conn, long listingId) throws SQLException {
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

  private static String[] readItemMarketMeta(Connection conn, long rowId, String itemId)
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
        return new String[] {rows.getString(1), String.valueOf(rows.getInt(2))};
      }
    }
  }

  private static List<Listing> queryListings(Connection conn, String sql, String prefix, int limit)
      throws SQLException {
    var out = new ArrayList<Listing>();
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      if (prefix.isEmpty()) {
        stmt.setInt(1, limit);
      } else {
        stmt.setString(1, prefix + "%");
        stmt.setInt(2, limit);
      }
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          out.add(mapListing(rows));
        }
      }
    }
    return List.copyOf(out);
  }

  private static Listing mapListing(ResultSet row) throws SQLException {
    return new Listing(
        row.getLong(1), row.getLong(2), row.getLong(3), row.getString(4), row.getString(5),
        row.getString(6), row.getInt(7), row.getInt(8), row.getInt(9), row.getInt(10),
        row.getLong(11), row.getLong(12), row.getLong(13), row.getLong(14), row.getInt(15),
        row.getLong(16), row.getLong(17), row.getString(18));
  }
}

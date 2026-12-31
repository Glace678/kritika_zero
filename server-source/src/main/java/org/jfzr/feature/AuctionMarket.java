// 【职责】把在线市场请求转换成真实材料挂牌、库存扣减和按条件分页的商品视图。
// 【输入输出】Phase9Expansion/Phase9WireTown 的请求与事务连接 → 原有回包行。
// 【不变量】库存路径仍区分普通材料和完整物品；搜索不接管成交事务。
// 【修改指南】添加查询条件时复测原市场注册、分页和真实目录；结算规则在 Phase9Auction。
package org.jfzr.feature;

import static org.jfzr.feature.Phase9Endgame.*;
import static org.jfzr.feature.Phase9Auction.*;
import static org.jfzr.feature.AuctionListingStore.ensureSchema;
import java.sql.*;
import java.util.*;
import org.jfzr.economy.EnchantService;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.AuctionEscrow;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.protocol.Phase9Wire.Request;
import org.jfzr.util.InventoryTabIndex;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class AuctionMarket {
  private static final Logger LOG = LoggerFactory.getLogger(AuctionMarket.class);
  private static final String LEGACY_BUY_CHANNEL = "AUCTION_LEGACY_BUY";
  private static final String AUCTION_MAIL_SENDER = "拍卖行";
  // Full-gear rows already use this namespace in the ordinary market view.
  static final long FULL_LISTING_OFFSET = 1_000_000_000L;
  private final Phase9Endgame game;
  private final long owner, now;

  AuctionMarket(Phase9Endgame game) {
    this.game = game;
    owner = game.who;
    now = game.now();
  }

  private record Entry(String item, int qty, long row, int tab, int enhance, String option) {}

  private Entry entry(Connection connection, int tab, int slot) throws SQLException {
    require(tab >= 0 && tab <= 16 && slot >= 0 && slot < 4096);
    boolean hasIsBound = TradeModels.columnExists(connection, "character_inventory", "is_bound");
    String boundFilter = hasIsBound ? "AND COALESCE(v.is_bound, 0) = 0 " : "";
    String sql =
        "SELECT v.item_id,v.stack_count,v.id,v.tab,COALESCE(v.enhance_level,0),"
            + "v.option_choice,i.BindType,i.InventoryTab,COALESCE(i.MarketCategory,'') "
            + "FROM character_inventory v JOIN ItemInfo i ON i.Id=v.item_id "
            + "WHERE v.character_id=? AND v.tab=? AND v.slot_index=? AND v.equipped=0 "
            + "AND v.stack_count>0 AND v.expire_time IS NULL "
            + boundFilter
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

  /** Null means this visible identifier belongs to the original material exchange. */
  Integer settleDisplayedListing(Connection connection, Request request) throws Exception {
    int opcode = request.shape().opcode();
    if (opcode != 0x3356 && opcode != 0x9E6C) {
      return null;
    }
    long displayed = request.oid(0);
    if (displayed >= -FULL_LISTING_OFFSET || displayed == Long.MIN_VALUE
        || !TradeModels.tableExists(connection, "auction_listings")) {
      return null;
    }
    long id = -displayed - FULL_LISTING_OFFSET;
    if (one(connection, "SELECT count(*) FROM auction_listings WHERE listing_id=?", id) == 0) {
      return null;
    }
    // In an old database a material id may also have reached the reserved display range.
    require(one(connection, "SELECT count(*) FROM p9_trades WHERE oid=? AND qty>0", -displayed) == 0);
    var listing = AuctionListingStore.loadListing(connection, id);
    requireEnabled();
    if (opcode == 0x9E6C) {
      executeCancel(connection, owner, id);
      return listing.stackCount();
    }
    // Require an exact full-stack match so a single-unit click is never silently expanded.
    require(request.i(1) == listing.stackCount());
    try {
      executeBuyout(connection, owner, id, now);
    } catch (P12MarketAudit.SameAccountTradeException
        | P12MarketAudit.AbnormalPriceBlockedException
        | BusinessRejectionException blocked) {
      registerHardBlockAuditIfPresent(blocked);
      throw blocked;
    }
    return listing.stackCount();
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
    } catch (P12MarketAudit.SameAccountTradeException
        | P12MarketAudit.AbnormalPriceBlockedException blocked) {
      registerHardBlockAuditIfPresent(blocked);
      throw blocked;
    } catch (BusinessRejectionException rejected) {
      registerHardBlockAuditIfPresent(rejected);
      throw new IllegalArgumentException("Auction settlement refused", rejected);
    }
  }

  int settleLegacyTrade(Connection connection, Request request) throws Exception {
    requireEnabled();
    int opcode = request.shape().opcode();
    long rawOid = request.oid(0);
    require(rawOid < 0 && rawOid != Long.MIN_VALUE && (opcode == 0x9E6C || opcode == 0x3356));
    long oid = -rawOid;
    String item =
        Phase9Expansion.text(connection, "SELECT item FROM p9_trades WHERE oid=? AND qty>0", oid);
    long seller = one(connection, "SELECT owner FROM p9_trades WHERE oid=?", oid);
    if (opcode == 0x9E6C) {
      return settleLegacyCancel(connection, oid, seller, item);
    }
    return settleLegacyBuy(connection, oid, seller, item, request.i(1));
  }

  private int settleLegacyCancel(Connection connection, long oid, long seller, String item)
      throws Exception {
    require(seller == owner);
    int n = (int) one(connection, "SELECT qty FROM p9_trades WHERE oid=?", oid);
    require(n > 0);
    require(
        exec(connection, "DELETE FROM p9_trades WHERE oid=? AND owner=? AND qty=?", oid, owner, n)
            == 1);
    Phase9MarketActivities.deliverPurchasedItem(
        connection,
        owner,
        "auction:legacy-cancel:" + oid,
        item,
        n,
        "拍卖取消退回",
        "背包已满，已将取消挂牌的物品退回至邮件。");
    return n;
  }

  private int settleLegacyBuy(Connection connection, long oid, long seller, String item, int n)
      throws Exception {
    require(n > 0 && n <= 12);
    long unitPrice = one(connection, "SELECT price FROM p9_trades WHERE oid=?", oid);
    require(unitPrice > 0 && unitPrice <= Integer.MAX_VALUE / n);
    long cost = Math.multiplyExact(unitPrice, (long) n);
    auditLegacyBuy(connection, oid, seller, item, cost, n);
    require(seller != owner);
    int beforeQty = (int) one(connection, "SELECT qty FROM p9_trades WHERE oid=?", oid);
    require(
        exec(
                connection,
                "UPDATE p9_trades SET qty=qty-? WHERE oid=? AND qty>=? AND expires>?",
                n,
                oid,
                n,
                now)
            == 1);
    long fee = Phase9Auction.calculateFee(cost, Phase9Auction.feeBps());
    long net = Math.subtractExact(cost, fee);
    game.gold(connection, -cost);
    creditLegacySellerProceeds(connection, oid, beforeQty, n, seller, net);
    String sourceKey = "auction:legacy-buy:" + oid + ":" + beforeQty + ":" + n;
    Phase9MarketActivities.deliverPurchasedItem(
        connection,
        owner,
        sourceKey,
        item,
        n,
        "拍卖购买到货",
        "背包已满，您在拍卖行购买的物品已通过系统邮件寄出，请及时查收。");
    P12MarketAudit.clearAllArbitrageCache();
    return n;
  }

  private void auditLegacyBuy(
      Connection connection, long oid, long seller, String item, long cost, int n)
      throws SQLException {
    try {
      if (P12MarketAudit.isSameAccount(connection, seller, owner)) {
        P12MarketAudit.logSameAccountBlocked(connection, LEGACY_BUY_CHANNEL, seller, owner, oid);
        throw new P12MarketAudit.SameAccountTradeException(LEGACY_BUY_CHANNEL, oid, seller, owner);
      }
      P12MarketAudit.auditAuctionDealPrice(
          connection, LEGACY_BUY_CHANNEL, oid, seller, owner, item, cost, n, now, true);
    } catch (P12MarketAudit.SameAccountTradeException
        | P12MarketAudit.AbnormalPriceBlockedException
        | BusinessRejectionException blocked) {
      registerHardBlockAuditIfPresent(blocked);
      throw blocked;
    }
  }

  private void creditLegacySellerProceeds(
      Connection connection, long oid, int beforeQty, int n, long seller, long net)
      throws SQLException {
    if (net <= 0L) {
      return;
    }
    Long sellerGold = readLegacySellerGold(connection, seller);
    if (sellerGold == null) {
      if (UnifiedGameLedgerRepository.enabled()) {
        var ledger =
            new UnifiedGameLedgerRepository(
                connection, 0x3356, "auction:legacy-orphan-proceeds:" + oid + ":" + beforeQty + ":" + n);
        ledger.forfeitToOrphanEscrow(
            "escrow:auction:legacy-proceeds:" + oid + ":" + beforeQty + ":" + n, "GOLD", net);
      }
      LOG.warn(
          "Legacy auction sold for hard-deleted seller; proceeds forfeited: oid={} seller={} net={}",
          oid, seller, net);
      return;
    }
    if (!isSoftDeletedSeller(connection, seller) && net <= (long) Integer.MAX_VALUE - sellerGold) {
      require(
          exec(
                  connection,
                  "UPDATE game_character SET gold=gold+? WHERE id=? AND gold+?<=2147483647",
                  net,
                  seller,
                  net)
              == 1);
      return;
    }
    ensureLegacyMailDeliveryTable(connection);
    String mailKey = "auction:legacy-proceeds:" + oid + ":" + beforeQty + ":" + n;
    long mailId =
        MailService.deliverCurrencyMail(
            connection,
            seller,
            mailKey,
            "拍卖售出结算",
            "您的材料挂单已成交，因钱包余额已达上限，扣除手续费后收益已随信寄出。",
            Math.toIntExact(net),
            0L,
            0L,
            AUCTION_MAIL_SENDER,
            "AUCTION");
    require(mailId > 0L);
  }

  private static Long readLegacySellerGold(Connection connection, long seller) throws SQLException {
    try (var ps = connection.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
      ps.setLong(1, seller);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : null;
      }
    }
  }

  private static boolean isSoftDeletedSeller(Connection connection, long seller) throws SQLException {
    if (!TradeModels.columnExists(connection, "game_character", "delete_at")) {
      return false;
    }
    try (var ps =
        connection.prepareStatement(
            "SELECT 1 FROM game_character WHERE id=? AND delete_at IS NOT NULL LIMIT 1")) {
      ps.setLong(1, seller);
      try (var rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void ensureLegacyMailDeliveryTable(Connection connection) throws SQLException {
    try (Statement st = connection.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_mail_delivery("
              + "owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,"
              + "source_key TEXT NOT NULL,"
              + "mail_id INTEGER NOT NULL UNIQUE REFERENCES track2_mail(id) ON DELETE CASCADE,"
              + "PRIMARY KEY(owner,source_key))");
    }
  }

  private void registerHardBlockAuditIfPresent(Throwable failure) {
    Throwable root = unwrapAuditBlock(failure);
    if (root instanceof P12MarketAudit.SameAccountTradeException blocked) {
      WriteTxn.onRollback(
          conn ->
              P12MarketAudit.recordAuditEventInTx(
                  conn,
                  "SAME_ACCOUNT_BLOCK",
                  blocked.channel(),
                  blocked.refId(),
                  blocked.sellerId(),
                  blocked.buyerId(),
                  "",
                  0L,
                  0L,
                  0.0,
                  true,
                  "same-account online auction blocked",
                  System.currentTimeMillis()));
    } else if (root instanceof P12MarketAudit.AbnormalPriceBlockedException blocked) {
      WriteTxn.onRollback(
          conn ->
              P12MarketAudit.recordAuditEventInTx(
                  conn,
                  "ABNORMAL_PRICE",
                  blocked.channel(),
                  blocked.refId(),
                  blocked.sellerId(),
                  blocked.buyerId(),
                  blocked.itemId(),
                  blocked.unitPrice(),
                  blocked.referencePrice(),
                  blocked.deviationRatio(),
                  true,
                  "hard-blocked by price deviation threshold",
                  now));
    }
  }

  private static Throwable unwrapAuditBlock(Throwable failure) {
    Throwable cursor = failure;
    for (int depth = 0; cursor != null && depth < 8; depth++) {
      if (cursor instanceof P12MarketAudit.SameAccountTradeException
          || cursor instanceof P12MarketAudit.AbnormalPriceBlockedException) {
        return cursor;
      }
      cursor = cursor.getCause();
    }
    return null;
  }

  int register(Connection connection, Request request) throws Exception {
    requireEnabled();
    int n = request.i(5), period = request.i(4);
    long price = request.oid(3);
    require(n > 0 && n <= 12 && price >= 1 && price <= 1_000_000 && period >= 0 && period < 3);
    var currentEntry = entry(connection, request.i(1), request.i(2));
    require(
        currentEntry.qty() >= n
            && countActiveListingsAcrossTables(connection, owner) < MAX_ACTIVE_LISTINGS);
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
      long listingId =
          insertFullListing(
              connection, owner, currentEntry.tab(), request.i(2), n, price, 0L, duration, now);
      long marketProductId = -FULL_LISTING_OFFSET - listingId;
      long itemUid = one(connection, "SELECT item_uid FROM auction_listings WHERE listing_id=?", listingId);
      long inventoryId = n == currentEntry.qty() ? currentEntry.row() : 0L;
      EnchantService.bindMarketProductEnchants(connection, owner, marketProductId, inventoryId, itemUid);
      return 1;
    }
    long expires = Math.addExact(now, duration);
    deductLegacyRow(connection, currentEntry, n);
    return exec(
        connection,
        "INSERT INTO p9_trades(owner,item,qty,price,expires) VALUES(?,?,?,?,?)",
        owner, currentEntry.item(), n, price, expires);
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

  private PreparedStatement prepareMarketQuery(
      Connection connection, boolean auctionEnabled, boolean mine) throws SQLException {
    String sql =
        auctionEnabled
            ? "WITH offers AS (SELECT -t.oid AS id,g.name AS seller,t.item,t.price,t.qty AS stock,t.expires"
                + " FROM p9_trades t JOIN game_character g ON t.owner=g.id"
                + " WHERE (?=1 AND t.owner=?) OR (?=0 AND t.expires>?)"
                + " UNION ALL SELECT oid,'P9',item,price,stock,(epoch+1)*1800 FROM p9_market WHERE epoch=? AND ?=0)"
                + " SELECT o.id,o.seller,o.item,o.price,o.stock,o.expires,coalesce(i.MarketCategory,''),coalesce(i.ItemLevel,0),i.Grade"
                + " FROM offers o JOIN ItemInfo i ON i.rowid=(SELECT min(rowid) FROM ItemInfo WHERE Id=o.item)"
                + " WHERE o.stock>0 ORDER BY o.id LIMIT 256"
            : "SELECT o.oid,'P9',o.item,o.price,o.stock,(o.epoch+1)*1800,"
                + "coalesce(i.MarketCategory,''),coalesce(i.ItemLevel,0),i.Grade"
                + " FROM p9_market o JOIN ItemInfo i ON i.rowid=(SELECT min(rowid) FROM ItemInfo WHERE Id=o.item)"
                + " WHERE o.epoch=? AND ?=0 AND o.stock>0 ORDER BY o.oid LIMIT 256";
    var statement = connection.prepareStatement(sql);
    int own = mine ? 1 : 0;
    if (auctionEnabled) {
      statement.setInt(1, own);
      statement.setLong(2, owner);
      statement.setInt(3, own);
      statement.setLong(4, now);
      statement.setLong(5, now / 1800);
      statement.setInt(6, own);
    } else {
      statement.setLong(1, now / 1800);
      statement.setInt(2, own);
    }
    return statement;
  }

  private List<Product> products(Connection connection, boolean mine) throws SQLException {
    boolean auctionEnabled = isEnabled();
    var out = new ArrayList<Product>();
    try (var statement = prepareMarketQuery(connection, auctionEnabled, mine);
        var currentRows = statement.executeQuery()) {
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
                currentRows.getLong(6),
                0,
                0.0,
                "",
                Map.of()));
      }
    }
    if (auctionEnabled) {
      appendFullAuctionProducts(connection, mine, out);
    }
    return out;
  }

  private void appendFullAuctionProducts(Connection conn, boolean mine, List<Product> out)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "auction_listings")) {
      return;
    }
    String sql = "SELECT -" + FULL_LISTING_OFFSET + " - a.listing_id, COALESCE(g.name,''), a.category, a.item_id,"
        + " a.item_level, a.grade, CASE WHEN a.buyout_price>0 THEN a.buyout_price ELSE a.start_bid END,"
        + " a.stack_count, a.expires_at, COALESCE(a.enhance_level,0), COALESCE(a.durability,0),"
        + " COALESCE(a.option_choice,'') FROM auction_listings a"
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
          long displayedId = rows.getLong(1);
          int grade = List.of("LOW", "MIDDLE", "HIGH", "RARE", "LEGENDARY", "MYTH")
              .indexOf(Objects.toString(rows.getString(6), "LOW"));
          Map<Integer, String> enchants = EnchantService.loadMarketEnchantIds(conn, displayedId);
          out.add(new Product(displayedId, rows.getString(2), rows.getString(3),
              rows.getString(4), rows.getInt(5), Math.max(0, grade),
              rows.getLong(7), rows.getInt(8), rows.getLong(9),
              rows.getInt(10), rows.getDouble(11), rows.getString(12), enchants));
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
    boolean termOk = term.isEmpty() || (request.i(11) != 0 ? key.contains(term) : term.equals(key));
    return (request.text(2).isEmpty() || inputProduct.category().startsWith(request.text(2)))
        && (request.i(3) <= 0 || inputProduct.grade() == request.i(3))
        && (request.i(4) <= 0 || inputProduct.level() >= request.i(4))
        && (request.i(5) <= 0 || inputProduct.level() <= request.i(5))
        && (request.i(6) <= 0 || inputProduct.enhanceLevel() >= request.i(6))
        && matchesOptionList(inputProduct, request.map(10))
        && termOk;
  }

  private static boolean matchesOptionList(Product product, Map<String, Float> options) {
    if (options == null || options.isEmpty()) {
      return true;
    }
    List<String> tokens = parseOptionTokens(product.optionChoice());
    for (Map.Entry<String, Float> entry : options.entrySet()) {
      String needle = entry.getKey() == null ? "" : entry.getKey().trim();
      if (needle.isEmpty()) {
        continue;
      }
      float minVal = entry.getValue() == null ? 0f : entry.getValue();
      if (!matchesOptionCriterion(tokens, product.enchants(), needle, minVal)) {
        return false;
      }
    }
    return true;
  }

  private static boolean matchesOptionCriterion(
      List<String> tokens, Map<Integer, String> enchants, String needle, float minVal) {
    for (String token : tokens) {
      if (matchesOptionToken(token, needle, minVal)) {
        return true;
      }
    }
    for (String enchantId : enchants.values()) {
      if (enchantId != null && enchantId.trim().equalsIgnoreCase(needle)) {
        return true;
      }
    }
    return false;
  }

  private static boolean matchesOptionToken(String token, String needle, float minVal) {
    if (token.equalsIgnoreCase(needle)) {
      return true;
    }
    int sep = Math.max(token.indexOf('='), token.indexOf(':'));
    if (sep <= 0 || sep >= token.length() - 1) {
      return false;
    }
    String keyPart = token.substring(0, sep).trim();
    if (!keyPart.equalsIgnoreCase(needle)) {
      return false;
    }
    String valPart = token.substring(sep + 1).trim();
    try {
      float parsed = Float.parseFloat(valPart);
      return Float.isFinite(parsed) && parsed >= minVal;
    } catch (NumberFormatException ignored) {
      return minVal <= 0f;
    }
  }

  private static List<String> parseOptionTokens(String raw) {
    if (raw == null || raw.isBlank()) {
      return List.of();
    }
    String[] parts = raw.split("[|,;]");
    var tokens = new ArrayList<String>(parts.length);
    for (String part : parts) {
      String trimmed = part.trim();
      if (!trimmed.isEmpty()) {
        tokens.add(trimmed);
      }
    }
    return tokens;
  }

  private static View page(List<Product> list, int page, int size) {
    int pages = (list.size() + size - 1) / size;
    int start = Math.min(list.size(), size * (page - 1)), end = Math.min(list.size(), start + size);
    return new View(List.copyOf(list.subList(start, end)), pages, 0, 0, 0, 0, 0, 0);
  }

  View lookup(Request request) throws Exception {
    int op = request.shape().opcode();
    if (op == 0x3894) {
      requireEnabled();
    } else {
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
            return productStatsById(all, request.oid(0));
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

  private static View productStatsById(List<Product> all, long productId) {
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
}

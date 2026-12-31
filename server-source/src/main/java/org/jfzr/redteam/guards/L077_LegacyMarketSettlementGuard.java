// 【模块职责】为旧版拍卖降级路径提供同账号反洗钱、异常价审计、5% 成交税、原子撤单与无托管过期清扫防线。
// 【上游入口与下游输出】供 AuctionMarket.settleLegacyTrade 与 AuctionEscrow.expireListings 接线调用，复用 Phase9Auction、P12MarketAudit 与 MailService。
// 【线程模型与不变量】所有结算写操作沿用调用方 BEGIN IMMEDIATE 事务，严格保持原版 5% 税率公式与原版拍卖邮件结构。
// 【安全修改指南】修改后运行 server-source/build.py 与 org.jfzr.redteam.race.L077_LegacyAuctionBypassTest 校验全链路不变量。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.TradeModels.EscrowedItemSpec;
import org.jfzr.feature.P12MarketAudit;
import org.jfzr.feature.Phase9Auction;
import org.jfzr.protocol.Phase9Wire;
import org.jfzr.util.InventoryTabIndex;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L077_LegacyMarketSettlementGuard {
  public static final String AUDIT_CHANNEL = "AUCTION_LEGACY";
  public static final String AUCTION_MAIL_SENDER = "拍卖行";
  public static final String AUCTION_MAIL_KIND = "AUCTION";
  public static final String CANCEL_MAIL_TITLE = "拍卖取消退回";
  public static final String CANCEL_MAIL_CONTENT = "背包已满，已将取消挂牌的物品退回至邮件。";
  public static final String BUY_MAIL_TITLE = "拍卖购买到货";
  public static final String BUY_MAIL_CONTENT =
      "背包已满，您在拍卖行购买的物品已通过系统邮件寄出，请及时查收。";
  public static final String PROCEEDS_MAIL_TITLE = "拍卖售出结算";
  public static final String PROCEEDS_MAIL_CONTENT =
      "您的材料挂单已成交，因钱包余额已达上限，扣除手续费后收益已随信寄出。";
  public static final String EXPIRE_MAIL_TITLE = "拍卖到期退回";
  public static final String EXPIRE_MAIL_CONTENT = "您的拍卖材料已到期未售出，请及时领取。";

  private static final Logger LOG = LoggerFactory.getLogger(L077_LegacyMarketSettlementGuard.class);
  private static final int MAX_LEGACY_BUY_QTY = 12;
  private static final int OPCODE_BUY = 0x3356;
  private static final int OPCODE_CANCEL = 0x9E6C;

  public record TaxBreakdown(long grossCost, int feeBps, long fee, long netProceeds) {}

  public record LegacyListing(
      long oid, long ownerId, String itemId, int qty, long unitPrice, long expiresAt) {}

  private record ItemMailMeta(
      long rowId, String grade, double durability, int maxStack, int tab) {}

  private L077_LegacyMarketSettlementGuard() {}

  public static TaxBreakdown calculateSettlementTax(long grossCost) {
    require(grossCost > 0L && grossCost <= Integer.MAX_VALUE, "Invalid legacy auction gross cost");
    int bps = Phase9Auction.feeBps();
    long fee = Phase9Auction.calculateFee(grossCost, bps);
    long netProceeds = Math.subtractExact(grossCost, fee);
    require(netProceeds > 0L, "Legacy auction net proceeds must be positive");
    return new TaxBreakdown(grossCost, bps, fee, netProceeds);
  }

  public static int settleLegacyTrade(
      Connection connection, long actorId, long nowEpochSec, Phase9Wire.Request request)
      throws Exception {
    require(connection != null && request != null && request.shape() != null, "Invalid request");
    int opcode = request.shape().opcode();
    long rawOid = request.oid(0);
    require(
        rawOid < 0L && rawOid != Long.MIN_VALUE && (opcode == OPCODE_CANCEL || opcode == OPCODE_BUY),
        "Unsupported legacy auction opcode or oid");
    long oid = -rawOid;
    if (opcode == OPCODE_CANCEL) {
      return settleLegacyCancel(connection, actorId, oid);
    }
    return settleLegacyBuy(connection, actorId, oid, request.i(1), nowEpochSec);
  }

  public static int settleLegacyBuyWithAudit(
      Database db, long buyerId, long oid, int quantity, long nowEpochSec) throws Exception {
    require(db != null, "Database is required");
    try {
      return TradeModels.runImmediate(
          db, conn -> settleLegacyBuy(conn, buyerId, oid, quantity, nowEpochSec));
    } catch (P12MarketAudit.SameAccountTradeException blocked) {
      P12MarketAudit.recordAuditEvent(
          db, "SAME_ACCOUNT_BLOCK", blocked.channel(), blocked.refId(),
          blocked.sellerId(), blocked.buyerId(), "", 0L, 0L, 0.0, true,
          "same account wash-trade blocked");
      throw blocked;
    } catch (P12MarketAudit.AbnormalPriceBlockedException blocked) {
      P12MarketAudit.recordAuditEvent(
          db, "ABNORMAL_PRICE", blocked.channel(), blocked.refId(),
          blocked.sellerId(), blocked.buyerId(), blocked.itemId(), blocked.unitPrice(),
          blocked.referencePrice(), blocked.deviationRatio(), true,
          "hard-blocked by price deviation threshold");
      throw blocked;
    }
  }

  public static int settleLegacyBuy(
      Connection connection, long buyerId, long oid, int quantity, long nowEpochSec)
      throws Exception {
    require(
        connection != null && buyerId > 0L && oid > 0L && quantity > 0 && quantity <= MAX_LEGACY_BUY_QTY,
        "Invalid legacy auction buy parameters");
    LegacyListing listing = loadActiveLegacyListing(connection, oid);
    require(listing != null, "Legacy listing not found or already settled");
    require(listing.qty() >= quantity && listing.expiresAt() > nowEpochSec, "Listing unavailable");
    validateCrossAccountAndPrice(connection, listing, buyerId, quantity, nowEpochSec);
    long grossCost = Math.multiplyExact(listing.unitPrice(), (long) quantity);
    TaxBreakdown tax = calculateSettlementTax(grossCost);
    deductListingQtyAtomically(connection, listing, quantity, nowEpochSec);
    settleGoldWithTax(connection, listing, buyerId, tax);
    String sourceKey = "auction:legacy-buy:" + oid + ":" + listing.qty() + ":" + quantity;
    deliverLegacyItem(
        connection, buyerId, sourceKey, listing.itemId(), quantity, BUY_MAIL_TITLE, BUY_MAIL_CONTENT);
    P12MarketAudit.clearAllArbitrageCache();
    return quantity;
  }

  public static void validateCrossAccountAndPrice(
      Connection connection, LegacyListing listing, long buyerId, int quantity, long nowEpochSec)
      throws SQLException {
    require(listing.ownerId() != buyerId, "Seller cannot buy own listing");
    require(
        listing.unitPrice() > 0L && listing.unitPrice() <= Integer.MAX_VALUE / quantity,
        "Legacy unit price overflow");
    if (P12MarketAudit.isSameAccount(connection, listing.ownerId(), buyerId)) {
      P12MarketAudit.logSameAccountBlocked(
          connection, AUDIT_CHANNEL, listing.ownerId(), buyerId, listing.oid());
      throw new P12MarketAudit.SameAccountTradeException(
          AUDIT_CHANNEL, listing.oid(), listing.ownerId(), buyerId);
    }
    long grossCost = Math.multiplyExact(listing.unitPrice(), (long) quantity);
    P12MarketAudit.auditAuctionDealPrice(
        connection, AUDIT_CHANNEL, listing.oid(), listing.ownerId(), buyerId,
        listing.itemId(), grossCost, quantity, nowEpochSec, true);
  }

  public static int settleLegacyCancel(Connection connection, long ownerId, long oid)
      throws Exception {
    require(connection != null && ownerId > 0L && oid > 0L, "Invalid legacy cancel parameters");
    LegacyListing listing = loadActiveLegacyListing(connection, oid);
    require(listing != null && listing.ownerId() == ownerId, "Legacy listing owner mismatch");
    deleteLegacyListingAtomically(connection, oid, ownerId, listing.qty());
    deliverLegacyItem(
        connection, ownerId, "auction:legacy-cancel:" + oid,
        listing.itemId(), listing.qty(), CANCEL_MAIL_TITLE, CANCEL_MAIL_CONTENT);
    return listing.qty();
  }

  public static void deleteLegacyListingAtomically(
      Connection connection, long oid, long ownerId, int expectedQty) throws SQLException {
    require(expectedQty > 0, "Expected quantity must be positive");
    int deleted = exec(
        connection, "DELETE FROM p9_trades WHERE oid=? AND owner=? AND qty=?",
        oid, ownerId, expectedQty);
    require(deleted == 1, "Atomic legacy cancel failed due to concurrent modification");
  }

  public static int expireLegacyListings(Database db, long nowEpochSec, int limit)
      throws SQLException {
    if (db == null || limit <= 0) {
      return 0;
    }
    List<Long> candidates = loadExpiredLegacyCandidates(db, nowEpochSec, limit);
    int returned = 0;
    for (long oid : candidates) {
      returned += expireSingleLegacySafely(db, oid, nowEpochSec);
    }
    return returned;
  }

  public static List<Long> loadExpiredLegacyCandidates(
      Database db, long nowEpochSec, int limit) throws SQLException {
    try (Connection readConn = db.open()) {
      if (!TradeModels.tableExists(readConn, "p9_trades")) {
        return List.of();
      }
      boolean hasEscrow = TradeModels.tableExists(readConn, "economy_auction_escrow");
      String sql = hasEscrow
          ? "SELECT t.oid FROM p9_trades t WHERE t.qty>0 AND t.expires<=? "
              + "AND NOT EXISTS (SELECT 1 FROM economy_auction_escrow e WHERE e.oid=t.oid) "
              + "ORDER BY t.oid LIMIT ?"
          : "SELECT t.oid FROM p9_trades t WHERE t.qty>0 AND t.expires<=? ORDER BY t.oid LIMIT ?";
      var oids = new ArrayList<Long>();
      try (PreparedStatement ps = readConn.prepareStatement(sql)) {
        ps.setLong(1, nowEpochSec);
        ps.setInt(2, limit);
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            oids.add(rs.getLong(1));
          }
        }
      }
      return oids;
    }
  }

  private static int expireSingleLegacySafely(Database db, long oid, long nowEpochSec) {
    try {
      return TradeModels.runImmediate(db, conn -> expireSingleLegacy(conn, oid, nowEpochSec));
    } catch (Exception failure) {
      LOG.warn("Legacy auction expiry failed: oid={} reason={}", oid, failure.getMessage(), failure);
      return 0;
    }
  }

  private static int expireSingleLegacy(Connection conn, long oid, long nowEpochSec)
      throws SQLException {
    LegacyListing listing = loadExpiredLegacyListing(conn, oid, nowEpochSec);
    if (listing == null) {
      return 0;
    }
    deleteLegacyListingAtomically(conn, listing.oid(), listing.ownerId(), listing.qty());
    if (!characterExists(conn, listing.ownerId())) {
      LOG.warn(
          "Legacy auction expired for missing seller: oid={} seller={} item={} qty={}",
          listing.oid(), listing.ownerId(), listing.itemId(), listing.qty());
      return 0;
    }
    deliverItemByMail(
        conn, listing.ownerId(), "auction:material-expire:" + listing.oid(),
        listing.itemId(), listing.qty(), EXPIRE_MAIL_TITLE, EXPIRE_MAIL_CONTENT);
    return 1;
  }

  private static void deductListingQtyAtomically(
      Connection connection, LegacyListing listing, int quantity, long nowEpochSec)
      throws SQLException {
    int updated;
    if (quantity == listing.qty()) {
      updated = exec(
          connection,
          "DELETE FROM p9_trades WHERE oid=? AND owner=? AND qty=? AND expires>?",
          listing.oid(), listing.ownerId(), listing.qty(), nowEpochSec);
    } else {
      updated = exec(
          connection,
          "UPDATE p9_trades SET qty=qty-? WHERE oid=? AND owner=? AND qty=? AND expires>?",
          quantity, listing.oid(), listing.ownerId(), listing.qty(), nowEpochSec);
    }
    require(updated == 1, "Legacy listing quantity changed concurrently");
  }

  private static void settleGoldWithTax(
      Connection connection, LegacyListing listing, long buyerId, TaxBreakdown tax)
      throws SQLException {
    int buyerDebited = exec(
        connection,
        "UPDATE game_character SET gold=gold-? "
            + "WHERE id=? AND typeof(gold)='integer' AND gold>=? AND gold<=2147483647",
        tax.grossCost(), buyerId, tax.grossCost());
    require(buyerDebited == 1, "Buyer gold insufficient or invalid");
    long sellerGold = querySellerGold(connection, listing.ownerId());
    if (tax.netProceeds() <= (long) Integer.MAX_VALUE - sellerGold) {
      int sellerCredited = exec(
          connection,
          "UPDATE game_character SET gold=gold+? "
              + "WHERE id=? AND typeof(gold)='integer' AND gold>=0 AND gold+?<=2147483647",
          tax.netProceeds(), listing.ownerId(), tax.netProceeds());
      require(sellerCredited == 1, "Seller gold credit failed");
      return;
    }
    ensureMailDeliveryTable(connection);
    String mailKey = "auction:legacy-proceeds:" + listing.oid() + ":" + listing.qty();
    long mailId = MailService.deliverCurrencyMail(
        connection, listing.ownerId(), mailKey, PROCEEDS_MAIL_TITLE, PROCEEDS_MAIL_CONTENT,
        Math.toIntExact(tax.netProceeds()), 0L, 0L, AUCTION_MAIL_SENDER, AUCTION_MAIL_KIND);
    require(mailId > 0L, "Seller proceeds mail delivery failed");
  }

  private static void deliverLegacyItem(
      Connection connection, long ownerId, String sourceKey, String itemId,
      int quantity, String mailTitle, String mailContent) throws Exception {
    if (hasRewardInventorySchema(connection)
        && tryGiveRewardInventory(connection, ownerId, itemId, quantity)) {
      return;
    }
    deliverItemByMail(connection, ownerId, sourceKey, itemId, quantity, mailTitle, mailContent);
  }

  private static boolean tryGiveRewardInventory(
      Connection connection, long ownerId, String itemId, int quantity) throws Exception {
    Savepoint sp = connection.setSavepoint("l077_legacy_inv");
    try {
      RewardInventory.give(connection, ownerId, itemId, quantity);
      connection.releaseSavepoint(sp);
      return true;
    } catch (RewardInventory.Full full) {
      connection.rollback(sp);
      connection.releaseSavepoint(sp);
      return false;
    }
  }

  private static void deliverItemByMail(
      Connection connection, long ownerId, String sourceKey, String itemId,
      int quantity, String mailTitle, String mailContent) throws SQLException {
    require(TradeModels.tableExists(connection, "track2_mail"), "Mail table unavailable");
    ensureMailDeliveryTable(connection);
    ItemMailMeta meta = readItemMailMeta(connection, itemId);
    int remaining = quantity;
    int part = 0;
    while (remaining > 0) {
      int chunk = Math.min(remaining, meta.maxStack());
      long uid = TradeModels.allocateSplitUid(connection);
      var spec = new EscrowedItemSpec(
          uid, uid, itemId, meta.rowId(), meta.grade(), meta.durability(), chunk, 0, null,
          meta.tab(), 0);
      String key = part == 0 ? sourceKey : sourceKey + ":" + part;
      MailService.deliverEscrowedItem(
          connection, ownerId, key, mailTitle, mailContent,
          0, 0L, 0L, AUCTION_MAIL_SENDER, AUCTION_MAIL_KIND, spec);
      remaining -= chunk;
      part++;
    }
  }

  private static LegacyListing loadActiveLegacyListing(Connection conn, long oid)
      throws SQLException {
    String sql = "SELECT owner,item,qty,price,expires FROM p9_trades WHERE oid=? AND qty>0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, oid);
      return readSingleListing(ps, oid);
    }
  }

  private static LegacyListing loadExpiredLegacyListing(
      Connection conn, long oid, long nowEpochSec) throws SQLException {
    boolean hasEscrow = TradeModels.tableExists(conn, "economy_auction_escrow");
    String sql = hasEscrow
        ? "SELECT t.owner,t.item,t.qty,t.price,t.expires FROM p9_trades t "
            + "WHERE t.oid=? AND t.qty>0 AND t.expires<=? "
            + "AND NOT EXISTS (SELECT 1 FROM economy_auction_escrow e WHERE e.oid=t.oid)"
        : "SELECT t.owner,t.item,t.qty,t.price,t.expires FROM p9_trades t "
            + "WHERE t.oid=? AND t.qty>0 AND t.expires<=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, oid);
      ps.setLong(2, nowEpochSec);
      return readSingleListing(ps, oid);
    }
  }

  private static LegacyListing readSingleListing(PreparedStatement ps, long oid)
      throws SQLException {
    try (ResultSet rs = ps.executeQuery()) {
      if (!rs.next()) {
        return null;
      }
      return new LegacyListing(
          oid, rs.getLong(1), rs.getString(2), rs.getInt(3), rs.getLong(4), rs.getLong(5));
    }
  }

  private static long querySellerGold(Connection conn, long sellerId) throws SQLException {
    String sql =
        "SELECT gold FROM game_character WHERE id=? AND typeof(gold)='integer' "
            + "AND gold BETWEEN 0 AND 2147483647";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, sellerId);
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), "Seller character not found");
        return rs.getLong(1);
      }
    }
  }

  private static boolean characterExists(Connection conn, long characterId) throws SQLException {
    if (characterId <= 0L) {
      return false;
    }
    try (PreparedStatement ps = conn.prepareStatement("SELECT 1 FROM game_character WHERE id=? LIMIT 1")) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean hasRewardInventorySchema(Connection conn) throws SQLException {
    return TradeModels.tableExists(conn, "character_inventory")
        && TradeModels.tableExists(conn, "inventory_tab_map")
        && TradeModels.tableExists(conn, "ItemInfo")
        && TradeModels.columnExists(conn, "character_inventory", "slot_key")
        && TradeModels.columnExists(conn, "character_inventory", "item_serial")
        && TradeModels.columnExists(conn, "ItemInfo", "row_id")
        && TradeModels.columnExists(conn, "ItemInfo", "InventoryTab")
        && TradeModels.columnExists(conn, "ItemInfo", "MaxStackCount")
        && TradeModels.columnExists(conn, "ItemInfo", "MaxPossessionLimit")
        && TradeModels.columnExists(conn, "ItemInfo", "Grade")
        && TradeModels.columnExists(conn, "ItemInfo", "EquipInfo_MaxDurability");
  }

  private static ItemMailMeta readItemMailMeta(Connection conn, String itemId) throws SQLException {
    int defaultTab = InventoryTabIndex.of(defaultTabCode(itemId));
    if (!TradeModels.tableExists(conn, "ItemInfo")) {
      return new ItemMailMeta(0L, "LOW", 0.0, 9999, defaultTab);
    }
    String rowExpr = TradeModels.columnExists(conn, "ItemInfo", "row_id") ? "row_id" : "0";
    String gradeExpr = TradeModels.columnExists(conn, "ItemInfo", "Grade") ? "Grade" : "'LOW'";
    String durExpr = TradeModels.columnExists(conn, "ItemInfo", "EquipInfo_MaxDurability")
        ? "EquipInfo_MaxDurability" : "0.0";
    String stackExpr = TradeModels.columnExists(conn, "ItemInfo", "MaxStackCount")
        ? "MaxStackCount" : "9999";
    String tabExpr = TradeModels.columnExists(conn, "ItemInfo", "InventoryTab")
        ? "InventoryTab" : "''";
    String sql = "SELECT " + rowExpr + "," + gradeExpr + "," + durExpr + "," + stackExpr + ","
        + tabExpr + " FROM ItemInfo WHERE Id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return new ItemMailMeta(0L, "LOW", 0.0, 9999, defaultTab);
        }
        String rawGrade = rs.getString(2);
        String grade = (rawGrade == null || rawGrade.isBlank()) ? "LOW" : rawGrade;
        int maxStack = Math.max(1, rs.getInt(4));
        String rawTab = rs.getString(5);
        int tab = (rawTab == null || rawTab.isBlank()) ? defaultTab : InventoryTabIndex.of(rawTab);
        return new ItemMailMeta(rs.getLong(1), grade, rs.getDouble(3), maxStack, tab);
      }
    }
  }

  private static String defaultTabCode(String itemId) {
    if (itemId.startsWith("Avatar_")) {
      return "AVATAR_TAB";
    }
    if (itemId.startsWith("Material_")) {
      return "MATERIAL_TAB";
    }
    return "CONSUME_TAB";
  }

  private static void ensureMailDeliveryTable(Connection connection) throws SQLException {
    try (Statement st = connection.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_mail_delivery("
              + "owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,"
              + "source_key TEXT NOT NULL,"
              + "mail_id INTEGER NOT NULL UNIQUE REFERENCES track2_mail(id) ON DELETE CASCADE,"
              + "PRIMARY KEY(owner,source_key))");
    }
  }

  private static int exec(Connection connection, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      return ps.executeUpdate();
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new IllegalArgumentException(message);
    }
  }
}

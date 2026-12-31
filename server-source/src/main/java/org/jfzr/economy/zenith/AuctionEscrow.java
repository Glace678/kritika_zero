/* 【模块职责】保留玩家拍卖行的真实堆叠身份、数量及整数单价，成交扣 5% 税并支持满钱包/满包系统邮件兜底。
 * 【上游入口与下游输出】Phase9Auction/AuctionMarket 转交 0x7373、负订单号 0x3356、0x9E6C；同步 p9_trades、主表、邮件与复式账。
 * 【线程模型与不变量】沿用 P9 写事务；整堆 UID 不变，部分成交登记父子关系，扣税/发金/退物与邮件兜底在单事务内原子提交或还原。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅支持已有资格判定的无绑定材料，修改后运行 AuctionEscrowTaxAndMailFallbackRegression 与 ZenithLedgerRegression。
 */

package org.jfzr.economy.zenith;

import static org.jfzr.economy.zenith.UnifiedGameLedgerRepository.item;
import static org.jfzr.economy.zenith.UnifiedGameLedgerRepository.player;
import static org.jfzr.economy.zenith.UnifiedGameLedgerRepository.scalar;
import static org.jfzr.economy.zenith.UnifiedGameLedgerRepository.update;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.data.dao.InventoryDao;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.TradeModels.EscrowedItemSpec;
import org.jfzr.feature.P12MarketAudit;
import org.jfzr.feature.Phase9Auction;
import org.jfzr.util.InventoryTabIndex;
import org.jfzr.util.SlotKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class AuctionEscrow {
  public static final String AUCTION_FEE_SINK = "auction_fee";
  private static final Logger log = LoggerFactory.getLogger(AuctionEscrow.class);
  private static final String AUCTION_SENDER = "拍卖行";
  private static final String GOLD_DELTA_SQL = """
      UPDATE game_character SET gold=gold+?1 WHERE id=?2 AND typeof(gold)='integer'
        AND gold BETWEEN 0 AND 2147483647 AND gold+?1 BETWEEN 0 AND 2147483647 RETURNING gold
      """;
  private static final String READ_GOLD_SQL = """
      SELECT gold FROM game_character WHERE id=? AND typeof(gold)='integer'
        AND gold BETWEEN 0 AND 2147483647
      """;
  private static final String READ_GOLD_ACTIVE_SQL = READ_GOLD_SQL + " AND delete_at IS NULL";
  private static final String DRIFTED_EXPIRED_SQL = """
      SELECT count(*)
      FROM economy_auction_escrow e
      LEFT JOIN p9_trades t ON t.oid=e.oid AND t.owner=e.seller
        AND t.item=e.item_id AND t.qty=e.qty AND t.price=e.price AND t.expires=e.expires AND t.qty>0
      WHERE e.expires<=? AND t.oid IS NULL
      """;

  private static final String LOT_SQL = """
      SELECT e.seller,e.price,e.expires,e.item_uid,e.origin_uid,e.item_id,e.qty,e.item_row_id,
             e.grade,e.durability,e.tab,e.origin_slot
      FROM economy_auction_escrow e JOIN p9_trades t ON e.oid=t.oid AND e.seller=t.owner
      WHERE e.oid=? AND e.qty=t.qty AND e.item_id=t.item AND e.price=t.price AND e.expires=t.expires
      """;

  private record Candidate(long expires, long oid) {}

  private record LegacyLot(long oid, long owner, String item, int qty) {}

  private record LegacyItemMeta(long rowId, String grade, double durability, int maxStack, int tab) {}

  private record Stock(long uid, long originUid, String definition, int qty, long catalog,
      String grade, double durability, int tab, int slot) {
    EscrowedItemSpec toSpec(long targetUid, int units) {
      return new EscrowedItemSpec(targetUid, originUid, definition, catalog, grade, durability,
          units, 0, null, tab, slot);
    }
  }

  private record Lot(long oid, long seller, long price, long expires, Stock stock) {
    String account() {
      return "auction:" + oid;
    }
  }

  private AuctionEscrow() {}

  private static void require(boolean ok) {
    if (!ok) {
      throw new IllegalArgumentException("Invalid or expired player listing");
    }
  }

  public static boolean useStock(Connection connection) throws SQLException {
    if (!UnifiedGameLedgerRepository.enabled()) {
      return false;
    }
    if (StockIdentity.hasIdentityColumns(connection)) {
      return true;
    }
    // Earlier offline stores have no native row identity at all. A partial stock migration must fail.
    long nativeColumns = scalar(connection, """
        SELECT count(*) FROM pragma_table_info('character_inventory')
        WHERE name IN ('item_serial_hi','slot_key','item_row_id')
        """);
    require(nativeColumns == 0);
    return false;
  }

  public static int register(Connection connection, long owner, long rowId, int units, long price, long expires)
      throws SQLException {
    LedgerSchema.install(connection);
    var stock = loadMaterial(connection, owner, rowId);
    require(units >= 1 && units <= 12 && units <= stock.qty() && price >= 1 && price <= 1_000_000);
    long order = scalar(connection, """
        INSERT INTO p9_trades(owner,item,qty,price,expires) VALUES(?,?,?,?,?) RETURNING oid
        """, owner, stock.definition(), units, price, expires);
    var ledger = new UnifiedGameLedgerRepository(connection, 0x7373, "auction:lock:" + order);
    int remainder = stock.qty() - units;
    long escrowUid = remainder == 0 ? stock.uid() : ledger.split(stock.uid(), units);
    if (remainder == 0) {
      require(update(connection, """
          DELETE FROM character_inventory WHERE character_id=? AND id=? AND stack_count=? AND equipped=0
          """, owner, rowId, units) == 1);
    } else {
      require(update(connection, """
          UPDATE character_inventory SET stack_count=?
          WHERE character_id=? AND id=? AND stack_count=? AND equipped=0
          """, remainder, owner, rowId, stock.qty()) == 1);
    }
    StockIdentity.assertStack(connection, owner, stock.uid(), stock.definition(), remainder);
    require(update(connection, """
        INSERT INTO economy_auction_escrow(oid,seller,item_uid,item_id,qty,price,expires,
          item_row_id,grade,durability,origin_uid,tab,origin_slot)
          VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)
        """, order, owner, escrowUid, stock.definition(), units, price, expires, stock.catalog(),
        stock.grade(), stock.durability(), stock.uid(), stock.tab(), stock.slot()) == 1);
    StockIdentity.verify(connection, escrowUid, 1);
    ledger.transfer(player(owner), "auction:" + order, item(stock.definition()),
        escrowUid, units, remainder, units);
    return 1;
  }

  private static Stock loadMaterial(Connection connection, long owner, long rowId) throws SQLException {
    long uid = StockIdentity.owned(connection, owner, rowId);
    String sql = """
        SELECT v.item_id,v.stack_count,v.item_row_id,v.grade,v.durability,v.tab,v.slot_index
        FROM character_inventory v JOIN ItemInfo i ON v.item_row_id=i.row_id AND i.Id=v.item_id
        WHERE v.character_id=? AND v.id=? AND v.equipped=0 AND v.tab=3 AND v.slot_index>=0
          AND typeof(v.stack_count)='integer' AND v.stack_count BETWEEN 1 AND CAST(i.MaxStackCount AS INTEGER)
          AND v.enhance_level=0 AND v.expire_time IS NULL AND v.option_choice IS NULL
          AND i.InventoryTab='MATERIAL_TAB' AND i.Id GLOB 'Material_*' AND i.BindType='NONE'
          AND length(i.MarketCategory)>0 AND i.MarketCategory!='NONE'
          AND v.grade IS NOT NULL AND v.durability IS NOT NULL
        """;
    try (var statement = connection.prepareStatement(sql)) {
      statement.setLong(1, owner);
      statement.setLong(2, rowId);
      try (var rows = statement.executeQuery()) {
        require(rows.next());
        var result = new Stock(uid, uid, rows.getString(1), rows.getInt(2), rows.getLong(3),
            rows.getString(4), rows.getDouble(5), rows.getInt(6), rows.getInt(7));
        require(!rows.next() && Double.isFinite(result.durability()) && result.durability() >= 0);
        return result;
      }
    }
  }

  public static int settle(Connection connection, long who, long order, int requested, long now, boolean cancel)
      throws Exception {
    require(order > 0);
    LedgerSchema.install(connection);
    var lot = loadLot(connection, order);
    var stock = lot.stock();
    StockIdentity.verify(connection, stock.uid(), 1);
    int units = cancel ? stock.qty() : requested;
    require(units >= 1 && units <= stock.qty() && units <= 12);
    require(cancel == (who == lot.seller()) && (cancel || now < lot.expires()));
    long totalCost = 0L;
    if (!cancel) {
      if (P12MarketAudit.isSameAccount(connection, lot.seller(), who)) {
        P12MarketAudit.logSameAccountBlocked(connection, "AUCTION_ESCROW", lot.seller(), who, order);
        throw new P12MarketAudit.SameAccountTradeException("AUCTION_ESCROW", order, lot.seller(), who);
      }
      totalCost = Math.multiplyExact(lot.price(), units);
      P12MarketAudit.auditAuctionDealPrice(
          connection, "AUCTION_ESCROW", order, lot.seller(), who,
          stock.definition(), totalCost, units, now, true);
    }
    String key = "auction:release:" + order + ":" + stock.qty();
    var ledger = new UnifiedGameLedgerRepository(connection, cancel ? 0x9E6C : 0x3356, key);
    int remaining = stock.qty() - units;
    long uid = remaining == 0 ? stock.uid() : ledger.split(stock.uid(), units);
    release(connection, lot, remaining);
    StockIdentity.verify(connection, uid, 0);
    if (!cancel) {
      pay(connection, ledger, lot, who, totalCost);
    }
    String destination = deliverStock(connection, lot, who, uid, units, cancel);
    if (remaining > 0) {
      StockIdentity.verify(connection, stock.uid(), 1);
    }
    ledger.transfer(lot.account(), destination, item(stock.definition()), uid, units, remaining, units);
    if (!cancel) {
      P12MarketAudit.clearAllArbitrageCache();
    }
    return units;
  }

  private static Lot loadLot(Connection connection, long order) throws SQLException {
    Lot lot = queryLot(connection, LOT_SQL, order, null);
    require(lot != null);
    return lot;
  }

  private static Lot queryLot(Connection conn, String sql, long order, Long maxExpires)
      throws SQLException {
    try (var statement = conn.prepareStatement(sql)) {
      statement.setLong(1, order);
      if (maxExpires != null) {
        statement.setLong(2, maxExpires);
      }
      try (var rows = statement.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        var stock = new Stock(rows.getLong(4), rows.getLong(5), rows.getString(6), rows.getInt(7),
            rows.getLong(8), rows.getString(9), rows.getDouble(10), rows.getInt(11), rows.getInt(12));
        return new Lot(order, rows.getLong(1), rows.getLong(2), rows.getLong(3), stock);
      }
    }
  }

  public static int expireListings(Database db, long nowEpochSec, int limit) throws SQLException {
    if (db == null || limit <= 0) {
      return 0;
    }
    long lastExpires = Long.MIN_VALUE;
    long lastOid = Long.MIN_VALUE;
    int settled = 0;
    int returned = 0;
    boolean firstPage = true;
    while (settled < limit) {
      int remaining = limit - settled;
      List<Candidate> candidates =
          loadExpiredCandidates(db, nowEpochSec, lastExpires, lastOid, remaining, firstPage);
      firstPage = false;
      if (candidates.isEmpty()) {
        break;
      }
      for (Candidate candidate : candidates) {
        lastExpires = candidate.expires();
        lastOid = candidate.oid();
        int outcome = expireSingleSafely(db, candidate.oid(), nowEpochSec);
        if (outcome != 0) {
          settled++;
        }
        if (outcome > 0) {
          returned++;
        }
      }
      if (candidates.size() < remaining) {
        break;
      }
    }
    if (settled < limit) {
      returned += expireLegacyListings(db, nowEpochSec, limit - settled);
    }
    return returned;
  }

  private static int expireLegacyListings(Database db, long nowEpochSec, int limit)
      throws SQLException {
    long lastExpires = Long.MIN_VALUE;
    long lastOid = Long.MIN_VALUE;
    int settled = 0;
    int returned = 0;
    while (settled < limit) {
      int remaining = limit - settled;
      List<Candidate> candidates =
          loadExpiredLegacyCandidates(db, nowEpochSec, lastExpires, lastOid, remaining);
      if (candidates.isEmpty()) {
        break;
      }
      for (Candidate candidate : candidates) {
        lastExpires = candidate.expires();
        lastOid = candidate.oid();
        int outcome = expireSingleLegacySafely(db, candidate.oid(), nowEpochSec);
        if (outcome != 0) {
          settled++;
        }
        if (outcome > 0) {
          returned++;
        }
      }
      if (candidates.size() < remaining) {
        break;
      }
    }
    return returned;
  }

  private static List<Candidate> loadExpiredLegacyCandidates(
      Database db, long nowEpochSec, long lastExpires, long lastOid, int limit)
      throws SQLException {
    try (Connection readConn = db.open()) {
      if (!StockIdentity.table(readConn, "p9_trades")) {
        return List.of();
      }
      boolean hasEscrow = StockIdentity.table(readConn, "economy_auction_escrow");
      String escrowFilter = hasEscrow
          ? "AND NOT EXISTS (SELECT 1 FROM economy_auction_escrow e WHERE e.oid=t.oid) "
          : "";
      String sql =
          "SELECT t.expires, t.oid FROM p9_trades t WHERE t.qty>0 AND t.expires<=? "
              + escrowFilter
              + "AND (t.expires>? OR (t.expires=? AND t.oid>?)) ORDER BY t.expires, t.oid LIMIT ?";
      var candidates = new ArrayList<Candidate>();
      try (var statement = readConn.prepareStatement(sql)) {
        statement.setLong(1, nowEpochSec);
        statement.setLong(2, lastExpires);
        statement.setLong(3, lastExpires);
        statement.setLong(4, lastOid);
        statement.setInt(5, limit);
        try (var rows = statement.executeQuery()) {
          while (rows.next()) {
            candidates.add(new Candidate(rows.getLong(1), rows.getLong(2)));
          }
        }
      }
      return candidates;
    }
  }

  private static int expireSingleLegacySafely(Database db, long oid, long nowEpochSec) {
    try {
      return TradeModels.runImmediate(db, conn -> expireSingleLegacy(conn, oid, nowEpochSec));
    } catch (Exception failure) {
      log.warn("Legacy material auction expiry failed: oid={} reason={}",
          oid, failure.getMessage(), failure);
      return 0;
    }
  }

  private static int expireSingleLegacy(Connection conn, long oid, long nowEpochSec)
      throws Exception {
    LegacyLot lot = loadExpiredLegacyLot(conn, oid, nowEpochSec);
    if (lot == null) {
      return 0;
    }
    if (update(conn, "DELETE FROM p9_trades WHERE oid=? AND owner=? AND qty=?",
        lot.oid(), lot.owner(), lot.qty()) != 1) {
      return 0;
    }
    if (!characterExists(conn, lot.owner())) {
      log.warn("Legacy material auction expired for missing seller: oid={} seller={} item={} qty={}",
          lot.oid(), lot.owner(), lot.item(), lot.qty());
      return -1;
    }
    returnLegacyToSeller(conn, lot);
    return 1;
  }

  private static LegacyLot loadExpiredLegacyLot(Connection conn, long oid, long nowEpochSec)
      throws SQLException {
    boolean hasEscrow = StockIdentity.table(conn, "economy_auction_escrow");
    String sql = hasEscrow
        ? "SELECT t.owner, t.item, t.qty FROM p9_trades t WHERE t.oid=? AND t.qty>0 AND t.expires<=? "
            + "AND NOT EXISTS (SELECT 1 FROM economy_auction_escrow e WHERE e.oid=t.oid)"
        : "SELECT t.owner, t.item, t.qty FROM p9_trades t WHERE t.oid=? AND t.qty>0 AND t.expires<=?";
    try (var statement = conn.prepareStatement(sql)) {
      statement.setLong(1, oid);
      statement.setLong(2, nowEpochSec);
      try (var rows = statement.executeQuery()) {
        return rows.next()
            ? new LegacyLot(oid, rows.getLong(1), rows.getString(2), rows.getInt(3))
            : null;
      }
    }
  }

  private static void returnLegacyToSeller(Connection conn, LegacyLot lot) throws Exception {
    if (!TradeModels.tableExists(conn, "track2_mail")) {
      RewardInventory.give(conn, lot.owner(), lot.item(), lot.qty());
      return;
    }
    ensureLegacyMailDeliveryTable(conn);
    LegacyItemMeta meta = readLegacyItemMeta(conn, lot.item());
    String baseKey = "auction:material-expire:" + lot.oid();
    int remaining = lot.qty();
    int part = 0;
    while (remaining > 0) {
      int chunk = Math.min(remaining, meta.maxStack());
      long uid = TradeModels.allocateSplitUid(conn);
      var spec = new EscrowedItemSpec(
          uid, uid, lot.item(), meta.rowId(), meta.grade(), meta.durability(), chunk,
          0, null, meta.tab(), 0);
      String key = part == 0 ? baseKey : baseKey + ":" + part;
      MailService.deliverEscrowedItem(
          conn, lot.owner(), key, "拍卖到期退回", "您的拍卖材料已到期未售出，请及时领取。",
          0, 0L, 0L, AUCTION_SENDER, "AUCTION", spec);
      remaining -= chunk;
      part++;
    }
  }

  private static LegacyItemMeta readLegacyItemMeta(Connection conn, String itemId)
      throws SQLException {
    int defaultTab = InventoryTabIndex.of("MATERIAL_TAB");
    if (!TradeModels.tableExists(conn, "ItemInfo")) {
      return new LegacyItemMeta(0L, "LOW", 0.0, 9999, defaultTab);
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
    try (var statement = conn.prepareStatement(sql)) {
      statement.setString(1, itemId);
      try (var rows = statement.executeQuery()) {
        if (!rows.next()) {
          return new LegacyItemMeta(0L, "LOW", 0.0, 9999, defaultTab);
        }
        String rawGrade = rows.getString(2);
        String grade = (rawGrade == null || rawGrade.isBlank()) ? "LOW" : rawGrade;
        int maxStack = Math.max(1, rows.getInt(4));
        String rawTab = rows.getString(5);
        int tab = (rawTab == null || rawTab.isBlank()) ? defaultTab : InventoryTabIndex.of(rawTab);
        return new LegacyItemMeta(rows.getLong(1), grade, rows.getDouble(3), maxStack, tab);
      }
    }
  }

  private static void ensureLegacyMailDeliveryTable(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_mail_delivery("
              + "owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,"
              + "source_key TEXT NOT NULL,"
              + "mail_id INTEGER NOT NULL UNIQUE REFERENCES track2_mail(id) ON DELETE CASCADE,"
              + "PRIMARY KEY(owner,source_key))");
    }
  }

  private static List<Candidate> loadExpiredCandidates(
      Database db, long nowEpochSec, long lastExpires, long lastOid, int limit, boolean logDrifted)
      throws SQLException {
    try (Connection readConn = db.open()) {
      if (!StockIdentity.table(readConn, "p9_trades")
          || !StockIdentity.table(readConn, "economy_auction_escrow")) {
        return List.of();
      }
      if (logDrifted) {
        long drifted = scalar(readConn, DRIFTED_EXPIRED_SQL, nowEpochSec);
        if (drifted > 0L) {
          log.warn("Skipped {} drifted expired material auction escrow rows (nowEpochSec={})",
              drifted, nowEpochSec);
        }
      }
      return queryCandidates(readConn, nowEpochSec, lastExpires, lastOid, limit);
    }
  }

  private static List<Candidate> queryCandidates(
      Connection readConn, long nowEpochSec, long lastExpires, long lastOid, int limit)
      throws SQLException {
    String sql = """
        SELECT e.expires, e.oid
        FROM economy_auction_escrow e
        JOIN p9_trades t ON t.oid=e.oid AND t.owner=e.seller
          AND t.item=e.item_id AND t.qty=e.qty AND t.price=e.price AND t.expires=e.expires
        WHERE t.qty>0 AND e.expires<=?
          AND (e.expires>? OR (e.expires=? AND e.oid>?))
        ORDER BY e.expires, e.oid LIMIT ?
        """;
    var candidates = new ArrayList<Candidate>();
    try (var statement = readConn.prepareStatement(sql)) {
      statement.setLong(1, nowEpochSec);
      statement.setLong(2, lastExpires);
      statement.setLong(3, lastExpires);
      statement.setLong(4, lastOid);
      statement.setInt(5, limit);
      try (var rows = statement.executeQuery()) {
        while (rows.next()) {
          candidates.add(new Candidate(rows.getLong(1), rows.getLong(2)));
        }
      }
    }
    return candidates;
  }

  private static int expireSingleSafely(Database db, long oid, long nowEpochSec) {
    try {
      return TradeModels.runImmediate(db, conn -> expireSingle(conn, oid, nowEpochSec));
    } catch (Exception failure) {
      log.warn("Material auction expiry failed: oid={} reason={}", oid, failure.getMessage(), failure);
      return 0;
    }
  }

  private static int expireSingle(Connection conn, long oid, long nowEpochSec) throws SQLException {
    LedgerSchema.install(conn);
    Lot lot = queryLot(conn, LOT_SQL + " AND t.qty>0 AND e.expires<=?", oid, nowEpochSec);
    if (lot == null) {
      return 0;
    }
    Stock stock = lot.stock();
    StockIdentity.verify(conn, stock.uid(), 1);
    release(conn, lot, 0);
    StockIdentity.verify(conn, stock.uid(), 0);
    if (characterExists(conn, lot.seller())) {
      returnToSellerMail(conn, lot, stock);
      return 1;
    }
    forfeitOrphanMaterial(conn, lot, stock);
    return -1;
  }

  private static void returnToSellerMail(Connection conn, Lot lot, Stock stock) throws SQLException {
    long mailId = MailService.deliverEscrowedItem(
        conn, lot.seller(), "auction:material-expire:" + lot.oid(), "拍卖到期退回",
        "您的拍卖材料已到期未售出，请及时领取。", 0, 0L, 0L, AUCTION_SENDER, "AUCTION",
        stock.toSpec(stock.uid(), stock.qty()));
    var ledger = new UnifiedGameLedgerRepository(
        conn, 0x9E6C, "auction:expire:" + lot.oid() + ":" + stock.qty());
    ledger.transfer(
        lot.account(), "escrow:mail:" + lot.seller() + ":" + mailId,
        item(stock.definition()), stock.uid(), stock.qty(), 0, stock.qty());
  }

  private static void forfeitOrphanMaterial(Connection conn, Lot lot, Stock stock) throws SQLException {
    var ledger = new UnifiedGameLedgerRepository(
        conn, 0x9E6C, "auction:orphan-expire:" + lot.oid() + ":" + stock.qty());
    ledger.forfeitToOrphanEscrow(lot.account(), item(stock.definition()), stock.uid(), stock.qty());
    log.warn(
        "Material auction expired for deleted seller; forfeited to orphan escrow: oid={} seller={} item={} qty={} itemUid={}",
        lot.oid(), lot.seller(), stock.definition(), stock.qty(), stock.uid());
  }

  private static boolean characterExists(Connection conn, long characterId) throws SQLException {
    if (characterId <= 0L) {
      return false;
    }
    String sql = TradeModels.columnExists(conn, "game_character", "delete_at")
        ? "SELECT 1 FROM game_character WHERE id=? AND delete_at IS NULL LIMIT 1"
        : "SELECT 1 FROM game_character WHERE id=? LIMIT 1";
    try (var query = conn.prepareStatement(sql)) {
      query.setLong(1, characterId);
      try (var rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static void release(Connection connection, Lot lot, int left) throws SQLException {
    int prior = lot.stock().qty();
    if (left > 0) {
      require(update(connection, "UPDATE p9_trades SET qty=? WHERE oid=? AND qty=?", left, lot.oid(), prior) == 1);
      require(update(connection,
          "UPDATE economy_auction_escrow SET qty=? WHERE oid=? AND qty=?", left, lot.oid(), prior) == 1);
    } else {
      require(update(connection, "DELETE FROM p9_trades WHERE oid=? AND qty=?", lot.oid(), prior) == 1);
      require(update(connection, "DELETE FROM economy_auction_escrow WHERE oid=? AND qty=?", lot.oid(), prior) == 1);
    }
  }

  private static void pay(
      Connection connection, UnifiedGameLedgerRepository ledger, Lot lot, long buyer, long cost)
      throws SQLException {
    require(cost > 0 && cost <= Integer.MAX_VALUE);
    long fee = Phase9Auction.calculateFee(cost, Phase9Auction.feeBps());
    long net = Math.subtractExact(cost, fee);
    require(net > 0);
    long buyerBalance = scalar(connection, GOLD_DELTA_SQL, -cost, buyer);
    String posted = "SELECT gold FROM game_character WHERE id=?";
    require(scalar(connection, posted, buyer) == buyerBalance);
    long seller = lot.seller();
    String readGoldSql = TradeModels.columnExists(connection, "game_character", "delete_at")
        ? READ_GOLD_ACTIVE_SQL : READ_GOLD_SQL;
    long sellerCurrent = scalar(connection, readGoldSql, seller);
    if (net <= (long) Integer.MAX_VALUE - sellerCurrent) {
      long sellerBalance = scalar(connection, GOLD_DELTA_SQL, net, seller);
      require(scalar(connection, posted, seller) == sellerBalance);
      ledger.transfer(player(buyer), player(seller), "GOLD", 0, net, buyerBalance + fee, sellerBalance);
    } else {
      String mailKey = "auction:escrow-proceeds:" + lot.oid() + ":" + lot.stock().qty();
      long mailId = MailService.deliverCurrencyMail(
          connection, seller, mailKey, "拍卖售出结算",
          "您的材料挂单已成交，因钱包余额已达上限，扣除手续费后收益已随信寄出。",
          Math.toIntExact(net), 0L, 0L, AUCTION_SENDER, "AUCTION");
      require(mailId > 0);
      ledger.transfer(player(buyer), "escrow:mail:" + seller + ":" + mailId, "GOLD", 0, net,
          buyerBalance + fee, net);
    }
    if (fee > 0) {
      ledger.consume(buyer, AUCTION_FEE_SINK, "GOLD", 0, fee, buyerBalance);
    }
  }

  private static String deliverStock(
      Connection connection, Lot lot, long owner, long uid, int units, boolean cancel)
      throws Exception {
    var stock = lot.stock();
    boolean withinLimit = withinPossessionLimit(connection, owner, stock, units);
    int slot = withinLimit ? findFreeSlot(connection, owner, stock) : -1;
    if (slot >= 0) {
      insertIntoSlot(connection, owner, stock, uid, units, slot);
      StockIdentity.assertStack(connection, owner, uid, stock.definition(), units);
      return player(owner);
    }
    require(cancel);
    long mailId = MailService.deliverEscrowedItem(
        connection, owner, "auction:escrow-cancel:" + lot.oid(), "拍卖取消退回",
        "背包已满，已将取消挂牌的材料退回至邮件。",
        0, 0L, 0L, AUCTION_SENDER, "AUCTION", stock.toSpec(uid, units));
    require(mailId > 0);
    StockIdentity.verify(connection, uid, 0);
    return "escrow:mail:" + owner + ":" + mailId;
  }

  private static boolean withinPossessionLimit(
      Connection connection, long owner, Stock stock, int units) throws SQLException {
    long limit = scalar(connection, """
        SELECT CAST(coalesce(MaxPossessionLimit,0) AS INTEGER) FROM ItemInfo WHERE row_id=? AND Id=?
          AND BindType='NONE' AND InventoryTab='MATERIAL_TAB' AND CAST(MaxStackCount AS INTEGER)>=?
        """, stock.catalog(), stock.definition(), units);
    long held = scalar(connection, """
        SELECT coalesce(sum(stack_count),0) FROM character_inventory WHERE character_id=? AND item_id=?
        """, owner, stock.definition());
    require(held >= 0);
    return limit == 0 || held <= limit - units;
  }

  private static void insertIntoSlot(
      Connection connection, long owner, Stock stock, long uid, int units, int slot)
      throws SQLException {
    require(update(connection, """
        INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,
          item_id,item_row_id,grade,durability,stack_count,equipped,tab)
        VALUES(?,?,?,?,?,?,?,?,?,?,0,?)
        """, owner, SlotKey.of(slot), slot, uid & 0xFFFFFFFFL, uid >>> 32, stock.definition(),
        stock.catalog(), stock.grade(), stock.durability(), units, stock.tab()) == 1);
  }

  private static int findFreeSlot(Connection connection, long owner, Stock stock) throws Exception {
    int capacity = InventoryDao.SLOT_COUNT;
    if (StockIdentity.table(connection, "inventory_tab_map")) {
      capacity = InventoryCapacityDao.capacity(connection, owner, stock.tab());
    }
    require(capacity > 0 && capacity <= 4096);
    var taken = new BitSet(capacity);
    String sql = "SELECT slot_index FROM character_inventory WHERE character_id=? AND tab=? AND equipped=0";
    try (var statement = connection.prepareStatement(sql)) {
      statement.setLong(1, owner);
      statement.setInt(2, stock.tab());
      try (var rows = statement.executeQuery()) {
        while (rows.next()) {
          int slot = rows.getInt(1);
          require(slot >= 0 && slot < capacity && !taken.get(slot));
          taken.set(slot);
        }
      }
    }
    if (stock.slot() >= 0 && stock.slot() < capacity && !taken.get(stock.slot())) {
      return stock.slot();
    }
    int first = taken.nextClearBit(0);
    return first < capacity ? first : -1;
  }
}

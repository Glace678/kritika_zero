// 【模块职责】在 c76e293b7 最新表结构上验证 L055_DeletedCharacterEconomyGuard 交易退款与拍卖结算 1 行接线契约。
// 【上游入口与下游输出】独立执行；在隔离临时 SQLite 库中复现基线硬删抛错，并验证容错退还、终态收敛与孤儿账本记账。
// 【线程模型与不变量】每个用例使用独立临时目录，全部写操作在单事务内完成，不修改任何存量生产源码与仓库数据。
// 【安全修改指南】调整 TradeSettlement/Phase9Auction/AuctionEscrow 表结构或守卫契约后，构建并运行本类与 L055_DeletedEconomyFuzzTest。

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.util.Comparator;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.TradeModels.EscrowedItemSpec;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.economy.zenith.AuctionEscrow;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.Phase9Auction;
import org.jfzr.redteam.guards.L055_DeletedCharacterEconomyGuard;
import org.jfzr.redteam.guards.L055_DeletedCharacterEconomyGuard.CharacterLifeState;
import org.jfzr.redteam.guards.L055_DeletedCharacterEconomyGuard.OrphanCreditAction;
import org.jfzr.redteam.guards.L055_DeletedCharacterEconomyGuard.TradeRefundOutcome;

public final class L055_DeletedEconWiringFuzzTest {
  private static int checks;

  private L055_DeletedEconWiringFuzzTest() {}

  public static void main(String[] args) throws Exception {
    runAll();
    System.out.println("PASS L055_DeletedEconWiringFuzzTest checks=" + checks);
  }

  public static void runAll() throws Exception {
    testTradeRefundWiringAndOrphanLedger();
    testTradeWalletOverflowMailAndSoftDeleteGrace();
    testAuctionBuyoutWiringHardDeletedSeller();
    testAuctionOutbidWiringHardDeletedBidder();
    testAuctionExpiryParityAndMaterialAuctionWiring();
  }

  private static void testTradeRefundWiringAndOrphanLedger() throws Exception {
    Path dir = Files.createTempDirectory("l055-wiring-trade-");
    try (Database db = new Database(dir.resolve("trade.db").toString(), SoloBalance.VANILLA)) {
      initEconomySchema(db);
      var trade = new TradeTransactionService(db, Clock.systemUTC(), 0L);
      String tradeId = setupTradeWithBothEscrows(db, trade);
      long versionBefore = scalar(db, "SELECT version FROM trade_sessions WHERE trade_id='" + tradeId + "'");
      exec(db, "DELETE FROM game_character WHERE id=2");

      assertThrowsUnknownCharacter(() -> trade.cancelTrade(1L, tradeId), "baseline cancelTrade");
      check("OPEN".equals(queryString(db, "SELECT status FROM trade_sessions WHERE trade_id='" + tradeId + "'")),
          "baseline trade stays stuck in OPEN");

      TradeRefundOutcome outcome = executeWiredTradeRefund(db, tradeId);
      assertTradeOutcomeConverged(db, tradeId, versionBefore, outcome);
      var nextTrade = trade.beginOpenTrade(1L, 3L, "Carol");
      check("OPEN".equals(nextTrade.status()), "survivor unlocked for new trade after wired refund");

      TradeRefundOutcome repeat = TradeModels.runImmediate(
          db, conn -> L055_DeletedCharacterEconomyGuard.refundTradeFaultTolerant(conn, tradeId));
      check("ROLLED_BACK".equals(repeat.finalStatus()) && repeat.itemsReturned() == 0
          && repeat.goldOrphaned() == 0L, "wired trade refund is idempotent");
    } finally {
      deleteRecursive(dir);
    }
  }

  private static String setupTradeWithBothEscrows(Database db, TradeTransactionService trade)
      throws Exception {
    seedEquip(db, 1L, 0, 51001L, 9);
    seedEquip(db, 2L, 0, 51002L, 7);
    var session = trade.beginOpenTrade(1L, 2L, "Bob");
    String tradeId = session.tradeId();
    trade.putItem(1L, tradeId, 0, 0, 1, 51001L);
    trade.putItem(2L, tradeId, 0, 0, 1, 51002L);
    trade.putCurrency(1L, tradeId, "GOLD", 1500L);
    trade.putCurrency(1L, tradeId, "DIA", 250L);
    trade.putCurrency(2L, tradeId, "GOLD", 900L);
    trade.putCurrency(2L, tradeId, "DIA", 150L);
    return tradeId;
  }

  private static TradeRefundOutcome executeWiredTradeRefund(Database db, String tradeId)
      throws Exception {
    return TradeModels.runImmediate(db, conn -> {
      TradeRefundOutcome outcome = L055_DeletedCharacterEconomyGuard.refundTradeFaultTolerant(conn, tradeId);
      if (outcome.goldOrphaned() > 0L || outcome.diaOrphaned() > 0L) {
        var ledger = new UnifiedGameLedgerRepository(conn, 0x057B, "trade:orphan-refund:" + tradeId);
        if (outcome.goldOrphaned() > 0L) {
          ledger.forfeitToOrphanEscrow("escrow:trade:" + tradeId, "GOLD", outcome.goldOrphaned());
        }
        if (outcome.diaOrphaned() > 0L) {
          ledger.forfeitToOrphanEscrow("escrow:trade:" + tradeId, "DIA", outcome.diaOrphaned());
        }
      }
      return outcome;
    });
  }

  private static void assertTradeOutcomeConverged(
      Database db, String tradeId, long versionBefore, TradeRefundOutcome outcome) throws Exception {
    check("ROLLED_BACK".equals(outcome.finalStatus()), "trade converged to ROLLED_BACK");
    check(outcome.itemsReturned() == 1 && outcome.itemsOrphaned() == 1, "item return/orphan counts exact");
    check(outcome.goldReturned() == 1500L && outcome.goldOrphaned() == 900L, "gold return/orphan exact");
    check(outcome.diaReturned() == 250L && outcome.diaOrphaned() == 150L, "dia return/orphan exact");
    check(scalar(db, "SELECT version FROM trade_sessions WHERE trade_id='" + tradeId + "'") == versionBefore + 1L,
        "trade_sessions version incremented");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 5000L, "survivor gold 100% restored");
    check(scalar(db, "SELECT dia FROM game_character WHERE id=1") == 1000L, "survivor dia 100% restored");
    check(scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=1 AND item_serial=51001") == 1L,
        "survivor item 100% restored");
    check(scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=2") == 0L,
        "zero orphan inventory rows for hard-deleted party");
    check(scalar(db, "SELECT count(*) FROM track2_mail WHERE owner=2") == 0L,
        "zero mail rows written for hard-deleted party");
    check(scalar(db, "SELECT balance FROM economy_system_account WHERE account='system:orphan_escrow' AND asset='GOLD'") == 900L,
        "orphan gold recorded in system:orphan_escrow");
    check(scalar(db, "SELECT balance FROM economy_system_account WHERE account='system:orphan_escrow' AND asset='DIA'") == 150L,
        "orphan dia recorded in system:orphan_escrow");
    check(scalar(db, "SELECT COALESCE(SUM(delta_amount),0) FROM economy_double_entry_journal") == 0L,
        "double-entry journal remains zero-sum");
  }

  private static void testTradeWalletOverflowMailAndSoftDeleteGrace() throws Exception {
    Path dir = Files.createTempDirectory("l055-wiring-overflow-");
    try (Database db = new Database(dir.resolve("overflow.db").toString(), SoloBalance.VANILLA)) {
      initEconomySchema(db);
      var trade = new TradeTransactionService(db, Clock.systemUTC(), 0L);
      var session = trade.beginOpenTrade(1L, 2L, "Bob");
      String tradeId = session.tradeId();
      trade.putCurrency(1L, tradeId, "GOLD", 1000L);
      trade.putCurrency(2L, tradeId, "GOLD", 600L);

      exec(db, "UPDATE game_character SET gold=" + (Integer.MAX_VALUE - 100) + " WHERE id=1");
      exec(db, "UPDATE game_character SET delete_at='2026-12-30T00:00:00Z' WHERE id=2");

      TradeRefundOutcome outcome = TradeModels.runImmediate(
          db, conn -> L055_DeletedCharacterEconomyGuard.refundTradeFaultTolerant(conn, tradeId));
      check("ROLLED_BACK".equals(outcome.finalStatus()), "soft-delete + wallet-cap trade rolled back");
      check(outcome.goldReturned() == 1600L && outcome.goldOrphaned() == 0L,
          "soft-deleted party gold returned instead of orphaned");
      check(scalar(db, "SELECT gold FROM game_character WHERE id=2") == 5000L,
          "soft-deleted Bob gold fully restored in 72h grace period");
      check(scalar(db, "SELECT count(*) FROM track2_mail WHERE owner=1 AND gold=1000") == 1L,
          "wallet-cap survivor Alice received currency refund mail");
    } finally {
      deleteRecursive(dir);
    }
  }

  private static void testAuctionBuyoutWiringHardDeletedSeller() throws Exception {
    Path dir = Files.createTempDirectory("l055-wiring-buyout-");
    try (Database db = new Database(dir.resolve("buyout.db").toString(), SoloBalance.VANILLA)) {
      initEconomySchema(db);
      Phase9Auction.installSchema(db);
      seedEquip(db, 1L, 0, 52001L, 10);
      var listing = Phase9Auction.listItem(db, 1L, 0, 0, 1, 1000L, 100L, 1, 1000L);
      exec(db, "DELETE FROM game_character WHERE id=1");

      assertThrowsUnknownCharacter(
          () -> Phase9Auction.buyout(db, 2L, listing.listingId(), 1010L), "baseline auction buyout");
      check("ACTIVE".equals(queryString(db, "SELECT status FROM auction_listings WHERE listing_id=" + listing.listingId())),
          "baseline auction listing stuck in ACTIVE");
      check(scalar(db, "SELECT gold FROM game_character WHERE id=2") == 5000L,
          "failed baseline buyout did not debit buyer");

      long fee = Phase9Auction.calculateFee(listing.buyoutPrice(), listing.feeBps());
      long net = Math.subtractExact(listing.buyoutPrice(), fee);
      executeWiredAuctionBuyout(db, 2L, listing, fee, net, 1010L);

      check("SOLD".equals(queryString(db, "SELECT status FROM auction_listings WHERE listing_id=" + listing.listingId())),
          "wired auction buyout converged listing to SOLD");
      check(scalar(db, "SELECT gold FROM game_character WHERE id=2") == 4000L, "buyer paid exact buyout");
      check(scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=2 AND item_serial=52001") == 1L,
          "buyer received escrowed auction item");
      check(scalar(db, "SELECT net_proceeds FROM auction_fee_ledger WHERE listing_id=" + listing.listingId()) == net,
          "auction_fee_ledger recorded net proceeds");
      check(scalar(db, "SELECT balance FROM economy_system_account WHERE account='system:orphan_escrow' AND asset='GOLD'") == net,
          "hard-deleted seller proceeds forfeited to system:orphan_escrow");
      check(scalar(db, "SELECT count(*) FROM track2_mail WHERE owner=1") == 0L,
          "zero mail written for hard-deleted seller");
    } finally {
      deleteRecursive(dir);
    }
  }

  private static void executeWiredAuctionBuyout(
      Database db, long buyerId, Phase9Auction.Listing listing, long fee, long net, long nowSec)
      throws Exception {
    TradeModels.runImmediate(db, conn -> {
      TradeModels.adjustCharacterCurrency(conn, buyerId, "gold", -listing.buyoutPrice());
      boolean canCredit = L055_DeletedCharacterEconomyGuard.canCreditCharacterSafely(conn, listing.sellerId());
      check(!canCredit, "canCreditCharacterSafely blocks hard-deleted seller");
      OrphanCreditAction action = L055_DeletedCharacterEconomyGuard.resolveMissingRecipient(
          conn, "AUCTION_BUYOUT", listing.listingId(), listing.sellerId(), net);
      check(!action.canCredit() && action.shouldForfeitToOrphan()
          && action.recipientState() == CharacterLifeState.HARD_DELETED,
          "resolveMissingRecipient routes seller proceeds to orphan escrow");
      var ledger = new UnifiedGameLedgerRepository(
          conn, 0x057B, "auction:buyout-proceeds:" + listing.listingId());
      ledger.forfeitToOrphanEscrow("escrow:auction:buyout-proceeds:" + listing.listingId(), "GOLD", net);
      EscrowedItemSpec spec = loadAuctionSpec(conn, listing.listingId());
      TradeModels.insertRestoredItem(conn, buyerId, spec);
      execOn(conn, "UPDATE auction_listings SET status='SOLD' WHERE listing_id=" + listing.listingId());
      execOn(conn, "INSERT INTO auction_fee_ledger(listing_id,gross_price,fee_amount,net_proceeds,settled_at) "
          + "VALUES(" + listing.listingId() + "," + listing.buyoutPrice() + "," + fee + "," + net + "," + nowSec + ")");
      return null;
    });
  }

  private static void testAuctionOutbidWiringHardDeletedBidder() throws Exception {
    Path dir = Files.createTempDirectory("l055-wiring-outbid-");
    try (Database db = new Database(dir.resolve("outbid.db").toString(), SoloBalance.VANILLA)) {
      initEconomySchema(db);
      Phase9Auction.installSchema(db);
      seedEquip(db, 2L, 0, 53001L, 6);
      var listing = Phase9Auction.listItem(db, 2L, 0, 0, 1, 2000L, 200L, 1, 1000L);
      Phase9Auction.placeBid(db, 3L, listing.listingId(), 300L, 1010L);
      exec(db, "DELETE FROM game_character WHERE id=3");

      assertThrowsUnknownCharacter(
          () -> Phase9Auction.placeBid(db, 4L, listing.listingId(), 400L, 1020L), "baseline outbid");
      check(scalar(db, "SELECT current_bidder_id FROM auction_listings WHERE listing_id=" + listing.listingId()) == 3L,
          "baseline outbid leaves hard-deleted bidder stuck");

      executeWiredOutbid(db, listing.listingId(), 3L, 300L, 4L, 400L, 1020L);
      var expiry = Phase9Auction.settleExpiredListings(db, listing.expiresAt() + 1L);
      check(expiry.wonSettled() == 1, "expired auction settled cleanly after wired outbid");
      check("SOLD".equals(queryString(db, "SELECT status FROM auction_listings WHERE listing_id=" + listing.listingId())),
          "outbid listing converged to SOLD");
      check(scalar(db, "SELECT count(*) FROM mail_attachments WHERE item_uid=53001 AND state='HELD'") == 1L,
          "winning bidder Dave received auction item via mail");
      check(scalar(db, "SELECT balance FROM economy_system_account WHERE account='system:orphan_escrow' AND asset='GOLD'") == 300L,
          "hard-deleted prior bidder refund recorded in system:orphan_escrow");
      check(scalar(db, "SELECT COALESCE(SUM(delta_amount),0) FROM economy_double_entry_journal") == 0L,
          "auction outbid orphan ledger is zero-sum");
    } finally {
      deleteRecursive(dir);
    }
  }

  private static void executeWiredOutbid(
      Database db, long listingId, long prevBidder, long prevBid, long newBidder, long newBid, long nowSec)
      throws Exception {
    TradeModels.runImmediate(db, conn -> {
      TradeModels.adjustCharacterCurrency(conn, newBidder, "gold", -newBid);
      OrphanCreditAction action = L055_DeletedCharacterEconomyGuard.resolveMissingRecipient(
          conn, "AUCTION_BID_REFUND", listingId, prevBidder, prevBid);
      check(!action.canCredit() && action.shouldForfeitToOrphan(), "hard-deleted prior bidder routed to orphan");
      var ledger = new UnifiedGameLedgerRepository(
          conn, 0x057B, "auction:refund:" + listingId + ":" + prevBid);
      ledger.forfeitToOrphanEscrow("escrow:auction:refund:" + listingId + ":" + prevBid, "GOLD", prevBid);
      execOn(conn, "UPDATE auction_bids SET status='OUTBID' WHERE listing_id=" + listingId + " AND status='ACTIVE'");
      execOn(conn, "INSERT INTO auction_bids(listing_id,bidder_id,bid_amount,created_at,status) VALUES("
          + listingId + "," + newBidder + "," + newBid + "," + nowSec + ",'ACTIVE')");
      execOn(conn, "UPDATE auction_listings SET current_bid=" + newBid + ",current_bidder_id=" + newBidder
          + " WHERE listing_id=" + listingId + " AND status='ACTIVE'");
      return null;
    });
  }

  private static void testAuctionExpiryParityAndMaterialAuctionWiring() throws Exception {
    Path dir = Files.createTempDirectory("l055-wiring-parity-");
    try (Database db = new Database(dir.resolve("parity.db").toString(), SoloBalance.VANILLA)) {
      initEconomySchema(db);
      Phase9Auction.installSchema(db);
      exec(db, "CREATE TABLE p9_trades (oid INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER NOT NULL, "
          + "item TEXT NOT NULL, qty INTEGER NOT NULL, price INTEGER NOT NULL, expires INTEGER NOT NULL)");

      seedEquip(db, 1L, 0, 54001L, 4);
      var listing = Phase9Auction.listItem(db, 1L, 0, 0, 1, 1000L, 100L, 1, 1000L);
      long matRowId = seedMaterial(db, 1L, 0, 54002L, 5);
      long orderId = registerMaterialOrder(db, 1L, matRowId, 5, 100L);
      exec(db, "UPDATE game_character SET delete_at='2026-12-30T00:00:00Z' WHERE id=2");
      exec(db, "DELETE FROM game_character WHERE id=1");

      Phase9Auction.settleExpiredListings(db, listing.expiresAt() + 1L);
      check("EXPIRED".equals(queryString(db, "SELECT status FROM auction_listings WHERE listing_id=" + listing.listingId())),
          "c76e293b7 expiry path already converges hard-deleted unbid listing to EXPIRED");

      boolean matFailed = false;
      try {
        TradeModels.runImmediate(db, conn -> AuctionEscrow.settle(conn, 3L, orderId, 5, 2000L, false));
      } catch (Exception expected) {
        matFailed = true;
      }
      check(matFailed, "baseline AuctionEscrow.settle still fails for hard-deleted seller");

      try (Connection conn = db.open()) {
        check(!L055_DeletedCharacterEconomyGuard.canCreditCharacterSafely(conn, 1L),
            "guard blocks hard-deleted material seller before READ_GOLD_ACTIVE_SQL");
        check(L055_DeletedCharacterEconomyGuard.canCreditCharacterSafely(conn, 2L),
            "guard allows soft-deleted character in 72h grace period");
        check(!L055_DeletedCharacterEconomyGuard.shouldForfeitExpiredCashEscrow(conn, 2),
            "guard protects soft-deleted seller from premature cash escrow forfeiture");
      }
    } finally {
      deleteRecursive(dir);
    }
  }

  private static long registerMaterialOrder(Database db, long owner, long rowId, int qty, long price)
      throws Exception {
    return TradeModels.runImmediate(db, conn -> {
      AuctionEscrow.register(conn, owner, rowId, qty, price, 9_999_999_999L);
      try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT oid FROM p9_trades LIMIT 1")) {
        rs.next();
        return rs.getLong(1);
      }
    });
  }

  private static EscrowedItemSpec loadAuctionSpec(Connection conn, long listingId) throws Exception {
    String sql = "SELECT item_uid,origin_uid,item_id,item_row_id,grade,durability,stack_count,"
        + "enhance_level,option_choice,tab,origin_slot FROM auction_listings WHERE listing_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, listingId);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "auction_listings row found for spec");
        return new EscrowedItemSpec(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getLong(4),
            rs.getString(5), rs.getDouble(6), rs.getInt(7), rs.getInt(8), rs.getString(9),
            rs.getInt(10), rs.getInt(11));
      }
    }
  }

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }

  private static void assertThrowsUnknownCharacter(ThrowingAction action, String label) {
    boolean matched = false;
    try {
      action.run();
    } catch (IllegalArgumentException ex) {
      matched = ex.getMessage() != null && ex.getMessage().contains("Unknown character");
    } catch (Exception other) {
      throw new AssertionError("Unexpected exception in " + label + ": " + other, other);
    }
    check(matched, label + " throws IllegalArgumentException: Unknown character");
  }

  private static void initEconomySchema(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character (id INTEGER PRIMARY KEY, account_id INTEGER DEFAULT 0, "
          + "name TEXT, gold INTEGER, dia INTEGER, level INTEGER DEFAULT 60, delete_at TEXT)");
      st.execute("CREATE TABLE inventory_tab_map (tab_value INTEGER PRIMARY KEY, code TEXT)");
      st.execute("INSERT INTO inventory_tab_map VALUES "
          + "(0,'EQUIPMENT_TAB'),(1,'CONSUME_TAB'),(2,'QUEST_TAB'),(3,'MATERIAL_TAB'),(4,'AVATAR_TAB')");
      st.execute("CREATE TABLE character_inventory (id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, "
          + "slot_key INTEGER, slot_index INTEGER, item_serial INTEGER, item_serial_hi INTEGER DEFAULT 0, "
          + "item_id TEXT, item_row_id INTEGER, grade TEXT, durability REAL, stack_count INTEGER, "
          + "equipped INTEGER DEFAULT 0, tab INTEGER, enhance_level INTEGER DEFAULT 0, option_choice TEXT, expire_time TEXT)");
      st.execute("CREATE TABLE ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT, InventoryTab TEXT, "
          + "MarketCategory TEXT, ItemLevel INTEGER DEFAULT 60, Grade TEXT DEFAULT 'RARE', "
          + "MaxStackCount INTEGER DEFAULT 1, MaxPossessionLimit INTEGER DEFAULT 0, EquipInfo_MaxDurability REAL DEFAULT 100)");
      st.execute("CREATE TABLE track2_mail (id INTEGER PRIMARY KEY AUTOINCREMENT, "
          + "owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE, milestone INTEGER NOT NULL, "
          + "title TEXT NOT NULL, message TEXT NOT NULL, sent_at INTEGER NOT NULL, gold INTEGER NOT NULL CHECK(gold>=0), "
          + "item TEXT NOT NULL, quantity INTEGER NOT NULL CHECK(quantity>=0), is_read INTEGER NOT NULL DEFAULT 0, "
          + "claimed INTEGER NOT NULL DEFAULT 0, deleted INTEGER NOT NULL DEFAULT 0, UNIQUE(owner,milestone))");
      st.execute("CREATE TABLE p4_mail_delivery (owner INTEGER NOT NULL, source_key TEXT NOT NULL, "
          + "mail_id INTEGER NOT NULL UNIQUE, PRIMARY KEY(owner,source_key))");
      st.execute("INSERT INTO game_character(id,account_id,name,gold,dia,level) VALUES "
          + "(1,101,'Alice',5000,1000,60),(2,102,'Bob',5000,1000,60),"
          + "(3,103,'Carol',5000,1000,60),(4,104,'Dave',5000,1000,60)");
      st.execute("INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,ItemLevel,Grade,MaxStackCount) VALUES "
          + "(10,'Equip_Blade_01','NONE','EQUIPMENT_TAB','010101',60,'RARE',1),"
          + "(20,'Material_Core_01','NONE','MATERIAL_TAB','050101',60,'RARE',99)");
      MailService.ensureSchema(conn);
    }
    TradeTransactionService.installSchema(db);
  }

  private static void seedEquip(Database db, long ownerId, int slot, long uid, int enhance) throws Exception {
    exec(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
        + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level) VALUES("
        + ownerId + "," + (400 + slot) + "," + slot + "," + uid + ",0,'Equip_Blade_01',10,'RARE',100.0,1,0,0," + enhance + ")");
  }

  private static long seedMaterial(Database db, long ownerId, int slot, long uid, int qty) throws Exception {
    exec(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
        + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level) VALUES("
        + ownerId + "," + (400 + slot) + "," + slot + "," + uid + ",0,'Material_Core_01',20,'RARE',100.0," + qty + ",0,3,0)");
    return scalar(db, "SELECT id FROM character_inventory WHERE character_id=" + ownerId + " AND item_serial=" + uid);
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void execOn(Connection conn, String sql) throws Exception {
    try (Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static String queryString(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getString(1) : "";
    }
  }

  private static void deleteRecursive(Path dir) throws Exception {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (var stream = Files.walk(dir)) {
      for (Path path : stream.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }

  private static void check(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError("FAIL: " + label);
    }
    checks++;
  }
}

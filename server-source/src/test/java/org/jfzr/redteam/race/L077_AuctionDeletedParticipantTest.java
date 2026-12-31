// 【模块职责】回归验证 L077 拍卖孤儿参与方打款兜底胶囊：覆盖前任出价者硬删、卖家硬删与边界条件下的无异常与金币守恒。
// 【上游入口与下游输出】独立 main 入口在临时 SQLite 库中调用 Phase9Auction 挂牌/出价与 L077_AuctionOrphanCreditGuard 并断言账本与余额。
// 【线程模型与不变量】每次运行使用独立临时目录数据库并在 finally 中关闭资源；验证孤儿双分录借贷归零且全库金币严格守恒。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 L077_AuctionOrphanCreditGuard 或接入 Phase9Auction.creditGoldOrMail 后运行本回归测试。

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.Phase9Auction;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.redteam.guards.L077_AuctionOrphanCreditGuard;
import org.jfzr.redteam.guards.L077_AuctionOrphanCreditGuard.Outcome;

/**
 * Regression suite for L077 orphan auction participant credit fallback and gold conservation.
 */
public final class L077_AuctionDeletedParticipantTest {
  private static final long BASE_EPOCH_SEC = 1_740_000_000L;
  private static int assertions;

  private L077_AuctionDeletedParticipantTest() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l077-auction-orphan-reg-");
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    try (Database db = new Database(dir.resolve("l077.db").toString(), SoloBalance.from(props))) {
      seedBaseSchema(db);
      verifyOutbidAfterPreviousBidderHardDeleted(db);
      verifyBuyoutAfterPreviousBidderHardDeleted(db);
      verifyBuyoutAfterSellerHardDeleted(db);
      verifyNonPositiveAmountEdge(db);
      verifyWalletCapAndSoftDeleteEdges(db);
    }
    System.out.println("PASS: L077_AuctionDeletedParticipantTest assertions=" + assertions);
  }

  private static void verifyOutbidAfterPreviousBidderHardDeleted(Database db) throws Exception {
    insertBlade(db, 1L, 10, 0, 10_001L);
    long listingId =
        Phase9Auction.listItem(db, 1L, 0, 0, 1, 10_000L, 100L, 1, BASE_EPOCH_SEC).listingId();
    long oldBid = 500L;
    long newBid = 1_200L;
    Phase9Auction.placeBid(db, 2L, listingId, oldBid, BASE_EPOCH_SEC + 10L);
    exec(db, "DELETE FROM game_character WHERE id=2");

    long buyerBefore = goldOf(db, 3L);
    long orphanBefore = queryOrphanGold(db);
    String escrow = "escrow:auction:refund:" + listingId + ":" + oldBid;
    String key = "auction:refund:" + listingId + ":" + oldBid;

    Outcome outcome =
        TradeModels.runImmediate(
            db, conn -> applyOutbid(conn, listingId, 2L, oldBid, 3L, newBid, escrow, key));

    check(outcome == Outcome.FORFEITED_TO_ORPHAN, "hard-deleted old bidder must forfeit to orphan");
    long buyerDelta = goldOf(db, 3L) - buyerBefore;
    long orphanDelta = queryOrphanGold(db) - orphanBefore;
    check(buyerDelta == -newBid && orphanDelta == oldBid, "outbid buyer/orphan deltas match");
    check(buyerDelta - oldBid + orphanDelta + newBid == 0L, "outbid gold strictly conserved");
    assertBalancedOrphanJournal(db, escrow);
    check(scalar(db, "SELECT count(*) FROM track2_mail WHERE owner=2") == 0L, "no orphan mail");
    var updated = Phase9Auction.getListing(db, listingId);
    check(updated.currentBid() == newBid && updated.currentBidderId() == 3L, "listing advanced");
  }

  private static Outcome applyOutbid(
      Connection conn,
      long listingId,
      long oldBidderId,
      long oldBid,
      long newBidderId,
      long newBid,
      String escrow,
      String key)
      throws SQLException {
    TradeModels.adjustCharacterCurrency(conn, newBidderId, "gold", -newBid);
    Outcome credit =
        L077_AuctionOrphanCreditGuard.creditOrForfeitToOrphan(
            conn, oldBidderId, oldBid, escrow, "AUCTION_OUTBID_REFUND", key, "拍卖竞价退回", "退回金币");
    updateSql(
        conn, "UPDATE auction_bids SET status='OUTBID' WHERE listing_id=? AND status='ACTIVE'", listingId);
    updateSql(
        conn,
        "INSERT INTO auction_bids(listing_id,bidder_id,bid_amount,created_at,status) VALUES(?,?,?,?,'ACTIVE')",
        listingId, newBidderId, newBid, BASE_EPOCH_SEC + 20L);
    updateSql(
        conn,
        "UPDATE auction_listings SET current_bid=?,current_bidder_id=? WHERE listing_id=? AND status='ACTIVE'",
        newBid, newBidderId, listingId);
    return credit;
  }

  private static void verifyBuyoutAfterPreviousBidderHardDeleted(Database db) throws Exception {
    addCharacter(db, 20L, "oldbidder2", "OldBidderTwo", 20_000L, null);
    insertBlade(db, 1L, 11, 1, 10_002L);
    long buyoutPrice = 10_000L;
    long oldBid = 1_500L;
    var listing = Phase9Auction.listItem(db, 1L, 0, 1, 1, buyoutPrice, 100L, 1, BASE_EPOCH_SEC);
    long listingId = listing.listingId();
    Phase9Auction.placeBid(db, 20L, listingId, oldBid, BASE_EPOCH_SEC + 30L);
    exec(db, "DELETE FROM game_character WHERE id=20");

    long sellerBefore = goldOf(db, 1L);
    long buyerBefore = goldOf(db, 3L);
    long orphanBefore = queryOrphanGold(db);
    long fee = Phase9Auction.calculateFee(buyoutPrice, listing.feeBps());
    long net = Math.subtractExact(buyoutPrice, fee);
    String refundEscrow = "escrow:auction:refund:" + listingId + ":" + oldBid;

    Outcome[] outcomes =
        TradeModels.runImmediate(
            db,
            conn ->
                applyBuyoutWithRefund(
                    conn, listingId, 1L, 20L, 3L, buyoutPrice, oldBid, fee, net, refundEscrow));

    check(outcomes[0] == Outcome.FORFEITED_TO_ORPHAN, "deleted bidder refund routed to orphan");
    check(outcomes[1] == Outcome.WALLET_CREDITED, "existing seller credited directly to wallet");
    long sellerDelta = goldOf(db, 1L) - sellerBefore;
    long buyerDelta = goldOf(db, 3L) - buyerBefore;
    long orphanDelta = queryOrphanGold(db) - orphanBefore;
    check(sellerDelta == net && buyerDelta == -buyoutPrice && orphanDelta == oldBid,
        "buyout deltas match seller net, buyer gross, and orphan refund");
    check(buyerDelta + sellerDelta + fee == 0L, "buyout deal gold conserved");
    check(-oldBid + orphanDelta == 0L, "deleted bidder reservation conserved in orphan escrow");
    assertBalancedOrphanJournal(db, refundEscrow);
    check(scalar(db, "SELECT count(*) FROM track2_mail WHERE owner=20") == 0L, "no orphan mail");
  }

  private static Outcome[] applyBuyoutWithRefund(
      Connection conn,
      long listingId,
      long sellerId,
      long oldBidderId,
      long buyerId,
      long buyoutPrice,
      long oldBid,
      long fee,
      long net,
      String refundEscrow)
      throws SQLException {
    TradeModels.adjustCharacterCurrency(conn, buyerId, "gold", -buyoutPrice);
    Outcome refund =
        L077_AuctionOrphanCreditGuard.creditOrForfeitToOrphan(
            conn,
            oldBidderId,
            oldBid,
            refundEscrow,
            "AUCTION_BUYOUT_OUTBID_REFUND",
            "auction:refund:" + listingId + ":" + oldBid,
            "拍卖竞价退回",
            "退回金币");
    Outcome seller =
        L077_AuctionOrphanCreditGuard.creditOrForfeitToOrphan(
            conn,
            sellerId,
            net,
            "escrow:auction:buyout-proceeds:" + listingId,
            "AUCTION_BUYOUT_PROCEEDS",
            "auction:buyout-proceeds:" + listingId,
            "拍卖售出结算",
            "售出收益");
    updateSql(conn, "UPDATE auction_listings SET status='SOLD' WHERE listing_id=?", listingId);
    updateSql(
        conn, "UPDATE auction_bids SET status='REFUNDED' WHERE listing_id=? AND status='ACTIVE'", listingId);
    recordFeeLedger(conn, listingId, buyoutPrice, fee, net, BASE_EPOCH_SEC + 40L);
    return new Outcome[] {refund, seller};
  }

  private static void verifyBuyoutAfterSellerHardDeleted(Database db) throws Exception {
    addCharacter(db, 30L, "deletedseller", "DeletedSeller", 5_000L, null);
    insertBlade(db, 30L, 12, 0, 10_003L);
    long buyoutPrice = 8_000L;
    var listing = Phase9Auction.listItem(db, 30L, 0, 0, 1, buyoutPrice, 100L, 1, BASE_EPOCH_SEC);
    long listingId = listing.listingId();
    exec(db, "DELETE FROM game_character WHERE id=30");

    long buyerBefore = goldOf(db, 3L);
    long orphanBefore = queryOrphanGold(db);
    long fee = Phase9Auction.calculateFee(buyoutPrice, listing.feeBps());
    long net = Math.subtractExact(buyoutPrice, fee);
    String proceedsEscrow = "escrow:auction:buyout-proceeds:" + listingId;

    Outcome sellerOutcome =
        TradeModels.runImmediate(
            db,
            conn -> {
              TradeModels.adjustCharacterCurrency(conn, 3L, "gold", -buyoutPrice);
              Outcome credit =
                  L077_AuctionOrphanCreditGuard.creditOrForfeitToOrphan(
                      conn,
                      30L,
                      net,
                      proceedsEscrow,
                      "AUCTION_BUYOUT_PROCEEDS",
                      "auction:buyout-proceeds:" + listingId,
                      "拍卖售出结算",
                      "售出收益");
              updateSql(
                  conn, "UPDATE auction_listings SET status='SOLD' WHERE listing_id=?", listingId);
              recordFeeLedger(conn, listingId, buyoutPrice, fee, net, BASE_EPOCH_SEC + 50L);
              return credit;
            });

    check(sellerOutcome == Outcome.FORFEITED_TO_ORPHAN, "hard-deleted seller proceeds forfeit");
    long buyerDelta = goldOf(db, 3L) - buyerBefore;
    long orphanDelta = queryOrphanGold(db) - orphanBefore;
    check(buyerDelta == -buyoutPrice && orphanDelta == net, "buyer and orphan deltas match");
    check(buyerDelta + fee + orphanDelta == 0L, "buyer + fee + orphan escrow strictly conserved");
    assertBalancedOrphanJournal(db, proceedsEscrow);
    check(scalar(db, "SELECT count(*) FROM track2_mail WHERE owner=30") == 0L, "no orphan mail");
  }

  private static void verifyNonPositiveAmountEdge(Database db) throws Exception {
    long orphanBefore = queryOrphanGold(db);
    long journalBefore = scalar(db, "SELECT count(*) FROM economy_double_entry_journal");

    Outcome[] results =
        TradeModels.runImmediate(
            db,
            conn ->
                new Outcome[] {
                  L077_AuctionOrphanCreditGuard.creditOrForfeitToOrphan(
                      conn, 999L, 0L, "escrow:auction:zero", "ZERO_TEST", "auction:zero", "t", "c"),
                  L077_AuctionOrphanCreditGuard.creditOrForfeitToOrphan(
                      conn, 999L, -250L, "escrow:auction:neg", "NEG_TEST", "auction:neg", "t", "c")
                });
    check(results[0] == Outcome.SKIPPED && results[1] == Outcome.SKIPPED, "amount<=0 skipped");
    check(queryOrphanGold(db) == orphanBefore, "amount<=0 does not change orphan escrow");
    check(
        scalar(db, "SELECT count(*) FROM economy_double_entry_journal") == journalBefore,
        "amount<=0 does not write journal entries");
  }

  private static void verifyWalletCapAndSoftDeleteEdges(Database db) throws Exception {
    long orphanBefore = queryOrphanGold(db);
    exec(db, "UPDATE game_character SET gold=" + Integer.MAX_VALUE + " WHERE id=1");
    Outcome capOutcome =
        TradeModels.runImmediate(
            db,
            conn ->
                L077_AuctionOrphanCreditGuard.creditOrForfeitToOrphan(
                    conn, 1L, 777L, "escrow:auction:cap", "WALLET_CAP", "auction:cap:1", "拍卖结算", "满包"));
    check(capOutcome == Outcome.MAIL_DELIVERED, "wallet-capped character receives mail");
    check(goldOf(db, 1L) == Integer.MAX_VALUE, "wallet-capped gold stays at Integer.MAX_VALUE");
    check(queryOrphanGold(db) == orphanBefore, "wallet-capped character not misclassified");
    var auctionMails =
        new MailService(db).listDetailed(1L).stream()
            .filter(m -> "拍卖行".equals(m.senderName()) && "AUCTION".equals(m.mailKind()))
            .toList();
    check(auctionMails.size() == 1 && auctionMails.getFirst().message().gold() == 777,
        "wallet-capped character receives exact 777 gold auction mail");
    check(
        scalar(db, "SELECT count(*) FROM p4_mail_delivery WHERE owner=1 AND source_key='auction:cap:1'")
            == 1L,
        "wallet-capped mail delivery source_key recorded");

    addCharacter(db, 40L, "softdel", "SoftDeleted", 100L, "2026-01-01");
    Outcome softOutcome =
        TradeModels.runImmediate(
            db,
            conn ->
                L077_AuctionOrphanCreditGuard.creditOrForfeitToOrphan(
                    conn, 40L, 300L, "escrow:auction:soft", "SOFT_DEL", "auction:soft:40", "结算", "软删"));
    check(softOutcome == Outcome.WALLET_CREDITED, "soft-deleted character must not be orphan");
    check(goldOf(db, 40L) == 400L, "soft-deleted character wallet credited normally");
    check(queryOrphanGold(db) == orphanBefore, "soft-deleted character leaves orphan untouched");
  }

  private static void assertBalancedOrphanJournal(Database db, String escrowAccount)
      throws Exception {
    long rows =
        scalar(
            db,
            "SELECT count(*) FROM economy_double_entry_journal "
                + "WHERE source_account=? AND sink_account='system:orphan_escrow' AND asset_type='GOLD'",
            escrowAccount);
    long sum =
        scalar(
            db,
            "SELECT coalesce(sum(delta_amount),0) FROM economy_double_entry_journal WHERE source_account=?",
            escrowAccount);
    check(rows == 2L, "orphan double-entry journal must contain debit/credit pair");
    check(sum == 0L, "orphan double-entry journal delta sum must be zero");
  }

  private static void seedBaseSchema(Database db) throws Exception {
    db.applySchema();
    Phase9Endgame.install(db);
    Phase9Auction.installSchema(db);
    addCharacter(db, 1L, "seller1", "SellerOne", 5_000L, null);
    addCharacter(db, 2L, "oldbidder1", "OldBidderOne", 5_000L, null);
    addCharacter(db, 3L, "buyer1", "BuyerOne", 50_000L, null);
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS character_inventory ("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
            + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL,"
            + "item_serial_hi INTEGER DEFAULT 0, item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0,"
            + "grade TEXT DEFAULT 'RARE', durability REAL DEFAULT 95.0, stack_count INTEGER DEFAULT 1,"
            + "equipped INTEGER DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0,"
            + "option_choice TEXT, expire_time TEXT, tab INTEGER NOT NULL DEFAULT 0)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS ItemInfo ("
            + "row_id INTEGER PRIMARY KEY AUTOINCREMENT, Id TEXT, MarketCategory TEXT,"
            + "ItemLevel INTEGER, Grade TEXT, BindType TEXT DEFAULT 'NONE',"
            + "InventoryTab TEXT DEFAULT 'EQUIP_TAB', MaxStackCount INTEGER DEFAULT 1,"
            + "MaxPossessionLimit INTEGER DEFAULT 0, EquipInfo_MaxDurability REAL DEFAULT 100)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS p4_mail_delivery ("
            + "owner INTEGER NOT NULL, source_key TEXT NOT NULL,"
            + "mail_id INTEGER NOT NULL UNIQUE, PRIMARY KEY(owner,source_key))");
    exec(
        db,
        "INSERT INTO ItemInfo(row_id,Id,MarketCategory,ItemLevel,Grade,BindType,InventoryTab) "
            + "VALUES (10,'Equip_Blade_01','Weapon',60,'RARE','NONE','EQUIP_TAB')");
  }

  private static void addCharacter(
      Database db, long id, String login, String name, long gold, String deleteAt) throws Exception {
    try (Connection conn = db.open()) {
      updateSql(conn, "INSERT INTO account(id,login,password_hash) VALUES(?,?,'')", id, login);
      updateSql(
          conn,
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,delete_at) "
              + "VALUES(?,?,0,?,1,70,?,?)",
          id, id, name, gold, deleteAt);
    }
  }

  private static void insertBlade(
      Database db, long characterId, int slotKey, int slotIndex, long serial) throws Exception {
    try (Connection conn = db.open()) {
      updateSql(
          conn,
          "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
              + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level) "
              + "VALUES(?,?,?,?,0,'Equip_Blade_01',10,'RARE',95.0,1,0,0,7)",
          characterId, slotKey, slotIndex, serial);
    }
  }

  private static void recordFeeLedger(
      Connection conn, long listingId, long gross, long fee, long net, long settledAt)
      throws SQLException {
    updateSql(
        conn,
        "INSERT INTO auction_fee_ledger(listing_id,gross_price,fee_amount,net_proceeds,settled_at) VALUES(?,?,?,?,?)",
        listingId, gross, fee, net, settledAt);
  }

  private static long goldOf(Database db, long characterId) throws Exception {
    return scalar(db, "SELECT gold FROM game_character WHERE id=?", characterId);
  }

  private static long queryOrphanGold(Database db) throws Exception {
    if (scalar(
            db, "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='economy_system_account'")
        == 0L) {
      return 0L;
    }
    return scalar(
        db,
        "SELECT coalesce(sum(balance),0) FROM economy_system_account "
            + "WHERE account='system:orphan_escrow' AND asset='GOLD'");
  }

  private static void updateSql(Connection conn, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      ps.executeUpdate();
    }
  }

  private static long scalar(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
    assertions++;
  }
}

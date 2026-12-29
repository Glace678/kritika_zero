// 【职责】用全新 SQLite 核对拍卖可成交报价边界、跨页到期、毒化隔离与后台调度。
// 【输入输出】PhaseDEconomyRegression 创建隔离库，本类通过真实挂牌/竞买/到期入口处理。
// 【不变量】不改游戏报价与手续费；区分未售退件、得标寄件、卖方款项、孤儿角色隔离与调度开关。
// 【验证】分别运行 --listing-buyout-limit、--listing-bid-limit、--listing-expiry-pages、--listing-expiry-poison 和 --listing-wallet-cap。
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import org.jfzr.ServerListenerRun;
import org.jfzr.data.Database;
import org.jfzr.economy.MailService;
import org.jfzr.feature.Phase9Auction;

final class AuctionExpiryAndPriceRegression {
  static void run(Database db, String operation) throws Exception {
    Phase9Auction.installSchema(db);
    switch (operation) {
      case "--listing-buyout-limit" -> priceRange(db, true);
      case "--listing-bid-limit" -> priceRange(db, false);
      case "--listing-expiry-pages" -> expiryPages(db);
      case "--listing-expiry-poison" -> expiryPoisonAndScheduler(db);
      case "--listing-wallet-cap" -> walletCapFallback(db);
      default -> throw new IllegalArgumentException("Unknown listing regression");
    }
    System.out.println("PASS " + operation);
  }

  private static void priceRange(Database db, boolean buyout) throws Exception {
    long invalid = Integer.MAX_VALUE + 1L;
    try {
      long ask = buyout ? invalid : 0;
      long bid = buyout ? 1 : invalid;
      Phase9Auction.listItem(db, 1, 0, 0, 1, ask, bid, 1, 1000);
      throw new AssertionError("Unpayable auction price accepted an item into escrow");
    } catch (IllegalArgumentException expected) {
      require(count(db, "SELECT count(*) FROM auction_listings") == 0, "ordinary refusal changed listings");
      require(count(db, "SELECT count(*) FROM character_inventory WHERE item_serial=1001") == 1,
          "ordinary refusal took the seller's item");
    }
    var edge = Phase9Auction.listItem(db, 1, 0, 0, 1, buyout ? Integer.MAX_VALUE : 0,
        buyout ? 1 : Integer.MAX_VALUE, 1, 1000);
    require((buyout ? edge.buyoutPrice() : edge.startBid()) == Integer.MAX_VALUE,
        "largest supported wallet price lost precision");
    Phase9Auction.cancelListing(db, 1, edge.listingId(), 1001);
  }

  private static void expiryPages(Database db) throws Exception {
    seedOwners(db);
    int winners = 0;
    for (int index = 0; index < 258; index++) {
      long seller = 100 + index / 30;
      int days = index == 257 ? 2 : 1;
      var row = Phase9Auction.listItem(db, seller, 0, index % 30, 1, 0, 1, days, 1000);
      if (index < 257 && index % 17 == 0) {
        Phase9Auction.placeBid(db, 2, row.listingId(), 80, 1100);
        winners++;
      }
    }
    var first = Phase9Auction.settleExpiredListings(db, 87400);
    require(first.wonSettled() == winners && first.expiredReturned() == 257 - winners,
        "lost or duplicated a listing across the 128-row boundary");
    require(first.totalFees() == 4L * winners, "wrong total fee");
    require(count(db, "SELECT count(*) FROM auction_listings WHERE status='ACTIVE'") == 1, "future listing lost");
    require(count(db, "SELECT count(*) FROM track2_mail") == 257 + winners, "wrong delivery count");
    require(count(db, "SELECT sum(net_proceeds) FROM auction_fee_ledger") == 76L * winners, "wrong seller funds");
    require(count(db, "SELECT count(*) FROM auction_bids WHERE status='WON'") == winners, "wrong winners");
    var repeated = Phase9Auction.settleExpiredListings(db, 87400);
    require(repeated.equals(new Phase9Auction.ExpiryReport(0, 0, 0)), "replayed expiry paid again");
    System.out.println("ordinary SQLite listings=258 due=257 winners=" + winners + " fees=" + first.totalFees());
  }

  private static void walletCapFallback(Database db) throws Exception {
    bidRefundWalletCap(db);
    buyoutSellerWalletCap(db);
  }

  private static void bidRefundWalletCap(Database db) throws Exception {
    setGold(db, 3, 20_000L);
    long aliceBefore = count(db, "SELECT gold FROM game_character WHERE id=1");
    long carolBefore = count(db, "SELECT gold FROM game_character WHERE id=3");
    var listed = Phase9Auction.listItem(db, 1, 0, 0, 1, 10_000L, 100L, 1, 1000L);
    long id = listed.listingId();
    Phase9Auction.placeBid(db, 2, id, 100L, 1010L);
    setGold(db, 2, Integer.MAX_VALUE);
    var outbid1 = Phase9Auction.placeBid(db, 3, id, 500L, 1020L);
    require(outbid1.currentBid() == 500L && outbid1.currentBidderId() == 3L,
        "Carol bid should succeed when Bob wallet is at cap");
    require(count(db, "SELECT gold FROM game_character WHERE id=2") == Integer.MAX_VALUE,
        "Bob wallet stays at cap after mail refund");
    require(count(db, "SELECT count(*) FROM auction_bids WHERE listing_id=" + id
        + " AND bidder_id=2 AND bid_amount=100 AND status='OUTBID'") == 1,
        "Bob first bid should be marked OUTBID");
    Phase9Auction.placeBid(db, 2, id, 600L, 1030L);
    setGold(db, 2, Integer.MAX_VALUE);
    var outbid2 = Phase9Auction.placeBid(db, 3, id, 800L, 1040L);
    require(outbid2.currentBid() == 800L && outbid2.currentBidderId() == 3L,
        "Carol second bid should succeed when Bob wallet is at cap again");
    Phase9Auction.placeBid(db, 2, id, 900L, 1050L);
    setGold(db, 2, Integer.MAX_VALUE);
    var sold = Phase9Auction.buyout(db, 3, id, 1060L);
    require("SOLD".equals(sold.status()) && sold.fee() == 500L && sold.netProceeds() == 9500L
        && sold.refundedBidderId() == 2L && sold.refundedAmount() == 900L,
        "Carol buyout should settle with Bob refund fallback");
    long buyerDelta = count(db, "SELECT gold FROM game_character WHERE id=3") - carolBefore;
    long sellerDelta = count(db, "SELECT gold FROM game_character WHERE id=1") - aliceBefore;
    require(buyerDelta == -10_000L && sellerDelta == 9500L && buyerDelta + sellerDelta + sold.fee() == 0L,
        "buyer_delta + seller_delta + fee must conserve gold");
    var bobMails = new MailService(db).listDetailed(2L);
    require(bobMails.size() == 3, "Bob should receive 3 distinct refund mails");
    require(bobMails.stream().allMatch(m -> "拍卖行".equals(m.senderName())), "refund mail sender");
    require(bobMails.stream().mapToLong(m -> m.message().gold()).sum() == 1600L,
        "Bob refund mails must sum to 100 + 600 + 900");
    require(count(db, "SELECT count(*) FROM auction_bids WHERE listing_id=" + id
        + " AND bidder_id=2 AND bid_amount=900 AND status='REFUNDED'") == 1,
        "Bob final bid should be marked REFUNDED");
    require(count(db, "SELECT character_id FROM character_inventory WHERE item_serial=1001") == 3L
        && count(db, "SELECT count(*) FROM character_inventory WHERE item_serial=1001") == 1L,
        "Equip_Blade_01 should move uniquely to Carol");
  }

  private static void buyoutSellerWalletCap(Database db) throws Exception {
    setGold(db, 1, Integer.MAX_VALUE);
    setGold(db, 3, 20_000L);
    var listed = Phase9Auction.listItem(db, 1, 4, 0, 1, 10_000L, 100L, 1, 2000L);
    long id = listed.listingId();
    long totalBefore = totalAssets(db);
    var sold = Phase9Auction.buyout(db, 3, id, 2010L);
    require("SOLD".equals(sold.status()) && sold.fee() == 500L && sold.netProceeds() == 9500L,
        "buyout should succeed when seller wallet is at cap");
    require(count(db, "SELECT gold FROM game_character WHERE id=1") == Integer.MAX_VALUE,
        "Alice wallet remains at Integer.MAX_VALUE");
    var aliceMails = new MailService(db).listDetailed(1L);
    require(aliceMails.size() == 1 && aliceMails.getFirst().message().gold() == 9500
        && "拍卖行".equals(aliceMails.getFirst().senderName()),
        "Alice should receive 9500 gold buyout proceeds via auction mail");
    require(count(db, "SELECT count(*) FROM p4_mail_delivery WHERE owner=1 AND source_key='auction:buyout-proceeds:"
        + id + "'") == 1L, "buyout proceeds mail source key recorded");
    require(count(db, "SELECT fee_amount FROM auction_fee_ledger WHERE listing_id=" + id) == 500L,
        "fee ledger recorded 500 fee");
    require(count(db, "SELECT character_id FROM character_inventory WHERE item_serial=1004") == 3L
        && count(db, "SELECT count(*) FROM character_inventory WHERE item_serial=1004") == 1L,
        "Avatar_Coat_01 should move uniquely to Carol");
    require(totalAssets(db) == totalBefore, "total assets across wallets, unclaimed mail and fees conserved");
  }

  private static long totalAssets(Database db) throws SQLException {
    long wallets = count(db, "SELECT coalesce(sum(gold),0) FROM game_character");
    long mailGold = count(db, "SELECT coalesce(sum(gold),0) FROM track2_mail WHERE claimed=0 AND deleted=0");
    long fees = count(db, "SELECT coalesce(sum(fee_amount),0) FROM auction_fee_ledger");
    return wallets + mailGold + fees;
  }

  private static void setGold(Database db, long characterId, long gold) throws SQLException {
    try (Connection conn = db.open();
        var stmt = conn.prepareStatement("UPDATE game_character SET gold=? WHERE id=?")) {
      stmt.setLong(1, gold);
      stmt.setLong(2, characterId);
      stmt.executeUpdate();
    }
  }

  private static void seedOwners(Database db) throws SQLException {
    String addOwner = "INSERT INTO game_character(id,name,gold,dia,level) VALUES(?,?,0,0,60)";
    String addItem = "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
        + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level)"
        + " VALUES(?,?,?,?,0,'Equip_Blade_01',10,'RARE',95.0,1,0,0,7)";
    try (Connection conn = db.open();
        var owner = conn.prepareStatement(addOwner);
        var item = conn.prepareStatement(addItem)) {
      for (int index = 0; index < 9; index++) {
        owner.setInt(1, 100 + index);
        owner.setString(2, "ExampleSeller" + index);
        owner.executeUpdate();
      }
      for (int index = 0; index < 258; index++) {
        item.setInt(1, 100 + index / 30);
        item.setInt(2, 1 + index % 30);
        item.setInt(3, index % 30);
        item.setInt(4, 50000 + index);
        item.executeUpdate();
      }
    }
  }

  private static void expiryPoisonAndScheduler(Database db) throws Exception {
    scenarioAAndBPoisonIsolationAndConservation(db);
    scenarioCHalfSoftDeletedPreservation(db);
    scenarioTransientFailureIsolation(db);
    scenarioDSchedulerToggleAndShutdown(db);
  }

  private static void scenarioAAndBPoisonIsolationAndConservation(Database db) throws Exception {
    exec(db, "INSERT INTO game_character(id,name,gold,dia,level) VALUES(4,'Dave',5000,1000,60)");
    insertBlade(db, 3, 1, 0, 3001);
    insertBlade(db, 4, 1, 0, 4001);
    long aliceGoldBefore = count(db, "SELECT gold FROM game_character WHERE id=1");
    long bobGoldBefore = count(db, "SELECT gold FROM game_character WHERE id=2");
    var l1 = Phase9Auction.listItem(db, 1L, 0, 0, 1, 0L, 100L, 1, 1000L);
    Phase9Auction.placeBid(db, 2L, l1.listingId(), 300L, 1100L);
    var l2 = Phase9Auction.listItem(db, 3L, 0, 0, 1, 0L, 100L, 1, 1000L);
    var l3 = Phase9Auction.listItem(db, 4L, 0, 0, 1, 0L, 100L, 1, 1000L);
    exec(db, "UPDATE game_character SET delete_at='2026-01-01' WHERE id=4");

    var report = Phase9Auction.settleExpiredListings(db, 90_000L);
    require(report.wonSettled() == 1 && report.expiredReturned() == 1 && report.totalFees() == 15L,
        "unexpected poisoned batch report: " + report);
    require("SOLD".equals(Phase9Auction.getListing(db, l1.listingId()).status()), "L1 must be SOLD");
    require("EXPIRED".equals(Phase9Auction.getListing(db, l2.listingId()).status()), "L2 must be EXPIRED");
    require("EXPIRED".equals(Phase9Auction.getListing(db, l3.listingId()).status()), "L3 must be EXPIRED");
    require(count(db, "SELECT count(*) FROM auction_listings WHERE status='ACTIVE'") == 0,
        "no active listings may remain");
    require(Phase9Auction.settleExpiredListings(db, 90_000L).equals(new Phase9Auction.ExpiryReport(0, 0, 0)),
        "replayed expiry must be idempotent");

    claimAllMail(db, 1L);
    claimAllMail(db, 2L);
    claimAllMail(db, 3L);
    long sellerDelta = count(db, "SELECT gold FROM game_character WHERE id=1") - aliceGoldBefore;
    long buyerDelta = count(db, "SELECT gold FROM game_character WHERE id=2") - bobGoldBefore;
    long fee = count(db, "SELECT sum(fee_amount) FROM auction_fee_ledger");
    require(buyerDelta == -300L && sellerDelta == 285L && fee == 15L,
        "unexpected deltas buyer=" + buyerDelta + " seller=" + sellerDelta + " fee=" + fee);
    require(buyerDelta + sellerDelta + fee == 0L, "gold conservation violated");
    require(count(db, "SELECT count(*) FROM auction_fee_ledger") == 1L, "only L1 fee should be logged");
    require(count(db, "SELECT count(*) FROM character_inventory WHERE character_id=2 AND item_serial=1001") == 1L,
        "Bob must hold L1 blade UID 1001");
    require(count(db, "SELECT count(*) FROM character_inventory WHERE character_id=3 AND item_serial=3001") == 1L,
        "Carol must hold L2 blade UID 3001");
    require(count(db, "SELECT count(*) FROM character_inventory WHERE item_serial IN (1001,3001)") == 2L,
        "normal blades must have unique UIDs without duplication");
  }

  private static void scenarioCHalfSoftDeletedPreservation(Database db) throws Exception {
    exec(db, "INSERT INTO game_character(id,name,gold,dia,level) VALUES(5,'Eve',5000,1000,60),(6,'Frank',5000,1000,60)");
    insertBlade(db, 5, 1, 0, 5001);
    insertBlade(db, 1, 9, 3, 5002);
    insertBlade(db, 5, 2, 1, 5003);
    // Case 1: Active bidder (Bob=2) + soft-deleted seller (Eve=5)
    var sellerDeleted = Phase9Auction.listItem(db, 5L, 0, 0, 1, 0L, 100L, 1, 100_000L);
    Phase9Auction.placeBid(db, 2L, sellerDeleted.listingId(), 400L, 100_100L);
    // Case 2: Active seller (Alice=1) + soft-deleted bidder (Frank=6)
    var bidderDeleted = Phase9Auction.listItem(db, 1L, 0, 3, 1, 0L, 100L, 1, 100_000L);
    Phase9Auction.placeBid(db, 6L, bidderDeleted.listingId(), 200L, 100_100L);
    // Case 3: Both seller (Eve=5) and bidder (Frank=6) soft-deleted
    var bothDeleted = Phase9Auction.listItem(db, 5L, 0, 1, 1, 0L, 100L, 1, 100_000L);
    Phase9Auction.placeBid(db, 6L, bothDeleted.listingId(), 200L, 100_100L);
    exec(db, "UPDATE game_character SET delete_at='2026-01-02' WHERE id IN (5,6)");

    var report = Phase9Auction.settleExpiredListings(db, 200_000L);
    require(report.wonSettled() == 1 && report.expiredReturned() == 1 && report.totalFees() == 20L,
        "unexpected half-deleted report: " + report);
    require("SOLD".equals(Phase9Auction.getListing(db, sellerDeleted.listingId()).status()),
        "active bidder listing must settle SOLD");
    require("EXPIRED".equals(Phase9Auction.getListing(db, bidderDeleted.listingId()).status()),
        "soft-deleted bidder listing must settle EXPIRED");
    require("EXPIRED".equals(Phase9Auction.getListing(db, bothDeleted.listingId()).status()),
        "both-deleted listing must settle EXPIRED");
    require(count(db, "SELECT fee_amount FROM auction_fee_ledger WHERE listing_id=" + sellerDeleted.listingId()) == 20L,
        "fee ledger must record active-bidder win");
    claimAllMail(db, 2L);
    claimAllMail(db, 1L);
    require(count(db, "SELECT count(*) FROM character_inventory WHERE character_id=2 AND item_serial=5001") == 1L,
        "active bidder Bob must receive item 5001");
    require(count(db, "SELECT count(*) FROM character_inventory WHERE character_id=1 AND item_serial=5002") == 1L,
        "active seller Alice must recover item 5002");
  }

  private static void scenarioTransientFailureIsolation(Database db) throws Exception {
    insertBlade(db, 3, 3, 2, 5501);
    insertBlade(db, 3, 4, 3, 5502);
    var failing = Phase9Auction.listItem(db, 3L, 0, 2, 1, 0L, 100L, 1, 200_000L);
    var healthy = Phase9Auction.listItem(db, 3L, 0, 3, 1, 0L, 100L, 1, 200_000L);
    exec(db, "CREATE TRIGGER tr_fail_one_listing BEFORE UPDATE ON auction_listings"
        + " WHEN OLD.listing_id=" + failing.listingId()
        + " BEGIN SELECT RAISE(ABORT, 'simulated transient write failure'); END");
    try {
      var first = Phase9Auction.settleExpiredListings(db, 300_000L);
      require(first.expiredReturned() == 1 && first.wonSettled() == 0,
          "healthy sibling must still settle when one listing fails: " + first);
      require("ACTIVE".equals(Phase9Auction.getListing(db, failing.listingId()).status()),
          "failed listing must roll back to ACTIVE");
      require("EXPIRED".equals(Phase9Auction.getListing(db, healthy.listingId()).status()),
          "sibling listing after failed one must settle EXPIRED");
    } finally {
      exec(db, "DROP TRIGGER IF EXISTS tr_fail_one_listing");
    }
    var retry = Phase9Auction.settleExpiredListings(db, 300_000L);
    require(retry.expiredReturned() == 1 && retry.wonSettled() == 0,
        "previously failed listing must settle on next tick: " + retry);
    require("EXPIRED".equals(Phase9Auction.getListing(db, failing.listingId()).status()),
        "retried listing must become EXPIRED");
  }

  private static void scenarioDSchedulerToggleAndShutdown(Database db) throws Exception {
    insertBlade(db, 3, 2, 1, 6001);
    long pastStart = Instant.now().getEpochSecond() - 90_000L;
    var dueListing = Phase9Auction.listItem(db, 3L, 0, 1, 1, 0L, 50L, 1, pastStart);
    String prevToggle = System.getProperty(ServerListenerRun.AUCTION_EXPIRY_SCHEDULER_PROP);
    String prevInterval = System.getProperty(ServerListenerRun.AUCTION_EXPIRY_INTERVAL_PROP);
    try {
      System.setProperty(ServerListenerRun.AUCTION_EXPIRY_INTERVAL_PROP, "1");
      require(ServerListenerRun.auctionExpiryIntervalSec() == 5L, "interval must clamp to >= 5s");
      System.setProperty(ServerListenerRun.AUCTION_EXPIRY_SCHEDULER_PROP, "false");
      require(ServerListenerRun.startAuctionExpirySchedulerIfEnabled(db) == null,
          "disabled scheduler must not start");
      require("ACTIVE".equals(Phase9Auction.getListing(db, dueListing.listingId()).status()),
          "disabled scheduler must not settle expired listing");

      System.setProperty(ServerListenerRun.AUCTION_EXPIRY_SCHEDULER_PROP, "true");
      var scheduler = ServerListenerRun.startAuctionExpirySchedulerIfEnabled(db);
      require(scheduler != null && scheduler.isRunning() && scheduler.intervalSec() == 5L,
          "enabled scheduler must start with clamped interval");
      try {
        awaitListingStatus(db, dueListing.listingId(), "EXPIRED", 3000L);
      } finally {
        scheduler.close();
        scheduler.close();
      }
      require(!scheduler.isRunning(), "closed scheduler must not be running");
    } finally {
      restoreProp(ServerListenerRun.AUCTION_EXPIRY_SCHEDULER_PROP, prevToggle);
      restoreProp(ServerListenerRun.AUCTION_EXPIRY_INTERVAL_PROP, prevInterval);
    }
  }

  private static void awaitListingStatus(Database db, long listingId, String expected, long timeoutMs)
      throws Exception {
    long deadline = System.currentTimeMillis() + timeoutMs;
    while (System.currentTimeMillis() < deadline) {
      if (expected.equals(Phase9Auction.getListing(db, listingId).status())) {
        return;
      }
      Thread.sleep(25L);
    }
    throw new AssertionError("Timed out waiting for listing " + listingId + " status=" + expected);
  }

  private static void claimAllMail(Database db, long characterId) throws Exception {
    var mail = new MailService(db);
    for (var detail : mail.listDetailed(characterId)) {
      if (!detail.message().claimed()) {
        mail.claimDetailed(characterId, detail.message().id());
      }
    }
  }

  private static void insertBlade(Database db, long owner, int slotKey, int slotIndex, long serial)
      throws SQLException {
    String sql = "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
        + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level)"
        + " VALUES(?,?,?,?,0,'Equip_Blade_01',10,'RARE',95.0,1,0,0,7)";
    try (Connection conn = db.open(); var stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, owner);
      stmt.setInt(2, slotKey);
      stmt.setInt(3, slotIndex);
      stmt.setLong(4, serial);
      stmt.executeUpdate();
    }
  }

  private static void exec(Database db, String sql) throws SQLException {
    try (Connection conn = db.open(); var stmt = conn.createStatement()) {
      stmt.execute(sql);
    }
  }

  private static void restoreProp(String key, String value) {
    if (value == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, value);
    }
  }

  private static long count(Database db, String sql) throws SQLException {
    try (var conn = db.open();
        var stmt = conn.createStatement();
        var rows = stmt.executeQuery(sql)) {
      if (!rows.next()) {
        throw new SQLException("Expected one aggregate row");
      }
      return rows.getLong(1);
    }
  }

  private static void require(boolean ok, String reason) {
    if (!ok) {
      throw new AssertionError(reason);
    }
  }
}

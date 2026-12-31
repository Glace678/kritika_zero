// 【职责】用全新 SQLite 核对拍卖可成交报价边界、跨页到期、毒化隔离与后台调度。
// 【输入输出】PhaseDEconomyRegression 创建隔离库，本类通过真实挂牌/竞买/到期入口处理。
// 【不变量】不改游戏报价与手续费；区分未售退件、得标寄件、卖方款项、孤儿角色隔离与调度开关。
// 【验证】分别运行 --listing-buyout-limit、--listing-bid-limit、--listing-expiry-pages、--listing-expiry-poison、--listing-wallet-cap 和 --listing-wire-stack-limit。
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import org.jfzr.ServerListenerRun;
import java.sql.Statement;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.MailService;
import org.jfzr.feature.Phase9Auction;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.feature.Phase9GameplayRouter;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;

final class AuctionExpiryAndPriceRegression {
  static void run(Database db, String operation) throws Exception {
    Phase9Auction.installSchema(db);
    switch (operation) {
      case "--listing-buyout-limit" -> priceRange(db, true);
      case "--listing-bid-limit" -> priceRange(db, false);
      case "--listing-expiry-pages" -> expiryPages(db);
      case "--listing-expiry-poison" -> expiryPoisonAndScheduler(db);
      case "--listing-wallet-cap" -> walletCapFallback(db);
      case "--listing-wire-stack-limit" -> wireStackAndUnifiedLimit();
      case "--listing-expiry-mail-collision" -> AuctionHistoryRegression.staleMailReceipt(db, false);
      case "--listing-expiry-proceeds-collision" -> AuctionHistoryRegression.staleMailReceipt(db, true);
      case "--listing-bid-insert-ignored", "--listing-bid-insert-deleted", "--listing-bid-close-ignored",
          "--listing-bid-listing-rewritten", "--listing-buyout-fee-ignored", "--listing-buyout-bid-ignored",
          "--listing-expiry-fee-ignored", "--listing-expiry-fee-deleted",
          "--listing-expiry-status-ignored", "--listing-expiry-status-rewritten" -> AuctionHistoryRegression.atomicHistory(db, operation);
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
    scenarioHardDeletedSellerOrphanEscrowAndMetadataCleanup(db);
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
    require(report.wonSettled() == 1 && report.expiredReturned() == 2 && report.totalFees() == 15L,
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
    // Soft-deleted seller Dave still received his unbid expired item via system escrow mail.
    require(count(db, "SELECT count(*) FROM track2_mail WHERE owner=4 AND claimed=0 AND deleted=0") == 1L,
        "soft-deleted seller Dave must receive unbid expiry return mail");
    exec(db, "UPDATE game_character SET delete_at=NULL WHERE id=4");
    claimAllMail(db, 4L);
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
    require(count(db, "SELECT count(*) FROM character_inventory WHERE character_id=4 AND item_serial=4001") == 1L,
        "restored soft-deleted seller Dave must recover L3 blade UID 4001");
    require(count(db, "SELECT count(*) FROM character_inventory WHERE item_serial IN (1001,3001,4001)") == 3L,
        "blades must have unique UIDs without duplication");
  }

  private static void scenarioCHalfSoftDeletedPreservation(Database db) throws Exception {
    exec(db, "INSERT INTO game_character(id,name,gold,dia,level) VALUES(5,'Eve',5000,1000,60),(6,'Frank',5000,1000,60)");
    insertBlade(db, 5, 1, 0, 5001);
    insertBlade(db, 1, 9, 3, 5002);
    insertBlade(db, 5, 2, 1, 5003);
    long bobBefore = count(db, "SELECT gold FROM game_character WHERE id=2");
    long eveBefore = count(db, "SELECT gold FROM game_character WHERE id=5");
    long frankBefore = count(db, "SELECT gold FROM game_character WHERE id=6");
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
    require(report.wonSettled() == 1 && report.expiredReturned() == 2 && report.totalFees() == 20L,
        "unexpected half-deleted report: " + report);
    require("SOLD".equals(Phase9Auction.getListing(db, sellerDeleted.listingId()).status()),
        "active bidder listing must settle SOLD");
    require("EXPIRED".equals(Phase9Auction.getListing(db, bidderDeleted.listingId()).status()),
        "soft-deleted bidder listing must settle EXPIRED");
    require("EXPIRED".equals(Phase9Auction.getListing(db, bothDeleted.listingId()).status()),
        "both-deleted listing must settle EXPIRED");
    require(count(db, "SELECT fee_amount FROM auction_fee_ledger WHERE listing_id=" + sellerDeleted.listingId()) == 20L,
        "fee ledger must record active-bidder win");
    require(count(db, "SELECT count(*) FROM track2_mail WHERE owner=5 AND claimed=0 AND deleted=0") == 2L,
        "soft-deleted seller Eve must receive won proceeds mail and expired return mail");
    require(count(db, "SELECT coalesce(sum(gold),0) FROM track2_mail WHERE owner=5 AND claimed=0 AND deleted=0") == 380L,
        "soft-deleted seller Eve must receive 380 gold net proceeds mail");
    require(count(db, "SELECT coalesce(sum(gold),0) FROM track2_mail WHERE owner=6 AND claimed=0 AND deleted=0") == 400L,
        "soft-deleted bidder Frank must receive both 200 gold bid refund mails");

    claimAllMail(db, 2L);
    claimAllMail(db, 1L);
    exec(db, "UPDATE game_character SET delete_at=NULL WHERE id IN (5,6)");
    claimAllMail(db, 5L);
    claimAllMail(db, 6L);
    require(count(db, "SELECT count(*) FROM character_inventory WHERE character_id=2 AND item_serial=5001") == 1L,
        "active bidder Bob must receive item 5001");
    require(count(db, "SELECT count(*) FROM character_inventory WHERE character_id=1 AND item_serial=5002") == 1L,
        "active seller Alice must recover item 5002");
    require(count(db, "SELECT count(*) FROM character_inventory WHERE character_id=5 AND item_serial=5003") == 1L,
        "restored soft-deleted seller Eve must recover item 5003");
    long bobDelta = count(db, "SELECT gold FROM game_character WHERE id=2") - bobBefore;
    long eveDelta = count(db, "SELECT gold FROM game_character WHERE id=5") - eveBefore;
    long frankDelta = count(db, "SELECT gold FROM game_character WHERE id=6") - frankBefore;
    require(bobDelta == -400L && eveDelta == 380L && frankDelta == 0L && bobDelta + eveDelta + 20L == 0L,
        "soft-deleted seller/bidder gold must conserve strictly");
  }

  private static void scenarioHardDeletedSellerOrphanEscrowAndMetadataCleanup(Database db)
      throws Exception {
    exec(db, "INSERT INTO game_character(id,name,gold,dia,level) VALUES"
        + "(7,'Grace',5000,0,60),(8,'Heidi',5000,0,60),(9,'Ivan',5000,0,60)");
    insertBlade(db, 7, 1, 0, 7001);
    insertBlade(db, 7, 2, 1, 7002);
    insertBlade(db, 8, 1, 0, 7003);
    long inv7001 = count(db, "SELECT id FROM character_inventory WHERE item_serial=7001");
    long inv7002 = count(db, "SELECT id FROM character_inventory WHERE item_serial=7002");
    long inv7003 = count(db, "SELECT id FROM character_inventory WHERE item_serial=7003");
    seedEnchantAndPity(db, 7L, inv7001, 7001L, "ENCH_ORPHAN_UNBID", "OrphanUnbid");
    seedEnchantAndPity(db, 7L, inv7002, 7002L, "ENCH_ORPHAN_WON", "OrphanWon");
    seedEnchantAndPity(db, 8L, inv7003, 7003L, "ENCH_ORPHAN_BOTH", "OrphanBoth");

    long bobBefore = count(db, "SELECT gold FROM game_character WHERE id=2");
    // 1. Hard-deleted seller unbid expiry -> EXPIRED + escrow metadata discarded.
    var unbidHard = Phase9Auction.listItem(db, 7L, 0, 0, 1, 0L, 100L, 1, 150_000L);
    // 2. Hard-deleted seller won by active bidder Bob -> SOLD + Bob gets item w/ enchant + net to orphan escrow.
    var wonHard = Phase9Auction.listItem(db, 7L, 0, 1, 1, 0L, 100L, 1, 150_000L);
    Phase9Auction.placeBid(db, 2L, wonHard.listingId(), 2000L, 150_100L);
    // 3. Hard-deleted seller + hard-deleted bidder -> EXPIRED + bid to orphan escrow + metadata discarded.
    var bothHard = Phase9Auction.listItem(db, 8L, 0, 0, 1, 0L, 100L, 1, 150_000L);
    Phase9Auction.placeBid(db, 9L, bothHard.listingId(), 500L, 150_100L);

    require(count(db, "SELECT count(*) FROM economy_escrow_enchants WHERE item_uid IN (7001,7002,7003)") == 3L,
        "all three listed items must have escrow enchant snapshots before expiry");
    require(count(db, "SELECT count(*) FROM economy_escrow_dice_reforge WHERE item_uid IN (7001,7002,7003)") == 3L
        && count(db, "SELECT count(*) FROM economy_escrow_given_name WHERE item_uid IN (7001,7002,7003)") == 3L,
        "all three listed items must have dice_reforge and given_name snapshots before expiry");
    exec(db, "DELETE FROM game_character WHERE id IN (7,8,9)");

    long orphanBefore = queryOrphanGold(db);
    var report = Phase9Auction.settleExpiredListings(db, 250_000L);
    require(report.wonSettled() == 1 && report.expiredReturned() == 0 && report.totalFees() == 100L,
        "unexpected hard-deleted settlement report: " + report);
    require("EXPIRED".equals(Phase9Auction.getListing(db, unbidHard.listingId()).status()),
        "hard-deleted unbid listing must be EXPIRED");
    require("SOLD".equals(Phase9Auction.getListing(db, wonHard.listingId()).status()),
        "hard-deleted won listing must be SOLD");
    require("EXPIRED".equals(Phase9Auction.getListing(db, bothHard.listingId()).status()),
        "hard-deleted both listing must be EXPIRED");
    require(count(db, "SELECT count(*) FROM track2_mail WHERE owner IN (7,8,9)") == 0L,
        "no mail may be created for hard-deleted characters");
    String[] allEscrowTables = {
        "economy_escrow_enchants", "economy_escrow_pity", "economy_escrow_dye",
        "economy_escrow_instance_status", "economy_escrow_jewel_sockets",
        "economy_escrow_star_engrave", "economy_escrow_star_engrave_pieces",
        "economy_escrow_base_status", "economy_escrow_dice_reforge",
        "economy_escrow_given_name"
    };
    for (String table : allEscrowTables) {
      require(count(db, "SELECT count(*) FROM " + table + " WHERE item_uid IN (7001,7003)") == 0L,
          "forfeited hard-deleted listings must discard all snapshots in " + table);
    }

    // Re-escrowing a discarded UID (7001) must succeed without throwing IllegalStateException.
    insertBlade(db, 3, 25, 25, 7001);
    var reEscrow = Phase9Auction.listItem(db, 3L, 0, 25, 1, 500L, 0L, 1, 250_010L);
    Phase9Auction.cancelListing(db, 3L, reEscrow.listingId(), 250_020L);
    exec(db, "DELETE FROM character_inventory WHERE character_id=3 AND item_serial=7001");

    long orphanAfter = queryOrphanGold(db);
    require(orphanAfter - orphanBefore == 1900L + 500L,
        "orphan escrow must receive 1900 net proceeds + 500 orphan bid, actual delta="
            + (orphanAfter - orphanBefore));
    require(count(db, "SELECT count(*) FROM economy_double_entry_journal WHERE source_account='escrow:auction:proceeds:"
        + wonHard.listingId() + "' AND sink_account='system:orphan_escrow' AND asset_type='GOLD'") == 2L,
        "orphan proceeds double-entry debit/credit pair must be recorded");
    require(count(db, "SELECT coalesce(sum(delta_amount),0) FROM economy_double_entry_journal WHERE source_account='escrow:auction:proceeds:"
        + wonHard.listingId() + "'") == 0L,
        "orphan proceeds double-entry journal must sum to zero");

    // Active bidder Bob claims won item 7002 and preserves its enchant & pity metadata.
    claimAllMail(db, 2L);
    long bobItemRow = count(db, "SELECT id FROM character_inventory WHERE character_id=2 AND item_serial=7002");
    require(bobItemRow > 0L, "Bob must receive item 7002 from hard-deleted seller");
    require(count(db, "SELECT count(*) FROM character_item_enchants WHERE inventory_id=" + bobItemRow
        + " AND enchant_id='ENCH_ORPHAN_WON'") == 1L,
        "Bob must preserve enchant metadata on won item from hard-deleted seller");
    require(count(db, "SELECT count(*) FROM p12_dice_reforge_state WHERE character_id=2 AND instance_id="
        + bobItemRow) == 1L,
        "Bob must preserve dice_reforge metadata on won item from hard-deleted seller");
    require(count(db, "SELECT count(*) FROM p12_equipment_given_name WHERE character_id=2 AND item_serial=7002"
        + " AND given_name='OrphanWon'") == 1L
        && count(db, "SELECT count(*) FROM p12_equipment_given_name WHERE character_id=7 AND item_serial=7002") == 0L,
        "Bob must preserve given_name metadata on won item with zero seller orphan");
    for (String table : allEscrowTables) {
      require(count(db, "SELECT count(*) FROM " + table + " WHERE item_uid=7002") == 0L,
          "claimed item escrow metadata must be consumed with zero residual in " + table);
    }
    long bobDelta = count(db, "SELECT gold FROM game_character WHERE id=2") - bobBefore;
    require(bobDelta == -2000L && bobDelta + 100L + 1900L == 0L,
        "hard-deleted seller won auction must conserve gold (buyer + fee + orphanEscrow == 0)");

    // Replay scan must be strictly idempotent.
    var replay = Phase9Auction.settleExpiredListings(db, 250_000L);
    require(replay.equals(new Phase9Auction.ExpiryReport(0, 0, 0)),
        "replay scan after hard-deleted settlement must be idempotent");
    require(queryOrphanGold(db) == orphanAfter,
        "replay scan must not duplicate orphan escrow credits");
  }

  private static void seedEnchantAndPity(
      Database db, long ownerId, long invId, long serial, String enchantId, String givenName)
      throws SQLException {
    exec(db, "CREATE TABLE IF NOT EXISTS character_item_enchants ("
        + "character_id INTEGER NOT NULL, inventory_id INTEGER NOT NULL, slot_index INTEGER NOT NULL,"
        + "enchant_id TEXT NOT NULL, scroll_item_id TEXT NOT NULL, grade TEXT NOT NULL DEFAULT '',"
        + "stat_key TEXT NOT NULL DEFAULT '', increase_type TEXT NOT NULL DEFAULT 'PLUS',"
        + "stat_value REAL NOT NULL DEFAULT 0.0, relative_rate REAL NOT NULL DEFAULT 0.0,"
        + "market_product_id INTEGER NOT NULL DEFAULT 0, applied_at INTEGER NOT NULL,"
        + "PRIMARY KEY(inventory_id, slot_index))");
    exec(db, "CREATE TABLE IF NOT EXISTS solo_enhance_blessing ("
        + "character_id INTEGER NOT NULL, instance_id INTEGER NOT NULL, misses INTEGER NOT NULL,"
        + "PRIMARY KEY(character_id, instance_id))");
    exec(db, "CREATE TABLE IF NOT EXISTS p12_dice_reforge_state ("
        + "character_id INTEGER NOT NULL, instance_id INTEGER NOT NULL, option_slot INTEGER NOT NULL,"
        + "event_option_id TEXT NOT NULL, reforge_count INTEGER NOT NULL DEFAULT 1,"
        + "updated_at INTEGER NOT NULL, PRIMARY KEY(character_id, instance_id, option_slot))");
    exec(db, "CREATE TABLE IF NOT EXISTS p12_equipment_given_name ("
        + "character_id INTEGER NOT NULL, item_serial INTEGER NOT NULL,"
        + "given_name TEXT NOT NULL, updated_at INTEGER NOT NULL,"
        + "PRIMARY KEY(character_id, item_serial))");
    exec(db, "INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,enchant_id,"
        + "scroll_item_id,grade,stat_key,increase_type,stat_value,relative_rate,market_product_id,applied_at) "
        + "VALUES(" + ownerId + "," + invId + ",0,'" + enchantId + "','SCROLL_TEST','RARE','ATK','PLUS',42.0,0.1,1,1700000000)");
    exec(db, "INSERT INTO solo_enhance_blessing(character_id,instance_id,misses) VALUES("
        + ownerId + "," + invId + ",3)");
    exec(db, "INSERT INTO p12_dice_reforge_state(character_id,instance_id,option_slot,"
        + "event_option_id,reforge_count,updated_at) VALUES("
        + ownerId + "," + invId + ",0,'EVT_ORPHAN_CRIT',2,1700000001)");
    exec(db, "INSERT INTO p12_equipment_given_name(character_id,item_serial,given_name,updated_at) "
        + "VALUES(" + ownerId + "," + serial + ",'" + givenName + "',1700000002)");
  }

  private static long queryOrphanGold(Database db) throws SQLException {
    if (count(db, "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='economy_system_account'") == 0L) {
      return 0L;
    }
    return count(db,
        "SELECT coalesce(sum(balance),0) FROM economy_system_account WHERE account='system:orphan_escrow' AND asset='GOLD'");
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

  static void wireStackAndUnifiedLimit() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-auction-wire-stack-");
    Path dbPath = dir.resolve("wire.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      seedWireMarket(db);
      Phase9Endgame.install(db);
      Phase9Auction.installSchema(db);
      Clock clock = Clock.fixed(Instant.ofEpochSecond(1_800_000_000L), ZoneOffset.UTC);
      var alice = new Phase9Endgame(db, 1L, dir.toString(), clock);
      var bob = new Phase9Endgame(db, 2L, dir.toString(), clock);
      verifyWireStackBuyout(db, alice, bob);
      verifyUnifiedListingLimit(db, alice);
    }
  }

  private static void verifyWireStackBuyout(
      Database db, Phase9Endgame alice, Phase9Endgame bob) throws Exception {
    require(market(alice, 0x7373, "Consume_Potion_01", 1, 0, 400L, 0, 5) == 0,
        "multi-stack consumable listing rejected");
    long listingId = count(db, "SELECT listing_id FROM auction_listings WHERE item_id='Consume_Potion_01' AND status='ACTIVE'");
    long displayed = -1_000_000_000L - listingId;
    require(count(db, "SELECT stack_count FROM auction_listings WHERE listing_id=" + listingId) == 5,
        "escrowed stack count mismatch");
    require(count(db, "SELECT coalesce(sum(stack_count),0) FROM character_inventory WHERE character_id=1 AND tab=1 AND slot_index=0") == 0,
        "seller slot 0 stack not deducted");
    require(market(bob, 0x3356, displayed, 1) != 0, "partial buyout of multi-stack listing must be rejected");
    require(count(db, "SELECT count(*) FROM auction_listings WHERE listing_id=" + listingId + " AND status='ACTIVE'") == 1,
        "partial buyout mutated listing status");
    require(count(db, "SELECT gold FROM game_character WHERE id=1") == 5000
        && count(db, "SELECT gold FROM game_character WHERE id=2") == 5000,
        "partial buyout mutated wallets");
    require(market(bob, 0x3356, displayed, 5) == 0, "full-stack buyout of multi-stack listing rejected");
    long sellerDelta = count(db, "SELECT gold FROM game_character WHERE id=1") - 5000L;
    long buyerDelta = count(db, "SELECT gold FROM game_character WHERE id=2") - 5000L;
    long fee = count(db, "SELECT fee_amount FROM auction_fee_ledger WHERE listing_id=" + listingId);
    require(buyerDelta == -400L && sellerDelta == 380L && fee == 20L && buyerDelta + sellerDelta + fee == 0L,
        "multi-stack buyout gold conservation failed");
    require(count(db, "SELECT coalesce(sum(stack_count),0) FROM character_inventory WHERE character_id=2 AND item_id='Consume_Potion_01'") == 5,
        "buyer did not receive full stack of 5");
    require(count(db, "SELECT coalesce(sum(stack_count),0) FROM character_inventory WHERE item_id='Consume_Potion_01'") == 25,
        "total consumable stack count not conserved");
    require(market(bob, 0x3356, displayed, 5) != 0, "duplicate full-stack buyout accepted");
  }

  private static void verifyUnifiedListingLimit(Database db, Phase9Endgame alice) throws Exception {
    for (int i = 0; i < 16; i++) {
      require(market(alice, 0x7373, "Material_Ore_01", 3, 0, 50L, 0, 1) == 0,
          "legacy material listing " + i + " failed");
    }
    for (int i = 0; i < 16; i++) {
      require(market(alice, 0x7373, "Consume_Potion_01", 1, 1, 100L, 0, 1) == 0,
          "full auction listing " + i + " failed");
    }
    require(activeAcrossTables(db, 1L) == 32L, "expected 32 combined active listings");
    require(market(alice, 0x7373, "Material_Ore_01", 3, 0, 50L, 0, 1) != 0,
        "33rd legacy material listing accepted across tables");
    require(market(alice, 0x7373, "Consume_Potion_01", 1, 1, 100L, 0, 1) != 0,
        "33rd full auction listing via wire accepted across tables");
    try {
      Phase9Auction.listItem(db, 1L, 1, 1, 1, 100L, 0L, 1, 1_800_000_000L);
      throw new AssertionError("33rd Phase9Auction.listItem accepted across tables");
    } catch (IllegalArgumentException expected) {
      require(activeAcrossTables(db, 1L) == 32L, "refused 33rd listing mutated active count");
    }
    require(count(db, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=3 AND slot_index=0") == 4
        && count(db, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=1 AND slot_index=1") == 4,
        "refused 33rd listings deducted inventory");
    long legacyOid = count(db, "SELECT min(oid) FROM p9_trades WHERE owner=1 AND qty>0");
    require(market(alice, 0x9E6C, -legacyOid) == 0, "cancel legacy listing failed");
    require(activeAcrossTables(db, 1L) == 31L, "cancel did not drop combined active count to 31");
    require(market(alice, 0x7373, "Consume_Potion_01", 1, 1, 100L, 0, 1) == 0,
        "replacement listing after cancel failed");
    require(activeAcrossTables(db, 1L) == 32L, "combined active count did not return to 32");
    require(market(alice, 0x7373, "Material_Ore_01", 3, 0, 50L, 0, 1) != 0,
        "33rd listing after cancel/relist accepted");
  }

  private static long activeAcrossTables(Database db, long sellerId) throws SQLException {
    return count(db, "SELECT count(*) FROM p9_trades WHERE owner=" + sellerId + " AND qty>0")
        + count(db, "SELECT count(*) FROM auction_listings WHERE seller_id=" + sellerId + " AND status='ACTIVE'");
  }

  private static void seedWireMarket(Database db) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character (id INTEGER PRIMARY KEY, name TEXT, gold INTEGER, dia INTEGER, level INTEGER DEFAULT 60)");
      st.execute("CREATE TABLE inventory_tab_map (tab_value INTEGER PRIMARY KEY, code TEXT, scope TEXT DEFAULT 'SHARED')");
      st.execute("INSERT INTO inventory_tab_map(tab_value,code) VALUES (0,'EQUIPMENT_TAB'),(1,'CONSUME_TAB'),(2,'QUEST_TAB'),(3,'MATERIAL_TAB'),(4,'AVATAR_TAB')");
      st.execute("CREATE TABLE character_inventory (id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, slot_key INTEGER, slot_index INTEGER, item_serial INTEGER, item_serial_hi INTEGER DEFAULT 0, item_id TEXT, item_row_id INTEGER, grade TEXT, durability REAL, stack_count INTEGER, equipped INTEGER DEFAULT 0, tab INTEGER, enhance_level INTEGER DEFAULT 0, option_choice TEXT, expire_time TEXT)");
      st.execute("CREATE TABLE ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT, InventoryTab TEXT, MarketCategory TEXT, ItemLevel INTEGER DEFAULT 10, Grade TEXT DEFAULT 'MIDDLE', MaxStackCount INTEGER DEFAULT 99, MaxPossessionLimit INTEGER DEFAULT 0, EquipInfo_MaxDurability REAL DEFAULT 100)");
      st.execute("INSERT INTO game_character(id,name,gold,dia,level) VALUES (1,'Alice',5000,0,60),(2,'Bob',5000,0,60)");
      st.execute("INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,ItemLevel,Grade,MaxStackCount) VALUES "
          + "(12,'Consume_Potion_01','NONE','CONSUME_TAB','041100',1,'MIDDLE',99),"
          + "(13,'Material_Ore_01','NONE','MATERIAL_TAB','040500',1,'LOW',99)");
      st.execute("INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level,option_choice) VALUES "
          + "(1,10,0,3001,0,'Consume_Potion_01',12,'MIDDLE',0.0,5,0,1,0,NULL),"
          + "(1,11,1,3002,0,'Consume_Potion_01',12,'MIDDLE',0.0,20,0,1,0,NULL),"
          + "(1,12,0,3003,0,'Material_Ore_01',13,'LOW',0.0,20,0,3,0,NULL)");
    }
  }

  private static int market(Phase9Endgame actor, int opcode, Object... args) throws Exception {
    var shape = Phase9Wire.shapes().stream().filter(entry -> entry.opcode() == opcode).findFirst().orElseThrow();
    var payload = Phase9Wire.encode(new Phase9Wire.Request(shape, List.of(args)));
    Packet reply = Phase9GameplayRouter.dispatch(actor, signed(opcode, payload), null, 1, System.nanoTime());
    if (reply == null || reply.opcode() != shape.response()) {
      throw new AssertionError("P9 response mismatch for opcode " + Integer.toHexString(opcode));
    }
    return reply.body()[0];
  }

  private static Packet signed(int opcode, byte[] body) {
    byte[] wire = Arrays.copyOf(body, body.length + 3);
    byte[] frame = new PacketWriter().u16(FrameCodec.HEADER_LEN + wire.length)
        .u16(FrameCodec.HASH_NETSTREAM).u16(opcode).bytes(body).u8(0).toByteArray();
    int crc = 0;
    for (byte part : frame) {
      crc ^= (part & 255) << 8;
      for (int i = 0; i < 8; i++) {
        crc = (crc << 1 ^ ((crc & 32768) == 0 ? 0 : 0x8005)) & 65535;
      }
    }
    wire[wire.length - 2] = (byte) (crc >>> 8);
    wire[wire.length - 1] = (byte) crc;
    return new Packet(opcode, wire);
  }

  static long count(Database db, String sql) throws SQLException {
    try (var conn = db.open();
        var stmt = conn.createStatement();
        var rows = stmt.executeQuery(sql)) {
      if (!rows.next()) {
        throw new SQLException("Expected one aggregate row");
      }
      return rows.getLong(1);
    }
  }

  static void require(boolean ok, String reason) {
    if (!ok) {
      throw new AssertionError(reason);
    }
  }
}

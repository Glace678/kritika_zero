// 真实挂牌、竞价、成交和到期操作：失败时检查整份 SQLite 快照，解除夹具限制后只重试一次。
import java.sql.SQLException;
import org.jfzr.data.Database;
import org.jfzr.feature.Phase9Auction;

final class AuctionHistoryRegression {
  private AuctionHistoryRegression() {}

  static void staleMailReceipt(Database db, boolean won) throws Exception {
    var mail = new org.jfzr.economy.MailService(db);
    long id = Phase9Auction.listItem(db, 1, 0, 0, 1, 1000, 100, 1, 1000).listingId();
    if (won) {
      Phase9Auction.placeBid(db, 2, id, 300, 1001);
    }
    long seller = AuctionExpiryAndPriceRegression.count(db, "SELECT gold FROM game_character WHERE id=1");
    long buyer = AuctionExpiryAndPriceRegression.count(db, "SELECT gold FROM game_character WHERE id=2");
    String key = (won ? "auction:proceeds:" : "auction:expire:") + id;
    long stale = mail.deliver(1, key, "Unrelated historical receipt", "Owned fixture", 0, "", 0);
    var before = snapshot(db, id);
    requireNoSettlement(db);
    AuctionExpiryAndPriceRegression.require(before.equals(snapshot(db, id)), "stale receipt escaped transaction rollback");
    // Remove only the intentionally injected fixture conflict; exercise the untouched real retry.
    try (var conn = db.open(); var stmt = conn.createStatement()) {
      stmt.execute("DELETE FROM p4_mail_delivery WHERE mail_id=" + stale);
      stmt.execute("DELETE FROM track2_mail WHERE id=" + stale);
    }
    Phase9Auction.settleExpiredListings(db, 87400);
    verifyExpiryRetry(db, Phase9Auction.getListing(db, id), !won, seller, buyer);
    System.out.println("PASS auction conflicting receipt rolled back and normal retry paid once");
  }

  static void atomicHistory(Database db, String mode) throws Exception {
    try (var conn = db.open()) {
      org.jfzr.economy.MailService.ensureSchema(conn);
    }
    boolean noPriorBid = mode.contains("bid-insert") || mode.contains("expiry-status");
    var listing = Phase9Auction.listItem(db, 1, 0, 0, 1, 1000, 100, 1, 1000);
    long id = listing.listingId();
    if (!noPriorBid) {
      Phase9Auction.placeBid(db, 2, id, 300, 1001);
    }
    long seller = AuctionExpiryAndPriceRegression.count(db, "SELECT gold FROM game_character WHERE id=1");
    long buyer = AuctionExpiryAndPriceRegression.count(db, "SELECT gold FROM game_character WHERE id=3");
    long previous = AuctionExpiryAndPriceRegression.count(db, "SELECT gold FROM game_character WHERE id=2");
    var before = snapshot(db, id);
    installFault(db, mode);
    if (mode.startsWith("--listing-expiry-")) {
      requireNoSettlement(db);
    } else {
      try {
        perform(db, id, mode);
        throw new AssertionError("Ordinary auction persistence fault returned success");
      } catch (SQLException expected) {
        if (!expected.getMessage().startsWith("Auction ")) {
          throw expected;
        }
      }
    }
    AuctionExpiryAndPriceRegression.require(before.equals(snapshot(db, id)), "auction fault changed wallet, item, bids, listing, or mail");
    try (var conn = db.open(); var stmt = conn.createStatement()) {
      stmt.execute("DROP TRIGGER ordinary_auction_fault");
    }
    perform(db, id, mode);
    verifyRetry(db, id, mode, noPriorBid, seller, buyer, previous);
    System.out.println("PASS ordinary auction history atomic rollback and one normal retry: " + mode);
  }

  private static void requireNoSettlement(Database db) throws Exception {
    // The public scheduler isolates each listing: failed writes must not increment its report.
    var result = Phase9Auction.settleExpiredListings(db, 87400);
    AuctionExpiryAndPriceRegression.require(result.equals(new Phase9Auction.ExpiryReport(0, 0, 0)), "counted a rolled-back listing");
  }

  private static void installFault(Database db, String mode) throws SQLException {
    String clause = switch (mode) {
      case "--listing-bid-insert-ignored" ->
          "BEFORE INSERT ON auction_bids BEGIN SELECT RAISE(IGNORE); END";
      case "--listing-bid-insert-deleted" ->
          "AFTER INSERT ON auction_bids BEGIN DELETE FROM auction_bids WHERE bid_id=NEW.bid_id; END";
      case "--listing-bid-close-ignored" ->
          "BEFORE UPDATE ON auction_bids WHEN NEW.status='OUTBID' BEGIN SELECT RAISE(IGNORE); END";
      case "--listing-bid-listing-rewritten" ->
          "AFTER UPDATE ON auction_listings WHEN NEW.current_bid=400"
              + " BEGIN UPDATE auction_listings SET current_bid=100 WHERE listing_id=NEW.listing_id; END";
      case "--listing-buyout-fee-ignored", "--listing-expiry-fee-ignored" ->
          "BEFORE INSERT ON auction_fee_ledger BEGIN SELECT RAISE(IGNORE); END";
      case "--listing-buyout-bid-ignored" ->
          "BEFORE UPDATE ON auction_bids WHEN NEW.status='REFUNDED' BEGIN SELECT RAISE(IGNORE); END";
      case "--listing-expiry-fee-deleted" ->
          "AFTER INSERT ON auction_fee_ledger BEGIN DELETE FROM auction_fee_ledger"
              + " WHERE listing_id=NEW.listing_id; END";
      case "--listing-expiry-status-ignored" ->
          "BEFORE UPDATE ON auction_listings WHEN NEW.status='EXPIRED' BEGIN SELECT RAISE(IGNORE); END";
      case "--listing-expiry-status-rewritten" ->
          "AFTER UPDATE ON auction_listings WHEN NEW.status='EXPIRED'"
              + " BEGIN UPDATE auction_listings SET status='ACTIVE' WHERE listing_id=NEW.listing_id; END";
      default -> throw new IllegalArgumentException("Unknown ordinary auction failure " + mode);
    };
    try (var conn = db.open(); var stmt = conn.createStatement()) {
      stmt.execute("CREATE TRIGGER ordinary_auction_fault " + clause);
    }
  }

  private static void perform(Database db, long id, String mode) throws Exception {
    if (mode.startsWith("--listing-bid-")) {
      Phase9Auction.placeBid(db, 3, id, 400, 1002);
    } else if (mode.startsWith("--listing-buyout-")) {
      Phase9Auction.buyout(db, 3, id, 1002);
    } else {
      Phase9Auction.settleExpiredListings(db, 87400);
    }
  }

  private static java.util.List<String> snapshot(Database db, long id) throws SQLException {
    var result = new java.util.ArrayList<String>();
    try (var conn = db.open(); var stmt = conn.createStatement()) {
      for (String query : java.util.List.of(
          "SELECT id,gold FROM game_character WHERE id IN (1,2,3) ORDER BY id",
          "SELECT character_id,item_serial,stack_count,tab,slot_index FROM character_inventory"
              + " WHERE character_id IN (1,2,3) ORDER BY character_id,item_serial",
          "SELECT status,current_bid,current_bidder_id FROM auction_listings WHERE listing_id=" + id,
          "SELECT bidder_id,bid_amount,status FROM auction_bids WHERE listing_id=" + id + " ORDER BY bid_id",
          "SELECT gross_price,fee_amount,net_proceeds,settled_at FROM auction_fee_ledger WHERE listing_id=" + id,
          "SELECT owner,gold,item,quantity FROM track2_mail ORDER BY id",
          "SELECT owner,source_key,mail_id FROM p4_mail_delivery ORDER BY owner,source_key",
          "SELECT mail_id,sender_id,dia,quartz,mail_kind FROM mail_currency_meta ORDER BY mail_id",
          "SELECT mail_id,item_uid,origin_uid,item_id,stack_count,enhance_level,state"
              + " FROM mail_attachments ORDER BY attach_id")) {
        appendRows(stmt, query, result);
        result.add("|");
      }
    }
    return result;
  }

  private static void appendRows(java.sql.Statement stmt, String query, java.util.List<String> result)
      throws SQLException {
    try (var rows = stmt.executeQuery(query)) {
      int columns = rows.getMetaData().getColumnCount();
      while (rows.next()) {
        var row = new java.util.ArrayList<String>();
        for (int col = 1; col <= columns; col++) {
          row.add(rows.getString(col));
        }
        result.add(row.toString());
      }
    }
  }

  private static void verifyRetry(Database db, long id, String mode, boolean noPriorBid,
      long seller, long buyer, long previous) throws Exception {
    var result = Phase9Auction.getListing(db, id);
    if (mode.startsWith("--listing-bid-")) {
      verifyBidRetry(db, result, noPriorBid, buyer, previous);
      return;
    }
    if (mode.startsWith("--listing-buyout-")) {
      verifyBuyoutRetry(db, result, seller, buyer, previous);
      return;
    }
    verifyExpiryRetry(db, result, noPriorBid, seller, previous);
  }

  private static void verifyBidRetry(Database db, Phase9Auction.Listing result, boolean noPriorBid,
      long buyer, long previous) throws SQLException {
    long id = result.listingId();
    AuctionExpiryAndPriceRegression.require("ACTIVE".equals(result.status()) && result.currentBid() == 400 && result.currentBidderId() == 3,
        "valid retry did not place exact bid");
    AuctionExpiryAndPriceRegression.require(AuctionExpiryAndPriceRegression.count(db, "SELECT count(*) FROM auction_bids WHERE status='ACTIVE' AND listing_id=" + id) == 1,
        "valid retry did not keep one active bid");
    AuctionExpiryAndPriceRegression.require(AuctionExpiryAndPriceRegression.count(db, "SELECT gold FROM game_character WHERE id=3") == buyer - 400,
        "bid retry paid other than once");
    AuctionExpiryAndPriceRegression.require(AuctionExpiryAndPriceRegression.count(db, "SELECT gold FROM game_character WHERE id=2") == previous + (noPriorBid ? 0 : 300),
        "previous reservation was not exactly refunded");
  }

  private static void verifyBuyoutRetry(Database db, Phase9Auction.Listing result,
      long seller, long buyer, long previous) throws SQLException {
    long id = result.listingId();
    AuctionExpiryAndPriceRegression.require("SOLD".equals(result.status()), "valid buyout did not settle");
    AuctionExpiryAndPriceRegression.require(AuctionExpiryAndPriceRegression.count(db, "SELECT gold FROM game_character WHERE id=1") == seller + 950
        && AuctionExpiryAndPriceRegression.count(db, "SELECT gold FROM game_character WHERE id=3") == buyer - 1000
        && AuctionExpiryAndPriceRegression.count(db, "SELECT gold FROM game_character WHERE id=2") == previous + 300, "wallet conservation");
    AuctionExpiryAndPriceRegression.require(AuctionExpiryAndPriceRegression.count(db, "SELECT count(*) FROM character_inventory WHERE character_id=3 AND item_serial=1001") == 1,
        "valid retry moved escrowed item exactly once");
    AuctionExpiryAndPriceRegression.require(AuctionExpiryAndPriceRegression.count(db, "SELECT fee_amount FROM auction_fee_ledger WHERE listing_id=" + id) == 50,
        "valid retry stored fee");
    AuctionExpiryAndPriceRegression.require(AuctionExpiryAndPriceRegression.count(db, "SELECT count(*) FROM auction_bids WHERE status='ACTIVE'") == 0, "bid ending not stored");
  }

  private static void verifyExpiryRetry(Database db, Phase9Auction.Listing result, boolean noPriorBid,
      long seller, long previous) throws Exception {
    long id = result.listingId();
    AuctionExpiryAndPriceRegression.require((noPriorBid ? "EXPIRED" : "SOLD").equals(result.status()), "valid expiry retry stored no status");
    AuctionExpiryAndPriceRegression.require(AuctionExpiryAndPriceRegression.count(db, "SELECT count(*) FROM track2_mail") == (noPriorBid ? 1 : 2), "expiry mail exactly once");
    AuctionExpiryAndPriceRegression.require(AuctionExpiryAndPriceRegression.count(db, "SELECT count(*) FROM auction_fee_ledger WHERE listing_id=" + id) == (noPriorBid ? 0 : 1),
        "expiry fee row cardinality");
    if (!noPriorBid) {
      AuctionExpiryAndPriceRegression.require(AuctionExpiryAndPriceRegression.count(db, "SELECT fee_amount FROM auction_fee_ledger WHERE listing_id=" + id) == 15,
          "winning expiry fee exact");
      AuctionExpiryAndPriceRegression.require(AuctionExpiryAndPriceRegression.count(db, "SELECT count(*) FROM auction_bids WHERE status='WON' AND listing_id=" + id) == 1,
          "winning bid exact");
      AuctionExpiryAndPriceRegression.require(AuctionExpiryAndPriceRegression.count(db, "SELECT sum(gold) FROM track2_mail WHERE owner=1") == 285
          && AuctionExpiryAndPriceRegression.count(db, "SELECT count(*) FROM track2_mail WHERE owner=2 AND quantity=1") == 1,
          "winning expiry stored exact proceeds and one item mail");
    }
    AuctionExpiryAndPriceRegression.require(AuctionExpiryAndPriceRegression.count(db, "SELECT gold FROM game_character WHERE id=1") == seller
        && AuctionExpiryAndPriceRegression.count(db, "SELECT gold FROM game_character WHERE id=2") == previous,
        "expiry sends mail without a second wallet change");
    if (noPriorBid) {
      AuctionExpiryAndPriceRegression.require(AuctionExpiryAndPriceRegression.count(db, "SELECT count(*) FROM track2_mail WHERE owner=1 AND quantity=1") == 1,
          "unsold expiry returned exactly one item mail");
    }
    var again = Phase9Auction.settleExpiredListings(db, 87400);
    AuctionExpiryAndPriceRegression.require(again.equals(new Phase9Auction.ExpiryReport(0, 0, 0)), "expiry replay paid again");
    AuctionExpiryAndPriceRegression.require(AuctionExpiryAndPriceRegression.count(db, "SELECT count(*) FROM track2_mail") == (noPriorBid ? 1 : 2), "expiry replay duplicated mail");
  }
}

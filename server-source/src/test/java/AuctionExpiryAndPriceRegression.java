// 【职责】用全新 SQLite 核对拍卖可成交报价边界与跨页到期结算。
// 【输入输出】PhaseDEconomyRegression 创建隔离库，本类通过真实挂牌/竞买/到期入口处理。
// 【不变量】不改游戏报价与手续费；区分未售退件、得标寄件、卖方款项与未到期挂牌。
// 【验证】分别运行 --listing-buyout-limit、--listing-bid-limit 和 --listing-expiry-pages。
import java.sql.Connection;
import java.sql.SQLException;
import org.jfzr.data.Database;
import org.jfzr.feature.Phase9Auction;

final class AuctionExpiryAndPriceRegression {
  static void run(Database db, String operation) throws Exception {
    Phase9Auction.installSchema(db);
    switch (operation) {
      case "--listing-buyout-limit" -> priceRange(db, true);
      case "--listing-bid-limit" -> priceRange(db, false);
      case "--listing-expiry-pages" -> expiryPages(db);
      case "--listing-expiry-mail-collision" -> staleMailReceipt(db, false);
      case "--listing-expiry-proceeds-collision" -> staleMailReceipt(db, true);
      case "--listing-bid-insert-ignored", "--listing-bid-insert-deleted", "--listing-bid-close-ignored",
          "--listing-bid-listing-rewritten", "--listing-buyout-fee-ignored", "--listing-buyout-bid-ignored",
          "--listing-expiry-fee-ignored", "--listing-expiry-fee-deleted",
          "--listing-expiry-status-ignored", "--listing-expiry-status-rewritten" -> atomicHistory(db, operation);
      default -> throw new IllegalArgumentException("Unknown listing regression");
    }
    System.out.println("PASS " + operation);
  }

  private static void staleMailReceipt(Database db, boolean won) throws Exception {
    var mail = new org.jfzr.economy.MailService(db);
    long id = Phase9Auction.listItem(db, 1, 0, 0, 1, 1000, 100, 1, 1000).listingId();
    if (won) {
      Phase9Auction.placeBid(db, 2, id, 300, 1001);
    }
    long seller = count(db, "SELECT gold FROM game_character WHERE id=1");
    long buyer = count(db, "SELECT gold FROM game_character WHERE id=2");
    String key = (won ? "auction:proceeds:" : "auction:expire:") + id;
    long stale = mail.deliver(1, key, "Unrelated historical receipt", "Owned fixture", 0, "", 0);
    var before = snapshot(db, id);
    try {
      Phase9Auction.settleExpiredListings(db, 87400);
      throw new AssertionError("Auction settlement with conflicting mail receipt returned success");
    } catch (SQLException expected) {
      require(expected.getMessage().startsWith("Mail "), "wrong receipt failure");
    }
    require(before.equals(snapshot(db, id)), "stale receipt escaped transaction rollback");
    // Remove only the intentionally injected fixture conflict; exercise the untouched real retry.
    try (var conn = db.open(); var stmt = conn.createStatement()) {
      stmt.execute("DELETE FROM p4_mail_delivery WHERE mail_id=" + stale);
      stmt.execute("DELETE FROM track2_mail WHERE id=" + stale);
    }
    Phase9Auction.settleExpiredListings(db, 87400);
    verifyExpiryRetry(db, Phase9Auction.getListing(db, id), !won, seller, buyer);
    System.out.println("PASS auction conflicting receipt rolled back and normal retry paid once");
  }

  private static void atomicHistory(Database db, String mode) throws Exception {
    try (var conn = db.open()) {
      org.jfzr.economy.MailService.ensureSchema(conn);
    }
    boolean noPriorBid = mode.contains("bid-insert") || mode.contains("expiry-status");
    var listing = Phase9Auction.listItem(db, 1, 0, 0, 1, 1000, 100, 1, 1000);
    long id = listing.listingId();
    if (!noPriorBid) {
      Phase9Auction.placeBid(db, 2, id, 300, 1001);
    }
    long seller = count(db, "SELECT gold FROM game_character WHERE id=1");
    long buyer = count(db, "SELECT gold FROM game_character WHERE id=3");
    long previous = count(db, "SELECT gold FROM game_character WHERE id=2");
    var before = snapshot(db, id);
    installFault(db, mode);
    try {
      perform(db, id, mode);
      throw new AssertionError("Ordinary auction persistence fault returned success");
    } catch (SQLException expected) {
      if (!expected.getMessage().startsWith("Auction ")) {
        throw expected;
      }
    }
    require(before.equals(snapshot(db, id)), "auction fault changed wallet, item, bids, listing, or mail");
    try (var conn = db.open(); var stmt = conn.createStatement()) {
      stmt.execute("DROP TRIGGER ordinary_auction_fault");
    }
    perform(db, id, mode);
    verifyRetry(db, id, mode, noPriorBid, seller, buyer, previous);
    System.out.println("PASS ordinary auction history atomic rollback and one normal retry: " + mode);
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
    require("ACTIVE".equals(result.status()) && result.currentBid() == 400 && result.currentBidderId() == 3,
        "valid retry did not place exact bid");
    require(count(db, "SELECT count(*) FROM auction_bids WHERE status='ACTIVE' AND listing_id=" + id) == 1,
        "valid retry did not keep one active bid");
    require(count(db, "SELECT gold FROM game_character WHERE id=3") == buyer - 400,
        "bid retry paid other than once");
    require(count(db, "SELECT gold FROM game_character WHERE id=2") == previous + (noPriorBid ? 0 : 300),
        "previous reservation was not exactly refunded");
  }

  private static void verifyBuyoutRetry(Database db, Phase9Auction.Listing result,
      long seller, long buyer, long previous) throws SQLException {
    long id = result.listingId();
    require("SOLD".equals(result.status()), "valid buyout did not settle");
    require(count(db, "SELECT gold FROM game_character WHERE id=1") == seller + 950
        && count(db, "SELECT gold FROM game_character WHERE id=3") == buyer - 1000
        && count(db, "SELECT gold FROM game_character WHERE id=2") == previous + 300, "wallet conservation");
    require(count(db, "SELECT count(*) FROM character_inventory WHERE character_id=3 AND item_serial=1001") == 1,
        "valid retry moved escrowed item exactly once");
    require(count(db, "SELECT fee_amount FROM auction_fee_ledger WHERE listing_id=" + id) == 50,
        "valid retry stored fee");
    require(count(db, "SELECT count(*) FROM auction_bids WHERE status='ACTIVE'") == 0, "bid ending not stored");
  }

  private static void verifyExpiryRetry(Database db, Phase9Auction.Listing result, boolean noPriorBid,
      long seller, long previous) throws Exception {
    long id = result.listingId();
    require((noPriorBid ? "EXPIRED" : "SOLD").equals(result.status()), "valid expiry retry stored no status");
    require(count(db, "SELECT count(*) FROM track2_mail") == (noPriorBid ? 1 : 2), "expiry mail exactly once");
    require(count(db, "SELECT count(*) FROM auction_fee_ledger WHERE listing_id=" + id) == (noPriorBid ? 0 : 1),
        "expiry fee row cardinality");
    if (!noPriorBid) {
      require(count(db, "SELECT fee_amount FROM auction_fee_ledger WHERE listing_id=" + id) == 15,
          "winning expiry fee exact");
      require(count(db, "SELECT count(*) FROM auction_bids WHERE status='WON' AND listing_id=" + id) == 1,
          "winning bid exact");
      require(count(db, "SELECT sum(gold) FROM track2_mail WHERE owner=1") == 285
          && count(db, "SELECT count(*) FROM track2_mail WHERE owner=2 AND quantity=1") == 1,
          "winning expiry stored exact proceeds and one item mail");
    }
    require(count(db, "SELECT gold FROM game_character WHERE id=1") == seller
        && count(db, "SELECT gold FROM game_character WHERE id=2") == previous,
        "expiry sends mail without a second wallet change");
    if (noPriorBid) {
      require(count(db, "SELECT count(*) FROM track2_mail WHERE owner=1 AND quantity=1") == 1,
          "unsold expiry returned exactly one item mail");
    }
    var again = Phase9Auction.settleExpiredListings(db, 87400);
    require(again.equals(new Phase9Auction.ExpiryReport(0, 0, 0)), "expiry replay paid again");
    require(count(db, "SELECT count(*) FROM track2_mail") == (noPriorBid ? 1 : 2), "expiry replay duplicated mail");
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

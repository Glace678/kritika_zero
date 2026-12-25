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

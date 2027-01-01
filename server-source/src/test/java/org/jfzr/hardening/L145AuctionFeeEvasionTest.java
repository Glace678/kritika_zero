// 【职责】回归验证拍卖手续费向上取整、最低 1 金币保底、拆单逃税封堵与有税最低 2 金币/免税 1 金币挂牌成交边界。
// 【上下游】调用 Phase9Auction.calculateFee 及隔离 SQLite 上的 listItem/placeBid/buyout/settleExpiredListings 核对税费、余额与邮件。
// 【线程/不变量】单进程隔离临时 SQLite 库，严禁污染外部存档或遗留系统属性。
// 【修改后的验证入口】运行 python3 server-source/build.py 后编译并执行 org.jfzr.hardening.L145AuctionFeeEvasionTest。

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import org.jfzr.data.Database;
import org.jfzr.feature.Phase9Auction;

public final class L145AuctionFeeEvasionTest {
  private static final int DEFAULT_BPS = 500;
  private static final int MAX_BPS = 5000;
  private static int checks;

  private L145AuctionFeeEvasionTest() {}

  public static void main(String[] args) throws Exception {
    testFeeFormulaBoundaries();
    testSplitPurchaseVsBulkPurchase();
    testRateBoundaries();
    testOneGoldSettlementBuyoutAndExpiry();
    System.out.printf("PASS L145AuctionFeeEvasionTest checks=%d%n", checks);
  }

  private static void testFeeFormulaBoundaries() {
    check(Phase9Auction.calculateFee(1L, DEFAULT_BPS) == 1L, "gross=1 fee should be 1");
    check(Phase9Auction.calculateFee(19L, DEFAULT_BPS) == 1L, "gross=19 fee should be 1");
    check(Phase9Auction.calculateFee(20L, DEFAULT_BPS) == 1L, "gross=20 fee should be 1");
    check(Phase9Auction.calculateFee(21L, DEFAULT_BPS) == 2L, "gross=21 fee should round up to 2");
    check(Phase9Auction.calculateFee(100L, DEFAULT_BPS) == 5L, "gross=100 fee should be 5");
    check(Phase9Auction.calculateFee(10_000L, DEFAULT_BPS) == 500L, "exact 10000 multiple unchanged");
    // ceil(2147483647 * 500 / 10000) = ceil(107374182.35) = 107374183
    check(Phase9Auction.calculateFee(Integer.MAX_VALUE, DEFAULT_BPS) == 107_374_183L,
        "gross=Integer.MAX_VALUE fee should round up without overflow");
    // ceil(9223372036854775807 * 500 / 10000) = 461168601842738791
    check(Phase9Auction.calculateFee(Long.MAX_VALUE, DEFAULT_BPS) == 461_168_601_842_738_791L,
        "gross=Long.MAX_VALUE at 500 bps should not overflow");
  }

  private static void testSplitPurchaseVsBulkPurchase() {
    long[] unitPrices = {1L, 5L, 10L, 19L, 20L, 21L, 39L, 100L};
    int quantity = 12;
    for (long unitPrice : unitPrices) {
      long splitTotalFee = Phase9Auction.calculateFee(unitPrice, DEFAULT_BPS) * quantity;
      long bulkFee = Phase9Auction.calculateFee(unitPrice * quantity, DEFAULT_BPS);
      check(splitTotalFee >= bulkFee,
          "split 12x1 fee must be >= bulk 1x12 fee for unitPrice=" + unitPrice);
      check(splitTotalFee >= quantity,
          "each split purchase must pay at least 1 gold for unitPrice=" + unitPrice);
    }
    check(Phase9Auction.calculateFee(19L, DEFAULT_BPS) * 12L == 12L,
        "12 split buys of 19 gold pay 12 gold total fee");
    check(Phase9Auction.calculateFee(19L * 12L, DEFAULT_BPS) == 12L,
        "bulk buy of 12x19=228 gold pays ceil(11.4)=12 gold fee");
  }

  private static void testRateBoundaries() {
    check(Phase9Auction.calculateFee(0L, DEFAULT_BPS) == 0L, "gross=0 returns 0");
    check(Phase9Auction.calculateFee(-100L, DEFAULT_BPS) == 0L, "negative gross returns 0");
    check(Phase9Auction.calculateFee(19L, 0) == 0L, "bps=0 explicit tax-exempt returns 0");
    check(Phase9Auction.calculateFee(10_000L, 0) == 0L, "bps=0 large gross returns 0");
    check(Phase9Auction.calculateFee(100L, -500) == 0L, "negative bps returns 0");
    check(Phase9Auction.calculateFee(1L, 1) == 1L, "gross=1 bps=1 floored to 1");
    check(Phase9Auction.calculateFee(1L, MAX_BPS) == 1L, "gross=1 bps=MAX_FEE_BPS clamped to gross");
    check(Phase9Auction.calculateFee(100L, MAX_BPS) == 50L, "gross=100 bps=MAX_FEE_BPS is 50");
    check(Phase9Auction.calculateFee(101L, MAX_BPS) == 51L, "gross=101 bps=MAX_FEE_BPS rounds up to 51");
    check(Phase9Auction.calculateFee(100L, MAX_BPS + 5000) == 50L, "bps above MAX_FEE_BPS clamped");
    check(Phase9Auction.calculateFee(Long.MAX_VALUE, MAX_BPS) == Long.MAX_VALUE / 2 + 1L,
        "gross=Long.MAX_VALUE bps=MAX_FEE_BPS rounds up without overflow");
    check(Phase9Auction.minValidPrice(DEFAULT_BPS) == 2L, "minValidPrice(500) should be 2");
    check(Phase9Auction.minValidPrice(1) == 2L, "minValidPrice(1) should be 2");
    check(Phase9Auction.minValidPrice(0) == 1L, "minValidPrice(0) should be 1");
    check(Phase9Auction.minValidPrice(-500) == 1L, "minValidPrice(-500) should be 1");
  }

  private static void testOneGoldSettlementBuyoutAndExpiry() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l145-fee-");
    try {
      Database db = new Database(dir.resolve("l145.sqlite").toString());
      initSchema(db);
      Phase9Auction.installSchema(db);

      // 1) Taxed mode rejects 1-gold buyout/startBid listings without mutating seller inventory or gold
      expectIllegalArg(() -> Phase9Auction.listItem(db, 1L, 0, 0, 1, 1L, 0L, 1, 1000L),
          "taxed 1-gold buyout listing must be rejected");
      expectIllegalArg(() -> Phase9Auction.listItem(db, 1L, 0, 0, 1, 0L, 1L, 1, 1000L),
          "taxed 1-gold startBid listing must be rejected");
      expectIllegalArg(() -> Phase9Auction.listItem(db, 1L, 0, 0, 1, 2L, 1L, 1, 1000L),
          "taxed startBid=1 with buyout=2 must be rejected");
      check(scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=1") == 3L,
          "seller inventory unchanged after rejected 1-gold listings");
      check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 5000L,
          "seller gold unchanged after rejected 1-gold listings");

      // 2) Taxed buyout at minimum valid price gross=2: fee=1, net=1
      var buyoutListing = Phase9Auction.listItem(db, 1L, 0, 0, 1, 2L, 0L, 1, 1000L);
      var sold = Phase9Auction.buyout(db, 2L, buyoutListing.listingId(), 1001L);
      check(sold.grossPrice() == 2L && sold.fee() == 1L && sold.netProceeds() == 1L,
          "2-gold buyout has fee=1 and net=1");
      check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 5001L,
          "seller gained 1 net gold on 2-gold buyout");
      check(scalar(db, "SELECT gold FROM game_character WHERE id=2") == 4998L,
          "buyer paid 2 gold on 2-gold buyout");
      check(scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=1001") == 2L,
          "buyer received item on 2-gold buyout");

      // 3) Taxed bid win expiry at minimum valid price gross=2: fee=1, net=1, seller gets 1-gold mail
      var bidListing = Phase9Auction.listItem(db, 1L, 0, 1, 1, 0L, 2L, 1, 2000L);
      Phase9Auction.placeBid(db, 2L, bidListing.listingId(), 2L, 2001L);
      var report = Phase9Auction.settleExpiredListings(db, 2000L + 86_400L + 1L);
      check(report.wonSettled() == 1 && report.totalFees() == 1L,
          "2-gold winning bid settled with fee=1");
      check(scalar(db, "SELECT count(*) FROM track2_mail WHERE owner=1 AND gold=1") == 1L,
          "seller received 1-gold proceeds mail on 2-gold bid expiry");
      check(scalar(db, "SELECT count(*) FROM track2_mail WHERE owner=2") == 1L,
          "winner received item mail on 2-gold bid expiry");
      check(scalar(db, "SELECT sum(fee_amount) FROM auction_fee_ledger") == 2L,
          "fee ledger recorded both 1-gold fees");
      check(scalar(db, "SELECT sum(net_proceeds) FROM auction_fee_ledger") == 2L,
          "fee ledger recorded 2 total net proceeds for both 2-gold settlements");

      // 4) Explicit tax-exempt mode (feeBps=0) allows 1-gold listing and settles with fee=0, net=1
      testTaxExemptOneGoldBuyout(db);
    } finally {
      deleteTree(dir);
    }
  }

  private static void testTaxExemptOneGoldBuyout(Database db) throws Exception {
    String prev = System.getProperty(Phase9Auction.AUCTION_FEE_BPS_PROP);
    System.setProperty(Phase9Auction.AUCTION_FEE_BPS_PROP, "0");
    try {
      var exemptListing = Phase9Auction.listItem(db, 1L, 0, 2, 1, 1L, 0L, 1, 3000L);
      var exemptSold = Phase9Auction.buyout(db, 2L, exemptListing.listingId(), 3001L);
      check(exemptSold.grossPrice() == 1L && exemptSold.fee() == 0L && exemptSold.netProceeds() == 1L,
          "tax-exempt 1-gold buyout has fee=0 and net=1");
      check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 5002L,
          "seller gained 1 gold on tax-exempt 1-gold buyout");
      check(scalar(db, "SELECT gold FROM game_character WHERE id=2") == 4995L,
          "buyer paid 1 gold on tax-exempt 1-gold buyout");
      check(scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=1003") == 2L,
          "buyer received item on tax-exempt 1-gold buyout");
    } finally {
      if (prev == null) {
        System.clearProperty(Phase9Auction.AUCTION_FEE_BPS_PROP);
      } else {
        System.setProperty(Phase9Auction.AUCTION_FEE_BPS_PROP, prev);
      }
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void expectIllegalArg(ThrowingRunnable action, String msg) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      checks++;
      return;
    } catch (Exception other) {
      throw new AssertionError("FAIL: " + msg + " (unexpected " + other + ")", other);
    }
    throw new AssertionError("FAIL: " + msg + " (no exception thrown)");
  }

  private static void initSchema(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character (id INTEGER PRIMARY KEY, name TEXT, gold INTEGER, dia INTEGER, level INTEGER DEFAULT 1, delete_at TEXT)");
      st.execute("CREATE TABLE inventory_tab_map (tab_value INTEGER PRIMARY KEY, code TEXT)");
      st.execute("INSERT INTO inventory_tab_map VALUES (0,'EQUIPMENT_TAB'),(3,'MATERIAL_TAB')");
      st.execute("CREATE TABLE character_inventory (id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, slot_key INTEGER, slot_index INTEGER, item_serial INTEGER, item_serial_hi INTEGER DEFAULT 0, item_id TEXT, item_row_id INTEGER, grade TEXT, durability REAL, stack_count INTEGER, equipped INTEGER DEFAULT 0, tab INTEGER, enhance_level INTEGER DEFAULT 0, option_choice TEXT, expire_time TEXT)");
      st.execute("CREATE TABLE ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT, InventoryTab TEXT, MarketCategory TEXT, ItemLevel INTEGER DEFAULT 10, Grade TEXT DEFAULT 'RARE', MaxStackCount INTEGER DEFAULT 1, MaxPossessionLimit INTEGER DEFAULT 0, EquipInfo_MaxDurability REAL DEFAULT 100)");
      st.execute("CREATE TABLE track2_mail (id INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE, milestone INTEGER NOT NULL, title TEXT NOT NULL, message TEXT NOT NULL, sent_at INTEGER NOT NULL, gold INTEGER NOT NULL CHECK(gold>=0), item TEXT NOT NULL, quantity INTEGER NOT NULL CHECK(quantity>=0), is_read INTEGER NOT NULL DEFAULT 0, claimed INTEGER NOT NULL DEFAULT 0, deleted INTEGER NOT NULL DEFAULT 0, UNIQUE(owner,milestone))");
      st.execute("CREATE TABLE p4_mail_delivery (owner INTEGER NOT NULL, source_key TEXT NOT NULL, mail_id INTEGER NOT NULL UNIQUE, PRIMARY KEY(owner,source_key))");
      st.execute("INSERT INTO game_character(id,name,gold,dia,level) VALUES (1,'Seller',5000,100,60),(2,'Buyer',5000,100,60)");
      st.execute("INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,ItemLevel,Grade,MaxStackCount) VALUES "
          + "(10,'Equip_Blade_01','NONE','EQUIPMENT_TAB','010101',60,'RARE',1)");
      st.execute("INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level,option_choice) VALUES "
          + "(1,1,0,1001,0,'Equip_Blade_01',10,'RARE',100.0,1,0,0,0,NULL),"
          + "(1,2,1,1002,0,'Equip_Blade_01',10,'RARE',100.0,1,0,0,0,NULL),"
          + "(1,3,2,1003,0,'Equip_Blade_01',10,'RARE',100.0,1,0,0,0,NULL)");
    }
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : -1L;
    }
  }

  private static void deleteTree(Path root) throws Exception {
    try (var stream = Files.walk(root)) {
      for (Path p : stream.sorted(java.util.Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
    checks++;
  }
}

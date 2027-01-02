/* 【职责】L068 1 金拍卖边界实弹渗透与守卫回归测试，复现买断死锁与 100% 税费没收并验证边界防线胶囊。
 * 【上下游】直接驱动真实 SQLite AuctionEscrow、Phase9Auction 与 L068_AuctionMinPriceBoundaryGuard，不修改存量生产文件。
 * 【线程/不变量】独立临时 SQLite 数据库运行并自动清理；全量断言覆盖 1A/1B/1C/1D 实弹探针、500 bps 拦截、0 bps 免税与守恒。
 * 【验证入口】编译 server.jar 后通过 javac+java 运行本类 main 方法，全部断言通过输出 PASS。
 */
package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Comparator;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.zenith.AuctionEscrow;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.feature.Phase9Auction;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.redteam.guards.L068_AuctionFeeGuard;
import org.jfzr.redteam.guards.L068_AuctionMinPriceBoundaryGuard;
import org.jfzr.redteam.guards.L068_AuctionMinPriceBoundaryGuard.LegacySettlementAction;
import org.jfzr.redteam.guards.L068_AuctionMinPriceBoundaryGuard.LegacySettlementDecision;
import org.jfzr.util.SlotKey;

public final class L068_AuctionMinPriceBoundaryTest {
  private static final long BASE_EPOCH_SEC = 1_800_000_000L;
  private static final int DEFAULT_BPS = L068_AuctionFeeGuard.DEFAULT_AUCTION_FEE_BPS;
  private static int checks;

  private L068_AuctionMinPriceBoundaryTest() {}

  public static void main(String[] args) throws Exception {
    verifyLiveAuctionEscrowDeadlockAndControl();
    verifyLivePhase9AuctionForfeitAndControl();
    verifyGuardTaxedBoundaryAndConservation();
    verifyGuardZeroBpsExemption();
    verifyLegacyOneGoldDecisionMatrix();
    System.out.printf("PASS L068_AuctionMinPriceBoundaryTest checks=%d%n", checks);
  }

  private static void verifyLiveAuctionEscrowDeadlockAndControl() throws Exception {
    Path tempDir = Files.createTempDirectory("l068-escrow-1g-");
    try {
      Database db = openEscrowTestDb(tempDir);
      long rowOneGold = insertMaterialRow(db, 1L, 0, 81001L, 1);
      long rowTwoGold = insertMaterialRow(db, 1L, 1, 81002L, 1);

      // 1A: AuctionEscrow(price=1, units=1) 上架成功，但买断因 pay 的 require(net > 0) 永久死锁
      long oidOneGold;
      try (Connection conn = db.open()) {
        conn.setAutoCommit(false);
        int reg = AuctionEscrow.register(conn, 1L, rowOneGold, 1, 1L, BASE_EPOCH_SEC + 86_400L);
        check(reg == 1, "1A 基线应放行 price=1 单件材料挂牌");
        oidOneGold = queryLong(conn, "SELECT max(oid) FROM p9_trades");
        conn.commit();
      }
      boolean deadlockThrown = false;
      try (Connection conn = db.open()) {
        conn.setAutoCommit(false);
        try {
          AuctionEscrow.settle(conn, 2L, oidOneGold, 1, BASE_EPOCH_SEC + 10L, false);
        } catch (IllegalArgumentException expected) {
          deadlockThrown = true;
          conn.rollback();
        }
      }
      check(deadlockThrown, "1A 基线 AuctionEscrow(price=1, units=1) 买断必须复现 IllegalArgumentException 死锁");
      check(queryLong(db, "SELECT count(*) FROM economy_auction_escrow WHERE oid=" + oidOneGold) == 1L,
          "1A 买断死锁后 1 金挂牌仍滞留托管表");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=1") == 100_000L,
          "1A 买断死锁回滚后卖家余额不变");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=2") == 1_000_000L,
          "1A 买断死锁回滚后买家余额不变");
      System.out.println("[PROBE-1A] AuctionEscrow(price=1,units=1) register=OK, settle=IllegalArgumentException(DEADLOCK)");

      // 1B: AuctionEscrow(price=2, units=1) 阴性对照正常成交，fee=1, net=1
      long oidTwoGold;
      try (Connection conn = db.open()) {
        conn.setAutoCommit(false);
        int reg = AuctionEscrow.register(conn, 1L, rowTwoGold, 1, 2L, BASE_EPOCH_SEC + 86_400L);
        check(reg == 1, "1B 阴性对照 price=2 挂牌成功");
        oidTwoGold = queryLong(conn, "SELECT max(oid) FROM p9_trades");
        conn.commit();
      }
      try (Connection conn = db.open()) {
        conn.setAutoCommit(false);
        int bought = AuctionEscrow.settle(conn, 2L, oidTwoGold, 1, BASE_EPOCH_SEC + 20L, false);
        check(bought == 1, "1B 阴性对照 price=2 买断应成交 1 件");
        conn.commit();
      }
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=1") == 100_001L,
          "1B 阴性对照卖家净得应为 +1 金");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=2") == 999_998L,
          "1B 阴性对照买家实付应为 -2 金");
      System.out.println("[PROBE-1B] AuctionEscrow(price=2,units=1) settle=OK sellerNet=1 fee=1 buyerPaid=2");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyLivePhase9AuctionForfeitAndControl() throws Exception {
    Path tempDir = Files.createTempDirectory("l068-p9-1g-");
    try {
      Database db = openPhase9TestDb(tempDir);
      seedPhase9Fixtures(db, 3);

      // 1C-buyout: Phase9Auction(buyout=1) 上架并成交，卖家实得 0G（100% 税费没收）
      long sellerBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=1");
      var oneGoldBuyout = Phase9Auction.listItem(db, 1L, 0, 0, 1, 1L, 0L, 1, BASE_EPOCH_SEC);
      var settled1C = Phase9Auction.buyout(db, 2L, oneGoldBuyout.listingId(), BASE_EPOCH_SEC + 10L);
      long sellerAfter = queryLong(db, "SELECT gold FROM game_character WHERE id=1");
      check(settled1C.grossPrice() == 1L && settled1C.fee() == 1L && settled1C.netProceeds() == 0L,
          "1C 基线 Phase9Auction(buyout=1) 应复现 gross=1, fee=1, net=0 没收");
      check(sellerAfter == sellerBefore, "1C 基线卖家钱包净增量应为 0G");
      System.out.println("[PROBE-1C-BUYOUT] Phase9Auction(buyout=1) gross=1 fee=1 net=0 sellerDelta=0 (100% FORFEIT)");

      // 1C-bid-expiry: Phase9Auction(startBid=1) 竞拍到期 settleWonExpired 同样 0 收益没收
      var oneGoldBid = Phase9Auction.listItem(db, 1L, 0, 1, 1, 0L, 1L, 1, BASE_EPOCH_SEC);
      Phase9Auction.placeBid(db, 2L, oneGoldBid.listingId(), 1L, BASE_EPOCH_SEC + 20L);
      var expiryReport = Phase9Auction.settleExpiredListings(db, BASE_EPOCH_SEC + 86_401L);
      check(expiryReport.wonSettled() == 1 && expiryReport.totalFees() == 1L,
          "1C-EXPIRY 基线 1 金竞拍到期应成交且扣税 1 金");
      check(queryLong(db, "SELECT net_proceeds FROM auction_fee_ledger WHERE listing_id=" + oneGoldBid.listingId())
          == 0L, "1C-EXPIRY 账本应记录 net_proceeds=0");
      check(queryLong(db, "SELECT count(*) FROM track2_mail WHERE owner=1 AND gold>0") == 0L,
          "1C-EXPIRY 卖家未收到任何货币结算邮件");
      System.out.println("[PROBE-1C-EXPIRY] Phase9Auction(startBid=1) settleWonExpired gross=1 fee=1 net=0 mailGold=0");

      // 1D: Phase9Auction(buyout=2) 阴性对照正常成交，fee=1, net=1
      long sellerBefore1D = queryLong(db, "SELECT gold FROM game_character WHERE id=1");
      var twoGoldBuyout = Phase9Auction.listItem(db, 1L, 0, 2, 1, 2L, 0L, 1, BASE_EPOCH_SEC);
      var settled1D = Phase9Auction.buyout(db, 2L, twoGoldBuyout.listingId(), BASE_EPOCH_SEC + 30L);
      long sellerAfter1D = queryLong(db, "SELECT gold FROM game_character WHERE id=1");
      check(settled1D.grossPrice() == 2L && settled1D.fee() == 1L && settled1D.netProceeds() == 1L,
          "1D 阴性对照 buyout=2 应返回 gross=2, fee=1, net=1");
      check(sellerAfter1D - sellerBefore1D == 1L, "1D 阴性对照卖家钱包净增量应为 +1G");
      System.out.println("[PROBE-1D] Phase9Auction(buyout=2) gross=2 fee=1 net=1 sellerDelta=+1");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyGuardTaxedBoundaryAndConservation() {
    check(L068_AuctionMinPriceBoundaryGuard.minValidPrice(DEFAULT_BPS) == 2L,
        "500 bps 下最小合法单价必须为 2");

    // 拦截 1G 与越界值
    long[] invalidUnits = {Long.MIN_VALUE, -10L, 0L, 1L, 1_000_001L, Long.MAX_VALUE};
    for (long price : invalidUnits) {
      expectIllegalArgument(
          () -> L068_AuctionMinPriceBoundaryGuard.requireValidUnitPrice(price, DEFAULT_BPS),
          "500 bps 应拦截非法单价 unitPrice=" + price);
    }
    expectIllegalArgument(
        () -> L068_AuctionMinPriceBoundaryGuard.requireValidUnitPrice(10L, -1),
        "负税率必须抛出 IllegalArgumentException");

    long[][] invalidListings = {
        {1L, 0L}, {0L, 1L}, {10L, 1L}, {0L, 0L}, {-1L, 0L}, {0L, -1L}, {5L, 5L}, {5L, 6L}
    };
    for (long[] pair : invalidListings) {
      expectIllegalArgument(
          () -> L068_AuctionMinPriceBoundaryGuard.requireValidFullListing(pair[0], pair[1], DEFAULT_BPS),
          "500 bps 应拦截非法全品类挂单 buyout=" + pair[0] + ", startBid=" + pair[1]);
    }

    // 竞价入口拦截 1G 与低于加价下限
    check(L068_AuctionMinPriceBoundaryGuard.minValidBid(0L, 1L, DEFAULT_BPS) == 2L,
        "500 bps 即使历史挂单 startBid=1，最低合法竞价也必须抬升为 2");
    check(L068_AuctionMinPriceBoundaryGuard.minValidBid(2L, 2L, DEFAULT_BPS) == 3L,
        "已有出价 2G 时最低加价应为 3G");
    expectIllegalArgument(
        () -> L068_AuctionMinPriceBoundaryGuard.requireValidBid(1L, 0L, 1L, 10L, DEFAULT_BPS),
        "500 bps 应拦截 1G 竞价");
    expectIllegalArgument(
        () -> L068_AuctionMinPriceBoundaryGuard.requireValidBid(10L, 0L, 2L, 10L, DEFAULT_BPS),
        "竞价等于一口价应被拦截");
    L068_AuctionMinPriceBoundaryGuard.requireValidBid(2L, 0L, 1L, 10L, DEFAULT_BPS);
    checks++;

    // 放行 2G..1_000_000G 并验证全量资金守恒与 sellerNet > 0
    long[] samplePrices = {
        2L, 3L, 4L, 19L, 20L, 21L, 39L, 40L, 99L, 100L, 101L,
        999L, 10_000L, 10_001L, 50_000L, 250_000L, 999_999L, 1_000_000L
    };
    for (long price : samplePrices) {
      L068_AuctionMinPriceBoundaryGuard.requireValidUnitPrice(price, DEFAULT_BPS);
      L068_AuctionMinPriceBoundaryGuard.requireValidFullListing(price, 0L, DEFAULT_BPS);
      L068_AuctionMinPriceBoundaryGuard.requireValidFullListing(0L, price, DEFAULT_BPS);
      var breakdown = L068_AuctionFeeGuard.settleAuction(price, DEFAULT_BPS);
      check(breakdown.sellerNet() > 0L
              && Math.addExact(breakdown.sellerNet(), breakdown.fee()) == breakdown.buyerPaid(),
          "守恒失败 price=" + price);
    }
    // 连续区间 2..2000 抽检 + 1_000_000 上界
    for (long price = 2L; price <= 2_000L; price++) {
      L068_AuctionMinPriceBoundaryGuard.requireValidUnitPrice(price, DEFAULT_BPS);
      var breakdown = L068_AuctionFeeGuard.settleAuction(price, DEFAULT_BPS);
      check(breakdown.sellerNet() > 0L && breakdown.sellerNet() + breakdown.fee() == price,
          "连续守恒检查失败 price=" + price);
    }
  }

  private static void verifyGuardZeroBpsExemption() {
    check(L068_AuctionMinPriceBoundaryGuard.minValidPrice(0) == 1L,
        "0 bps 免税模式最小合法单价应保持 1");
    L068_AuctionMinPriceBoundaryGuard.requireValidUnitPrice(1L, 0);
    L068_AuctionMinPriceBoundaryGuard.requireValidFullListing(1L, 0L, 0);
    L068_AuctionMinPriceBoundaryGuard.requireValidFullListing(0L, 1L, 0);
    L068_AuctionMinPriceBoundaryGuard.requireValidFullListing(2L, 1L, 0);
    check(L068_AuctionMinPriceBoundaryGuard.minValidBid(0L, 1L, 0) == 1L,
        "0 bps 免税模式首笔竞价下限应为 1");
    L068_AuctionMinPriceBoundaryGuard.requireValidBid(1L, 0L, 1L, 2L, 0);
    var zeroFeeSettlement = L068_AuctionFeeGuard.settleAuction(1L, 0);
    check(zeroFeeSettlement.fee() == 0L && zeroFeeSettlement.sellerNet() == 1L,
        "0 bps 免税模式下 1G 成交应 0 税且卖家净得 1G");
    checks++;
  }

  private static void verifyLegacyOneGoldDecisionMatrix() {
    LegacySettlementDecision forfeitRisk =
        L068_AuctionMinPriceBoundaryGuard.settleOrGuardLegacyOneGold(1L, DEFAULT_BPS);
    check(forfeitRisk.action() == LegacySettlementAction.LEGACY_ONE_GOLD_FORFEIT_RISK
            && !forfeitRisk.canSettleNormally()
            && forfeitRisk.requiresFallbackCancel()
            && forfeitRisk.fee() == 1L
            && forfeitRisk.sellerNet() == 0L,
        "历史 1G 存量单在 500 bps 下应判定为 LEGACY_ONE_GOLD_FORFEIT_RISK");

    LegacySettlementDecision exemptOneGold =
        L068_AuctionMinPriceBoundaryGuard.settleOrGuardLegacyOneGold(1L, 0);
    check(exemptOneGold.canSettleNormally()
            && exemptOneGold.fee() == 0L
            && exemptOneGold.sellerNet() == 1L,
        "历史 1G 存量单在 0 bps 免税模式下应正常结算");

    LegacySettlementDecision normalTwoGold =
        L068_AuctionMinPriceBoundaryGuard.settleOrGuardLegacyOneGold(2L, DEFAULT_BPS);
    check(normalTwoGold.canSettleNormally()
            && normalTwoGold.fee() == 1L
            && normalTwoGold.sellerNet() == 1L,
        "2G 挂单在 500 bps 下应正常结算");

    expectIllegalArgument(
        () -> L068_AuctionMinPriceBoundaryGuard.settleOrGuardLegacyOneGold(0L, DEFAULT_BPS),
        "gross=0 必须抛出 IllegalArgumentException");
    expectIllegalArgument(
        () -> L068_AuctionMinPriceBoundaryGuard.settleOrGuardLegacyOneGold(1L, -5),
        "负税率必须抛出 IllegalArgumentException");
  }

  private static Database openEscrowTestDb(Path tempDir) throws Exception {
    Database db = new Database(tempDir.resolve("escrow.db").toString(), SoloBalance.from(new Properties()));
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      createCoreTables(st);
      st.execute("""
          CREATE TABLE p9_trades (
            oid INTEGER PRIMARY KEY AUTOINCREMENT,
            owner INTEGER NOT NULL,
            item TEXT NOT NULL,
            qty INTEGER NOT NULL,
            price INTEGER NOT NULL,
            expires INTEGER NOT NULL
          )
          """);
      st.execute("INSERT INTO game_character(id,name,account_id,gold,dia) VALUES (1,'Seller',101,100000,1000),(2,'Buyer',102,1000000,1000)");
      st.execute("""
          INSERT INTO ItemInfo(row_id,Id,InventoryTab,BindType,MarketCategory,ItemLevel,Grade)
          VALUES (1,'Material_Accessory_01','MATERIAL_TAB','NONE','050200',30,'MIDDLE')
          """);
    }
    Phase9Endgame.install(db);
    return db;
  }

  private static long insertMaterialRow(Database db, long charId, int slot, long serial, int qty)
      throws Exception {
    String sql = """
        INSERT INTO character_inventory(
          character_id,slot_key,slot_index,item_serial,item_serial_hi,
          item_id,item_row_id,grade,durability,stack_count,equipped,tab)
        VALUES (?,?,?,?,0,'Material_Accessory_01',1,'MIDDLE',100.0,?,0,3)
        """;
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
      ps.setLong(1, charId);
      ps.setInt(2, SlotKey.of(slot));
      ps.setInt(3, slot);
      ps.setLong(4, serial);
      ps.setInt(5, qty);
      ps.executeUpdate();
      try (ResultSet keys = ps.getGeneratedKeys()) {
        check(keys.next(), "插入材料行必须返回生成主键");
        long rowId = keys.getLong(1);
        StockIdentity.owned(conn, charId, rowId);
        return rowId;
      }
    }
  }

  private static Database openPhase9TestDb(Path tempDir) throws Exception {
    Database db = new Database(tempDir.resolve("p9.db").toString(), SoloBalance.from(new Properties()));
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      createCoreTables(st);
      createMailTables(st);
    }
    Phase9Auction.installSchema(db);
    return db;
  }

  private static void seedPhase9Fixtures(Database db, int itemCount) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO game_character(id,name,account_id,gold,dia) VALUES (1,'Seller',101,100000,1000),(2,'Buyer',102,1000000,1000)");
      st.execute("""
          INSERT INTO ItemInfo(row_id,Id,InventoryTab,BindType,MarketCategory,ItemLevel,Grade)
          VALUES (1,'Blade_Test_01','EQUIPMENT_TAB','NONE','010100',30,'MIDDLE')
          """);
    }
    String sql = """
        INSERT INTO character_inventory(
          character_id,slot_key,slot_index,item_serial,item_serial_hi,
          item_id,item_row_id,grade,durability,stack_count,equipped,tab)
        VALUES (1,?,?,?,0,'Blade_Test_01',1,'MIDDLE',100.0,1,0,0)
        """;
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int slot = 0; slot < itemCount; slot++) {
        ps.setInt(1, SlotKey.of(slot));
        ps.setInt(2, slot);
        ps.setLong(3, 60_000L + slot);
        ps.executeUpdate();
      }
    }
  }

  private static void createCoreTables(Statement st) throws Exception {
    st.execute("""
        CREATE TABLE game_character (
          id INTEGER PRIMARY KEY,
          name TEXT NOT NULL,
          account_id INTEGER NOT NULL,
          gold INTEGER NOT NULL DEFAULT 0,
          dia INTEGER NOT NULL DEFAULT 0,
          delete_at TEXT DEFAULT NULL,
          updated_at TEXT
        )
        """);
    st.execute("""
        CREATE TABLE character_inventory (
          id INTEGER PRIMARY KEY AUTOINCREMENT,
          character_id INTEGER NOT NULL REFERENCES game_character(id),
          slot_key INTEGER NOT NULL,
          slot_index INTEGER NOT NULL,
          item_serial INTEGER NOT NULL,
          item_serial_hi INTEGER NOT NULL DEFAULT 0,
          item_id TEXT NOT NULL,
          item_row_id INTEGER,
          grade TEXT NOT NULL DEFAULT 'MIDDLE',
          durability REAL NOT NULL DEFAULT 100.0,
          stack_count INTEGER NOT NULL DEFAULT 1,
          equipped INTEGER NOT NULL DEFAULT 0,
          tab INTEGER NOT NULL DEFAULT 0,
          enhance_level INTEGER NOT NULL DEFAULT 0,
          expire_time TEXT,
          option_choice TEXT
        )
        """);
    st.execute("""
        CREATE TABLE ItemInfo (
          row_id INTEGER PRIMARY KEY,
          Id TEXT NOT NULL,
          InventoryTab TEXT DEFAULT 'EQUIPMENT_TAB',
          BindType TEXT DEFAULT 'NONE',
          MarketCategory TEXT DEFAULT '010100',
          ItemLevel INTEGER DEFAULT 30,
          Grade TEXT DEFAULT 'MIDDLE',
          MaxStackCount INTEGER DEFAULT 99,
          MaxPossessionLimit INTEGER DEFAULT 999
        )
        """);
  }

  private static void createMailTables(Statement st) throws Exception {
    st.execute("""
        CREATE TABLE IF NOT EXISTS track2_mail (
          id INTEGER PRIMARY KEY AUTOINCREMENT,
          owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
          milestone INTEGER NOT NULL,
          title TEXT NOT NULL,
          message TEXT NOT NULL,
          sent_at INTEGER NOT NULL,
          gold INTEGER NOT NULL CHECK(gold>=0),
          item TEXT NOT NULL,
          quantity INTEGER NOT NULL CHECK(quantity>=0),
          is_read INTEGER NOT NULL DEFAULT 0,
          claimed INTEGER NOT NULL DEFAULT 0,
          deleted INTEGER NOT NULL DEFAULT 0,
          UNIQUE(owner,milestone)
        )
        """);
    st.execute("""
        CREATE TABLE IF NOT EXISTS p4_mail_delivery (
          owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
          source_key TEXT NOT NULL,
          mail_id INTEGER NOT NULL UNIQUE REFERENCES track2_mail(id) ON DELETE CASCADE,
          PRIMARY KEY(owner,source_key)
        )
        """);
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open()) {
      return queryLong(conn, sql);
    }
  }

  private static long queryLong(Connection conn, String sql) throws Exception {
    try (PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
      check(rs.next(), "查询结果为空: " + sql);
      return rs.getLong(1);
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void expectIllegalArgument(ThrowingRunnable action, String detail) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      checks++;
      return;
    } catch (Exception unexpected) {
      throw new AssertionError(detail + " (期望 IllegalArgumentException，实际=" + unexpected + ")", unexpected);
    }
    throw new AssertionError(detail + " (未抛出 IllegalArgumentException)");
  }

  private static void check(boolean ok, String detail) {
    if (!ok) {
      throw new AssertionError(detail);
    }
    checks++;
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception cause) {
          throw new IllegalStateException("Failed to clean temp path: " + path, cause);
        }
      });
    }
  }
}

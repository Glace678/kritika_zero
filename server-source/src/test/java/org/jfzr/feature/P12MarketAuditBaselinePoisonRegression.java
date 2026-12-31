// 【模块职责】回归验证 P12MarketAudit 异常成交跳过历史写回与近 20 笔中位数参考单价抗基线投毒能力。
// 【上游入口与下游输出】在隔离临时 SQLite 上覆盖 P12MarketAudit 与 Phase9Auction 买断链路，不触碰正式存档。
// 【线程模型与不变量】单测独占临时库，测试结束后清理风控系统属性；验证不改变外部签名与表结构。
// 【安全修改指南】以 java -ea org.jfzr.feature.P12MarketAuditBaselinePoisonRegression 运行，修改参考价或告警写回逻辑后必须复测。

package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;

public final class P12MarketAuditBaselinePoisonRegression {
  private static int assertions;

  private P12MarketAuditBaselinePoisonRegression() {}

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("P12MarketAuditBaselinePoisonRegression failed: " + label);
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static <T extends Throwable> void expectThrows(
      Class<T> expected, ThrowingRunnable action, String label) {
    assertions++;
    try {
      action.run();
    } catch (Throwable caught) {
      if (expected.isInstance(caught)) {
        return;
      }
      throw new AssertionError(
          "Expected " + expected.getSimpleName() + " for [" + label + "] but got " + caught,
          caught);
    }
    throw new AssertionError("Expected " + expected.getSimpleName() + " for [" + label + "]");
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          return rs.getLong(1);
        }
        return 0L;
      }
    }
  }

  private static void seedAuctionSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
        + " cash_point INTEGER NOT NULL DEFAULT 0, banned INTEGER NOT NULL DEFAULT 0)");
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
        + " name TEXT, gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0,"
        + " level INTEGER NOT NULL DEFAULT 60, delete_at TEXT, updated_at TEXT)");
    exec(db, "CREATE TABLE inventory_tab_map(tab_value INTEGER PRIMARY KEY, code TEXT,"
        + " scope TEXT NOT NULL DEFAULT 'ACCOUNT')");
    exec(db, "INSERT INTO inventory_tab_map(tab_value, code) VALUES"
        + "(0,'EQUIPMENT_TAB'),(1,'CONSUME_TAB'),(2,'QUEST_TAB'),(3,'MATERIAL_TAB'),(4,'AVATAR_TAB')");
    exec(db, "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + " character_id INTEGER NOT NULL, slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL,"
        + " item_serial INTEGER NOT NULL, item_serial_hi INTEGER NOT NULL DEFAULT 0,"
        + " item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL, grade TEXT NOT NULL,"
        + " durability REAL NOT NULL, stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL DEFAULT 0,"
        + " tab INTEGER NOT NULL, enhance_level INTEGER NOT NULL DEFAULT 0,"
        + " option_choice TEXT, expire_time TEXT)");
    exec(db, "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT,"
        + " InventoryTab TEXT, MarketCategory TEXT, ItemLevel INTEGER DEFAULT 60,"
        + " Grade TEXT DEFAULT 'RARE', MaxStackCount INTEGER DEFAULT 99,"
        + " MaxPossessionLimit INTEGER DEFAULT 0, EquipInfo_MaxDurability REAL DEFAULT 100)");
    exec(db, "CREATE TABLE track2_mail(id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + " owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,"
        + " milestone INTEGER NOT NULL, title TEXT NOT NULL, message TEXT NOT NULL,"
        + " sent_at INTEGER NOT NULL, gold INTEGER NOT NULL CHECK(gold>=0),"
        + " item TEXT NOT NULL, quantity INTEGER NOT NULL CHECK(quantity>=0),"
        + " is_read INTEGER NOT NULL DEFAULT 0, claimed INTEGER NOT NULL DEFAULT 0,"
        + " deleted INTEGER NOT NULL DEFAULT 0, UNIQUE(owner,milestone))");
    exec(db, "CREATE TABLE p4_mail_delivery(owner INTEGER NOT NULL, source_key TEXT NOT NULL,"
        + " mail_id INTEGER NOT NULL UNIQUE, PRIMARY KEY(owner,source_key))");
    exec(db, "INSERT INTO account VALUES(1,'AccSeller',0,0),(2,'AccBuyer',0,0)");
    exec(db, "INSERT INTO game_character VALUES"
        + "(101,1,'Seller',1000000,0,60,NULL,'now'),"
        + "(201,2,'Buyer',1000000,0,60,NULL,'now')");
    exec(db, "INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,ItemLevel,"
        + "Grade,MaxStackCount) VALUES"
        + "(10,'Equip_Poison_01','NONE','EQUIPMENT_TAB','010101',60,'RARE',1),"
        + "(11,'Equip_Block_01','NONE','EQUIPMENT_TAB','010101',60,'RARE',1)");
  }

  private static void seedInventorySlots(Database db, String itemId, int rowId, int count)
      throws Exception {
    for (int i = 0; i < count; i++) {
      long serial = (long) rowId * 1000L + i + 1L;
      exec(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
          + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab) VALUES("
          + "101," + i + "," + i + "," + serial + ",0,'" + itemId + "'," + rowId
          + ",'RARE',100.0,1,0,0)");
    }
  }

  private static void testDefaultWarnModeNoBypass(Path dir) throws Exception {
    Path dbPath = dir.resolve("warn-mode-no-bypass.db");
    System.clearProperty(P12MarketAudit.ABNORMAL_PRICE_RATIO_PROP);
    System.clearProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP);
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedAuctionSchema(db);
      seedInventorySlots(db, "Equip_Poison_01", 10, 3);

      var base = Phase9Auction.listItem(db, 101L, 0, 0, 1, 1_000L, 100L, 1, 1_000L);
      Phase9Auction.buyout(db, 201L, base.listingId(), 1_001L);

      var rmt1 = Phase9Auction.listItem(db, 101L, 0, 1, 1, 100_000L, 100L, 1, 1_002L);
      Phase9Auction.buyout(db, 201L, rmt1.listingId(), 1_003L);

      var rmt2 = Phase9Auction.listItem(db, 101L, 0, 2, 1, 100_000L, 100L, 1, 1_004L);
      Phase9Auction.buyout(db, 201L, rmt2.listingId(), 1_005L);

      long alertCount = queryLong(db,
          "SELECT COUNT(*) FROM p12_market_audit_log WHERE event_type='ABNORMAL_PRICE'"
              + " AND item_id='Equip_Poison_01' AND blocked=0");
      check(alertCount == 2L,
          "both consecutive 100x RMT deals trigger ABNORMAL_PRICE alerts (count=" + alertCount + ")");

      long outlierHistory = queryLong(db,
          "SELECT COUNT(*) FROM p12_market_deal_history WHERE item_id='Equip_Poison_01'"
              + " AND unit_price=100000");
      check(outlierHistory == 0L,
          "abnormal 100,000 deals are skipped from p12_market_deal_history");

      long totalHistory = queryLong(db,
          "SELECT COUNT(*) FROM p12_market_deal_history WHERE item_id='Equip_Poison_01'");
      check(totalHistory == 1L, "only the normal baseline deal remains in history");

      try (Connection conn = db.open()) {
        long refPrice = P12MarketAudit.queryReferenceUnitPrice(conn, "Equip_Poison_01");
        check(refPrice == 1_000L,
            "reference unit price stays 1,000 after two 100x outliers (got=" + refPrice + ")");
      }
    }
  }

  private static void testHardBlockModeNoFalsePositiveDos(Path dir) throws Exception {
    Path dbPath = dir.resolve("hard-block-no-dos.db");
    System.setProperty(P12MarketAudit.ABNORMAL_PRICE_RATIO_PROP, "5.0");
    System.setProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP, "10.0");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedAuctionSchema(db);
      seedInventorySlots(db, "Equip_Block_01", 11, 5);

      var base = Phase9Auction.listItem(db, 101L, 0, 0, 1, 1_000L, 100L, 1, 2_000L);
      Phase9Auction.buyout(db, 201L, base.listingId(), 2_001L);

      // 9,000 is in [5x, 10x): warns, succeeds, but does NOT pollute history.
      var warnHigh = Phase9Auction.listItem(db, 101L, 0, 1, 1, 9_000L, 100L, 1, 2_002L);
      Phase9Auction.buyout(db, 201L, warnHigh.listingId(), 2_003L);

      // 45,000 is 45x vs unpoisoned 1,000 baseline -> hard-blocked instead of warning.
      var stepHigh = Phase9Auction.listItem(db, 101L, 0, 2, 1, 45_000L, 100L, 1, 2_004L);
      expectThrows(
          P12MarketAudit.AbnormalPriceBlockedException.class,
          () -> Phase9Auction.buyout(db, 201L, stepHigh.listingId(), 2_005L),
          "45,000 deal is hard-blocked because 9,000 did not poison reference price");

      // Second 9,000 warn-zone deal also does not pollute history.
      var warnHigh2 = Phase9Auction.listItem(db, 101L, 0, 3, 1, 9_000L, 100L, 1, 2_006L);
      Phase9Auction.buyout(db, 201L, warnHigh2.listingId(), 2_007L);

      // Normal 1,000 market trade succeeds without false-positive hard block.
      var normal = Phase9Auction.listItem(db, 101L, 0, 4, 1, 1_000L, 100L, 1, 2_008L);
      var sold = Phase9Auction.buyout(db, 201L, normal.listingId(), 2_009L);
      check("SOLD".equals(sold.status()),
          "normal 1,000 market deal succeeds without AbnormalPriceBlockedException");

      try (Connection conn = db.open()) {
        long refPrice = P12MarketAudit.queryReferenceUnitPrice(conn, "Equip_Block_01");
        check(refPrice == 1_000L,
            "reference unit price remains 1,000 in hard-block mode (got=" + refPrice + ")");
      }
    } finally {
      System.clearProperty(P12MarketAudit.ABNORMAL_PRICE_RATIO_PROP);
      System.clearProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP);
    }
  }

  private static void testMedianRobustnessAndColdStart(Path dir) throws Exception {
    Path dbPath = dir.resolve("median-robustness.db");
    System.clearProperty(P12MarketAudit.ABNORMAL_PRICE_RATIO_PROP);
    System.clearProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP);
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA);
        Connection conn = db.open()) {
      P12MarketAudit.ensureAuditSchema(conn);

      // Cold start: empty history returns 0 and first deal establishes baseline with 0 alerts.
      check(P12MarketAudit.queryReferenceUnitPrice(conn, "Cold_Item") == 0L,
          "empty deal history returns 0L reference price");
      P12MarketAudit.auditAuctionDealPrice(
          conn, "AUCTION_BUYOUT", 1L, 101L, 201L, "Cold_Item", 1_000L, 1, 3_000L, true);
      check(P12MarketAudit.queryReferenceUnitPrice(conn, "Cold_Item") == 1_000L,
          "cold start first deal establishes baseline 1,000");
      check(queryLong(db,
          "SELECT COUNT(*) FROM p12_market_audit_log WHERE item_id='Cold_Item'") == 0L,
          "cold start first deal produces zero false alerts");

      // Legacy outlier resistance: 3 x 1,000 + 1 legacy 100,000 -> median 1,000 (not 25,750).
      insertDealRow(conn, "Legacy_Item", 1_000L, 1L);
      insertDealRow(conn, "Legacy_Item", 100_000L, 2L);
      insertDealRow(conn, "Legacy_Item", 1_000L, 3L);
      insertDealRow(conn, "Legacy_Item", 1_000L, 4L);
      long legacyRef = P12MarketAudit.queryReferenceUnitPrice(conn, "Legacy_Item");
      check(legacyRef == 1_000L,
          "median ignores legacy 100,000 outlier among 3 normal deals (got=" + legacyRef + ")");

      // Sub-threshold staircase resistance: 6 x 1,000 + 4 x 4,500 -> median 1,000 (not 2,400).
      for (int i = 0; i < 6; i++) {
        P12MarketAudit.auditAuctionDealPrice(
            conn, "AUCTION_BUYOUT", 10L + i, 101L, 201L, "Stair_Item", 1_000L, 1, 4_000L + i, true);
      }
      for (int i = 0; i < 4; i++) {
        P12MarketAudit.auditAuctionDealPrice(
            conn, "AUCTION_BUYOUT", 20L + i, 101L, 201L, "Stair_Item", 4_500L, 1, 4_100L + i, true);
      }
      long stairRef = P12MarketAudit.queryReferenceUnitPrice(conn, "Stair_Item");
      check(stairRef == 1_000L,
          "median resists 4 sub-threshold 4,500 deals mixed with 6 normal 1,000 deals (got="
              + stairRef + ")");
    }
  }

  private static void testLegitimatePriceShiftAndOverflowSafety(Path dir) throws Exception {
    Path dbPath = dir.resolve("median-shift.db");
    System.clearProperty(P12MarketAudit.ABNORMAL_PRICE_RATIO_PROP);
    System.clearProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP);
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA);
        Connection conn = db.open()) {
      P12MarketAudit.ensureAuditSchema(conn);

      // 10 deals at 1,000 followed by 11 valid deals at 2,000 (within 5x threshold).
      for (int i = 0; i < 10; i++) {
        P12MarketAudit.auditAuctionDealPrice(
            conn, "AUCTION_BUYOUT", 100L + i, 101L, 201L, "Shift_Item", 1_000L, 1, 5_000L + i, true);
      }
      for (int i = 0; i < 11; i++) {
        P12MarketAudit.auditAuctionDealPrice(
            conn, "AUCTION_BUYOUT", 200L + i, 101L, 201L, "Shift_Item", 2_000L, 1, 5_100L + i, true);
      }
      long shiftedRef = P12MarketAudit.queryReferenceUnitPrice(conn, "Shift_Item");
      check(shiftedRef == 2_000L,
          "median smoothly shifts to 2,000 once >50% of 20-deal window is 2,000 (got="
              + shiftedRef + ")");
    }

    // Direct helper checks: empty, odd, even, and overflow-safe averaging near Long.MAX_VALUE.
    check(P12MarketAudit.computeMedianUnitPrice(null, 0) == 0L, "null array median is 0");
    check(P12MarketAudit.computeMedianUnitPrice(new long[] {500L, 100L, 300L}, 3) == 300L,
        "odd-count median returns middle sorted value");
    check(P12MarketAudit.computeMedianUnitPrice(new long[] {400L, 100L, 300L, 200L}, 4) == 250L,
        "even-count median returns average of middle two values");
    long maxMinus2 = Long.MAX_VALUE - 2L;
    long maxVal = Long.MAX_VALUE;
    long safeEven = P12MarketAudit.computeMedianUnitPrice(new long[] {maxVal, maxMinus2}, 2);
    check(safeEven == Long.MAX_VALUE - 1L,
        "even-count median avoids signed long overflow near Long.MAX_VALUE (got=" + safeEven + ")");
  }

  private static void insertDealRow(Connection conn, String itemId, long unitPrice, long refId)
      throws Exception {
    String sql =
        "INSERT INTO p12_market_deal_history(channel,ref_id,item_id,unit_price,quantity,"
            + "seller_id,buyer_id,settled_at) VALUES('AUCTION_BUYOUT',?,?,?,1,101,201,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, refId);
      ps.setString(2, itemId);
      ps.setLong(3, unitPrice);
      ps.setLong(4, 3_000L + refId);
      ps.executeUpdate();
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("jfzr-p12-baseline-poison-");
    testDefaultWarnModeNoBypass(dir);
    testHardBlockModeNoFalsePositiveDos(dir);
    testMedianRobustnessAndColdStart(dir);
    testLegitimatePriceShiftAndOverflowSafety(dir);
    System.out.println("PASS P12MarketAuditBaselinePoisonRegression assertions=" + assertions);
  }
}

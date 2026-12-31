// 【职责】固化 L077 Probe A（线协议事务回滚后审计留痕）与 Probe C（复式账本托管入池/退押/税费/孤儿没收闭环）回归测试。
// 【上下游】在隔离临时 SQLite 上验证 L077_AuctionLedgerAndAuditGuard、Phase9Auction、AuctionEscrow 与 P12MarketAudit。
// 【线程与不变量】单测独占临时目录并在结束时恢复系统属性，不修改存量代码与正式存档。
// 【验证入口】以 java -ea org.jfzr.redteam.race.L077_AuctionLedgerAuditTest 运行。

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.AuctionEscrow;
import org.jfzr.feature.P12MarketAudit;
import org.jfzr.feature.Phase9Auction;
import org.jfzr.redteam.guards.L077_AuctionLedgerAndAuditGuard;
import org.jfzr.redteam.guards.L077_AuctionLedgerAndAuditGuard.ReconciliationReport;

public final class L077_AuctionLedgerAuditTest {
  private static int assertions;

  private L077_AuctionLedgerAuditTest() {}

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("L077_AuctionLedgerAuditTest failed: " + label);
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
          "Expected " + expected.getSimpleName() + " for [" + label + "] but got " + caught, caught);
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
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void seedSchema(Database db) throws Exception {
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
    exec(db, "CREATE TABLE p9_trades(oid INTEGER PRIMARY KEY AUTOINCREMENT,"
        + " owner INTEGER NOT NULL, item TEXT NOT NULL, qty INTEGER NOT NULL,"
        + " price INTEGER NOT NULL, expires INTEGER NOT NULL)");
    exec(db, "INSERT INTO account VALUES(1,'AccAlice',0,0),(2,'AccBob',0,0),(3,'AccCarol',0,0)");
    exec(db, "INSERT INTO game_character VALUES"
        + "(101,1,'AliceMain',100000,0,60,NULL,'now'),"
        + "(102,1,'AliceAlt',100000,0,60,NULL,'now'),"
        + "(201,2,'BobMain',100000,0,60,NULL,'now'),"
        + "(301,3,'CarolMain',100000,0,60,NULL,'now')");
    exec(db, "INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,ItemLevel,Grade,MaxStackCount) VALUES"
        + "(10,'Equip_Blade_01','NONE','EQUIPMENT_TAB','010101',60,'RARE',1),"
        + "(13,'Material_Ore_01','NONE','MATERIAL_TAB','040500',1,'LOW',99)");
    Phase9Auction.installSchema(db);
    TradeModels.runImmediate(db, conn -> {
      P12MarketAudit.ensureAuditSchema(conn);
      return null;
    });
  }

  /**
   * Probe A: Wire-protocol market entrypoints (AuctionMarket.stockTrade / settleDisplayedListing)
   * execute inside a rolled-back transaction; without out-of-tx audit wrapper, audit count is 0.
   * With L077_AuctionLedgerAndAuditGuard.executeWithOutOfTxAudit, audit count is 1 after rollback.
   */
  private static void testProbeAOutOfTxWireAudit(Path dir) throws Exception {
    Path dbPath = dir.resolve("probe-a.db");
    String prevHardBlock = System.getProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP);
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedSchema(db);

      // Register a material escrow listing for AliceMain (101)
      exec(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
          + "item_id,item_row_id,grade,durability,stack_count,equipped,tab) "
          + "VALUES(101,0,0,7001,0,'Material_Ore_01',13,'LOW',100.0,5,0,3)");
      long rowId = queryLong(db, "SELECT id FROM character_inventory WHERE character_id=101 AND item_serial=7001");
      TradeModels.runImmediate(db, conn -> {
        AuctionEscrow.register(conn, 101L, rowId, 5, 1000L, 9_999_999L);
        return null;
      });
      long oid = queryLong(db, "SELECT oid FROM p9_trades WHERE owner=101");

      // 1) Baseline Probe A reproduction: unguarded wire-tx rollback loses AUCTION_ESCROW audit row
      expectThrows(
          P12MarketAudit.SameAccountTradeException.class,
          () -> TradeModels.runImmediate(db, conn -> AuctionEscrow.settle(conn, 102L, oid, 1, 2000L, false)),
          "unguarded wire escrow same-account buy throws");
      check(
          queryLong(db, "SELECT COUNT(*) FROM p12_market_audit_log WHERE channel='AUCTION_ESCROW'") == 0L,
          "Probe A baseline: unguarded wire rollback leaves 0 audit rows");

      // 2) Guarded wire-tx: SameAccountTradeException on AUCTION_ESCROW persists 1 audit row out-of-tx
      long aliceAltGoldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=102");
      expectThrows(
          P12MarketAudit.SameAccountTradeException.class,
          () -> L077_AuctionLedgerAndAuditGuard.executeWithOutOfTxAudit(
              db,
              () -> TradeModels.runImmediate(
                  db, conn -> AuctionEscrow.settle(conn, 102L, oid, 1, 2001L, false))),
          "guarded wire escrow same-account buy still throws");
      check(
          queryLong(db, "SELECT gold FROM game_character WHERE id=102") == aliceAltGoldBefore,
          "guarded wire escrow buy preserves transaction rollback (0 gold movement)");
      check(
          queryLong(
              db,
              "SELECT COUNT(*) FROM p12_market_audit_log WHERE event_type='SAME_ACCOUNT_BLOCK'"
                  + " AND channel='AUCTION_ESCROW' AND seller_id=101 AND buyer_id=102 AND blocked=1")
              == 1L,
          "Probe A fixed: guarded wire escrow same-account block persists 1 audit row");

      // 3) Guarded wire-tx: SameAccountTradeException on AUCTION_BUYOUT (settleDisplayedListing path)
      expectThrows(
          P12MarketAudit.SameAccountTradeException.class,
          () -> L077_AuctionLedgerAndAuditGuard.executeWithOutOfTxAudit(
              db,
              () -> TradeModels.runImmediate(db, conn -> {
                P12MarketAudit.logSameAccountBlocked(conn, "AUCTION_BUYOUT", 101L, 102L, 42L);
                throw new P12MarketAudit.SameAccountTradeException("AUCTION_BUYOUT", 42L, 101L, 102L);
              })),
          "guarded wire buyout same-account throws");
      check(
          queryLong(
              db,
              "SELECT COUNT(*) FROM p12_market_audit_log WHERE event_type='SAME_ACCOUNT_BLOCK'"
                  + " AND channel='AUCTION_BUYOUT' AND ref_id=42 AND blocked=1")
              == 1L,
          "Probe A fixed: guarded wire buyout same-account block persists 1 audit row");

      // 4) Guarded wire-tx: AbnormalPriceBlockedException persists 1 audit row out-of-tx
      System.setProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP, "3.0");
      TradeModels.runImmediate(db, conn -> {
        P12MarketAudit.auditAuctionDealPrice(
            conn, "AUCTION_ESCROW", 1L, 101L, 201L, "Material_Ore_01", 1000L, 1, 1000L, false);
        return null;
      });
      expectThrows(
          P12MarketAudit.AbnormalPriceBlockedException.class,
          () -> L077_AuctionLedgerAndAuditGuard.executeWithOutOfTxAudit(
              db,
              () -> TradeModels.runImmediate(db, conn -> {
                P12MarketAudit.auditAuctionDealPrice(
                    conn, "AUCTION_ESCROW", 99L, 101L, 201L, "Material_Ore_01", 9000L, 1, 2002L, true);
                return null;
              })),
          "guarded wire abnormal price hard-block throws");
      check(
          queryLong(
              db,
              "SELECT COUNT(*) FROM p12_market_audit_log WHERE event_type='ABNORMAL_PRICE'"
                  + " AND channel='AUCTION_ESCROW' AND ref_id=99 AND blocked=1")
              == 1L,
          "Probe A fixed: guarded wire abnormal price block persists 1 audit row");
    } finally {
      if (prevHardBlock == null) {
        System.clearProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP);
      } else {
        System.setProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP, prevHardBlock);
      }
    }
  }

  /**
   * Probe C baseline: Reproduces the unguarded Phase9Auction orphan bid expiry producing
   * a dangling -2000 negative balance on escrow:auction:bid:<id>.
   */
  private static void testProbeCBaselineDanglingDebit(Path dir) throws Exception {
    Path dbPath = dir.resolve("probe-c-baseline.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedSchema(db);
      exec(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
          + "item_id,item_row_id,grade,durability,stack_count,equipped,tab) "
          + "VALUES(101,0,0,8001,0,'Equip_Blade_01',10,'RARE',100.0,1,0,0)");
      var listing = Phase9Auction.listItem(db, 101L, 0, 0, 1, 5000L, 1000L, 1, 1000L);
      Phase9Auction.placeBid(db, 201L, listing.listingId(), 2000L, 1010L);
      exec(db, "DELETE FROM game_character WHERE id=201");
      Phase9Auction.settleExpiredListings(db, 1000L + 86_400L + 10L);

      try (Connection conn = db.open()) {
        ReconciliationReport report = L077_AuctionLedgerAndAuditGuard.inspectReconciliation(conn);
        check(report.negativeEscrowAccounts() == 1, "Probe C baseline reproduces 1 negative escrow account");
        check(report.minEscrowBalance() == -2000L, "Probe C baseline reproduces -2000 dangling debit");
        check(!report.isBalanced(), "Probe C baseline reconciliation must fail");
      }
    }
  }

  /**
   * Probe C fixed: Exercises all Phase9Auction lifecycle transitions through L077 guard helpers
   * (bid deposit, outbid refund, self-raise, buyout, orphan bid forfeit, normal bid expiry refund,
   * won-on-expiry active seller, won-on-expiry orphan seller) and verifies strict double-entry balance.
   */
  private static void testProbeCClosedDoubleEntryLedger(Path dir) throws Exception {
    Path dbPath = dir.resolve("probe-c-fixed.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedSchema(db);
      TradeModels.runImmediate(db, conn -> {
        for (long id = 1L; id <= 6L; id++) {
          insertDummyListing(conn, id);
        }
        // Scenario 1: Bid(2000 by 201) -> Outbid(3000 by 301) -> Self-raise(3500 by 301) -> Buyout(5000 by 301, fee=250)
        L077_AuctionLedgerAndAuditGuard.recordBidDeposit(
            conn, 1L, 201L, 2000L, 98000L, 0L, 0L, null, 0L, "l077:bid:1:1");
        L077_AuctionLedgerAndAuditGuard.recordBidDeposit(
            conn, 1L, 301L, 3000L, 97000L, 201L, 2000L, "character:201", 100000L, "l077:bid:1:2");
        L077_AuctionLedgerAndAuditGuard.recordBidDeposit(
            conn, 1L, 301L, 3500L, 96500L, 301L, 3000L, null, 0L, "l077:bid:1:3");
        L077_AuctionLedgerAndAuditGuard.recordBuyoutSettlement(
            conn, 1L, 301L, 5000L, 250L, 95000L, 301L, 3500L, null, 0L,
            "character:101", 104750L, "l077:buyout:1");
        insertFeeLedger(conn, 1L, 5000L, 250L, 4750L, 2000L);

        // Scenario 2: Bid(2000 by 201) -> Buyout by different buyer 301 (4000, fee=200, refund 201)
        L077_AuctionLedgerAndAuditGuard.recordBidDeposit(
            conn, 2L, 201L, 2000L, 98000L, 0L, 0L, null, 0L, "l077:bid:2:1");
        L077_AuctionLedgerAndAuditGuard.recordBuyoutSettlement(
            conn, 2L, 301L, 4000L, 200L, 91000L, 201L, 2000L, "character:201", 100000L,
            "character:101", 108550L, "l077:buyout:2");
        insertFeeLedger(conn, 2L, 4000L, 200L, 3800L, 2001L);

        // Scenario 3: Bid(2000 by 201) -> Orphan bidder expiry forfeit (escrow returns to 0, no -2000!)
        L077_AuctionLedgerAndAuditGuard.recordBidDeposit(
            conn, 3L, 201L, 2000L, 98000L, 0L, 0L, null, 0L, "l077:bid:3:1");
        L077_AuctionLedgerAndAuditGuard.recordOrphanBidForfeit(
            conn, 3L, 2000L, "l077:orphan-bid:3");

        // Scenario 4: Bid(2000 by 201) -> Non-orphan expired bid mail refund
        L077_AuctionLedgerAndAuditGuard.recordBidDeposit(
            conn, 4L, 201L, 2000L, 96000L, 0L, 0L, null, 0L, "l077:bid:4:1");
        L077_AuctionLedgerAndAuditGuard.recordBidExpiryRefund(
            conn, 4L, 2000L, "escrow:mail:201:10", 2000L, "l077:expire-refund:4");

        // Scenario 5: Bid(2000 by 201) -> Won-on-expiry with active seller (fee=100, net=1900)
        L077_AuctionLedgerAndAuditGuard.recordBidDeposit(
            conn, 5L, 201L, 2000L, 94000L, 0L, 0L, null, 0L, "l077:bid:5:1");
        L077_AuctionLedgerAndAuditGuard.recordWonExpiredSettlement(
            conn, 5L, 2000L, 100L, true, "escrow:mail:101:11", 1900L, "l077:won:5");
        insertFeeLedger(conn, 5L, 2000L, 100L, 1900L, 2002L);

        // Scenario 6: Bid(2000 by 201) -> Won-on-expiry with orphan seller (fee=100, net=1900 -> orphan)
        L077_AuctionLedgerAndAuditGuard.recordBidDeposit(
            conn, 6L, 201L, 2000L, 92000L, 0L, 0L, null, 0L, "l077:bid:6:1");
        L077_AuctionLedgerAndAuditGuard.recordWonExpiredSettlement(
            conn, 6L, 2000L, 100L, false, null, 0L, "l077:won-orphan:6");
        insertFeeLedger(conn, 6L, 2000L, 100L, 1900L, 2003L);
        return null;
      });

      try (Connection conn = db.open()) {
        ReconciliationReport report = L077_AuctionLedgerAndAuditGuard.inspectReconciliation(conn);
        check(report.isBalanced(), "Probe C fixed: full double-entry ledger is balanced");
        check(report.journalNetSum() == 0L, "Probe C fixed: double-entry journal net sum == 0");
        check(report.systemAuctionFee() == 650L, "Probe C fixed: system:auction_fee == 650");
        check(report.feeLedgerSum() == 650L, "Probe C fixed: auction_fee_ledger sum == 650");
        check(
            report.systemAuctionFee() == report.feeLedgerSum(),
            "Probe C fixed: system:auction_fee strictly equals auction_fee_ledger");
        check(report.negativeEscrowAccounts() == 0, "Probe C fixed: zero negative escrow accounts");
        check(report.minEscrowBalance() >= 0L, "Probe C fixed: no dangling negative escrow balance");
      }

      long orphanBalance = queryLong(
          db,
          "SELECT balance FROM economy_system_account WHERE account=? AND asset='GOLD'",
          L077_AuctionLedgerAndAuditGuard.SYSTEM_ORPHAN_ESCROW);
      check(orphanBalance == 3900L, "Probe C fixed: system:orphan_escrow == 2000 + 1900 == 3900");
    }
  }

  private static void insertDummyListing(Connection conn, long listingId) throws Exception {
    String sql =
        "INSERT INTO auction_listings(listing_id,seller_id,item_uid,origin_uid,item_id,item_row_id,"
            + "category,grade,durability,item_level,stack_count,enhance_level,option_choice,tab,"
            + "origin_slot,buyout_price,start_bid,current_bid,current_bidder_id,fee_bps,created_at,"
            + "expires_at,status) VALUES(?,101,?,?,'Equip_Blade_01',10,'010101','RARE',100.0,60,1,0,"
            + "NULL,0,0,5000,1000,0,0,500,1000,87400,'ACTIVE')";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, listingId);
      ps.setLong(2, 9000L + listingId);
      ps.setLong(3, 9000L + listingId);
      ps.executeUpdate();
    }
  }

  private static void insertFeeLedger(
      Connection conn, long listingId, long gross, long fee, long net, long settledAt)
      throws Exception {
    String sql =
        "INSERT INTO auction_fee_ledger(listing_id,gross_price,fee_amount,net_proceeds,settled_at)"
            + " VALUES(?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, listingId);
      ps.setLong(2, gross);
      ps.setLong(3, fee);
      ps.setLong(4, net);
      ps.setLong(5, settledAt);
      ps.executeUpdate();
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l077-auction-ledger-audit-");
    try {
      testProbeAOutOfTxWireAudit(tempDir);
      testProbeCBaselineDanglingDebit(tempDir);
      testProbeCClosedDoubleEntryLedger(tempDir);
      System.out.println("L077_AuctionLedgerAuditTest PASSED (" + assertions + " assertions)");
    } finally {
      try (var walk = Files.walk(tempDir)) {
        walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
          try {
            Files.deleteIfExists(p);
          } catch (Exception ignored) {
            // best-effort temp cleanup
          }
        });
      }
    }
  }
}

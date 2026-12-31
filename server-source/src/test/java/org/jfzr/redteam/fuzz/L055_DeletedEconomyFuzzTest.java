// 【模块职责】实弹复现并回归验证 L055 已删角色跨经济系统（交易、拍卖、材料拍卖、点券交易所）容错守卫。
// 【上游入口与下游输出】独立运行或由总测试套件调用；在隔离临时 SQLite 库执行全套漏洞复现与守卫断言。
// 【线程模型与不变量】每个用例独立临时库并自动清理，不修改任何仓库文件或生产数据库。
// 【安全修改指南】调整 L055_DeletedCharacterEconomyGuard 契约后重新编译并执行本类，确保全部断言通过。

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.economy.zenith.AuctionEscrow;
import org.jfzr.feature.Phase9Auction;
import org.jfzr.redteam.guards.L055_DeletedCharacterEconomyGuard;
import org.jfzr.redteam.guards.L055_DeletedCharacterEconomyGuard.CharacterLifeState;
import org.jfzr.redteam.guards.L055_DeletedCharacterEconomyGuard.OrphanCreditAction;
import org.jfzr.redteam.guards.L055_DeletedCharacterEconomyGuard.TradeRefundOutcome;

public final class L055_DeletedEconomyFuzzTest {
  private static int checks;

  private L055_DeletedEconomyFuzzTest() {}

  public static void main(String[] args) throws Exception {
    runAll();
    System.out.println("PASS L055_DeletedEconomyFuzzTest checks=" + checks);
  }

  public static void runAll() throws Exception {
    testBaselineTradeRefundFailAndGuardRescue();
    testTradeSoftDeletedOwnerAndFullBagFallback();
    testBaselineAuctionStuckAndGuardFaultTolerance();
    testMaterialAuctionHardDeletedSellerGuard();
    testCashExchangeSoftDeleteCooldownAndGhostFilter();
    testLegacySchemaWithoutDeleteAtColumn();
  }

  private static void testBaselineTradeRefundFailAndGuardRescue() throws Exception {
    Path dir = Files.createTempDirectory("l055-trade-hard-delete-");
    try (Database db = new Database(dir.resolve("trade.db").toString(), SoloBalance.VANILLA)) {
      initEconomySchema(db);
      var trade = new TradeTransactionService(db, Clock.systemUTC(), 0L);

      seedEquip(db, 1L, 0, 10001L, 7);
      seedEquip(db, 2L, 0, 10002L, 5);
      var session = trade.beginOpenTrade(1L, 2L, "Bob");
      String tradeId = session.tradeId();
      trade.putItem(1L, tradeId, 0, 0, 1, 10001L);
      trade.putItem(2L, tradeId, 0, 0, 1, 10002L);
      trade.putCurrency(1L, tradeId, "GOLD", 1200L);
      trade.putCurrency(1L, tradeId, "DIA", 300L);
      trade.putCurrency(2L, tradeId, "GOLD", 800L);
      trade.putCurrency(2L, tradeId, "DIA", 200L);

      // 硬删对手方 Bob (id=2)，复现基线探针 G7_HARD_DELETE_TRADE_REFUND_FAIL
      exec(db, "DELETE FROM game_character WHERE id=2");

      boolean baselineFailed = false;
      try {
        trade.cancelTrade(1L, tradeId);
      } catch (IllegalArgumentException ex) {
        baselineFailed = ex.getMessage() != null && ex.getMessage().contains("Unknown character");
      }
      check(baselineFailed, "G7_HARD_DELETE_TRADE_REFUND_FAIL: baseline cancelTrade throws Unknown character");
      check(
          "OPEN".equals(queryString(db, "SELECT status FROM trade_sessions WHERE trade_id='" + tradeId + "'")),
          "baseline rollback leaves trade_sessions stuck in OPEN");

      // 使用 L055 防御胶囊执行容错退款
      TradeRefundOutcome outcome =
          TradeModels.runImmediate(
              db, conn -> L055_DeletedCharacterEconomyGuard.refundTradeFaultTolerant(conn, tradeId));
      check("ROLLED_BACK".equals(outcome.finalStatus()), "guard transitions trade to ROLLED_BACK");
      check(outcome.itemsReturned() == 1 && outcome.itemsOrphaned() == 1,
          "guard returns survivor item and orphans hard-deleted item");
      check(outcome.goldReturned() == 1200L && outcome.goldOrphaned() == 800L,
          "guard returns survivor gold and orphans hard-deleted gold");
      check(outcome.diaReturned() == 300L && outcome.diaOrphaned() == 200L,
          "guard returns survivor dia and orphans hard-deleted dia");

      // 校验存活方 Alice 资产 100% 退回且解除 requireNoActiveTrade 锁
      check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 5000L,
          "survivor Alice gold 100% restored");
      check(scalar(db, "SELECT dia FROM game_character WHERE id=1") == 1000L,
          "survivor Alice dia 100% restored");
      check(
          scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=1 AND item_serial=10001") == 1L,
          "survivor Alice item 100% restored");
      check(
          scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=2") == 0L,
          "zero orphan inventory rows inserted for hard-deleted Bob");
      check(
          scalar(db, "SELECT count(*) FROM trade_escrow_items WHERE trade_id='" + tradeId + "' AND state='HELD'") == 0L,
          "no HELD escrow items remain");
      check(
          scalar(db, "SELECT count(*) FROM trade_escrow_items WHERE trade_id='" + tradeId + "' AND owner_id=2 AND state='SETTLED'") == 1L,
          "hard-deleted item escrow marked SETTLED");
      check(
          scalar(db, "SELECT count(*) FROM trade_escrow_currency WHERE trade_id='" + tradeId + "' AND owner_id=2 AND state='SETTLED'") == 2L,
          "hard-deleted currency escrows marked SETTLED");

      // 存活方立即能与 Carol (id=3) 发起新交易
      var newSession = trade.beginOpenTrade(1L, 3L, "Carol");
      check("OPEN".equals(newSession.status()), "survivor Alice unlocked for new trade immediately");

      // 二次调用幂等
      TradeRefundOutcome idempotent =
          TradeModels.runImmediate(
              db, conn -> L055_DeletedCharacterEconomyGuard.refundTradeFaultTolerant(conn, tradeId));
      check(
          idempotent.itemsReturned() == 0 && idempotent.itemsOrphaned() == 0
              && "ROLLED_BACK".equals(idempotent.finalStatus()),
          "refundTradeFaultTolerant is idempotent on ROLLED_BACK session");
    } finally {
      deleteRecursive(dir);
    }
  }

  private static void testTradeSoftDeletedOwnerAndFullBagFallback() throws Exception {
    Path dir = Files.createTempDirectory("l055-trade-soft-delete-");
    try (Database db = new Database(dir.resolve("trade-soft.db").toString(), SoloBalance.VANILLA)) {
      initEconomySchema(db);
      var trade = new TradeTransactionService(db, Clock.systemUTC(), 0L);

      seedEquip(db, 1L, 0, 11001L, 3);
      seedEquip(db, 2L, 0, 11002L, 4);
      var session = trade.beginOpenTrade(1L, 2L, "Bob");
      String tradeId = session.tradeId();
      trade.putItem(1L, tradeId, 0, 0, 1, 11001L);
      trade.putItem(2L, tradeId, 0, 0, 1, 11002L);
      trade.putCurrency(2L, tradeId, "GOLD", 500L);

      // 软删 Bob 并塞满 Alice 装备背包，验证软删方正常退回、满包存活方转邮件
      exec(db, "UPDATE game_character SET delete_at='2026-12-30T00:00:00Z' WHERE id=2");
      fillEquipBag(db, 1L, 60, 70000L);

      TradeRefundOutcome outcome =
          TradeModels.runImmediate(
              db, conn -> L055_DeletedCharacterEconomyGuard.refundTradeFaultTolerant(conn, tradeId));
      check(outcome.itemsReturned() == 2 && outcome.itemsOrphaned() == 0,
          "soft-deleted owner item returned instead of orphaned");
      check(outcome.goldReturned() == 500L && outcome.goldOrphaned() == 0L,
          "soft-deleted owner gold returned instead of orphaned");
      check(scalar(db, "SELECT gold FROM game_character WHERE id=2") == 5000L,
          "soft-deleted Bob gold fully restored");
      check(scalar(db, "SELECT count(*) FROM mail_attachments WHERE item_uid=11001 AND state='HELD'") == 1L,
          "full-bag survivor Alice item delivered to system mail");
    } finally {
      deleteRecursive(dir);
    }
  }

  private static void testBaselineAuctionStuckAndGuardFaultTolerance() throws Exception {
    Path dir = Files.createTempDirectory("l055-auction-hard-delete-");
    try (Database db = new Database(dir.resolve("auction.db").toString(), SoloBalance.VANILLA)) {
      initEconomySchema(db);
      Phase9Auction.installSchema(db);

      // 场景 A: 卖家硬删导致一口价买断抛 Unknown character 冻结挂单
      seedEquip(db, 1L, 0, 20001L, 8);
      var listingSeller = Phase9Auction.listItem(db, 1L, 0, 0, 1, 1000L, 100L, 1, 1000L);
      exec(db, "DELETE FROM game_character WHERE id=1");

      boolean buyoutFailed = false;
      try {
        Phase9Auction.buyout(db, 2L, listingSeller.listingId(), 1010L);
      } catch (IllegalArgumentException ex) {
        buyoutFailed = ex.getMessage() != null && ex.getMessage().contains("Unknown character");
      }
      check(buyoutFailed, "G7_HARD_DELETE_AUCTION_STUCK: buyout throws Unknown character for hard-deleted seller");
      check(
          "ACTIVE".equals(queryString(db, "SELECT status FROM auction_listings WHERE listing_id=" + listingSeller.listingId())),
          "baseline auction listing stays frozen in ACTIVE");

      try (Connection conn = db.open()) {
        check(
            L055_DeletedCharacterEconomyGuard.inspectCharacterState(conn, 1L)
                == CharacterLifeState.HARD_DELETED,
            "inspectCharacterState identifies hard-deleted seller");
        check(
            !L055_DeletedCharacterEconomyGuard.canCreditCharacterSafely(conn, 1L),
            "canCreditCharacterSafely blocks hard-deleted seller credit");
        OrphanCreditAction sellerAction =
            L055_DeletedCharacterEconomyGuard.resolveMissingRecipient(
                conn, "AUCTION_BUYOUT", listingSeller.listingId(), 1L, 950L);
        check(
            !sellerAction.canCredit() && sellerAction.shouldForfeitToOrphan()
                && sellerAction.recipientState() == CharacterLifeState.HARD_DELETED,
            "resolveMissingRecipient routes hard-deleted seller proceeds to orphan write-off");
      }

      // 场景 B: 前最高竞拍者硬删导致新出价退款失败
      seedEquip(db, 2L, 0, 20002L, 6);
      var listingBidder = Phase9Auction.listItem(db, 2L, 0, 0, 1, 2000L, 200L, 1, 1000L);
      Phase9Auction.placeBid(db, 3L, listingBidder.listingId(), 300L, 1010L);
      exec(db, "DELETE FROM game_character WHERE id=3");

      boolean outbidFailed = false;
      try {
        Phase9Auction.placeBid(db, 4L, listingBidder.listingId(), 400L, 1020L);
      } catch (IllegalArgumentException ex) {
        outbidFailed = ex.getMessage() != null && ex.getMessage().contains("Unknown character");
      }
      check(outbidFailed, "G7_HARD_DELETE_AUCTION_STUCK: outbid throws Unknown character for hard-deleted previous bidder");

      try (Connection conn = db.open()) {
        OrphanCreditAction bidderAction =
            L055_DeletedCharacterEconomyGuard.resolveMissingRecipient(
                conn, "AUCTION_BID_REFUND", listingBidder.listingId(), 3L, 300L);
        check(
            !bidderAction.canCredit() && bidderAction.shouldForfeitToOrphan()
                && bidderAction.recipientState() == CharacterLifeState.HARD_DELETED,
            "resolveMissingRecipient routes hard-deleted previous bidder refund to orphan write-off");
        OrphanCreditAction aliveAction =
            L055_DeletedCharacterEconomyGuard.resolveMissingRecipient(
                conn, "AUCTION_BUYOUT", listingBidder.listingId(), 2L, 1900L);
        check(
            aliveAction.canCredit() && !aliveAction.shouldForfeitToOrphan()
                && aliveAction.recipientState() == CharacterLifeState.ACTIVE,
            "resolveMissingRecipient permits crediting ACTIVE seller");
      }
    } finally {
      deleteRecursive(dir);
    }
  }

  private static void testMaterialAuctionHardDeletedSellerGuard() throws Exception {
    Path dir = Files.createTempDirectory("l055-material-auction-");
    try (Database db = new Database(dir.resolve("mat-auction.db").toString(), SoloBalance.VANILLA)) {
      initEconomySchema(db);
      initMaterialAuctionSchema(db);

      long matRowId = seedMaterial(db, 1L, 0, 30001L, 5);
      long orderId =
          TradeModels.runImmediate(
              db,
              conn -> {
                AuctionEscrow.register(conn, 1L, matRowId, 5, 100L, 9_999_999_999L);
                try (Statement st = conn.createStatement();
                    ResultSet rs = st.executeQuery("SELECT oid FROM p9_trades LIMIT 1")) {
                  rs.next();
                  return rs.getLong(1);
                }
              });

      exec(db, "DELETE FROM game_character WHERE id=1");

      boolean settleFailed = false;
      try {
        TradeModels.runImmediate(
            db, conn -> AuctionEscrow.settle(conn, 2L, orderId, 5, 2000L, false));
      } catch (Exception ex) {
        settleFailed = true;
      }
      check(settleFailed, "baseline AuctionEscrow.settle fails when material seller is hard-deleted");

      try (Connection conn = db.open()) {
        check(
            !L055_DeletedCharacterEconomyGuard.canCreditCharacterSafely(conn, 1L),
            "material auction guard detects hard-deleted seller before READ_GOLD_SQL");
        OrphanCreditAction action =
            L055_DeletedCharacterEconomyGuard.resolveMissingRecipient(
                conn, "AUCTION_ESCROW_PAY", orderId, 1L, 475L);
        check(
            !action.canCredit() && action.shouldForfeitToOrphan()
                && "HARD_DELETED_ORPHAN_WRITEOFF".equals(action.reason()),
            "material auction guard provides auditable orphan write-off action");
      }
    } finally {
      deleteRecursive(dir);
    }
  }

  private static void testCashExchangeSoftDeleteCooldownAndGhostFilter() throws Exception {
    Path dir = Files.createTempDirectory("l055-cash-exchange-");
    try (Database db = new Database(dir.resolve("cash.db").toString(), SoloBalance.VANILLA)) {
      initEconomySchema(db);
      exec(
          db,
          "CREATE TABLE p12_cash_exchange_order ("
              + "order_id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL,"
              + "gold_amount INTEGER NOT NULL, exchange_rate REAL NOT NULL,"
              + "status TEXT NOT NULL, updated_at INTEGER NOT NULL)");
      // 1=活跃卖家, 2=72小时软删冷却期卖家, 3=已物理硬删卖家
      exec(db, "UPDATE game_character SET delete_at='2026-12-30T01:00:00Z' WHERE id=2");
      exec(db, "DELETE FROM game_character WHERE id=3");
      exec(
          db,
          "INSERT INTO p12_cash_exchange_order VALUES "
              + "(101, 1, 10000, 10.0, 'LISTED', 1000),"
              + "(102, 2, 20000, 10.0, 'LISTED', 1000),"
              + "(103, 3, 30000, 10.0, 'LISTED', 1000)");

      try (Connection conn = db.open()) {
        String filter = L055_DeletedCharacterEconomyGuard.activeSellerFilterClause("o");
        String sql =
            "SELECT o.order_id FROM p12_cash_exchange_order o WHERE o.status = 'LISTED' AND "
                + filter
                + " ORDER BY o.order_id ASC";
        List<Long> visibleOrders = new ArrayList<>();
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
          while (rs.next()) {
            visibleOrders.add(rs.getLong(1));
          }
        }
        check(
            visibleOrders.equals(List.of(101L)),
            "activeSellerFilterClause hides soft-deleted and hard-deleted ghost orders");

        check(
            !L055_DeletedCharacterEconomyGuard.shouldForfeitExpiredCashEscrow(conn, 1),
            "shouldForfeitExpiredCashEscrow returns false for ACTIVE seller");
        check(
            !L055_DeletedCharacterEconomyGuard.shouldForfeitExpiredCashEscrow(conn, 2),
            "shouldForfeitExpiredCashEscrow returns false for SOFT_DELETED seller in 72h cooldown");
        check(
            L055_DeletedCharacterEconomyGuard.shouldForfeitExpiredCashEscrow(conn, 3),
            "shouldForfeitExpiredCashEscrow returns true for HARD_DELETED seller");
      }
    } finally {
      deleteRecursive(dir);
    }
  }

  private static void testLegacySchemaWithoutDeleteAtColumn() throws Exception {
    Path dir = Files.createTempDirectory("l055-legacy-schema-");
    try (Database db = new Database(dir.resolve("legacy.db").toString(), SoloBalance.VANILLA);
        Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character (id INTEGER PRIMARY KEY, name TEXT, gold INTEGER, dia INTEGER)");
      st.execute("INSERT INTO game_character VALUES (1, 'LegacyHero', 1000, 100)");
      check(
          L055_DeletedCharacterEconomyGuard.inspectCharacterState(conn, 1L)
              == CharacterLifeState.ACTIVE,
          "legacy schema without delete_at treats existing row as ACTIVE");
      check(
          L055_DeletedCharacterEconomyGuard.inspectCharacterState(conn, 999L)
              == CharacterLifeState.HARD_DELETED,
          "legacy schema without delete_at treats missing row as HARD_DELETED");
    } finally {
      deleteRecursive(dir);
    }
  }

  private static void initEconomySchema(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character ("
              + "id INTEGER PRIMARY KEY, account_id INTEGER DEFAULT 0, name TEXT,"
              + "gold INTEGER, dia INTEGER, level INTEGER DEFAULT 60, delete_at TEXT)");
      st.execute("CREATE TABLE inventory_tab_map (tab_value INTEGER PRIMARY KEY, code TEXT)");
      st.execute(
          "INSERT INTO inventory_tab_map VALUES "
              + "(0,'EQUIPMENT_TAB'),(1,'CONSUME_TAB'),(2,'QUEST_TAB'),(3,'MATERIAL_TAB'),(4,'AVATAR_TAB')");
      st.execute(
          "CREATE TABLE character_inventory ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, slot_key INTEGER,"
              + "slot_index INTEGER, item_serial INTEGER, item_serial_hi INTEGER DEFAULT 0,"
              + "item_id TEXT, item_row_id INTEGER, grade TEXT, durability REAL,"
              + "stack_count INTEGER, equipped INTEGER DEFAULT 0, tab INTEGER,"
              + "enhance_level INTEGER DEFAULT 0, option_choice TEXT, expire_time TEXT)");
      st.execute(
          "CREATE TABLE ItemInfo ("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT, InventoryTab TEXT,"
              + "MarketCategory TEXT, ItemLevel INTEGER DEFAULT 60, Grade TEXT DEFAULT 'RARE',"
              + "MaxStackCount INTEGER DEFAULT 1, MaxPossessionLimit INTEGER DEFAULT 0,"
              + "EquipInfo_MaxDurability REAL DEFAULT 100)");
      st.execute(
          "CREATE TABLE track2_mail ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,"
              + "milestone INTEGER NOT NULL, title TEXT NOT NULL, message TEXT NOT NULL,"
              + "sent_at INTEGER NOT NULL, gold INTEGER NOT NULL CHECK(gold>=0),"
              + "item TEXT NOT NULL, quantity INTEGER NOT NULL CHECK(quantity>=0),"
              + "is_read INTEGER NOT NULL DEFAULT 0, claimed INTEGER NOT NULL DEFAULT 0,"
              + "deleted INTEGER NOT NULL DEFAULT 0, UNIQUE(owner,milestone))");
      st.execute(
          "CREATE TABLE p4_mail_delivery ("
              + "owner INTEGER NOT NULL, source_key TEXT NOT NULL,"
              + "mail_id INTEGER NOT NULL UNIQUE, PRIMARY KEY(owner,source_key))");
      st.execute(
          "INSERT INTO game_character(id,account_id,name,gold,dia,level) VALUES "
              + "(1,101,'Alice',5000,1000,60),(2,102,'Bob',5000,1000,60),"
              + "(3,103,'Carol',5000,1000,60),(4,104,'Dave',5000,1000,60)");
      st.execute(
          "INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,ItemLevel,Grade,MaxStackCount) "
              + "VALUES (10,'Equip_Blade_01','NONE','EQUIPMENT_TAB','010101',60,'RARE',1),"
              + "(20,'Material_Core_01','NONE','MATERIAL_TAB','050101',60,'RARE',99)");
      MailService.ensureSchema(conn);
    }
    TradeTransactionService.installSchema(db);
  }

  private static void initMaterialAuctionSchema(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE p9_trades ("
              + "oid INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER NOT NULL,"
              + "item TEXT NOT NULL, qty INTEGER NOT NULL, price INTEGER NOT NULL,"
              + "expires INTEGER NOT NULL)");
    }
  }

  private static void seedEquip(Database db, long ownerId, int slot, long uid, int enhance)
      throws Exception {
    exec(
        db,
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
            + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level) "
            + "VALUES(" + ownerId + "," + (400 + slot) + "," + slot + "," + uid
            + ",0,'Equip_Blade_01',10,'RARE',100.0,1,0,0," + enhance + ")");
  }

  private static long seedMaterial(Database db, long ownerId, int slot, long uid, int qty)
      throws Exception {
    exec(
        db,
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
            + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level) "
            + "VALUES(" + ownerId + "," + (400 + slot) + "," + slot + "," + uid
            + ",0,'Material_Core_01',20,'RARE',100.0," + qty + ",0,3,0)");
    return scalar(db, "SELECT id FROM character_inventory WHERE character_id=" + ownerId + " AND item_serial=" + uid);
  }

  private static void fillEquipBag(Database db, long ownerId, int slots, long serialBase)
      throws Exception {
    for (int slot = 0; slot < slots; slot++) {
      if (scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=" + ownerId
          + " AND tab=0 AND equipped=0 AND slot_index=" + slot) == 0L) {
        seedEquip(db, ownerId, slot, serialBase + slot, 0);
      }
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static String queryString(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getString(1) : "";
    }
  }

  private static void deleteRecursive(Path dir) throws Exception {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (var stream = Files.walk(dir)) {
      stream.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // Best-effort temp cleanup.
        }
      });
    }
  }

  private static void check(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError("FAIL: " + label);
    }
    checks++;
  }
}

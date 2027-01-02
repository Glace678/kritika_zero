// 【职责】固化 L077 材料托管拍卖 1 金币挂单（net == 0）基线拒买复现、单价边界对照与复式账本借贷平衡回归测试。
// 【上下游】在隔离临时 SQLite 上验证 AuctionEscrow 基线行为与 L077_EscrowMinNetBoundaryGuard 守卫胶囊。
// 【线程与不变量】单测独占临时目录并在结束时清理；验证 net == 0 时买家 -1、税费账户 +1、卖家 +0 且绝不触发 0 额 transfer。
// 【验证入口】以 java -ea org.jfzr.redteam.race.L077_EscrowMinNetBoundaryTest 运行。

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
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.P12MarketAudit;
import org.jfzr.feature.Phase9Auction;
import org.jfzr.redteam.guards.L077_EscrowMinNetBoundaryGuard;
import org.jfzr.redteam.guards.L077_EscrowMinNetBoundaryGuard.SettlementNet;

public final class L077_EscrowMinNetBoundaryTest {
  private static int assertions;

  private L077_EscrowMinNetBoundaryTest() {}

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("L077_EscrowMinNetBoundaryTest failed: " + label);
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
    exec(db, "INSERT INTO account VALUES(1,'AccSeller',0,0),(2,'AccBuyer',0,0)");
    exec(db, "INSERT INTO game_character VALUES"
        + "(101,1,'Seller',1000,0,60,NULL,'now'),"
        + "(201,2,'Buyer',1000,0,60,NULL,'now')");
    exec(db, "INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,ItemLevel,Grade,MaxStackCount) VALUES"
        + "(13,'Material_Ore_01','NONE','MATERIAL_TAB','040500',1,'LOW',99)");
    Phase9Auction.installSchema(db);
    TradeModels.runImmediate(db, conn -> {
      P12MarketAudit.ensureAuditSchema(conn);
      return null;
    });
  }

  private static void testComputeSettlementNetBoundaries() {
    SettlementNet oneGold = L077_EscrowMinNetBoundaryGuard.computeSettlementNet(1L, 500);
    check(oneGold.fee() == 1L && oneGold.net() == 0L, "1 金币默认 5% 税率应得 fee=1, net=0");
    check(!oneGold.shouldCreditSeller(), "net == 0 时 shouldCreditSeller 必须为 false");
    check(oneGold.shouldCollectFee(), "fee == 1 时 shouldCollectFee 必须为 true");

    SettlementNet twoGold = L077_EscrowMinNetBoundaryGuard.computeSettlementNet(2L, 500);
    check(twoGold.fee() == 1L && twoGold.net() == 1L, "2 金币默认 5% 税率应得 fee=1, net=1");
    check(twoGold.shouldCreditSeller() && twoGold.shouldCollectFee(), "net=1, fee=1 双方均需记账");

    SettlementNet nineteen = L077_EscrowMinNetBoundaryGuard.computeSettlementNet(19L, 500);
    check(nineteen.fee() == 1L && nineteen.net() == 18L, "19 金币应与原版 ceil 公式一致得 fee=1, net=18");

    SettlementNet twentyOne = L077_EscrowMinNetBoundaryGuard.computeSettlementNet(21L, 500);
    check(twentyOne.fee() == 2L && twentyOne.net() == 19L, "21 金币应与原版 ceil 公式一致得 fee=2, net=19");

    SettlementNet zeroTax = L077_EscrowMinNetBoundaryGuard.computeSettlementNet(1L, 0);
    check(zeroTax.fee() == 0L && zeroTax.net() == 1L, "0 税率下 1 金币应得 fee=0, net=1");
    check(zeroTax.shouldCreditSeller() && !zeroTax.shouldCollectFee(), "0 税率时跳过税费入账、正常给卖家打款");

    expectThrows(
        IllegalArgumentException.class,
        () -> L077_EscrowMinNetBoundaryGuard.computeSettlementNet(0L, 500),
        "cost == 0 必须拒绝");
    expectThrows(
        IllegalArgumentException.class,
        () -> L077_EscrowMinNetBoundaryGuard.computeSettlementNet(-5L, 500),
        "负数 cost 必须拒绝");
    expectThrows(
        IllegalArgumentException.class,
        () -> L077_EscrowMinNetBoundaryGuard.computeSettlementNet((long) Integer.MAX_VALUE + 1L, 500),
        "超过 32 位上限 cost 必须拒绝");
    expectThrows(
        IllegalArgumentException.class,
        () -> L077_EscrowMinNetBoundaryGuard.computeSettlementNet(10L, -1),
        "负数 feeBps 必须拒绝");
  }

  private static void testBaselineOneGoldRejectedVsTwoGoldSettled(Path dir) throws Exception {
    Path dbPath = dir.resolve("baseline-contrast.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedSchema(db);
      exec(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
          + "item_id,item_row_id,grade,durability,stack_count,equipped,tab) VALUES"
          + "(101,0,0,7001,0,'Material_Ore_01',13,'LOW',100.0,1,0,3),"
          + "(101,1,1,7002,0,'Material_Ore_01',13,'LOW',100.0,3,0,3)");
      long rowSingle = queryLong(db, "SELECT id FROM character_inventory WHERE item_serial=7001");
      long rowTriple = queryLong(db, "SELECT id FROM character_inventory WHERE item_serial=7002");

      TradeModels.runImmediate(db, conn -> {
        AuctionEscrow.register(conn, 101L, rowSingle, 1, 1L, 9_999_999L);
        AuctionEscrow.register(conn, 101L, rowTriple, 3, 1L, 9_999_999L);
        return null;
      });
      long oidSingle = queryLong(db, "SELECT oid FROM p9_trades WHERE qty=1 AND price=1");
      long oidTriple = queryLong(db, "SELECT oid FROM p9_trades WHERE qty=3 AND price=1");

      // 基线复现 1：price=1, units=1 直接被 AuctionEscrow.pay 的 require(net > 0) 永久拒买
      expectThrows(
          IllegalArgumentException.class,
          () -> TradeModels.runImmediate(db, conn -> AuctionEscrow.settle(conn, 201L, oidSingle, 1, 2000L, false)),
          "基线 price=1, units=1 必然触发 require(net > 0) 拒买");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=201") == 1000L, "拒买回滚后买家金币不变");
      check(queryLong(db, "SELECT qty FROM p9_trades WHERE oid=?", oidSingle) == 1L, "拒买回滚后挂单滞留");

      // 基线对照 2：price=1, units=2 成交（cost=2, fee=1, net=1）
      int bought = TradeModels.runImmediate(
          db, conn -> AuctionEscrow.settle(conn, 201L, oidTriple, 2, 2001L, false));
      check(bought == 2, "对照 price=1, units=2 正常成交");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=201") == 998L, "买家扣 2 金币得 998");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=101") == 1001L, "卖家收净额 1 金币得 1001");
      check(
          queryLong(db, "SELECT balance FROM economy_system_account WHERE account='system:auction_fee' AND asset='GOLD'")
              == 1L,
          "税费账户入账 1 金币");

      // 基线复现 3：拆单剩余末件（qty=1, price=1）永久不可购买
      expectThrows(
          IllegalArgumentException.class,
          () -> TradeModels.runImmediate(db, conn -> AuctionEscrow.settle(conn, 201L, oidTriple, 1, 2002L, false)),
          "基线拆单末件 price=1, units=1 永久不可购买");
      check(queryLong(db, "SELECT qty FROM p9_trades WHERE oid=?", oidTriple) == 1L, "拆单末件永久滞留");
    }
  }

  private static void testGuardZeroNetDoubleEntryBalance(Path dir) throws Exception {
    Path dbPath = dir.resolve("guard-zero-net.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedSchema(db);

      // 场景 1：price=1, units=1（cost=1, fee=1, net=0）—— 买家 -1、税费账户 +1、卖家 +0，绝不调用 0 额 transfer
      SettlementNet zeroNet = TradeModels.runImmediate(db, conn -> {
        var ledger = new UnifiedGameLedgerRepository(conn, 0x3356, "l077:guard:net0:1");
        return L077_EscrowMinNetBoundaryGuard.settleEscrowPayment(conn, ledger, 10L, 1, 101L, 201L, 1L, 500);
      });
      check(zeroNet.fee() == 1L && zeroNet.net() == 0L && !zeroNet.shouldCreditSeller(), "net == 0 结算拆解正确");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=201") == 999L, "买家严格扣减 1 金币（-1）");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=101") == 1000L, "卖家严格不变（+0）");
      check(
          queryLong(db, "SELECT balance FROM economy_system_account WHERE account='system:auction_fee' AND asset='GOLD'")
              == 1L,
          "system:auction_fee 严格入账 +1 金币");
      check(
          queryLong(db, "SELECT COUNT(*) FROM economy_double_entry_journal") == 2L,
          "net == 0 仅写入 1 对（2 行）税费分录，未写入 0 额卖家分录");
      check(
          queryLong(db, "SELECT COUNT(*) FROM economy_double_entry_journal WHERE sink_account='character:101'") == 0L,
          "net == 0 不得产生任何卖家贷方分录");
      check(
          queryLong(db, "SELECT COALESCE(SUM(delta_amount), 0) FROM economy_double_entry_journal") == 0L,
          "复式账本全表借贷净差严格为 0");
      check(
          queryLong(db, "SELECT COUNT(*) FROM track2_mail WHERE owner=101") == 0L,
          "net == 0 不得给卖家发送 0 额邮件");
    }
  }

  private static void testGuardFullWalletAndZeroTaxBoundaries(Path dir) throws Exception {
    Path dbPath = dir.resolve("guard-full-wallet.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedSchema(db);

      // 场景 1：0 税率下 cost=1（fee=0, net=1）不调用 0 额 consume，卖家正常收 1 金币
      SettlementNet zeroTax = TradeModels.runImmediate(db, conn -> {
        var ledger = new UnifiedGameLedgerRepository(conn, 0x3356, "l077:guard:fee0:1");
        return L077_EscrowMinNetBoundaryGuard.settleEscrowPayment(conn, ledger, 10L, 1, 101L, 201L, 1L, 0);
      });
      check(zeroTax.shouldCreditSeller() && !zeroTax.shouldCollectFee(), "0 税率应仅打款卖家、跳过税费");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=101") == 1001L, "0 税率卖家收 1 金币");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=201") == 999L, "0 税率买家扣 1 金币");

      // 场景 2：卖家满钱包时 net == 0 直接跳过，不触发邮件兜底也不报错
      exec(db, "UPDATE game_character SET gold=2147483647 WHERE id=101");
      TradeModels.runImmediate(db, conn -> {
        var ledger = new UnifiedGameLedgerRepository(conn, 0x3356, "l077:guard:net0:fullwallet");
        return L077_EscrowMinNetBoundaryGuard.settleEscrowPayment(conn, ledger, 11L, 1, 101L, 201L, 1L, 500);
      });
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=201") == 998L, "满钱包卖家 net == 0 买家再扣 1 金币");
      check(queryLong(db, "SELECT COUNT(*) FROM track2_mail WHERE owner=101") == 0L, "满钱包卖家 net == 0 不发 0 金币邮件");

      // 场景 3：满钱包卖家在 cost=2（net=1, fee=1）时正常走货币邮件兜底且账本守恒
      SettlementNet mailFallback = TradeModels.runImmediate(db, conn -> {
        var ledger = new UnifiedGameLedgerRepository(conn, 0x3356, "l077:guard:net1:mail");
        return L077_EscrowMinNetBoundaryGuard.settleEscrowPayment(conn, ledger, 12L, 2, 101L, 201L, 2L, 500);
      });
      check(mailFallback.shouldCreditSeller() && mailFallback.net() == 1L && mailFallback.fee() == 1L, "cost=2 拆解正确");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=201") == 996L, "买家再扣 2 金币得 996");
      check(queryLong(db, "SELECT COUNT(*) FROM track2_mail WHERE owner=101 AND gold=1") == 1L, "满钱包卖家收到 1 金币邮件");
      check(
          queryLong(db, "SELECT balance FROM economy_system_account WHERE account='system:auction_fee' AND asset='GOLD'")
              == 2L,
          "含税两笔成交累计税费严格为 2 金币");
      check(
          queryLong(db, "SELECT COALESCE(SUM(delta_amount), 0) FROM economy_double_entry_journal") == 0L,
          "全部场景结束后复式账本借贷净差仍严格为 0");
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l077-escrow-min-net-");
    try {
      testComputeSettlementNetBoundaries();
      testBaselineOneGoldRejectedVsTwoGoldSettled(tempDir);
      testGuardZeroNetDoubleEntryBalance(tempDir);
      testGuardFullWalletAndZeroTaxBoundaries(tempDir);
      System.out.println("L077_EscrowMinNetBoundaryTest PASSED (" + assertions + " assertions)");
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

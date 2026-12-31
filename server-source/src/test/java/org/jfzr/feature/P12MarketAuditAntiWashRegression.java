// 【模块职责】回归验证 P12MarketAudit fail-closed、TTL 缓存失效、全链路同账号防对倒、异常成交价审计与资金守恒巡检。
// 【上游入口与下游输出】在隔离临时 SQLite 上覆盖 Phase9Auction、AuctionEscrow、P12CashExchange、P12EconomyService 与 P12MarketAudit。
// 【线程模型与不变量】单测独占临时库，清理系统属性并关闭 P12WaveRouter 批写引擎，不触碰正式存档。
// 【安全修改指南】以 java -ea org.jfzr.feature.P12MarketAuditAntiWashRegression 运行，修改审计阈值或防对倒规则后必须复测。

package org.jfzr.feature;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.zenith.AuctionEscrow;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;
import org.jfzr.session.Session;

public final class P12MarketAuditAntiWashRegression {
  private static int assertions;

  private P12MarketAuditAntiWashRegression() {}

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("P12MarketAuditAntiWashRegression failed: " + label);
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

  private static long[] wallet(Database db, long charId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT gold, dia FROM game_character WHERE id=?")) {
      ps.setLong(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        return new long[] {rs.getLong(1), rs.getLong(2)};
      }
    }
  }

  private static Session makeSession(int charId, long accountId, String name) {
    Session s = new Session("audit-" + charId, null, null);
    s.characterId(charId);
    s.accountId(accountId);
    s.playerSerial(charId * 10);
    s.account(name);
    return s;
  }

  private static Map<String, Object> dispatch(Database db, Session actor, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(db, actor, new Packet(opcode, body), sink::add);
    if (sink.isEmpty()) {
      return Map.of();
    }
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), sink.get(0).body());
  }

  private static void seedFullSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
        + " cash_point INTEGER NOT NULL DEFAULT 0, banned INTEGER NOT NULL DEFAULT 0)");
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
        + " name TEXT, gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0,"
        + " level INTEGER NOT NULL DEFAULT 60, delete_at TEXT, updated_at TEXT)");
    exec(db, "CREATE TABLE inventory_tab_map(tab_value INTEGER PRIMARY KEY, code TEXT, scope TEXT NOT NULL DEFAULT 'ACCOUNT')");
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
    exec(db, "CREATE TABLE p12_content_shop_item(shop_entry_id TEXT PRIMARY KEY,"
        + " output_item_id TEXT NOT NULL, price INTEGER NOT NULL, stack_count INTEGER NOT NULL DEFAULT 1)");
    exec(db, "CREATE TABLE p12_content_item_price(item_id TEXT PRIMARY KEY,"
        + " grade TEXT DEFAULT 'RARE', item_level INTEGER DEFAULT 1,"
        + " sell_price INTEGER NOT NULL, buy_price INTEGER NOT NULL DEFAULT 0,"
        + " can_sell INTEGER NOT NULL DEFAULT 1)");
    exec(db, "INSERT INTO account VALUES(1,'AccAlice',5000,0),(2,'AccBob',5000,0)");
    exec(db, "INSERT INTO game_character VALUES"
        + "(101,1,'AliceMain',100000,5000,60,NULL,'now'),"
        + "(102,1,'AliceAlt',100000,5000,60,NULL,'now'),"
        + "(201,2,'BobMain',100000,5000,60,NULL,'now')");
    exec(db, "INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,ItemLevel,Grade,MaxStackCount) VALUES"
        + "(10,'Equip_Blade_01','NONE','EQUIPMENT_TAB','010101',60,'RARE',1),"
        + "(11,'Equip_Cold_01','NONE','EQUIPMENT_TAB','010101',60,'RARE',1),"
        + "(13,'Material_Ore_01','NONE','MATERIAL_TAB','040500',1,'LOW',99)");
    exec(db, "INSERT INTO p12_content_shop_item VALUES('shop_1','Material_Ore_01',1000,1)");
    exec(db, "INSERT INTO p12_content_item_price VALUES('Material_Ore_01','LOW',1,100,1000,1)");
  }

  private static void testFailClosedAndTtlCache(Path dir) throws Exception {
    check(!P12MarketAudit.enforceRuntimeArbitrageGuard(null),
        "null stateDao must fail-closed (return false)");
    check(!P12EconomyService.enforceRuntimeArbitrageGuard(null),
        "P12EconomyService.enforceRuntimeArbitrageGuard(null) must fail-closed");
    check(!P12MarketAudit.enforceRuntimeArbitrageGuard(new P12WaveStateDao(null)),
        "stateDao with null database must fail-closed");
    check(!P12EconomyService.runConservationPatrol(null).passed(),
        "conservation patrol with null stateDao must fail-closed");

    // Storage error -> fail-closed
    Path brokenPath = dir.resolve("broken-audit.db");
    try (Database brokenDb = new Database(brokenPath.toString(), SoloBalance.VANILLA)) {
      exec(brokenDb, "CREATE TABLE p12_content_shop_item(bad_col TEXT)");
      exec(brokenDb, "CREATE TABLE p12_content_item_price(bad_col TEXT)");
      P12WaveStateDao brokenDao = new P12WaveStateDao(brokenDb);
      check(!P12MarketAudit.enforceRuntimeArbitrageGuard(brokenDao),
          "corrupted audit storage must fail-closed");
    }

    // TTL refresh + active invalidation after settlement
    Path ttlPath = dir.resolve("ttl-audit.db");
    try (Database db = new Database(ttlPath.toString(), SoloBalance.VANILLA)) {
      seedFullSchema(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      long t0 = 1_000_000L;
      check(P12MarketAudit.enforceRuntimeArbitrageGuard(dao, t0), "clean catalog allowed at t0");
      check(P12MarketAudit.enforceRuntimeArbitrageGuard(dao, t0 + 1_000L),
          "cached result still returned within TTL when catalog fingerprint unchanged");

      // Inject arbitrage into catalog: buy 100, sell 500 -> fingerprint invalidates cache immediately
      exec(db, "UPDATE p12_content_shop_item SET price=100 WHERE shop_entry_id='shop_1'");
      exec(db, "UPDATE p12_content_item_price SET sell_price=500 WHERE item_id='Material_Ore_01'");
      check(!P12MarketAudit.enforceRuntimeArbitrageGuard(dao, t0 + 1_000L),
          "catalog fingerprint change immediately invalidates cache and blocks arbitrage within TTL");
      check(!P12MarketAudit.enforceRuntimeArbitrageGuard(dao, t0 + 60_001L),
          "cache auto-refreshes after 60s TTL and blocks arbitrage");

      // Restore clean catalog, warm cache, then verify Phase9Auction.buyout actively invalidates cache
      exec(db, "UPDATE p12_content_shop_item SET price=1000 WHERE shop_entry_id='shop_1'");
      exec(db, "UPDATE p12_content_item_price SET sell_price=100 WHERE item_id='Material_Ore_01'");
      P12MarketAudit.clearArbitrageCache(db);
      check(P12MarketAudit.enforceRuntimeArbitrageGuard(dao), "restored clean catalog cached as safe");

      exec(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
          + "item_id,item_row_id,grade,durability,stack_count,equipped,tab) "
          + "VALUES(101,0,0,5001,0,'Equip_Blade_01',10,'RARE',100.0,1,0,0)");
      var listing = Phase9Auction.listItem(db, 101L, 0, 0, 1, 2000L, 500L, 1, 1000L);
      // Corrupt shop offer while cache is warm
      exec(db, "UPDATE p12_content_shop_item SET price=100 WHERE shop_entry_id='shop_1'");
      exec(db, "UPDATE p12_content_item_price SET sell_price=500 WHERE item_id='Material_Ore_01'");
      // Buyout commits and actively invalidates cache
      Phase9Auction.buyout(db, 201L, listing.listingId(), 1010L);
      check(!P12MarketAudit.enforceRuntimeArbitrageGuard(dao),
          "auction buyout actively invalidates arbitrage cache immediately");
    }
  }

  private static void testSameAccountAntiWashAllChannels(Path dir) throws Exception {
    Path dbPath = dir.resolve("anti-wash.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedFullSchema(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      // 1. Phase9Auction: same-account bid & buyout blocked with zero gold movement
      exec(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
          + "item_id,item_row_id,grade,durability,stack_count,equipped,tab) VALUES"
          + "(101,0,0,6001,0,'Equip_Blade_01',10,'RARE',100.0,1,0,0),"
          + "(101,1,1,6002,0,'Equip_Blade_01',10,'RARE',100.0,1,0,0)");
      var listing1 = Phase9Auction.listItem(db, 101L, 0, 0, 1, 5000L, 1000L, 1, 2000L);
      long aliceMainGold0 = wallet(db, 101L)[0];
      long aliceAltGold0 = wallet(db, 102L)[0];

      expectThrows(
          P12MarketAudit.SameAccountTradeException.class,
          () -> Phase9Auction.placeBid(db, 102L, listing1.listingId(), 1500L, 2001L),
          "same-account auction bid rejected");
      check(wallet(db, 101L)[0] == aliceMainGold0 && wallet(db, 102L)[0] == aliceAltGold0,
          "zero gold movement after same-account bid rejection");
      check(Phase9Auction.getListing(db, listing1.listingId()).currentBidderId() == 0L,
          "listing has no bidder after same-account bid rejection");
      check(queryLong(db, "SELECT COUNT(*) FROM p12_market_audit_log WHERE event_type='SAME_ACCOUNT_BLOCK'"
          + " AND channel='AUCTION_BID' AND seller_id=101 AND buyer_id=102 AND blocked=1") == 1L,
          "same-account bid rejection persisted in audit log");

      expectThrows(
          P12MarketAudit.SameAccountTradeException.class,
          () -> Phase9Auction.buyout(db, 102L, listing1.listingId(), 2002L),
          "same-account auction buyout rejected");
      check(wallet(db, 101L)[0] == aliceMainGold0 && wallet(db, 102L)[0] == aliceAltGold0,
          "zero gold movement after same-account buyout rejection");
      check("ACTIVE".equals(Phase9Auction.getListing(db, listing1.listingId()).status()),
          "listing remains ACTIVE after same-account buyout rejection");
      check(queryLong(db, "SELECT COUNT(*) FROM p12_market_audit_log WHERE event_type='SAME_ACCOUNT_BLOCK'"
          + " AND channel='AUCTION_BUYOUT' AND seller_id=101 AND buyer_id=102 AND blocked=1") == 1L,
          "same-account buyout rejection persisted in audit log");

      // Cross-account bid and buyout succeed
      var bidByBob = Phase9Auction.placeBid(db, 201L, listing1.listingId(), 1500L, 2003L);
      check(bidByBob.currentBidderId() == 201L && bidByBob.currentBid() == 1500L,
          "cross-account bid succeeds");
      var buyoutByBob = Phase9Auction.buyout(db, 201L, listing1.listingId(), 2004L);
      check("SOLD".equals(buyoutByBob.status()), "cross-account buyout succeeds");

      // 2. AuctionEscrow: same-account material buy blocked with zero gold movement
      exec(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
          + "item_id,item_row_id,grade,durability,stack_count,equipped,tab) "
          + "VALUES(101,0,0,7001,0,'Material_Ore_01',13,'LOW',100.0,10,0,3)");
      long matRowId = queryLong(db, "SELECT id FROM character_inventory WHERE character_id=101 AND item_serial=7001");
      long escrowOrder;
      try (Connection conn = db.open()) {
        AuctionEscrow.register(conn, 101L, matRowId, 5, 200L, 9_000_000L);
        escrowOrder = queryLong(db, "SELECT oid FROM p9_trades WHERE owner=101 ORDER BY oid DESC LIMIT 1");
      }
      long aliceMainBeforeEscrow = wallet(db, 101L)[0];
      long aliceAltBeforeEscrow = wallet(db, 102L)[0];
      try (Connection conn = db.open()) {
        expectThrows(
            P12MarketAudit.SameAccountTradeException.class,
            () -> AuctionEscrow.settle(conn, 102L, escrowOrder, 2, 2005L, false),
            "same-account AuctionEscrow buy rejected");
      }
      check(wallet(db, 101L)[0] == aliceMainBeforeEscrow && wallet(db, 102L)[0] == aliceAltBeforeEscrow,
          "zero gold movement after same-account AuctionEscrow rejection");
      check(queryLong(db, "SELECT qty FROM economy_auction_escrow WHERE oid=?", escrowOrder) == 5L,
          "escrow quantity unchanged after same-account rejection");
      check(queryLong(db, "SELECT COUNT(*) FROM p12_market_audit_log WHERE event_type='SAME_ACCOUNT_BLOCK'"
          + " AND channel='AUCTION_ESCROW' AND seller_id=101 AND buyer_id=102 AND blocked=1") == 1L,
          "same-account AuctionEscrow rejection persisted in audit log");

      // Cross-account AuctionEscrow buy succeeds
      try (Connection conn = db.open()) {
        int bought = AuctionEscrow.settle(conn, 201L, escrowOrder, 2, 2006L, false);
        check(bought == 2, "cross-account AuctionEscrow buy succeeds");
      }

      // 3. P12CashExchange: same-account partial & full buy blocked with zero fund movement
      Session aliceMain = makeSession(101, 1L, "AliceMain");
      Session aliceAlt = makeSession(102, 1L, "AliceAlt");
      Session bobMain = makeSession(201, 2L, "BobMain");

      Map<String, Object> reg = dispatch(db, aliceMain, P12EconomyService.OP_CASH_EXCHANGE_REGISTER,
          new PacketWriter().u32(1000).u32(100).u32(24).toByteArray());
      long orderId = ((Number) reg.get("CashExchangeSerial")).longValue();
      check(orderId > 0L, "cash exchange order registered");

      long[] main0 = wallet(db, 101L);
      long[] alt0 = wallet(db, 102L);
      Map<String, Object> partialSame = dispatch(db, aliceAlt, P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD,
          new PacketWriter().u64(orderId).u32(400).u32(40).toByteArray());
      check(((Number) partialSame.get("Result")).intValue() == 1,
          "same-account partial cash exchange buy rejected");
      long[] main1 = wallet(db, 101L);
      long[] alt1 = wallet(db, 102L);
      check(main1[0] == main0[0] && main1[1] == main0[1] && alt1[0] == alt0[0] && alt1[1] == alt0[1],
          "zero fund movement on same-account partial cash exchange buy");

      Map<String, Object> fullSame = dispatch(db, aliceAlt, P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD,
          new PacketWriter().u64(orderId).u32(1000).u32(100).toByteArray());
      check(((Number) fullSame.get("Result")).intValue() == 1,
          "same-account full cash exchange buy rejected");
      long[] main2 = wallet(db, 101L);
      long[] alt2 = wallet(db, 102L);
      check(main2[0] == main0[0] && main2[1] == main0[1] && alt2[0] == alt0[0] && alt2[1] == alt0[1],
          "zero fund movement on same-account full cash exchange buy");
      check(queryLong(db, "SELECT COUNT(*) FROM p12_market_audit_log WHERE event_type='SAME_ACCOUNT_BLOCK'"
          + " AND channel LIKE 'CASH_EXCHANGE_%' AND seller_id=101 AND buyer_id=102 AND blocked=1") >= 2L,
          "same-account cash exchange rejections persisted in audit log");

      // Cross-account partial + full buy succeed and trigger conservation verification
      Map<String, Object> partialBob = dispatch(db, bobMain, P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD,
          new PacketWriter().u64(orderId).u32(400).u32(40).toByteArray());
      check(((Number) partialBob.get("Result")).intValue() == 0,
          "cross-account partial cash exchange buy succeeds");
      Map<String, Object> fullBob = dispatch(db, bobMain, P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD,
          new PacketWriter().u64(orderId).u32(600).u32(60).toByteArray());
      check(((Number) fullBob.get("Result")).intValue() == 0,
          "cross-account remaining cash exchange buy succeeds");

      check(P12EconomyService.runConservationPatrol(dao).passed(),
          "conservation patrol passes after valid trades");
      P12WaveRouter.shutdownBatchEngine(db);
    }
  }

  private static void testAbnormalDealPriceAudit(Path dir) throws Exception {
    Path dbPath = dir.resolve("abnormal-price.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedFullSchema(db);
      exec(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
          + "item_id,item_row_id,grade,durability,stack_count,equipped,tab) VALUES"
          + "(101,0,0,8001,0,'Equip_Cold_01',11,'RARE',100.0,1,0,0),"
          + "(101,1,1,8002,0,'Equip_Cold_01',11,'RARE',100.0,1,0,0),"
          + "(101,2,2,8003,0,'Equip_Cold_01',11,'RARE',100.0,1,0,0)");

      // Cold start: first deal establishes baseline without false alarm
      var cold = Phase9Auction.listItem(db, 101L, 0, 0, 1, 1000L, 100L, 1, 3000L);
      Phase9Auction.buyout(db, 201L, cold.listingId(), 3001L);
      check(queryLong(db, "SELECT COUNT(*) FROM p12_market_audit_log WHERE event_type='ABNORMAL_PRICE'") == 0L,
          "cold start deal does not trigger false-positive abnormal price alert");

      // 8x deviation with default warn-only mode: allowed but logged
      var warn = Phase9Auction.listItem(db, 101L, 0, 1, 1, 8000L, 100L, 1, 3002L);
      Phase9Auction.buyout(db, 201L, warn.listingId(), 3003L);
      check(queryLong(db, "SELECT COUNT(*) FROM p12_market_audit_log WHERE event_type='ABNORMAL_PRICE'"
          + " AND item_id='Equip_Cold_01' AND blocked=0") == 1L,
          "8x price deviation recorded in audit log without blocking by default");

      // Hard-block mode enabled: 50000 vs avg(1000,8000)=4500 -> 11.1x >= 10.0 -> blocked!
      var extreme = Phase9Auction.listItem(db, 101L, 0, 2, 1, 50000L, 100L, 1, 3004L);
      long bobGoldBefore = wallet(db, 201L)[0];
      System.setProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP, "10.0");
      try {
        expectThrows(
            P12MarketAudit.AbnormalPriceBlockedException.class,
            () -> Phase9Auction.buyout(db, 201L, extreme.listingId(), 3005L),
            "extreme price deviation hard-blocked when configured");
      } finally {
        System.clearProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP);
      }
      check(wallet(db, 201L)[0] == bobGoldBefore,
          "hard-blocked abnormal price buyout leaves buyer gold unchanged");
      check("ACTIVE".equals(Phase9Auction.getListing(db, extreme.listingId()).status()),
          "hard-blocked listing stays ACTIVE");
      check(queryLong(db, "SELECT COUNT(*) FROM p12_market_audit_log WHERE event_type='ABNORMAL_PRICE'"
          + " AND item_id='Equip_Cold_01' AND blocked=1") == 1L,
          "hard-blocked abnormal price event persisted with blocked=1");
    }
  }

  private static void testConservationPatrolDetectsViolations(Path dir) throws Exception {
    Path dbPath = dir.resolve("conservation-patrol.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedFullSchema(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session alice = makeSession(101, 1L, "AliceMain");
      Session bob = makeSession(201, 2L, "BobMain");

      // Valid betting round settlement + payout
      P12EconomyService.openBettingRound(dao, 99, System.currentTimeMillis() + 60_000L, 500);
      check(((Number) dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST,
          new PacketWriter().u32(1).u32(2000).toByteArray()).get("Result")).intValue() == 0,
          "Alice places 2000 bet");
      check(((Number) dispatch(db, bob, P12EconomyService.OP_BETTING_REQUEST,
          new PacketWriter().u32(2).u32(2000).toByteArray()).get("Result")).intValue() == 0,
          "Bob places 2000 bet");
      P12EconomyService.closeBettingRound(dao, 99);
      P12EconomyService.settleBettingRound(dao, 99, 1, "AliceMain");
      check(Boolean.TRUE.equals(
          dispatch(db, alice, P12EconomyService.OP_BETTING_REWARD, new byte[0]).get("IsSucceeded")),
          "Alice claims settled betting payout");

      // Active cash exchange listing
      Map<String, Object> reg = dispatch(db, alice, P12EconomyService.OP_CASH_EXCHANGE_REGISTER,
          new PacketWriter().u32(500).u32(50).u32(24).toByteArray());
      long orderId = ((Number) reg.get("CashExchangeSerial")).longValue();
      check(orderId > 0L, "open cash exchange order created for patrol");

      P12MarketAudit.ConservationPatrolReport clean = P12EconomyService.runConservationPatrol(dao);
      check(clean.passed() && clean.cashOrdersChecked() == 1 && clean.bettingRoundsChecked() == 1
          && clean.violations() == 0,
          "conservation patrol passes on clean cash exchange and betting round");

      // Tamper escrow to simulate mismatch -> patrol detects violation
      exec(db, "UPDATE economy_cash_escrow SET gold = gold - 10 WHERE order_id = " + orderId);
      P12MarketAudit.ConservationPatrolReport tampered = P12EconomyService.runConservationPatrol(dao);
      check(!tampered.passed() && tampered.violations() >= 1,
          "conservation patrol detects tampered cash exchange escrow");

      P12WaveRouter.shutdownBatchEngine(db);
    }
  }

  private static Phase9Wire.Request onlineBuyRequest(long displayedOid, int qty) {
    Phase9Wire.Shape shape =
        Phase9Wire.shapes().stream()
            .filter(s -> s.opcode() == 0x3356)
            .findFirst()
            .orElseThrow();
    return new Phase9Wire.Request(shape, List.of(displayedOid, qty));
  }

  private static boolean isArbitrageCachePresent(Database db) throws Exception {
    Field cacheField = P12MarketAudit.class.getDeclaredField("ARBITRAGE_CACHE");
    cacheField.setAccessible(true);
    Map<?, ?> cache = (Map<?, ?>) cacheField.get(null);
    return cache.containsKey(db);
  }

  private static void testOnlineMarketBuyoutRollbackAuditAndCacheInvalidation(Path dir)
      throws Exception {
    Path dbPath = dir.resolve("online-market-rollback-audit.db");
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    long fixedEpoch = 5_000L;
    Clock clock = Clock.fixed(Instant.ofEpochSecond(fixedEpoch), ZoneOffset.UTC);
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(props))) {
      seedFullSchema(db);
      Phase9Endgame.install(db);
      exec(db, "UPDATE game_character SET gold=500000 WHERE id IN (101, 102, 201)");
      exec(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
          + "item_id,item_row_id,grade,durability,stack_count,equipped,tab) VALUES"
          + "(101,0,0,9101,0,'Equip_Blade_01',10,'RARE',100.0,1,0,0),"
          + "(101,1,1,9102,0,'Equip_Cold_01',11,'RARE',100.0,1,0,0),"
          + "(101,2,2,9103,0,'Equip_Cold_01',11,'RARE',100.0,1,0,0),"
          + "(101,0,0,9201,0,'Material_Ore_01',13,'LOW',100.0,20,0,3),"
          + "(101,1,1,9202,0,'Material_Ore_01',13,'LOW',100.0,10,0,3)");

      Phase9Endgame aliceAlt = new Phase9Endgame(db, 102L, dir.toString(), clock);
      Phase9Endgame bobMain = new Phase9Endgame(db, 201L, dir.toString(), clock);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      // 1. 装备拍卖在线 0x3356 同账号拦截：回滚且补写 blocked=1 审计
      var equipListing = Phase9Auction.listItem(db, 101L, 0, 0, 1, 5000L, 1000L, 1, fixedEpoch);
      long equipOid = -AuctionMarket.FULL_LISTING_OFFSET - equipListing.listingId();
      long aliceMainGold0 = wallet(db, 101L)[0];
      long aliceAltGold0 = wallet(db, 102L)[0];
      expectThrows(
          P12MarketAudit.SameAccountTradeException.class,
          () -> new Phase9Expansion(aliceAlt).execute(onlineBuyRequest(equipOid, 1), null, 102, 1L),
          "online 0x3356 same-account equipment buyout rejected");
      check(wallet(db, 101L)[0] == aliceMainGold0 && wallet(db, 102L)[0] == aliceAltGold0,
          "online same-account equipment buyout leaves gold unchanged");
      check("ACTIVE".equals(Phase9Auction.getListing(db, equipListing.listingId()).status()),
          "online same-account equipment listing remains ACTIVE");
      check(queryLong(db,
          "SELECT COUNT(*) FROM p12_market_audit_log WHERE event_type='SAME_ACCOUNT_BLOCK'"
              + " AND channel='AUCTION_BUYOUT' AND ref_id=? AND seller_id=101 AND buyer_id=102"
              + " AND blocked=1",
          equipListing.listingId()) == 1L,
          "online same-account equipment buyout persisted in audit log");

      // 2. 材料托管在线 0x3356 同账号拦截：回滚且补写 blocked=1 审计
      long matRow1 = queryLong(db, "SELECT id FROM character_inventory WHERE character_id=101 AND item_serial=9201");
      long escrowOrder1;
      try (Connection conn = db.open()) {
        AuctionEscrow.register(conn, 101L, matRow1, 5, 200L, fixedEpoch + 3600L);
        escrowOrder1 = queryLong(db, "SELECT oid FROM p9_trades WHERE owner=101 ORDER BY oid DESC LIMIT 1");
      }
      long aliceMainGold1 = wallet(db, 101L)[0];
      long aliceAltGold1 = wallet(db, 102L)[0];
      expectThrows(
          P12MarketAudit.SameAccountTradeException.class,
          () -> new Phase9Expansion(aliceAlt).execute(onlineBuyRequest(-escrowOrder1, 2), null, 102, 2L),
          "online 0x3356 same-account escrow buyout rejected");
      check(wallet(db, 101L)[0] == aliceMainGold1 && wallet(db, 102L)[0] == aliceAltGold1,
          "online same-account escrow buyout leaves gold unchanged");
      check(queryLong(db, "SELECT qty FROM economy_auction_escrow WHERE oid=?", escrowOrder1) == 5L,
          "online same-account escrow quantity unchanged");
      check(queryLong(db,
          "SELECT COUNT(*) FROM p12_market_audit_log WHERE event_type='SAME_ACCOUNT_BLOCK'"
              + " AND channel='AUCTION_ESCROW' AND ref_id=? AND seller_id=101 AND buyer_id=102"
              + " AND blocked=1",
          escrowOrder1) == 1L,
          "online same-account escrow buyout persisted in audit log");

      // 3. 装备拍卖在线买断成交后立即失效套利缓存，并建立 Equip_Cold_01 基准价 (1000)
      var baseEquip = Phase9Auction.listItem(db, 101L, 0, 1, 1, 1000L, 100L, 1, fixedEpoch);
      long baseEquipOid = -AuctionMarket.FULL_LISTING_OFFSET - baseEquip.listingId();
      P12MarketAudit.clearArbitrageCache(db);
      long t0 = 2_000_000L;
      check(P12MarketAudit.enforceRuntimeArbitrageGuard(dao, t0),
          "warm arbitrage cache before online equipment buyout");
      check(isArbitrageCachePresent(db), "arbitrage cache populated before online equipment buyout");
      exec(db, "UPDATE p12_content_shop_item SET price=100 WHERE shop_entry_id='shop_1'");
      exec(db, "UPDATE p12_content_item_price SET sell_price=500 WHERE item_id='Material_Ore_01'");
      int boughtEquip = new Phase9Expansion(bobMain)
          .execute(onlineBuyRequest(baseEquipOid, 1), null, 201, 3L);
      check(boughtEquip == 1, "online 0x3356 cross-account equipment buyout succeeds");
      check(!isArbitrageCachePresent(db),
          "online 0x3356 equipment buyout actively evicts arbitrage cache for game.db");
      check(!P12MarketAudit.enforceRuntimeArbitrageGuard(dao, t0 + 1_000L),
          "arbitrage guard recomputes and blocks immediately after online equipment buyout");

      // 4. 装备拍卖 100 倍异常高价硬拦截（在线 0x3356）：回滚且补写 blocked=1 审计
      var extremeEquip = Phase9Auction.listItem(db, 101L, 0, 2, 1, 100_000L, 100L, 1, fixedEpoch);
      long extremeEquipOid = -AuctionMarket.FULL_LISTING_OFFSET - extremeEquip.listingId();
      // 同步建立 Material_Ore_01 基准价 (200) 并准备 100 倍异常高价材料托管单 (20000)
      int boughtEscrowBase = new Phase9Expansion(bobMain)
          .execute(onlineBuyRequest(-escrowOrder1, 2), null, 201, 4L);
      check(boughtEscrowBase == 2, "online 0x3356 baseline escrow buyout succeeds");
      long matRow2 = queryLong(db, "SELECT id FROM character_inventory WHERE character_id=101 AND item_serial=9202");
      long extremeEscrowOrder;
      try (Connection conn = db.open()) {
        AuctionEscrow.register(conn, 101L, matRow2, 5, 20_000L, fixedEpoch + 3600L);
        extremeEscrowOrder = queryLong(db, "SELECT oid FROM p9_trades WHERE owner=101 ORDER BY oid DESC LIMIT 1");
      }

      long aliceGoldBeforeHard = wallet(db, 101L)[0];
      long bobGoldBeforeHard = wallet(db, 201L)[0];
      System.setProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP, "10.0");
      try {
        expectThrows(
            P12MarketAudit.AbnormalPriceBlockedException.class,
            () -> new Phase9Expansion(bobMain)
                .execute(onlineBuyRequest(extremeEquipOid, 1), null, 201, 5L),
            "online 0x3356 100x abnormal equipment price hard-blocked");
        check(wallet(db, 101L)[0] == aliceGoldBeforeHard && wallet(db, 201L)[0] == bobGoldBeforeHard,
            "online hard-blocked equipment buyout leaves gold unchanged");
        check("ACTIVE".equals(Phase9Auction.getListing(db, extremeEquip.listingId()).status()),
            "online hard-blocked equipment listing stays ACTIVE");
        check(queryLong(db,
            "SELECT COUNT(*) FROM p12_market_audit_log WHERE event_type='ABNORMAL_PRICE'"
                + " AND channel='AUCTION_BUYOUT' AND ref_id=? AND seller_id=101 AND buyer_id=201"
                + " AND item_id='Equip_Cold_01' AND unit_price=100000 AND reference_price=1000"
                + " AND deviation_ratio>=99.9 AND blocked=1",
            extremeEquip.listingId()) == 1L,
            "online hard-blocked equipment buyout persisted with full price details");

        // 5. 材料托管 100 倍异常高价硬拦截（在线 0x3356）：回滚且补写 blocked=1 审计
        expectThrows(
            P12MarketAudit.AbnormalPriceBlockedException.class,
            () -> new Phase9Expansion(bobMain)
                .execute(onlineBuyRequest(-extremeEscrowOrder, 2), null, 201, 6L),
            "online 0x3356 100x abnormal escrow price hard-blocked");
        check(wallet(db, 101L)[0] == aliceGoldBeforeHard && wallet(db, 201L)[0] == bobGoldBeforeHard,
            "online hard-blocked escrow buyout leaves gold unchanged");
        check(queryLong(db, "SELECT qty FROM economy_auction_escrow WHERE oid=?", extremeEscrowOrder) == 5L,
            "online hard-blocked escrow quantity unchanged");
        check(queryLong(db,
            "SELECT COUNT(*) FROM p12_market_audit_log WHERE event_type='ABNORMAL_PRICE'"
                + " AND channel='AUCTION_ESCROW' AND ref_id=? AND seller_id=101 AND buyer_id=201"
                + " AND item_id='Material_Ore_01' AND unit_price=20000 AND reference_price=200"
                + " AND deviation_ratio>=99.9 AND blocked=1",
            extremeEscrowOrder) == 1L,
            "online hard-blocked escrow buyout persisted with full price details");
      } finally {
        System.clearProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP);
      }

      check(queryLong(db, "SELECT COUNT(*) FROM p12_market_audit_log WHERE blocked=1") == 4L,
          "all 4 online 0x3356 market blocks persisted in p12_market_audit_log");
    }
  }

  private static void testOrphanLockedEscrowAndMissingJournalDetection(Path dir) throws Exception {
    // 1. Standard LedgerSchema economy_cash_escrow: CANCELLED/MATCHED/missing order orphan rows
    Path orphanDbPath = dir.resolve("orphan-escrow-patrol.db");
    try (Database db = new Database(orphanDbPath.toString(), SoloBalance.VANILLA)) {
      exec(db, "CREATE TABLE p12_cash_exchange_order("
          + "order_id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL,"
          + " gold_amount INTEGER NOT NULL, exchange_rate REAL NOT NULL,"
          + " status TEXT NOT NULL, updated_at INTEGER NOT NULL)");
      exec(db, "CREATE TABLE economy_cash_escrow("
          + "order_id INTEGER PRIMARY KEY, seller INTEGER NOT NULL,"
          + " gold INTEGER NOT NULL, dia INTEGER NOT NULL)");
      exec(db, "INSERT INTO p12_cash_exchange_order VALUES"
          + "(1001, 101, 500, 10.0, 'LISTED', 1000),"
          + "(1002, 101, 700, 10.0, 'CANCELLED', 1000),"
          + "(1003, 101, 800, 10.0, 'MATCHED', 1000)");
      exec(db, "INSERT INTO economy_cash_escrow VALUES"
          + "(1001, 101, 500, 50),"
          + "(1002, 101, 700, 70),"
          + "(1003, 101, 800, 80),"
          + "(1004, 101, 900, 90)");

      P12WaveStateDao dao = new P12WaveStateDao(db);
      P12MarketAudit.ConservationPatrolReport report = P12MarketAudit.runConservationPatrol(dao);
      check(!report.passed() && report.violations() == 3,
          "patrol detects CANCELLED, MATCHED, and missing-order orphan cash escrows");
      check(queryLong(db,
          "SELECT COUNT(*) FROM p12_market_audit_log WHERE event_type='CONSERVATION_VIOLATION'"
              + " AND channel='CASH_EXCHANGE_ORPHAN_ESCROW'") == 3L,
          "all 3 orphan cash escrows recorded as CONSERVATION_VIOLATION");

      // Periodic scheduling via Phase9Auction.settleExpiredListings: throttled to 10 minutes
      P12MarketAudit.resetConservationPatrolSchedule(db);
      long baseSec = 10_000L;
      Phase9Auction.settleExpiredListings(db, baseSec);
      check(queryLong(db,
          "SELECT COUNT(*) FROM p12_market_audit_log WHERE event_type='CONSERVATION_VIOLATION'"
              + " AND channel='CASH_EXCHANGE_ORPHAN_ESCROW'") == 6L,
          "first auction expiry tick triggers periodic conservation patrol");
      Phase9Auction.settleExpiredListings(db, baseSec + 60L);
      check(queryLong(db,
          "SELECT COUNT(*) FROM p12_market_audit_log WHERE event_type='CONSERVATION_VIOLATION'"
              + " AND channel='CASH_EXCHANGE_ORPHAN_ESCROW'") == 6L,
          "subsequent tick within 10-minute interval is throttled");
      Phase9Auction.settleExpiredListings(db, baseSec + 601L);
      check(queryLong(db,
          "SELECT COUNT(*) FROM p12_market_audit_log WHERE event_type='CONSERVATION_VIOLATION'"
              + " AND channel='CASH_EXCHANGE_ORPHAN_ESCROW'") == 9L,
          "tick after 10-minute interval triggers periodic conservation patrol again");
    }

    // 2. Explicit status='LOCKED' escrow schema: only LOCKED orphan rows flagged
    Path statusDbPath = dir.resolve("orphan-status-locked-patrol.db");
    try (Database db = new Database(statusDbPath.toString(), SoloBalance.VANILLA)) {
      exec(db, "CREATE TABLE p12_cash_exchange_order("
          + "order_id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL,"
          + " gold_amount INTEGER NOT NULL, exchange_rate REAL NOT NULL,"
          + " status TEXT NOT NULL, updated_at INTEGER NOT NULL)");
      exec(db, "CREATE TABLE economy_cash_escrow("
          + "order_id INTEGER PRIMARY KEY, seller INTEGER NOT NULL,"
          + " gold INTEGER NOT NULL, dia INTEGER NOT NULL, status TEXT NOT NULL)");
      exec(db, "INSERT INTO p12_cash_exchange_order VALUES"
          + "(2001, 101, 600, 10.0, 'CANCELLED', 1000),"
          + "(2002, 101, 400, 10.0, 'CANCELLED', 1000)");
      exec(db, "INSERT INTO economy_cash_escrow VALUES"
          + "(2001, 101, 600, 60, 'LOCKED'),"
          + "(2002, 101, 400, 40, 'RELEASED')");

      P12WaveStateDao dao = new P12WaveStateDao(db);
      P12MarketAudit.ConservationPatrolReport report = P12MarketAudit.runConservationPatrol(dao);
      check(!report.passed() && report.violations() == 1,
          "patrol flags LOCKED orphan escrow and ignores RELEASED row");
      check(queryLong(db,
          "SELECT COUNT(*) FROM p12_market_audit_log WHERE event_type='CONSERVATION_VIOLATION'"
              + " AND channel='CASH_EXCHANGE_ORPHAN_ESCROW' AND ref_id=2001") == 1L,
          "LOCKED orphan escrow persisted as CONSERVATION_VIOLATION");
    }

    // 3. Settled betting round with missing economy_double_entry_journal -> JOURNAL_MISSING violation
    Path journalMissingPath = dir.resolve("betting-journal-missing-patrol.db");
    try (Database db = new Database(journalMissingPath.toString(), SoloBalance.VANILLA)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      P12EconomyService.openBettingRound(dao, 77, System.currentTimeMillis() + 60_000L, 500);
      exec(db, "INSERT INTO p12_betting_ticket(character_id,round_id,option_id,stake,status,updated_at)"
          + " VALUES(101, 77, 1, 2000, 'CLAIMED', 1000),(201, 77, 2, 2000, 'LOST', 1000)");
      P12EconomyService.closeBettingRound(dao, 77);
      P12EconomyService.settleBettingRound(dao, 77, 1, "Alice");

      P12MarketAudit.ConservationPatrolReport report = P12MarketAudit.runConservationPatrol(dao);
      check(!report.passed() && report.bettingRoundsChecked() == 1 && report.violations() == 1,
          "patrol reports JOURNAL_MISSING violation when betting journal table is absent");
      check(queryLong(db,
          "SELECT COUNT(*) FROM p12_market_audit_log WHERE event_type='CONSERVATION_VIOLATION'"
              + " AND channel='BETTING_JOURNAL_MISSING' AND ref_id=77"
              + " AND detail LIKE '%JOURNAL_MISSING%'") == 1L,
          "JOURNAL_MISSING violation persisted in p12_market_audit_log");
    }
  }

  private static void testPhase9MarketSellPriceFloorClamp(Path dir) throws Exception {
    Path dbPath = dir.resolve("p9-market-sellprice-floor.db");
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    Clock clock = Clock.fixed(Instant.ofEpochSecond(36_000L), ZoneOffset.UTC);
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(props))) {
      seedFullSchema(db);
      exec(db, "ALTER TABLE ItemInfo ADD COLUMN SellPrice TEXT DEFAULT '0'");
      exec(db, "INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,ItemLevel,"
          + "Grade,MaxStackCount,SellPrice) VALUES"
          + "(201,'Avatar_HighSell_01','NONE','AVATAR_TAB','050101',60,'RARE',1,'2500'),"
          + "(202,'Material_HighSell_01','NONE','MATERIAL_TAB','040500',1,'LOW',99,'900'),"
          + "(203,'Material_LowSell_01','NONE','MATERIAL_TAB','040500',1,'LOW',99,'10'),"
          + "(204,'Event_Bind_EnhanceStone','NONE','CONSUME_TAB','040500',1,'LOW',99,'0')");
      Phase9Endgame.install(db);
      Phase9Endgame ctx = new Phase9Endgame(db, 101L, dir.toString(), clock);
      List<Phase9Endgame.Offer> offers = Phase9MarketActivities.market(ctx);
      check(offers.size() >= 4, "p9_market generated offers for seeded items");

      Map<String, Long> sellFloors = Map.of(
          "Avatar_HighSell_01", 2500L,
          "Material_HighSell_01", 900L,
          "Material_LowSell_01", 10L,
          "Event_Bind_EnhanceStone", 0L);
      int matched = 0;
      for (Phase9Endgame.Offer offer : offers) {
        Long floor = sellFloors.get(offer.item());
        if (floor != null) {
          matched++;
          check(offer.price() >= floor,
              "p9_market offer " + offer.item() + " price=" + offer.price() + " >= SellPrice=" + floor);
          if ("Avatar_HighSell_01".equals(offer.item())) {
            check(offer.price() == 2500L, "Avatar_HighSell_01 clamped to SellPrice 2500");
          } else if ("Material_HighSell_01".equals(offer.item())) {
            check(offer.price() == 900L, "Material_HighSell_01 clamped to SellPrice 900");
          } else if ("Material_LowSell_01".equals(offer.item())) {
            check(offer.price() >= 42L, "Material_LowSell_01 keeps generated price above low SellPrice");
          }
        }
      }
      check(matched == sellFloors.size(), "all seeded p9_market test items verified");
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("jfzr-p12-market-audit-");
    testFailClosedAndTtlCache(dir);
    testSameAccountAntiWashAllChannels(dir);
    testAbnormalDealPriceAudit(dir);
    testConservationPatrolDetectsViolations(dir);
    testOrphanLockedEscrowAndMissingJournalDetection(dir);
    testPhase9MarketSellPriceFloorClamp(dir);
    testOnlineMarketBuyoutRollbackAuditAndCacheInvalidation(dir);
    System.out.println("PASS P12MarketAuditAntiWashRegression assertions=" + assertions);
  }
}

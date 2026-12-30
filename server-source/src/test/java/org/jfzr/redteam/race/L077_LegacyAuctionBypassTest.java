// 【模块职责】复现 L077 Scenario 5 旧版拍卖降级路径同账号零税与过期漏扫漏洞，并验证 L077 防线胶囊全部不变量。
// 【上游入口与下游输出】在隔离临时 SQLite 上驱动 Phase9GameplayRouter、AuctionEscrow 与 L077_LegacyMarketSettlementGuard。
// 【线程模型与不变量】每次运行独占临时目录与临时库，finally 清理系统属性；并发抢拍/撤单互斥严格仅单方胜出。
// 【安全修改指南】以 javac --release 21 编译并以 java -ea org.jfzr.redteam.race.L077_LegacyAuctionBypassTest 运行。

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.AuctionEscrow;
import org.jfzr.feature.P12MarketAudit;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.feature.Phase9GameplayRouter;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;
import org.jfzr.redteam.guards.L077_LegacyMarketSettlementGuard;
import org.jfzr.util.SlotKey;

public final class L077_LegacyAuctionBypassTest {
  private static final long NOW = 1_800_000_000L;
  private static final String MATERIAL = "Material_Accessory_01";
  private static int assertions;

  private L077_LegacyAuctionBypassTest() {}

  public static void main(String[] args) throws Exception {
    String prevLegacy = System.getProperty("jfzr.ledger.legacyFallback");
    String prevHardBlock = System.getProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP);
    Path tempDir = Files.createTempDirectory("l077-legacy-auction-");
    try {
      System.setProperty("jfzr.ledger.legacyFallback", "true");
      System.clearProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP);
      testScenario5BaselineExploitReproduction(tempDir);
      testGuardBlocksSameAccountWashTrade(tempDir);
      testGuardEnforcesFivePercentTaxAndFullWalletFallback(tempDir);
      testGuardBlocksAbnormalPriceDeviation(tempDir);
      testGuardAtomicCancelAndBuyCancelRace(tempDir);
      testGuardSweepsExpiredLegacyListings(tempDir);
      System.out.printf("PASS L077_LegacyAuctionBypassTest assertions=%d%n", assertions);
    } finally {
      restoreProp("jfzr.ledger.legacyFallback", prevLegacy);
      restoreProp(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP, prevHardBlock);
      P12MarketAudit.clearAllArbitrageCache();
    }
  }

  private static void testScenario5BaselineExploitReproduction(Path dir) throws Exception {
    try (Database db = openSeededDb(dir.resolve("scenario5-baseline.db"))) {
      insertMaterial(db, 101L, 0, 91001L, 2);
      Clock clock = Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC);
      var aliceMain = new Phase9Endgame(db, 101L, dir.toString(), clock);
      var aliceAlt = new Phase9Endgame(db, 102L, dir.toString(), clock);

      // 降级模式下挂牌仅写 p9_trades，无 economy_auction_escrow 托管行
      check(dispatchP9(aliceMain, 0x7373, "mat", 3, 0, 50_000L, 0, 1) == 0, "旧版降级挂牌成功");
      long oid = queryLong(db, "SELECT oid FROM p9_trades WHERE owner=101");
      check(
          queryLong(db, "SELECT count(*) FROM economy_auction_escrow WHERE oid=?", oid) == 0L,
          "旧版降级挂单无托管行");

      // Scenario 5 复现：存量 settleLegacyBuy 放行同账号自买且 0% 扣税
      check(dispatchP9(aliceAlt, 0x3356, -oid, 1) == 0, "存量降级路径未拦截同账号小号购买");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=102") == 50_000L, "小号扣款 50000");
      check(
          queryLong(db, "SELECT gold FROM game_character WHERE id=101") == 150_000L,
          "存量降级路径零税结算：大号实收全额 50000");

      // Scenario 5 复现：存量 AuctionEscrow.expireListings 漏扫无托管行的到期 p9_trades
      exec(
          db,
          "INSERT INTO p9_trades(owner,item,qty,price,expires) VALUES(101,?,1,50000,?)",
          MATERIAL,
          NOW - 60L);
      int swept = AuctionEscrow.expireListings(db, NOW, 100);
      check(swept == 0, "存量 expireListings 漏扫旧版无托管过期挂单");
      check(
          queryLong(db, "SELECT count(*) FROM p9_trades WHERE owner=101 AND qty>0 AND expires<=?", NOW)
              == 1L,
          "过期旧版挂单滞留 p9_trades");
    }
  }

  private static void testGuardBlocksSameAccountWashTrade(Path dir) throws Exception {
    try (Database db = openSeededDb(dir.resolve("guard-same-account.db"))) {
      long oid = insertLegacyListing(db, 101L, MATERIAL, 1, 50_000L, NOW + 86_400L);
      expectThrows(
          P12MarketAudit.SameAccountTradeException.class,
          () -> L077_LegacyMarketSettlementGuard.settleLegacyBuyWithAudit(db, 102L, oid, 1, NOW),
          "同账号小号购买大号旧版挂单必须 100% 拦截");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=101") == 100_000L, "大号金币不变");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=102") == 100_000L, "小号金币不变");
      check(queryLong(db, "SELECT qty FROM p9_trades WHERE oid=?", oid) == 1L, "挂单数量保持不变");
      check(
          queryLong(
                  db,
                  "SELECT count(*) FROM p12_market_audit_log "
                      + "WHERE event_type='SAME_ACCOUNT_BLOCK' AND channel=? AND ref_id=? AND blocked=1",
                  L077_LegacyMarketSettlementGuard.AUDIT_CHANNEL,
                  oid)
              == 1L,
          "同账号拦截事件必须落库审计日志");

      // 直接通过 Request 入口（次日 1 行接线签名）同样 100% 拦截
      var buyReq = buildP9Request(0x3356, -oid, 1);
      expectThrows(
          P12MarketAudit.SameAccountTradeException.class,
          () ->
              TradeModels.runImmediate(
                  db, conn -> L077_LegacyMarketSettlementGuard.settleLegacyTrade(conn, 102L, NOW, buyReq)),
          "settleLegacyTrade 接线入口拦截同账号");
    }
  }

  private static void testGuardEnforcesFivePercentTaxAndFullWalletFallback(Path dir) throws Exception {
    // 核对原版 5% 税率公式与取整边界
    var tax50k = L077_LegacyMarketSettlementGuard.calculateSettlementTax(50_000L);
    check(tax50k.feeBps() == 500 && tax50k.fee() == 2_500L && tax50k.netProceeds() == 47_500L,
        "50000 金币 5% 税应为 2500，卖家实收 47500");
    var tax19 = L077_LegacyMarketSettlementGuard.calculateSettlementTax(19L);
    check(tax19.fee() == 0L && tax19.netProceeds() == 19L, "19 金币 floor 取整税费为 0");
    var tax39 = L077_LegacyMarketSettlementGuard.calculateSettlementTax(39L);
    check(tax39.fee() == 1L && tax39.netProceeds() == 38L, "39 金币 floor 取整税费为 1");

    try (Database db = openSeededDb(dir.resolve("guard-tax-and-wallet.db"))) {
      long oid = insertLegacyListing(db, 101L, MATERIAL, 1, 50_000L, NOW + 86_400L);
      int bought = L077_LegacyMarketSettlementGuard.settleLegacyBuyWithAudit(db, 201L, oid, 1, NOW);
      check(bought == 1, "跨账号合法购买成功");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=201") == 50_000L, "买家扣除 50000");
      check(
          queryLong(db, "SELECT gold FROM game_character WHERE id=101") == 147_500L,
          "卖家实收 47500，精准扣除 2500 拍卖税");
      check(queryLong(db, "SELECT count(*) FROM p9_trades WHERE oid=?", oid) == 0L, "售罄挂单已清理");
      check(
          queryLong(db, "SELECT coalesce(sum(stack_count),0) FROM character_inventory WHERE character_id=201 AND item_id=?", MATERIAL)
              == 1L,
          "买家背包收到物品");
      check(
          queryLong(db, "SELECT count(*) FROM p12_market_deal_history WHERE channel=? AND ref_id=?",
              L077_LegacyMarketSettlementGuard.AUDIT_CHANNEL, oid) == 1L,
          "跨账号成交已写入历史价格表");

      // 卖家满钱包时收益退回货币邮件（原版邮件结构）
      exec(db, "UPDATE game_character SET gold=? WHERE id=101", (long) Integer.MAX_VALUE - 100L);
      long oidFull = insertLegacyListing(db, 101L, MATERIAL, 1, 50_000L, NOW + 86_400L);
      int boughtFull = L077_LegacyMarketSettlementGuard.settleLegacyBuyWithAudit(db, 201L, oidFull, 1, NOW);
      check(boughtFull == 1, "满钱包卖家挂单仍可正常成交");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=201") == 0L, "买家再扣 50000");
      check(
          queryLong(db, "SELECT gold FROM game_character WHERE id=101") == (long) Integer.MAX_VALUE - 100L,
          "满钱包卖家现金余额不溢出");
      check(
          queryLong(
                  db,
                  "SELECT count(*) FROM track2_mail m JOIN mail_currency_meta c ON c.mail_id=m.id "
                      + "WHERE m.owner=101 AND m.gold=47500 AND m.title=? AND c.sender_name=? AND c.mail_kind='AUCTION'",
                  L077_LegacyMarketSettlementGuard.PROCEEDS_MAIL_TITLE,
                  L077_LegacyMarketSettlementGuard.AUCTION_MAIL_SENDER)
              == 1L,
          "满钱包收益已通过原版 AUCTION 邮件寄出 47500");
    }
  }

  private static void testGuardBlocksAbnormalPriceDeviation(Path dir) throws Exception {
    try (Database db = openSeededDb(dir.resolve("guard-abnormal-price.db"))) {
      // 写入 3 笔正常参考价 1000 的成交记录
      for (int i = 0; i < 3; i++) {
        long oid = insertLegacyListing(db, 101L, MATERIAL, 1, 1_000L, NOW + 86_400L);
        check(
            L077_LegacyMarketSettlementGuard.settleLegacyBuyWithAudit(db, 201L, oid, 1, NOW) == 1,
            "参考价成交成功");
      }
      System.setProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP, "5.0");
      long abnormalOid = insertLegacyListing(db, 101L, MATERIAL, 1, 50_000L, NOW + 86_400L);
      expectThrows(
          P12MarketAudit.AbnormalPriceBlockedException.class,
          () -> L077_LegacyMarketSettlementGuard.settleLegacyBuyWithAudit(db, 201L, abnormalOid, 1, NOW),
          "50 倍异常高价倒金必须被硬拦截");
      check(queryLong(db, "SELECT qty FROM p9_trades WHERE oid=?", abnormalOid) == 1L, "异常价挂单未被扣减");
      check(
          queryLong(
                  db,
                  "SELECT count(*) FROM p12_market_audit_log "
                      + "WHERE event_type='ABNORMAL_PRICE' AND channel=? AND ref_id=? AND blocked=1",
                  L077_LegacyMarketSettlementGuard.AUDIT_CHANNEL,
                  abnormalOid)
              == 1L,
          "异常价硬拦截审计事件已落库");
    } finally {
      System.clearProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP);
    }
  }

  private static void testGuardAtomicCancelAndBuyCancelRace(Path dir) throws Exception {
    try (Database db = openSeededDb(dir.resolve("guard-cancel-race.db"))) {
      long oid = insertLegacyListing(db, 101L, MATERIAL, 5, 1_000L, NOW + 86_400L);
      // 1) 过期 qty 撤单必须失败
      expectThrows(
          IllegalArgumentException.class,
          () ->
              TradeModels.runImmediate(
                  db,
                  conn -> {
                    L077_LegacyMarketSettlementGuard.deleteLegacyListingAtomically(conn, oid, 101L, 4);
                    return null;
                  }),
          "qty 不匹配时 WHERE oid=? AND owner=? AND qty=? 必须拒绝删除");
      // 2) 部分购买 2 个后，按正确余量 3 撤单成功
      check(
          L077_LegacyMarketSettlementGuard.settleLegacyBuyWithAudit(db, 201L, oid, 2, NOW) == 2,
          "部分购买 2 个成功");
      int canceled =
          TradeModels.runImmediate(
              db, conn -> L077_LegacyMarketSettlementGuard.settleLegacyCancel(conn, 101L, oid));
      check(canceled == 3, "原子撤单精准退回剩余 3 个");
      check(queryLong(db, "SELECT count(*) FROM p9_trades WHERE oid=?", oid) == 0L, "撤单后无残留");

      // 3) 多轮并发抢拍 vs 撤单互斥
      for (int round = 0; round < 8; round++) {
        long raceOid = insertLegacyListing(db, 101L, MATERIAL, 1, 1_000L, NOW + 86_400L);
        long sellerGoldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=101");
        long buyerGoldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=201");
        boolean[] outcome = runConcurrentBuyVsCancel(db, raceOid);
        check(outcome[0] ^ outcome[1], "并发抢拍与撤单必须严格互斥，仅一方胜出");
        if (outcome[0]) {
          check(queryLong(db, "SELECT gold FROM game_character WHERE id=101") == sellerGoldBefore + 950L,
              "并发抢拍胜出扣 5% 税");
          check(queryLong(db, "SELECT gold FROM game_character WHERE id=201") == buyerGoldBefore - 1_000L,
              "并发抢拍买家扣 1000");
        } else {
          check(queryLong(db, "SELECT gold FROM game_character WHERE id=101") == sellerGoldBefore,
              "并发撤单胜出卖家金币不变");
          check(queryLong(db, "SELECT gold FROM game_character WHERE id=201") == buyerGoldBefore,
              "并发撤单胜出买家金币不变");
        }
        check(queryLong(db, "SELECT count(*) FROM p9_trades WHERE oid=?", raceOid) == 0L, "每轮结束后无残留");
      }
    }
  }

  private static void testGuardSweepsExpiredLegacyListings(Path dir) throws Exception {
    try (Database db = openSeededDb(dir.resolve("guard-expire-sweep.db"))) {
      // 3 条已过期无托管旧单
      long exp1 = insertLegacyListing(db, 101L, MATERIAL, 2, 10_000L, NOW - 120L);
      long exp2 = insertLegacyListing(db, 101L, MATERIAL, 3, 20_000L, NOW - 10L);
      long exp3 = insertLegacyListing(db, 201L, MATERIAL, 1, 30_000L, NOW);
      // 1 条未过期无托管旧单
      long activeOid = insertLegacyListing(db, 101L, MATERIAL, 4, 15_000L, NOW + 3_600L);
      // 1 条已过期但存在 economy_auction_escrow 的托管单（应交由主路径处理，不被旧版清扫误删）
      long escrowedOid = insertLegacyListing(db, 101L, MATERIAL, 1, 12_000L, NOW - 50L);
      exec(
          db,
          "INSERT INTO economy_auction_escrow(oid,seller,item_uid,item_id,qty,price,expires,"
              + "item_row_id,grade,durability,origin_uid,tab,origin_slot) "
              + "VALUES(?,101,88001,?,1,12000,?,1,'MIDDLE',80.25,88001,3,0)",
          escrowedOid,
          MATERIAL,
          NOW - 50L);

      int swept = L077_LegacyMarketSettlementGuard.expireLegacyListings(db, NOW, 100);
      check(swept == 3, "3 条已过期无托管旧单应 100% 清扫退回");
      check(
          queryLong(
                  db,
                  "SELECT count(*) FROM p9_trades t WHERE t.qty>0 AND t.expires<=? "
                      + "AND NOT EXISTS (SELECT 1 FROM economy_auction_escrow e WHERE e.oid=t.oid)",
                  NOW)
              == 0L,
          "旧版过期挂单清扫残留必须为 0");
      check(queryLong(db, "SELECT qty FROM p9_trades WHERE oid=?", activeOid) == 4L, "未过期挂单保持不变");
      check(queryLong(db, "SELECT qty FROM p9_trades WHERE oid=?", escrowedOid) == 1L, "托管挂单不被误清");
      check(
          queryLong(
                  db,
                  "SELECT count(*) FROM track2_mail m JOIN mail_currency_meta c ON c.mail_id=m.id "
                      + "WHERE m.title=? AND c.sender_name=? AND c.mail_kind='AUCTION'",
                  L077_LegacyMarketSettlementGuard.EXPIRE_MAIL_TITLE,
                  L077_LegacyMarketSettlementGuard.AUCTION_MAIL_SENDER)
              == 3L,
          "3 封原版结构拍卖到期退回邮件已寄出");

      // 卖家可正常领取到期退回邮件并恢复全部物品（2 + 3 = 5）
      var mailService = new MailService(db);
      for (long oid : new long[] {exp1, exp2}) {
        long mailId =
            queryLong(
                db,
                "SELECT mail_id FROM p4_mail_delivery WHERE owner=101 AND source_key=?",
                "auction:material-expire:" + oid);
        mailService.claim(101L, mailId);
      }
      long mail3 =
          queryLong(
              db,
              "SELECT mail_id FROM p4_mail_delivery WHERE owner=201 AND source_key=?",
              "auction:material-expire:" + exp3);
      mailService.claim(201L, mail3);
      check(
          queryLong(db, "SELECT coalesce(sum(stack_count),0) FROM character_inventory WHERE character_id=101 AND item_id=?", MATERIAL)
              == 5L,
          "卖家 101 领取到期退回邮件后恢复 5 个材料");
      check(
          queryLong(db, "SELECT coalesce(sum(stack_count),0) FROM character_inventory WHERE character_id=201 AND item_id=?", MATERIAL)
              == 1L,
          "卖家 201 领取到期退回邮件后恢复 1 个材料");
    }
  }

  private static boolean[] runConcurrentBuyVsCancel(Database db, long oid) throws Exception {
    var ready = new CountDownLatch(2);
    var start = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(2)) {
      Future<Boolean> buyTask =
          pool.submit(
              () -> {
                ready.countDown();
                start.await();
                try {
                  return L077_LegacyMarketSettlementGuard.settleLegacyBuyWithAudit(db, 201L, oid, 1, NOW)
                      == 1;
                } catch (IllegalArgumentException ignored) {
                  return false;
                }
              });
      Future<Boolean> cancelTask =
          pool.submit(
              () -> {
                ready.countDown();
                start.await();
                try {
                  return TradeModels.runImmediate(
                          db, conn -> L077_LegacyMarketSettlementGuard.settleLegacyCancel(conn, 101L, oid))
                      == 1;
                } catch (IllegalArgumentException ignored) {
                  return false;
                }
              });
      ready.await();
      start.countDown();
      return new boolean[] {buyTask.get(), cancelTask.get()};
    }
  }

  private static Database openSeededDb(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()));
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character(id INTEGER PRIMARY KEY, name TEXT, account_id INTEGER NOT NULL,"
              + " gold INTEGER NOT NULL, dia INTEGER NOT NULL, updated_at TEXT)");
      st.execute(
          "INSERT INTO game_character(id,name,account_id,gold,dia) VALUES"
              + " (101,'AliceMain',1,100000,1000),"
              + " (102,'AliceAlt',1,100000,1000),"
              + " (201,'BobMain',2,100000,1000)");
      st.execute(
          "CREATE TABLE inventory_tab_map(tab_value INTEGER PRIMARY KEY, code TEXT,"
              + " scope TEXT NOT NULL DEFAULT 'ACCOUNT')");
      st.execute(
          "INSERT INTO inventory_tab_map(tab_value, code) VALUES"
              + " (0,'EQUIPMENT_TAB'),(1,'CONSUME_TAB'),(2,'QUEST_TAB'),(3,'MATERIAL_TAB'),(4,'AVATAR_TAB')");
      st.execute(
          "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + " character_id INTEGER REFERENCES game_character(id),"
              + " slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL,"
              + " item_serial INTEGER NOT NULL, item_serial_hi INTEGER NOT NULL DEFAULT 0,"
              + " item_id TEXT NOT NULL, item_row_id INTEGER,"
              + " grade TEXT NOT NULL DEFAULT 'MIDDLE', durability REAL NOT NULL DEFAULT 80.25,"
              + " stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL DEFAULT 0,"
              + " tab INTEGER NOT NULL, enhance_level INTEGER NOT NULL DEFAULT 0,"
              + " expire_time TEXT, option_choice TEXT)");
      st.execute(
          "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, InventoryTab TEXT,"
              + " BindType TEXT DEFAULT 'NONE', MarketCategory TEXT DEFAULT '050200',"
              + " ItemLevel INTEGER DEFAULT 30, Grade TEXT DEFAULT 'MIDDLE',"
              + " MaxStackCount INTEGER DEFAULT 9999, MaxPossessionLimit INTEGER DEFAULT 29997,"
              + " EquipInfo_MaxDurability REAL DEFAULT 80.25)");
      st.execute(
          "INSERT INTO ItemInfo(row_id,Id,InventoryTab) VALUES (1,'Material_Accessory_01','MATERIAL_TAB')");
      st.execute(
          "CREATE TABLE track2_mail(id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + " owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,"
              + " milestone INTEGER NOT NULL, title TEXT NOT NULL, message TEXT NOT NULL,"
              + " sent_at INTEGER NOT NULL, gold INTEGER NOT NULL CHECK(gold>=0),"
              + " item TEXT NOT NULL, quantity INTEGER NOT NULL CHECK(quantity>=0),"
              + " is_read INTEGER NOT NULL DEFAULT 0, claimed INTEGER NOT NULL DEFAULT 0,"
              + " deleted INTEGER NOT NULL DEFAULT 0, UNIQUE(owner,milestone))");
      st.execute(
          "CREATE TABLE p4_mail_delivery("
              + " owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,"
              + " source_key TEXT NOT NULL,"
              + " mail_id INTEGER NOT NULL UNIQUE REFERENCES track2_mail(id) ON DELETE CASCADE,"
              + " PRIMARY KEY(owner,source_key))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS economy_auction_escrow("
              + " oid INTEGER PRIMARY KEY, seller INTEGER NOT NULL, item_uid INTEGER NOT NULL,"
              + " item_id TEXT NOT NULL, qty INTEGER NOT NULL, price INTEGER NOT NULL,"
              + " expires INTEGER NOT NULL, item_row_id INTEGER NOT NULL, grade TEXT NOT NULL,"
              + " durability REAL NOT NULL, origin_uid INTEGER NOT NULL,"
              + " tab INTEGER NOT NULL, origin_slot INTEGER NOT NULL)");
      MailService.ensureSchema(conn);
      P12MarketAudit.ensureAuditSchema(conn);
    }
    Phase9Endgame.install(db);
    return db;
  }

  private static void insertMaterial(Database db, long owner, int slot, long uid, int qty)
      throws SQLException {
    exec(
        db,
        "INSERT INTO character_inventory(character_id,tab,slot_index,slot_key,item_serial,item_serial_hi,"
            + "item_id,item_row_id,stack_count) VALUES(?,3,?,?,?,?,?,1,?)",
        owner,
        slot,
        SlotKey.of(slot),
        uid & 0xFFFFFFFFL,
        uid >>> 32,
        MATERIAL,
        qty);
  }

  private static long insertLegacyListing(
      Database db, long owner, String item, int qty, long price, long expires) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO p9_trades(owner,item,qty,price,expires) VALUES(?,?,?,?,?) RETURNING oid")) {
      ps.setLong(1, owner);
      ps.setString(2, item);
      ps.setInt(3, qty);
      ps.setLong(4, price);
      ps.setLong(5, expires);
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  private static Phase9Wire.Request buildP9Request(int opcode, Object... args) {
    var shape =
        Phase9Wire.shapes().stream()
            .filter(entry -> entry.opcode() == opcode)
            .findFirst()
            .orElseThrow();
    return new Phase9Wire.Request(shape, List.of(args));
  }

  private static int dispatchP9(Phase9Endgame actor, int opcode, Object... args) throws Exception {
    var req = buildP9Request(opcode, args);
    byte[] payload = Phase9Wire.encode(req);
    Packet reply =
        Phase9GameplayRouter.dispatch(actor, signedPacket(opcode, payload), null, 1, System.nanoTime());
    if (reply == null || reply.opcode() != req.shape().response()) {
      throw new AssertionError("P9 response mismatch for opcode " + Integer.toHexString(opcode));
    }
    return reply.body()[0];
  }

  private static Packet signedPacket(int opcode, byte[] body) {
    byte[] wire = Arrays.copyOf(body, body.length + 3);
    byte[] frame =
        new PacketWriter()
            .u16(FrameCodec.HEADER_LEN + wire.length)
            .u16(FrameCodec.HASH_NETSTREAM)
            .u16(opcode)
            .bytes(body)
            .u8(0)
            .toByteArray();
    int crc = 0;
    for (byte part : frame) {
      crc ^= (part & 255) << 8;
      for (int i = 0; i < 8; i++) {
        crc = (crc << 1 ^ ((crc & 32768) == 0 ? 0 : 0x8005)) & 65535;
      }
    }
    wire[wire.length - 2] = (byte) (crc >>> 8);
    wire[wire.length - 1] = (byte) crc;
    return new Packet(opcode, wire);
  }

  private static void exec(Database db, String sql, Object... args) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      ps.executeUpdate();
    }
  }

  private static long queryLong(Database db, String sql, Object... args) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void check(boolean condition, String detail) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L077_LegacyAuctionBypassTest failed: " + detail);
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

  private static void restoreProp(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }
}

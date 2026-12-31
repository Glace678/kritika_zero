// 【职责】验证拍卖竞价入口异常高价硬拦截、只读均价预检、到期复检流拍退款与 32 线程并发不变量。
// 【输入输出】在隔离临时 SQLite 上调用 Phase9Auction 与 MailService，核对资产守恒与 p12_market_audit_log 落盘。
// 【线程模型与不变量】每组用例独占临时库并在 finally 清理系统属性；32 线程并发竞态下金币与物品严格守恒。
// 【验证入口】编译后运行 java -ea org.jfzr.hardening.L145AuctionBidAuditTest。

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.MailService;
import org.jfzr.feature.P12MarketAudit;
import org.jfzr.feature.Phase9Auction;

public final class L145AuctionBidAuditTest {
  private static int assertions;

  private L145AuctionBidAuditTest() {}

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("L145AuctionBidAuditTest failed: " + label);
    }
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

  private static long goldOf(Database db, long charId) throws Exception {
    return queryLong(db, "SELECT gold FROM game_character WHERE id=?", charId);
  }

  private static void claimAllMail(Database db, long charId) throws Exception {
    MailService mail = new MailService(db);
    for (var entry : mail.listDetailed(charId)) {
      if (!entry.message().claimed()) {
        mail.claim(charId, entry.message().id());
      }
    }
  }

  private static void seedBaseSchema(Database db) throws Exception {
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
    exec(db, "INSERT INTO account VALUES(1,'SellerAcc',0,0),(2,'BuyerAAcc',0,0),(3,'BuyerBAcc',0,0)");
    exec(db, "INSERT INTO game_character VALUES"
        + "(101,1,'Seller',100000,0,60,NULL,'now'),"
        + "(201,2,'BuyerA',500000,0,60,NULL,'now'),"
        + "(301,3,'BuyerB',500000,0,60,NULL,'now')");
    exec(db, "INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,ItemLevel,Grade,MaxStackCount) VALUES"
        + "(10,'Equip_Blade_01','NONE','EQUIPMENT_TAB','010101',60,'RARE',1),"
        + "(11,'Equip_Cold_01','NONE','EQUIPMENT_TAB','010101',60,'RARE',1)");
    Phase9Auction.installSchema(db);
  }

  private static void insertItem(Database db, long charId, int slot, long serial, String itemId, long rowId)
      throws Exception {
    exec(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
        + "item_id,item_row_id,grade,durability,stack_count,equipped,tab) VALUES("
        + charId + "," + slot + "," + slot + "," + serial + ",0,'" + itemId + "'," + rowId
        + ",'RARE',100.0,1,0,0)");
  }

  private static void testColdStartAndBidHardBlock(Path dir) throws Exception {
    Path dbPath = dir.resolve("bid-hard-block.db");
    System.setProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP, "10.0");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedBaseSchema(db);
      insertItem(db, 101L, 0, 9001L, "Equip_Cold_01", 11L);
      insertItem(db, 101L, 1, 9002L, "Equip_Blade_01", 10L);
      insertItem(db, 101L, 2, 9003L, "Equip_Blade_01", 10L);

      // 1. 冷启动无历史成交均价样本：允许正常竞价且不得写入历史成交表
      var cold = Phase9Auction.listItem(db, 101L, 0, 0, 1, 0L, 100L, 1, 1000L);
      var coldBid = Phase9Auction.placeBid(db, 201L, cold.listingId(), 50_000L, 1010L);
      check(coldBid.currentBid() == 50_000L && coldBid.currentBidderId() == 201L,
          "无参考价冷启动道具应放行竞价");
      long historyTables = queryLong(db,
          "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='p12_market_deal_history'");
      check(historyTables == 0L, "冷启动竞价不得创建或污染历史成交均价表");

      // 2. 通过一次正常一口价建立 1000 金币参考价样本
      var refListing = Phase9Auction.listItem(db, 101L, 0, 1, 1, 1000L, 100L, 1, 1020L);
      Phase9Auction.buyout(db, 201L, refListing.listingId(), 1030L);
      check(queryLong(db, "SELECT count(*) FROM p12_market_deal_history WHERE item_id='Equip_Blade_01'") == 1L,
          "参考价样本应恰好为 1 条");

      // 3. 合法区间内竞价放行且不写入 p12_market_deal_history
      var target = Phase9Auction.listItem(db, 101L, 0, 2, 1, 0L, 100L, 1, 1040L);
      var normalBid = Phase9Auction.placeBid(db, 201L, target.listingId(), 2000L, 1050L);
      check(normalBid.currentBid() == 2000L && normalBid.currentBidderId() == 201L,
          "正常价格区间竞价应成功");
      check(queryLong(db, "SELECT count(*) FROM p12_market_deal_history WHERE item_id='Equip_Blade_01'") == 1L,
          "未最终成交的竞价不得写入历史成交价均价表");

      // 4. 超过硬拦截阈值（20000 vs 1000 => 20x >= 10x）必须拦截、回滚并持久化 blocked=1 审计记录
      long buyerAGoldBefore = goldOf(db, 201L);
      long buyerBGoldBefore = goldOf(db, 301L);
      boolean blockedThrown = false;
      try {
        Phase9Auction.placeBid(db, 301L, target.listingId(), 20_000L, 1060L);
      } catch (P12MarketAudit.AbnormalPriceBlockedException expected) {
        blockedThrown = true;
        check("AUCTION_BID".equals(expected.channel()), "拦截通道应为 AUCTION_BID");
        check(expected.referencePrice() == 1000L && expected.unitPrice() == 20_000L,
            "拦截异常应携带正确单价与参考价");
      }
      check(blockedThrown, "超过硬拦截阈值的异常竞价必须抛出 AbnormalPriceBlockedException");
      check(goldOf(db, 301L) == buyerBGoldBefore, "被拦截买家金币余额必须保持不变");
      check(goldOf(db, 201L) == buyerAGoldBefore, "原最高出价者金币余额不得被错误退回");
      var afterBlock = Phase9Auction.getListing(db, target.listingId());
      check(afterBlock.currentBid() == 2000L && afterBlock.currentBidderId() == 201L,
          "被拦截后挂单当前出价与出价者必须保持不变");
      check(queryLong(db, "SELECT count(*) FROM auction_bids WHERE listing_id=? AND bidder_id=301",
          target.listingId()) == 0L, "被拦截竞价不得残留 auction_bids 记录");
      check(queryLong(db, "SELECT count(*) FROM p12_market_deal_history WHERE item_id='Equip_Blade_01'") == 1L,
          "被拦截竞价不得污染历史成交表");
      check(queryLong(db, "SELECT count(*) FROM p12_market_audit_log WHERE event_type='ABNORMAL_PRICE'"
          + " AND channel='AUCTION_BID' AND ref_id=? AND seller_id=101 AND buyer_id=301"
          + " AND item_id='Equip_Blade_01' AND blocked=1", target.listingId()) == 1L,
          "事务回滚后 p12_market_audit_log 必须持久化 blocked=1 审计记录");
    } finally {
      System.clearProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP);
    }
  }

  private static void testExpiredSettlementReCheckAndIsolation(Path dir) throws Exception {
    Path dbPath = dir.resolve("expiry-recheck.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedBaseSchema(db);
      insertItem(db, 101L, 0, 9101L, "Equip_Blade_01", 10L);
      insertItem(db, 101L, 1, 9102L, "Equip_Blade_01", 10L);
      insertItem(db, 101L, 2, 9103L, "Equip_Blade_01", 10L);
      insertItem(db, 101L, 3, 9104L, "Equip_Blade_01", 10L);

      // 建立参考均价 1000
      var ref = Phase9Auction.listItem(db, 101L, 0, 0, 1, 1000L, 100L, 1, 1000L);
      Phase9Auction.buyout(db, 201L, ref.listingId(), 1010L);

      long sellerGold0 = goldOf(db, 101L);
      long buyerAGold0 = goldOf(db, 201L);
      long buyerBGold0 = goldOf(db, 301L);

      // 预置 1 条异常高价活跃竞价（模拟规则开启前的存量竞价）+ 2 条正常到期挂单（1 条中标、1 条流拍）
      var abnormal = Phase9Auction.listItem(db, 101L, 0, 1, 1, 0L, 100L, 1, 2000L);
      Phase9Auction.placeBid(db, 301L, abnormal.listingId(), 25_000L, 2010L);
      var normalWon = Phase9Auction.listItem(db, 101L, 0, 2, 1, 0L, 100L, 1, 2000L);
      Phase9Auction.placeBid(db, 201L, normalWon.listingId(), 1200L, 2020L);
      var normalUnbid = Phase9Auction.listItem(db, 101L, 0, 3, 1, 0L, 100L, 1, 2000L);

      // 开启硬拦截并触发到期批量结算
      System.setProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP, "10.0");
      Phase9Auction.ExpiryReport report;
      Phase9Auction.ExpiryReport replay;
      try {
        report = Phase9Auction.settleExpiredListings(db, 90_000L);
        replay = Phase9Auction.settleExpiredListings(db, 90_000L);
      } finally {
        System.clearProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP);
      }

      check(report.wonSettled() == 1 && report.expiredReturned() == 2 && report.totalFees() == 60L,
          "同批次异常挂单流拍退回，正常中标与未出价挂单均应正常结算: " + report);
      check(replay.equals(new Phase9Auction.ExpiryReport(0, 0, 0L)), "重复到期扫描必须幂等");
      check("EXPIRED".equals(Phase9Auction.getListing(db, abnormal.listingId()).status()),
          "异常高价挂单必须转为 EXPIRED");
      check(queryLong(db, "SELECT count(*) FROM auction_bids WHERE listing_id=? AND status='EXPIRED'",
          abnormal.listingId()) == 1L, "异常高价竞价记录必须转为 EXPIRED");
      check(queryLong(db, "SELECT count(*) FROM auction_fee_ledger WHERE listing_id=?",
          abnormal.listingId()) == 0L, "流拍拦截挂单不得产生手续费台账");
      check("SOLD".equals(Phase9Auction.getListing(db, normalWon.listingId()).status()),
          "同批次正常中标挂单必须正常成交 SOLD");
      check("EXPIRED".equals(Phase9Auction.getListing(db, normalUnbid.listingId()).status()),
          "同批次正常未出价挂单必须正常流拍 EXPIRED");
      check(queryLong(db, "SELECT count(*) FROM p12_market_audit_log WHERE event_type='ABNORMAL_PRICE'"
          + " AND channel='AUCTION_BID_WIN' AND ref_id=? AND seller_id=101 AND buyer_id=301"
          + " AND item_id='Equip_Blade_01' AND blocked=1", abnormal.listingId()) == 1L,
          "到期拦截必须通过独立连接写入 blocked=1 审计日志");
      check(queryLong(db, "SELECT count(*) FROM p12_market_deal_history WHERE ref_id=?",
          abnormal.listingId()) == 0L, "被拦截流拍挂单不得写入历史成交均价表");

      claimAllMail(db, 101L);
      claimAllMail(db, 201L);
      claimAllMail(db, 301L);
      check(goldOf(db, 301L) == buyerBGold0, "被拦截竞拍买家 25000 预扣金币必须全额退回");
      check(goldOf(db, 201L) == buyerAGold0 - 1200L, "正常中标买家仅扣除 1200 金币");
      check(goldOf(db, 101L) == sellerGold0 + 1140L, "卖家仅获得正常中标净收益 1140 金币");
      check(queryLong(db, "SELECT count(*) FROM character_inventory WHERE character_id=101 AND item_serial=9102") == 1L,
          "异常高价挂单物品 9102 必须原路退回卖家");
      check(queryLong(db, "SELECT count(*) FROM character_inventory WHERE character_id=201 AND item_serial=9103") == 1L,
          "正常中标物品 9103 必须交付买家 A");
      check(queryLong(db, "SELECT count(*) FROM character_inventory WHERE character_id=101 AND item_serial=9104") == 1L,
          "正常流拍物品 9104 必须退回卖家");
    }
  }

  private static void testConcurrentBidCancelBuyoutRace(Path dir) throws Exception {
    Path dbPath = dir.resolve("concurrent-32.db");
    System.setProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP, "10.0");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedBaseSchema(db);
      for (int i = 0; i < 32; i++) {
        long accId = 1000L + i;
        long charId = 2000L + i;
        exec(db, "INSERT INTO account VALUES(" + accId + ",'RaceAcc" + i + "',0,0)");
        exec(db, "INSERT INTO game_character VALUES(" + charId + "," + accId
            + ",'Racer" + i + "',100000,0,60,NULL,'now')");
      }
      insertItem(db, 101L, 0, 9201L, "Equip_Blade_01", 10L);
      insertItem(db, 101L, 1, 9202L, "Equip_Blade_01", 10L);

      var ref = Phase9Auction.listItem(db, 101L, 0, 0, 1, 1000L, 100L, 1, 1000L);
      Phase9Auction.buyout(db, 201L, ref.listingId(), 1010L);

      var raceListing = Phase9Auction.listItem(db, 101L, 0, 1, 1, 5000L, 500L, 1, 2000L);
      long totalGoldBefore = queryLong(db, "SELECT sum(gold) FROM game_character");
      long feeBefore = queryLong(db, "SELECT coalesce(sum(fee_amount),0) FROM auction_fee_ledger");

      int threads = 32;
      CountDownLatch ready = new CountDownLatch(threads);
      CountDownLatch start = new CountDownLatch(1);
      AtomicInteger buyoutWins = new AtomicInteger();
      AtomicInteger cancelWins = new AtomicInteger();
      AtomicInteger bidWins = new AtomicInteger();
      ExecutorService pool = Executors.newFixedThreadPool(threads);
      List<Throwable> unexpected = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        final int idx = i;
        pool.submit(() -> runRaceWorker(
            db, raceListing.listingId(), idx, ready, start,
            buyoutWins, cancelWins, bidWins, unexpected));
      }
      check(ready.await(15, TimeUnit.SECONDS), "32 线程应按时就绪");
      start.countDown();
      pool.shutdown();
      check(pool.awaitTermination(30, TimeUnit.SECONDS), "32 线程应在超时内结束");
      check(unexpected.isEmpty(), "并发竞态不应出现未预期异常: " + unexpected);

      int terminalWins = buyoutWins.get() + cancelWins.get();
      check(terminalWins == 1, "32 线程下架与一口价竞态必须精确仅成功 1 方，实际=" + terminalWins);
      var finalState = Phase9Auction.getListing(db, raceListing.listingId());
      check("SOLD".equals(finalState.status()) || "CANCELLED".equals(finalState.status()),
          "终态必须为 SOLD 或 CANCELLED，实际=" + finalState.status());
      check(queryLong(db, "SELECT count(*) FROM character_inventory WHERE item_serial=9202") == 1L,
          "竞态后物品 9202 必须唯一存在");
      long totalGoldAfter = queryLong(db, "SELECT sum(gold) FROM game_character");
      long mailGold = queryLong(db, "SELECT coalesce(sum(gold),0) FROM track2_mail WHERE claimed=0 AND deleted=0");
      long feeDelta = queryLong(db, "SELECT coalesce(sum(fee_amount),0) FROM auction_fee_ledger") - feeBefore;
      check(totalGoldAfter + mailGold + feeDelta == totalGoldBefore,
          "32 线程并发竞态后全服金币必须严格守恒");
    } finally {
      System.clearProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP);
    }
  }

  private static void runRaceWorker(
      Database db, long listingId, int idx, CountDownLatch ready, CountDownLatch start,
      AtomicInteger buyoutWins, AtomicInteger cancelWins, AtomicInteger bidWins,
      List<Throwable> unexpected) {
    ready.countDown();
    try {
      start.await();
      if (idx == 0) {
        Phase9Auction.cancelListing(db, 101L, listingId, 2010L);
        cancelWins.incrementAndGet();
      } else if (idx <= 8) {
        Phase9Auction.buyout(db, 2000L + idx, listingId, 2010L);
        buyoutWins.incrementAndGet();
      } else {
        Phase9Auction.placeBid(db, 2000L + idx, listingId, 600L + idx * 50L, 2010L);
        bidWins.incrementAndGet();
      }
    } catch (IllegalArgumentException | IllegalStateException expected) {
      // 竞态落败方预期抛出业务状态或参数异常
    } catch (Throwable other) {
      synchronized (unexpected) {
        unexpected.add(other);
      }
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l145-auction-bid-audit-");
    try {
      testColdStartAndBidHardBlock(dir);
      testExpiredSettlementReCheckAndIsolation(dir);
      testConcurrentBidCancelBuyoutRace(dir);
      System.out.println("L145AuctionBidAuditTest PASS (" + assertions + " assertions)");
    } finally {
      try (var stream = Files.walk(dir)) {
        stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }
}

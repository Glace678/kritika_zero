// 【模块职责】回归验证在线 0x3356 拍卖硬拦截在 WriteTxn 回滚后可靠落盘 p12_market_audit_log 且不掩盖主异常。
// 【上游入口与下游输出】独立 main 入口；在临时 SQLite 上驱动 Phase9GameplayRouter、Phase9Auction、AuctionEscrow 与 WriteTxn。
// 【线程模型与不变量】独占临时库与系统属性清理；验证资产零变动、精准 1 条 blocked=1 审计记录及 ThreadLocal/回调隔离。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 WriteTxn 回滚钩子或 AuctionMarket 在线结算后必须运行本测试与 WriteTxnRollbackMaskingRegression。

package org.jfzr.hardening;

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
import java.util.Comparator;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.zenith.AuctionEscrow;
import org.jfzr.feature.P12MarketAudit;
import org.jfzr.feature.Phase9Auction;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.feature.Phase9GameplayRouter;
import org.jfzr.feature.WriteTxn;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;

public final class L145AuctionOnlineAuditRollbackTest {
  private static final long FIXED_EPOCH_SEC = 1_740_000_000L;
  private static final long FULL_LISTING_OFFSET = 1_000_000_000L;
  private static int assertions;

  private L145AuctionOnlineAuditRollbackTest() {}

  public static void main(String[] args) throws Exception {
    Path root = Files.createTempDirectory("l145-auction-online-audit-");
    try {
      verifyOnlineFullListingHardBlocks(root.resolve("full-listing.db"));
      verifyOnlineEscrowMaterialHardBlocks(root.resolve("escrow-material.db"));
      verifyBatchedOnlineFullListingHardBlocks(root.resolve("batched-full-listing.db"));
      verifyWriteTxnCommitClearsCallbacksAndThreadLocal(root.resolve("txn-commit-clear.db"));
      verifyWriteTxnRollbackCallbackFailureDoesNotMaskPrimary(root.resolve("txn-masking.db"));
      System.out.println("PASS L145AuctionOnlineAuditRollbackTest assertions=" + assertions);
    } finally {
      deleteTree(root);
    }
  }

  private static void verifyOnlineFullListingHardBlocks(Path dbFile) throws Exception {
    String prevEnabled = System.getProperty("jfzr.p9.auction.enabled");
    System.setProperty("jfzr.p9.auction.enabled", "true");
    try (Database db = new Database(dbFile.toString(), SoloBalance.from(new Properties()))) {
      seedOnlineAuctionSchema(db);
      Clock clock = Clock.fixed(Instant.ofEpochSecond(FIXED_EPOCH_SEC), ZoneOffset.UTC);
      String rootDir = dbFile.getParent().toString();

      exec(
          db,
          "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
              + "item_id,item_row_id,grade,durability,stack_count,equipped,tab) VALUES"
              + "(101,0,0,6101,0,'Equip_Blade_01',10,'RARE',100.0,1,0,0),"
              + "(101,1,1,6102,0,'Equip_Blade_01',10,'RARE',100.0,1,0,0),"
              + "(101,2,2,6103,0,'Equip_Blade_01',10,'RARE',100.0,1,0,0)");

      // 1. 同账号在线 0x3356 购买完整装备挂单：资产回滚、返回拒绝状态、p12_market_audit_log 精准存在 1 条 blocked=1。
      var listing1 = Phase9Auction.listItem(db, 101L, 0, 0, 1, 2000L, 500L, 1, FIXED_EPOCH_SEC);
      long displayedId1 = -FULL_LISTING_OFFSET - listing1.listingId();
      long aliceMainGold0 = goldOf(db, 101L);
      long aliceAltGold0 = goldOf(db, 102L);

      Phase9Endgame aliceAltGame = new Phase9Endgame(db, 102L, rootDir, clock);
      Packet sameAccReply =
          Phase9GameplayRouter.dispatch(
              aliceAltGame, wirePacket(0x3356, displayedId1, 1), null, 102, 10L);
      check(statusOf(sameAccReply) == 1L, "同账号在线 0x3356 购买完整挂单必须返回 status=1");
      check(
          goldOf(db, 101L) == aliceMainGold0 && goldOf(db, 102L) == aliceAltGold0,
          "同账号硬拦截后双方金币必须完全回滚");
      check(
          "ACTIVE".equals(Phase9Auction.getListing(db, listing1.listingId()).status()),
          "同账号硬拦截后挂单状态必须保持 ACTIVE");
      check(
          scalar(
                  db,
                  "SELECT COUNT(*) FROM p12_market_audit_log WHERE event_type='SAME_ACCOUNT_BLOCK'"
                      + " AND channel='AUCTION_BUYOUT' AND ref_id=? AND seller_id=101"
                      + " AND buyer_id=102 AND blocked=1",
                  listing1.listingId())
              == 1L,
          "同账号在线硬拦截必须在 p12_market_audit_log 中精准持久化 1 条 blocked=1 记录");

      // 2. 先由不同账号 Bob 正常成交建立参考均价（2000 金币），再触发异常成交价硬拦截（20000 金币 = 10x >= 5.0）。
      Phase9Endgame bobGame = new Phase9Endgame(db, 201L, rootDir, clock);
      Packet baselineReply =
          Phase9GameplayRouter.dispatch(
              bobGame, wirePacket(0x3356, displayedId1, 1), null, 201, 11L);
      check(statusOf(baselineReply) == 0L, "跨账号正常在线 0x3356 购买应成功建立参考价");
      check(
          "SOLD".equals(Phase9Auction.getListing(db, listing1.listingId()).status()),
          "正常成交后挂单应变为 SOLD");

      var extremeListing =
          Phase9Auction.listItem(db, 101L, 0, 1, 1, 20000L, 1000L, 1, FIXED_EPOCH_SEC);
      long extremeDisplayedId = -FULL_LISTING_OFFSET - extremeListing.listingId();
      long bobGoldBefore = goldOf(db, 201L);
      long aliceGoldBefore = goldOf(db, 101L);

      String prevHardBlock = System.getProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP);
      System.setProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP, "5.0");
      try {
        Packet abnormalReply =
            Phase9GameplayRouter.dispatch(
                bobGame, wirePacket(0x3356, extremeDisplayedId, 1), null, 201, 12L);
        check(statusOf(abnormalReply) == 1L, "异常成交价在线 0x3356 购买必须返回 status=1");
      } finally {
        restoreProp(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP, prevHardBlock);
      }

      check(
          goldOf(db, 201L) == bobGoldBefore && goldOf(db, 101L) == aliceGoldBefore,
          "异常成交价硬拦截后买卖双方金币必须完全回滚");
      check(
          "ACTIVE".equals(Phase9Auction.getListing(db, extremeListing.listingId()).status()),
          "异常成交价硬拦截后挂单状态必须保持 ACTIVE");
      check(
          scalar(
                  db,
                  "SELECT COUNT(*) FROM p12_market_audit_log WHERE event_type='ABNORMAL_PRICE'"
                      + " AND channel='AUCTION_BUYOUT' AND ref_id=? AND item_id='Equip_Blade_01'"
                      + " AND seller_id=101 AND buyer_id=201 AND blocked=1",
                  extremeListing.listingId())
              == 1L,
          "异常成交价在线硬拦截必须在 p12_market_audit_log 中精准持久化 1 条 blocked=1 记录");
    } finally {
      restoreProp("jfzr.p9.auction.enabled", prevEnabled);
    }
  }

  private static void verifyOnlineEscrowMaterialHardBlocks(Path dbFile) throws Exception {
    String prevEnabled = System.getProperty("jfzr.p9.auction.enabled");
    System.setProperty("jfzr.p9.auction.enabled", "true");
    try (Database db = new Database(dbFile.toString(), SoloBalance.from(new Properties()))) {
      seedOnlineAuctionSchema(db);
      Clock clock = Clock.fixed(Instant.ofEpochSecond(FIXED_EPOCH_SEC), ZoneOffset.UTC);
      String rootDir = dbFile.getParent().toString();

      exec(
          db,
          "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
              + "item_id,item_row_id,grade,durability,stack_count,equipped,tab) VALUES"
              + "(101,0,0,7101,0,'Material_Ore_01',13,'LOW',100.0,10,0,3)");
      long matRowId =
          scalar(db, "SELECT id FROM character_inventory WHERE character_id=101 AND item_serial=7101");

      long normalOrder;
      long extremeOrder;
      try (Connection conn = db.open()) {
        AuctionEscrow.register(conn, 101L, matRowId, 4, 200L, FIXED_EPOCH_SEC + 86400L);
        normalOrder = scalar(db, "SELECT oid FROM p9_trades WHERE owner=101 ORDER BY oid DESC LIMIT 1");
        AuctionEscrow.register(conn, 101L, matRowId, 2, 4000L, FIXED_EPOCH_SEC + 86400L);
        extremeOrder = scalar(db, "SELECT oid FROM p9_trades WHERE owner=101 ORDER BY oid DESC LIMIT 1");
      }

      // 1. 同账号在线 0x3356 购买材料托管单（stockTrade 路径）
      long aliceMainGold0 = goldOf(db, 101L);
      long aliceAltGold0 = goldOf(db, 102L);
      Phase9Endgame aliceAltGame = new Phase9Endgame(db, 102L, rootDir, clock);
      Packet sameAccReply =
          Phase9GameplayRouter.dispatch(
              aliceAltGame, wirePacket(0x3356, -normalOrder, 1), null, 102, 20L);
      check(statusOf(sameAccReply) == 1L, "同账号在线 0x3356 购买材料托管单必须返回 status=1");
      check(
          goldOf(db, 101L) == aliceMainGold0 && goldOf(db, 102L) == aliceAltGold0,
          "材料托管同账号硬拦截后双方金币必须完全回滚");
      check(
          scalar(db, "SELECT qty FROM economy_auction_escrow WHERE oid=?", normalOrder) == 4L,
          "材料托管同账号硬拦截后托管库存必须保持不变");
      check(
          scalar(
                  db,
                  "SELECT COUNT(*) FROM p12_market_audit_log WHERE event_type='SAME_ACCOUNT_BLOCK'"
                      + " AND channel='AUCTION_ESCROW' AND ref_id=? AND seller_id=101"
                      + " AND buyer_id=102 AND blocked=1",
                  normalOrder)
              == 1L,
          "材料托管同账号在线硬拦截必须精准持久化 1 条 blocked=1 审计记录");

      // 2. Bob 正常购买 1 个建立 200 单价参考基线，随后购买 4000 单价（20x >= 5.0）触发硬拦截
      Phase9Endgame bobGame = new Phase9Endgame(db, 201L, rootDir, clock);
      Packet baselineReply =
          Phase9GameplayRouter.dispatch(
              bobGame, wirePacket(0x3356, -normalOrder, 1), null, 201, 21L);
      check(statusOf(baselineReply) == 0L, "跨账号正常在线购买材料托管单应成功建立基线");

      long bobGoldBefore = goldOf(db, 201L);
      long aliceGoldBefore = goldOf(db, 101L);
      String prevHardBlock = System.getProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP);
      System.setProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP, "5.0");
      try {
        Packet abnormalReply =
            Phase9GameplayRouter.dispatch(
                bobGame, wirePacket(0x3356, -extremeOrder, 1), null, 201, 22L);
        check(statusOf(abnormalReply) == 1L, "材料托管异常成交价在线 0x3356 必须返回 status=1");
      } finally {
        restoreProp(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP, prevHardBlock);
      }

      check(
          goldOf(db, 201L) == bobGoldBefore && goldOf(db, 101L) == aliceGoldBefore,
          "材料托管异常成交价硬拦截后双方金币必须完全回滚");
      check(
          scalar(db, "SELECT qty FROM economy_auction_escrow WHERE oid=?", extremeOrder) == 2L,
          "材料托管异常成交价硬拦截后托管库存必须保持不变");
      check(
          scalar(
                  db,
                  "SELECT COUNT(*) FROM p12_market_audit_log WHERE event_type='ABNORMAL_PRICE'"
                      + " AND channel='AUCTION_ESCROW' AND ref_id=? AND item_id='Material_Ore_01'"
                      + " AND seller_id=101 AND buyer_id=201 AND blocked=1",
                  extremeOrder)
              == 1L,
          "材料托管异常成交价在线硬拦截必须精准持久化 1 条 blocked=1 审计记录");
    } finally {
      restoreProp("jfzr.p9.auction.enabled", prevEnabled);
    }
  }

  private static void verifyBatchedOnlineFullListingHardBlocks(Path dbFile) throws Exception {
    String prevEnabled = System.getProperty("jfzr.p9.auction.enabled");
    System.setProperty("jfzr.p9.auction.enabled", "true");
    try (Database db = new Database(dbFile.toString(), SoloBalance.from(new Properties()));
        SqliteWriteBatchEngine engine = new SqliteWriteBatchEngine(db, 5, 1)) {
      seedOnlineAuctionSchema(db);
      Clock clock = Clock.fixed(Instant.ofEpochSecond(FIXED_EPOCH_SEC), ZoneOffset.UTC);
      String rootDir = dbFile.getParent().toString();

      exec(
          db,
          "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
              + "item_id,item_row_id,grade,durability,stack_count,equipped,tab) VALUES"
              + "(101,0,0,8101,0,'Equip_Blade_01',10,'RARE',100.0,1,0,0),"
              + "(101,1,1,8102,0,'Equip_Blade_01',10,'RARE',100.0,1,0,0)");

      var listing1 = Phase9Auction.listItem(db, 101L, 0, 0, 1, 2000L, 500L, 1, FIXED_EPOCH_SEC);
      long displayedId1 = -FULL_LISTING_OFFSET - listing1.listingId();
      long aliceMainGold0 = goldOf(db, 101L);
      long aliceAltGold0 = goldOf(db, 102L);

      Phase9Endgame aliceAltGame = new Phase9Endgame(db, 102L, rootDir, clock, engine);
      Packet sameAccReply =
          Phase9GameplayRouter.dispatch(
              aliceAltGame, wirePacket(0x3356, displayedId1, 1), null, 102, 30L);
      check(statusOf(sameAccReply) == 1L, "批量模式下同账号在线 0x3356 购买必须返回 status=1");
      check(
          goldOf(db, 101L) == aliceMainGold0 && goldOf(db, 102L) == aliceAltGold0,
          "批量模式下同账号硬拦截后双方金币必须完全回滚");
      check(
          scalar(
                  db,
                  "SELECT COUNT(*) FROM p12_market_audit_log WHERE event_type='SAME_ACCOUNT_BLOCK'"
                      + " AND channel='AUCTION_BUYOUT' AND ref_id=? AND seller_id=101"
                      + " AND buyer_id=102 AND blocked=1"
                      + " AND detail='same-account online auction blocked'",
                  listing1.listingId())
              == 1L,
          "批量模式下同账号在线硬拦截必须通过 WriteTxn.onRollback 精准持久化 1 条 blocked=1 记录");

      Phase9Endgame bobGame = new Phase9Endgame(db, 201L, rootDir, clock, engine);
      Packet baselineReply =
          Phase9GameplayRouter.dispatch(
              bobGame, wirePacket(0x3356, displayedId1, 1), null, 201, 31L);
      check(statusOf(baselineReply) == 0L, "批量模式下跨账号正常在线购买应成功建立参考价");

      var extremeListing =
          Phase9Auction.listItem(db, 101L, 0, 1, 1, 20000L, 1000L, 1, FIXED_EPOCH_SEC);
      long extremeDisplayedId = -FULL_LISTING_OFFSET - extremeListing.listingId();
      long bobGoldBefore = goldOf(db, 201L);
      long aliceGoldBefore = goldOf(db, 101L);

      String prevHardBlock = System.getProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP);
      System.setProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP, "5.0");
      try {
        Packet abnormalReply =
            Phase9GameplayRouter.dispatch(
                bobGame, wirePacket(0x3356, extremeDisplayedId, 1), null, 201, 32L);
        check(statusOf(abnormalReply) == 1L, "批量模式下异常成交价在线 0x3356 必须返回 status=1");
      } finally {
        restoreProp(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP, prevHardBlock);
      }

      check(
          goldOf(db, 201L) == bobGoldBefore && goldOf(db, 101L) == aliceGoldBefore,
          "批量模式下异常成交价硬拦截后双方金币必须完全回滚");
      check(
          scalar(
                  db,
                  "SELECT COUNT(*) FROM p12_market_audit_log WHERE event_type='ABNORMAL_PRICE'"
                      + " AND channel='AUCTION_BUYOUT' AND ref_id=? AND item_id='Equip_Blade_01'"
                      + " AND seller_id=101 AND buyer_id=201 AND blocked=1 AND created_at=?",
                  extremeListing.listingId(),
                  FIXED_EPOCH_SEC)
              == 1L,
          "批量模式下异常成交价在线硬拦截必须通过 WriteTxn.onRollback 精准持久化 1 条 blocked=1 记录");
    } finally {
      restoreProp("jfzr.p9.auction.enabled", prevEnabled);
    }
  }

  private static void verifyWriteTxnCommitClearsCallbacksAndThreadLocal(Path dbFile)
      throws Exception {
    check(!WriteTxn.onRollback(conn -> {}), "无活跃 WriteTxn 时注册回滚回调必须返回 false");
    try (Database db = new Database(dbFile.toString(), SoloBalance.from(new Properties()))) {
      exec(db, "CREATE TABLE kv(k TEXT PRIMARY KEY, v INTEGER)");
      AtomicInteger committedTxnCallbackRuns = new AtomicInteger(0);
      try (Connection conn = db.open();
          WriteTxn tx = new WriteTxn(conn)) {
        boolean registered = WriteTxn.onRollback(c -> committedTxnCallbackRuns.incrementAndGet());
        check(registered, "活跃 WriteTxn 内注册回滚回调应返回 true");
        try (Statement st = conn.createStatement()) {
          st.execute("INSERT INTO kv VALUES('ok', 1)");
        }
        tx.commit();
      }
      check(committedTxnCallbackRuns.get() == 0, "WriteTxn 正常 commit 后绝不能触发回滚回调");
      check(!WriteTxn.onRollback(conn -> {}), "commit 后必须清理 ThreadLocal 活跃事务引用");

      // 下一次回滚事务不得串扰触发前一次已提交事务的回调
      AtomicInteger secondCallbackRuns = new AtomicInteger(0);
      try (Connection conn = db.open();
          WriteTxn tx = new WriteTxn(conn)) {
        WriteTxn.onRollback(c -> secondCallbackRuns.incrementAndGet());
        tx.rollback();
      }
      check(committedTxnCallbackRuns.get() == 0, "前一次已提交事务的回调不得泄漏到下一次事务");
      check(secondCallbackRuns.get() == 1, "当前回滚事务注册的回调应精准执行 1 次");
      check(!WriteTxn.onRollback(conn -> {}), "rollback 后必须清理 ThreadLocal 活跃事务引用");
    }
  }

  private static void verifyWriteTxnRollbackCallbackFailureDoesNotMaskPrimary(Path dbFile)
      throws Exception {
    try (Database db = new Database(dbFile.toString(), SoloBalance.from(new Properties()))) {
      exec(db, "CREATE TABLE biz_state(id INTEGER PRIMARY KEY, val INTEGER)");
      exec(db, "INSERT INTO biz_state VALUES(1, 100)");

      P12MarketAudit.SameAccountTradeException expected =
          new P12MarketAudit.SameAccountTradeException("AUCTION_BUYOUT", 99L, 101L, 102L);
      P12MarketAudit.SameAccountTradeException caught = null;
      try (Connection conn = db.open();
          WriteTxn tx = new WriteTxn(conn)) {
        try (Statement st = conn.createStatement()) {
          st.execute("UPDATE biz_state SET val=999 WHERE id=1");
        }
        // 第一个回调模拟只读库或写入失败抛出 SQLException；第二个回调验证仍能落盘审计。
        WriteTxn.onRollback(
            c -> {
              throw new SQLException("simulated read-only audit database");
            });
        WriteTxn.onRollback(
            c ->
                P12MarketAudit.recordAuditEventInTx(
                    c,
                    "SAME_ACCOUNT_BLOCK",
                    expected.channel(),
                    expected.refId(),
                    expected.sellerId(),
                    expected.buyerId(),
                    "",
                    0L,
                    0L,
                    0.0,
                    true,
                    "post-rollback audit after failing callback",
                    FIXED_EPOCH_SEC));
        throw expected;
      } catch (P12MarketAudit.SameAccountTradeException ex) {
        caught = ex;
      }

      check(caught == expected, "回滚后回调抛出的 SQLException 绝不能覆盖或掩盖主业务异常");
      check(
          scalar(db, "SELECT val FROM biz_state WHERE id=1") == 100L,
          "业务写入必须被 WriteTxn.close() 完全回滚");
      check(
          scalar(
                  db,
                  "SELECT COUNT(*) FROM p12_market_audit_log WHERE event_type='SAME_ACCOUNT_BLOCK'"
                      + " AND ref_id=99 AND blocked=1")
              == 1L,
          "前序回调失败后，后续回滚审计回调仍应完成持久化");
    }
  }

  private static void seedOnlineAuctionSchema(Database db) throws Exception {
    exec(
        db,
        "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
            + " cash_point INTEGER NOT NULL DEFAULT 0, banned INTEGER NOT NULL DEFAULT 0)");
    exec(
        db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
            + " name TEXT, gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0,"
            + " level INTEGER NOT NULL DEFAULT 60, delete_at TEXT, updated_at TEXT)");
    exec(
        db,
        "CREATE TABLE inventory_tab_map(tab_value INTEGER PRIMARY KEY, code TEXT,"
            + " scope TEXT NOT NULL DEFAULT 'ACCOUNT')");
    exec(
        db,
        "INSERT INTO inventory_tab_map(tab_value, code) VALUES"
            + "(0,'EQUIPMENT_TAB'),(1,'CONSUME_TAB'),(2,'QUEST_TAB'),(3,'MATERIAL_TAB'),(4,'AVATAR_TAB')");
    exec(
        db,
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + " character_id INTEGER NOT NULL, slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL,"
            + " item_serial INTEGER NOT NULL, item_serial_hi INTEGER NOT NULL DEFAULT 0,"
            + " item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL, grade TEXT NOT NULL,"
            + " durability REAL NOT NULL, stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL DEFAULT 0,"
            + " tab INTEGER NOT NULL, enhance_level INTEGER NOT NULL DEFAULT 0,"
            + " option_choice TEXT, expire_time TEXT)");
    exec(
        db,
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT,"
            + " InventoryTab TEXT, MarketCategory TEXT, ItemLevel INTEGER DEFAULT 60,"
            + " Grade TEXT DEFAULT 'RARE', MaxStackCount INTEGER DEFAULT 99,"
            + " MaxPossessionLimit INTEGER DEFAULT 0, EquipInfo_MaxDurability REAL DEFAULT 100)");
    exec(
        db,
        "CREATE TABLE track2_mail(id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + " owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,"
            + " milestone INTEGER NOT NULL, title TEXT NOT NULL, message TEXT NOT NULL,"
            + " sent_at INTEGER NOT NULL, gold INTEGER NOT NULL CHECK(gold>=0),"
            + " item TEXT NOT NULL, quantity INTEGER NOT NULL CHECK(quantity>=0),"
            + " is_read INTEGER NOT NULL DEFAULT 0, claimed INTEGER NOT NULL DEFAULT 0,"
            + " deleted INTEGER NOT NULL DEFAULT 0, UNIQUE(owner,milestone))");
    exec(
        db,
        "CREATE TABLE p4_mail_delivery(owner INTEGER NOT NULL, source_key TEXT NOT NULL,"
            + " mail_id INTEGER NOT NULL UNIQUE, PRIMARY KEY(owner,source_key))");
    exec(
        db,
        "INSERT INTO account VALUES(1,'AccAlice',5000,0),(2,'AccBob',5000,0)");
    exec(
        db,
        "INSERT INTO game_character VALUES"
            + "(101,1,'AliceMain',100000,5000,60,NULL,'now'),"
            + "(102,1,'AliceAlt',100000,5000,60,NULL,'now'),"
            + "(201,2,'BobMain',100000,5000,60,NULL,'now')");
    exec(
        db,
        "INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,ItemLevel,Grade,MaxStackCount) VALUES"
            + "(10,'Equip_Blade_01','NONE','EQUIPMENT_TAB','010101',60,'RARE',1),"
            + "(13,'Material_Ore_01','NONE','MATERIAL_TAB','040500',1,'LOW',99)");
    Phase9Endgame.install(db);
  }

  private static Packet wirePacket(int opcode, Object... fields) {
    var shape =
        Phase9Wire.shapes().stream()
            .filter(s -> s.opcode() == opcode)
            .findFirst()
            .orElseThrow();
    byte[] payload = Phase9Wire.encode(new Phase9Wire.Request(shape, List.of(fields)));
    return signed(opcode, payload);
  }

  private static Packet signed(int opcode, byte[] payload) {
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    int crc = 0;
    var header =
        new PacketWriter()
            .u16(FrameCodec.HEADER_LEN + body.length)
            .u16(FrameCodec.HASH_NETSTREAM)
            .u16(opcode);
    for (byte v : header.bytes(payload).u8(0).toByteArray()) {
      crc ^= (v & 255) << 8;
      for (int i = 0; i < 8; i++) {
        crc = ((crc << 1) ^ ((crc & 32768) != 0 ? 0x8005 : 0)) & 65535;
      }
    }
    body[body.length - 2] = (byte) (crc >>> 8);
    body[body.length - 1] = (byte) crc;
    return new Packet(opcode, body);
  }

  private static long statusOf(Packet reply) {
    PacketReader reader = new PacketReader(reply.body());
    return reader.u32();
  }

  private static long goldOf(Database db, long charId) throws Exception {
    return scalar(db, "SELECT gold FROM game_character WHERE id=?", charId);
  }

  private static long scalar(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void restoreProp(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  private static void check(boolean ok, String message) {
    assertions++;
    if (!ok) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}

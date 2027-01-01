// 【模块职责】校验 main@c76e293b7 旧版拍卖降级路径真实状态、残余缺口与 5 颗 L077 胶囊接线矩阵。
// 【上游入口与下游输出】在隔离临时 SQLite 上驱动 Phase9GameplayRouter、AuctionEscrow 与 L077_LegacyMarketSettlementGuard。
// 【线程模型与不变量】每次运行独占临时目录与临时库，finally 清理系统属性；不修改任何存量主干文件。
// 【安全修改指南】以 javac --release 21 编译并以 java -ea org.jfzr.redteam.race.L077_R2LegacyAndWiringAuditTest [--verify-wired] 运行。

package org.jfzr.redteam.race;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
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

public final class L077_R2LegacyAndWiringAuditTest {
  private static final long NOW = 1_800_000_000L;
  private static final String MATERIAL = "Material_Accessory_01";
  private static final String UNGUARDED_CANCEL_SQL =
      "DELETE FROM p9_trades WHERE oid=? AND owner=?";
  private static int assertions;

  private L077_R2LegacyAndWiringAuditTest() {}

  public static void main(String[] args) throws Exception {
    boolean verifyWired = Arrays.asList(args).contains("--verify-wired");
    String prevLegacy = System.getProperty("jfzr.ledger.legacyFallback");
    String prevHardBlock = System.getProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP);
    Path tempDir = Files.createTempDirectory("l077-r2-audit-");
    try {
      System.setProperty("jfzr.ledger.legacyFallback", "true");
      System.clearProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP);
      testLegacyBuyPartialFixesOnMain(tempDir);
      testLegacyRemainingGaps(tempDir, verifyWired);
      testLegacyGuardAllInvariants(tempDir);
      auditAllFiveGuardCapsulesWiring(verifyWired);
      System.out.printf(
          "PASS L077_R2LegacyAndWiringAuditTest mode=%s assertions=%d%n",
          verifyWired ? "verify-wired" : "baseline-r2", assertions);
    } finally {
      restoreProp("jfzr.ledger.legacyFallback", prevLegacy);
      restoreProp(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP, prevHardBlock);
      P12MarketAudit.clearAllArbitrageCache();
    }
  }

  /** (a) 验证 main@c76e293b7 上 settleLegacyBuy 已拦截同账号自买并扣除 5% 成交税。 */
  private static void testLegacyBuyPartialFixesOnMain(Path dir) throws Exception {
    try (Database db = openSeededDb(dir.resolve("r2-partial-fix.db"))) {
      insertMaterial(db, 101L, 0, 92001L, 2);
      Clock clock = Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC);
      var aliceMain = new Phase9Endgame(db, 101L, dir.toString(), clock);
      var aliceAlt = new Phase9Endgame(db, 102L, dir.toString(), clock);
      var bobMain = new Phase9Endgame(db, 201L, dir.toString(), clock);

      check(dispatchP9(aliceMain, 0x7373, "mat", 3, 0, 50_000L, 0, 1) == 0, "旧版降级挂牌成功");
      long oid = queryLong(db, "SELECT oid FROM p9_trades WHERE owner=101");
      check(
          queryLong(db, "SELECT count(*) FROM economy_auction_escrow WHERE oid=?", oid) == 0L,
          "旧版降级挂单无托管行");

      int sameAccCode = dispatchP9(aliceAlt, 0x3356, -oid, 1);
      check(sameAccCode != 0, "settleLegacyBuy 已拦截同账号小号自买");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=102") == 100_000L, "小号金币未扣减");
      check(queryLong(db, "SELECT qty FROM p9_trades WHERE oid=?", oid) == 1L, "同号拦截后挂单数量不变");
      check(
          queryLong(
                  db,
                  "SELECT count(*) FROM p12_market_audit_log "
                      + "WHERE event_type='SAME_ACCOUNT_BLOCK' AND ref_id=? AND blocked=1",
                  oid)
              >= 1L,
          "同号拦截已落库审计日志");

      check(dispatchP9(bobMain, 0x3356, -oid, 1) == 0, "跨账号合法购买成功");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=201") == 50_000L, "买家扣除 50000");
      check(
          queryLong(db, "SELECT gold FROM game_character WHERE id=101") == 147_500L,
          "settleLegacyBuy 已扣除 5% 税（实收 47500）");
      System.out.println("PARTIAL_FIX_VERIFIED settleLegacyBuy same_account_block=true tax_5pct=true");
    }
  }

  /** (b) 复现并验证残余三大缺口：满钱包失败、settleLegacyCancel 缺 qty/expires、expireListings 漏扫。 */
  private static void testLegacyRemainingGaps(Path dir, boolean verifyWired) throws Exception {
    try (Database db = openSeededDb(dir.resolve("r2-remaining-gaps.db"))) {
      Clock clock = Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC);
      var aliceMain = new Phase9Endgame(db, 101L, dir.toString(), clock);
      var bobMain = new Phase9Endgame(db, 201L, dir.toString(), clock);

      // 缺口 1：卖家满钱包时 settleLegacyBuy 缺少邮件兜底
      exec(db, "UPDATE game_character SET gold=? WHERE id=101", (long) Integer.MAX_VALUE - 100L);
      long fullWalletOid = insertLegacyListing(db, 101L, MATERIAL, 1, 50_000L, NOW + 86_400L);
      int fullWalletCode = dispatchP9(bobMain, 0x3356, -fullWalletOid, 1);
      long proceedsMails =
          queryLong(
              db,
              "SELECT count(*) FROM track2_mail m JOIN mail_currency_meta c ON c.mail_id=m.id "
                  + "WHERE m.owner=101 AND m.gold=47500 AND c.mail_kind='AUCTION'");
      if (verifyWired) {
        check(fullWalletCode == 0 && proceedsMails == 1L, "接线后满钱包卖家收益应转入 AUCTION 邮件");
        System.out.println("WIRED_OK legacy_full_wallet_mail_fallback");
      } else {
        check(fullWalletCode != 0, "未接线 settleLegacyBuy 在卖家满钱包时直接失败");
        check(proceedsMails == 0L, "未接线 settleLegacyBuy 无满钱包转邮兜底");
        check(queryLong(db, "SELECT qty FROM p9_trades WHERE oid=?", fullWalletOid) == 1L, "挂单未售出");
        System.out.println("BASELINE_GAP legacy_full_wallet_mail_fallback=MISSING");
      }

      // 缺口 2：settleLegacyCancel 缺少 qty 与 expires>? 原子约束
      long expiredCancelOid = insertLegacyListing(db, 101L, MATERIAL, 1, 10_000L, NOW - 60L);
      int expiredCancelCode = dispatchP9(aliceMain, 0x9E6C, -expiredCancelOid);
      boolean hasUnguardedSql =
          classBytesContain("org/jfzr/feature/AuctionMarket.class", UNGUARDED_CANCEL_SQL);
      if (verifyWired) {
        check(!hasUnguardedSql, "接线后 AuctionMarket 不应保留无 qty 约束的裸 DELETE");
        System.out.println("WIRED_OK legacy_atomic_cancel_constraint");
      } else {
        check(expiredCancelCode == 0, "未接线 settleLegacyCancel 放行已过期挂单撤单（缺 expires>?）");
        check(hasUnguardedSql, "未接线 AuctionMarket.settleLegacyCancel 仍执行无 qty/expires 的裸 DELETE");
        System.out.println("BASELINE_GAP legacy_cancel_qty_and_expires_constraint=MISSING");
      }

      // 缺口 3：AuctionEscrow.expireListings 漏扫无托管行的遗留过期 p9_trades
      long expiredSweepOid = insertLegacyListing(db, 101L, MATERIAL, 1, 20_000L, NOW - 120L);
      int swept = AuctionEscrow.expireListings(db, NOW, 100);
      long stranded =
          queryLong(db, "SELECT count(*) FROM p9_trades WHERE oid=? AND qty>0", expiredSweepOid);
      if (verifyWired) {
        check(swept >= 1 && stranded == 0L, "接线后 AuctionEscrow.expireListings 应清扫遗留过期挂单");
        System.out.println("WIRED_OK legacy_expire_sweep");
      } else {
        check(swept == 0 && stranded == 1L, "未接线 AuctionEscrow.expireListings 漏扫遗留过期挂单");
        System.out.println("BASELINE_GAP legacy_expire_sweep=MISSING");
      }
    }
  }

  /** (c) 校验 L077_LegacyMarketSettlementGuard 全部防线不变量 100% 通过。 */
  private static void testLegacyGuardAllInvariants(Path dir) throws Exception {
    verifyGuardTaxAndFullWallet(dir);
    verifyGuardSameAccountAndAbnormalPrice(dir);
    verifyGuardAtomicCancelAndRace(dir);
    verifyGuardExpireSweep(dir);
  }

  private static void verifyGuardTaxAndFullWallet(Path dir) throws Exception {
    var tax = L077_LegacyMarketSettlementGuard.calculateSettlementTax(50_000L);
    check(tax.feeBps() == 500 && tax.fee() == 2_500L && tax.netProceeds() == 47_500L, "5% 税率精准");
    try (Database db = openSeededDb(dir.resolve("r2-guard-wallet.db"))) {
      exec(db, "UPDATE game_character SET gold=? WHERE id=101", (long) Integer.MAX_VALUE - 100L);
      long oid = insertLegacyListing(db, 101L, MATERIAL, 1, 50_000L, NOW + 86_400L);
      check(
          L077_LegacyMarketSettlementGuard.settleLegacyBuyWithAudit(db, 201L, oid, 1, NOW) == 1,
          "胶囊支持满钱包卖家正常成交");
      check(
          queryLong(db, "SELECT gold FROM game_character WHERE id=101")
              == (long) Integer.MAX_VALUE - 100L,
          "满钱包卖家现金不溢出");
      check(
          queryLong(
                  db,
                  "SELECT count(*) FROM track2_mail m JOIN mail_currency_meta c ON c.mail_id=m.id "
                      + "WHERE m.owner=101 AND m.gold=47500 AND m.title=? AND c.mail_kind='AUCTION'",
                  L077_LegacyMarketSettlementGuard.PROCEEDS_MAIL_TITLE)
              == 1L,
          "胶囊满钱包收益已通过 AUCTION 邮件寄出 47500");
    }
  }

  private static void verifyGuardSameAccountAndAbnormalPrice(Path dir) throws Exception {
    try (Database db = openSeededDb(dir.resolve("r2-guard-audit.db"))) {
      long sameOid = insertLegacyListing(db, 101L, MATERIAL, 1, 50_000L, NOW + 86_400L);
      expectThrows(
          P12MarketAudit.SameAccountTradeException.class,
          () -> L077_LegacyMarketSettlementGuard.settleLegacyBuyWithAudit(db, 102L, sameOid, 1, NOW),
          "胶囊拦截同账号自买");
      check(
          queryLong(
                  db,
                  "SELECT count(*) FROM p12_market_audit_log "
                      + "WHERE event_type='SAME_ACCOUNT_BLOCK' AND ref_id=? AND blocked=1",
                  sameOid)
              == 1L,
          "胶囊同号拦截审计落库");

      for (int i = 0; i < 3; i++) {
        long refOid = insertLegacyListing(db, 101L, MATERIAL, 1, 1_000L, NOW + 86_400L);
        check(
            L077_LegacyMarketSettlementGuard.settleLegacyBuyWithAudit(db, 201L, refOid, 1, NOW) == 1,
            "参考价成交成功");
      }
      System.setProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP, "5.0");
      long highOid = insertLegacyListing(db, 101L, MATERIAL, 1, 50_000L, NOW + 86_400L);
      expectThrows(
          P12MarketAudit.AbnormalPriceBlockedException.class,
          () -> L077_LegacyMarketSettlementGuard.settleLegacyBuyWithAudit(db, 201L, highOid, 1, NOW),
          "胶囊硬拦截异常高价");
      check(
          queryLong(
                  db,
                  "SELECT count(*) FROM p12_market_audit_log "
                      + "WHERE event_type='ABNORMAL_PRICE' AND ref_id=? AND blocked=1",
                  highOid)
              == 1L,
          "胶囊异常价拦截审计落库");
    } finally {
      System.clearProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP);
    }
  }

  private static void verifyGuardAtomicCancelAndRace(Path dir) throws Exception {
    try (Database db = openSeededDb(dir.resolve("r2-guard-cancel.db"))) {
      long oid = insertLegacyListing(db, 101L, MATERIAL, 5, 1_000L, NOW + 86_400L);
      expectThrows(
          IllegalArgumentException.class,
          () ->
              TradeModels.runImmediate(
                  db,
                  conn -> {
                    L077_LegacyMarketSettlementGuard.deleteLegacyListingAtomically(conn, oid, 101L, 4);
                    return null;
                  }),
          "胶囊拒绝过时 qty 删除");
      check(
          L077_LegacyMarketSettlementGuard.settleLegacyBuyWithAudit(db, 201L, oid, 2, NOW) == 2,
          "部分购买 2 个成功");
      int canceled =
          TradeModels.runImmediate(
              db, conn -> L077_LegacyMarketSettlementGuard.settleLegacyCancel(conn, 101L, oid));
      check(canceled == 3, "原子撤单精准退回剩余 3 个");

      for (int round = 0; round < 6; round++) {
        long raceOid = insertLegacyListing(db, 101L, MATERIAL, 1, 1_000L, NOW + 86_400L);
        boolean[] outcome = runConcurrentBuyVsCancel(db, raceOid);
        check(outcome[0] ^ outcome[1], "并发抢拍与撤单严格互斥");
        check(queryLong(db, "SELECT count(*) FROM p9_trades WHERE oid=?", raceOid) == 0L, "无残留");
      }
    }
  }

  private static void verifyGuardExpireSweep(Path dir) throws Exception {
    try (Database db = openSeededDb(dir.resolve("r2-guard-expire.db"))) {
      long exp1 = insertLegacyListing(db, 101L, MATERIAL, 2, 10_000L, NOW - 120L);
      long activeOid = insertLegacyListing(db, 101L, MATERIAL, 4, 15_000L, NOW + 3_600L);
      int swept = L077_LegacyMarketSettlementGuard.expireLegacyListings(db, NOW, 100);
      check(swept == 1, "胶囊精确清扫 1 条遗留过期挂单");
      check(queryLong(db, "SELECT count(*) FROM p9_trades WHERE oid=?", exp1) == 0L, "过期行已清理");
      check(queryLong(db, "SELECT qty FROM p9_trades WHERE oid=?", activeOid) == 4L, "未过期行保留");
      long mailId =
          queryLong(
              db,
              "SELECT mail_id FROM p4_mail_delivery WHERE owner=101 AND source_key=?",
              "auction:material-expire:" + exp1);
      new MailService(db).claim(101L, mailId);
      check(
          queryLong(
                  db,
                  "SELECT coalesce(sum(stack_count),0) FROM character_inventory "
                      + "WHERE character_id=101 AND item_id=?",
                  MATERIAL)
              == 2L,
          "卖家领取到期退回邮件恢复 2 个材料");
    }
  }

  /** 核对 5 颗存量 L077 防线胶囊在生产热路径字节码中的接线状态。 */
  private static void auditAllFiveGuardCapsulesWiring(boolean verifyWired) throws Exception {
    String[][] matrix = {
      {"L077_AuctionCancelExpiryGuard", "org/jfzr/feature/Phase9Auction.class"},
      {"L077_AuctionOrphanCreditGuard", "org/jfzr/feature/Phase9Auction.class"},
      {"L077_LegacyMarketSettlementGuard", "org/jfzr/feature/AuctionMarket.class"},
      {"L077_LegacyMarketSettlementGuard", "org/jfzr/economy/zenith/AuctionEscrow.class"},
      {"L077_AuctionLedgerAndAuditGuard", "org/jfzr/feature/Phase9Auction.class"},
      {"L077_WaveMarketOrdersGuard", "org/jfzr/data/dao/WaveMarketOrders.class"}
    };
    for (String[] entry : matrix) {
      boolean wired = classBytesContain(entry[1], entry[0]);
      if (verifyWired) {
        check(wired, entry[0] + " 必须已接线至 " + entry[1]);
        System.out.printf("WIRED_OK %s -> %s%n", entry[0], entry[1]);
      } else {
        check(!wired, "main@c76e293b7 基线上 " + entry[0] + " 尚未接线至 " + entry[1]);
        System.out.printf("UNWIRED_BASELINE %s -> %s%n", entry[0], entry[1]);
      }
    }
  }

  private static boolean classBytesContain(String classResource, String token) throws Exception {
    try (InputStream in = L077_R2LegacyAndWiringAuditTest.class
        .getClassLoader()
        .getResourceAsStream(classResource)) {
      check(in != null, "无法加载类资源: " + classResource);
      String raw = new String(in.readAllBytes(), StandardCharsets.ISO_8859_1);
      return raw.contains(token);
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
                  return L077_LegacyMarketSettlementGuard.settleLegacyBuyWithAudit(
                          db, 201L, oid, 1, NOW)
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
                          db,
                          conn ->
                              L077_LegacyMarketSettlementGuard.settleLegacyCancel(conn, 101L, oid))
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
      seedCoreTables(st);
      MailService.ensureSchema(conn);
      P12MarketAudit.ensureAuditSchema(conn);
    }
    Phase9Endgame.install(db);
    return db;
  }

  private static void seedCoreTables(Statement st) throws SQLException {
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
  }

  private static void insertMaterial(Database db, long owner, int slot, long uid, int qty)
      throws SQLException {
    exec(
        db,
        "INSERT INTO character_inventory(character_id,tab,slot_index,slot_key,item_serial,item_serial_hi,"
            + "item_id,item_row_id,stack_count) VALUES(?,3,?,?,?,?,?,1,?)",
        owner, slot, SlotKey.of(slot), uid & 0xFFFFFFFFL, uid >>> 32, MATERIAL, qty);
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

  private static int dispatchP9(Phase9Endgame actor, int opcode, Object... args) throws Exception {
    var shape =
        Phase9Wire.shapes().stream()
            .filter(entry -> entry.opcode() == opcode)
            .findFirst()
            .orElseThrow();
    var req = new Phase9Wire.Request(shape, List.of(args));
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
      throw new AssertionError("L077_R2LegacyAndWiringAuditTest failed: " + detail);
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

// 【模块职责】无头验证 L123 阶段④疲劳翻牌幂等与阶段⑦拍卖 5% 税费托管、竞拍及旧回退边界契约。
// 【上游入口与下游输出】在隔离临时 SQLite 中驱动 GameHandler、StageSettlementSync、StageEntryResourceTxn、Phase9GameplayRouter 与 Phase9Auction。
// 【线程模型与不变量】单线程顺序执行，系统属性均在 try/finally 恢复，结束清理临时目录，零修改生产代码。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅在测试侧维护契约断言；使用 build.py + JDK 21 独立编译运行本类。
package org.jfzr.contract;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.StageSettlementMigration;
import org.jfzr.data.dao.SessionValuesDao;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.data.dao.VipEffectsDao;
import org.jfzr.economy.zenith.AuctionEscrow;
import org.jfzr.feature.P12MarketAudit;
import org.jfzr.feature.Phase9Auction;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.feature.Phase9GameplayRouter;
import org.jfzr.game.GameContext;
import org.jfzr.game.StageSettlementSync;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.protocol.StageSettlementCodec;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.util.SlotKey;
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageEntryResourceTxn;

public final class L123DungeonAndAuctionBoundaryContractTest {
  private static final int OP_STAGE_CLEAR = 0x3BBF;
  private static final int OP_STAGE_REWARD = 0x1B1D;
  private static final int OP_AUCTION_REGISTER = 0x7373;
  private static final int OP_AUCTION_BUY = 0x3356;
  private static final long FULL_LISTING_OFFSET = 1_000_000_000L;
  private static final long NOW_SEC = 1_800_000_000L;
  private static final String STAGE_ID = "L123ContractStage01";
  private static final String BOSS_SECTOR = "Sector02";
  private static final String EQUIP_ITEM = "Equip_Blade_L123";
  private static final String MAT_ITEM = "Material_Ore_L123";

  private L123DungeonAndAuctionBoundaryContractTest() {}

  public static void main(String[] args) throws Exception {
    long startNanos = System.nanoTime();
    verifyPhase4DungeonClearCardDrawAndFatigueContracts();
    verifyPhase7AuctionEscrowTaxBiddingAndLegacyContracts();
    long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
    System.out.printf("PASS L123DungeonAndAuctionBoundaryContractTest elapsedMs=%d%n", elapsedMs);
  }

  private static void verifyPhase4DungeonClearCardDrawAndFatigueContracts() throws Exception {
    Path root = Files.createTempDirectory("l123-p4-");
    Path res = root.resolve("res");
    Path dbPath = root.resolve("p4.db");
    EmbeddedChannel channel = new EmbeddedChannel();
    SoloBalance solo = new SoloBalance(true, 0, 0, 0, 1, 150, 0);
    GameContext ctx = null;
    try {
      writeMinimalResources(res);
      Database db = new Database(dbPath.toString(), solo);
      seedPhase4Db(db);
      NpcClassifier.bindSources(res.toString(), db);
      WaveSpawner.bindResourceRoot(res.toString());
      ctx = constructContext(buildConfig(dbPath, res.toString(), solo), db);
      StageSettlementSync sync = new StageSettlementSync(ctx);
      GameHandler handler = new GameHandler(ctx);
      Session session = createBossSession(ctx, channel, 1L);

      verifyCrossProtocolIdempotency(sync, handler, session, channel, db);
      verifyUnclaimedRestartBoundary(sync, ctx, session, channel, db);
      verifySoloFatigueEnforcementDivergence(ctx, db, dbPath);
    } finally {
      channel.finishAndReleaseAll();
      if (ctx != null) {
        ctx.close();
      }
      deleteRecursively(root);
    }
  }

  private static void verifyCrossProtocolIdempotency(
      StageSettlementSync sync, GameHandler handler, Session session, EmbeddedChannel channel,
      Database db) throws Exception {
    byte[] clearBody = new PacketWriter().f32(12.5F).toByteArray();
    byte[] card0Body = new PacketWriter().u32(0).toByteArray();

    // 方向 1：先翻牌 0x1B1D，再通关 0x3BBF，最后重放两边 -> 均不得重复发奖。
    String run1 = "l123-run-card-first";
    session.dungeonRunId(run1);
    long gold0 = scalar(db, "SELECT gold FROM game_character WHERE id=1");
    long exp0 = scalar(db, "SELECT exp FROM game_character WHERE id=1");
    sync.open(session);
    drainOpcodes(channel);
    handler.onPacket(session, new Packet(OP_STAGE_REWARD, card0Body));
    require(drainOpcodes(channel).contains(StageSettlementCodec.REWARD),
        "0x1B1D first claim must emit REWARD packet");
    long goldAfterCard = scalar(db, "SELECT gold FROM game_character WHERE id=1");
    long expAfterCard = scalar(db, "SELECT exp FROM game_character WHERE id=1");
    require(goldAfterCard == gold0 + 125L, "card-first gold expected +125, got " + (goldAfterCard - gold0));
    require(expAfterCard == exp0 + 200L, "card-first exp expected +200, got " + (expAfterCard - exp0));

    handler.onPacket(session, new Packet(OP_STAGE_CLEAR, clearBody));
    handler.onPacket(session, new Packet(OP_STAGE_CLEAR, clearBody));
    drainOpcodes(channel);
    handler.onPacket(session, new Packet(OP_STAGE_REWARD, card0Body));
    require(drainOpcodes(channel).contains(StageSettlementCodec.REWARD),
        "0x1B1D replay must re-emit saved REWARD receipt");
    require(scalar(db, "SELECT gold FROM game_character WHERE id=1") == goldAfterCard,
        "0x3BBF or replay after 0x1B1D must not double-grant gold");
    require(scalar(db, "SELECT exp FROM game_character WHERE id=1") == expAfterCard,
        "0x3BBF or replay after 0x1B1D must not double-grant exp");
    require(scalar(db, "SELECT clear_gold + clear_exp FROM stage_clear_commit WHERE run_id=?", run1) == 0L,
        "0x3BBF after card claim must record 0 clear rewards");

    // 方向 2：先通关 0x3BBF，再翻牌 0x1B1D -> 翻牌仅发卡奖 25 金币，不重复发通关 100 金币 / 200 经验。
    String run2 = "l123-run-clear-first";
    session.dungeonRunId(run2);
    sync.open(session);
    drainOpcodes(channel);
    handler.onPacket(session, new Packet(OP_STAGE_CLEAR, clearBody));
    require(scalar(db, "SELECT gold FROM game_character WHERE id=1") == goldAfterCard + 100L,
        "clear-first 0x3BBF must grant 100 clear gold");
    require(scalar(db, "SELECT exp FROM game_character WHERE id=1") == expAfterCard + 200L,
        "clear-first 0x3BBF must grant 200 clear exp");

    handler.onPacket(session, new Packet(OP_STAGE_REWARD, card0Body));
    handler.onPacket(session, new Packet(OP_STAGE_REWARD, card0Body));
    require(scalar(db, "SELECT gold FROM game_character WHERE id=1") == goldAfterCard + 125L,
        "0x1B1D after 0x3BBF must only add 25 card gold");
    require(scalar(db, "SELECT exp FROM game_character WHERE id=1") == expAfterCard + 200L,
        "0x1B1D after 0x3BBF must not re-grant 200 clear exp");
  }

  private static void verifyUnclaimedRestartBoundary(
      StageSettlementSync sync, GameContext ctx, Session session, EmbeddedChannel channel,
      Database db) throws Exception {
    String run3 = "l123-run-unclaimed-restart";
    session.dungeonRunId(run3);
    sync.open(session);
    drainOpcodes(channel);
    require(scalar(db, "SELECT count(*) FROM stage_settlement_run WHERE run_id=? AND claimed_at IS NULL", run3) == 1L,
        "unclaimed settlement run must be persisted in SQLite");

    // 哨兵：断线/重启后新会话缺少内存 dungeonRunId，StageSettlementSync.claim 静默返回，无补领通道。
    EmbeddedChannel reconnectChannel = new EmbeddedChannel();
    try {
      Session restarted = createBossSession(ctx, reconnectChannel, 1L);
      restarted.dungeonRunId(null);
      long goldBefore = scalar(db, "SELECT gold FROM game_character WHERE id=1");
      sync.claim(restarted, new PacketWriter().u32(0).toByteArray());
      require(drainOpcodes(reconnectChannel).isEmpty(),
          "sentinel: claim with null dungeonRunId emits no REWARD packet");
      require(scalar(db, "SELECT gold FROM game_character WHERE id=1") == goldBefore,
          "sentinel: unclaimed run cannot be claimed after restart");
      require(scalar(db, "SELECT count(*) FROM stage_settlement_run WHERE run_id=? AND claimed_at IS NULL", run3) == 1L,
          "sentinel: stage_settlement_run remains unclaimed without recovery mail");
    } finally {
      reconnectChannel.finishAndReleaseAll();
    }
  }

  private static void verifySoloFatigueEnforcementDivergence(
      GameContext ctx, Database soloDb, Path dbPath) throws Exception {
    String prev = System.getProperty("jfzr.dungeon.enforceFatigueInSolo");
    System.setProperty("jfzr.dungeon.enforceFatigueInSolo", "true");
    try {
      StageInfoDao stageInfos = ctx.stageInfos();
      require(StageEntryResourceTxn.enforceFatigueInSolo(stageInfos),
          "enforceFatigueInSolo must be true when system property is set");
      LocalDate today = LocalDate.of(2026, 12, 30);
      VipEffectsDao.Active noVip = new VipEffectsDao.Active(0, "", false, Map.of());
      var req = new StageEntryResourceTxn.Request(
          1L, STAGE_ID, "NORMAL", "Ep01Village01", null, today, 10, noVip, 0, null,
          ctx.config().effectiveResourceRoot(), null,
          new ParallelMazeRules.EntryCheck(true, null, null, 0, 0, false));
      var outcome = StageEntryResourceTxn.execute(soloDb, stageInfos, req);
      require(outcome != null, "fatigue deduction transaction must commit");
      require(scalar(soloDb, "SELECT base_spent FROM character_fatigue WHERE character_id=1") == 10L,
          "character_fatigue.base_spent must be deducted to 10 in SQLite");

      // 哨兵：SessionValuesDao.readFatigue 在 solo.enabled()=true 下无条件将 baseSpent 归零。
      SessionValuesDao.Fatigue soloView = new SessionValuesDao(soloDb).fatigue(1L, noVip, today);
      require(soloView.spent() == 0 && soloView.base() == 100 && soloView.baseMax() == 100,
          "sentinel: solo SessionValuesDao.readFatigue zeros spent despite DB base_spent=10, got " + soloView);

      // 对照：关闭 solo 后同一库读取到真实已消耗 10 点疲劳。
      try (Database nonSoloDb = new Database(dbPath.toString(), new SoloBalance(false, 0, 0, 0, 1, 150, 0))) {
        SessionValuesDao.Fatigue realView = new SessionValuesDao(nonSoloDb).fatigue(1L, noVip, today);
        require(realView.spent() == 10 && realView.base() == 90 && realView.baseMax() == 100,
            "non-solo SessionValuesDao.readFatigue must report spent=10 base=90, got " + realView);
      }
    } finally {
      restoreProperty("jfzr.dungeon.enforceFatigueInSolo", prev);
    }
  }

  private static void verifyPhase7AuctionEscrowTaxBiddingAndLegacyContracts() throws Exception {
    Path root = Files.createTempDirectory("l123-p7-");
    Path dbPath = root.resolve("p7.db");
    String prevLegacy = System.getProperty("jfzr.ledger.legacyFallback");
    String prevEnabled = System.getProperty("jfzr.p9.auction.enabled");
    String prevFee = System.getProperty("jfzr.p9.auction.feeBps");
    System.setProperty("jfzr.ledger.legacyFallback", "false");
    System.setProperty("jfzr.p9.auction.enabled", "true");
    System.setProperty("jfzr.p9.auction.feeBps", "500");
    try {
      verifyOnlineBidUnwiredSentinel();
      try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
        seedPhase7Db(db);
        verifyFullItemAuctionTaxSameAccountAndRestart(db, dbPath, root);
      }
      try (Database reopened = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
        verifyColdRestartFullItemState(reopened);
        verifyUnifiedMaterialEscrowTaxAndSameAccount(reopened, root);
      }
      try (Database reopened2 = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
        verifyColdRestartMaterialState(reopened2);
        verifyExpirySettlementAndServiceLayerBidding(reopened2, root);
        verifyLegacyFallbackZeroTaxAndMissedExpirySentinel(reopened2, root);
      }
    } finally {
      restoreProperty("jfzr.ledger.legacyFallback", prevLegacy);
      restoreProperty("jfzr.p9.auction.enabled", prevEnabled);
      restoreProperty("jfzr.p9.auction.feeBps", prevFee);
      deleteRecursively(root);
    }
  }

  private static void verifyOnlineBidUnwiredSentinel() {
    boolean hasBidOpcode = Phase9Wire.shapes().stream()
        .anyMatch(shape -> "Market".equals(shape.system())
            && shape.name().toLowerCase(java.util.Locale.ROOT).contains("bid"));
    require(!hasBidOpcode, "sentinel: Phase9Wire has no online C2S bid opcode for placeBid");
  }

  private static void verifyFullItemAuctionTaxSameAccountAndRestart(
      Database db, Path dbPath, Path root) throws Exception {
    Clock clock = Clock.fixed(Instant.ofEpochSecond(NOW_SEC), ZoneOffset.UTC);
    Phase9Endgame sellerA = new Phase9Endgame(db, 1L, root.toString(), clock, null);
    Phase9Endgame altA = new Phase9Endgame(db, 4L, root.toString(), clock, null);
    Phase9Endgame buyerB = new Phase9Endgame(db, 2L, root.toString(), clock, null);

    require(dispatchMarket(sellerA, OP_AUCTION_REGISTER, "blade", 0, 0, 10_000L, 0, 1) == 0,
        "0x7373 full equipment listing must succeed");
    long listingId = scalar(db, "SELECT listing_id FROM auction_listings WHERE seller_id=1 AND status='ACTIVE'");
    require(scalar(db, "SELECT start_bid FROM auction_listings WHERE listing_id=?", listingId) == 0L,
        "sentinel: 0x7373 fixes start_bid=0 (buyout-only online)");

    long displayedId = -FULL_LISTING_OFFSET - listingId;
    require(dispatchMarket(altA, OP_AUCTION_BUY, displayedId, 1) != 0,
        "same-account alt buyout via 0x3356 must be 100% blocked");
    require(scalar(db, "SELECT count(*) FROM auction_listings WHERE listing_id=? AND status='ACTIVE'", listingId) == 1L,
        "blocked same-account buyout must keep listing ACTIVE");

    require(dispatchMarket(buyerB, OP_AUCTION_BUY, displayedId, 1) == 0,
        "cross-account buyout via 0x3356 must succeed");
    long expectedFee = Phase9Auction.calculateFee(10_000L, 500);
    require(expectedFee == 500L, "5% fee on 10_000 must be exactly 500");
    require(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 1_000_000L + 9_500L,
        "seller A must receive gross - fee (9500)");
    require(scalar(db, "SELECT gold FROM game_character WHERE id=2") == 1_000_000L - 10_000L,
        "buyer B must pay gross (10000)");
    require(scalar(db, "SELECT fee_amount FROM auction_fee_ledger WHERE listing_id=?", listingId) == 500L,
        "auction_fee_ledger must record exact 500 fee");
    require(scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=2 AND item_serial=81001") == 1L,
        "equipment UID 81001 must arrive directly in buyer B inventory");
  }

  private static void verifyColdRestartFullItemState(Database db) throws Exception {
    require(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 1_009_500L,
        "cold restart: seller A gold persisted");
    require(scalar(db, "SELECT gold FROM game_character WHERE id=2") == 990_000L,
        "cold restart: buyer B gold persisted");
    require(scalar(db, "SELECT sum(fee_amount) FROM auction_fee_ledger") == 500L,
        "cold restart: auction_fee_ledger persisted");
    require(scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=2 AND item_serial=81001") == 1L,
        "cold restart: buyer B equipment persisted");
  }

  private static void verifyUnifiedMaterialEscrowTaxAndSameAccount(Database db, Path root) throws Exception {
    Clock clock = Clock.fixed(Instant.ofEpochSecond(NOW_SEC), ZoneOffset.UTC);
    Phase9Endgame sellerA = new Phase9Endgame(db, 1L, root.toString(), clock, null);
    Phase9Endgame altA = new Phase9Endgame(db, 4L, root.toString(), clock, null);
    Phase9Endgame buyerB = new Phase9Endgame(db, 2L, root.toString(), clock, null);

    require(dispatchMarket(sellerA, OP_AUCTION_REGISTER, "mat", 3, 0, 1_000L, 0, 2) == 0,
        "0x7373 unified material listing must succeed");
    long oid = scalar(db, "SELECT oid FROM p9_trades WHERE owner=1 AND qty=2");
    require(scalar(db, "SELECT count(*) FROM economy_auction_escrow WHERE oid=?", oid) == 1L,
        "unified material listing must create economy_auction_escrow row");
    require(dispatchMarket(altA, OP_AUCTION_BUY, -oid, 2) != 0,
        "same-account material buyout must be 100% blocked under unified ledger");
    require(dispatchMarket(buyerB, OP_AUCTION_BUY, -oid, 2) == 0,
        "cross-account material buyout must succeed");
    require(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 1_009_500L + 1_900L,
        "seller A must receive 1900 net for 2000 gross material sale");
    require(scalar(db, "SELECT gold FROM game_character WHERE id=2") == 990_000L - 2_000L,
        "buyer B must pay 2000 gross");
    require(scalar(db, "SELECT balance FROM economy_system_account WHERE account='system:auction_fee' AND asset='GOLD'") == 100L,
        "system:auction_fee must record exact 100 (5% of 2000)");
  }

  private static void verifyColdRestartMaterialState(Database db) throws Exception {
    require(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 1_011_400L,
        "cold restart: seller A post-material gold consistent");
    require(scalar(db, "SELECT gold FROM game_character WHERE id=2") == 988_000L,
        "cold restart: buyer B post-material gold consistent");
    require(scalar(db, "SELECT balance FROM economy_system_account WHERE account='system:auction_fee' AND asset='GOLD'") == 100L,
        "cold restart: system:auction_fee balance consistent");
    require(scalar(db, "SELECT sum(stack_count) FROM character_inventory WHERE character_id=2 AND item_id=?", MAT_ITEM) == 2L,
        "cold restart: buyer B material stack consistent");
  }

  private static void verifyExpirySettlementAndServiceLayerBidding(Database db, Path root) throws Exception {
    Clock clock = Clock.fixed(Instant.ofEpochSecond(NOW_SEC), ZoneOffset.UTC);
    Phase9Endgame sellerA = new Phase9Endgame(db, 1L, root.toString(), clock, null);

    // 1) 未出价装备 + 托管材料同时到期 -> 100% 退回卖家邮件，重放幂等。
    var unbidEquip = Phase9Auction.listItem(db, 1L, 0, 1, 1, 5_000L, 1_000L, 1, NOW_SEC);
    require(dispatchMarket(sellerA, OP_AUCTION_REGISTER, "matExp", 3, 1, 500L, 0, 1) == 0,
        "escrowed material listing for expiry test must succeed");
    var expReport = Phase9Auction.settleExpiredListings(db, NOW_SEC + 90_000L);
    require(expReport.expiredReturned() == 2 && expReport.wonSettled() == 0 && expReport.totalFees() == 0L,
        "both unbid equipment and escrowed material must be returned on expiry, got " + expReport);
    require("EXPIRED".equals(Phase9Auction.getListing(db, unbidEquip.listingId()).status()),
        "unbid equipment status must be EXPIRED");
    require(scalar(db, "SELECT count(*) FROM track2_mail WHERE owner=1 AND claimed=0") == 2L,
        "seller A must receive 2 expiry return mails");
    require(Phase9Auction.settleExpiredListings(db, NOW_SEC + 90_000L).equals(new Phase9Auction.ExpiryReport(0, 0, 0L)),
        "replayed expiry settlement must be idempotent");

    // 2) 服务层竞拍契约：同账号拦截 -> B 出价 -> C 加价退还 B -> 到期 5% 税费成交且总金币守恒。
    var bidListing = Phase9Auction.listItem(db, 1L, 0, 2, 1, 10_000L, 1_000L, 1, NOW_SEC);
    expectSameAccountBlocked(() -> Phase9Auction.placeBid(db, 4L, bidListing.listingId(), 1_500L, NOW_SEC + 10L));
    long goldBeforeBid = totalGoldAssets(db);
    long bobBefore = scalar(db, "SELECT gold FROM game_character WHERE id=2");
    long carolBefore = scalar(db, "SELECT gold FROM game_character WHERE id=3");
    Phase9Auction.placeBid(db, 2L, bidListing.listingId(), 2_000L, NOW_SEC + 20L);
    require(scalar(db, "SELECT gold FROM game_character WHERE id=2") == bobBefore - 2_000L,
        "bidder B gold must be reserved");
    var outbid = Phase9Auction.placeBid(db, 3L, bidListing.listingId(), 4_000L, NOW_SEC + 30L);
    require(outbid.currentBidderId() == 3L && outbid.currentBid() == 4_000L, "bidder C must lead at 4000");
    require(scalar(db, "SELECT gold FROM game_character WHERE id=2") == bobBefore,
        "outbid bidder B must be refunded 100%");
    require(scalar(db, "SELECT gold FROM game_character WHERE id=3") == carolBefore - 4_000L,
        "bidder C gold must be reserved");

    var wonReport = Phase9Auction.settleExpiredListings(db, NOW_SEC + 90_000L);
    require(wonReport.wonSettled() == 1 && wonReport.expiredReturned() == 0 && wonReport.totalFees() == 200L,
        "winning bid 4000 must settle with exact 5% fee 200, got " + wonReport);
    require(scalar(db, "SELECT fee_amount FROM auction_fee_ledger WHERE listing_id=?", bidListing.listingId()) == 200L,
        "auction_fee_ledger must record 200 fee for won bid");
    require(scalar(db, "SELECT gold FROM track2_mail WHERE owner=1 AND gold=3800 AND claimed=0") == 3_800L,
        "seller A must receive 3800 net proceeds mail");
    require(totalGoldAssets(db) == goldBeforeBid, "total gold across wallets, mail, and fees must be conserved");
  }

  private static void verifyLegacyFallbackZeroTaxAndMissedExpirySentinel(Database db, Path root) throws Exception {
    System.setProperty("jfzr.ledger.legacyFallback", "true");
    Clock clock = Clock.fixed(Instant.ofEpochSecond(NOW_SEC), ZoneOffset.UTC);
    Phase9Endgame sellerA = new Phase9Endgame(db, 1L, root.toString(), clock, null);
    Phase9Endgame altA = new Phase9Endgame(db, 4L, root.toString(), clock, null);

    long sellerGoldBefore = scalar(db, "SELECT gold FROM game_character WHERE id=1");
    long feeLedgerBefore = scalar(db, "SELECT coalesce(sum(fee_amount),0) FROM auction_fee_ledger");
    long sysFeeBefore = scalar(db, "SELECT coalesce(sum(balance),0) FROM economy_system_account WHERE account='system:auction_fee'");

    require(dispatchMarket(sellerA, OP_AUCTION_REGISTER, "legacyMat", 3, 2, 1_000L, 0, 2) == 0,
        "legacy fallback 0x7373 material listing must succeed");
    long legacyOid = scalar(db, "SELECT max(oid) FROM p9_trades WHERE owner=1");
    require(scalar(db, "SELECT count(*) FROM economy_auction_escrow WHERE oid=?", legacyOid) == 0L,
        "sentinel: legacy fallback writes pure p9_trades without economy_auction_escrow");

    // 哨兵：旧路径 settleLegacyBuy 不拦截同账号且零税。
    require(dispatchMarket(altA, OP_AUCTION_BUY, -legacyOid, 1) == 0,
        "sentinel: legacy settleLegacyBuy does not block same-account alt");
    require(scalar(db, "SELECT gold FROM game_character WHERE id=1") == sellerGoldBefore + 1_000L,
        "sentinel: legacy settleLegacyBuy pays 100% gross with 0% tax");
    require(scalar(db, "SELECT coalesce(sum(fee_amount),0) FROM auction_fee_ledger") == feeLedgerBefore
            && scalar(db, "SELECT coalesce(sum(balance),0) FROM economy_system_account WHERE account='system:auction_fee'") == sysFeeBefore,
        "sentinel: legacy settleLegacyBuy records zero auction fee");

    // 哨兵：剩余 1 个纯 p9_trades 挂单过期后，AuctionEscrow.expireListings 联查托管表会漏扫返回 0。
    int expired = AuctionEscrow.expireListings(db, NOW_SEC + 90_000L, 100);
    require(expired == 0, "sentinel: AuctionEscrow.expireListings misses pure p9_trades rows");
    require(scalar(db, "SELECT qty FROM p9_trades WHERE oid=?", legacyOid) == 1L,
        "sentinel: expired pure p9_trades listing remains unreturned");
  }

  private static int dispatchMarket(Phase9Endgame actor, int opcode, Object... args) throws Exception {
    var shape = Phase9Wire.shapes().stream().filter(s -> s.opcode() == opcode).findFirst().orElseThrow();
    byte[] payload = Phase9Wire.encode(new Phase9Wire.Request(shape, List.of(args)));
    Packet reply = Phase9GameplayRouter.dispatch(actor, signed(opcode, payload), null, 1, System.nanoTime());
    require(reply != null && reply.opcode() == shape.response(), "unexpected P9 market reply");
    return reply.body()[0];
  }

  private static Packet signed(int opcode, byte[] body) {
    byte[] wire = Arrays.copyOf(body, body.length + 3);
    byte[] frame = new PacketWriter().u16(FrameCodec.HEADER_LEN + wire.length)
        .u16(FrameCodec.HASH_NETSTREAM).u16(opcode).bytes(body).u8(0).toByteArray();
    int crc = 0;
    for (byte b : frame) {
      crc ^= (b & 255) << 8;
      for (int i = 0; i < 8; i++) {
        crc = (crc << 1 ^ ((crc & 32768) == 0 ? 0 : 0x8005)) & 65535;
      }
    }
    wire[wire.length - 2] = (byte) (crc >>> 8);
    wire[wire.length - 1] = (byte) crc;
    return new Packet(opcode, wire);
  }

  private static long totalGoldAssets(Database db) throws Exception {
    return scalar(db, "SELECT coalesce(sum(gold),0) FROM game_character")
        + scalar(db, "SELECT coalesce(sum(gold),0) FROM track2_mail WHERE claimed=0 AND deleted=0")
        + scalar(db, "SELECT coalesce(sum(fee_amount),0) FROM auction_fee_ledger");
  }

  private static void expectSameAccountBlocked(ThrowingAction action) throws Exception {
    try {
      action.run();
      throw new AssertionError("expected SameAccountTradeException");
    } catch (P12MarketAudit.SameAccountTradeException expected) {
      require(expected.sellerId() == 1L && expected.buyerId() == 4L, "unexpected same-account block ids");
    }
  }

  private static Session createBossSession(GameContext ctx, EmbeddedChannel channel, long charId) throws Exception {
    Session session = new Session("l123-session-" + charId, channel, Stage.GAME);
    session.account("l123User");
    session.accountId(1L);
    ctx.sessions().claimAccountOwnership(session);
    session.playerSerial(1001);
    session.selectCharacter(ctx.characters().findById(charId));
    session.villageEntry(false);
    session.currentStage(STAGE_ID);
    session.combatSector(BOSS_SECTOR);
    session.combatBossSector(true);
    session.dungeonDifficulty(1);
    session.dungeonRunStartedAtMillis(System.currentTimeMillis() - 3_000L);
    markBossSettlementDone(session.stageRoom().combat(), channel);
    return session;
  }

  private static void markBossSettlementDone(StageCombatState combat, EmbeddedChannel channel) {
    channel.eventLoop().execute(() -> {
      try {
        combat.setBossSerial(9901);
        Field field = StageCombatState.class.getDeclaredField("settlement");
        field.setAccessible(true);
        Object settlement = field.get(combat);
        var markDead = settlement.getClass().getDeclaredMethod("markDead", int.class);
        markDead.setAccessible(true);
        markDead.invoke(settlement, 9901);
        var publish = settlement.getClass().getDeclaredMethod("publish");
        publish.setAccessible(true);
        publish.invoke(settlement);
      } catch (Exception failure) {
        throw new AssertionError("failed to mark boss settlement done", failure);
      }
    });
    channel.runPendingTasks();
  }

  private static void seedPhase4Db(Database db) throws Exception {
    db.applySchema();
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      StageSettlementMigration.createSettlementTables(s);
      for (String sql : List.of(
          "ALTER TABLE account ADD COLUMN bound_cash_point INTEGER NOT NULL DEFAULT 0",
          "ALTER TABLE game_character ADD COLUMN revive_stone INTEGER NOT NULL DEFAULT 0",
          "ALTER TABLE game_character ADD COLUMN revive_stone_daily INTEGER NOT NULL DEFAULT 0",
          "ALTER TABLE game_character ADD COLUMN revive_daily_date TEXT",
          "ALTER TABLE game_character ADD COLUMN revive_stone_pccafe INTEGER NOT NULL DEFAULT 0",
          "ALTER TABLE game_character ADD COLUMN daily_time TEXT",
          "ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT",
          "CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER PRIMARY KEY, vip_point INTEGER DEFAULT 0, membership_expire TEXT)",
          "CREATE TABLE IF NOT EXISTS fatigue_rule(id INTEGER PRIMARY KEY CHECK(id=1), base_max INTEGER NOT NULL, source TEXT NOT NULL)",
          "CREATE TABLE IF NOT EXISTS character_fatigue(character_id INTEGER PRIMARY KEY, business_day TEXT NOT NULL, base_spent INTEGER NOT NULL DEFAULT 0, membership_spent INTEGER NOT NULL DEFAULT 0)",
          "CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT, StartingSectorId TEXT, StartingPosition TEXT, StartingRectangle TEXT, ClearExp TEXT, ClearGold TEXT, Level TEXT, RecommandLevel TEXT, IsStageLevelByPlayer TEXT, RandomSector_Enable TEXT, MaxDailyPlayCount TEXT, MinimumLevelToGetLicense TEXT, OpenAllDifficultiesByLevelUp TEXT, EnterLevelRange TEXT, StageClearRewardRule_Id TEXT, StageClearRewardRule_EquipableItemLevelRange TEXT, StageClearRewardRule_VipAdditionalRewardId TEXT, LinkedStageId TEXT, QuickServiceNpcPosition TEXT)",
          "CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, SectorCenterPosition TEXT, SectorPath TEXT, IsBossSector TEXT, OverrideQuickServiceNpcPosition TEXT)",
          "CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)",
          "CREATE TABLE IF NOT EXISTS stage_difficulty_enum(name TEXT PRIMARY KEY, wire_value INTEGER, evidence TEXT)",
          "CREATE TABLE IF NOT EXISTS stage_difficulty_rule(stage_id TEXT, difficulty TEXT, PRIMARY KEY(stage_id, difficulty))",
          "CREATE TABLE IF NOT EXISTS character_stage_license(character_id INTEGER, stage_id TEXT, difficulty TEXT, oid INTEGER, license_type INTEGER, source TEXT, PRIMARY KEY(character_id, stage_id, difficulty))",
          "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT)",
          "CREATE TABLE IF NOT EXISTS stage_default_license(class_code TEXT, stage_id TEXT, difficulty TEXT, source TEXT)",
          "CREATE TABLE IF NOT EXISTS quest_stage_license_reward(stage_id TEXT, difficulty TEXT, quest_id TEXT, event TEXT)",
          "CREATE TABLE IF NOT EXISTS character_quest_history(character_id INTEGER, quest_id TEXT)",
          "CREATE TABLE IF NOT EXISTS character_quest(character_id INTEGER, quest_id TEXT, state TEXT, PRIMARY KEY(character_id, quest_id))",
          "CREATE TABLE IF NOT EXISTS character_stage_clear(character_id INTEGER NOT NULL, run_id TEXT NOT NULL, stage_id TEXT NOT NULL, difficulty TEXT NOT NULL, next_difficulty TEXT, cleared_at TEXT DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY(character_id, run_id))",
          "CREATE TABLE IF NOT EXISTS StageRewardGoldElement(row_id INTEGER PRIMARY KEY, StageLevel INTEGER, ClearRank TEXT, GoldRange TEXT)",
          "CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT PRIMARY KEY, tab_value INTEGER NOT NULL, scope TEXT NOT NULL)",
          "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, MaxStackCount INTEGER, MaxPossessionLimit INTEGER, Grade TEXT, EquipInfo_MaxDurability REAL, ItemLevel INTEGER DEFAULT 1, EquipInfo_EquipPart TEXT DEFAULT '', src_file TEXT DEFAULT '', EquipInfo_Status_key TEXT DEFAULT '', EquipInfo_Status_value TEXT DEFAULT '')",
          "CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY, attack_power REAL DEFAULT 0)",
          "CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INTEGER NOT NULL,kind TEXT NOT NULL CHECK(kind IN ('STATUS','BASE','ENHANCE')),status_key TEXT NOT NULL,value REAL NOT NULL,source TEXT NOT NULL,PRIMARY KEY(instance_id,kind,status_key))",
          "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0, item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0, grade TEXT DEFAULT 'LOW', durability REAL DEFAULT 100, stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0, created_at TEXT DEFAULT CURRENT_TIMESTAMP, option_choice TEXT, expire_time TEXT, tab INTEGER NOT NULL DEFAULT 0)",
          "CREATE TABLE IF NOT EXISTS character_exp_event(character_id INTEGER NOT NULL, event_key TEXT NOT NULL, amount INTEGER NOT NULL, base_amount INTEGER NOT NULL DEFAULT 0, multiplier REAL NOT NULL DEFAULT 1.0, source TEXT NOT NULL, old_level INTEGER NOT NULL DEFAULT 1, new_level INTEGER NOT NULL DEFAULT 1, old_exp INTEGER NOT NULL DEFAULT 0, new_exp INTEGER NOT NULL DEFAULT 0, old_sp INTEGER NOT NULL DEFAULT 0, new_sp INTEGER NOT NULL DEFAULT 0, created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY(character_id, event_key))",
          "CREATE TABLE IF NOT EXISTS character_exp_curve(level INTEGER PRIMARY KEY, required_exp INTEGER NOT NULL)",
          "CREATE TABLE IF NOT EXISTS character_progression(character_id INTEGER PRIMARY KEY, skill_points INTEGER NOT NULL CHECK(skill_points>=0), updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)",
          "CREATE TABLE IF NOT EXISTS StageDifficultySettingInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageClearBonus_ExpBonusRate TEXT, StageClearBonus_GoldBonusRate TEXT)",
          "CREATE TABLE IF NOT EXISTS skill_level_growth_rule(skill_id TEXT PRIMARY KEY, enabled INTEGER NOT NULL DEFAULT 1, source TEXT NOT NULL)",
          "CREATE TABLE IF NOT EXISTS Skill(Id TEXT, OwnerClassType TEXT, UsableClassTypeList TEXT, SkillType TEXT, SkillDetailInfo_SpToLearn TEXT, SkillDetailInfo_MinLevelToLearn INTEGER, SkillDetailInfo_LearnInterval INTEGER, SkillDetailInfo_MaxLevel INTEGER, SkillDetailInfo_AutoLearnSkillLevel INTEGER, SkillDetailInfo_LimitedLevel INTEGER)")) {
        s.execute(sql);
      }
      seedPhase4Rows(s);
    }
  }

  private static void seedPhase4Rows(Statement s) throws Exception {
    s.execute("INSERT OR IGNORE INTO gameplay_setting VALUES('default_village','Ep01Village01'),('stage_license.level_unlock','false'),('progression.max_level','150'),('progression.experience_multiplier','1')");
    s.execute("INSERT OR IGNORE INTO fatigue_rule VALUES(1,100,'test')");
    s.execute("INSERT OR IGNORE INTO character_exp_curve VALUES(10,1000),(11,2000)");
    s.execute("INSERT OR IGNORE INTO stage_difficulty_enum VALUES('NORMAL',1,'test'),('CHALLENGE',2,'test')");
    s.execute("INSERT OR IGNORE INTO StageDifficultySettingInfo VALUES(1,'NORMAL','0','0'),(2,'CHALLENGE','0','0')");
    s.execute("INSERT OR IGNORE INTO StageInfo VALUES(1,'" + STAGE_ID + "','STAGE','Sector01','(0,0)','(0,0,4,4)','200','100','10','10','false','false','0','1','false','','RuleL123','(8,12)','','','(18,0,0)')");
    s.execute("INSERT OR IGNORE INTO Sector VALUES(1,'StageInfo','1','0','" + BOSS_SECTOR + "','(20,0,0)','/Test/S2','true','')");
    s.execute("INSERT OR IGNORE INTO stage_difficulty_rule VALUES('" + STAGE_ID + "','NORMAL'),('" + STAGE_ID + "','CHALLENGE')");
    String xml = "<Reward><RandomDropInfo><DropCount value=\"1\"/><DropNothingProbability value=\"0\"/><Gold><Probability value=\"1\"/><AmountRange value=\"(25,25)\"/></Gold><Equipable><Probability value=\"0\"/></Equipable><DropInfos/></RandomDropInfo></Reward>";
    for (String rank : List.of("SS", "S", "A", "B", "C", "D")) {
      s.execute("INSERT OR IGNORE INTO stage_settlement_rule VALUES('RuleL123','NORMAL','" + rank + "','" + xml + "','test')");
    }
    s.execute("INSERT OR IGNORE INTO ClassInfo VALUES(1,'WARRIOR','1')");
    s.execute("INSERT OR IGNORE INTO inventory_tab_map VALUES('MATERIAL',2,'SHARED')");
    s.execute("INSERT OR IGNORE INTO ItemInfo(row_id,Id,InventoryTab,MaxStackCount,MaxPossessionLimit,Grade,EquipInfo_MaxDurability) VALUES(1,'" + org.jfzr.balance.EnhanceService.MATERIAL + "','MATERIAL',999,0,'COMMON',0.0)");
    s.execute("INSERT OR IGNORE INTO account(id,login,password_hash,cash_point,bound_cash_point) VALUES(1,'l123User','x',0,0)");
    s.execute("INSERT OR IGNORE INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold) VALUES(1,1,0,'HeroL123',1,10,0,1000)");
    s.execute("INSERT OR IGNORE INTO character_progression(character_id,skill_points) VALUES(1,0)");
    s.execute("INSERT OR IGNORE INTO character_progress(character_id,tutorial_done,current_village) VALUES(1,1,'Ep01Village01')");
    s.execute("INSERT OR IGNORE INTO character_stage_license VALUES(1,'" + STAGE_ID + "','NORMAL',1,0,'TEST')");
  }

  private static void seedPhase7Db(Database db) throws Exception {
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      s.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY,name TEXT,account_id INTEGER NOT NULL,gold INTEGER NOT NULL,dia INTEGER NOT NULL,level INTEGER NOT NULL DEFAULT 60,delete_at TEXT,updated_at TEXT)");
      s.execute("INSERT INTO game_character(id,name,account_id,gold,dia,level) VALUES(1,'SellerA',101,1000000,0,60),(2,'BuyerB',102,1000000,0,60),(3,'BidderC',103,1000000,0,60),(4,'SellerA_Alt',101,1000000,0,60)");
      s.execute("CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER REFERENCES game_character(id),slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,item_serial INTEGER NOT NULL,item_serial_hi INTEGER NOT NULL DEFAULT 0,item_id TEXT NOT NULL,item_row_id INTEGER,grade TEXT NOT NULL DEFAULT 'RARE',durability REAL NOT NULL DEFAULT 95.0,stack_count INTEGER NOT NULL,equipped INTEGER NOT NULL DEFAULT 0,tab INTEGER NOT NULL,enhance_level INTEGER NOT NULL DEFAULT 0,expire_time TEXT,option_choice TEXT)");
      s.execute("CREATE UNIQUE INDEX occupied_l123 ON character_inventory(character_id,tab,slot_index) WHERE equipped=0");
      s.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT NOT NULL,InventoryTab TEXT,BindType TEXT DEFAULT 'NONE',MarketCategory TEXT DEFAULT '050200',ItemLevel INTEGER DEFAULT 60,Grade TEXT DEFAULT 'RARE',MaxStackCount INTEGER DEFAULT 9999,MaxPossessionLimit INTEGER DEFAULT 29997,EquipInfo_EquipPart TEXT,EnhanceInfo_Enable TEXT)");
      s.execute("INSERT INTO ItemInfo(row_id,Id,InventoryTab,MarketCategory,EquipInfo_EquipPart) VALUES(1,'" + EQUIP_ITEM + "','EQUIPMENT_TAB','010100','MAIN_WEAPON'),(2,'" + MAT_ITEM + "','MATERIAL_TAB','050200','')");
      s.execute("CREATE TABLE track2_mail(id INTEGER PRIMARY KEY AUTOINCREMENT,owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,milestone INTEGER NOT NULL,title TEXT NOT NULL,message TEXT NOT NULL,sent_at INTEGER NOT NULL,gold INTEGER NOT NULL CHECK(gold>=0),item TEXT NOT NULL,quantity INTEGER NOT NULL CHECK(quantity>=0),is_read INTEGER NOT NULL DEFAULT 0,claimed INTEGER NOT NULL DEFAULT 0,deleted INTEGER NOT NULL DEFAULT 0,UNIQUE(owner,milestone))");
      s.execute("CREATE TABLE p4_mail_delivery(owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,source_key TEXT NOT NULL,mail_id INTEGER NOT NULL UNIQUE REFERENCES track2_mail(id) ON DELETE CASCADE,PRIMARY KEY(owner,source_key))");
      s.execute("CREATE TABLE p4_character_level(character_id INTEGER PRIMARY KEY,level INTEGER NOT NULL)");
      s.execute("CREATE TABLE p12_cash_exchange_order(order_id INTEGER PRIMARY KEY,character_id INTEGER NOT NULL,status TEXT NOT NULL,gold_amount INTEGER NOT NULL)");
    }
    Phase9Endgame.install(db);
    Phase9Auction.installSchema(db);
    insertInv(db, 1L, 0, 0, 81001L, 1L, EQUIP_ITEM, 1);
    insertInv(db, 1L, 0, 1, 81002L, 1L, EQUIP_ITEM, 1);
    insertInv(db, 1L, 0, 2, 81003L, 1L, EQUIP_ITEM, 1);
    insertInv(db, 1L, 3, 0, 82001L, 2L, MAT_ITEM, 2);
    insertInv(db, 1L, 3, 1, 82002L, 2L, MAT_ITEM, 1);
    insertInv(db, 1L, 3, 2, 82003L, 2L, MAT_ITEM, 2);
  }

  private static void insertInv(
      Database db, long charId, int tab, int slot, long uid, long rowId, String itemId, int qty)
      throws Exception {
    String sql = "INSERT INTO character_inventory(character_id,tab,slot_index,slot_key,item_serial,item_serial_hi,item_id,item_row_id,stack_count) VALUES(?,?,?,?,?,?,?,?,?)";
    try (Connection c = db.open(); PreparedStatement ps = c.prepareStatement(sql)) {
      ps.setLong(1, charId);
      ps.setInt(2, tab);
      ps.setInt(3, slot);
      ps.setInt(4, SlotKey.of(slot));
      ps.setLong(5, uid & 0xFFFFFFFFL);
      ps.setLong(6, uid >>> 32);
      ps.setString(7, itemId);
      ps.setLong(8, rowId);
      ps.setInt(9, qty);
      ps.executeUpdate();
    }
  }

  private static void writeMinimalResources(Path res) throws Exception {
    Files.createDirectories(res.resolve("Common/Database/DailyTodo"));
    Files.createDirectories(res.resolve("Common/Script/Formula"));
    Files.writeString(res.resolve("Common/Database/DailyTodo/DailyTodoInfo.xml"), "<allm><DailyTodoInfo/></allm>");
    Files.writeString(res.resolve("Common/Database/DailyTodo/DailyTodoInfo_CN.xml"), "<allm><DailyTodoInfo/></allm>");
    Files.writeString(res.resolve("Common/Script/Formula/ScoreFomula.lua"),
        "function CalculateScore(avgChainkill, avgMultikill) return avgChainkill * 10 + avgMultikill * 5 end\n");
  }

  private static ServerConfig buildConfig(Path dbPath, String resourceRoot, SoloBalance solo) {
    return new ServerConfig("127.0.0.1", 23333, 23332, 23331, dbPath.toString(), resourceRoot,
        ServerConfig.FrameMode.FRAMED, 4096, "L123World", "COMFORTABLE", "127.0.0.1", "INFO",
        false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "", solo);
  }

  private static GameContext constructContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static List<Integer> drainOpcodes(EmbeddedChannel channel) {
    channel.runPendingTasks();
    List<Integer> opcodes = new ArrayList<>();
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (msg instanceof ByteBuf buf) {
        try {
          byte[] bytes = new byte[buf.readableBytes()];
          buf.readBytes(bytes);
          for (int offset = 0; offset + 6 <= bytes.length; ) {
            int length = (bytes[offset] & 255) | ((bytes[offset + 1] & 255) << 8);
            if (length < 6 || length > bytes.length - offset) {
              break;
            }
            opcodes.add((bytes[offset + 4] & 255) | ((bytes[offset + 5] & 255) << 8));
            offset += length;
          }
        } finally {
          buf.release();
        }
      }
    }
    return opcodes;
  }

  private static long scalar(Database db, String sql, Object... params) throws Exception {
    try (Connection c = db.open(); PreparedStatement ps = c.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        ps.setObject(i + 1, params[i]);
      }
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void restoreProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  private static void require(boolean ok, String detail) {
    if (!ok) {
      throw new AssertionError("CONTRACT VIOLATION: " + detail);
    }
  }

  private static void deleteRecursively(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }
}

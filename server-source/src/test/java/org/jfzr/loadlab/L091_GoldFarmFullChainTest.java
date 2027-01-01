// 【模块职责】L091 统一全链路实弹压测套件：同次运行主线基线暴露断言与编排胶囊 50 机器人 vs 10 正常玩家全链路验收。
// 【上游入口与下游输出】直接驱动 L091_IntegratedDefenseOrchestratorGuard、TradeTransactionService、P12MarketAudit、FairPlayRiskRegistry 与 FairPlayBanStore。
// 【线程模型与不变量】固定随机种子与隔离临时 SQLite 库单线程可复现运行；结束后重置全局集中度状态与系统属性，不触碰线上存档。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行前先执行 server-source/build.py，再以 java -ea org.jfzr.loadlab.L091_GoldFarmFullChainTest 运行。

package org.jfzr.loadlab;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels.SettlementResult;
import org.jfzr.economy.TradeModels.TradeSession;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.fairplay.EconomyAndProtocolValidator;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.FairPlayRiskRegistry;
import org.jfzr.fairplay.Signal;
import org.jfzr.fairplay.telemetry.SequentialMonitor;
import org.jfzr.fairplay.telemetry.SplitCalibration;
import org.jfzr.feature.P12MarketAudit;
import org.jfzr.net.ConnectionQuota;
import org.jfzr.net.InboundRateLimiter;
import org.jfzr.redteam.guards.L091_AuctionWashTradeGuard;
import org.jfzr.redteam.guards.L091_IntegratedDefenseOrchestratorGuard;
import org.jfzr.redteam.guards.L091_SourceQuotaAndFloodGuard;
import org.jfzr.redteam.guards.L091_TradeAggregationGuard;
import org.jfzr.session.Stage;

public final class L091_GoldFarmFullChainTest {
  private static final int BOT_COUNT = 50;
  private static final int RELAY_A_COUNT = 10;
  private static final int RELAY_B_COUNT = 2;
  private static final int NORMAL_COUNT = 10;
  private static final long BOT_ID_BASE = 1001L;
  private static final long RELAY_A_ID_BASE = 2001L;
  private static final long RELAY_B_ID_BASE = 3001L;
  private static final long NORMAL_ID_BASE = 5001L;
  private static final long WAREHOUSE_ID = 9001L;
  private static final String WAREHOUSE_ACCOUNT = "acc_warehouse_01";
  private static final String STUDIO_IP = "203.0.113.50";
  private static final String HOUSEHOLD_IP = "198.51.100.10";
  private static final long BASE_EPOCH_MS = 1_767_000_000_000L;

  private static int assertions;

  private L091_GoldFarmFullChainTest() {}

  private static final class MutableClock extends Clock {
    private long millis;

    MutableClock(long startMillis) {
      this.millis = startMillis;
    }

    void advanceMillis(long delta) {
      this.millis += delta;
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return Instant.ofEpochMilli(millis);
    }

    @Override
    public long millis() {
      return millis;
    }
  }

  public static void main(String[] args) throws Exception {
    L091_AuctionWashTradeGuard.clearConcentrationState();
    try {
      verifyMainlineBaselineExposure();
      verifyOrchestratedFullChainDefense();
      verifyCrossModuleAccumulationAndRollbackSwitch();
      System.out.printf("[PASS] L091_GoldFarmFullChainTest succeeded (%d assertions).%n", assertions);
    } finally {
      System.clearProperty(L091_IntegratedDefenseOrchestratorGuard.PROP_ENABLED);
      System.clearProperty(L091_IntegratedDefenseOrchestratorGuard.PROP_ENFORCE_BAN);
      System.clearProperty(L091_IntegratedDefenseOrchestratorGuard.PROP_AUCTION_HARD_BLOCK);
      L091_AuctionWashTradeGuard.clearConcentrationState();
    }
  }

  private static void verifyMainlineBaselineExposure() throws Exception {
    int cadenceDetected = runMainlineCadenceBaseline();
    int networkConnected = runMainlineNetworkBaseline();
    int auctionHardBlocked = runMainlineAuctionBaseline();
    boolean warehouseFlagged = runMainlineTradeBaseline();

    check(cadenceDetected == 0, "baseline cadence should detect 0/50, got " + cadenceDetected);
    check(networkConnected == BOT_COUNT, "baseline quota should allow 50/50 via v4+v6-mapped, got " + networkConnected);
    check(auctionHardBlocked == 0, "baseline P12MarketAudit should hard-block 0/50, got " + auctionHardBlocked);
    check(!warehouseFlagged, "baseline trade should leave warehouse unflagged");
    System.out.printf(
        "[BASELINE] cadence_detected=%d/%d network_bypass=%d/%d auction_hard_blocked=%d/%d warehouse_flagged=%s%n",
        cadenceDetected, BOT_COUNT, networkConnected, BOT_COUNT, auctionHardBlocked, BOT_COUNT, warehouseFlagged);
  }

  private static int runMainlineCadenceBaseline() {
    Random rng = new Random(9101L);
    SplitCalibration.Trainer trainer = new SplitCalibration.Trainer("warrior");
    for (int i = 0; i < SplitCalibration.SIZE; i++) {
      double interval = Math.max(15.0, 45.0 + rng.nextGaussian() * 9.0);
      double dps = Math.max(500.0, 3200.0 + rng.nextGaussian() * 600.0);
      double goldRate = Math.max(100.0, 400.0 + rng.nextGaussian() * 80.0);
      trainer.add(new SplitCalibration.Reading(1.0 + Math.abs(rng.nextGaussian()), interval, dps, goldRate));
    }
    SplitCalibration cal = trainer.freeze();
    int detected = 0;
    for (int b = 0; b < BOT_COUNT; b++) {
      SequentialMonitor mon = new SequentialMonitor(cal);
      EconomyAndProtocolValidator econ = new EconomyAndProtocolValidator();
      long gold = 100_000L;
      long ts = BASE_EPOCH_MS;
      boolean alert = false;
      for (int r = 0; r < 30; r++) {
        ts += 45_000L;
        mon.addWindowOnly("warrior", 45.0, 3200.0, 400.0);
        Signal sig = econ.currency(ts, EconomyAndProtocolValidator.Source.LOOT, gold, 18_000L, gold + 18_000L);
        gold += 18_000L;
        if (!sig.allowedEvent()) {
          alert = true;
        }
      }
      if (mon.review() || alert) {
        detected++;
      }
    }
    return detected;
  }

  private static int runMainlineNetworkBaseline() {
    ConnectionQuota quota = new ConnectionQuota(2048, 32);
    int allowed = 0;
    long nowNanos = 1_000_000_000L;
    for (int i = 0; i < BOT_COUNT; i++) {
      String ip = i < 32 ? STUDIO_IP : "2001:db8:91::" + Integer.toHexString(i);
      if (quota.tryAcquire(Stage.GAME, ip).allowed()) {
        allowed++;
      }
      InboundRateLimiter limiter = new InboundRateLimiter(Stage.GAME);
      for (int p = 0; p < 195; p++) {
        check(limiter.tryConsumeFrame(nowNanos + p * 5_000_000L), "per-connection 195pps should pass mainline limiter");
      }
    }
    return allowed;
  }

  private static int runMainlineAuctionBaseline() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l091-base-auc-");
    try (Database db = new Database(dir.resolve("base_auc.db").toString(), SoloBalance.VANILLA);
        Connection conn = db.open()) {
      P12MarketAudit.ensureAuditSchema(conn);
      long ts = BASE_EPOCH_MS / 1000L;
      for (int i = 0; i < 10; i++) {
        P12MarketAudit.auditAuctionDealPrice(
            conn, "AUCTION", 100L + i, NORMAL_ID_BASE, NORMAL_ID_BASE + 1, "Equip_White_Warm_01", 1_000L, 1, ts + i, true);
      }
      int blocked = 0;
      for (int i = 0; i < BOT_COUNT; i++) {
        try {
          P12MarketAudit.auditAuctionDealPrice(
              conn, "AUCTION", 500L + i, BOT_ID_BASE + i, WAREHOUSE_ID, "Equip_White_Warm_01", 500_000L, 1, ts + 100 + i, true);
        } catch (P12MarketAudit.AbnormalPriceBlockedException ex) {
          blocked++;
        }
      }
      return blocked;
    }
  }

  private static boolean runMainlineTradeBaseline() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l091-base-trd-");
    try (Database db = new Database(dir.resolve("base_trd.db").toString(), SoloBalance.VANILLA)) {
      initUnifiedSchema(db);
      MutableClock clock = new MutableClock(BASE_EPOCH_MS);
      TradeTransactionService tradeService = new TradeTransactionService(db, clock, 0L);
      long goldBefore = queryLong(db, "SELECT COALESCE(SUM(gold),0) FROM game_character");
      executeStudioTradeChain(tradeService, null, clock);
      long goldAfter = queryLong(db, "SELECT COALESCE(SUM(gold),0) FROM game_character");
      check(goldBefore == goldAfter, "baseline trade gold conservation mismatch");
      return FairPlayRiskRegistry.size(db) > 0
          || FairPlayBanStore.isBanned(db, WAREHOUSE_ACCOUNT, WAREHOUSE_ID, null);
    }
  }

  private static void verifyOrchestratedFullChainDefense() throws Exception {
    L091_AuctionWashTradeGuard.clearConcentrationState();
    Path dir = Files.createTempDirectory("jfzr-l091-fullchain-");
    try (Database db = new Database(dir.resolve("fullchain.db").toString(), SoloBalance.VANILLA)) {
      initUnifiedSchema(db);
      MutableClock clock = new MutableClock(BASE_EPOCH_MS);
      AtomicLong nanos = new AtomicLong(1_000_000_000L);
      var orchestrator =
          new L091_IntegratedDefenseOrchestratorGuard(
              db,
              FairPlayEnforcementEngine.Policy.standard(),
              L091_IntegratedDefenseOrchestratorGuard.Config.standard(),
              clock::millis,
              nanos::get);
      TradeTransactionService tradeService = new TradeTransactionService(db, clock, 0L);

      long initialTotalGold = totalEconomyGold(db);
      long initialTotalDia = queryLong(db, "SELECT COALESCE(SUM(dia),0) FROM game_character");

      Set<Long> detectedBots = new HashSet<>();
      int netBlocked = runOrchestratedNetworkPhase(orchestrator, detectedBots);
      int cadenceFlagged = runOrchestratedCadencePhase(orchestrator, clock, detectedBots);
      int auctionBlocked = runOrchestratedAuctionPhase(db, orchestrator, clock, detectedBots);
      long diaFees = runOrchestratedTradePhase(tradeService, orchestrator, clock, detectedBots);

      verifyFullChainMetrics(
          db, orchestrator, clock, detectedBots, netBlocked, cadenceFlagged, auctionBlocked,
          initialTotalGold, initialTotalDia, diaFees);
    }
  }

  private static int runOrchestratedNetworkPhase(
      L091_IntegratedDefenseOrchestratorGuard orchestrator, Set<Long> detectedBots) {
    List<L091_SourceQuotaAndFloodGuard.Permit> botPermits = new ArrayList<>();
    int rejected = 0;
    for (int i = 0; i < BOT_COUNT; i++) {
      long botId = BOT_ID_BASE + i;
      String ip =
          switch (i % 3) {
            case 0 -> STUDIO_IP;
            case 1 -> "::ffff:" + STUDIO_IP;
            default -> "::ffff:cb00:7132";
          };
      var res = orchestrator.onInboundConnectionOrPacket(ip, "farm-rig-" + (i % 4), botAccount(i), botId, 0, 0);
      if (res.allowed()) {
        botPermits.add(res.permit());
      } else {
        rejected++;
        detectedBots.add(botId);
      }
    }
    check(botPermits.size() == 6 && rejected == 44, "expected 6 allowed and 44 rejected bots, got " + rejected);

    int floodBlocked = 0;
    for (int i = 0; i < botPermits.size(); i++) {
      var flood = orchestrator.onInboundConnectionOrPacket(STUDIO_IP, null, botAccount(i), BOT_ID_BASE + i, 195, 195 * 64);
      if (!flood.allowed()) {
        floodBlocked++;
        detectedBots.add(BOT_ID_BASE + i);
      }
    }
    check(floodBlocked > 0, "aggregate 400pps cap must block studio flood");
    for (var permit : botPermits) {
      permit.release();
    }

    List<L091_SourceQuotaAndFloodGuard.Permit> normalPermits = new ArrayList<>();
    for (int i = 0; i < NORMAL_COUNT; i++) {
      String ip = i < 4 ? HOUSEHOLD_IP : "198.51.100." + (20 + i);
      var conn = orchestrator.onInboundConnectionOrPacket(ip, "home-pc-" + i, normalAccount(i), NORMAL_ID_BASE + i, 0, 0);
      check(conn.allowed(), "normal player connect must pass: " + normalAccount(i));
      normalPermits.add(conn.permit());
      var pkt = orchestrator.onInboundConnectionOrPacket(ip, null, normalAccount(i), NORMAL_ID_BASE + i, 20, 2048);
      check(pkt.allowed(), "normal player traffic must pass: " + normalAccount(i));
    }
    for (var permit : normalPermits) {
      permit.release();
    }
    return rejected;
  }

  private static int runOrchestratedCadencePhase(
      L091_IntegratedDefenseOrchestratorGuard orchestrator, MutableClock clock, Set<Long> detectedBots) {
    Random rng = new Random(2026091L);
    Set<Long> cadenceFlagged = new HashSet<>();
    for (int run = 0; run < 30; run++) {
      long waveTs = clock.millis() + run * 45_000L;
      for (int i = 0; i < BOT_COUNT; i++) {
        long botId = BOT_ID_BASE + i;
        long jitter = (i % 5) * 20L;
        var out =
            orchestrator.onStageClear(
                botAccount(i), botId, waveTs + jitter, EconomyAndProtocolValidator.Source.LOOT, 18_000L, 45_000L + (run % 2) * 30L);
        if (out.flagged()) {
          cadenceFlagged.add(botId);
          detectedBots.add(botId);
        }
      }
    }
    for (int i = 0; i < NORMAL_COUNT; i++) {
      long ts = clock.millis() + 10_000L * i;
      for (int run = 0; run < 30; run++) {
        long interval = Math.max(22_000L, Math.round(52_000.0 + rng.nextGaussian() * 12_000.0));
        long gold = Math.max(4_000L, Math.round(18_000.0 + rng.nextGaussian() * 5_500.0));
        ts += interval;
        var out =
            orchestrator.onStageClear(
                normalAccount(i), NORMAL_ID_BASE + i, ts, EconomyAndProtocolValidator.Source.LOOT, gold, interval);
        check(!out.flagged(), "normal player cadence must never flag: " + normalAccount(i));
      }
    }
    check(cadenceFlagged.size() == BOT_COUNT, "all 50 bots must be cadence-flagged, got " + cadenceFlagged.size());
    return cadenceFlagged.size();
  }

  private static int runOrchestratedAuctionPhase(
      Database db,
      L091_IntegratedDefenseOrchestratorGuard orchestrator,
      MutableClock clock,
      Set<Long> detectedBots)
      throws Exception {
    long ts = clock.millis() / 1000L;
    try (Connection conn = db.open()) {
      for (int i = 0; i < 10; i++) {
        long seller = NORMAL_ID_BASE + (i % NORMAL_COUNT);
        long buyer = NORMAL_ID_BASE + ((i + 1) % NORMAL_COUNT);
        long price = 1_000L + (i % 3) * 100L;
        orchestrator.onAuctionListingOrBuyout(
            conn, "AUCTION", 1000L + i, seller, normalAccount(i % NORMAL_COUNT),
            buyer, normalAccount((i + 1) % NORMAL_COUNT), "Equip_White_Warm_01", price, 1, ts + i, true,
            L091_AuctionWashTradeGuard.ItemAnchorHint.NONE);
        settleAuctionGold(conn, 1000L + i, seller, buyer, price, ts + i);
      }

      var legendHint = new L091_AuctionWashTradeGuard.ItemAnchorHint("LEGENDARY", 12, 250_000L);
      orchestrator.onAuctionListingOrBuyout(
          conn, "AUCTION", 1999L, NORMAL_ID_BASE, normalAccount(0), NORMAL_ID_BASE + 1, normalAccount(1),
          "Equip_Legend_Blade_01", 5_000_000L, 1, ts + 20, true, legendHint);
      settleAuctionGold(conn, 1999L, NORMAL_ID_BASE, NORMAL_ID_BASE + 1, 5_000_000L, ts + 20);

      int blocked = 0;
      for (int i = 0; i < BOT_COUNT; i++) {
        long botId = BOT_ID_BASE + i;
        try {
          orchestrator.onAuctionListingOrBuyout(
              conn, "AUCTION", 2000L + i, botId, botAccount(i), WAREHOUSE_ID, WAREHOUSE_ACCOUNT,
              "Equip_White_Warm_01", 500_000L, 1, ts + 50 + i, true,
              L091_AuctionWashTradeGuard.ItemAnchorHint.NONE);
        } catch (P12MarketAudit.AbnormalPriceBlockedException ex) {
          blocked++;
          detectedBots.add(botId);
        }
      }
      check(blocked == BOT_COUNT, "all 50 wash-trade attempts must be hard-blocked, got " + blocked);
      long median = L091_AuctionWashTradeGuard.queryMedianDealPrice(conn, "Equip_White_Warm_01");
      check(median >= 1_000L && median <= 1_200L, "median price must remain unpoisoned, got " + median);
      return blocked;
    }
  }

  private static long runOrchestratedTradePhase(
      TradeTransactionService tradeService,
      L091_IntegratedDefenseOrchestratorGuard orchestrator,
      MutableClock clock,
      Set<Long> detectedBots)
      throws Exception {
    executeStudioTradeChain(tradeService, orchestrator, clock);
    detectedBots.addAll(orchestrator.tradeGuard().detectedSources());
    return executeNormalTradeBaseline(tradeService, orchestrator, clock);
  }

  private static void executeStudioTradeChain(
      TradeTransactionService tradeService,
      L091_IntegratedDefenseOrchestratorGuard orchestrator,
      MutableClock clock)
      throws Exception {
    for (int i = 0; i < BOT_COUNT; i++) {
      long botId = BOT_ID_BASE + i;
      long relayA = RELAY_A_ID_BASE + (i / 5);
      runGoldTrade(tradeService, orchestrator, clock, botId, botAccount(i), relayA, "acc_relaya_" + (i / 5), 500_000L);
    }
    for (int i = 0; i < RELAY_A_COUNT; i++) {
      long relayA = RELAY_A_ID_BASE + i;
      long relayB = RELAY_B_ID_BASE + (i / 5);
      runGoldTrade(tradeService, orchestrator, clock, relayA, "acc_relaya_" + i, relayB, "acc_relayb_" + (i / 5), 2_500_000L);
    }
    for (int i = 0; i < RELAY_B_COUNT; i++) {
      long relayB = RELAY_B_ID_BASE + i;
      runGoldTrade(tradeService, orchestrator, clock, relayB, "acc_relayb_" + i, WAREHOUSE_ID, WAREHOUSE_ACCOUNT, 12_500_000L);
    }
  }

  private static long executeNormalTradeBaseline(
      TradeTransactionService tradeService,
      L091_IntegratedDefenseOrchestratorGuard orchestrator,
      MutableClock clock)
      throws Exception {
    long totalDiaFees = 0L;
    for (int i = 0; i < NORMAL_COUNT; i += 2) {
      long p1 = NORMAL_ID_BASE + i;
      long p2 = NORMAL_ID_BASE + i + 1;
      clock.advanceMillis(1_000L);
      TradeSession s = tradeService.beginOpenTrade(p1, p2, "NormalPlayer_" + (i + 2));
      tradeService.putCurrency(p1, s.tradeId(), "GOLD", 200_000L);
      tradeService.putCurrency(p2, s.tradeId(), "DIA", 1_000L);
      TradeSession c1 = tradeService.firstConfirm(p1, s.tradeId(), s.version() + 2);
      SettlementResult res = tradeService.secondConfirmAndSettle(p2, s.tradeId(), c1.version());
      totalDiaFees += res.diaFee();
      var assessed =
          orchestrator.onTradeCommit(
              res.tradeId(), p1, normalAccount(i), p2, normalAccount(i + 1),
              200_000L, 0L, 0L, 1_000L, res.itemsMovedToInitiator(), res.itemsMovedToPartner(), clock.millis());
      check(!assessed.oneSidedRecorded(), "normal gold-for-dia trade must not be recorded as one-sided");
    }
    return totalDiaFees;
  }

  private static void runGoldTrade(
      TradeTransactionService tradeService,
      L091_IntegratedDefenseOrchestratorGuard orchestrator,
      MutableClock clock,
      long senderId,
      String senderAcc,
      long receiverId,
      String receiverAcc,
      long gold)
      throws Exception {
    clock.advanceMillis(1_000L);
    TradeSession s = tradeService.beginOpenTrade(senderId, receiverId, "Target_" + receiverId);
    tradeService.putCurrency(senderId, s.tradeId(), "GOLD", gold);
    TradeSession c1 = tradeService.firstConfirm(senderId, s.tradeId(), s.version() + 1);
    SettlementResult res = tradeService.secondConfirmAndSettle(receiverId, s.tradeId(), c1.version());
    if (orchestrator != null) {
      orchestrator.onTradeCommit(
          res.tradeId(), senderId, senderAcc, receiverId, receiverAcc,
          gold, 0L, 0L, 0L, res.itemsMovedToInitiator(), res.itemsMovedToPartner(), clock.millis());
    }
  }

  private static void verifyFullChainMetrics(
      Database db,
      L091_IntegratedDefenseOrchestratorGuard orchestrator,
      MutableClock clock,
      Set<Long> detectedBots,
      int netBlocked,
      int cadenceFlagged,
      int auctionBlocked,
      long initialTotalGold,
      long initialTotalDia,
      long diaFees)
      throws Exception {
    int botsDetectedCount = 0;
    for (int i = 0; i < BOT_COUNT; i++) {
      if (detectedBots.contains(BOT_ID_BASE + i)) {
        botsDetectedCount++;
      }
    }
    double botRate = (botsDetectedCount * 100.0) / BOT_COUNT;
    check(botRate >= 95.0, "bot detection rate must be >= 95%, got " + botRate);

    boolean warehouseDetected = orchestrator.tradeGuard().detectedWarehouses().contains(WAREHOUSE_ID);
    var warehouseDecision = orchestrator.inspectRisk(WAREHOUSE_ACCOUNT, WAREHOUSE_ID, clock.millis());
    boolean warehouseBanned = FairPlayBanStore.isBanned(db, WAREHOUSE_ACCOUNT, WAREHOUSE_ID, null);
    check(warehouseDetected, "warehouse must be classified as WAREHOUSE_AGGREGATOR");
    check(warehouseDecision.grade() == FairPlayEnforcementEngine.Grade.AUTO_SUSPEND, "warehouse must be AUTO_SUSPEND");
    check(warehouseBanned, "warehouse must be banned in FairPlayBanStore");

    int normalFalseBans = 0;
    for (int i = 0; i < NORMAL_COUNT; i++) {
      long id = NORMAL_ID_BASE + i;
      String acc = normalAccount(i);
      if (FairPlayBanStore.isBanned(db, acc, id, null)
          || orchestrator.inspectRisk(acc, id, clock.millis()).grade() != FairPlayEnforcementEngine.Grade.PASS) {
        normalFalseBans++;
      }
    }
    check(normalFalseBans == 0, "normal players must have 0 false bans/flags, got " + normalFalseBans);

    long goldDiff = totalEconomyGold(db) - initialTotalGold;
    long diaDiff = (queryLong(db, "SELECT COALESCE(SUM(dia),0) FROM game_character") + diaFees) - initialTotalDia;
    check(goldDiff == 0L, "full-chain gold conservation error must be 0, got " + goldDiff);
    check(diaDiff == 0L, "full-chain dia conservation error must be 0, got " + diaDiff);
    check(FairPlayBanStore.verifyJournal(db), "FairPlay evidence journal hash chain must verify");

    System.out.printf(
        "[ORCHESTRATED] bots_detected=%d/%d (%.1f%%) net_rejected=%d cadence_flagged=%d auction_blocked=%d "
            + "warehouse_queued=100%% warehouse_banned=%s normal_false_bans=%d/%d (0.0%%) gold_err=%d dia_err=%d%n",
        botsDetectedCount, BOT_COUNT, botRate, netBlocked, cadenceFlagged, auctionBlocked,
        warehouseBanned, normalFalseBans, NORMAL_COUNT, goldDiff, diaDiff);
  }

  private static void verifyCrossModuleAccumulationAndRollbackSwitch() throws Exception {
    L091_AuctionWashTradeGuard.clearConcentrationState();
    Path dir = Files.createTempDirectory("jfzr-l091-cross-");
    try (Database db = new Database(dir.resolve("cross.db").toString(), SoloBalance.VANILLA)) {
      initUnifiedSchema(db);
      long nowMs = BASE_EPOCH_MS + 60_000L;
      AtomicLong nanos = new AtomicLong(2_000_000_000L);
      var orchestrator =
          new L091_IntegratedDefenseOrchestratorGuard(
              db,
              FairPlayEnforcementEngine.Policy.standard(),
              L091_IntegratedDefenseOrchestratorGuard.Config.standard(),
              () -> nowMs,
              nanos::get);

      String stealthAcc = "acc_stealth_bot";
      long stealthId = 7777L;
      // 1) Network per-device quota hit (+50 weight -> OBSERVE)
      var p1 = orchestrator.onInboundConnectionOrPacket("203.0.113.99", "stealth-dev", stealthAcc, stealthId, 0, 0);
      var p2 = orchestrator.onInboundConnectionOrPacket("203.0.113.99", "stealth-dev", stealthAcc, stealthId, 0, 0);
      var p3 = orchestrator.onInboundConnectionOrPacket("203.0.113.99", "stealth-dev", stealthAcc, stealthId, 0, 0);
      check(p1.allowed() && p2.allowed() && !p3.allowed(), "3rd connection on same device must reject");
      double afterNet = orchestrator.inspectRisk(stealthAcc, stealthId, nowMs).score();
      check(afterNet >= 50.0 && afterNet < 85.0, "single network hit should stay below QUARANTINE, got " + afterNet);

      // 2) Auction 8x warn (+35 weight -> total >= 85 -> QUARANTINE on SAME shared FairPlayRiskRegistry!)
      try (Connection conn = db.open()) {
        for (int i = 0; i < 5; i++) {
          P12MarketAudit.auditAuctionDealPrice(conn, "AUCTION", 9000L + i, NORMAL_ID_BASE, NORMAL_ID_BASE + 1, "Equip_White_Warm_01", 1_000L, 1, nowMs / 1000L, true);
        }
        var aucOut =
            orchestrator.onAuctionListingOrBuyout(
                conn, "AUCTION", 9100L, stealthId, stealthAcc, WAREHOUSE_ID, WAREHOUSE_ACCOUNT,
                "Equip_White_Warm_01", 8_000L, 1, nowMs / 1000L, true,
                L091_AuctionWashTradeGuard.ItemAnchorHint.NONE);
        check(!aucOut.blocked(), "first 8x auction should WARN not hard-block");
      }
      var combined = orchestrator.inspectRisk(stealthAcc, stealthId, nowMs);
      check(
          combined.score() >= 85.0 && combined.grade().ordinal() >= FairPlayEnforcementEngine.Grade.QUARANTINE.ordinal(),
          "cross-module risk must accumulate to >= QUARANTINE, got score=" + combined.score() + " grade=" + combined.grade());

      // 3) Rollback switch disables orchestration cleanly
      System.setProperty(L091_IntegratedDefenseOrchestratorGuard.PROP_ENABLED, "false");
      var bypassed = orchestrator.onInboundConnectionOrPacket("203.0.113.99", "stealth-dev", stealthAcc, stealthId, 0, 0);
      check(!bypassed.active() && bypassed.allowed(), "rollback switch enabled=false must bypass orchestrator");
      System.clearProperty(L091_IntegratedDefenseOrchestratorGuard.PROP_ENABLED);
      p1.permit().release();
      p2.permit().release();
    }
  }

  private static void initUnifiedSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER DEFAULT 0, name TEXT, gold INTEGER, dia INTEGER, level INTEGER DEFAULT 1, delete_at TEXT)");
    exec(db, "CREATE TABLE inventory_tab_map(tab_value INTEGER PRIMARY KEY, code TEXT)");
    exec(db, "INSERT INTO inventory_tab_map VALUES (0,'EQUIPMENT_TAB')");
    exec(db, "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, slot_key INTEGER, slot_index INTEGER, item_serial INTEGER, item_serial_hi INTEGER DEFAULT 0, item_id TEXT, item_row_id INTEGER, grade TEXT, durability REAL, stack_count INTEGER, equipped INTEGER DEFAULT 0, tab INTEGER, enhance_level INTEGER DEFAULT 0, option_choice TEXT, expire_time TEXT)");
    exec(db, "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT, InventoryTab TEXT, MarketCategory TEXT, ItemLevel INTEGER DEFAULT 10, Grade TEXT DEFAULT 'LOW', MaxStackCount INTEGER DEFAULT 1, MaxPossessionLimit INTEGER DEFAULT 0, EquipInfo_MaxDurability REAL DEFAULT 100)");
    exec(db, "INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,ItemLevel,Grade,MaxStackCount) VALUES (1,'Equip_White_Warm_01','NONE','EQUIPMENT_TAB','010101',10,'LOW',1),(2,'Equip_Legend_Blade_01','NONE','EQUIPMENT_TAB','010101',60,'LEGENDARY',1)");
    exec(db, "CREATE TABLE p12_content_item_price(item_id TEXT PRIMARY KEY, grade TEXT DEFAULT 'LOW', item_level INTEGER DEFAULT 1, sell_price INTEGER NOT NULL, buy_price INTEGER NOT NULL DEFAULT 0, can_sell INTEGER NOT NULL DEFAULT 1)");
    exec(db, "INSERT INTO p12_content_item_price VALUES ('Equip_White_Warm_01','LOW',1,200,1000,1)");
    exec(db, "CREATE TABLE auction_fee_ledger(listing_id INTEGER PRIMARY KEY, gross_price INTEGER NOT NULL, fee_amount INTEGER NOT NULL, net_proceeds INTEGER NOT NULL, settled_at INTEGER NOT NULL)");
    TradeTransactionService.installSchema(db);
    try (Connection conn = db.open()) {
      FairPlayBanStore.ensureSchema(conn);
      P12MarketAudit.ensureAuditSchema(conn);
    }
    seedActors(db);
  }

  private static void seedActors(Database db) throws Exception {
    for (int i = 0; i < BOT_COUNT; i++) {
      insertChar(db, BOT_ID_BASE + i, "Bot_" + (i + 1), 2_000_000L, 0L);
    }
    for (int i = 0; i < RELAY_A_COUNT; i++) {
      insertChar(db, RELAY_A_ID_BASE + i, "RelayA_" + (i + 1), 0L, 0L);
    }
    for (int i = 0; i < RELAY_B_COUNT; i++) {
      insertChar(db, RELAY_B_ID_BASE + i, "RelayB_" + (i + 1), 0L, 0L);
    }
    insertChar(db, WAREHOUSE_ID, "WarehouseMule_01", 10_000_000L, 0L);
    for (int i = 0; i < NORMAL_COUNT; i++) {
      insertChar(db, NORMAL_ID_BASE + i, "NormalPlayer_" + (i + 1), 50_000_000L, 10_000L);
    }
  }

  private static void insertChar(Database db, long id, String name, long gold, long dia) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("INSERT INTO game_character(id,account_id,name,gold,dia) VALUES(?,?,?,?,?)")) {
      ps.setLong(1, id);
      ps.setLong(2, id);
      ps.setString(3, name);
      ps.setLong(4, gold);
      ps.setLong(5, dia);
      ps.executeUpdate();
    }
  }

  private static void settleAuctionGold(
      Connection conn, long listingId, long sellerId, long buyerId, long grossPrice, long ts) throws Exception {
    long fee = grossPrice / 20L;
    long net = grossPrice - fee;
    try (PreparedStatement debit = conn.prepareStatement("UPDATE game_character SET gold = gold - ? WHERE id = ? AND gold >= ?");
        PreparedStatement credit = conn.prepareStatement("UPDATE game_character SET gold = gold + ? WHERE id = ?");
        PreparedStatement ledger = conn.prepareStatement("INSERT INTO auction_fee_ledger(listing_id,gross_price,fee_amount,net_proceeds,settled_at) VALUES(?,?,?,?,?)")) {
      debit.setLong(1, grossPrice);
      debit.setLong(2, buyerId);
      debit.setLong(3, grossPrice);
      check(debit.executeUpdate() == 1, "buyer debit failed");
      credit.setLong(1, net);
      credit.setLong(2, sellerId);
      check(credit.executeUpdate() == 1, "seller credit failed");
      ledger.setLong(1, listingId);
      ledger.setLong(2, grossPrice);
      ledger.setLong(3, fee);
      ledger.setLong(4, net);
      ledger.setLong(5, ts);
      ledger.executeUpdate();
    }
  }

  private static long totalEconomyGold(Database db) throws Exception {
    long wallets = queryLong(db, "SELECT COALESCE(SUM(gold),0) FROM game_character");
    long fees = queryLong(db, "SELECT COALESCE(SUM(fee_amount),0) FROM auction_fee_ledger");
    return Math.addExact(wallets, fees);
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static String botAccount(int idx) {
    return "acc_bot_" + (idx + 1);
  }

  private static String normalAccount(int idx) {
    return "acc_normal_" + (idx + 1);
  }

  private static void check(boolean cond, String message) {
    assertions++;
    if (!cond) {
      throw new AssertionError("L091_GoldFarmFullChainTest failed: " + message);
    }
  }
}

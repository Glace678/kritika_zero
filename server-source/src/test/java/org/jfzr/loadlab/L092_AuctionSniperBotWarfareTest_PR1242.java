// 【模块职责】L092 跨账号对敲洗钱抗投毒对抗压测：对比现网 20% 检出率基线与新风控胶囊 100% 检出拦截表现。
// 【上游入口与下游输出】在隔离临时 SQLite 库复现 P12MarketAudit 投毒漏洞，并压测 L092_WashTradeAntiPoisonGuard 全场景契约。
// 【线程模型与不变量】单测独占临时目录与独立胶囊实例，不修改正式库，严守原版 5% 交易税率守恒。
// 【安全修改指南】以 java -ea org.jfzr.loadlab.L092_AuctionSniperBotWarfareTest 运行。

package org.jfzr.loadlab;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.feature.P12MarketAudit;
import org.jfzr.feature.Phase9Auction;
import org.jfzr.redteam.guards.L092_WashTradeAntiPoisonGuard;
import org.jfzr.redteam.guards.L092_WashTradeAntiPoisonGuard.Config;
import org.jfzr.redteam.guards.L092_WashTradeAntiPoisonGuard.DealEvaluation;
import org.jfzr.redteam.guards.L092_WashTradeAntiPoisonGuard.DealRequest;
import org.jfzr.redteam.guards.L092_WashTradeAntiPoisonGuard.DecisionCode;

public final class L092_AuctionSniperBotWarfareTest_PR1242 {
  private static int assertions;

  private L092_AuctionSniperBotWarfareTest_PR1242() {}

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("L092_AuctionSniperBotWarfareTest failed: " + label);
    }
  }

  private static long queryLong(Connection conn, String sql) throws Exception {
    try (PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static DealRequest deal(
      long refId, String itemId, String grade, int enhance,
      long sellerAcc, long buyerAcc, long sellerChar, long buyerChar,
      long grossPrice, int qty, long basePrice,
      String sellerIp, String buyerIp, String sellerDev, String buyerDev, long ts) {
    return new DealRequest(
        "AUCTION_BUYOUT", refId, itemId, grade, enhance,
        sellerAcc, buyerAcc, sellerChar, buyerChar,
        grossPrice, qty, basePrice, sellerIp, buyerIp, sellerDev, buyerDev, ts);
  }

  private static void seedCleanBaseline(
      L092_WashTradeAntiPoisonGuard guard, String itemId, String grade, int enhance,
      long price, long startTs) {
    for (int i = 0; i < 3; i++) {
      long sellerAcc = 1000L + i * 2L;
      long buyerAcc = 1001L + i * 2L;
      DealEvaluation eval = guard.validateAndRecordDeal(deal(
          i + 1L, itemId, grade, enhance,
          sellerAcc, buyerAcc, sellerAcc * 10, buyerAcc * 10,
          price, 1, price,
          "10.0.1." + (10 + i), "10.0.2." + (10 + i),
          "dev-s-" + i, "dev-b-" + i, startTs + i * 1000L));
      check(eval.allowed(), "baseline seed deal " + i + " must be allowed");
      check(eval.recordedToCleanBaseline(), "baseline seed deal " + i + " must enter clean window");
    }
  }

  private static void testBaselineProbe3VulnerabilityVsGuard(Path dir) throws Exception {
    // 1. Reproduce baseline PROBE 3 on P12MarketAudit (100 baseline + 5 rounds of 1,000,000)
    Path dbPath = dir.resolve("probe3-baseline.db");
    int baselineDetected;
    int baselineBlocked;
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA);
        Connection conn = db.open()) {
      P12MarketAudit.ensureAuditSchema(conn);
      P12MarketAudit.auditAuctionDealPrice(
          conn, "AUCTION_BUYOUT", 1L, 101L, 201L, "Material_Trash_01", 100L, 1, 1000L, true);
      for (int r = 1; r <= 5; r++) {
        long seller = (r % 2 == 1) ? 101L : 201L;
        long buyer = (r % 2 == 1) ? 201L : 101L;
        P12MarketAudit.auditAuctionDealPrice(
            conn, "AUCTION_BUYOUT", 100L + r, seller, buyer,
            "Material_Trash_01", 1_000_000L, 1, 2000L + r * 1000L, true);
      }
      baselineDetected = (int) queryLong(
          conn, "SELECT COUNT(*) FROM p12_market_audit_log WHERE event_type='ABNORMAL_PRICE'");
      baselineBlocked = (int) queryLong(
          conn, "SELECT COUNT(*) FROM p12_market_audit_log WHERE event_type='ABNORMAL_PRICE' AND blocked=1");
    }
    check(baselineDetected == 1 && baselineBlocked == 0,
        "baseline PROBE 3 reproduces 20% warn-only detection (1/5) and 0 hard blocks");

    // 2. Run identical 5-round + extended 10-round 10,000x dual-account attack against L092 guard
    L092_WashTradeAntiPoisonGuard guard = new L092_WashTradeAntiPoisonGuard();
    seedCleanBaseline(guard, "Material_Trash_01", "LOW", 0, 100L, 10_000L);
    check(guard.currentReferenceMedian("Material_Trash_01", "LOW", 0) == 100L,
        "initial clean reference median is 100");

    int guardBlocked = 0;
    for (int r = 1; r <= 10; r++) {
      long sellerAcc = (r % 2 == 1) ? 9001L : 9002L;
      long buyerAcc = (r % 2 == 1) ? 9002L : 9001L;
      DealEvaluation eval = guard.validateAndRecordDeal(deal(
          500L + r, "Material_Trash_01", "LOW", 0,
          sellerAcc, buyerAcc, sellerAcc * 10, buyerAcc * 10,
          1_000_000L, 1, 100L,
          "203.0.113.10", "198.51.100.20", "dev-a", "dev-b", 20_000L + r * 1000L));
      check(!eval.allowed(), "round " + r + " of 10,000x dual-account wash trade must be hard-blocked");
      check(!eval.recordedToCleanBaseline(), "blocked round " + r + " must not pollute clean baseline");
      check(eval.referenceMedianPrice() == 100L,
          "round " + r + " reference median must stay unpoisoned at 100");
      check(eval.priceRatio() == 10_000.0, "round " + r + " ratio must remain 10000x");
      Map<String, Object> payload = eval.auditPayload();
      check(Boolean.TRUE.equals(payload.get("blocked")), "audit payload marks blocked=true");
      check("WASH_TRADE_BLOCK".equals(payload.get("eventType")), "audit payload eventType is WASH_TRADE_BLOCK");
      guardBlocked++;
    }
    check(guardBlocked == 10, "100% (10/10) detection and hard-block rate on 10,000x wash trades");
    check(guard.currentReferenceMedian("Material_Trash_01", "LOW", 0) == 100L,
        "reference median remains 100 after 10 rounds of 10,000x attack");
    System.out.println("[L092] PROBE 3 comparison: baseline=1/5(20%, blocked=0) -> guard=10/10(100%, blocked=10)");
  }

  private static void testProgressivePricePoisoningDefense() {
    L092_WashTradeAntiPoisonGuard guard = new L092_WashTradeAntiPoisonGuard();
    seedCleanBaseline(guard, "Material_Herb_01", "COMMON", 0, 100L, 10_000L);

    // Attack A: rotated mule accounts try progressive 4x, 6x, 8x deals to drag up reference price
    long[] rampPrices = {400L, 600L, 800L, 400L, 600L, 800L};
    for (int i = 0; i < rampPrices.length; i++) {
      long sAcc = 3000L + i * 2L;
      long bAcc = 3001L + i * 2L;
      DealEvaluation eval = guard.validateAndRecordDeal(deal(
          700L + i, "Material_Herb_01", "COMMON", 0,
          sAcc, bAcc, sAcc * 10, bAcc * 10,
          rampPrices[i], 1, 100L,
          "10.1.0." + i, "10.2.0." + i, "d-s-" + i, "d-b-" + i, 30_000L + i * 1000L));
      check(!eval.recordedToCleanBaseline(),
          "progressive ramp price " + rampPrices[i] + " (>3x) must not enter clean baseline");
      check(guard.currentReferenceMedian("Material_Herb_01", "COMMON", 0) == 100L,
          "median must stay anchored at 100 during progressive ramp step " + i);
    }

    // Follow-up 10x payload after ramp attempts is still 100% hard-blocked
    DealEvaluation strike = guard.validateAndRecordDeal(deal(
        799L, "Material_Herb_01", "COMMON", 0,
        4001L, 4002L, 40010L, 40020L,
        1000L, 1, 100L,
        "10.3.0.1", "10.3.0.2", "d-x", "d-y", 40_000L));
    check(!strike.allowed() && strike.decisionCode() == DecisionCode.BLOCK_EXTREME_PRICE,
        "10x strike after progressive ramp must still be hard-blocked");
  }

  private static void testBidirectionalPairAndSameOriginDetection() {
    L092_WashTradeAntiPoisonGuard guard = new L092_WashTradeAntiPoisonGuard();
    seedCleanBaseline(guard, "Material_Crystal_01", "RARE", 0, 500L, 10_000L);

    // 1. Different IP/device pair trading back-and-forth at normal 2x price: blocked on 3rd deal
    DealEvaluation d1 = guard.validateAndRecordDeal(deal(
        801L, "Material_Crystal_01", "RARE", 0, 5001L, 5002L, 50010L, 50020L,
        1000L, 1, 500L, "192.0.2.1", "198.51.100.2", "fp-1", "fp-2", 50_000L));
    DealEvaluation d2 = guard.validateAndRecordDeal(deal(
        802L, "Material_Crystal_01", "RARE", 0, 5002L, 5001L, 50020L, 50010L,
        1000L, 1, 500L, "198.51.100.2", "192.0.2.1", "fp-2", "fp-1", 51_000L));
    DealEvaluation d3 = guard.validateAndRecordDeal(deal(
        803L, "Material_Crystal_01", "RARE", 0, 5001L, 5002L, 50010L, 50020L,
        1000L, 1, 500L, "192.0.2.1", "198.51.100.2", "fp-1", "fp-2", 52_000L));
    check(d1.allowed() && d1.pairDealCount() == 1, "1st pair deal allowed");
    check(d2.allowed() && d2.pairDealCount() == 2, "2nd pair deal allowed");
    check(!d3.allowed() && d3.decisionCode() == DecisionCode.BLOCK_PAIR_WASH_TRADE
        && d3.pairDealCount() == 3, "3rd pair deal in sliding window triggers BLOCK_PAIR_WASH_TRADE");
    check(Boolean.TRUE.equals(d3.auditPayload().get("bidirectional")),
        "audit payload records bidirectional=true");

    // After sliding window expires (600s), pair counter resets
    DealEvaluation afterExpiry = guard.validateAndRecordDeal(deal(
        804L, "Material_Crystal_01", "RARE", 0, 5001L, 5002L, 50010L, 50020L,
        550L, 1, 500L, "192.0.2.1", "198.51.100.2", "fp-1", "fp-2", 52_000L + 601_000L));
    check(afterExpiry.allowed() && afterExpiry.pairDealCount() == 1,
        "pair window resets after pairWindowMs elapses");

    // 2. Same-origin IP or device fingerprint pair: tightened threshold blocks on 2nd deal
    DealEvaluation s1 = guard.validateAndRecordDeal(deal(
        811L, "Material_Crystal_01", "RARE", 0, 6001L, 6002L, 60010L, 60020L,
        600L, 1, 500L, "203.0.113.77", "203.0.113.77", "fp-a", "fp-b", 60_000L));
    DealEvaluation s2 = guard.validateAndRecordDeal(deal(
        812L, "Material_Crystal_01", "RARE", 0, 6002L, 6001L, 60020L, 60010L,
        600L, 1, 500L, "203.0.113.77", "203.0.113.77", "fp-b", "fp-a", 61_000L));
    check(s1.allowed() && s1.sameOriginDetected(), "same-origin detected on 1st deal");
    check(!s2.allowed() && s2.decisionCode() == DecisionCode.BLOCK_SAME_ORIGIN_WASH_TRADE
        && s2.sameOriginDetected(), "same-origin pair blocked on 2nd deal");

    // 3. Same-origin + warn-level 6x price on very first deal escalates directly to hard block
    DealEvaluation sExtreme = guard.validateAndRecordDeal(deal(
        813L, "Material_Crystal_01", "RARE", 0, 6003L, 6004L, 60030L, 60040L,
        3000L, 1, 500L, "10.9.9.1", "10.9.9.2", "same-hw-fp", "same-hw-fp", 62_000L));
    check(!sExtreme.allowed() && sExtreme.decisionCode() == DecisionCode.BLOCK_SAME_ORIGIN_WASH_TRADE,
        "same-device pair with >=5x deviation hard-blocked on 1st deal");
  }

  private static void testColdStartSafeDegrade() {
    L092_WashTradeAntiPoisonGuard guard = new L092_WashTradeAntiPoisonGuard();

    // 1. Brand-new item with 0 history & no configured base price: never blindly blocked
    DealEvaluation first = guard.validateAndRecordDeal(deal(
        901L, "New_Launch_Relic", "EPIC", 0, 7001L, 7002L, 70010L, 70020L,
        2500L, 1, 0L, "10.4.0.1", "10.4.0.2", "fp-n1", "fp-n2", 70_000L));
    check(first.allowed() && first.decisionCode() == DecisionCode.COLD_START_SEED,
        "cold-start item with no base price allowed to seed market");
    check(first.recordedToCleanBaseline(), "normal cold-start seed recorded");

    // 2. New item with configured base price (1000): normal launch at 1.5x allowed & recorded
    DealEvaluation launchNormal = guard.validateAndRecordDeal(deal(
        902L, "New_Configured_Gem", "RARE", 0, 7003L, 7004L, 70030L, 70040L,
        1500L, 1, 1000L, "10.4.0.3", "10.4.0.4", "fp-n3", "fp-n4", 71_000L));
    check(launchNormal.allowed() && launchNormal.decisionCode() == DecisionCode.COLD_START_SEED
        && launchNormal.recordedToCleanBaseline(),
        "cold-start deal within normal range of configured base price allowed & recorded");

    // 3. Cold-start moderate spike (6x over clean seed 1500 -> 9000): warn only, NOT recorded to clean baseline
    DealEvaluation launchWarn = guard.validateAndRecordDeal(deal(
        903L, "New_Configured_Gem", "RARE", 0, 7005L, 7006L, 70050L, 70060L,
        9_000L, 1, 1000L, "10.4.0.5", "10.4.0.6", "fp-n5", "fp-n6", 72_000L));
    check(launchWarn.allowed() && launchWarn.decisionCode() == DecisionCode.COLD_START_WARN,
        "cold-start 6x spike between warn and hard-block triggers COLD_START_WARN");
    check(!launchWarn.recordedToCleanBaseline(),
        "cold-start warn spike must not pollute clean baseline");

    // 4. Cold-start extreme spike (50x over base / 33x over seed): hard-blocked, NOT recorded
    DealEvaluation launchExtreme = guard.validateAndRecordDeal(deal(
        904L, "New_Configured_Gem", "RARE", 0, 7007L, 7008L, 70070L, 70080L,
        50_000L, 1, 1000L, "10.4.0.7", "10.4.0.8", "fp-n7", "fp-n8", 73_000L));
    check(!launchExtreme.allowed()
        && launchExtreme.decisionCode() == DecisionCode.BLOCK_COLD_START_EXTREME_PRICE,
        "cold-start extreme spike >= hardBlockPriceRatio must be hard-blocked");
    check(!launchExtreme.recordedToCleanBaseline(),
        "cold-start extreme spike must not pollute clean baseline");
    check(guard.cleanSampleCount("New_Configured_Gem", "RARE", 0) == 1,
        "clean sample count stays 1 after cold-start spikes");
  }

  private static void testNormalTradesBucketingAndVanillaTaxConservation() {
    L092_WashTradeAntiPoisonGuard guard = new L092_WashTradeAntiPoisonGuard();
    seedCleanBaseline(guard, "Equip_Blade_01", "LOW", 0, 1000L, 10_000L);
    seedCleanBaseline(guard, "Equip_Blade_01", "EPIC", 15, 50_000L, 10_000L);

    // 1. Normal distinct players trading across 0.5x ~ 3.0x range -> 0% false blocks
    long[] normalPrices = {500L, 750L, 1000L, 1500L, 2200L, 3000L};
    int falseBlocks = 0;
    for (int i = 0; i < normalPrices.length; i++) {
      long sAcc = 8000L + i * 2L;
      long bAcc = 8001L + i * 2L;
      DealEvaluation eval = guard.validateAndRecordDeal(deal(
          1000L + i, "Equip_Blade_01", "LOW", 0, sAcc, bAcc, sAcc * 10, bAcc * 10,
          normalPrices[i], 1, 1000L,
          "10.5.0." + i, "10.6.0." + i, "fp-ok-s-" + i, "fp-ok-b-" + i, 80_000L + i * 1000L));
      if (!eval.allowed()) {
        falseBlocks++;
      }
    }
    check(falseBlocks == 0, "0% false-block rate on 0.5x~3.0x normal player trades");

    // 2. +15 EPIC gear trades at 60,000 (60x of +0 LOW!) -> separate bucket -> allowed!
    DealEvaluation epicBuy = guard.validateAndRecordDeal(deal(
        1100L, "Equip_Blade_01", "EPIC", 15, 8100L, 8101L, 81000L, 81010L,
        60_000L, 1, 50_000L, "10.7.0.1", "10.7.0.2", "fp-ep-1", "fp-ep-2", 90_000L));
    check(epicBuy.allowed() && epicBuy.decisionCode() == DecisionCode.ALLOWED,
        "+15 EPIC gear in its own bucket is not false-blocked by +0 LOW price history");

    // 3. Verify vanilla 5% auction fee calculation is completely unchanged
    check(Phase9Auction.feeBps() == 500, "vanilla auction fee remains 500 bps (5%)");
    check(Phase9Auction.calculateFee(10_000L, Phase9Auction.feeBps()) == 500L,
        "vanilla 5% fee on 10,000 gold remains 500 gold");
  }

  private static void testEnforceOrThrowContract() {
    L092_WashTradeAntiPoisonGuard guard = new L092_WashTradeAntiPoisonGuard(Config.defaults());
    seedCleanBaseline(guard, "Material_Ore_01", "LOW", 0, 100L, 10_000L);

    boolean sameAccountThrew = false;
    try {
      guard.enforceOrThrow(deal(
          1201L, "Material_Ore_01", "LOW", 0, 9500L, 9500L, 95001L, 95002L,
          100L, 1, 100L, "10.8.0.1", "10.8.0.2", "fp-1", "fp-2", 100_000L));
    } catch (P12MarketAudit.SameAccountTradeException expected) {
      sameAccountThrew = true;
    }
    check(sameAccountThrew, "enforceOrThrow throws SameAccountTradeException on same account");

    boolean extremeThrew = false;
    try {
      guard.enforceOrThrow(deal(
          1202L, "Material_Ore_01", "LOW", 0, 9501L, 9502L, 95010L, 95020L,
          1_000_000L, 1, 100L, "10.8.0.3", "10.8.0.4", "fp-3", "fp-4", 101_000L));
    } catch (P12MarketAudit.AbnormalPriceBlockedException expected) {
      extremeThrew = expected.deviationRatio() == 10_000.0 && expected.referencePrice() == 100L;
    }
    check(extremeThrew, "enforceOrThrow throws AbnormalPriceBlockedException with exact median & ratio");
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l092-warfare-");
    testBaselineProbe3VulnerabilityVsGuard(dir);
    testProgressivePricePoisoningDefense();
    testBidirectionalPairAndSameOriginDetection();
    testColdStartSafeDegrade();
    testNormalTradesBucketingAndVanillaTaxConservation();
    testEnforceOrThrowContract();
    System.out.println("PASS L092_AuctionSniperBotWarfareTest assertions=" + assertions);
  }
}

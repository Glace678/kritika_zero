// 【职责】L092 两颗防线胶囊专项回归测试：冷启动硬拦截、账号对复合判定与长跑有界 TTL 淘汰。
// 【上下游】直接驱动 L092_WashTradeAntiPoisonGuard 与 L092_PennyFloodAndWindowGuard 验证全场景契约。
// 【线程/不变量】纯内存隔离、使用确定性模拟时钟推进 24h，不触碰正式库或存量业务代码。
// 【验证入口】编译 server-source 后执行 java -ea org.jfzr.loadlab.L092_GuardsColdStartPairTtlTest。
package org.jfzr.loadlab;

import java.util.Map;
import org.jfzr.redteam.guards.L092_PennyFloodAndWindowGuard;
import org.jfzr.redteam.guards.L092_PennyFloodAndWindowGuard.Policy;
import org.jfzr.redteam.guards.L092_WashTradeAntiPoisonGuard;
import org.jfzr.redteam.guards.L092_WashTradeAntiPoisonGuard.Config;
import org.jfzr.redteam.guards.L092_WashTradeAntiPoisonGuard.DealEvaluation;
import org.jfzr.redteam.guards.L092_WashTradeAntiPoisonGuard.DealRequest;
import org.jfzr.redteam.guards.L092_WashTradeAntiPoisonGuard.DecisionCode;

public final class L092_GuardsColdStartPairTtlTest {
  private static int assertions;

  private L092_GuardsColdStartPairTtlTest() {}

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("L092_GuardsColdStartPairTtlTest failed: " + label);
    }
  }

  private static DealRequest deal(
      long refId, String itemId, long sellerAcc, long buyerAcc,
      long unitPrice, long basePrice,
      String sellerIp, String buyerIp, String sellerDev, String buyerDev, long tsMs) {
    return new DealRequest(
        "AUCTION_BUYOUT", refId, itemId, "COMMON", 0,
        sellerAcc, buyerAcc, sellerAcc * 10L, buyerAcc * 10L,
        unitPrice, 1, basePrice, sellerIp, buyerIp, sellerDev, buyerDev, tsMs);
  }

  private static void testColdStartHardBlockAndPriority() {
    L092_WashTradeAntiPoisonGuard guard = new L092_WashTradeAntiPoisonGuard();

    // 1. 新品冷启动（cleanCount=0，configuredBasePrice=100）：第 1、2 笔 10,000x 溢价必须 100% 硬拦截
    DealEvaluation cold1 = guard.validateAndRecordDeal(deal(
        1L, "Cold_Item_Base", 1001L, 1002L, 1_000_000L, 100L,
        "10.0.1.1", "10.0.1.2", "dev-1", "dev-2", 10_000L));
    DealEvaluation cold2 = guard.validateAndRecordDeal(deal(
        2L, "Cold_Item_Base", 1003L, 1004L, 1_000_000L, 100L,
        "10.0.1.3", "10.0.1.4", "dev-3", "dev-4", 11_000L));
    check(!cold1.allowed() && cold1.decisionCode() == DecisionCode.BLOCK_COLD_START_EXTREME_PRICE,
        "cold1 10,000x must be hard-blocked with BLOCK_COLD_START_EXTREME_PRICE");
    check(!cold2.allowed() && cold2.decisionCode() == DecisionCode.BLOCK_COLD_START_EXTREME_PRICE,
        "cold2 10,000x must be hard-blocked with BLOCK_COLD_START_EXTREME_PRICE");
    check(!cold1.recordedToCleanBaseline() && !cold2.recordedToCleanBaseline(),
        "blocked cold-start deals must not pollute clean baseline");
    check(guard.cleanSampleCount("Cold_Item_Base", "COMMON", 0) == 0,
        "clean bucket remains empty after cold-start blocks");
    Map<String, Object> payload = cold1.auditPayload();
    check(Boolean.TRUE.equals(payload.get("blocked"))
        && "WASH_TRADE_BLOCK".equals(payload.get("eventType"))
        && "BLOCK_COLD_START_EXTREME_PRICE".equals(payload.get("decisionCode")),
        "cold-start block emits WASH_TRADE_BLOCK audit payload");

    // 2. 已有 1 条干净样本（无 configuredBasePrice）优先作为锚点：第 2 笔 10,000x 必拦
    DealEvaluation seed1 = guard.validateAndRecordDeal(deal(
        3L, "Cold_Item_CleanAnchor", 1011L, 1012L, 100L, 0L,
        "10.0.2.1", "10.0.2.2", "dev-11", "dev-12", 12_000L));
    check(seed1.allowed() && seed1.decisionCode() == DecisionCode.COLD_START_SEED
        && seed1.recordedToCleanBaseline(), "1st normal cold-start seed allowed & recorded");

    DealEvaluation spike2 = guard.validateAndRecordDeal(deal(
        4L, "Cold_Item_CleanAnchor", 1013L, 1014L, 1_000_000L, 0L,
        "10.0.2.3", "10.0.2.4", "dev-13", "dev-14", 13_000L));
    check(!spike2.allowed() && spike2.decisionCode() == DecisionCode.BLOCK_COLD_START_EXTREME_PRICE,
        "2nd deal 10,000x over 1-sample clean median must be hard-blocked");
    check(guard.cleanSampleCount("Cold_Item_CleanAnchor", "COMMON", 0) == 1,
        "blocked spike does not pollute 1-sample clean bucket");

    // 3. 介于告警线(5x)与硬拦截线(10x)之间：放行并记录 COLD_START_WARN，不污染干净桶
    DealEvaluation warnDeal = guard.validateAndRecordDeal(deal(
        5L, "Cold_Item_CleanAnchor", 1015L, 1016L, 600L, 0L,
        "10.0.2.5", "10.0.2.6", "dev-15", "dev-16", 14_000L));
    check(warnDeal.allowed() && warnDeal.decisionCode() == DecisionCode.COLD_START_WARN
        && !warnDeal.recordedToCleanBaseline(),
        "6x cold-start deal returns COLD_START_WARN without polluting clean bucket");
    check(guard.cleanSampleCount("Cold_Item_CleanAnchor", "COMMON", 0) == 1,
        "clean bucket still 1 after COLD_START_WARN");

    // 4. 无干净样本且无 configuredBasePrice：超过冷启动单价硬上限仍必须拦截
    DealEvaluation unanchoredExtreme = guard.validateAndRecordDeal(deal(
        6L, "Cold_Item_NoAnchor", 1021L, 1022L, 50_000_000L, 0L,
        "10.0.3.1", "10.0.3.2", "dev-21", "dev-22", 15_000L));
    check(!unanchoredExtreme.allowed()
        && unanchoredExtreme.decisionCode() == DecisionCode.BLOCK_COLD_START_EXTREME_PRICE,
        "unanchored deal >= coldStartMaxUnitPrice must be hard-blocked");
    check(unanchoredExtreme.referenceMedianPrice() == guard.config().coldStartMaxUnitPrice()
        && unanchoredExtreme.priceRatio() == 5.0,
        "unanchored extreme block reports ceiling reference and exact ratio");
    check(guard.cleanSampleCount("Cold_Item_NoAnchor", "COMMON", 0) == 0,
        "unanchored extreme deal must not seed clean bucket");

    // 5. enforceOrThrow 在冷启动极端溢价时抛出 AbnormalPriceBlockedException
    boolean threwColdStart = false;
    try {
      guard.enforceOrThrow(deal(
          7L, "Cold_Item_Base", 1023L, 1024L, 1_000_000L, 100L,
          "10.0.3.3", "10.0.3.4", "dev-23", "dev-24", 16_000L));
    } catch (org.jfzr.feature.P12MarketAudit.AbnormalPriceBlockedException expected) {
      threwColdStart = expected.referencePrice() == 100L && expected.deviationRatio() == 10_000.0;
    }
    check(threwColdStart, "enforceOrThrow throws AbnormalPriceBlockedException on cold-start block");

    // 6. 同源实体冷启动 6x 溢价直接硬拦截
    DealEvaluation sameOriginCold = guard.validateAndRecordDeal(deal(
        8L, "Cold_Item_Base", 1025L, 1026L, 600L, 100L,
        "10.9.9.9", "10.9.9.9", "dev-25", "dev-26", 17_000L));
    check(!sameOriginCold.allowed()
        && sameOriginCold.decisionCode() == DecisionCode.BLOCK_SAME_ORIGIN_WASH_TRADE,
        "same-origin cold-start >= warnPriceRatio must be hard-blocked");

    System.out.println("[L092] PASS testColdStartHardBlockAndPriority");
  }

  private static void testCompositePairWashTradeDecision() {
    L092_WashTradeAntiPoisonGuard guard = new L092_WashTradeAntiPoisonGuard();
    // Seed 3 clean baseline deals at 1,000 gold
    for (int i = 0; i < 3; i++) {
      long s = 2000L + i * 2L;
      long b = 2001L + i * 2L;
      DealEvaluation seed = guard.validateAndRecordDeal(deal(
          100L + i, "Mat_Potion_01", s, b, 1_000L, 1_000L,
          "10.1.0." + i, "10.2.0." + i, "ds-" + i, "db-" + i, 20_000L + i * 1_000L));
      check(seed.allowed() && seed.recordedToCleanBaseline(), "seed " + i + " allowed");
    }

    // 1. 正常复购零误杀：10 分钟内同一账号对以 ratio=1.0 单向连续购买 5 笔普通材料 -> 100% 放行
    for (int i = 1; i <= 5; i++) {
      DealEvaluation repeat = guard.validateAndRecordDeal(deal(
          200L + i, "Mat_Potion_01", 3001L, 3002L, 1_000L, 1_000L,
          "192.0.2.10", "198.51.100.20", "fp-seller", "fp-buyer", 30_000L + i * 5_000L));
      check(repeat.allowed() && repeat.decisionCode() == DecisionCode.ALLOWED,
          "fair-price one-way repeat purchase #" + i + " must be allowed");
    }

    // 2. 双向对倒（A->B, B->A, A->B）：即使公允价 1.0x，第 3 笔触发 BLOCK_PAIR_WASH_TRADE
    DealEvaluation bi1 = guard.validateAndRecordDeal(deal(
        301L, "Mat_Potion_01", 4001L, 4002L, 1_000L, 1_000L,
        "192.0.2.31", "198.51.100.32", "fp-a1", "fp-a2", 60_000L));
    DealEvaluation bi2 = guard.validateAndRecordDeal(deal(
        302L, "Mat_Potion_01", 4002L, 4001L, 1_000L, 1_000L,
        "198.51.100.32", "192.0.2.31", "fp-a2", "fp-a1", 61_000L));
    DealEvaluation bi3 = guard.validateAndRecordDeal(deal(
        303L, "Mat_Potion_01", 4001L, 4002L, 1_000L, 1_000L,
        "192.0.2.31", "198.51.100.32", "fp-a1", "fp-a2", 62_000L));
    check(bi1.allowed() && bi2.allowed(), "first 2 bidirectional deals allowed");
    check(!bi3.allowed() && bi3.decisionCode() == DecisionCode.BLOCK_PAIR_WASH_TRADE
        && Boolean.TRUE.equals(bi3.auditPayload().get("bidirectional")),
        "3rd bidirectional wash-trade deal must be blocked");

    // 3. 单向高频 + 显著价格偏离（>= 3.0x）：第 3 笔触发 BLOCK_PAIR_WASH_TRADE
    for (int i = 1; i <= 2; i++) {
      DealEvaluation d = guard.validateAndRecordDeal(deal(
          400L + i, "Mat_Potion_01", 5001L, 5002L, 3_500L, 1_000L,
          "192.0.2.41", "198.51.100.42", "fp-b1", "fp-b2", 70_000L + i * 1_000L));
      check(d.allowed(), "one-way 3.5x deal #" + i + " allowed before pair threshold");
    }
    DealEvaluation highAnomaly3 = guard.validateAndRecordDeal(deal(
        403L, "Mat_Potion_01", 5001L, 5002L, 3_500L, 1_000L,
        "192.0.2.41", "198.51.100.42", "fp-b1", "fp-b2", 73_000L));
    check(!highAnomaly3.allowed() && highAnomaly3.decisionCode() == DecisionCode.BLOCK_PAIR_WASH_TRADE,
        "3rd one-way deal with >=3.0x deviation must trigger BLOCK_PAIR_WASH_TRADE");

    // 4. 单向高频 + 显著低价倾销（<= 0.33x，ratio=4.0）：第 3 笔同样触发 BLOCK_PAIR_WASH_TRADE
    for (int i = 1; i <= 2; i++) {
      DealEvaluation d = guard.validateAndRecordDeal(deal(
          500L + i, "Mat_Potion_01", 5101L, 5102L, 250L, 1_000L,
          "192.0.2.51", "198.51.100.52", "fp-c1", "fp-c2", 80_000L + i * 1_000L));
      check(d.allowed(), "one-way 0.25x deal #" + i + " allowed before pair threshold");
    }
    DealEvaluation lowAnomaly3 = guard.validateAndRecordDeal(deal(
        503L, "Mat_Potion_01", 5101L, 5102L, 250L, 1_000L,
        "192.0.2.51", "198.51.100.52", "fp-c1", "fp-c2", 83_000L));
    check(!lowAnomaly3.allowed() && lowAnomaly3.decisionCode() == DecisionCode.BLOCK_PAIR_WASH_TRADE,
        "3rd one-way deal with <=0.33x dumping must trigger BLOCK_PAIR_WASH_TRADE");

    System.out.println("[L092] PASS testCompositePairWashTradeDecision");
  }

  private static void testBoundedMemoryAnd24HourTtlEviction() {
    // 1. WashTradeAntiPoisonGuard: 注入 5,500+ 不同 itemId 与账号对，验证上限与 24h TTL 清空
    L092_WashTradeAntiPoisonGuard washGuard = new L092_WashTradeAntiPoisonGuard(Config.defaults());
    long baseMs = 1_740_000_000_000L;
    for (int i = 0; i < 5_500; i++) {
      long sAcc = 100_000L + i * 2L;
      long bAcc = 100_001L + i * 2L;
      washGuard.validateAndRecordDeal(deal(
          10_000L + i, "LongRun_Item_" + i, sAcc, bAcc, 1_000L, 1_000L,
          "10.10.0.1", "10.10.0.2", "dev-s", "dev-b", baseMs + (i % 1_000)));
    }
    check(washGuard.cleanBucketCount() <= washGuard.config().maxBuckets(),
        "cleanPriceBuckets must stay <= maxBuckets (4096), actual=" + washGuard.cleanBucketCount());
    check(washGuard.pairWindowCount() <= washGuard.config().maxPairWindows(),
        "pairWindows must stay <= maxPairWindows (8192), actual=" + washGuard.pairWindowCount());

    // 推进模拟时钟 24 小时并写入 1 笔新成交 -> 过期条目全部清空，仅保留最新 1 条
    long after24hMs = baseMs + 24L * 3_600_000L + 5_000L;
    washGuard.validateAndRecordDeal(deal(
        99_999L, "Fresh_Item_After24h", 900_001L, 900_002L, 1_000L, 1_000L,
        "10.20.0.1", "10.20.0.2", "dev-f1", "dev-f2", after24hMs));
    check(washGuard.cleanBucketCount() == 1,
        "expired cleanPriceBuckets cleared after 24h, actual=" + washGuard.cleanBucketCount());
    check(washGuard.pairWindowCount() == 1,
        "expired pairWindows cleared after 24h, actual=" + washGuard.pairWindowCount());

    // 2. PennyFloodAndWindowGuard: 注入 9,000 不同卖家验证上限，推进 24h 后过期条目清空
    L092_PennyFloodAndWindowGuard pennyGuard = new L092_PennyFloodAndWindowGuard(Policy.defaults());
    long baseSec = 1_740_000_000L;
    for (int i = 0; i < 9_000; i++) {
      pennyGuard.checkAndRecordList(500_000L + i, 0L, 5_000L, baseSec + (i % 10));
    }
    check(pennyGuard.trackedAccountWindowCount() <= pennyGuard.policy().maxAccountWindows(),
        "windows must stay <= maxAccountWindows (8192), actual="
            + pennyGuard.trackedAccountWindowCount());

    long after24hSec = baseSec + 86_400L + 60L;
    pennyGuard.checkAndRecordList(999_999L, 0L, 5_000L, after24hSec);
    check(pennyGuard.trackedAccountWindowCount() == 1,
        "expired seller windows cleared after 24h, actual="
            + pennyGuard.trackedAccountWindowCount());

    System.out.println("[L092] PASS testBoundedMemoryAnd24HourTtlEviction");
  }

  public static void main(String[] args) {
    testColdStartHardBlockAndPriority();
    testCompositePairWashTradeDecision();
    testBoundedMemoryAnd24HourTtlEviction();
    System.out.println("PASS L092_GuardsColdStartPairTtlTest assertions=" + assertions);
  }
}

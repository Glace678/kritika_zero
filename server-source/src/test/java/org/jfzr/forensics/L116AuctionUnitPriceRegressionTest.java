/* 【模块职责】回归验证 L116 TransferEvent.quantity 与拍卖行按单价及渠道（REASON_AUCTION）评分逻辑。
 * 【上游入口与下游输出】独立 main 入口执行平价堆叠零误报、溢价堆叠真阳性、非拍卖边过滤与 9 参兼容断言。
 * 【线程模型与不变量】纯内存确定性单线程测试，不访问数据库、不修改任何持久化文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】保持只读断言与单价维度覆盖，修改后运行 python3 server-source/build.py 并执行本类。
 */

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.List;
import org.jfzr.forensics.L116ForensicsModels.AccountTaintResult;
import org.jfzr.forensics.L116ForensicsModels.AuctionOutlierHit;
import org.jfzr.forensics.L116ForensicsModels.ForensicsReport;
import org.jfzr.forensics.L116ForensicsModels.TransferEvent;

public final class L116AuctionUnitPriceRegressionTest {
  private static final long BASE_TS = 1_760_000_000_000L;
  private static final String ITEM_IRON_ORE = "iron_ore";

  private L116AuctionUnitPriceRegressionTest() {}

  public static void main(String[] args) {
    testFairPriceBulkStackZeroFalsePositive();
    testOverpricedBulkStackTruePositiveAndTotalAmountTaint();
    testNonAuctionItemEdgeFiltered();
    testNineArgConstructorCompatibilityAndQuantityValidation();
    System.out.println("L116AuctionUnitPriceRegressionTest ALL PASSED");
  }

  private static void testFairPriceBulkStackZeroFalsePositive() {
    List<TransferEvent> events = buildIronOreBaseline(20, 1L);
    // Establish co-graph link between guild crafter and friend via a normal trade.
    events.add(new TransferEvent(
        100L, BASE_TS + 50_000L, "crafter_a", "friend_b",
        "GOLD", 0L, "", 5_000L, L116ForensicsModels.REASON_TRADE, 1));
    // Fair-price 100x iron_ore bulk auction: unitPrice = 100,000 / 100 = 1,000 (1.0x median).
    events.add(new TransferEvent(
        101L, BASE_TS + 60_000L, "crafter_a", "friend_b",
        "GOLD", 500_001L, ITEM_IRON_ORE, 100_000L, L116ForensicsModels.REASON_AUCTION, 100));

    ForensicsReport report = L116RmtFlowGraphEngine.analyze(events);
    assertTrue(report.auctionOutliers().isEmpty(),
        "Fair-price 100x stacked auction must produce 0 auctionOutliers, got "
            + report.auctionOutliers().size());
    assertTrue(report.taintedAccounts().isEmpty(),
        "Fair-price 100x stacked auction must produce 0 taintedAccounts, got "
            + report.taintedAccounts().size());
  }

  private static void testOverpricedBulkStackTruePositiveAndTotalAmountTaint() {
    List<TransferEvent> events = buildIronOreBaseline(20, 1L);
    // Co-graph link via shared broker.
    events.add(new TransferEvent(
        200L, BASE_TS + 40_000L, "rmt_broker", "rmt_buyer",
        "GOLD", 0L, "", 5_000L, L116ForensicsModels.REASON_TRADE, 1));
    events.add(new TransferEvent(
        201L, BASE_TS + 45_000L, "rmt_broker", "rmt_seller",
        "GOLD", 0L, "", 5_000L, L116ForensicsModels.REASON_TRADE, 1));
    // 10x overpriced stacked auction: 10x iron_ore for 100,000 (unitPrice = 10,000 = 10x median).
    events.add(new TransferEvent(
        202L, BASE_TS + 60_000L, "rmt_buyer", "rmt_seller",
        "GOLD", 600_001L, ITEM_IRON_ORE, 100_000L, L116ForensicsModels.REASON_AUCTION, 10));
    // Downstream cashout to verify taint propagation preserves total gold amount (100,000).
    events.add(new TransferEvent(
        203L, BASE_TS + 90_000L, "rmt_seller", "rmt_mule",
        "GOLD", 0L, "", 100_000L, L116ForensicsModels.REASON_MAIL, 1));

    ForensicsReport report = L116RmtFlowGraphEngine.analyze(events);
    assertTrue(report.auctionOutliers().size() == 1,
        "10x overpriced 10-stack auction must produce 1 outlier, got "
            + report.auctionOutliers().size());
    AuctionOutlierHit hit = report.auctionOutliers().get(0);
    assertTrue(hit.txId() == 202L, "Expected outlier txId 202, got " + hit.txId());
    assertTrue(hit.salePrice() == 100_000L,
        "Expected total salePrice 100,000, got " + hit.salePrice());
    assertTrue(Math.abs(hit.itemMedianPrice() - 1_000.0) < 1e-6,
        "Expected unit median price 1,000, got " + hit.itemMedianPrice());
    assertTrue(Math.abs(hit.priceRatio() - 10.0) < 1e-6,
        "Expected unit price ratio 10.0, got " + hit.priceRatio());

    AccountTaintResult mule = findTaint(report, "rmt_mule");
    assertTrue(mule != null, "Expected downstream rmt_mule to be tainted");
    assertTrue(Math.abs(mule.totalObservedVolume() - 100_000.0) < 1e-6,
        "Taint propagation must conserve total amount 100,000, got " + mule.totalObservedVolume());
  }

  private static void testNonAuctionItemEdgeFiltered() {
    List<TransferEvent> events = buildIronOreBaseline(20, 1L);
    // Co-graph link between two players.
    events.add(new TransferEvent(
        300L, BASE_TS + 40_000L, "trader_a", "trader_b",
        "GOLD", 0L, "", 2_000L, L116ForensicsModels.REASON_TRADE, 1));
    // High-value face-to-face trade carrying itemId="iron_ore" (not an auction).
    events.add(new TransferEvent(
        301L, BASE_TS + 50_000L, "trader_a", "trader_b",
        "GOLD", 700_001L, ITEM_IRON_ORE, 100_000L, L116ForensicsModels.REASON_TRADE, 1));
    // High-value mail carrying itemId="iron_ore" (not an auction).
    events.add(new TransferEvent(
        302L, BASE_TS + 60_000L, "trader_a", "trader_b",
        "GOLD", 700_002L, ITEM_IRON_ORE, 100_000L, L116ForensicsModels.REASON_MAIL, 1));

    ForensicsReport report = L116RmtFlowGraphEngine.analyze(events);
    assertTrue(report.auctionOutliers().isEmpty(),
        "REASON_TRADE/REASON_MAIL with itemId must not trigger auctionOutliers, got "
            + report.auctionOutliers().size());
    assertTrue(report.taintedAccounts().isEmpty(),
        "Non-auction item transfers must not taint accounts, got "
            + report.taintedAccounts().size());

    TransferEvent auctionWithItem = new TransferEvent(
        310L, BASE_TS, "a", "b", "GOLD", 1L, ITEM_IRON_ORE, 1_000L,
        L116ForensicsModels.REASON_AUCTION, 1);
    TransferEvent auctionNoItem = new TransferEvent(
        311L, BASE_TS, "a", "b", "GOLD", 0L, "", 1_000L,
        L116ForensicsModels.REASON_AUCTION, 1);
    TransferEvent tradeWithItem = new TransferEvent(
        312L, BASE_TS, "a", "b", "GOLD", 2L, ITEM_IRON_ORE, 1_000L,
        L116ForensicsModels.REASON_TRADE, 1);
    assertTrue(auctionWithItem.isAuctionTransfer(),
        "REASON_AUCTION with non-empty itemId must be an auction transfer");
    assertTrue(!auctionNoItem.isAuctionTransfer(),
        "REASON_AUCTION with empty itemId must not be an auction transfer");
    assertTrue(!tradeWithItem.isAuctionTransfer(),
        "REASON_TRADE with non-empty itemId must not be an auction transfer");
  }

  private static void testNineArgConstructorCompatibilityAndQuantityValidation() {
    TransferEvent legacy = new TransferEvent(
        400L, BASE_TS, "legacy_buyer", "legacy_seller",
        "GOLD", 800_001L, ITEM_IRON_ORE, 1_000L, L116ForensicsModels.REASON_AUCTION);
    assertTrue(legacy.quantity() == 1,
        "9-arg TransferEvent constructor must default quantity to 1, got " + legacy.quantity());
    assertTrue(legacy.isAuctionTransfer(),
        "9-arg REASON_AUCTION TransferEvent with itemId must be an auction transfer");

    assertThrowsIllegalArgument(() -> new TransferEvent(
        401L, BASE_TS, "a", "b", "GOLD", 1L, ITEM_IRON_ORE, 1_000L,
        L116ForensicsModels.REASON_AUCTION, 0), "quantity=0 must fail");
    assertThrowsIllegalArgument(() -> new TransferEvent(
        402L, BASE_TS, "a", "b", "GOLD", 1L, ITEM_IRON_ORE, 1_000L,
        L116ForensicsModels.REASON_AUCTION, -5), "negative quantity must fail");
  }

  private static List<TransferEvent> buildIronOreBaseline(int count, long startTxId) {
    List<TransferEvent> events = new ArrayList<>(count + 8);
    for (int i = 0; i < count; i++) {
      events.add(new TransferEvent(
          startTxId + i,
          BASE_TS + i * 1_000L,
          "market_buyer_" + i,
          "market_seller_" + i,
          "GOLD",
          100_000L + i,
          ITEM_IRON_ORE,
          1_000L,
          L116ForensicsModels.REASON_AUCTION,
          1));
    }
    return events;
  }

  private static AccountTaintResult findTaint(ForensicsReport report, String accountId) {
    for (AccountTaintResult r : report.taintedAccounts()) {
      if (accountId.equals(r.accountId())) {
        return r;
      }
    }
    return null;
  }

  private static void assertThrowsIllegalArgument(Runnable action, String message) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError(message);
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}

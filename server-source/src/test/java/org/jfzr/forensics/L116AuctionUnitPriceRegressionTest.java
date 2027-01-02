/* 【模块职责】验证 L116 拍卖算子按单价（amount / quantity）与渠道操作码（REASON_AUCTION）评分的回归行为。
 * 【上游入口与下游输出】独立 main 入口构造平价堆叠、溢价堆叠、非拍卖物品边与 9 参构造器兼容性用例；全部通过返回退出码 0。
 * 【线程模型与不变量】纯内存只读确定性断言，零 SQL 与零外部状态修改。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 L116 拍卖模型或算子后，运行 python3 server-source/build.py 并执行本测试类。
 */

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.List;
import org.jfzr.forensics.L116ForensicsModels.AccountTaintResult;
import org.jfzr.forensics.L116ForensicsModels.AuctionOutlierHit;
import org.jfzr.forensics.L116ForensicsModels.ForensicsReport;
import org.jfzr.forensics.L116ForensicsModels.TransferEvent;

public final class L116AuctionUnitPriceRegressionTest {
  private static final long BASE_TS = 1_760_100_000_000L;
  private static final String ITEM_IRON_ORE = "iron_ore";

  private L116AuctionUnitPriceRegressionTest() {}

  public static void main(String[] args) {
    testFairPriceBulkStackZeroFalsePositive();
    testInflatedStackTruePositiveAndTotalAmountTaint();
    testNonAuctionItemEdgeFilteredOut();
    testNineArgConstructorCompatibilityAndQuantityValidation();
    System.out.println("L116AuctionUnitPriceRegressionTest ALL PASSED");
  }

  private static void testFairPriceBulkStackZeroFalsePositive() {
    List<TransferEvent> events = buildIronOreBaseline(20);
    long txId = 1_000L;
    // 共图好友之间先有普通交易连接，再按市价 1,000 单价批量购买 100 个铁矿（总额 100,000）
    events.add(new TransferEvent(
        txId++, BASE_TS + 100_000L, "guild_friend_a", "guild_friend_b",
        "GOLD", 0L, "", 2_000L, L116ForensicsModels.REASON_TRADE));
    events.add(new TransferEvent(
        txId, BASE_TS + 110_000L, "guild_friend_a", "guild_friend_b",
        "GOLD", 50_001L, ITEM_IRON_ORE, 100_000L,
        L116ForensicsModels.REASON_AUCTION, 100));

    ForensicsReport report = L116RmtFlowGraphEngine.analyze(events);
    assertTrue(report.auctionOutliers().isEmpty(),
        "平价 100x 堆叠不应触发拍卖离群，实际=" + report.auctionOutliers().size());
    assertTrue(report.taintedAccounts().isEmpty(),
        "平价 100x 堆叠不应产生污点账号，实际=" + report.taintedAccounts().size());
  }

  private static void testInflatedStackTruePositiveAndTotalAmountTaint() {
    List<TransferEvent> events = buildIronOreBaseline(20);
    long txId = 2_000L;
    // 共图工作室账号以 10 倍单价（10,000 vs 1,000）拍卖 10 个铁矿转移 100,000 黑金
    events.add(new TransferEvent(
        txId++, BASE_TS + 200_000L, "rmt_broker", "rmt_buyer",
        "GOLD", 0L, "", 5_000L, L116ForensicsModels.REASON_TRADE));
    events.add(new TransferEvent(
        txId++, BASE_TS + 205_000L, "rmt_broker", "rmt_seller",
        "GOLD", 0L, "", 5_000L, L116ForensicsModels.REASON_TRADE));
    long outlierTxId = txId++;
    events.add(new TransferEvent(
        outlierTxId, BASE_TS + 210_000L, "rmt_buyer", "rmt_seller",
        "GOLD", 60_001L, ITEM_IRON_ORE, 100_000L,
        L116ForensicsModels.REASON_AUCTION, 10));
    // 下游提现账号收到全部 100,000 总额，验证污点传播按总额计算
    events.add(new TransferEvent(
        txId, BASE_TS + 220_000L, "rmt_seller", "rmt_mule",
        "GOLD", 0L, "", 100_000L, L116ForensicsModels.REASON_MAIL));

    ForensicsReport report = L116RmtFlowGraphEngine.analyze(events);
    assertTrue(report.auctionOutliers().size() == 1,
        "10x 溢价堆叠应稳定检出 1 条拍卖离群，实际=" + report.auctionOutliers().size());
    AuctionOutlierHit hit = report.auctionOutliers().get(0);
    assertTrue(hit.txId() == outlierTxId, "命中 txId 应为溢价拍卖边");
    assertTrue(hit.salePrice() == 100_000L, "salePrice 应保留总成交额 100,000，实际=" + hit.salePrice());
    assertTrue(Math.abs(hit.itemMedianPrice() - 1_000.0) < 1e-6,
        "单价中位数应为 1,000，实际=" + hit.itemMedianPrice());
    assertTrue(Math.abs(hit.priceRatio() - 10.0) < 1e-6,
        "单价溢价倍数应为 10.0，实际=" + hit.priceRatio());

    AccountTaintResult muleTaint = findTaint(report.taintedAccounts(), "rmt_mule");
    assertTrue(muleTaint != null, "下游账号 rmt_mule 应被污点传播命中");
    assertTrue(Math.abs(muleTaint.totalObservedVolume() - 100_000.0) < 1e-6,
        "污点传播应按总金额 100,000 计算资金池，实际=" + muleTaint.totalObservedVolume());
  }

  private static void testNonAuctionItemEdgeFilteredOut() {
    List<TransferEvent> events = buildIronOreBaseline(20);
    long txId = 3_000L;
    // 共图玩家通过面对面交易与邮件转移携带 itemId="iron_ore" 的高额金币
    events.add(new TransferEvent(
        txId++, BASE_TS + 300_000L, "trade_p1", "trade_p2",
        "GOLD", 0L, "", 1_000L, L116ForensicsModels.REASON_TRADE));
    TransferEvent tradeWithItem = new TransferEvent(
        txId++, BASE_TS + 310_000L, "trade_p1", "trade_p2",
        "GOLD", 70_001L, ITEM_IRON_ORE, 100_000L,
        L116ForensicsModels.REASON_TRADE, 1);
    TransferEvent mailWithItem = new TransferEvent(
        txId, BASE_TS + 320_000L, "trade_p1", "trade_p2",
        "GOLD", 70_002L, ITEM_IRON_ORE, 100_000L,
        L116ForensicsModels.REASON_MAIL, 1);
    events.add(tradeWithItem);
    events.add(mailWithItem);

    assertTrue(!tradeWithItem.isAuctionTransfer(), "REASON_TRADE 不应判定为拍卖边");
    assertTrue(!mailWithItem.isAuctionTransfer(), "REASON_MAIL 不应判定为拍卖边");
    TransferEvent auctionNoItem = new TransferEvent(
        9_001L, BASE_TS, "a", "b", "GOLD", 0L, "", 1_000L,
        L116ForensicsModels.REASON_AUCTION, 1);
    assertTrue(!auctionNoItem.isAuctionTransfer(), "空 itemId 不应判定为拍卖边");
    TransferEvent auctionWithItem = new TransferEvent(
        9_002L, BASE_TS, "a", "b", "GOLD", 1L, ITEM_IRON_ORE, 1_000L,
        L116ForensicsModels.REASON_AUCTION, 1);
    assertTrue(auctionWithItem.isAuctionTransfer(), "REASON_AUCTION 且非空 itemId 应判定为拍卖边");

    ForensicsReport report = L116RmtFlowGraphEngine.analyze(events);
    assertTrue(report.auctionOutliers().isEmpty(),
        "非拍卖渠道携带 itemId 的高额交易不应触发 auctionOutliers，实际=" + report.auctionOutliers().size());
    assertTrue(report.taintedAccounts().isEmpty(),
        "非拍卖渠道高额交易不应产生污点账号，实际=" + report.taintedAccounts().size());
  }

  private static void testNineArgConstructorCompatibilityAndQuantityValidation() {
    TransferEvent legacy = new TransferEvent(
        4_001L, BASE_TS, "legacy_buyer", "legacy_seller",
        "GOLD", 80_001L, ITEM_IRON_ORE, 1_000L, L116ForensicsModels.REASON_AUCTION);
    assertTrue(legacy.quantity() == 1, "9 参旧构造器应默认 quantity=1，实际=" + legacy.quantity());
    assertTrue(legacy.isAuctionTransfer(), "9 参旧构造器拍卖事件应满足 isAuctionTransfer()");

    assertIllegalQuantity(0);
    assertIllegalQuantity(-5);
  }

  private static void assertIllegalQuantity(int invalidQuantity) {
    boolean threw = false;
    try {
      new TransferEvent(
          4_002L, BASE_TS, "acc_a", "acc_b",
          "GOLD", 80_002L, ITEM_IRON_ORE, 1_000L,
          L116ForensicsModels.REASON_AUCTION, invalidQuantity);
    } catch (IllegalArgumentException expected) {
      threw = true;
    }
    assertTrue(threw, "quantity=" + invalidQuantity + " 应抛出 IllegalArgumentException");
  }

  private static List<TransferEvent> buildIronOreBaseline(int sampleCount) {
    List<TransferEvent> events = new ArrayList<>(sampleCount + 8);
    for (int i = 0; i < sampleCount; i++) {
      events.add(new TransferEvent(
          i + 1L, BASE_TS + i * 1_000L,
          "market_buyer_" + i, "market_seller_" + i,
          "GOLD", 10_000L + i, ITEM_IRON_ORE, 1_000L,
          L116ForensicsModels.REASON_AUCTION, 1));
    }
    return events;
  }

  private static AccountTaintResult findTaint(List<AccountTaintResult> results, String accountId) {
    for (AccountTaintResult result : results) {
      if (accountId.equals(result.accountId())) {
        return result;
      }
    }
    return null;
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}

/* 【模块职责】验证 L116 污点稀释守恒方程、合法副本金币分母注入、种子节点锚定与真实下游召回回归。
 * 【上游入口与下游输出】独立 main 入口构造四类边界场景并调用 L116RmtFlowGraphEngine；全部通过则退出码 0，失败抛 AssertionError。
 * 【线程模型与不变量】纯内存确定性测试，不访问 SQLite，不修改存量文件或外部状态。
 * 【安全修改指南（供人类与轻量 AI 阅读）】勿放宽 innocent_player < 0.001 与种子锚定断言，修改后运行 python3 server-source/build.py 并执行本类。
 */

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import org.jfzr.forensics.L116ForensicsModels.AccountTaintResult;
import org.jfzr.forensics.L116ForensicsModels.ForensicsConfig;
import org.jfzr.forensics.L116ForensicsModels.ForensicsReport;
import org.jfzr.forensics.L116ForensicsModels.TransferEvent;

public final class L116TaintDilutionTest {
  private static final long BASE_TS = 1_760_000_000_000L;
  private static final double EPSILON = 1e-9;

  private L116TaintDilutionTest() {}

  public static void main(String[] args) {
    testCleanInflowDilutesPriorTaint();
    testLegitimateGoldDenominatorInjection();
    testSeedNodeAnchoredAgainstCleanInflow();
    testHighTaintDownstreamStillReported();
    System.out.println("L116TaintDilutionTest ALL PASSED");
  }

  /** 场景 1：小额黑金先入、大额干净流水后入，非种子节点 taintRatio 必须实时稀释且不残留 TAINT_DOWNSTREAM。 */
  private static void testCleanInflowDilutesPriorTaint() {
    List<TransferEvent> events = new ArrayList<>();
    long[] txSeq = new long[] {1L};
    String hub = addStarHubSeed(events, txSeq, "rmt_hub_s1");

    events.add(new TransferEvent(
        txSeq[0]++, BASE_TS + 200_000L, hub, "innocent_player",
        "GOLD", 0L, "", 1_000L, L116ForensicsModels.REASON_MAIL));
    events.add(new TransferEvent(
        txSeq[0]++, BASE_TS + 300_000L, "clean_friend", "innocent_player",
        "GOLD", 0L, "", 1_000_000L, L116ForensicsModels.REASON_TRADE));

    ForensicsReport defaultReport = L116RmtFlowGraphEngine.analyze(events);
    assertTrue(findTaint(defaultReport, "innocent_player") == null,
        "默认阈值下 innocent_player 被大额干净流水稀释后不应出现在 taintedAccounts");
    assertTrue(!hasEvidenceNode(defaultReport, "innocent_player"),
        "默认阈值下 innocent_player 不应残留于证据子图");

    ForensicsReport lowThresholdReport = L116RmtFlowGraphEngine.analyze(events, lowThresholdConfig());
    AccountTaintResult innocent = findTaint(lowThresholdReport, "innocent_player");
    assertTrue(innocent != null, "低阈值探针应能观测到 innocent_player 的真实残留占比");
    double expectedRatio = 850.0 / 1_001_000.0;
    assertTrue(innocent.taintRatio() < 0.001,
        String.format(Locale.ROOT, "innocent_player taintRatio 应 < 0.001，实际=%.6f", innocent.taintRatio()));
    assertTrue(Math.abs(innocent.taintRatio() - expectedRatio) < 1e-7,
        String.format(Locale.ROOT, "期望 taintRatio=%.8f，实际=%.8f", expectedRatio, innocent.taintRatio()));
  }

  /** 场景 2：复现场景（10,000,000 副本产出 + 1,000 黑金 + 1,000,000 干净转账），验证 Map 注入与 system:stage_clear 自动汇总。 */
  private static void testLegitimateGoldDenominatorInjection() {
    List<TransferEvent> baseEvents = new ArrayList<>();
    long[] txSeq = new long[] {1000L};
    String hub = addStarHubSeed(baseEvents, txSeq, "rmt_hub_s2");

    baseEvents.add(new TransferEvent(
        txSeq[0]++, BASE_TS + 200_000L, hub, "innocent_player",
        "GOLD", 0L, "", 1_000L, L116ForensicsModels.REASON_MAIL));
    baseEvents.add(new TransferEvent(
        txSeq[0]++, BASE_TS + 300_000L, "clean_friend", "innocent_player",
        "GOLD", 0L, "", 1_000_000L, L116ForensicsModels.REASON_TRADE));

    Map<String, Long> legitGold = Map.of("innocent_player", 10_000_000L);
    ForensicsReport injectedDefault =
        L116RmtFlowGraphEngine.analyze(baseEvents, legitGold, ForensicsConfig.defaults());
    assertTrue(findTaint(injectedDefault, "innocent_player") == null,
        "注入 legitimateGoldByAccount 后 innocent_player 不应触发 TAINT_DOWNSTREAM");

    ForensicsReport injectedLow =
        L116RmtFlowGraphEngine.analyze(baseEvents, legitGold, lowThresholdConfig());
    AccountTaintResult innocent = findTaint(injectedLow, "innocent_player");
    assertTrue(innocent != null, "低阈值探针应观测到注入分母后的 innocent_player");
    double expectedRatio = 850.0 / 11_001_000.0;
    assertTrue(innocent.taintRatio() < 0.001,
        String.format(Locale.ROOT, "注入合法副本产出后 taintRatio 应 < 0.001，实际=%.8f", innocent.taintRatio()));
    assertTrue(Math.abs(innocent.taintRatio() - expectedRatio) < 1e-8,
        String.format(Locale.ROOT, "期望 taintRatio=%.10f，实际=%.10f", expectedRatio, innocent.taintRatio()));

    List<TransferEvent> withStageClear = new ArrayList<>(baseEvents);
    withStageClear.add(new TransferEvent(
        txSeq[0]++, BASE_TS + 50_000L, "system:stage_clear", "innocent_player",
        "GOLD", 0L, "", 10_000_000L, 0x3BBF));
    ForensicsReport autoDefault = L116RmtFlowGraphEngine.analyze(withStageClear);
    assertTrue(autoDefault.edgeCount() == injectedDefault.edgeCount(),
        "system:stage_clear 边不应进入拓扑图边集");
    assertTrue(findTaint(autoDefault, "innocent_player") == null,
        "自动汇总 system:stage_clear 后 innocent_player 不应触发告警");

    ForensicsReport autoLow = L116RmtFlowGraphEngine.analyze(withStageClear, lowThresholdConfig());
    AccountTaintResult autoInnocent = findTaint(autoLow, "innocent_player");
    assertTrue(autoInnocent != null && Math.abs(autoInnocent.taintRatio() - expectedRatio) < 1e-8,
        "system:stage_clear 自动汇总与显式 Map 注入应得出完全一致的 taintRatio");

    List<TransferEvent> shuffled = new ArrayList<>(withStageClear);
    Collections.shuffle(shuffled, new Random(116L));
    ForensicsReport shuffledReport = L116RmtFlowGraphEngine.analyze(shuffled, lowThresholdConfig());
    assertTrue(autoLow.equals(shuffledReport), "打乱输入顺序后结果必须保持 100% 确定性一致");
  }

  /** 场景 3：种子黑金节点收到干净资金及拥有合法副本产出时，仍保持 ratio=1.0 不被洗白。 */
  private static void testSeedNodeAnchoredAgainstCleanInflow() {
    List<TransferEvent> events = new ArrayList<>();
    long[] txSeq = new long[] {2000L};
    String hub = addStarHubSeed(events, txSeq, "rmt_hub_s3");

    events.add(new TransferEvent(
        txSeq[0]++, BASE_TS + 250_000L, "clean_small_sender", hub,
        "GOLD", 0L, "", 50_000L, L116ForensicsModels.REASON_TRADE));
    events.add(new TransferEvent(
        txSeq[0]++, BASE_TS + 350_000L, hub, "rmt_mule_s3",
        "GOLD", 0L, "", 500_000L, L116ForensicsModels.REASON_TRADE));

    String[] wash = new String[] {"wash_s3_0", "wash_s3_1", "wash_s3_2"};
    for (int i = 0; i < wash.length; i++) {
      events.add(new TransferEvent(
          txSeq[0]++, BASE_TS + 400_000L + i * 10_000L, wash[i], wash[(i + 1) % wash.length],
          "GOLD", 0L, "", 500_000L - i * 10_000L, L116ForensicsModels.REASON_TRADE));
    }
    events.add(new TransferEvent(
        txSeq[0]++, BASE_TS + 500_000L, "clean_whale", wash[0],
        "GOLD", 0L, "", 50_000_000L, L116ForensicsModels.REASON_TRADE));

    Map<String, Long> legitGold = Map.of(hub, 20_000_000L, wash[0], 20_000_000L);
    ForensicsReport report =
        L116RmtFlowGraphEngine.analyze(events, legitGold, ForensicsConfig.defaults());
    AccountTaintResult hubResult = findTaint(report, hub);
    assertTrue(hubResult != null, "种子黑金中心节点必须保持在 taintedAccounts 中");
    assertTrue(Math.abs(hubResult.taintRatio() - 1.0) < EPSILON,
        "种子黑金节点 taintRatio 必须锚定为 1.0，实际=" + hubResult.taintRatio());
    assertTrue(hubResult.hopDistance() == 0 && hubResult.seedReasons().contains("STAR_HUB"),
        "种子黑金节点应保留 hop=0 与 STAR_HUB 标签");

    AccountTaintResult washResult = findTaint(report, wash[0]);
    assertTrue(washResult != null && Math.abs(washResult.taintRatio() - 1.0) < EPSILON
        && washResult.seedReasons().contains("WASH_CYCLE"),
        "闭环洗金种子节点收到大额干净流水后 taintRatio 仍必须锚定为 1.0");

    AccountTaintResult muleResult = findTaint(report, "rmt_mule_s3");
    assertTrue(muleResult != null && muleResult.taintRatio() >= 0.80,
        "被锚定种子节点外转给下游洗钱号时，下游仍应命中高污点占比");
  }

  /** 场景 4：真实黑金高占比下游（含多跳与少量正常资金混入）仍稳定命中 TAINT_DOWNSTREAM 且保留证据边。 */
  private static void testHighTaintDownstreamStillReported() {
    List<TransferEvent> events = new ArrayList<>();
    long[] txSeq = new long[] {3000L};
    String hub = addStarHubSeed(events, txSeq, "rmt_hub_s4");

    events.add(new TransferEvent(
        txSeq[0]++, BASE_TS + 200_000L, hub, "rmt_cashout_1",
        "GOLD", 0L, "", 800_000L, L116ForensicsModels.REASON_TRADE));
    events.add(new TransferEvent(
        txSeq[0]++, BASE_TS + 250_000L, "clean_small", "rmt_cashout_1",
        "GOLD", 0L, "", 100_000L, L116ForensicsModels.REASON_TRADE));
    events.add(new TransferEvent(
        txSeq[0]++, BASE_TS + 300_000L, "rmt_cashout_1", "rmt_cashout_2",
        "GOLD", 0L, "", 600_000L, L116ForensicsModels.REASON_MAIL));

    Map<String, Long> legitGold = Map.of("rmt_cashout_1", 50_000L);
    ForensicsReport report =
        L116RmtFlowGraphEngine.analyze(events, legitGold, ForensicsConfig.defaults());

    AccountTaintResult hop1 = findTaint(report, "rmt_cashout_1");
    assertTrue(hop1 != null, "高占比下游 rmt_cashout_1 必须命中 taintedAccounts");
    assertTrue(hop1.hopDistance() == 1 && hop1.seedReasons().contains("TAINT_DOWNSTREAM"),
        "rmt_cashout_1 应为 hop=1 且携带 TAINT_DOWNSTREAM 标签");
    double expectedHop1 = 680_000.0 / 950_000.0;
    assertTrue(Math.abs(hop1.taintRatio() - expectedHop1) < 1e-6,
        String.format(Locale.ROOT, "rmt_cashout_1 期望 ratio=%.6f，实际=%.6f", expectedHop1, hop1.taintRatio()));

    AccountTaintResult hop2 = findTaint(report, "rmt_cashout_2");
    assertTrue(hop2 != null && hop2.hopDistance() == 2
        && hop2.seedReasons().contains("TAINT_DOWNSTREAM"),
        "二级高占比下游 rmt_cashout_2 必须命中 TAINT_DOWNSTREAM 且 hop=2");
    assertTrue(hasEvidenceEdge(report, hub, "rmt_cashout_1")
        && hasEvidenceEdge(report, "rmt_cashout_1", "rmt_cashout_2"),
        "高占比下游传播链必须保留完整 TAINT_FLOW 证据边");
  }

  private static String addStarHubSeed(List<TransferEvent> events, long[] txSeq, String hub) {
    for (int i = 0; i < 20; i++) {
      events.add(new TransferEvent(
          txSeq[0]++, BASE_TS + i * 1_000L, hub + "_bot_" + i, hub,
          "GOLD", 0L, "", 100_000L, L116ForensicsModels.REASON_MAIL));
    }
    return hub;
  }

  private static ForensicsConfig lowThresholdConfig() {
    ForensicsConfig d = ForensicsConfig.defaults();
    return new ForensicsConfig(
        d.ignoreSystemAccounts(), d.starMinUniqueSources(), d.starMinInOutRatio(),
        d.starMinNetInflowRatio(), d.starMaxInflowGini(), d.maxCycleHops(),
        d.cycleMaxWindowMs(), d.cycleMinRetentionRatio(), d.cycleMinAmount(),
        d.maxCyclesPerScc(), d.auctionMinItemSamples(), d.auctionMadMultiplier(),
        d.auctionMinPriceRatio(), d.auctionJunkMaxMedianPrice(), d.taintDecayFactor(),
        d.maxTaintHops(), 1e-9, d.maxEvidenceNodes(), d.maxEvidenceEdges());
  }

  private static AccountTaintResult findTaint(ForensicsReport report, String accountId) {
    for (AccountTaintResult result : report.taintedAccounts()) {
      if (accountId.equals(result.accountId())) {
        return result;
      }
    }
    return null;
  }

  private static boolean hasEvidenceNode(ForensicsReport report, String accountId) {
    return report.evidenceSubgraph().nodes().stream()
        .anyMatch(node -> accountId.equals(node.accountId()));
  }

  private static boolean hasEvidenceEdge(ForensicsReport report, String src, String dst) {
    return report.evidenceSubgraph().edges().stream()
        .anyMatch(edge -> src.equals(edge.sourceAccount()) && dst.equals(edge.sinkAccount()));
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}

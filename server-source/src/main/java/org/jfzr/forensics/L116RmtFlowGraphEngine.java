/* 【模块职责】L116 纯 Java 21 批处理只读 RMT 资金流向图谱取证引擎主入口，编排构图与四大确定性算子。
 * 【上游入口与下游输出】上游接收只读 TransferEvent 列表与 ForensicsConfig；下游输出 ForensicsReport 与确定性 JSON。
 * 【线程模型与不变量】无实例可变状态，单次调用纯内存只读计算，严禁任何写库 SQL 或封号/资产变更调用。
 * 【安全修改指南（供人类与轻量 AI 阅读）】保持只读边界与零外部依赖，修改后运行 python3 server-source/build.py 与 L116RmtFlowGraphEngineTest。
 */

package org.jfzr.forensics;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.forensics.L116CycleDetector.CycleDetectionResult;
import org.jfzr.forensics.L116ForensicsModels.AuctionOutlierHit;
import org.jfzr.forensics.L116ForensicsModels.ForensicsConfig;
import org.jfzr.forensics.L116ForensicsModels.ForensicsReport;
import org.jfzr.forensics.L116ForensicsModels.StarHubHit;
import org.jfzr.forensics.L116ForensicsModels.TransferEvent;
import org.jfzr.forensics.L116TaintPropagator.TaintOutcome;

public final class L116RmtFlowGraphEngine {
  private static final String STAGE_CLEAR_SOURCE = "system:stage_clear";
  private static final String ASSET_GOLD = "GOLD";

  private L116RmtFlowGraphEngine() {}

  public static ForensicsReport analyze(List<TransferEvent> events) {
    return analyze(events, Map.of(), ForensicsConfig.defaults());
  }

  public static ForensicsReport analyze(List<TransferEvent> events, ForensicsConfig config) {
    return analyze(events, Map.of(), config);
  }

  public static ForensicsReport analyze(
      List<TransferEvent> events,
      Map<String, Long> legitimateGoldByAccount,
      ForensicsConfig config) {
    Objects.requireNonNull(events, "events must not be null");
    Objects.requireNonNull(config, "config must not be null");

    L116FlowGraph graph = L116FlowGraph.build(events, config);
    Map<String, Long> effectiveLegitGold =
        collectLegitimateGold(events, legitimateGoldByAccount, config.ignoreSystemAccounts());
    List<StarHubHit> starHubs = L116RiskOperators.detectStarHubs(graph, config);
    CycleDetectionResult cycleResult = L116CycleDetector.detect(graph, config);
    List<AuctionOutlierHit> auctionOutliers = L116RiskOperators.detectAuctionOutliers(
        graph, config, starHubs, cycleResult.cycles());
    TaintOutcome taintOutcome = L116TaintPropagator.propagate(
        graph, config, starHubs, cycleResult.cycles(), auctionOutliers, effectiveLegitGold);

    return new ForensicsReport(
        events.size(),
        graph.nodeCount,
        graph.edgeCount,
        cycleResult.nonTrivialSccCount(),
        starHubs,
        cycleResult.cycles(),
        auctionOutliers,
        taintOutcome.taintedAccounts(),
        taintOutcome.evidenceSubgraph());
  }

  private static Map<String, Long> collectLegitimateGold(
      List<TransferEvent> events,
      Map<String, Long> legitimateGoldByAccount,
      boolean ignoreSystemAccounts) {
    Map<String, Long> merged = new HashMap<>();
    mergeExplicitLegitimateGold(legitimateGoldByAccount, merged);
    if (ignoreSystemAccounts) {
      mergeStageClearGold(events, merged);
    }
    return merged;
  }

  private static void mergeExplicitLegitimateGold(
      Map<String, Long> legitimateGoldByAccount, Map<String, Long> merged) {
    if (legitimateGoldByAccount == null || legitimateGoldByAccount.isEmpty()) {
      return;
    }
    for (Map.Entry<String, Long> entry : legitimateGoldByAccount.entrySet()) {
      String account = entry.getKey();
      Long amount = entry.getValue();
      if (account != null && !account.isEmpty() && amount != null && amount > 0L) {
        merged.merge(account, amount, L116RmtFlowGraphEngine::saturatingAdd);
      }
    }
  }

  private static void mergeStageClearGold(List<TransferEvent> events, Map<String, Long> merged) {
    for (TransferEvent ev : events) {
      if (STAGE_CLEAR_SOURCE.equals(ev.sourceAccount())
          && ASSET_GOLD.equals(ev.assetType())
          && ev.amount() > 0L) {
        merged.merge(ev.sinkAccount(), ev.amount(), L116RmtFlowGraphEngine::saturatingAdd);
      }
    }
  }

  private static long saturatingAdd(long a, long b) {
    long sum = a + b;
    return sum < 0L ? Long.MAX_VALUE : sum;
  }

  public static String toJson(ForensicsReport report) {
    Objects.requireNonNull(report, "report must not be null");
    return L116JsonWriter_PR1498.writeReport(report);
  }
}

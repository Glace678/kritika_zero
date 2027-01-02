/* 【模块职责】验证 L116CycleDetector 在多重边干扰、2-6 跳洗金闭环、高密度 SCC 预算收敛与输入乱序确定性下的只读回归行为。
 * 【上游入口与下游输出】独立 main 入口构造纯内存 TransferEvent 场景调用 L116RmtFlowGraphEngine；通过即零退出码，失败抛 AssertionError。
 * 【线程模型与不变量】固定随机种子可复现，纯内存只读校验，不访问 SQLite，不修改任何存量状态。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 L116CycleDetector 后运行 python3 server-source/build.py 并执行本类与 L116RmtFlowGraphEngineTest。
 */

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.Set;
import org.jfzr.forensics.L116ForensicsModels.AccountTaintResult;
import org.jfzr.forensics.L116ForensicsModels.ForensicsConfig;
import org.jfzr.forensics.L116ForensicsModels.ForensicsReport;
import org.jfzr.forensics.L116ForensicsModels.TransferEvent;
import org.jfzr.forensics.L116ForensicsModels.WashCycleHit;

public final class L116CycleMultigraphRegressionTest {
  private static final long BASE_TS = 1_760_100_000_000L;
  private static final long MAX_FIFTY_DECOY_MS = 50L;
  private static final long MAX_DENSE_SCC_MS = 500L;

  private L116CycleMultigraphRegressionTest() {}

  public static void main(String[] args) {
    testSingleHighDecoyEdgeOnFourHopCycle();
    testLowAndLateTightDecoyEdges();
    testTwoToSixHopCyclesWithLeadingDecoys();
    testFiftyRandomDecoysRecallAndLatency();
    testHighDensityMultigraphBudgetConvergence();
    testShuffleDeterminism();
    System.out.println("L116CycleMultigraphRegressionTest ALL PASSED");
  }

  private static void testSingleHighDecoyEdgeOnFourHopCycle() {
    List<TransferEvent> events = new ArrayList<>();
    events.add(trade(1L, BASE_TS, "wash_A", "wash_B", 100_000L));
    events.add(trade(2L, BASE_TS + 2_000L, "wash_B", "wash_C", 130_000L));
    events.add(trade(3L, BASE_TS + 10_000L, "wash_B", "wash_C", 98_000L));
    events.add(trade(4L, BASE_TS + 20_000L, "wash_C", "wash_D", 95_000L));
    events.add(trade(5L, BASE_TS + 30_000L, "wash_D", "wash_A", 90_000L));

    ForensicsReport report = L116RmtFlowGraphEngine.analyze(events);
    assertTrue(report.washCycles().size() == 1,
        "Expected 1 wash cycle with leading high decoy, got " + report.washCycles().size());
    WashCycleHit hit = report.washCycles().get(0);
    assertTrue(hit.hopCount() == 4, "Expected 4-hop cycle, got " + hit.hopCount());
    assertTrue(hit.txIds().contains(3L) && !hit.txIds().contains(2L),
        "Expected real edge txId 3 instead of decoy txId 2: " + hit.txIds());
    assertAllWashNodesTainted(report, List.of("wash_A", "wash_B", "wash_C", "wash_D"));
  }

  private static void testLowAndLateTightDecoyEdges() {
    List<TransferEvent> lowDecoyEvents = List.of(
        trade(11L, BASE_TS, "wash_A", "wash_B", 100_000L),
        trade(12L, BASE_TS + 2_000L, "wash_B", "wash_C", 72_000L),
        trade(13L, BASE_TS + 10_000L, "wash_B", "wash_C", 98_000L),
        trade(14L, BASE_TS + 20_000L, "wash_C", "wash_D", 95_000L),
        trade(15L, BASE_TS + 30_000L, "wash_D", "wash_A", 90_000L));
    ForensicsReport lowReport = L116RmtFlowGraphEngine.analyze(lowDecoyEvents);
    assertTrue(lowReport.washCycles().size() == 1,
        "Expected 1 wash cycle with leading low decoy, got " + lowReport.washCycles().size());
    assertAllWashNodesTainted(lowReport, List.of("wash_A", "wash_B", "wash_C", "wash_D"));

    List<TransferEvent> lateTightEvents = List.of(
        trade(21L, BASE_TS, "wash_A", "wash_B", 100_000L),
        trade(22L, BASE_TS + 50_000L, "wash_B", "wash_C", 100_000L),
        trade(23L, BASE_TS + 10_000L, "wash_B", "wash_C", 98_000L),
        trade(24L, BASE_TS + 20_000L, "wash_C", "wash_D", 95_000L),
        trade(25L, BASE_TS + 30_000L, "wash_D", "wash_A", 90_000L));
    ForensicsReport lateReport = L116RmtFlowGraphEngine.analyze(lateTightEvents);
    assertTrue(lateReport.washCycles().size() == 1,
        "Expected 1 wash cycle with late tight decoy, got " + lateReport.washCycles().size());
    assertAllWashNodesTainted(lateReport, List.of("wash_A", "wash_B", "wash_C", "wash_D"));
  }

  private static void testTwoToSixHopCyclesWithLeadingDecoys() {
    ForensicsConfig defaults = ForensicsConfig.defaults();
    ForensicsConfig sixHopConfig = new ForensicsConfig(
        defaults.ignoreSystemAccounts(),
        defaults.starMinUniqueSources(),
        defaults.starMinInOutRatio(),
        defaults.starMinNetInflowRatio(),
        defaults.starMaxInflowGini(),
        6,
        defaults.cycleMaxWindowMs(),
        defaults.cycleMinRetentionRatio(),
        defaults.cycleMinAmount(),
        defaults.maxCyclesPerScc(),
        defaults.auctionMinItemSamples(),
        defaults.auctionMadMultiplier(),
        defaults.auctionMinPriceRatio(),
        defaults.auctionJunkMaxMedianPrice(),
        defaults.taintDecayFactor(),
        defaults.maxTaintHops(),
        defaults.taintReportThreshold(),
        defaults.maxEvidenceNodes(),
        defaults.maxEvidenceEdges());

    for (int hops = 2; hops <= 6; hops++) {
      List<TransferEvent> events = buildHopCycleWithDecoy(hops);
      ForensicsConfig cfg = hops <= 5 ? defaults : sixHopConfig;
      ForensicsReport report = L116RmtFlowGraphEngine.analyze(events, cfg);
      assertTrue(report.washCycles().size() == 1,
          "Expected 1 cycle for " + hops + "-hop ring, got " + report.washCycles().size());
      assertTrue(report.washCycles().get(0).hopCount() == hops,
          "Expected hopCount=" + hops + ", got " + report.washCycles().get(0).hopCount());
    }
  }

  private static List<TransferEvent> buildHopCycleWithDecoy(int hops) {
    List<TransferEvent> events = new ArrayList<>();
    long txId = 100L * hops;
    long amt = 100_000L;
    for (int i = 0; i < hops; i++) {
      String u = "ring_" + hops + "_" + i;
      String v = "ring_" + hops + "_" + ((i + 1) % hops);
      long ts = BASE_TS + i * 10_000L;
      if (i == 1) {
        events.add(trade(txId++, ts - 5_000L, u, v, 135_000L));
        events.add(trade(txId++, ts - 3_000L, u, v, 71_000L));
      }
      events.add(trade(txId++, ts, u, v, amt));
      amt -= 2_000L;
    }
    return events;
  }

  private static void testFiftyRandomDecoysRecallAndLatency() {
    List<TransferEvent> events = buildFiftyDecoyDataset(new Random(20270101L));

    // Warm up JIT before measuring single analysis latency.
    ForensicsReport warmup = L116RmtFlowGraphEngine.analyze(events);
    long startNs = System.nanoTime();
    ForensicsReport report = L116RmtFlowGraphEngine.analyze(events);
    long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;

    assertTrue(warmup.equals(report), "Warmup and timed 50-decoy reports must match");
    assertTrue(report.washCycles().size() == 1,
        "Expected 1 wash cycle with 50 decoys, got " + report.washCycles().size());
    assertAllWashNodesTainted(report, List.of("wash_A", "wash_B", "wash_C", "wash_D"));
    assertTrue(elapsedMs < MAX_FIFTY_DECOY_MS,
        "50-decoy analysis exceeded 50ms budget: " + elapsedMs + "ms");
    System.out.printf(Locale.ROOT,
        "FIFTY_DECOY_REGRESSION: cycles=%d, tainted=%d, elapsed=%dms%n",
        report.washCycles().size(), report.taintedAccounts().size(), elapsedMs);
  }

  private static List<TransferEvent> buildFiftyDecoyDataset(Random rng) {
    List<TransferEvent> events = new ArrayList<>();
    long txId = 1_000L;
    events.add(trade(txId++, BASE_TS, "wash_A", "wash_B", 100_000L));
    for (int i = 0; i < 50; i++) {
      long ts = BASE_TS + 1_000L + rng.nextInt(8_500);
      long amt = (i % 2 == 0)
          ? 125_000L + rng.nextInt(25_000)
          : 70_000L + rng.nextInt(15_000);
      events.add(trade(txId++, ts, "wash_B", "wash_C", amt));
    }
    events.add(trade(txId++, BASE_TS + 10_000L, "wash_B", "wash_C", 98_000L));
    events.add(trade(txId++, BASE_TS + 20_000L, "wash_C", "wash_D", 95_000L));
    events.add(trade(txId++, BASE_TS + 30_000L, "wash_D", "wash_A", 90_000L));
    return events;
  }

  private static void testHighDensityMultigraphBudgetConvergence() {
    Random rng = new Random(116_999L);
    List<TransferEvent> events = new ArrayList<>();
    long txId = 5_000L;
    int nodes = 6;
    for (int u = 0; u < nodes; u++) {
      for (int v = 0; v < nodes; v++) {
        if (u == v) {
          continue;
        }
        addDensePairEdges(events, rng, txId, "merchant_" + u, "merchant_" + v);
        txId += 25L;
      }
    }
    L116RmtFlowGraphEngine.analyze(events);
    long startNs = System.nanoTime();
    ForensicsReport report = L116RmtFlowGraphEngine.analyze(events);
    long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
    assertTrue(report.nonTrivialSccCount() == 1,
        "Expected 1 dense SCC, got " + report.nonTrivialSccCount());
    assertTrue(elapsedMs < MAX_DENSE_SCC_MS,
        "Dense multigraph analysis exceeded 500ms budget: " + elapsedMs + "ms");
    System.out.printf(Locale.ROOT,
        "DENSE_MULTIGRAPH_BUDGET: edges=%d, cycles=%d, elapsed=%dms%n",
        report.edgeCount(), report.washCycles().size(), elapsedMs);
  }

  private static void addDensePairEdges(
      List<TransferEvent> events, Random rng, long baseTxId, String src, String dst) {
    for (int k = 0; k < 25; k++) {
      long ts = BASE_TS + k * 2_000L + rng.nextInt(500);
      long amt = 80_000L + rng.nextInt(40_000);
      events.add(trade(baseTxId + k, ts, src, dst, amt));
    }
  }

  private static void testShuffleDeterminism() {
    List<TransferEvent> base = buildFiftyDecoyDataset(new Random(20270101L));
    ForensicsReport baseline = L116RmtFlowGraphEngine.analyze(base);
    String baselineJson = L116RmtFlowGraphEngine.toJson(baseline);

    for (int seed = 1; seed <= 5; seed++) {
      List<TransferEvent> shuffled = new ArrayList<>(base);
      Collections.shuffle(shuffled, new Random(seed * 7919L));
      ForensicsReport run = L116RmtFlowGraphEngine.analyze(shuffled);
      assertTrue(baseline.equals(run), "Report mismatch on shuffle seed " + seed);
      assertTrue(baselineJson.equals(L116RmtFlowGraphEngine.toJson(run)),
          "JSON mismatch on shuffle seed " + seed);
    }
  }

  private static void assertAllWashNodesTainted(ForensicsReport report, List<String> expected) {
    Set<String> tainted = new HashSet<>();
    for (AccountTaintResult tr : report.taintedAccounts()) {
      tainted.add(tr.accountId());
    }
    for (String acc : expected) {
      assertTrue(tainted.contains(acc), "Expected tainted account missing: " + acc);
    }
  }

  private static TransferEvent trade(long txId, long ts, String src, String dst, long amt) {
    return new TransferEvent(
        txId, ts, src, dst, "GOLD", 0L, "", amt, L116ForensicsModels.REASON_TRADE);
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}

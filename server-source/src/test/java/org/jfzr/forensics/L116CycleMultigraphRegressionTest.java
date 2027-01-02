/* 【模块职责】验证 L116CycleDetector 在多重边干扰、2-6 跳洗金闭环、高密度预算收敛与乱序确定性下的回归契约。
 * 【上游入口与下游输出】独立 main 入口调用 L116RmtFlowGraphEngine 只读分析；全部断言通过以 0 退出，失败抛 AssertionError。
 * 【线程模型与不变量】固定随机种子纯内存执行，不访问数据库或修改存量文件，严守只读取证边界。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 L116CycleDetector 后需运行 build.py 并执行本测试与 50k 基准校验。
 */

package org.jfzr.forensics;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.regex.Pattern;
import org.jfzr.forensics.L116ForensicsModels.AccountTaintResult;
import org.jfzr.forensics.L116ForensicsModels.ForensicsConfig;
import org.jfzr.forensics.L116ForensicsModels.ForensicsReport;
import org.jfzr.forensics.L116ForensicsModels.TransferEvent;

public final class L116CycleMultigraphRegressionTest {
  private static final long BASE_TS = 1_760_000_000_000L;
  private static final Pattern WRITE_SQL_PATTERN =
      Pattern.compile("(?i)\\b(INSERT|UPDATE|DELETE|REPLACE|DROP|ALTER)\\b");

  private L116CycleMultigraphRegressionTest() {}

  public static void main(String[] args) throws Exception {
    testSingleHighDecoyFourHopCycle();
    testSingleLowDecoyFourHopCycle();
    testTwoToSixHopCyclesWithDecoys();
    testFiftyRandomDecoysRecallAndLatency();
    testHighDensityMultigraphBudgetAndDeterminism();
    testStaticReadOnlyGuardOnCycleDetector();
    System.out.println("L116CycleMultigraphRegressionTest ALL PASSED");
  }

  private static void testSingleHighDecoyFourHopCycle() {
    List<TransferEvent> events = new ArrayList<>(baseFourHopEvents());
    events.add(trade(101L, BASE_TS + 2_000L, "wash_B", "wash_C", 130_000L));

    ForensicsReport report = L116RmtFlowGraphEngine.analyze(events);
    assertTrue(report.washCycles().size() == 1,
        "Expected 1 wash cycle with high-amount decoy, got " + report.washCycles().size());
    assertAllWashAccountsTainted(report, List.of("wash_A", "wash_B", "wash_C", "wash_D"));
  }

  private static void testSingleLowDecoyFourHopCycle() {
    List<TransferEvent> events = List.of(
        trade(1L, BASE_TS, "wash_A", "wash_B", 100_000L),
        trade(2L, BASE_TS + 2_000L, "wash_B", "wash_C", 72_000L),
        trade(3L, BASE_TS + 5_000L, "wash_B", "wash_C", 98_000L),
        trade(4L, BASE_TS + 10_000L, "wash_C", "wash_D", 105_000L),
        trade(5L, BASE_TS + 15_000L, "wash_D", "wash_A", 102_000L));

    ForensicsReport report = L116RmtFlowGraphEngine.analyze(events);
    assertTrue(report.washCycles().size() == 1,
        "Expected 1 wash cycle with low-amount decoy, got " + report.washCycles().size());
    assertAllWashAccountsTainted(report, List.of("wash_A", "wash_B", "wash_C", "wash_D"));
  }

  private static void testTwoToSixHopCyclesWithDecoys() {
    ForensicsConfig config = configWithMaxHops(6);
    for (int hops = 2; hops <= 6; hops++) {
      List<TransferEvent> events = buildHopCycleWithDecoy(hops);
      ForensicsReport report = L116RmtFlowGraphEngine.analyze(events, config);
      assertTrue(report.washCycles().size() == 1,
          "Expected 1 wash cycle for " + hops + "-hop multigraph, got " + report.washCycles().size());
      assertTrue(report.washCycles().get(0).hopCount() == hops,
          "Expected hopCount=" + hops + ", got " + report.washCycles().get(0).hopCount());
    }
  }

  private static void testFiftyRandomDecoysRecallAndLatency() {
    List<TransferEvent> events = new ArrayList<>(baseFourHopEvents());
    Random rng = new Random(20260401L);
    for (int i = 0; i < 50; i++) {
      long ts = BASE_TS + 500L + rng.nextInt(4_000);
      long amt = 110_000L + rng.nextInt(60_000);
      events.add(trade(1_000L + i, ts, "wash_B", "wash_C", amt));
    }

    // Warm up JIT before measuring latency.
    ForensicsReport warmup = L116RmtFlowGraphEngine.analyze(events);
    long startNs = System.nanoTime();
    ForensicsReport report = L116RmtFlowGraphEngine.analyze(events);
    long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;

    assertTrue(warmup.equals(report), "Warmup and timed report must match");
    assertTrue(report.washCycles().size() == 1,
        "Expected 1 wash cycle with 50 random decoys, got " + report.washCycles().size());
    assertAllWashAccountsTainted(report, List.of("wash_A", "wash_B", "wash_C", "wash_D"));
    assertTrue(elapsedMs < 50L,
        "50-decoy multigraph analysis exceeded 50ms budget: " + elapsedMs + "ms");
    System.out.println("50-decoy test elapsed=" + elapsedMs + "ms");
  }

  private static void testHighDensityMultigraphBudgetAndDeterminism() {
    List<TransferEvent> events = buildDenseMultigraphEvents(new Random(77116L));

    long startNs = System.nanoTime();
    ForensicsReport run1 = L116RmtFlowGraphEngine.analyze(events);
    long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;

    List<TransferEvent> shuffled = new ArrayList<>(events);
    Collections.shuffle(shuffled, new Random(88116L));
    ForensicsReport run2 = L116RmtFlowGraphEngine.analyze(shuffled);

    assertTrue(elapsedMs <= 500L,
        "Dense multigraph analysis exceeded 500ms budget: " + elapsedMs + "ms");
    assertTrue(run1.equals(run2), "Dense multigraph report must be deterministic across shuffles");
    assertTrue(L116RmtFlowGraphEngine.toJson(run1).equals(L116RmtFlowGraphEngine.toJson(run2)),
        "Dense multigraph JSON must be byte-identical across shuffles");
    assertTrue(!run1.washCycles().isEmpty(), "Dense multigraph should detect wash cycles");
    System.out.println("Dense multigraph test elapsed=" + elapsedMs + "ms, cycles="
        + run1.washCycles().size());
  }

  private static void testStaticReadOnlyGuardOnCycleDetector() throws IOException {
    Path detectorFile = locateCycleDetectorFile();
    String content = Files.readString(detectorFile, StandardCharsets.UTF_8);
    assertTrue(!WRITE_SQL_PATTERN.matcher(content).find(),
        "Write SQL keyword detected in L116CycleDetector.java");
    assertTrue(!content.contains("java.sql."),
        "java.sql reference detected in L116CycleDetector.java");
    assertTrue(!content.contains("FairPlayBanStore") && !content.contains("enforceDecision"),
        "Ban enforcement API reference detected in L116CycleDetector.java");
  }

  private static List<TransferEvent> baseFourHopEvents() {
    return List.of(
        trade(1L, BASE_TS, "wash_A", "wash_B", 100_000L),
        trade(2L, BASE_TS + 5_000L, "wash_B", "wash_C", 98_000L),
        trade(3L, BASE_TS + 10_000L, "wash_C", "wash_D", 95_000L),
        trade(4L, BASE_TS + 15_000L, "wash_D", "wash_A", 90_000L));
  }

  private static List<TransferEvent> buildHopCycleWithDecoy(int hops) {
    List<TransferEvent> events = new ArrayList<>(hops + 1);
    long txId = 1L;
    long amt = 100_000L;
    for (int i = 0; i < hops; i++) {
      String src = "hop" + hops + "_n" + i;
      String dst = "hop" + hops + "_n" + ((i + 1) % hops);
      long ts = BASE_TS + (i + 1L) * 5_000L;
      if (i == 1) {
        events.add(trade(txId++, ts - 3_000L, src, dst, 130_000L));
      }
      events.add(trade(txId++, ts, src, dst, amt));
      amt -= 2_000L;
    }
    return events;
  }

  private static List<TransferEvent> buildDenseMultigraphEvents(Random rng) {
    List<TransferEvent> events = new ArrayList<>(3_000);
    long txId = 1L;
    int nodeCount = 12;
    for (int u = 0; u < nodeCount; u++) {
      for (int v = 0; v < nodeCount; v++) {
        if (u == v) {
          continue;
        }
        addParallelEdges(events, rng, txId, "dense_" + u, "dense_" + v, 15);
        txId += 15;
      }
    }
    return events;
  }

  private static void addParallelEdges(
      List<TransferEvent> events, Random rng, long startTxId, String src, String dst, int count) {
    for (int k = 0; k < count; k++) {
      long ts = BASE_TS + rng.nextInt(120_000);
      long amt = 50_000L + rng.nextInt(80_000);
      events.add(trade(startTxId + k, ts, src, dst, amt));
    }
  }

  private static ForensicsConfig configWithMaxHops(int maxHops) {
    ForensicsConfig d = ForensicsConfig.defaults();
    return new ForensicsConfig(
        d.ignoreSystemAccounts(), d.starMinUniqueSources(), d.starMinInOutRatio(),
        d.starMinNetInflowRatio(), d.starMaxInflowGini(), maxHops, d.cycleMaxWindowMs(),
        d.cycleMinRetentionRatio(), d.cycleMinAmount(), d.maxCyclesPerScc(),
        d.auctionMinItemSamples(), d.auctionMadMultiplier(), d.auctionMinPriceRatio(),
        d.auctionJunkMaxMedianPrice(), d.taintDecayFactor(), d.maxTaintHops(),
        d.taintReportThreshold(), d.maxEvidenceNodes(), d.maxEvidenceEdges());
  }

  private static TransferEvent trade(long txId, long ts, String src, String dst, long amt) {
    return new TransferEvent(txId, ts, src, dst, "GOLD", 0L, "", amt,
        L116ForensicsModels.REASON_TRADE);
  }

  private static void assertAllWashAccountsTainted(ForensicsReport report, List<String> expected) {
    Set<String> tainted = new HashSet<>();
    for (AccountTaintResult r : report.taintedAccounts()) {
      tainted.add(r.accountId());
    }
    for (String acc : expected) {
      assertTrue(tainted.contains(acc), "Expected wash account in taintedAccounts: " + acc);
    }
  }

  private static Path locateCycleDetectorFile() {
    Path direct = Path.of("server-source/src/main/java/org/jfzr/forensics/L116CycleDetector.java");
    if (Files.isRegularFile(direct)) {
      return direct;
    }
    Path fromServerSource = Path.of("src/main/java/org/jfzr/forensics/L116CycleDetector.java");
    if (Files.isRegularFile(fromServerSource)) {
      return fromServerSource;
    }
    throw new AssertionError("Could not locate L116CycleDetector.java");
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}

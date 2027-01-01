/* 【模块职责】验证 L116 纯 Java 21 只读 RMT 图谱取证引擎的 50,000 条基准召回率、误报率、耗时、确定性与零写 SQL 边界。
 * 【上游入口与下游输出】独立 main 入口运行合成账本基准与边界断言；通过即零退出码，失败抛 AssertionError。
 * 【线程模型与不变量】固定随机种子可复现；不连接 SQLite，不修改任何存量文件或外部状态。
 * 【安全修改指南（供人类与轻量 AI 阅读）】勿降低召回率/误报率/耗时/零写 SQL 门禁，修改后运行 python3 server-source/build.py 并执行本类。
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
import java.util.Locale;
import java.util.Random;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.jfzr.forensics.L116ForensicsModels.AccountTaintResult;
import org.jfzr.forensics.L116ForensicsModels.AuctionOutlierHit;
import org.jfzr.forensics.L116ForensicsModels.ForensicsReport;
import org.jfzr.forensics.L116ForensicsModels.StarHubHit;
import org.jfzr.forensics.L116ForensicsModels.TransferEvent;
import org.jfzr.forensics.L116ForensicsModels.WashCycleHit;

public final class L116RmtFlowGraphEngineTest {
  private static final int TARGET_EVENT_COUNT = 50_000;
  private static final long MAX_ANALYSIS_MS = 500L;
  private static final double MIN_RECALL = 0.98;
  private static final double MAX_FPR = 0.01;
  private static final long BASE_TS = 1_760_000_000_000L;
  private static final Pattern WRITE_SQL_PATTERN =
      Pattern.compile(
          "(?i)\\b(INSERT|UPDATE|DELETE|REPLACE|CREATE|ALTER|DROP|executeUpdate|executeBatch)\\b");
  private static final Set<String> READ_ONLY_JDBC_ADAPTER_WHITELIST =
      Set.of("L116LedgerReadOnlyAdapter.java", "L116AuctionMadScorer.java");

  private L116RmtFlowGraphEngineTest() {}

  public static void main(String[] args) throws Exception {
    testEmptyAndSystemFiltering();
    testDeepChainIterativeTarjanStackSafety();
    testStaticReadOnlySourceScan();
    testFiftyThousandBenchmarkAndDeterminism();
    System.out.println("L116RmtFlowGraphEngineTest ALL PASSED");
  }

  private static void testEmptyAndSystemFiltering() {
    ForensicsReport empty = L116RmtFlowGraphEngine.analyze(List.of());
    assertTrue(empty.nodeCount() == 0 && empty.edgeCount() == 0, "Empty graph expected");
    String emptyJson = L116RmtFlowGraphEngine.toJson(empty);
    assertTrue(emptyJson.contains("\"nodeCount\":0"), "Empty JSON should report nodeCount 0");

    List<TransferEvent> sysOnly = List.of(
        new TransferEvent(1L, BASE_TS, "system:npc", "player_0001", "GOLD", 0L, "", 50_000L, 101),
        new TransferEvent(2L, BASE_TS + 1000L, "player_0001", "system:tax", "GOLD", 0L, "", 5_000L, 101));
    ForensicsReport filtered = L116RmtFlowGraphEngine.analyze(sysOnly);
    assertTrue(filtered.inputEventCount() == 2 && filtered.edgeCount() == 0,
        "System account transfers should be filtered out by default");
  }

  private static void testDeepChainIterativeTarjanStackSafety() {
    int chainLen = 5_000;
    List<TransferEvent> events = new ArrayList<>(chainLen);
    for (int i = 0; i < chainLen - 1; i++) {
      events.add(new TransferEvent(
          i + 1L, BASE_TS + i * 10L, "deep_" + i, "deep_" + (i + 1),
          "GOLD", 0L, "", 1_000L, L116ForensicsModels.REASON_TRADE));
    }
    events.add(new TransferEvent(
        chainLen, BASE_TS + chainLen * 10L, "deep_" + (chainLen - 1), "deep_0",
        "GOLD", 0L, "", 1_000L, L116ForensicsModels.REASON_TRADE));
    ForensicsReport report = L116RmtFlowGraphEngine.analyze(events);
    assertTrue(report.nonTrivialSccCount() == 1,
        "Deep 5000-node cycle should form 1 non-trivial SCC without StackOverflowError");
  }

  private static void testStaticReadOnlySourceScan() throws IOException {
    Path forensicsDir = locateForensicsMainDir();
    List<Path> files;
    try (Stream<Path> stream = Files.list(forensicsDir)) {
      files = stream
          .filter(p -> p.getFileName().toString().startsWith("L116")
              && p.getFileName().toString().endsWith(".java"))
          .sorted()
          .toList();
    }
    assertTrue(files.size() >= 2, "Expected L116*.java source files under " + forensicsDir);
    for (Path file : files) {
      String fileName = file.getFileName().toString();
      String content = Files.readString(file, StandardCharsets.UTF_8);
      assertTrue(!WRITE_SQL_PATTERN.matcher(content).find(),
          "Write SQL keyword detected in read-only forensics file: " + fileName);
      assertTrue(!content.contains("FairPlayBanStore")
              && !content.contains("enforceDecision")
              && !content.contains("WriteTxn"),
          "Ban enforcement or WriteTxn API reference detected in " + fileName);
      if (!READ_ONLY_JDBC_ADAPTER_WHITELIST.contains(fileName)) {
        assertTrue(!content.contains("java.sql.Connection") && !content.contains("java.sql."),
            "JDBC reference detected in pure in-memory forensics file: " + fileName);
      }
    }
  }

  private static Path locateForensicsMainDir() {
    Path direct = Path.of("server-source/src/main/java/org/jfzr/forensics");
    if (Files.isDirectory(direct)) {
      return direct;
    }
    Path fromServerSource = Path.of("src/main/java/org/jfzr/forensics");
    if (Files.isDirectory(fromServerSource)) {
      return fromServerSource;
    }
    throw new AssertionError("Could not locate org/jfzr/forensics main source directory");
  }

  private static void testFiftyThousandBenchmarkAndDeterminism() {
    SyntheticDataset ds = buildSyntheticDataset(new Random(2026116L));
    assertTrue(ds.events.size() == TARGET_EVENT_COUNT,
        "Expected exactly 50,000 events, got " + ds.events.size());

    // Warm-up run for JIT stability, then timed benchmark run.
    ForensicsReport warmup = L116RmtFlowGraphEngine.analyze(ds.events);

    long startNs = System.nanoTime();
    ForensicsReport run1 = L116RmtFlowGraphEngine.analyze(ds.events);
    long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;

    List<TransferEvent> shuffled = new ArrayList<>(ds.events);
    Collections.shuffle(shuffled, new Random(99116L));
    ForensicsReport run2 = L116RmtFlowGraphEngine.analyze(shuffled);

    assertTrue(warmup.equals(run1), "Warmup and timed run reports must match");
    assertTrue(run1.equals(run2), "Shuffled input must produce identical deterministic report");
    String json1 = L116RmtFlowGraphEngine.toJson(run1);
    String json2 = L116RmtFlowGraphEngine.toJson(run2);
    assertTrue(json1.equals(json2), "Deterministic JSON must match across shuffled runs");
    assertTrue(elapsedMs <= MAX_ANALYSIS_MS,
        "50,000-event analysis exceeded 500ms budget: " + elapsedMs + "ms");

    verifyMetricsAndTaint(ds, run1, elapsedMs, json1);
  }

  private static void verifyMetricsAndTaint(
      SyntheticDataset ds, ForensicsReport report, long elapsedMs, String json) {
    Set<String> detectedHubs = new HashSet<>();
    for (StarHubHit hit : report.starHubs()) {
      detectedHubs.add(hit.hubAccount());
    }
    Set<String> detectedWashMembers = new HashSet<>();
    for (WashCycleHit cycle : report.washCycles()) {
      detectedWashMembers.addAll(cycle.accounts());
    }
    Set<Long> detectedAuctionTx = new HashSet<>();
    for (AuctionOutlierHit outlier : report.auctionOutliers()) {
      detectedAuctionTx.add(outlier.txId());
    }

    int hubHits = countOverlap(ds.expectedStarHubs, detectedHubs);
    int washHits = countOverlap(ds.expectedWashMembers, detectedWashMembers);
    int auctionHits = countOverlapLong(ds.expectedAuctionTxIds, detectedAuctionTx);
    int totalExpected = ds.expectedStarHubs.size()
        + ds.expectedWashMembers.size() + ds.expectedAuctionTxIds.size();
    int totalDetected = hubHits + washHits + auctionHits;
    double recall = (double) totalDetected / (double) totalExpected;

    Set<String> flaggedAccounts = collectFlaggedAccounts(report);
    int falsePositives = countOverlap(ds.normalPlayers, flaggedAccounts);
    double fpr = (double) falsePositives / (double) ds.normalPlayers.size();

    System.out.printf(Locale.ROOT,
        "BENCHMARK 50k: elapsed=%dms, recall=%.4f (%d/%d: hubs=%d/%d wash=%d/%d auction=%d/%d), "
            + "fpr=%.4f (%d/%d), tainted=%d, evidenceNodes=%d, evidenceEdges=%d, jsonBytes=%d%n",
        elapsedMs, recall, totalDetected, totalExpected,
        hubHits, ds.expectedStarHubs.size(),
        washHits, ds.expectedWashMembers.size(),
        auctionHits, ds.expectedAuctionTxIds.size(),
        fpr, falsePositives, ds.normalPlayers.size(),
        report.taintedAccounts().size(),
        report.evidenceSubgraph().nodes().size(),
        report.evidenceSubgraph().edges().size(),
        json.length());

    assertTrue(recall >= MIN_RECALL,
        String.format(Locale.ROOT, "Recall %.4f below %.2f", recall, MIN_RECALL));
    assertTrue(fpr <= MAX_FPR,
        String.format(Locale.ROOT, "Normal player FPR %.4f above %.2f", fpr, MAX_FPR));

    Set<String> taintedSet = new HashSet<>();
    for (AccountTaintResult tr : report.taintedAccounts()) {
      taintedSet.add(tr.accountId());
    }
    for (String downstream : ds.expectedDownstreamTainted) {
      assertTrue(taintedSet.contains(downstream),
          "Expected downstream tainted account missing: " + downstream);
    }
    assertTrue(!report.evidenceSubgraph().nodes().isEmpty()
        && !report.evidenceSubgraph().edges().isEmpty(),
        "Evidence subgraph must be non-empty");
  }

  private static Set<String> collectFlaggedAccounts(ForensicsReport report) {
    Set<String> flagged = new HashSet<>();
    for (StarHubHit hit : report.starHubs()) {
      flagged.add(hit.hubAccount());
    }
    for (WashCycleHit cycle : report.washCycles()) {
      flagged.addAll(cycle.accounts());
    }
    for (AuctionOutlierHit outlier : report.auctionOutliers()) {
      flagged.add(outlier.buyerAccount());
      flagged.add(outlier.sellerAccount());
    }
    for (AccountTaintResult tr : report.taintedAccounts()) {
      flagged.add(tr.accountId());
    }
    return flagged;
  }

  private static SyntheticDataset buildSyntheticDataset(Random rng) {
    List<TransferEvent> events = new ArrayList<>(TARGET_EVENT_COUNT);
    Set<String> expectedHubs = new HashSet<>();
    Set<String> expectedWash = new HashSet<>();
    Set<Long> expectedAuctionTx = new HashSet<>();
    Set<String> expectedDownstream = new HashSet<>();
    Set<String> normalPlayers = new HashSet<>();
    long[] txSeq = new long[] {1L};

    addStarRings(rng, events, txSeq, expectedHubs, expectedDownstream);
    addWashCycles(rng, events, txSeq, expectedWash);
    addAuctionMarketAndOutliers(rng, events, txSeq, expectedAuctionTx, expectedDownstream, normalPlayers);
    addNormalPlayerBackground(rng, events, txSeq, normalPlayers);

    return new SyntheticDataset(
        events, expectedHubs, expectedWash, expectedAuctionTx, expectedDownstream, normalPlayers);
  }

  private static void addStarRings(
      Random rng,
      List<TransferEvent> events,
      long[] txSeq,
      Set<String> expectedHubs,
      Set<String> expectedDownstream) {
    for (int ring = 0; ring < 2; ring++) {
      String hub = "rmt_hub_" + ring;
      String cashout = "rmt_cashout_" + ring;
      expectedHubs.add(hub);
      expectedDownstream.add(cashout);
      long ringStart = BASE_TS + ring * 600_000L;
      for (int b = 0; b < 50; b++) {
        String bot = "rmt_bot_" + ring + "_" + b;
        long amt = 90_000L + rng.nextInt(20_000);
        events.add(new TransferEvent(
            txSeq[0]++, ringStart + b * 2_000L, bot, hub,
            "GOLD", 0L, "", amt, L116ForensicsModels.REASON_MAIL));
      }
      events.add(new TransferEvent(
          txSeq[0]++, ringStart + 200_000L, hub, cashout,
          "GOLD", 0L, "", 1_200_000L, L116ForensicsModels.REASON_TRADE));
    }
  }

  private static void addWashCycles(
      Random rng, List<TransferEvent> events, long[] txSeq, Set<String> expectedWash) {
    for (int c = 0; c < 10; c++) {
      String n0 = "wash_z" + c + "_start";
      String n1 = "wash_a" + c + "_hop1";
      String n2 = "wash_m" + c + "_hop2";
      String n3 = "wash_b" + c + "_hop3";
      String[] ring = new String[] {n0, n1, n2, n3};
      Collections.addAll(expectedWash, ring);
      long ts = BASE_TS + 2_000_000L + c * 900_000L;
      long amt = 500_000L + rng.nextInt(100_000);
      for (int hop = 0; hop < 4; hop++) {
        events.add(new TransferEvent(
            txSeq[0]++, ts + hop * 60_000L, ring[hop], ring[(hop + 1) % 4],
            "GOLD", 0L, "", amt, L116ForensicsModels.REASON_TRADE));
        amt = (long) (amt * 0.96);
      }
    }
  }

  private static void addAuctionMarketAndOutliers(
      Random rng,
      List<TransferEvent> events,
      long[] txSeq,
      Set<Long> expectedAuctionTx,
      Set<String> expectedDownstream,
      Set<String> normalPlayers) {
    int playerCount = 2_000;
    for (int i = 0; i < playerCount; i++) {
      normalPlayers.add(String.format(Locale.ROOT, "player_%04d", i));
    }
    for (int item = 0; item < 5; item++) {
      String itemId = "junk_pebble_" + item;
      for (int s = 0; s < 200; s++) {
        int b = rng.nextInt(playerCount);
        int sl = (b + 1 + rng.nextInt(playerCount - 1)) % playerCount;
        long price = 900L + rng.nextInt(201);
        events.add(new TransferEvent(
            txSeq[0]++, BASE_TS + rng.nextInt(86_400_000),
            String.format(Locale.ROOT, "player_%04d", b),
            String.format(Locale.ROOT, "player_%04d", sl),
            "GOLD", 100_000L + txSeq[0], itemId, price, L116ForensicsModels.REASON_AUCTION));
      }
    }
    for (int k = 0; k < 10; k++) {
      String buyer = "rmt_auc_buyer_" + k;
      String seller = "rmt_auc_seller_" + k;
      String broker = "rmt_auc_broker_" + k;
      String mule = "rmt_auc_mule_" + k;
      expectedDownstream.add(mule);
      long ts = BASE_TS + 5_000_000L + k * 120_000L;
      events.add(new TransferEvent(
          txSeq[0]++, ts - 20_000L, broker, buyer, "GOLD", 0L, "", 5_000L,
          L116ForensicsModels.REASON_TRADE));
      events.add(new TransferEvent(
          txSeq[0]++, ts - 10_000L, broker, seller, "GOLD", 0L, "", 5_000L,
          L116ForensicsModels.REASON_TRADE));
      long outlierTx = txSeq[0]++;
      expectedAuctionTx.add(outlierTx);
      events.add(new TransferEvent(
          outlierTx, ts, buyer, seller, "GOLD", 900_000L + k,
          "junk_pebble_" + (k % 5), 12_000L + k * 500L, L116ForensicsModels.REASON_AUCTION));
      events.add(new TransferEvent(
          txSeq[0]++, ts + 30_000L, seller, mule, "GOLD", 0L, "", 10_000L,
          L116ForensicsModels.REASON_MAIL));
    }
  }

  private static void addNormalPlayerBackground(
      Random rng, List<TransferEvent> events, long[] txSeq, Set<String> normalPlayers) {
    int playerCount = normalPlayers.size();
    // Add 2 isolated non-co-graph-linked 10x junk auction typos between dedicated innocent players.
    for (int i = 0; i < 2; i++) {
      String innocentBuyer = "player_innocent_b_" + i;
      String innocentSeller = "player_innocent_s_" + i;
      normalPlayers.add(innocentBuyer);
      normalPlayers.add(innocentSeller);
      events.add(new TransferEvent(
          txSeq[0]++, BASE_TS + 7_000_000L + i * 5_000L, innocentBuyer, innocentSeller,
          "GOLD", 880_000L + i, "junk_pebble_" + i, 12_500L, L116ForensicsModels.REASON_AUCTION));
    }
    while (events.size() < TARGET_EVENT_COUNT) {
      int u = rng.nextInt(playerCount);
      int v = (u + 1 + rng.nextInt(playerCount - 1)) % playerCount;
      long ts = BASE_TS + (long) rng.nextInt(86_400_000);
      long amt = (events.size() % 5 == 0)
          ? 15_000L + rng.nextInt(120_000)
          : 500L + rng.nextInt(8_500);
      events.add(new TransferEvent(
          txSeq[0]++, ts,
          String.format(Locale.ROOT, "player_%04d", u),
          String.format(Locale.ROOT, "player_%04d", v),
          "GOLD", 0L, "", amt, L116ForensicsModels.REASON_TRADE));
    }
  }

  private static int countOverlap(Set<String> expected, Set<String> actual) {
    int count = 0;
    for (String item : expected) {
      if (actual.contains(item)) {
        count++;
      }
    }
    return count;
  }

  private static int countOverlapLong(Set<Long> expected, Set<Long> actual) {
    int count = 0;
    for (Long item : expected) {
      if (actual.contains(item)) {
        count++;
      }
    }
    return count;
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private record SyntheticDataset(
      List<TransferEvent> events,
      Set<String> expectedStarHubs,
      Set<String> expectedWashMembers,
      Set<Long> expectedAuctionTxIds,
      Set<String> expectedDownstreamTainted,
      Set<String> normalPlayers) {}
}

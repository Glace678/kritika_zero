// 【模块职责】验证 L119BotClusterCorrelator 在 120/130/260 大簇、LOGIN 广播抑制、500 号压力性能、50ms 双爆发、错峰同步与大簇桥接拆簇下的回归契约。
// 【上游入口与下游输出】无 JUnit 独立 main 断言驱动，调用 L119BotClusterCorrelator 纯只读入口并校验全部 6 项硬判据。
// 【线程模型与不变量】固定随机种子构造可复现测试集，零文件与数据库副作用。
// 【安全修改指南（供人类与轻量 AI 阅读）】严禁放宽召回率、耗时与误报率门禁；改后以 java 直接执行并保持退出码 0。

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.jfzr.forensics.L119ForensicsModels.AccountTelemetry;
import org.jfzr.forensics.L119ForensicsModels.ActionEvent;
import org.jfzr.forensics.L119ForensicsModels.ActionType;
import org.jfzr.forensics.L119ForensicsModels.BotClusterReport;
import org.jfzr.forensics.L119ForensicsModels.TransferEdge;

public final class L119LargeStudioAndPerfTest {
  private static final long BASE_EPOCH_MS = 1_735_689_600_000L;
  private static int assertions;

  public static void main(String[] args) {
    testLargeSyncStudios120And130And260();
    testGlobalLoginBroadcast120And300ZeroFp();
    testStress500With250SyncBots200Events();
    testHighFreq50msDoubleBursts();
    testStaggeredSynchronizer10And50And80Ms();
    testBridgedSplitsAndCybercafeGuard();
    System.out.println("PASS L119LargeStudioAndPerfTest (" + assertions + " assertions)");
  }

  private static void testLargeSyncStudios120And130And260() {
    L119BotClusterCorrelator correlator = new L119BotClusterCorrelator();
    for (int size : new int[] {120, 130, 260}) {
      Random rng = new Random(119000L + size);
      List<AccountTelemetry> accounts = new ArrayList<>(size);
      List<TransferEdge> transfers = new ArrayList<>();
      Set<String> trueBots = new HashSet<>();
      addBotStudio(
          accounts,
          transfers,
          trueBots,
          rng,
          "large_" + size,
          size,
          "10.88.1.0/24",
          "dev_large",
          BASE_EPOCH_MS + 10_000L,
          45_000L,
          30,
          35,
          "stage_large");
      // Warmup + timed run + determinism check.
      List<BotClusterReport> warmup = correlator.correlate(accounts, transfers);
      long startNs = System.nanoTime();
      List<BotClusterReport> reports = correlator.correlate(accounts, transfers);
      long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
      assertTrue(reports.equals(warmup), "large studio " + size + " must be deterministic");
      System.out.printf(
          Locale.ROOT,
          "LARGE STUDIO size=%d: clusters=%d, members=%d, confidence=%.4f, elapsedMs=%d%n",
          size,
          reports.size(),
          reports.isEmpty() ? 0 : reports.getFirst().members().size(),
          reports.isEmpty() ? 0.0 : reports.getFirst().confidenceScore(),
          elapsedMs);
      assertTrue(reports.size() == 1, "size=" + size + " expected 1 cluster, got " + reports.size());
      BotClusterReport report = reports.getFirst();
      assertTrue(
          report.members().size() == size,
          "size=" + size + " recall must be 100%, got " + report.members().size());
      assertTrue(
          report.confidenceScore() >= 0.65,
          "size=" + size + " confidence must be >= 0.65, got " + report.confidenceScore());
      assertTrue(elapsedMs <= 300L, "size=" + size + " elapsedMs=" + elapsedMs + " (> 300ms)");
      verifyExplainableFeatures(report);
    }
  }

  private static void testGlobalLoginBroadcast120And300ZeroFp() {
    L119BotClusterCorrelator correlator = new L119BotClusterCorrelator();
    for (int waveSize : new int[] {120, 300}) {
      Random rng = new Random(119200L + waveSize);
      List<AccountTelemetry> accounts = new ArrayList<>(waveSize);
      for (int i = 0; i < waveSize; i++) {
        String id = String.format(Locale.ROOT, "wave_%d_%03d", waveSize, i);
        List<ActionEvent> events = generateHumanEvents(rng, BASE_EPOCH_MS + rng.nextInt(900_000), 40);
        // Inject 12 synchronized global LOGIN waves (within 20ms) to stress broadcast suppression.
        for (int w = 0; w < 12; w++) {
          long ts = BASE_EPOCH_MS + 5_000_000L + w * 600_000L + rng.nextInt(20);
          events.add(new ActionEvent(ts, ActionType.LOGIN, "global_gate"));
        }
        double[] hourly = generateHourlyPattern(rng, 4 + rng.nextInt(3), rng.nextInt(24));
        accounts.add(new AccountTelemetry(id, "198.51." + (i / 20) + ".0/24", "dev_" + i, events, hourly));
      }
      List<BotClusterReport> reports = correlator.correlate(accounts, List.of());
      System.out.printf(
          Locale.ROOT, "LOGIN BROADCAST waveSize=%d: clusters=%d%n", waveSize, reports.size());
      assertTrue(
          reports.isEmpty(),
          "LOGIN broadcast waveSize=" + waveSize + " must produce 0 FP clusters, got " + reports.size());
    }
  }

  private static void testStress500With250SyncBots200Events() {
    Random rng = new Random(119500L);
    List<AccountTelemetry> accounts = new ArrayList<>(500);
    List<TransferEdge> transfers = new ArrayList<>();
    Set<String> trueBots = new HashSet<>();
    // 250 sync accounts x 200 events (50 cycles x 4 action types) + 250 casual solos.
    addBotStudio(
        accounts,
        transfers,
        trueBots,
        rng,
        "stress250",
        250,
        "10.77.1.0/24",
        "dev_stress",
        BASE_EPOCH_MS + 15_000L,
        45_000L,
        50,
        35,
        "stage_stress");
    for (int i = 0; i < 250; i++) {
      String id = String.format(Locale.ROOT, "solo_stress_%03d", i);
      List<ActionEvent> events = generateHumanEvents(rng, BASE_EPOCH_MS + rng.nextInt(3_600_000), 60);
      double[] hourly = generateHourlyPattern(rng, 3 + rng.nextInt(4), rng.nextInt(24));
      accounts.add(new AccountTelemetry(id, "198.52." + (i / 10) + ".0/24", "dev_solo_" + i, events, hourly));
    }
    assertTrue(accounts.size() == 500, "stress scenario must have 500 accounts");

    L119BotClusterCorrelator correlator = new L119BotClusterCorrelator();
    List<BotClusterReport> warmup = correlator.correlate(accounts, transfers);
    long startNs = System.nanoTime();
    List<BotClusterReport> reports = correlator.correlate(accounts, transfers);
    long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
    assertTrue(reports.equals(warmup), "stress 500 must be deterministic");

    Set<String> flagged = new HashSet<>();
    for (BotClusterReport report : reports) {
      flagged.addAll(report.members());
    }
    int tp = 0;
    int fp = 0;
    for (String id : flagged) {
      if (trueBots.contains(id)) {
        tp++;
      } else {
        fp++;
      }
    }
    System.out.printf(
        Locale.ROOT,
        "STRESS 500 (250x200 + 250 solo): clusters=%d, TP=%d, FP=%d, elapsedMs=%d%n",
        reports.size(),
        tp,
        fp,
        elapsedMs);
    assertTrue(elapsedMs <= 300L, "stress 500 elapsedMs=" + elapsedMs + " (> 300ms)");
    assertTrue(reports.size() == 1, "stress 500 expected 1 cluster, got " + reports.size());
    assertTrue(tp == 250 && fp == 0, "stress 500 expected TP=250 FP=0, got TP=" + tp + " FP=" + fp);
  }

  private static void testHighFreq50msDoubleBursts() {
    Random rng = new Random(119050L);
    List<AccountTelemetry> accounts = new ArrayList<>();
    double[] botHourly = uniformBotHourly();
    // 10 accounts, 5 pairs of 50ms double bursts = 10 synchronized bursts total (all SELL_VENDOR).
    for (int i = 0; i < 10; i++) {
      String id = String.format(Locale.ROOT, "double_burst_%02d", i);
      List<ActionEvent> events = new ArrayList<>();
      for (int p = 0; p < 5; p++) {
        long base = BASE_EPOCH_MS + 100_000L + p * 30_000L;
        events.add(new ActionEvent(base + rng.nextInt(8), ActionType.SELL_VENDOR, "npc_fast"));
        events.add(new ActionEvent(base + 50L + rng.nextInt(8), ActionType.SELL_VENDOR, "npc_fast"));
      }
      accounts.add(new AccountTelemetry(id, "10.60.1.0/24", "dev_fast", events, botHourly));
    }
    L119BotClusterCorrelator correlator = new L119BotClusterCorrelator();
    List<BotClusterReport> reports = correlator.correlate(accounts, List.of());
    System.out.printf(
        Locale.ROOT,
        "DOUBLE BURST 50ms (5x2=10): clusters=%d, members=%d%n",
        reports.size(),
        reports.isEmpty() ? 0 : reports.getFirst().members().size());
    assertTrue(reports.size() == 1, "50ms double-burst expected 1 cluster, got " + reports.size());
    assertTrue(
        reports.getFirst().members().size() == 10,
        "50ms double-burst expected 10 members, got " + reports.getFirst().members().size());
  }

  private static void testStaggeredSynchronizer10And50And80Ms() {
    L119BotClusterCorrelator correlator = new L119BotClusterCorrelator();
    for (long stepMs : new long[] {10L, 50L, 80L}) {
      Random rng = new Random(119700L + stepMs);
      List<AccountTelemetry> accounts = new ArrayList<>();
      List<TransferEdge> transfers = new ArrayList<>();
      Set<String> trueBots = new HashSet<>();
      double[] botHourly = uniformBotHourly();
      for (int i = 0; i < 20; i++) {
        String id = String.format(Locale.ROOT, "stagger_%d_%02d", stepMs, i);
        trueBots.add(id);
        List<ActionEvent> events = new ArrayList<>(120);
        for (int c = 0; c < 30; c++) {
          long base = BASE_EPOCH_MS + 50_000L + c * 40_000L + i * stepMs;
          events.add(new ActionEvent(base + rng.nextInt(12), ActionType.ENTER_STAGE, "stage_stag"));
          events.add(new ActionEvent(base + 10_000L + rng.nextInt(12), ActionType.COMPLETE_QUEST, "q_stag"));
          events.add(new ActionEvent(base + 20_000L + rng.nextInt(12), ActionType.EXIT_STAGE, "stage_stag"));
          events.add(new ActionEvent(base + 30_000L + rng.nextInt(12), ActionType.SELL_VENDOR, "npc_stag"));
        }
        accounts.add(new AccountTelemetry(id, "10.66.1.0/24", "dev_stag", events, botHourly));
        if (i > 0) {
          transfers.add(new TransferEdge(id, String.format(Locale.ROOT, "stagger_%d_00", stepMs), 200_000L, 3));
        }
      }
      List<BotClusterReport> reports = correlator.correlate(accounts, transfers);
      Set<String> flagged = new HashSet<>();
      for (BotClusterReport report : reports) {
        flagged.addAll(report.members());
        verifyExplainableFeatures(report);
      }
      double recall = (double) flagged.size() / trueBots.size();
      System.out.printf(
          Locale.ROOT,
          "STAGGER stepMs=%d: clusters=%d, flagged=%d/20, recall=%.4f%n",
          stepMs,
          reports.size(),
          flagged.size(),
          recall);
      assertTrue(
          recall >= 0.96,
          "stagger stepMs=" + stepMs + " recall must be >= 0.96, got " + recall);
    }
  }

  private static void testBridgedSplitsAndCybercafeGuard() {
    L119BotClusterCorrelator correlator = new L119BotClusterCorrelator();
    for (int studioSize : new int[] {10, 80}) {
      Random rng = new Random(119900L + studioSize);
      List<AccountTelemetry> accounts = new ArrayList<>();
      List<TransferEdge> transfers = new ArrayList<>();
      Set<String> ignored = new HashSet<>();
      addBotStudio(
          accounts,
          transfers,
          ignored,
          rng,
          "brA_" + studioSize,
          studioSize,
          "10.51.1.0/24",
          "dev_brA",
          BASE_EPOCH_MS + 5_000L,
          40_000L,
          30,
          25,
          "stage_br_a");
      addBotStudio(
          accounts,
          transfers,
          ignored,
          rng,
          "brB_" + studioSize,
          studioSize,
          "10.51.2.0/24",
          "dev_brB",
          BASE_EPOCH_MS + 25_500L,
          40_000L,
          30,
          25,
          "stage_br_b");

      // Single bridge between brA_00 and brB_00.
      AccountTelemetry a0 = accounts.get(0);
      AccountTelemetry b0 = accounts.get(studioSize);
      List<ActionEvent> evA = new ArrayList<>(a0.events());
      List<ActionEvent> evB = new ArrayList<>(b0.events());
      for (int k = 0; k < 35; k++) {
        long ts = BASE_EPOCH_MS + 4_000_000L + k * 2_000L;
        evA.add(new ActionEvent(ts, ActionType.SELL_VENDOR, "npc_bridge"));
        evB.add(new ActionEvent(ts + 15L, ActionType.SELL_VENDOR, "npc_bridge"));
      }
      accounts.set(0, new AccountTelemetry(a0.accountId(), a0.subnetCidr(), a0.deviceHash(), evA, a0.hourlyActivity24()));
      accounts.set(studioSize, new AccountTelemetry(b0.accountId(), b0.subnetCidr(), b0.deviceHash(), evB, b0.hourlyActivity24()));

      // Also add 40 cybercafe friends (same IP, shared PCs, human 120..900ms reaction spread).
      Set<String> cafeIds = new HashSet<>();
      addCybercafeFriends(accounts, transfers, cafeIds, rng, 40);

      List<BotClusterReport> reports = correlator.correlate(accounts, transfers);
      int cafeFp = 0;
      for (BotClusterReport report : reports) {
        for (String member : report.members()) {
          if (cafeIds.contains(member)) {
            cafeFp++;
          }
        }
      }
      double cafeFpr = (double) cafeFp / cafeIds.size();
      System.out.printf(
          Locale.ROOT,
          "BRIDGED %d+%d + 40 cafe: clusters=%d, sizes=%s, cafeFPR=%.4f%n",
          studioSize,
          studioSize,
          reports.size(),
          reports.stream().map(r -> r.members().size()).toList(),
          cafeFpr);
      assertTrue(
          reports.size() == 2,
          "bridged " + studioSize + "+" + studioSize + " must split into 2 clusters, got " + reports.size());
      assertTrue(
          reports.get(0).members().size() == studioSize && reports.get(1).members().size() == studioSize,
          "bridged " + studioSize + "+" + studioSize + " cluster sizes mismatch");
      assertTrue(cafeFpr <= 0.005, "cybercafeFPR above 0.5%: " + cafeFpr);
    }
  }

  private static void verifyExplainableFeatures(BotClusterReport report) {
    Map<String, Double> f = report.explainableFeatures();
    for (String key :
        List.of(
            "avgIaiEntropy",
            "avgFftPeakRatio",
            "avgActiveHours24",
            "intraClusterEdgeDensity",
            "medianSyncDeltaMs",
            "goldAggregationRatio",
            "avgBotLikelihood",
            "avgEdgeWeight")) {
      assertTrue(f.containsKey(key), "missing feature " + key);
      assertTrue(Double.isFinite(f.get(key)), "non-finite feature " + key);
    }
    assertTrue(f.get("medianSyncDeltaMs") < 80.0, "medianSyncDeltaMs must be < 80ms");
  }

  private static void addBotStudio(
      List<AccountTelemetry> accounts,
      List<TransferEdge> transfers,
      Set<String> trueBots,
      Random rng,
      String prefix,
      int size,
      String subnet,
      String devicePrefix,
      long startMs,
      long cycleMs,
      int cycles,
      int maxJitterMs,
      String stageName) {
    String muleId = String.format(Locale.ROOT, "%s_%03d", prefix, 0);
    double[] studioHourly = uniformBotHourly();
    for (int i = 0; i < size; i++) {
      String id = String.format(Locale.ROOT, "%s_%03d", prefix, i);
      trueBots.add(id);
      List<ActionEvent> events = new ArrayList<>(cycles * 4);
      for (int c = 0; c < cycles; c++) {
        long t0 = startMs + c * cycleMs + rng.nextInt(maxJitterMs);
        events.add(new ActionEvent(t0, ActionType.ENTER_STAGE, stageName));
        events.add(new ActionEvent(t0 + 12_000L + rng.nextInt(maxJitterMs), ActionType.COMPLETE_QUEST, stageName + "_q"));
        events.add(new ActionEvent(t0 + 24_000L + rng.nextInt(maxJitterMs), ActionType.EXIT_STAGE, stageName));
        events.add(new ActionEvent(t0 + 30_000L + rng.nextInt(maxJitterMs), ActionType.SELL_VENDOR, "npc_shop"));
      }
      double[] hourly = studioHourly.clone();
      hourly[rng.nextInt(20)] += 0.5;
      String device = i < size / 2 ? devicePrefix + "_1" : devicePrefix + "_2";
      accounts.add(new AccountTelemetry(id, subnet, device, events, hourly));
      if (i > 0) {
        transfers.add(new TransferEdge(id, muleId, 500_000L, 4));
      }
    }
  }

  private static void addCybercafeFriends(
      List<AccountTelemetry> accounts,
      List<TransferEdge> transfers,
      Set<String> cybercafe,
      Random rng,
      int count) {
    for (int i = 0; i < count; i++) {
      String id = String.format(Locale.ROOT, "cafe_guard_%02d", i);
      cybercafe.add(id);
      List<ActionEvent> events = generateHumanEvents(rng, BASE_EPOCH_MS + rng.nextInt(600_000), 90);
      for (int p = 0; p < 10; p++) {
        long partyTs = BASE_EPOCH_MS + 1_200_000L + p * 310_000L + 120L + rng.nextInt(780);
        events.add(new ActionEvent(partyTs, ActionType.ENTER_STAGE, "stage_party_" + (p % 3)));
      }
      double[] hourly = generateHourlyPattern(rng, 4 + rng.nextInt(3), 18);
      accounts.add(new AccountTelemetry(id, "203.0.113.0/24", "cafe_pc_" + (i % 10), events, hourly));
      if (i > 0 && i % 4 == 0) {
        transfers.add(new TransferEdge(id, String.format(Locale.ROOT, "cafe_guard_%02d", i - 1), 15_000L, 1));
      }
    }
  }

  private static double[] uniformBotHourly() {
    double[] hourly = new double[24];
    for (int h = 0; h < 20; h++) {
      hourly[h] = 8.0 + (h % 3);
    }
    return hourly;
  }

  private static List<ActionEvent> generateHumanEvents(Random rng, long startMs, int count) {
    ActionType[] types = {
      ActionType.ENTER_STAGE,
      ActionType.EXIT_STAGE,
      ActionType.ACCEPT_QUEST,
      ActionType.COMPLETE_QUEST,
      ActionType.SELL_VENDOR,
      ActionType.TRADE
    };
    List<ActionEvent> events = new ArrayList<>(count);
    long ts = startMs;
    for (int i = 0; i < count; i++) {
      double u = rng.nextDouble();
      long delta = (long) Math.exp(Math.log(150.0) + u * (Math.log(180_000.0) - Math.log(150.0)));
      ts += delta;
      events.add(new ActionEvent(ts, types[rng.nextInt(types.length)], "target_" + rng.nextInt(25)));
    }
    return events;
  }

  private static double[] generateHourlyPattern(Random rng, int activeHours, int startHour) {
    double[] hourly = new double[24];
    for (int k = 0; k < activeHours; k++) {
      hourly[(startHour + k) % 24] = 1.0 + rng.nextDouble() * 5.0;
    }
    return hourly;
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
    assertions++;
  }
}

// 【模块职责】独立验证 L119BotClusterCorrelator 的 500 账号基准精度、网吧零误报、耗时上限、确定性与边界契约。
// 【上游入口与下游输出】无 JUnit 独立 main 断言驱动，调用 L119BotClusterCorrelator 纯只读接口并校验报告指标。
// 【线程模型与不变量】固定随机种子构造可复现测试集，零文件与数据库副作用。
// 【安全修改指南（供人类与轻量 AI 阅读）】严禁放宽 precision/recall/cybercafeFPR/耗时断言，改后以 java 直接执行并保持退出码 0。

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

public final class L119BotClusterCorrelatorTest_PR1439 {
  private static final long BASE_EPOCH_MS = 1_735_689_600_000L;
  private static int assertions;

  public static void main(String[] args) {
    testBenchmark500Accounts();
    testHardGateRejectsSubnetDeviceTransferOnly();
    testLouvainSplitsBridgedStudios();
    testBucketBoundaryCaptures76msAcrossTwoBuckets();
    testEightHourShiftStudioWithTwentyHourOutlierLogin();
    testSmallAndEmptyInputs();
    System.out.println("PASS L119BotClusterCorrelatorTest_PR1439 (" + assertions + " assertions)");
  }

  private static void testBenchmark500Accounts() {
    Random rng = new Random(20261230L);
    List<AccountTelemetry> accounts = new ArrayList<>(500);
    List<TransferEdge> transfers = new ArrayList<>();
    Set<String> trueBots = new HashSet<>();
    Set<String> cybercafe = new HashSet<>();

    addBotStudio(
        accounts,
        transfers,
        trueBots,
        rng,
        "studioA",
        20,
        "10.10.1.0/24",
        "dev_sync_box_A",
        BASE_EPOCH_MS + 10_000L,
        45_000L,
        35,
        "stage_ruins_01");
    addBotStudio(
        accounts,
        transfers,
        trueBots,
        rng,
        "studioB",
        20,
        "10.20.2.0/24",
        "dev_script_B",
        BASE_EPOCH_MS + 27_300L,
        52_000L,
        48,
        "stage_crypt_04");
    addBotStudio(
        accounts,
        transfers,
        trueBots,
        rng,
        "studioC",
        20,
        "10.30.3.0/24",
        "dev_farm_C",
        BASE_EPOCH_MS + 41_900L,
        60_000L,
        55,
        "stage_mine_07");
    addCybercafeFriends(accounts, transfers, cybercafe, rng, 20);
    addCasualSoloPlayers(accounts, rng, 420);
    assertTrue(accounts.size() == 500, "benchmark must contain exactly 500 accounts");

    // Inject a 120-account global broadcast login wave within 20ms to verify broadcast suppression.
    accounts = injectGlobalBroadcastLogin(accounts, rng, 120);

    L119BotClusterCorrelator correlator = new L119BotClusterCorrelator();
    // Warm up JIT once, then measure deterministic execution time.
    List<BotClusterReport> warmup = correlator.correlate(accounts, transfers);
    long startNs = System.nanoTime();
    List<BotClusterReport> run1 = correlator.correlate(accounts, transfers);
    long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
    List<BotClusterReport> run2 = correlator.correlate(accounts, transfers);

    assertTrue(run1.equals(warmup), "warmup and run1 must be identical");
    assertTrue(run1.equals(run2), "deterministic re-run must produce identical results");
    assertTrue(elapsedMs <= 300L, "500-account correlation took " + elapsedMs + "ms (> 300ms)");

    Set<String> flagged = new HashSet<>();
    for (BotClusterReport report : run1) {
      flagged.addAll(report.members());
      verifyReportFeatures(report);
    }

    int tp = 0;
    int fp = 0;
    int cafeFp = 0;
    for (String id : flagged) {
      if (trueBots.contains(id)) {
        tp++;
      } else {
        fp++;
        if (cybercafe.contains(id)) {
          cafeFp++;
        }
      }
    }

    double precision = flagged.isEmpty() ? 0.0 : (double) tp / flagged.size();
    double recall = (double) tp / trueBots.size();
    double cybercafeFpr = (double) cafeFp / cybercafe.size();

    System.out.printf(
        Locale.ROOT,
        "BENCHMARK 500 accounts: clusters=%d, elapsedMs=%d, TP=%d, FP=%d, precision=%.4f, recall=%.4f, cybercafeFPR=%.4f%n",
        run1.size(),
        elapsedMs,
        tp,
        fp,
        precision,
        recall,
        cybercafeFpr);

    assertTrue(run1.size() == 3, "expected 3 studio clusters, got " + run1.size());
    assertTrue(precision >= 0.98, "precision below 98%: " + precision);
    assertTrue(recall >= 0.96, "recall below 96%: " + recall);
    assertTrue(cybercafeFpr <= 0.005, "cybercafeFPR above 0.5%: " + cybercafeFpr);
  }

  private static void verifyReportFeatures(BotClusterReport report) {
    assertTrue(report.members().size() >= 3, "cluster size must be >= 3");
    assertTrue(report.confidenceScore() >= 0.65, "studio confidence should be >= 0.65");
    assertTrue(!report.topSyncPairs().isEmpty(), "topSyncPairs must not be empty");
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
      assertTrue(f.containsKey(key), "missing explainable feature: " + key);
      assertTrue(Double.isFinite(f.get(key)), "non-finite feature: " + key);
    }
    assertTrue(f.get("medianSyncDeltaMs") < 80.0, "medianSyncDeltaMs must be < 80ms");
    assertTrue(f.get("goldAggregationRatio") > 0.5, "studio gold aggregation should be > 0.5");
  }

  private static void testHardGateRejectsSubnetDeviceTransferOnly() {
    Random rng = new Random(11901L);
    List<AccountTelemetry> accounts = new ArrayList<>();
    List<TransferEdge> transfers = new ArrayList<>();
    for (int i = 0; i < 5; i++) {
      String id = "shared_human_" + i;
      List<ActionEvent> events = generateHumanEvents(rng, BASE_EPOCH_MS + i * 500_000L, 60);
      double[] hourly = generateHourlyPattern(rng, 4, 19);
      accounts.add(new AccountTelemetry(id, "192.168.1.0/24", "same_pc_hash", events, hourly));
      if (i > 0) {
        transfers.add(new TransferEdge(id, "shared_human_0", 25_000L, 2));
      }
    }
    L119BotClusterCorrelator correlator = new L119BotClusterCorrelator();
    List<BotClusterReport> reports = correlator.correlate(accounts, transfers);
    assertTrue(
        reports.isEmpty(),
        "same subnet/device/transfer without sync bursts must not form a cluster");
  }

  private static void testLouvainSplitsBridgedStudios() {
    Random rng = new Random(11902L);
    List<AccountTelemetry> accounts = new ArrayList<>();
    List<TransferEdge> transfers = new ArrayList<>();
    Set<String> ignored = new HashSet<>();

    addBotStudio(
        accounts,
        transfers,
        ignored,
        rng,
        "bridgeA",
        10,
        "10.50.1.0/24",
        "dev_bridge_A",
        BASE_EPOCH_MS + 5_000L,
        40_000L,
        25,
        "stage_bridge_a");
    addBotStudio(
        accounts,
        transfers,
        ignored,
        rng,
        "bridgeB",
        10,
        "10.50.2.0/24",
        "dev_bridge_B",
        BASE_EPOCH_MS + 25_500L,
        40_000L,
        25,
        "stage_bridge_b");

    // Create a single accidental bridge between bridgeA_00 and bridgeB_00.
    AccountTelemetry a0 = accounts.get(0);
    AccountTelemetry b0 = accounts.get(10);
    List<ActionEvent> bridgeEventsA = new ArrayList<>(a0.events());
    List<ActionEvent> bridgeEventsB = new ArrayList<>(b0.events());
    for (int k = 0; k < 35; k++) {
      long ts = BASE_EPOCH_MS + 4_000_000L + k * 2_000L;
      bridgeEventsA.add(new ActionEvent(ts, ActionType.SELL_VENDOR, "npc_bridge"));
      bridgeEventsB.add(new ActionEvent(ts + 15L, ActionType.SELL_VENDOR, "npc_bridge"));
    }
    accounts.set(
        0,
        new AccountTelemetry(
            a0.accountId(), a0.subnetCidr(), a0.deviceHash(), bridgeEventsA, a0.hourlyActivity24()));
    accounts.set(
        10,
        new AccountTelemetry(
            b0.accountId(), b0.subnetCidr(), b0.deviceHash(), bridgeEventsB, b0.hourlyActivity24()));

    L119BotClusterCorrelator correlator = new L119BotClusterCorrelator();
    List<BotClusterReport> reports = correlator.correlate(accounts, transfers);
    assertTrue(
        reports.size() == 2,
        "Louvain must split two bridged 10-node studios into 2 clusters, got " + reports.size());
    assertTrue(reports.get(0).members().size() == 10, "first split cluster must have 10 members");
    assertTrue(reports.get(1).members().size() == 10, "second split cluster must have 10 members");
  }

  private static void testBucketBoundaryCaptures76msAcrossTwoBuckets() {
    List<AccountTelemetry> accounts = new ArrayList<>();
    double[] botHourly = new double[24];
    for (int h = 0; h < 20; h++) {
      botHourly[h] = 10.0;
    }
    long[] offsets = {39L, 78L, 115L};
    for (int i = 0; i < 3; i++) {
      List<ActionEvent> events = new ArrayList<>();
      for (int cycle = 0; cycle < 20; cycle++) {
        long base = BASE_EPOCH_MS + cycle * 40_000L + offsets[i];
        events.add(new ActionEvent(base, ActionType.ENTER_STAGE, "stage_bound"));
        events.add(new ActionEvent(base + 10_000L, ActionType.COMPLETE_QUEST, "quest_bound"));
        events.add(new ActionEvent(base + 20_000L, ActionType.EXIT_STAGE, "stage_bound"));
        events.add(new ActionEvent(base + 30_000L, ActionType.SELL_VENDOR, "npc_bound"));
      }
      accounts.add(
          new AccountTelemetry(
              "boundary_" + i, "10.99.0.0/24", "dev_bound", events, botHourly));
    }
    L119BotClusterCorrelator correlator = new L119BotClusterCorrelator();
    List<BotClusterReport> reports = correlator.correlate(accounts, List.of());
    assertTrue(
        reports.size() == 1 && reports.getFirst().members().size() == 3,
        "40ms bucket index must capture 76ms pairs spanning bucket b and b+2");
  }

  private static void testEightHourShiftStudioWithTwentyHourOutlierLogin() {
    Random rng = new Random(11920L);
    long shiftStartMs = BASE_EPOCH_MS + 24L * 3_600_000L;
    long outlierLoginMs = shiftStartMs - 20L * 3_600_000L;
    double[] eightHourShift = generateHourlyPattern(new Random(11921L), 8, 8);
    List<AccountTelemetry> base = new ArrayList<>(20);
    List<AccountTelemetry> withOutlier = new ArrayList<>(20);
    List<TransferEdge> transfers = new ArrayList<>(19);
    addBotStudio(base, transfers, new HashSet<>(), rng, "shift8h", 20, "10.88.1.0/24",
        "dev_shift", shiftStartMs, 45_000L, 30, "stage_shift_01");
    for (int i = 0; i < base.size(); i++) {
      AccountTelemetry acc = base.get(i);
      base.set(i, new AccountTelemetry(
          acc.accountId(), acc.subnetCidr(), acc.deviceHash(), acc.events(), eightHourShift.clone()));
      List<ActionEvent> events = new ArrayList<>(acc.events().size() + 1);
      events.add(new ActionEvent(outlierLoginMs + i * 1_000L, ActionType.LOGIN, "login_gate"));
      events.addAll(acc.events());
      withOutlier.add(new AccountTelemetry(
          acc.accountId(), acc.subnetCidr(), acc.deviceHash(), events, eightHourShift.clone()));
    }

    L119BotClusterCorrelator correlator = new L119BotClusterCorrelator();
    List<BotClusterReport> baseReports = correlator.correlate(base, transfers);
    List<BotClusterReport> outlierReports = correlator.correlate(withOutlier, transfers);
    assertTrue(baseReports.size() == 1 && baseReports.getFirst().members().size() == 20,
        "无离群登录基线 8 小时轮班工作室应 20/20 完整召回");
    assertTrue(outlierReports.size() == 1 && outlierReports.getFirst().members().size() == 20,
        "追加 20 小时前离群 LOGIN 后应仍检出 1 集群且 20/20 完整召回");
    double baseFft = baseReports.getFirst().explainableFeatures().get("avgFftPeakRatio");
    double outlierFft = outlierReports.getFirst().explainableFeatures().get("avgFftPeakRatio");
    assertTrue(outlierFft > 15.0,
        "8 小时轮班工作室追加 20h 前离群 LOGIN 后 avgFftPeakRatio 应 > 15.0，实际: " + outlierFft);
    assertTrue(Math.abs(outlierFft - baseFft) < 1e-6,
        "20h 前离群 LOGIN 不应破坏 avgFftPeakRatio，baseline=" + baseFft + ", outlier=" + outlierFft);
  }

  private static void testSmallAndEmptyInputs() {
    L119BotClusterCorrelator correlator = new L119BotClusterCorrelator();
    assertTrue(correlator.correlate(List.of(), List.of()).isEmpty(), "empty input -> empty result");
    AccountTelemetry solo =
        new AccountTelemetry("solo_only", "", "", List.of(), new double[24]);
    assertTrue(
        correlator.correlate(List.of(solo), null).isEmpty(), "single account -> empty result");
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
      int maxJitterMs,
      String stageName) {
    String muleId = String.format(Locale.ROOT, "%s_%02d", prefix, 0);
    double[] studioHourly = new double[24];
    for (int h = 0; h < 20; h++) {
      studioHourly[h] = 8.0 + (h % 3);
    }
    for (int i = 0; i < size; i++) {
      String id = String.format(Locale.ROOT, "%s_%02d", prefix, i);
      trueBots.add(id);
      List<ActionEvent> events = new ArrayList<>(120);
      for (int c = 0; c < 30; c++) {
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
    String sharedSubnet = "203.0.113.0/24";
    for (int i = 0; i < count; i++) {
      String id = String.format(Locale.ROOT, "cafe_%02d", i);
      cybercafe.add(id);
      List<ActionEvent> events = generateHumanEvents(rng, BASE_EPOCH_MS + rng.nextInt(600_000), 90);
      // Add occasional casual party dungeon entries with realistic human reaction spread (120..900ms).
      for (int p = 0; p < 5; p++) {
        long partyTs = BASE_EPOCH_MS + 1_200_000L + p * 310_000L + 120L + rng.nextInt(780);
        events.add(new ActionEvent(partyTs, ActionType.ENTER_STAGE, "stage_party_" + (p % 3)));
      }
      double[] hourly = generateHourlyPattern(rng, 4 + rng.nextInt(3), 18);
      String device = "cafe_pc_" + (i % 10);
      accounts.add(new AccountTelemetry(id, sharedSubnet, device, events, hourly));
      if (i > 0 && i % 4 == 0) {
        transfers.add(
            new TransferEdge(id, String.format(Locale.ROOT, "cafe_%02d", i - 1), 15_000L, 1));
      }
    }
  }

  private static void addCasualSoloPlayers(
      List<AccountTelemetry> accounts, Random rng, int count) {
    for (int i = 0; i < count; i++) {
      String id = String.format(Locale.ROOT, "solo_%03d", i);
      String subnet = "198.51." + (i / 10) + ".0/24";
      String device = "dev_solo_" + i;
      int eventCount = 40 + rng.nextInt(60);
      List<ActionEvent> events =
          generateHumanEvents(rng, BASE_EPOCH_MS + rng.nextInt(3_600_000), eventCount);
      double[] hourly = generateHourlyPattern(rng, 2 + rng.nextInt(5), rng.nextInt(24));
      accounts.add(new AccountTelemetry(id, subnet, device, events, hourly));
    }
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
      // Log-uniform human interval spread from ~150ms to ~180s produces high IAI entropy.
      double u = rng.nextDouble();
      long delta = (long) Math.exp(Math.log(150.0) + u * (Math.log(180_000.0) - Math.log(150.0)));
      ts += delta;
      ActionType type = types[rng.nextInt(types.length)];
      String target = "target_" + rng.nextInt(25);
      events.add(new ActionEvent(ts, type, target));
    }
    return events;
  }

  private static double[] generateHourlyPattern(Random rng, int activeHours, int startHour) {
    double[] hourly = new double[24];
    for (int k = 0; k < activeHours; k++) {
      int h = (startHour + k) % 24;
      hourly[h] = 1.0 + rng.nextDouble() * 5.0;
    }
    return hourly;
  }

  private static List<AccountTelemetry> injectGlobalBroadcastLogin(
      List<AccountTelemetry> accounts, Random rng, int affectedCount) {
    List<AccountTelemetry> updated = new ArrayList<>(accounts.size());
    long broadcastTs = BASE_EPOCH_MS + 9_000_000L;
    for (int i = 0; i < accounts.size(); i++) {
      AccountTelemetry acc = accounts.get(i);
      if (i < affectedCount) {
        List<ActionEvent> events = new ArrayList<>(acc.events());
        events.add(new ActionEvent(broadcastTs + rng.nextInt(20), ActionType.LOGIN, "global_gate"));
        updated.add(
            new AccountTelemetry(
                acc.accountId(), acc.subnetCidr(), acc.deviceHash(), events, acc.hourlyActivity24()));
      } else {
        updated.add(acc);
      }
    }
    return updated;
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
    assertions++;
  }
}

// 【模块职责】验证 L119 建边期行为熵门控、低权 IP 辅助上限与网吧亲友团零误伤对抗场景。
// 【上游入口与下游输出】直接调用 L119BotClusterCorrelator_PR1440 与 L119CybercafeGuardPolicy，断言误报率与工作室精确率/召回率。
// 【线程模型与不变量】固定随机种子可复现；不依赖数据库、网络端口或在线会话，纯内存离线回归。
// 【安全修改指南（供人类与轻量 AI 阅读）】禁止弱化 cybercafeFPR<=0.5%、precision>=98%、recall>=96% 三项验收断言。

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import org.jfzr.forensics.L119ForensicModels.AccountProfile;
import org.jfzr.forensics.L119ForensicModels.ActionEvent;
import org.jfzr.forensics.L119ForensicModels.BehaviorFingerprint;
import org.jfzr.forensics.L119ForensicModels.BotClusterReport;
import org.jfzr.forensics.L119ForensicModels.CandidateEdge;
import org.jfzr.forensics.L119ForensicModels.CorrelationSummary;
import org.jfzr.forensics.L119ForensicModels.EdgeGateDecision;
import org.jfzr.forensics.L119ForensicModels.GoldTransfer;

public final class L119BotClusterCorrelatorTest_PR1440 {
  private static final int CYBERCAFE_SIZE = 20;
  private static final int STUDIO_COUNT = 3;
  private static final int STUDIO_SIZE = 20;
  private static final long SIX_HOURS_MS = 6L * 3600L * 1000L;

  private L119BotClusterCorrelatorTest_PR1440() {}

  public static void main(String[] args) {
    testNetworkBonusCapAndNoPureIpEdge();
    testEntropyAndSyncHardGates();
    testCybercafeWithAccidentalSyncAndDonationsStillZeroFp();
    testCybercafeVsThreeBotStudiosStressBenchmark();
    System.out.println("ALL L119 FORENSICS TESTS PASSED");
  }

  private static void testNetworkBonusCapAndNoPureIpEdge() {
    L119CybercafeGuardPolicy policy = L119CybercafeGuardPolicy.defaults();
    AccountProfile a = new AccountProfile("cafe-a", "203.0.113.42", "dev-same", 0.25);
    AccountProfile b = new AccountProfile("cafe-b", "203.0.113.42", "dev-same", 0.25);
    double bonus = policy.computeNetworkBonus(a, b);
    assertTrue(bonus <= 0.10 + 1e-9, "Network bonus must be capped at 0.10, got " + bonus);
    assertTrue(bonus > 0.0, "Same IP + device should yield non-zero auxiliary bonus");

    BehaviorFingerprint botFpA = new BehaviorFingerprint("bot-a", 1.0, 20.0, 0.9, 0.95, 200);
    BehaviorFingerprint botFpB = new BehaviorFingerprint("bot-b", 1.0, 20.0, 0.9, 0.95, 200);
    EdgeGateDecision noTrigger =
        policy.evaluateEdgeGate(botFpA, botFpB, 0.0, false, false, bonus);
    assertTrue(!noTrigger.accepted(), "Pure network match without behavioral trigger must be rejected");
    assertTrue(
        "NO_BEHAVIORAL_TRIGGER".equals(noTrigger.rejectReason()),
        "Expected NO_BEHAVIORAL_TRIGGER, got " + noTrigger.rejectReason());

    L119BotClusterCorrelator_PR1440 correlator = new L119BotClusterCorrelator_PR1440(policy);
    CorrelationSummary emptyActions = correlator.correlate(List.of(a, b), List.of(), List.of());
    assertTrue(emptyActions.clusters().isEmpty(), "Pure same-IP profiles must produce 0 clusters");
  }

  private static void testEntropyAndSyncHardGates() {
    L119CybercafeGuardPolicy policy = L119CybercafeGuardPolicy.defaults();
    BehaviorFingerprint humanA = new BehaviorFingerprint("h-a", 4.85, 2.3, 0.25, 0.05, 300);
    BehaviorFingerprint humanB = new BehaviorFingerprint("h-b", 5.10, 2.1, 0.25, 0.04, 300);
    EdgeGateDecision highEntropy =
        policy.evaluateEdgeGate(humanA, humanB, 0.80, true, false, 0.10);
    assertTrue(!highEntropy.accepted(), "High-entropy human pair must be blocked");

    BehaviorFingerprint midA = new BehaviorFingerprint("m-a", 3.2, 5.0, 0.40, 0.40, 300);
    BehaviorFingerprint midB = new BehaviorFingerprint("m-b", 3.2, 5.0, 0.40, 0.42, 300);
    EdgeGateDecision lowBot = policy.evaluateEdgeGate(midA, midB, 0.60, true, false, 0.10);
    assertTrue(!lowBot.accepted(), "avgBotLikelihood < 0.45 must be blocked");

    BehaviorFingerprint botA = new BehaviorFingerprint("b-a", 1.1, 18.0, 0.90, 0.92, 300);
    BehaviorFingerprint botB = new BehaviorFingerprint("b-b", 1.2, 16.0, 0.88, 0.90, 300);
    EdgeGateDecision lowSync = policy.evaluateEdgeGate(botA, botB, 0.20, true, false, 0.10);
    assertTrue(!lowSync.accepted(), "syncRatio < 0.25 must be blocked");

    EdgeGateDecision validBot = policy.evaluateEdgeGate(botA, botB, 0.72, true, true, 0.10);
    assertTrue(validBot.accepted(), "Synchronized low-entropy bot pair must be accepted");
  }

  private static void testCybercafeWithAccidentalSyncAndDonationsStillZeroFp() {
    Random rng = new Random(998877L);
    List<AccountProfile> profiles = new ArrayList<>();
    List<ActionEvent> actions = new ArrayList<>();
    List<GoldTransfer> transfers = new ArrayList<>();

    Set<String> cafeAccounts = generateCybercafeCohort(rng, profiles, actions, transfers);
    // Inject 10 accidental simultaneous boss-pull bursts (< 80ms) and one-way guild donations
    for (int burst = 0; burst < 10; burst++) {
      long burstTs = 5_000_000L + burst * 120_000L;
      for (String acc : cafeAccounts) {
        actions.add(new ActionEvent(acc, burstTs + rng.nextInt(40), "BOSS_PULL", "stage_crimson_citadel"));
      }
    }
    for (int i = 1; i <= 5; i++) {
      String donor = String.format("cafe-%02d", i);
      transfers.add(new GoldTransfer(donor, "cafe-00", 200_000L, 6_000_000L + i * 1_000L, "MAIL"));
    }

    CorrelationSummary summary = new L119BotClusterCorrelator_PR1440().correlate(profiles, actions, transfers);
    assertTrue(
        summary.clusters().isEmpty(),
        "High-entropy cybercafe friends with accidental sync + guild donations must yield 0 clusters");
    assertTrue(
        summary.edgesBlockedByEntropyGate() > 0,
        "Expected entropy/sync gate to actively block candidate edges from cybercafe cohort");
  }

  private static void testCybercafeVsThreeBotStudiosStressBenchmark() {
    Random rng = new Random(2026119L);
    List<AccountProfile> profiles = new ArrayList<>();
    List<ActionEvent> actions = new ArrayList<>();
    List<GoldTransfer> transfers = new ArrayList<>();

    Set<String> cybercafeAccounts = generateCybercafeCohort(rng, profiles, actions, transfers);
    Set<String> botAccounts = generateThreeBotStudios(rng, profiles, actions, transfers);

    L119BotClusterCorrelator_PR1440 correlator = new L119BotClusterCorrelator_PR1440();
    CorrelationSummary summary = correlator.correlate(profiles, actions, transfers);

    Set<String> flaggedAccounts = collectFlaggedAccounts(summary.clusters());
    int cybercafeFalsePositives = countIntersection(flaggedAccounts, cybercafeAccounts);
    double cybercafeFpr = (double) cybercafeFalsePositives / cybercafeAccounts.size();
    int truePositives = countIntersection(flaggedAccounts, botAccounts);
    int falsePositives = flaggedAccounts.size() - truePositives;
    double precision =
        flaggedAccounts.isEmpty() ? 0.0 : (double) truePositives / (truePositives + falsePositives);
    double recall = (double) truePositives / botAccounts.size();

    double cafeMeanEntropy = meanEntropyFor(summary, cybercafeAccounts);
    double botMeanEntropy = meanEntropyFor(summary, botAccounts);

    System.out.printf(
        "L119 BENCHMARK: cybercafeFPR=%.2f%% (FP=%d/%d, meanEntropy=%.3f), "
            + "studios=%d, precision=%.2f%%, recall=%.2f%% (botMeanEntropy=%.3f)%n",
        cybercafeFpr * 100.0,
        cybercafeFalsePositives,
        cybercafeAccounts.size(),
        cafeMeanEntropy,
        summary.clusters().size(),
        precision * 100.0,
        recall * 100.0,
        botMeanEntropy);

    assertTrue(cafeMeanEntropy > 4.0, "Cybercafe mean IAI entropy must be > 4.0 bits, got " + cafeMeanEntropy);
    assertTrue(cybercafeFalsePositives == 0, "Cybercafe false positives must be 0, got " + cybercafeFalsePositives);
    assertTrue(cybercafeFpr <= 0.005, "cybercafeFPR must be <= 0.5%, got " + cybercafeFpr);
    assertTrue(summary.clusters().size() == STUDIO_COUNT, "Expected 3 studio clusters, got " + summary.clusters().size());
    assertTrue(precision >= 0.98, "Precision must be >= 98%, got " + precision);
    assertTrue(recall >= 0.96, "Recall must be >= 96%, got " + recall);

    verifyExplainableClusterMetrics(summary.clusters());
  }

  private static Set<String> generateCybercafeCohort(
      Random rng,
      List<AccountProfile> profiles,
      List<ActionEvent> actions,
      List<GoldTransfer> transfers) {
    Set<String> accounts = new HashSet<>();
    List<String> ordered = new ArrayList<>();
    for (int i = 0; i < CYBERCAFE_SIZE; i++) {
      String acc = String.format("cafe-%02d", i);
      accounts.add(acc);
      ordered.add(acc);
      profiles.add(new AccountProfile(acc, "203.0.113.42", "cafe-pc-" + i, 0.25));
      generateHumanEveningActions(rng, acc, actions);
    }
    generatePairwiseMutualFriendGoldTransfers(rng, ordered, transfers);
    return accounts;
  }

  private static void generateHumanEveningActions(
      Random rng, String accountId, List<ActionEvent> actions) {
    long t = 10_000L + rng.nextInt(15_000);
    int emitted = 0;
    while (t < SIX_HOURS_MS && emitted < 600) {
      actions.add(new ActionEvent(accountId, t, "SKILL_CAST", "stage_crimson_citadel"));
      emitted++;
      // Realistic human reaction/pacing spread across 50ms..4200ms (high entropy > 4.5 bits)
      long intervalMs = 150L + rng.nextInt(3_200) + (long) (rng.nextDouble() * 800.0);
      t += intervalMs;
    }
  }

  private static void generatePairwiseMutualFriendGoldTransfers(
      Random rng, List<String> cafeAccounts, List<GoldTransfer> transfers) {
    for (int i = 0; i < cafeAccounts.size(); i++) {
      String a = cafeAccounts.get(i);
      String b = cafeAccounts.get((i + 1) % cafeAccounts.size());
      long ts = 1_000_000L + i * 60_000L;
      long amount = 15_000L + rng.nextInt(25_000);
      transfers.add(new GoldTransfer(a, b, amount, ts, "TRADE"));
      transfers.add(new GoldTransfer(b, a, amount + 2_000L, ts + 30_000L, "TRADE"));
    }
  }

  private static Set<String> generateThreeBotStudios(
      Random rng,
      List<AccountProfile> profiles,
      List<ActionEvent> actions,
      List<GoldTransfer> transfers) {
    Set<String> bots = new HashSet<>();
    generateOneStudio(rng, 1, 1_200L, 0.92, "SAME_IP", 500_000L, bots, profiles, actions, transfers);
    generateOneStudio(rng, 2, 1_600L, 0.84, "SAME_SUBNET", 400_000L, bots, profiles, actions, transfers);
    generateOneStudio(rng, 3, 2_000L, 0.88, "DISTINCT_PROXY", 350_000L, bots, profiles, actions, transfers);
    return bots;
  }

  private static void generateOneStudio(
      Random rng,
      int studioIdx,
      long periodMs,
      double onlineRatio,
      String ipMode,
      long funnelGold,
      Set<String> bots,
      List<AccountProfile> profiles,
      List<ActionEvent> actions,
      List<GoldTransfer> transfers) {
    String hubAccount = String.format("studio%d-00", studioIdx);
    List<String> members = new ArrayList<>();
    for (int i = 0; i < STUDIO_SIZE; i++) {
      String acc = String.format("studio%d-%02d", studioIdx, i);
      bots.add(acc);
      members.add(acc);
      String ip = resolveStudioIp(studioIdx, i, ipMode);
      String device = "SAME_IP".equals(ipMode) ? "vm-clone-" + studioIdx : "vm-" + studioIdx + "-" + i;
      profiles.add(new AccountProfile(acc, ip, device, onlineRatio));
      if (i > 0) {
        transfers.add(new GoldTransfer(acc, hubAccount, funnelGold, 2_000_000L + i * 1_000L, "MAIL"));
      }
    }
    long baseStart = 300_000L * studioIdx + 17L * studioIdx;
    for (int step = 0; step < 300; step++) {
      long masterTs = baseStart + step * periodMs;
      for (String acc : members) {
        long jitter = rng.nextInt(35);
        actions.add(new ActionEvent(acc, masterTs + jitter, "SKILL_CAST", "stage_crimson_citadel"));
      }
    }
  }

  private static String resolveStudioIp(int studioIdx, int memberIdx, String ipMode) {
    if ("SAME_IP".equals(ipMode)) {
      return "198.51." + (100 + studioIdx) + ".10";
    }
    if ("SAME_SUBNET".equals(ipMode)) {
      return "198.51." + (100 + studioIdx) + "." + (10 + memberIdx);
    }
    return "100." + (64 + studioIdx) + "." + (10 + memberIdx) + ".5";
  }

  private static void verifyExplainableClusterMetrics(List<BotClusterReport> clusters) {
    boolean sawZeroSubnetStudio = false;
    for (BotClusterReport report : clusters) {
      assertTrue(report.accountIds().size() == STUDIO_SIZE, "Expected 20 accounts in " + report.clusterId());
      assertTrue(report.meanIaiEntropy() < 2.5, "Studio entropy should be low, got " + report.meanIaiEntropy());
      assertTrue(report.meanFftPeakRatio() > 8.0, "Studio FFT peak ratio should be high, got " + report.meanFftPeakRatio());
      assertTrue(report.syncPairCount() > 0, "Studio must have syncPairCount > 0");
      assertTrue(report.goldFunnelHubRatio() >= 0.95, "Expected goldFunnelHubRatio >= 0.95, got " + report.goldFunnelHubRatio());
      if (report.sameSubnetRatio() < 0.01) {
        sawZeroSubnetStudio = true;
      }
      for (CandidateEdge edge : report.edges()) {
        assertTrue(edge.networkBonus() <= 0.10 + 1e-9, "Edge networkBonus exceeded 0.10");
        assertTrue(edge.avgBotLikelihood() >= 0.45, "Edge avgBotLikelihood < 0.45");
        assertTrue(edge.syncRatio() >= 0.25, "Edge syncRatio < 0.25");
      }
    }
    assertTrue(sawZeroSubnetStudio, "Distinct-proxy studio must still be detected with sameSubnetRatio == 0.0");
  }

  private static Set<String> collectFlaggedAccounts(List<BotClusterReport> clusters) {
    Set<String> flagged = new HashSet<>();
    for (BotClusterReport cluster : clusters) {
      flagged.addAll(cluster.accountIds());
    }
    return flagged;
  }

  private static int countIntersection(Set<String> a, Set<String> b) {
    int count = 0;
    for (String item : a) {
      if (b.contains(item)) {
        count++;
      }
    }
    return count;
  }

  private static double meanEntropyFor(CorrelationSummary summary, Set<String> accounts) {
    double sum = 0.0;
    for (String account : accounts) {
      sum += summary.fingerprints().get(account).iaiEntropyBits();
    }
    return sum / accounts.size();
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}

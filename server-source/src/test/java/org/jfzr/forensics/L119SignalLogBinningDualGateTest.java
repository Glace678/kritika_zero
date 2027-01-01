// 【模块职责】定向回归验证 L119 信号分层、对数分桶、双通道门控、随机主控抗绕过与 NaN/Infinity 参数防御。
// 【上游入口与下游输出】独立 main 断言入口，覆盖 5 类已证实缺陷（主聚类器与 PR1440 平行实现），零文件与写库副作用。
// 【线程模型与不变量】固定随机种子可复现；纯离线只读测试，严禁放宽网吧零误报与工作室召回阈值。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L119* 实现后运行本测试并保持退出码 0。

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import org.jfzr.forensics.L119ForensicModels.AccountProfile;
import org.jfzr.forensics.L119ForensicModels.BehaviorFingerprint;
import org.jfzr.forensics.L119ForensicModels.CorrelationSummary;
import org.jfzr.forensics.L119ForensicModels.EdgeGateDecision;
import org.jfzr.forensics.L119ForensicModels.GoldTransfer;
import org.jfzr.forensics.L119ForensicsModels.AccountTelemetry;
import org.jfzr.forensics.L119ForensicsModels.ActionEvent;
import org.jfzr.forensics.L119ForensicsModels.ActionType;
import org.jfzr.forensics.L119ForensicsModels.BotClusterReport;
import org.jfzr.forensics.L119ForensicsModels.TransferEdge;

public final class L119SignalLogBinningDualGateTest {
  private static final long BASE_EPOCH_MS = 1_735_689_600_000L;
  private static int assertions;

  private L119SignalLogBinningDualGateTest() {}

  public static void main(String[] args) {
    testCase1FiveCybercafeFriends12hPartyAnd1000GoldLoan();
    testCase2FourCybercafeFriendsLongDungeonIntervalsLogBinning();
    testCase3StaggeredBotsPureGoldFunnelIdleWarehouseHub();
    testCase4TwentyBotStudioRandomMasterDelayAntiBypass();
    testCase5NonFiniteDoubleValidationInGuardPolicy();
    System.out.println("PASS L119SignalLogBinningDualGateTest (" + assertions + " assertions)");
  }

  private static void testCase1FiveCybercafeFriends12hPartyAnd1000GoldLoan() {
    Random rng = new Random(119101L);
    List<AccountTelemetry> mainAccounts = new ArrayList<>();
    List<AccountProfile> pr1440Profiles = new ArrayList<>();
    List<L119ForensicModels.ActionEvent> pr1440Actions = new ArrayList<>();
    Set<String> memberIds = new HashSet<>();

    double[] twelveHourPattern = new double[24];
    for (int h = 10; h < 22; h++) {
      twelveHourPattern[h] = 5.0;
    }

    long[] runStarts = new long[20];
    long[] runDurations = new long[20];
    long cursor = BASE_EPOCH_MS;
    for (int r = 0; r < 20; r++) {
      runStarts[r] = cursor;
      runDurations[r] = 90_000L + rng.nextInt(60_001);
      cursor += runDurations[r] + 30_000L + rng.nextInt(90_000);
    }

    for (int i = 0; i < 5; i++) {
      String id = "cafe_friend_" + i;
      memberIds.add(id);
      List<ActionEvent> events = new ArrayList<>();
      for (int r = 0; r < 20; r++) {
        long tEnter = runStarts[r] + rng.nextInt(25);
        long tQuest = runStarts[r] + runDurations[r] - 2_000L + rng.nextInt(25);
        long tExit = runStarts[r] + runDurations[r] + rng.nextInt(25);
        events.add(new ActionEvent(tEnter, ActionType.ENTER_STAGE, "stage_party_ruins"));
        events.add(new ActionEvent(tQuest, ActionType.COMPLETE_QUEST, "quest_party_ruins"));
        events.add(new ActionEvent(tExit, ActionType.EXIT_STAGE, "stage_party_ruins"));
        pr1440Actions.add(
            new L119ForensicModels.ActionEvent(id, tEnter, "ENTER_STAGE", "stage_party_ruins"));
        pr1440Actions.add(
            new L119ForensicModels.ActionEvent(id, tQuest, "COMPLETE_QUEST", "quest_party_ruins"));
        pr1440Actions.add(
            new L119ForensicModels.ActionEvent(id, tExit, "EXIT_STAGE", "stage_party_ruins"));
      }
      mainAccounts.add(
          new AccountTelemetry(id, "203.0.113.0/24", "cafe_pc_" + i, events, twelveHourPattern));
      pr1440Profiles.add(new AccountProfile(id, "203.0.113.42", "cafe_pc_" + i, 0.50));
    }

    List<TransferEdge> loanTransfers = List.of(new TransferEdge("cafe_friend_1", "cafe_friend_0", 1_000L, 1));
    List<GoldTransfer> pr1440Loans =
        List.of(new GoldTransfer("cafe_friend_1", "cafe_friend_0", 1_000L, BASE_EPOCH_MS + 50_000L, "TRADE"));

    double goldAgg = L119ClusterReportBuilder.computeGoldAggregation(memberIds, loanTransfers);
    assertTrue(
        goldAgg == 0.0,
        "Single 1000-gold loan must produce goldAggregationRatio == 0.0, got " + goldAgg);

    List<BotClusterReport> mainReports =
        new L119BotClusterCorrelator().correlate(mainAccounts, loanTransfers);
    assertTrue(
        mainReports.isEmpty(),
        "Main correlator must flag 0/5 cybercafe party friends, got clusters=" + mainReports.size());

    CorrelationSummary pr1440Summary =
        new L119BotClusterCorrelator_PR1440().correlate(pr1440Profiles, pr1440Actions, pr1440Loans);
    assertTrue(
        pr1440Summary.clusters().isEmpty(),
        "PR1440 correlator must flag 0/5 cybercafe party friends, got clusters="
            + pr1440Summary.clusters().size());
  }

  private static void testCase2FourCybercafeFriendsLongDungeonIntervalsLogBinning() {
    Random rng = new Random(119102L);
    List<AccountProfile> profiles = new ArrayList<>();
    List<L119ForensicModels.ActionEvent> actions = new ArrayList<>();

    long[] runTs = new long[45];
    long cursor = BASE_EPOCH_MS;
    for (int r = 0; r < runTs.length; r++) {
      runTs[r] = cursor;
      cursor += 40_000L + rng.nextInt(120_001);
    }

    for (int i = 0; i < 4; i++) {
      String id = "cafe_long_" + i;
      profiles.add(new AccountProfile(id, "203.0.113.88", "cafe_long_pc_" + i, 0.25));
      long[] timestamps = new long[runTs.length];
      for (int r = 0; r < runTs.length; r++) {
        long ts = runTs[r] + rng.nextInt(25);
        timestamps[r] = ts;
        actions.add(new L119ForensicModels.ActionEvent(id, ts, "ENTER_STAGE", "stage_catacomb"));
      }
      BehaviorFingerprint fp = L119BehaviorSignalExtractor.extract(id, timestamps, 0.25);
      assertTrue(
          fp.iaiEntropyBits() > 2.0,
          "40s-160s dungeon intervals must preserve high entropy > 2.0 bits, got "
              + fp.iaiEntropyBits());
    }

    // Verify fixed 500ms and 1000ms macros still yield very low entropy and high botLikelihood.
    long[] macro500 = new long[60];
    long[] macro1000 = new long[60];
    for (int i = 0; i < 60; i++) {
      macro500[i] = BASE_EPOCH_MS + i * 500L;
      macro1000[i] = BASE_EPOCH_MS + i * 1_000L;
    }
    BehaviorFingerprint fp500 = L119BehaviorSignalExtractor.extract("macro500", macro500, 0.90);
    BehaviorFingerprint fp1000 = L119BehaviorSignalExtractor.extract("macro1000", macro1000, 0.90);
    assertTrue(fp500.iaiEntropyBits() < 0.5, "500ms macro entropy must stay < 0.5");
    assertTrue(fp1000.iaiEntropyBits() < 0.5, "1000ms macro entropy must stay < 0.5");
    assertTrue(fp500.botLikelihood() >= 0.65, "500ms macro botLikelihood must stay >= 0.65");
    assertTrue(fp1000.botLikelihood() >= 0.65, "1000ms macro botLikelihood must stay >= 0.65");

    CorrelationSummary summary =
        new L119BotClusterCorrelator_PR1440().correlate(profiles, actions, List.of());
    assertTrue(
        summary.clusters().isEmpty(),
        "4 cybercafe friends with 40s-160s intervals must yield 0/4 flagged, got clusters="
            + summary.clusters().size());
  }

  private static void testCase3StaggeredBotsPureGoldFunnelIdleWarehouseHub() {
    L119CybercafeGuardPolicy policy = L119CybercafeGuardPolicy.defaults();
    BehaviorFingerprint botFp = new BehaviorFingerprint("stagger-bot", 0.6, 15.0, 0.90, 0.88, 120);
    BehaviorFingerprint idleHubFp = new BehaviorFingerprint("idle-hub", 5.0, 1.0, 0.20, 0.0, 0);
    EdgeGateDecision pureFunnelDecision =
        policy.evaluateEdgeGate(botFp, idleHubFp, 0.0, false, true, 0.0);
    assertTrue(
        pureFunnelDecision.accepted(),
        "Pure GOLD_FUNNEL edge from bot to idle hub must be accepted, rejected by: "
            + pureFunnelDecision.rejectReason());

    BehaviorFingerprint humanA = new BehaviorFingerprint("h-a", 4.6, 2.0, 0.25, 0.02, 200);
    BehaviorFingerprint humanB = new BehaviorFingerprint("h-b", 4.8, 2.1, 0.25, 0.02, 200);
    EdgeGateDecision humanFunnelDecision =
        policy.evaluateEdgeGate(humanA, humanB, 0.0, false, true, 0.10);
    assertTrue(
        !humanFunnelDecision.accepted(),
        "High-entropy human pair must still be blocked on pure GOLD_FUNNEL channel");

    Random rng = new Random(119103L);
    List<AccountProfile> profiles = new ArrayList<>();
    List<L119ForensicModels.ActionEvent> actions = new ArrayList<>();
    List<GoldTransfer> transfers = new ArrayList<>();

    String hubId = "warehouse-hub-00";
    profiles.add(new AccountProfile(hubId, "198.51.200.1", "hub-pc-0", 0.20));

    int farmerCount = 8;
    for (int i = 1; i <= farmerCount; i++) {
      String farmerId = "stagger-farmer-" + i;
      profiles.add(new AccountProfile(farmerId, "198.51.200." + (i + 1), "vm-" + i, 0.90));
      // Completely staggered time windows (30 minutes apart) so syncHits == 0.
      long start = BASE_EPOCH_MS + i * 1_800_000L;
      for (int step = 0; step < 120; step++) {
        actions.add(
            new L119ForensicModels.ActionEvent(
                farmerId, start + step * 1_200L + rng.nextInt(15), "SKILL_CAST", "stage_mine"));
      }
      transfers.add(new GoldTransfer(farmerId, hubId, 250_000L, start + 500_000L, "MAIL"));
    }

    CorrelationSummary summary =
        new L119BotClusterCorrelator_PR1440().correlate(profiles, actions, transfers);
    Set<String> flagged = new HashSet<>();
    for (L119ForensicModels.BotClusterReport report : summary.clusters()) {
      flagged.addAll(report.accountIds());
    }
    assertTrue(flagged.contains(hubId), "Idle warehouse hub must be flagged (100% hub recall)");
    assertTrue(
        flagged.size() == farmerCount + 1,
        "Expected all " + (farmerCount + 1) + " staggered studio accounts flagged, got " + flagged.size());
  }

  private static void testCase4TwentyBotStudioRandomMasterDelayAntiBypass() {
    Random rng = new Random(119104L);
    int studioSize = 20;
    List<AccountProfile> pr1440Profiles = new ArrayList<>();
    List<L119ForensicModels.ActionEvent> pr1440Actions = new ArrayList<>();
    List<AccountTelemetry> mainAccounts = new ArrayList<>();

    double[] studioHourly = new double[24];
    for (int h = 0; h < 20; h++) {
      studioHourly[h] = 8.0;
    }

    long[] masterSteps = new long[160];
    long cursor = BASE_EPOCH_MS;
    for (int s = 0; s < masterSteps.length; s++) {
      cursor += 500L + rng.nextInt(2_001); // random master delay in [500ms, 2500ms]
      masterSteps[s] = cursor;
    }

    ActionType[] cycleTypes = {
      ActionType.ENTER_STAGE,
      ActionType.COMPLETE_QUEST,
      ActionType.EXIT_STAGE,
      ActionType.SELL_VENDOR
    };

    for (int i = 0; i < studioSize; i++) {
      String id = String.format("rand_sync_%02d", i);
      pr1440Profiles.add(new AccountProfile(id, "100.70.1." + (i + 10), "vm_rand_" + i, 0.90));
      List<ActionEvent> mainEvents = new ArrayList<>(masterSteps.length);
      for (int s = 0; s < masterSteps.length; s++) {
        long ts = masterSteps[s] + rng.nextInt(30);
        pr1440Actions.add(new L119ForensicModels.ActionEvent(id, ts, "SKILL_CAST", "stage_ruins"));
        mainEvents.add(new ActionEvent(ts, cycleTypes[s % cycleTypes.length], "stage_ruins"));
      }
      mainAccounts.add(
          new AccountTelemetry(id, "100.70.1.0/24", "vm_rand_" + (i % 2), mainEvents, studioHourly));
    }

    CorrelationSummary pr1440Summary =
        new L119BotClusterCorrelator_PR1440().correlate(pr1440Profiles, pr1440Actions, List.of());
    Set<String> pr1440Flagged = new HashSet<>();
    for (L119ForensicModels.BotClusterReport report : pr1440Summary.clusters()) {
      pr1440Flagged.addAll(report.accountIds());
    }
    double pr1440Recall = (double) pr1440Flagged.size() / studioSize;
    assertTrue(
        pr1440Recall >= 0.96,
        "PR1440 recall on [500ms,2500ms] random-delay studio must be >= 96%, got "
            + (pr1440Recall * 100.0)
            + "%");

    List<BotClusterReport> mainReports =
        new L119BotClusterCorrelator().correlate(mainAccounts, List.of());
    Set<String> mainFlagged = new HashSet<>();
    for (BotClusterReport report : mainReports) {
      mainFlagged.addAll(report.members());
    }
    assertTrue(
        mainFlagged.size() == studioSize,
        "Main correlator recall on [500ms,2500ms] random-delay studio must be 100%, got "
            + mainFlagged.size()
            + "/"
            + studioSize);
  }

  private static void testCase5NonFiniteDoubleValidationInGuardPolicy() {
    double[] badValues = {Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY};
    for (double bad : badValues) {
      expectIllegalArg(
          () -> new L119CybercafeGuardPolicy(80L, 5, bad, 0.45, 4.0, 0.10, 3, 100_000L, 0.85, 3),
          "minSyncRatio=" + bad);
      expectIllegalArg(
          () -> new L119CybercafeGuardPolicy(80L, 5, 0.25, bad, 4.0, 0.10, 3, 100_000L, 0.85, 3),
          "minAvgBotLikelihood=" + bad);
      expectIllegalArg(
          () -> new L119CybercafeGuardPolicy(80L, 5, 0.25, 0.45, bad, 0.10, 3, 100_000L, 0.85, 3),
          "highEntropyHumanFloorBits=" + bad);
      expectIllegalArg(
          () -> new L119CybercafeGuardPolicy(80L, 5, 0.25, 0.45, 4.0, bad, 3, 100_000L, 0.85, 3),
          "maxNetworkBonus=" + bad);
      expectIllegalArg(
          () -> new L119CybercafeGuardPolicy(80L, 5, 0.25, 0.45, 4.0, 0.10, 3, 100_000L, bad, 3),
          "funnelOneWayRatio=" + bad);

      L119CybercafeGuardPolicy policy = L119CybercafeGuardPolicy.defaults();
      BehaviorFingerprint botA = new BehaviorFingerprint("b-a", 1.0, 15.0, 0.90, 0.90, 100);
      BehaviorFingerprint botB = new BehaviorFingerprint("b-b", 1.0, 15.0, 0.90, 0.90, 100);
      expectIllegalArg(
          () -> policy.evaluateEdgeGate(botA, botB, bad, true, false, 0.05),
          "evaluateEdgeGate syncRatio=" + bad);
      expectIllegalArg(
          () -> policy.evaluateEdgeGate(botA, botB, 0.60, true, false, bad),
          "evaluateEdgeGate networkBonus=" + bad);
    }
  }

  private static void expectIllegalArg(Runnable call, String label) {
    try {
      call.run();
    } catch (IllegalArgumentException expected) {
      assertions++;
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException for " + label);
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
    assertions++;
  }
}

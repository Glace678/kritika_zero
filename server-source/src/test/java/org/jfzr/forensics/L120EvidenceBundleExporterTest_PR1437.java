// 【模块职责】验证 L120 证据包导出与独立离线重放核验器的正确性、防篡改、漂移检测、单证告警与性能指标。
// 【上游入口与下游输出】直接由 JDK 21 main 方法执行；覆盖 6 组场景并在失败时抛出断言异常。
// 【线程模型与不变量】所有测试使用独立内存引擎与 SQLite 内存库，不污染现网状态或磁盘。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增核验规则时同步补充断言，保持单案耗时门禁 <= 50ms。

package org.jfzr.forensics;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.FairPlayEnforcementEngine.Decision;
import org.jfzr.fairplay.FairPlayEnforcementEngine.Grade;
import org.jfzr.fairplay.FairPlayEnforcementEngine.Policy;
import org.jfzr.fairplay.Signal;
import org.jfzr.forensics.L120EvidenceBundleModels_WT6.BundleHeader;
import org.jfzr.forensics.L120EvidenceBundleModels_WT6.CrossEvidenceItem;
import org.jfzr.forensics.L120EvidenceBundleModels_WT6.PolicySnapshot;
import org.jfzr.forensics.L120EvidenceBundleModels_WT6.ReplayConfidence;
import org.jfzr.forensics.L120EvidenceBundleModels_WT6.SignalEvidenceRecord;
import org.jfzr.forensics.L120EvidenceBundleModels_WT6.StepReplayDiff;
import org.jfzr.forensics.L120EvidenceBundleModels_WT6.VerificationReport;
import org.jfzr.forensics.L120EvidenceBundleModels_WT6.WeightSource;

/** L120 证据包导出器与离线重放核验器回归测试套件。 */
public final class L120EvidenceBundleExporterTest_PR1437 {
  private static final byte[] TEST_HMAC_KEY =
      "l120-forensics-offline-replay-test-key".getBytes(StandardCharsets.UTF_8);

  public static void main(String[] args) throws Exception {
    testExactMultiStepDecayWindowAndHardSignalReplay();
    testScoreAndIntegrityTamperingDetection();
    testThresholdDriftDetectionRelaxedAndStrict();
    testSingleEvidenceIsolationRiskAndMitigations();
    testLegacyDbMissingWeightExactAndAmbiguousDegradation();
    testSingleCaseExportAndReplayLatencyBudget();
    testV2JournalExactWeightAndAssumedPolicyConfidence();
    testMixedV1AndV2RowsAndMalformedDetailFailClosed();
    testMissingEvidenceTableReturnsEmptyBundleSafely();
    System.out.println("L120EvidenceBundleExporterTest_PR1437: ALL 9 TEST SUITES PASSED");
  }

  /** 用例 1：多步指数衰减 + 滑窗违规保底 + 硬信号组合案件 100% 离线复现（误差 <= 1e-9）。 */
  private static void testExactMultiStepDecayWindowAndHardSignalReplay() {
    Policy customPolicy = new Policy(25.0, 55.0, 80.0, 100.0, 20000.0, 600_000L, 3, 6);
    PolicySnapshot snapshot = PolicySnapshot.fromEnginePolicy("policy-2026-q4-custom", customPolicy);
    FairPlayEnforcementEngine engine = new FairPlayEnforcementEngine(customPolicy);
    long owner = 100001L;

    List<Decision> decisions = new ArrayList<>();
    decisions.add(engine.assessMonotonic(owner, 1_000L, new Signal(Signal.Kind.SPEED, 34, 15.2, 10.0, false)));
    decisions.add(engine.assessMonotonic(owner, 11_000L, new Signal(Signal.Kind.RATE, 30, 18.0, 10.0, false)));
    decisions.add(engine.assessMonotonic(owner, 21_000L, new Signal(Signal.Kind.COOLDOWN, 60, 120.0, 0.0, false)));
    decisions.add(engine.assessMonotonic(owner, 45_000L, new Signal(Signal.Kind.RESOURCE, 65, 500.0, 300.0, false)));
    decisions.add(engine.assessMonotonic(owner, 90_000L, new Signal(Signal.Kind.RANGE, 60, 12.5, 8.0, false)));
    decisions.add(engine.assessMonotonic(owner, 130_000L, new Signal(Signal.Kind.PHASE, 60, 4.0, 2.0, false)));
    decisions.add(engine.assessMonotonic(owner, 160_000L, new Signal(Signal.Kind.DAMAGE, 100, 99999.0, 4200.0, true)));

    List<CrossEvidenceItem> cross =
        List.of(new CrossEvidenceItem("L117_COMBAT", 160_000L, "战斗伤害上限超限 23x", "abc123"));
    String bundleJson =
        L120EvidenceBundleExporter_WT6.exportFromDecisions(
            "CASE-MULTI-001", owner, 200_000L, snapshot, decisions, cross, TEST_HMAC_KEY);

    VerificationReport report =
        L120EvidenceBundleExporter_WT6.verifyAndReplay(bundleJson, TEST_HMAC_KEY, customPolicy);
    assertTrue(report.integrityValid(), "合法证据包完整性校验必须通过");
    assertTrue(report.hmacVerified(), "合法 HMAC 必须通过");
    assertTrue(report.tamperedSections().isEmpty(), "合法证据包不应有被篡改节");
    assertTrue(report.replayMatched(), "多步衰减+滑窗保底+硬信号重放必须 100% 匹配");
    assertEquals(ReplayConfidence.EXACT, report.replayConfidence(), "精确落包置信度应为 EXACT");
    assertTrue(report.maxScoreDelta() <= 1e-9, "每步重放分数误差必须 <= 1e-9，实际=" + report.maxScoreDelta());
    assertEquals(Grade.AUTO_SUSPEND, report.replayedFinalGrade(), "最终裁决应为 AUTO_SUSPEND");
    assertEquals(decisions.size(), report.stepDiffs().size(), "应输出每步重放明细");
    for (StepReplayDiff diff : report.stepDiffs()) {
      assertTrue(diff.matched() && diff.scoreDelta() <= 1e-9, "单步重放误差超限: " + diff);
    }
    assertFalse(report.thresholdDriftDetected(), "同策略对照不应触发阈值漂移");
    assertFalse(report.singleEvidenceIsolationRisk(), "多信号+交叉证据不应触发单证孤立风险");
  }

  /** 用例 2：分数篡改、JSON 篡改与错误 HMAC 检出，且绝不误报重放通过。 */
  private static void testScoreAndIntegrityTamperingDetection() {
    Policy policy = Policy.standard();
    PolicySnapshot snapshot = PolicySnapshot.fromEnginePolicy("std-v1", policy);
    FairPlayEnforcementEngine engine = new FairPlayEnforcementEngine(policy);
    long owner = 100002L;
    Decision d1 = engine.assessMonotonic(owner, 5_000L, new Signal(Signal.Kind.DAMAGE, 65, 900.0, 500.0, false));
    Decision d2 = engine.assessMonotonic(owner, 8_000L, new Signal(Signal.Kind.HP, 85, 5000.0, 3000.0, false));

    String bundleJson =
        L120EvidenceBundleExporter_WT6.exportFromDecisions(
            "CASE-TAMPER-001", owner, 10_000L, snapshot, List.of(d1, d2), List.of(), TEST_HMAC_KEY);

    // 2a: 篡改 JSON 中的 recordedScore
    String tamperedJson = bundleJson.replace("\"recordedScore\":65.0", "\"recordedScore\":99.5");
    assertFalse(tamperedJson.equals(bundleJson), "测试需确实修改了 JSON 文本");
    VerificationReport tamperedReport =
        L120EvidenceBundleExporter_WT6.verifyAndReplay(tamperedJson, TEST_HMAC_KEY, policy);
    assertFalse(tamperedReport.integrityValid(), "篡改 signals 必须导致 integrityValid=false");
    assertFalse(tamperedReport.replayMatched(), "完整性失败不得误报 replayMatched=true");
    assertEquals(ReplayConfidence.INVALID_INTEGRITY, tamperedReport.replayConfidence(), "应标记 INVALID_INTEGRITY");
    assertTrue(tamperedReport.tamperedSections().contains("signals"), "应精确指出 signals 节被篡改");

    // 2b: 错误 HMAC 密钥
    byte[] wrongKey = "wrong-hmac-secret".getBytes(StandardCharsets.UTF_8);
    VerificationReport wrongHmacReport =
        L120EvidenceBundleExporter_WT6.verifyAndReplay(bundleJson, wrongKey, policy);
    assertFalse(wrongHmacReport.integrityValid(), "错误 HMAC 密钥必须拒绝通过");
    assertFalse(wrongHmacReport.hmacVerified(), "hmacVerified 应为 false");
    assertTrue(wrongHmacReport.tamperedSections().contains("hmacSha256"), "应标记 hmacSha256 失败");
    assertFalse(wrongHmacReport.replayMatched(), "HMAC 失败不得误报重放通过");

    // 2c: 哈希合法但包内记录分数与确定性重放不符（伪造原裁决分数后再签名）
    SignalEvidenceRecord forged =
        new SignalEvidenceRecord(
            5_000L, owner, Signal.Kind.DAMAGE, 65, 900.0, 500.0, false, 95.0, Grade.QUARANTINE, WeightSource.EXACT_SIGNAL);
    String forgedBundle =
        L120EvidenceBundleExporter_WT6.exportFromRecords(
            new BundleHeader(L120EvidenceBundleModels_WT6.SCHEMA_VERSION, "CASE-FORGED-001", owner, 10_000L),
            snapshot,
            List.of(forged),
            List.of(),
            TEST_HMAC_KEY);
    VerificationReport forgedReport =
        L120EvidenceBundleExporter_WT6.verifyAndReplay(forgedBundle, TEST_HMAC_KEY, policy);
    assertTrue(forgedReport.integrityValid(), "重新签名的伪造包哈希本身合法");
    assertFalse(forgedReport.replayMatched(), "离线重放必须检出伪造的 recordedScore/recordedVerdict");
    assertTrue(forgedReport.maxScoreDelta() > 29.0, "应检出约 30 分偏差");
  }

  /** 用例 3：热改宽松/严苛对照策略时的阈值漂移检出。 */
  private static void testThresholdDriftDetectionRelaxedAndStrict() {
    Policy originalStrict = new Policy(20.0, 45.0, 60.0, 80.0, 30000.0);
    PolicySnapshot strictSnap = PolicySnapshot.fromEnginePolicy("hot-strict-v2", originalStrict);
    FairPlayEnforcementEngine engine = new FairPlayEnforcementEngine(originalStrict);
    long owner = 100003L;
    Decision d1 = engine.assessMonotonic(owner, 1_000L, new Signal(Signal.Kind.DISCONTINUITY, 85, 50.0, 10.0, false));
    assertEquals(Grade.AUTO_SUSPEND, d1.grade(), "严苛策略下 85 分应触发 AUTO_SUSPEND");

    String bundleJson =
        L120EvidenceBundleExporter_WT6.exportFromDecisions(
            "CASE-DRIFT-RELAX", owner, 5_000L, strictSnap, List.of(d1), List.of());

    // 用热改后的宽松对照策略（standard: quarantine=85, suspend=100）
    VerificationReport relaxedDrift =
        L120EvidenceBundleExporter_WT6.verifyAndReplay(bundleJson, Policy.standard());
    assertTrue(relaxedDrift.replayMatched(), "按包内原策略重放必须通过");
    assertTrue(relaxedDrift.thresholdDriftDetected(), "宽松对照策略下必须检出阈值漂移");
    assertEquals(Grade.AUTO_SUSPEND, relaxedDrift.thresholdDrift().originalFinalGrade(), "原裁决为 AUTO_SUSPEND");
    assertEquals(Grade.QUARANTINE, relaxedDrift.thresholdDrift().baselineFinalGrade(), "宽松基线下变为 QUARANTINE");
    assertTrue(relaxedDrift.thresholdDrift().changedParameters().contains("suspend"), "应列出 suspend 变更");

    // 反向：原宽松策略仅触发 CORRECT，换用严苛对照策略后变为 AUTO_SUSPEND
    Policy relaxedOriginal = new Policy(30.0, 60.0, 90.0, 120.0, 30000.0);
    FairPlayEnforcementEngine relaxedEngine = new FairPlayEnforcementEngine(relaxedOriginal);
    Decision dRelaxed =
        relaxedEngine.assessMonotonic(owner, 2_000L, new Signal(Signal.Kind.DAMAGE, 65, 800.0, 500.0, false));
    String relaxedBundle =
        L120EvidenceBundleExporter_WT6.exportFromDecisions(
            "CASE-DRIFT-STRICT",
            owner,
            6_000L,
            PolicySnapshot.fromEnginePolicy("relaxed-v1", relaxedOriginal),
            List.of(dRelaxed),
            List.of());
    Policy stricterBaseline = new Policy(15.0, 30.0, 50.0, 65.0, 30000.0);
    VerificationReport strictDrift =
        L120EvidenceBundleExporter_WT6.verifyAndReplay(relaxedBundle, stricterBaseline);
    assertTrue(strictDrift.thresholdDriftDetected(), "严苛对照策略下必须检出阈值漂移");
    assertEquals(Grade.CORRECT, strictDrift.thresholdDrift().originalFinalGrade(), "原裁决为 CORRECT");
    assertEquals(Grade.AUTO_SUSPEND, strictDrift.thresholdDrift().baselineFinalGrade(), "严苛基线下变为 AUTO_SUSPEND");
  }

  /** 用例 4：单证孤立误封告警及补充第二类信号 / L116-L119 交叉证据后的解除。 */
  private static void testSingleEvidenceIsolationRiskAndMitigations() {
    Policy policy = Policy.standard();
    PolicySnapshot snap = PolicySnapshot.fromEnginePolicy("std-v1", policy);
    long owner = 100004L;

    FairPlayEnforcementEngine engine1 = new FairPlayEnforcementEngine(policy);
    Decision hardOnly =
        engine1.assessMonotonic(owner, 10_000L, new Signal(Signal.Kind.DAMAGE, 100, 99999.0, 1000.0, true));

    // 4a: 仅 1 条硬信号且无交叉证据 -> singleEvidenceIsolationRisk == true
    String isolatedBundle =
        L120EvidenceBundleExporter_WT6.exportFromDecisions(
            "CASE-ISOLATED-001", owner, 12_000L, snap, List.of(hardOnly), List.of());
    VerificationReport isolatedReport = L120EvidenceBundleExporter_WT6.verifyAndReplay(isolatedBundle);
    assertTrue(isolatedReport.replayMatched(), "单硬信号包重放应匹配");
    assertTrue(isolatedReport.singleEvidenceIsolationRisk(), "单硬信号且无交叉证据必须告警");
    assertFalse(isolatedReport.isolationDiagnosis().isBlank(), "必须提供单证孤立诊断说明");

    // 4b: 补充 L116-L119 交叉证据 -> singleEvidenceIsolationRisk == false
    List<CrossEvidenceItem> cross =
        List.of(new CrossEvidenceItem("L118_ECONOMY", 10_000L, "同期异常产出审计命中", "e9988"));
    String corroboratedBundle =
        L120EvidenceBundleExporter_WT6.exportFromDecisions(
            "CASE-CORROB-001", owner, 12_000L, snap, List.of(hardOnly), cross);
    VerificationReport corroboratedReport = L120EvidenceBundleExporter_WT6.verifyAndReplay(corroboratedBundle);
    assertFalse(corroboratedReport.singleEvidenceIsolationRisk(), "补充 L116-L119 交叉证据后告警应解除");

    // 4c: 补充第二类违规信号 -> singleEvidenceIsolationRisk == false
    FairPlayEnforcementEngine engine2 = new FairPlayEnforcementEngine(policy);
    Decision s1 = engine2.assessMonotonic(owner, 9_000L, new Signal(Signal.Kind.SPEED, 34, 20.0, 10.0, false));
    Decision s2 = engine2.assessMonotonic(owner, 10_000L, new Signal(Signal.Kind.DAMAGE, 100, 99999.0, 1000.0, true));
    String multiSignalBundle =
        L120EvidenceBundleExporter_WT6.exportFromDecisions(
            "CASE-MULTI-SIG-001", owner, 12_000L, snap, List.of(s1, s2), List.of());
    VerificationReport multiSignalReport = L120EvidenceBundleExporter_WT6.verifyAndReplay(multiSignalBundle);
    assertFalse(multiSignalReport.singleEvidenceIsolationRisk(), "补充第二类违规信号后告警应解除");
  }

  /** 用例 5：历史 p9_fairplay_evidence 缺权重列导出与多权重歧义（RESOURCE 60/65）显式降级。 */
  private static void testLegacyDbMissingWeightExactAndAmbiguousDegradation() throws Exception {
    Policy policy = Policy.standard();
    PolicySnapshot snap = PolicySnapshot.fromEnginePolicy("legacy-std", policy);

    try (Connection conn = DriverManager.getConnection("jdbc:sqlite::memory:")) {
      FairPlayEnforcementEngine.createJournal(conn);

      // 5a: 历史库仅含无歧义信号（DAMAGE 软 65 + HP 85）
      long ownerUnambiguous = 200001L;
      FairPlayEnforcementEngine engA = new FairPlayEnforcementEngine(policy);
      FairPlayEnforcementEngine.journal(
          conn, engA.assessMonotonic(ownerUnambiguous, 1_000L, new Signal(Signal.Kind.DAMAGE, 65, 700.0, 500.0, false)));
      FairPlayEnforcementEngine.journal(
          conn, engA.assessMonotonic(ownerUnambiguous, 6_000L, new Signal(Signal.Kind.HP, 85, 5000.0, 3000.0, false)));

      String legacyExactBundle =
          L120EvidenceBundleExporter_WT6.exportFromLegacyDb(
              conn, "CASE-LEGACY-EXACT", ownerUnambiguous, 10_000L, snap, List.of());
      assertTrue(legacyExactBundle.contains("INFERRED_FROM_DB"), "历史库导出必须标注 INFERRED_FROM_DB");
      assertTrue(legacyExactBundle.contains("ASSUMED_EXTERNAL"), "DB 导出必须标注策略来源为 ASSUMED_EXTERNAL");
      VerificationReport exactLegacyReport = L120EvidenceBundleExporter_WT6.verifyAndReplay(legacyExactBundle);
      assertTrue(exactLegacyReport.replayMatched(), "无权重歧义的历史记录应精确重放通过");
      assertEquals(
          ReplayConfidence.ASSUMED_POLICY,
          exactLegacyReport.replayConfidence(),
          "DB 导出无权重歧义但缺历史策略快照时置信度应为 ASSUMED_POLICY");
      assertTrue(exactLegacyReport.maxScoreDelta() <= 1e-9, "无歧义历史记录误差应 <= 1e-9");

      // 5b: 历史库含 RESOURCE（现网存在 60/65 双权重，真实裁决以 65 写入）
      long ownerAmbiguous = 200002L;
      FairPlayEnforcementEngine engB = new FairPlayEnforcementEngine(policy);
      FairPlayEnforcementEngine.journal(
          conn, engB.assessMonotonic(ownerAmbiguous, 1_000L, new Signal(Signal.Kind.RESOURCE, 65, 900.0, 300.0, false)));
      FairPlayEnforcementEngine.journal(
          conn, engB.assessMonotonic(ownerAmbiguous, 4_000L, new Signal(Signal.Kind.SPEED, 34, 14.0, 10.0, false)));

      String legacyAmbiguousBundle =
          L120EvidenceBundleExporter_WT6.exportFromLegacyDb(
              conn, "CASE-LEGACY-AMBIG", ownerAmbiguous, 10_000L, snap, List.of());
      VerificationReport ambigReport = L120EvidenceBundleExporter_WT6.verifyAndReplay(legacyAmbiguousBundle);
      assertTrue(ambigReport.integrityValid(), "历史歧义包完整性应合法");
      assertFalse(ambigReport.replayMatched(), "多权重歧义历史记录绝不可静默伪造精确匹配");
      assertEquals(
          ReplayConfidence.AMBIGUOUS_LEGACY_WEIGHT,
          ambigReport.replayConfidence(),
          "必须显式输出 AMBIGUOUS_LEGACY_WEIGHT");
      assertTrue(ambigReport.legacyWeightBounds() != null, "必须输出权重上下界重放结果");
      assertEquals(60, ambigReport.legacyWeightBounds().minWeightApplied(), "RESOURCE 权重下界应为 60");
      assertEquals(65, ambigReport.legacyWeightBounds().maxWeightApplied(), "RESOURCE 权重上界应为 65");
      assertTrue(ambigReport.legacyWeightBounds().recordedWithinBounds(), "历史记录分数应落在 60..65 重放上下界内");
      assertTrue(
          ambigReport.legacyWeightBounds().minFinalScore() < ambigReport.legacyWeightBounds().maxFinalScore(),
          "上下界重放最终分应严格区分");
    }
  }

  /** 用例 6：单案导出 + 离线重放总耗时 <= 50 ms。 */
  private static void testSingleCaseExportAndReplayLatencyBudget() {
    Policy policy = Policy.standard();
    PolicySnapshot snap = PolicySnapshot.fromEnginePolicy("perf-v1", policy);
    FairPlayEnforcementEngine engine = new FairPlayEnforcementEngine(policy);
    long owner = 300001L;
    List<Decision> decisions = new ArrayList<>();
    for (int i = 0; i < 12; i++) {
      decisions.add(
          engine.assessMonotonic(
              owner, 1_000L + i * 2_000L, new Signal(Signal.Kind.SPEED, 34, 15.0 + i, 10.0, false)));
    }

    // 预热
    for (int i = 0; i < 5; i++) {
      String warm =
          L120EvidenceBundleExporter_WT6.exportFromDecisions(
              "CASE-WARM", owner, 50_000L, snap, decisions, List.of(), TEST_HMAC_KEY);
      L120EvidenceBundleExporter_WT6.verifyAndReplay(warm, TEST_HMAC_KEY, policy);
    }

    long start = System.nanoTime();
    String bundle =
        L120EvidenceBundleExporter_WT6.exportFromDecisions(
            "CASE-PERF-001", owner, 50_000L, snap, decisions, List.of(), TEST_HMAC_KEY);
    VerificationReport report =
        L120EvidenceBundleExporter_WT6.verifyAndReplay(bundle, TEST_HMAC_KEY, policy);
    long elapsedMs = (System.nanoTime() - start) / 1_000_000L;

    assertTrue(report.replayMatched(), "性能样本重放必须通过");
    assertTrue(elapsedMs <= 50L, "单案导出+重放耗时必须 <= 50ms，实际=" + elapsedMs + "ms");
    System.out.println("单案导出+离线重放实测耗时: " + elapsedMs + " ms (verify=" + (report.elapsedNanos() / 1_000_000.0) + " ms)");
  }

  /** 用例 7：现网 5 参 v2 journal 写入含 RESOURCE(weight=65) 的对象行，无损提取精确权重并降级策略置信度。 */
  private static void testV2JournalExactWeightAndAssumedPolicyConfidence() throws Exception {
    Policy policy = Policy.standard();
    PolicySnapshot snap = PolicySnapshot.fromEnginePolicy("v2-prod-assumed", policy);
    long owner = 400001L;

    try (Connection conn = DriverManager.getConnection("jdbc:sqlite::memory:")) {
      FairPlayEnforcementEngine.createJournal(conn);
      FairPlayEnforcementEngine engine = new FairPlayEnforcementEngine(policy);
      Decision d1 =
          engine.assessMonotonic(owner, 1_000L, new Signal(Signal.Kind.RESOURCE, 65, 900.0, 300.0, false));
      Decision d2 =
          engine.assessMonotonic(owner, 4_000L, new Signal(Signal.Kind.SPEED, 34, 15.0, 10.0, false));
      FairPlayEnforcementEngine.journal(conn, d1, "acc_player_1", "198.51.100.77", 42L);
      FairPlayEnforcementEngine.journal(conn, d2, "acc_player_1", "198.51.100.77", 42L);

      String bundleJson =
          L120EvidenceBundleExporter_WT6.exportFromLegacyDb(
              conn, "CASE-V2-PROD-001", owner, 10_000L, snap, List.of(), TEST_HMAC_KEY);
      assertTrue(bundleJson.contains("\"weight\":65"), "v2 导出必须保留精确权重 65");
      assertTrue(bundleJson.contains("\"weightSource\":\"EXACT_SIGNAL\""), "v2 导出必须标注 EXACT_SIGNAL");
      assertFalse(bundleJson.contains("INFERRED_FROM_DB"), "含精确权重的 v2 行不应回退为 INFERRED_FROM_DB");
      assertTrue(bundleJson.contains("\"policySource\":\"ASSUMED_EXTERNAL\""), "DB 导出必须标注外部假设策略");

      VerificationReport report =
          L120EvidenceBundleExporter_WT6.verifyAndReplay(bundleJson, TEST_HMAC_KEY, policy);
      assertTrue(report.integrityValid(), "v2 证据包完整性必须通过");
      assertTrue(report.hmacVerified(), "v2 证据包 HMAC 必须通过");
      assertTrue(report.replayMatched(), "v2 精确权重重放必须匹配");
      assertTrue(report.maxScoreDelta() <= 1e-6, "v2 重放误差必须 <= 1e-6，实际=" + report.maxScoreDelta());
      assertEquals(ReplayConfidence.ASSUMED_POLICY, report.replayConfidence(), "v2 DB 导出置信度必须为 ASSUMED_POLICY");
      assertTrue(report.legacyWeightBounds() == null, "v2 精确权重不应触发歧义权重区间降级");
    }
  }

  /** 用例 8：v1+v2 混合行兼容导出、v2 缺 weight 回退以及畸形 detail fail-closed 校验。 */
  private static void testMixedV1AndV2RowsAndMalformedDetailFailClosed() throws Exception {
    Policy policy = Policy.standard();
    PolicySnapshot snap = PolicySnapshot.fromEnginePolicy("mixed-std", policy);
    long ownerMixed = 400002L;

    try (Connection conn = DriverManager.getConnection("jdbc:sqlite::memory:")) {
      FairPlayEnforcementEngine.createJournal(conn);
      FairPlayEnforcementEngine engine = new FairPlayEnforcementEngine(policy);
      Decision v1Dec =
          engine.assessMonotonic(ownerMixed, 1_000L, new Signal(Signal.Kind.DAMAGE, 65, 700.0, 500.0, false));
      Decision v2Dec =
          engine.assessMonotonic(ownerMixed, 5_000L, new Signal(Signal.Kind.RESOURCE, 65, 900.0, 300.0, false));
      FairPlayEnforcementEngine.journal(conn, v1Dec);
      FairPlayEnforcementEngine.journal(conn, v2Dec, "acc_mixed", "198.51.100.88", 99L);

      String mixedJson =
          L120EvidenceBundleExporter_WT6.exportFromLegacyDb(
              conn, "CASE-MIXED-001", ownerMixed, 10_000L, snap, List.of());
      assertTrue(mixedJson.contains("\"weightSource\":\"INFERRED_FROM_DB\""), "混合导出应保留 v1 的 INFERRED_FROM_DB");
      assertTrue(mixedJson.contains("\"weightSource\":\"EXACT_SIGNAL\""), "混合导出应保留 v2 的 EXACT_SIGNAL");
      VerificationReport mixedReport = L120EvidenceBundleExporter_WT6.verifyAndReplay(mixedJson);
      assertTrue(mixedReport.integrityValid(), "v1+v2 混合包完整性应通过");
      assertTrue(mixedReport.replayMatched(), "无歧义 v1 + 精确 v2 混合重放应匹配");
      assertTrue(mixedReport.maxScoreDelta() <= 1e-6, "混合重放误差应 <= 1e-6");
      assertEquals(ReplayConfidence.ASSUMED_POLICY, mixedReport.replayConfidence(), "混合导出置信度应为 ASSUMED_POLICY");

      // 8b: v2 对象缺 weight 时回退至 WeightRange.inferFromLegacy 并标注 INFERRED_FROM_DB
      long ownerNoWeight = 400003L;
      insertRawEvidence(
          conn, 1_000L, ownerNoWeight, "RESOURCE", 65.0, "CORRECT",
          "{\"v\":2,\"observed\":900.0,\"allowed\":300.0,\"hard\":false}", "d-noweight");
      String fallbackJson =
          L120EvidenceBundleExporter_WT6.exportFromLegacyDb(
              conn, "CASE-V2-NOWEIGHT", ownerNoWeight, 10_000L, snap, List.of());
      assertTrue(fallbackJson.contains("\"weightSource\":\"INFERRED_FROM_DB\""), "缺 weight 的 v2 行应回退 INFERRED_FROM_DB");
      VerificationReport fallbackReport = L120EvidenceBundleExporter_WT6.verifyAndReplay(fallbackJson);
      assertEquals(
          ReplayConfidence.AMBIGUOUS_LEGACY_WEIGHT,
          fallbackReport.replayConfidence(),
          "缺 weight 的 RESOURCE v2 行应降级为 AMBIGUOUS_LEGACY_WEIGHT");

      // 8c: 缺必填键的畸形 v2 对象必须 fail-closed 抛出 IllegalArgumentException
      long ownerMalformed = 400004L;
      insertRawEvidence(
          conn, 1_000L, ownerMalformed, "SPEED", 34.0, "OBSERVE",
          "{\"v\":2,\"observed\":15.0}", "d-malformed");
      boolean threw = false;
      try {
        L120EvidenceBundleExporter_WT6.exportFromLegacyDb(
            conn, "CASE-MALFORMED", ownerMalformed, 10_000L, snap, List.of());
      } catch (IllegalArgumentException expected) {
        threw = true;
      }
      assertTrue(threw, "缺少必填键的畸形 v2 JSON 必须抛出 IllegalArgumentException");
    }
  }

  /** 用例 9：缺少 p9_fairplay_evidence 表的只读空库安全返回空信号证据包而不抛 SQLException。 */
  private static void testMissingEvidenceTableReturnsEmptyBundleSafely() throws Exception {
    Policy policy = Policy.standard();
    PolicySnapshot snap = PolicySnapshot.fromEnginePolicy("empty-db-std", policy);
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite::memory:")) {
      try (Statement stmt = conn.createStatement()) {
        stmt.execute("PRAGMA query_only = ON");
      }
      String emptyJson =
          L120EvidenceBundleExporter_WT6.exportFromLegacyDb(
              conn, "CASE-EMPTY-DB", 500001L, 10_000L, snap, List.of());
      assertTrue(emptyJson.contains("\"signals\":[]"), "缺表空库必须导出空信号列表");
      assertTrue(emptyJson.contains("\"policySource\":\"ASSUMED_EXTERNAL\""), "缺表空库也应标注 ASSUMED_EXTERNAL");

      VerificationReport report = L120EvidenceBundleExporter_WT6.verifyAndReplay(emptyJson);
      assertTrue(report.integrityValid(), "空库证据包完整性必须通过");
      assertTrue(report.replayMatched(), "空信号包重放应匹配");
      assertEquals(ReplayConfidence.ASSUMED_POLICY, report.replayConfidence(), "空库导出置信度应为 ASSUMED_POLICY");
      assertTrue(report.stepDiffs().isEmpty(), "空库导出不应有重放步明细");
    }
  }

  private static void insertRawEvidence(
      Connection conn,
      long at,
      long owner,
      String category,
      double score,
      String verdict,
      String detail,
      String digest)
      throws Exception {
    String sql =
        "INSERT INTO p9_fairplay_evidence(at,owner,category,score,verdict,detail,previous,digest)"
            + " VALUES(?,?,?,?,?,?,?,?)";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, at);
      stmt.setLong(2, owner);
      stmt.setString(3, category);
      stmt.setDouble(4, score);
      stmt.setString(5, verdict);
      stmt.setString(6, detail);
      stmt.setString(7, "0".repeat(64));
      stmt.setString(8, digest);
      stmt.executeUpdate();
    }
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void assertFalse(boolean condition, String message) {
    if (condition) {
      throw new AssertionError(message);
    }
  }

  private static void assertEquals(Object expected, Object actual, String message) {
    if (!java.util.Objects.equals(expected, actual)) {
      throw new AssertionError(message + " (expected=" + expected + ", actual=" + actual + ")");
    }
  }
}

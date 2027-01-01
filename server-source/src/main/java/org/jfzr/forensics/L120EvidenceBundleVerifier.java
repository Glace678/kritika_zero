// 【模块职责】独立离线校验 L120 证据包完整性、确定性重放评分、检测阈值漂移与单证孤立误封风险。
// 【上游入口与下游输出】接收证据包 JSON、可选 HMAC 密钥与对照策略；输出结构化 VerificationReport。
// 【线程模型与不变量】全程在全新内存 FairPlayEnforcementEngine 沙箱中执行，不触碰任何现网注册表或存储。
// 【安全修改指南（供人类与轻量 AI 阅读）】完整性失败必须 fail-closed；修改判定后运行 L120EvidenceBundleExporter_WT6Test。

package org.jfzr.forensics;

import static org.jfzr.forensics.L120EvidenceBundleExporter_WT6.SECTION_CROSS;
import static org.jfzr.forensics.L120EvidenceBundleExporter_WT6.SECTION_HEADER;
import static org.jfzr.forensics.L120EvidenceBundleExporter_WT6.SECTION_INTEGRITY;
import static org.jfzr.forensics.L120EvidenceBundleExporter_WT6.SECTION_POLICY;
import static org.jfzr.forensics.L120EvidenceBundleExporter_WT6.SECTION_SIGNALS;
import static org.jfzr.forensics.L120EvidenceBundleExporter_WT6.asStringObjectMap;
import static org.jfzr.forensics.L120EvidenceBundleExporter_WT6.getMap;
import static org.jfzr.forensics.L120EvidenceBundleExporter_WT6.getString;
import static org.jfzr.forensics.L120EvidenceBundleExporter_WT6.parseValidatedBundle;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.FairPlayEnforcementEngine.Decision;
import org.jfzr.fairplay.FairPlayEnforcementEngine.Grade;
import org.jfzr.fairplay.FairPlayEnforcementEngine.Policy;
import org.jfzr.fairplay.Signal;
import org.jfzr.forensics.L120EvidenceBundleModels_WT6.CrossEvidenceItem;
import org.jfzr.forensics.L120EvidenceBundleModels_WT6.EvidenceBundle;
import org.jfzr.forensics.L120EvidenceBundleModels_WT6.IntegrityManifest;
import org.jfzr.forensics.L120EvidenceBundleModels_WT6.PolicySnapshot;
import org.jfzr.forensics.L120EvidenceBundleModels_WT6.ReplayConfidence;
import org.jfzr.forensics.L120EvidenceBundleModels_WT6.SignalEvidenceRecord;
import org.jfzr.forensics.L120EvidenceBundleModels_WT6.StepReplayDiff;
import org.jfzr.forensics.L120EvidenceBundleModels_WT6.ThresholdDriftReport;
import org.jfzr.forensics.L120EvidenceBundleModels_WT6.VerificationReport;
import org.jfzr.forensics.L120EvidenceBundleModels_WT6.WeightBoundReplay;
import org.jfzr.forensics.L120EvidenceBundleModels_WT6.WeightRange;
import org.jfzr.forensics.L120EvidenceBundleModels_WT6.WeightSource;

/** L120 独立离线重放核验器（4 步流水线：完整性 -> 隔离重放 -> 阈值漂移 -> 单证孤立风险）。 */
public final class L120EvidenceBundleVerifier {
  public static final double SCORE_TOLERANCE = 1e-6;
  private static final List<String> CONTENT_SECTIONS =
      List.of(SECTION_HEADER, SECTION_POLICY, SECTION_SIGNALS, SECTION_CROSS);
  private static final Set<String> ALLOWED_TOP_LEVEL_KEYS =
      Set.of(SECTION_HEADER, SECTION_POLICY, SECTION_SIGNALS, SECTION_CROSS, SECTION_INTEGRITY);
  private static final Set<String> ALLOWED_INTEGRITY_KEYS =
      Set.of("sectionHashes", "chainHash", "hmacSha256");
  private static final Set<String> ALLOWED_SECTION_HASH_KEYS =
      Set.of(SECTION_HEADER, SECTION_POLICY, SECTION_SIGNALS, SECTION_CROSS);

  private L120EvidenceBundleVerifier() {}

  /** 使用默认基线策略（Policy.standard()）离线校验并重放证据包。 */
  public static VerificationReport verifyAndReplay(String bundleJson) {
    return verifyAndReplay(bundleJson, null, Policy.standard());
  }

  /** 带 HMAC 密钥、使用默认基线策略离线校验并重放证据包。 */
  public static VerificationReport verifyAndReplay(String bundleJson, byte[] hmacKey) {
    return verifyAndReplay(bundleJson, hmacKey, Policy.standard());
  }

  /** 使用自定义对照策略离线校验并重放证据包。 */
  public static VerificationReport verifyAndReplay(String bundleJson, Policy baselinePolicy) {
    return verifyAndReplay(bundleJson, null, baselinePolicy);
  }

  /** 完整离线核验入口：支持可选 HMAC 密钥与对照基线策略。 */
  public static VerificationReport verifyAndReplay(
      String bundleJson, byte[] hmacKey, Policy baselinePolicy) {
    long startNanos = System.nanoTime();
    Policy effectiveBaseline = baselinePolicy == null ? Policy.standard() : baselinePolicy;
    Map<String, Object> root = parseRootObject(bundleJson);
    if (root == null) {
      return failedIntegrityReport(List.of("bundle"), false, startNanos);
    }

    IntegrityOutcome integrity = verifyIntegrity(root, hmacKey);
    if (!integrity.valid()) {
      return failedIntegrityReport(
          integrity.tamperedSections(), integrity.hmacVerified(), startNanos);
    }

    EvidenceBundle bundle = parseValidatedBundle(root, integrity.manifest());
    if (bundle == null) {
      return failedIntegrityReport(List.of("schema"), integrity.hmacVerified(), startNanos);
    }
    return executeReplayAndDiagnostics(
        bundle, integrity.hmacVerified(), effectiveBaseline, startNanos);
  }

  private static Map<String, Object> parseRootObject(String bundleJson) {
    try {
      Object parsed = L120EvidenceBundleCanonicalJson.parse(bundleJson);
      if (parsed instanceof Map<?, ?> map) {
        return asStringObjectMap(map);
      }
      return null;
    } catch (RuntimeException ex) {
      return null;
    }
  }

  private static IntegrityOutcome verifyIntegrity(Map<String, Object> root, byte[] hmacKey) {
    Set<String> tampered = new LinkedHashSet<>();
    if (L120EvidenceBundleCanonicalJson.hasUnknownKeys(root, ALLOWED_TOP_LEVEL_KEYS)) {
      tampered.add(SECTION_INTEGRITY);
    }
    Map<String, Object> integrityMap = getMap(root, SECTION_INTEGRITY);
    Map<String, Object> declaredHashes =
        integrityMap == null ? null : getMap(integrityMap, "sectionHashes");
    if (integrityMap == null || declaredHashes == null) {
      return new IntegrityOutcome(false, false, List.of(SECTION_INTEGRITY), null);
    }
    if (L120EvidenceBundleCanonicalJson.hasUnknownKeys(integrityMap, ALLOWED_INTEGRITY_KEYS)
        || L120EvidenceBundleCanonicalJson.hasInvalidStringEntries(
            declaredHashes, ALLOWED_SECTION_HASH_KEYS)) {
      tampered.add(SECTION_INTEGRITY);
    }

    List<String> actualList = new ArrayList<>(CONTENT_SECTIONS.size());
    Map<String, String> verifiedMap = new LinkedHashMap<>();
    verifyContentSections(root, declaredHashes, actualList, verifiedMap, tampered);

    String expectedChain =
        L120EvidenceBundleCanonicalJson.sha256Hex(L120EvidenceBundleCanonicalJson.encode(actualList));
    String declaredChain = getString(integrityMap, "chainHash");
    if (!L120EvidenceBundleCanonicalJson.constantTimeEquals(expectedChain, declaredChain)) {
      tampered.add("chainHash");
    }

    boolean hmacVerified = verifyOptionalHmac(hmacKey, expectedChain, integrityMap, tampered);
    if (!tampered.isEmpty()) {
      return new IntegrityOutcome(false, hmacVerified, List.copyOf(tampered), null);
    }
    String declaredHmac = getString(integrityMap, "hmacSha256");
    IntegrityManifest manifest = new IntegrityManifest(verifiedMap, expectedChain, declaredHmac);
    return new IntegrityOutcome(true, hmacVerified, List.of(), manifest);
  }

  private static void verifyContentSections(
      Map<String, Object> root,
      Map<String, Object> declaredHashes,
      List<String> actualList,
      Map<String, String> verifiedMap,
      Set<String> tampered) {
    for (String section : CONTENT_SECTIONS) {
      Object sectionObj = root.get(section);
      String declared = getString(declaredHashes, section);
      if (sectionObj == null || declared == null) {
        tampered.add(section);
        actualList.add("");
        continue;
      }
      String actual =
          L120EvidenceBundleCanonicalJson.sha256Hex(
              L120EvidenceBundleCanonicalJson.encode(sectionObj));
      actualList.add(actual);
      verifiedMap.put(section, actual);
      if (!L120EvidenceBundleCanonicalJson.constantTimeEquals(actual, declared)) {
        tampered.add(section);
      }
    }
  }

  private static boolean verifyOptionalHmac(
      byte[] hmacKey,
      String expectedChain,
      Map<String, Object> integrityMap,
      Set<String> tampered) {
    boolean hasHmacField = integrityMap.containsKey("hmacSha256");
    Object rawHmac = integrityMap.get("hmacSha256");
    if (hasHmacField && !(rawHmac instanceof String)) {
      tampered.add("hmacSha256");
      return false;
    }
    String declaredHmac = (String) rawHmac;
    boolean hasDeclaredHmac = declaredHmac != null && !declaredHmac.isEmpty();
    boolean hasKey = hmacKey != null && hmacKey.length > 0;
    if (!hasKey && !hasDeclaredHmac) {
      return false;
    }
    if (!hasKey || !hasDeclaredHmac) {
      tampered.add("hmacSha256");
      return false;
    }
    String expectedHmac = L120EvidenceBundleCanonicalJson.hmacSha256Hex(hmacKey, expectedChain);
    if (L120EvidenceBundleCanonicalJson.constantTimeEquals(expectedHmac, declaredHmac)) {
      return true;
    }
    tampered.add("hmacSha256");
    return false;
  }

  private static VerificationReport executeReplayAndDiagnostics(
      EvidenceBundle bundle, boolean hmacVerified, Policy baselinePolicy, long startNanos) {
    List<SignalEvidenceRecord> sortedSignals = new ArrayList<>(bundle.signals());
    sortedSignals.sort(Comparator.comparingLong(SignalEvidenceRecord::at));

    boolean ambiguousLegacy = hasAmbiguousLegacyWeight(sortedSignals);
    ReplayOutcome primary = runReplay(bundle.policySnapshot().toEnginePolicy(), sortedSignals, false);
    WeightBoundReplay bounds =
        ambiguousLegacy
            ? runAmbiguousBoundReplay(bundle.policySnapshot().toEnginePolicy(), sortedSignals)
            : null;

    ReplayConfidence confidence =
        ambiguousLegacy ? ReplayConfidence.AMBIGUOUS_LEGACY_WEIGHT : ReplayConfidence.EXACT;
    boolean replayMatched = !ambiguousLegacy && primary.allMatched();

    ThresholdDriftReport drift =
        evaluateThresholdDrift(bundle.policySnapshot(), baselinePolicy, sortedSignals, primary);
    IsolationOutcome isolation =
        evaluateIsolationRisk(sortedSignals, bundle.crossEvidence(), primary);

    return new VerificationReport(
        true,
        hmacVerified,
        List.of(),
        replayMatched,
        confidence,
        primary.maxScoreDelta(),
        primary.recordedFinalGrade(),
        primary.replayedFinalGrade(),
        primary.diffs(),
        drift.detected(),
        drift,
        isolation.risk(),
        isolation.diagnosis(),
        bounds,
        System.nanoTime() - startNanos);
  }

  private static ReplayOutcome runReplay(
      Policy policy, List<SignalEvidenceRecord> sortedSignals, boolean useUpperBound) {
    FairPlayEnforcementEngine sandbox = new FairPlayEnforcementEngine(policy);
    List<StepReplayDiff> diffs = new ArrayList<>(sortedSignals.size());
    double maxDelta = 0.0;
    boolean allMatched = true;
    Grade recordedFinal = Grade.PASS;
    Grade replayedFinal = Grade.PASS;
    double finalScore = 0.0;

    for (int i = 0; i < sortedSignals.size(); i++) {
      SignalEvidenceRecord rec = sortedSignals.get(i);
      Signal signal = buildReplaySignal(rec, useUpperBound);
      Decision decision = sandbox.assessMonotonic(rec.owner(), rec.at(), signal);
      double delta = Math.abs(decision.score() - rec.recordedScore());
      maxDelta = Math.max(maxDelta, delta);
      boolean stepMatched = delta <= SCORE_TOLERANCE && decision.grade() == rec.recordedVerdict();
      if (!stepMatched) {
        allMatched = false;
      }
      diffs.add(
          new StepReplayDiff(
              i,
              rec.at(),
              rec.kind(),
              rec.recordedScore(),
              decision.score(),
              delta,
              rec.recordedVerdict(),
              decision.grade(),
              stepMatched));
      recordedFinal = rec.recordedVerdict();
      replayedFinal = decision.grade();
      finalScore = decision.score();
    }
    return new ReplayOutcome(
        diffs, maxDelta, allMatched, recordedFinal, replayedFinal, finalScore);
  }

  private static Signal buildReplaySignal(SignalEvidenceRecord rec, boolean useUpperBound) {
    if (rec.weightSource() != WeightSource.INFERRED_FROM_DB) {
      return rec.toSignal();
    }
    WeightRange range = WeightRange.inferFromLegacy(rec.kind(), rec.hard());
    int weight = useUpperBound ? range.maxWeight() : range.minWeight();
    return rec.toSignalWithWeight(weight);
  }

  private static boolean hasAmbiguousLegacyWeight(List<SignalEvidenceRecord> signals) {
    for (SignalEvidenceRecord rec : signals) {
      if (rec.weightSource() == WeightSource.INFERRED_FROM_DB
          && WeightRange.inferFromLegacy(rec.kind(), rec.hard()).isAmbiguous()) {
        return true;
      }
    }
    return false;
  }

  private static WeightBoundReplay runAmbiguousBoundReplay(
      Policy policy, List<SignalEvidenceRecord> sortedSignals) {
    ReplayOutcome minReplay = runReplay(policy, sortedSignals, false);
    ReplayOutcome maxReplay = runReplay(policy, sortedSignals, true);
    int minW = Integer.MAX_VALUE;
    int maxW = Integer.MIN_VALUE;
    for (SignalEvidenceRecord rec : sortedSignals) {
      if (rec.weightSource() == WeightSource.INFERRED_FROM_DB) {
        WeightRange range = WeightRange.inferFromLegacy(rec.kind(), rec.hard());
        if (range.isAmbiguous()) {
          minW = Math.min(minW, range.minWeight());
          maxW = Math.max(maxW, range.maxWeight());
        }
      }
    }
    boolean withinBounds = true;
    for (int i = 0; i < sortedSignals.size(); i++) {
      double recorded = sortedSignals.get(i).recordedScore();
      double low = minReplay.diffs().get(i).replayedScore() - SCORE_TOLERANCE;
      double high = maxReplay.diffs().get(i).replayedScore() + SCORE_TOLERANCE;
      if (recorded < low || recorded > high) {
        withinBounds = false;
        break;
      }
    }
    return new WeightBoundReplay(
        minW,
        maxW,
        minReplay.finalScore(),
        minReplay.replayedFinalGrade(),
        maxReplay.finalScore(),
        maxReplay.replayedFinalGrade(),
        withinBounds);
  }

  private static ThresholdDriftReport evaluateThresholdDrift(
      PolicySnapshot snapshot,
      Policy baselinePolicy,
      List<SignalEvidenceRecord> sortedSignals,
      ReplayOutcome primary) {
    List<String> changed = diffPolicyParameters(snapshot.toEnginePolicy(), baselinePolicy);
    ReplayOutcome baselineReplay = runReplay(baselinePolicy, sortedSignals, false);
    boolean driftDetected = baselineReplay.replayedFinalGrade() != primary.replayedFinalGrade();
    PolicySnapshot baselineSnapshot = PolicySnapshot.fromEnginePolicy("baseline", baselinePolicy);
    return new ThresholdDriftReport(
        driftDetected,
        baselineSnapshot,
        changed,
        primary.replayedFinalGrade(),
        baselineReplay.replayedFinalGrade(),
        primary.finalScore(),
        baselineReplay.finalScore());
  }

  private static List<String> diffPolicyParameters(Policy a, Policy b) {
    List<String> changed = new ArrayList<>();
    if (Double.compare(a.watch(), b.watch()) != 0) {
      changed.add("watch");
    }
    if (Double.compare(a.correct(), b.correct()) != 0) {
      changed.add("correct");
    }
    if (Double.compare(a.quarantine(), b.quarantine()) != 0) {
      changed.add("quarantine");
    }
    if (Double.compare(a.suspend(), b.suspend()) != 0) {
      changed.add("suspend");
    }
    if (Double.compare(a.halfLifeMs(), b.halfLifeMs()) != 0) {
      changed.add("halfLifeMs");
    }
    if (a.windowMs() != b.windowMs()) {
      changed.add("windowMs");
    }
    if (a.quarantineViolationCap() != b.quarantineViolationCap()) {
      changed.add("quarantineViolationCap");
    }
    if (a.suspendViolationCap() != b.suspendViolationCap()) {
      changed.add("suspendViolationCap");
    }
    return changed;
  }

  private static IsolationOutcome evaluateIsolationRisk(
      List<SignalEvidenceRecord> sortedSignals,
      List<CrossEvidenceItem> crossEvidence,
      ReplayOutcome primary) {
    Grade effectiveGrade =
        primary.replayedFinalGrade().ordinal() >= primary.recordedFinalGrade().ordinal()
            ? primary.replayedFinalGrade()
            : primary.recordedFinalGrade();
    boolean severeVerdict =
        effectiveGrade == Grade.QUARANTINE || effectiveGrade == Grade.AUTO_SUSPEND;
    if (!severeVerdict) {
      return new IsolationOutcome(false, "最终裁决未达到隔离或封禁级别，无单证孤立误封风险。");
    }
    int violationCount = 0;
    for (SignalEvidenceRecord rec : sortedSignals) {
      if (rec.kind() != Signal.Kind.OK) {
        violationCount++;
      }
    }
    boolean hasCrossCorroboration = false;
    for (CrossEvidenceItem item : crossEvidence) {
      if (item.isCorroboratingLayer()) {
        hasCrossCorroboration = true;
        break;
      }
    }
    if (violationCount == 1 && !hasCrossCorroboration) {
      return new IsolationOutcome(
          true, "单证孤立误封风险：仅由 1 条违规信号触发高危裁决且缺少 L116-L119 交叉佐证，建议人工申诉重点复核。");
    }
    return new IsolationOutcome(false, "已具备多条违规信号或 L116-L119 交叉佐证，非单证孤立裁决。");
  }

  private static VerificationReport failedIntegrityReport(
      List<String> tamperedSections, boolean hmacVerified, long startNanos) {
    return new VerificationReport(
        false,
        hmacVerified,
        tamperedSections,
        false,
        ReplayConfidence.INVALID_INTEGRITY,
        Double.NaN,
        null,
        null,
        List.of(),
        false,
        null,
        false,
        "证据包完整性校验失败，已中止离线重放。",
        null,
        System.nanoTime() - startNanos);
  }

  private record IntegrityOutcome(
      boolean valid,
      boolean hmacVerified,
      List<String> tamperedSections,
      IntegrityManifest manifest) {}

  private record ReplayOutcome(
      List<StepReplayDiff> diffs,
      double maxScoreDelta,
      boolean allMatched,
      Grade recordedFinalGrade,
      Grade replayedFinalGrade,
      double finalScore) {}

  private record IsolationOutcome(boolean risk, String diagnosis) {}
}

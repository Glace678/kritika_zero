// 【模块职责】定义 L120 证据包的数据模型、策略快照、历史权重范围与核验结果结构。
// 【上游入口与下游输出】L120EvidenceBundleExporter 构造模型，L120EvidenceBundleVerifier 消费并输出核验报告。
// 【线程模型与不变量】所有模型均为不可变 record 或 enum；构造时校验有限数、非空字段与策略合法性。
// 【安全修改指南（供人类与轻量 AI 阅读）】增减字段后同步更新导出器、核验器并运行 L120EvidenceBundleExporterTest。

package org.jfzr.forensics;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.FairPlayEnforcementEngine.Grade;
import org.jfzr.fairplay.FairPlayEnforcementEngine.Policy;
import org.jfzr.fairplay.Signal;

/** L120 离线取证证据包与确定性重放核验数据模型。 */
public final class L120EvidenceBundleModels_WT6 {
  public static final String SCHEMA_VERSION = "L120-v1";

  private L120EvidenceBundleModels_WT6() {}

  /** 信号权重来源标记，用于区分精确落包与历史表推断。 */
  public enum WeightSource {
    EXACT_SIGNAL,
    INFERRED_FROM_DB
  }

  /** 策略快照来源标记，区分运行期精确固化与离线导出时的外部假设。 */
  public enum PolicySource {
    RECORDED,
    ASSUMED_EXTERNAL
  }

  /** 离线重放置信度等级。 */
  public enum ReplayConfidence {
    EXACT,
    ASSUMED_POLICY,
    AMBIGUOUS_LEGACY_WEIGHT,
    INVALID_INTEGRITY
  }

  /** 历史表缺权重列时的候选权重上下界。 */
  public record WeightRange(int minWeight, int maxWeight) {
    public WeightRange {
      if (minWeight < 0 || maxWeight < minWeight) {
        throw new IllegalArgumentException("invalid weight range");
      }
    }

    public boolean isAmbiguous() {
      return minWeight != maxWeight;
    }

    /** 根据现网检测器权重表，按 (kind, hard) 推断历史落库记录的权重上下界。 */
    public static WeightRange inferFromLegacy(Signal.Kind kind, boolean hard) {
      Objects.requireNonNull(kind, "kind");
      return switch (kind) {
        case OK -> new WeightRange(0, 0);
        case RATE -> new WeightRange(30, 30);
        case SPEED -> new WeightRange(34, 34);
        case FLIGHT, COOLDOWN, RANGE, PHASE, SEQUENCE -> new WeightRange(60, 60);
        case RESOURCE -> new WeightRange(60, 65);
        case CLOCK, DAMAGE -> hard ? new WeightRange(100, 100) : new WeightRange(65, 65);
        case DISCONTINUITY, GEOMETRY, HP, CURRENCY -> new WeightRange(85, 85);
        case DUPLICATE_OID -> new WeightRange(100, 100);
      };
    }
  }

  /** 证据包头信息。 */
  public record BundleHeader(String schemaVersion, String caseId, long owner, long exportedAt) {
    public BundleHeader {
      if (schemaVersion == null || schemaVersion.isBlank()) {
        throw new IllegalArgumentException("schemaVersion");
      }
      if (caseId == null || caseId.isBlank()) {
        throw new IllegalArgumentException("caseId");
      }
      if (owner <= 0 || exportedAt < 0) {
        throw new IllegalArgumentException("owner/exportedAt");
      }
    }
  }

  /** 裁决时的完整策略快照，覆盖 FairPlayEnforcementEngine.Policy 全部 8 个参数、版本号与来源。 */
  public record PolicySnapshot(
      String policyVersion,
      double watch,
      double correct,
      double quarantine,
      double suspend,
      double halfLifeMs,
      long windowMs,
      int quarantineViolationCap,
      int suspendViolationCap,
      PolicySource policySource) {
    public PolicySnapshot {
      if (policyVersion == null || policyVersion.isBlank()) {
        throw new IllegalArgumentException("policyVersion");
      }
      policySource = policySource == null ? PolicySource.RECORDED : policySource;
      new Policy(
          watch,
          correct,
          quarantine,
          suspend,
          halfLifeMs,
          windowMs,
          quarantineViolationCap,
          suspendViolationCap);
    }

    /** 兼容 9 参构造：缺省视为运行期精确固化（RECORDED）。 */
    public PolicySnapshot(
        String policyVersion,
        double watch,
        double correct,
        double quarantine,
        double suspend,
        double halfLifeMs,
        long windowMs,
        int quarantineViolationCap,
        int suspendViolationCap) {
      this(
          policyVersion,
          watch,
          correct,
          quarantine,
          suspend,
          halfLifeMs,
          windowMs,
          quarantineViolationCap,
          suspendViolationCap,
          PolicySource.RECORDED);
    }

    public PolicySnapshot withSource(PolicySource source) {
      return new PolicySnapshot(
          policyVersion,
          watch,
          correct,
          quarantine,
          suspend,
          halfLifeMs,
          windowMs,
          quarantineViolationCap,
          suspendViolationCap,
          Objects.requireNonNull(source, "source"));
    }

    public Policy toEnginePolicy() {
      return new Policy(
          watch,
          correct,
          quarantine,
          suspend,
          halfLifeMs,
          windowMs,
          quarantineViolationCap,
          suspendViolationCap);
    }

    public static PolicySnapshot fromEnginePolicy(String policyVersion, Policy policy) {
      return fromEnginePolicy(policyVersion, policy, PolicySource.RECORDED);
    }

    public static PolicySnapshot fromEnginePolicy(
        String policyVersion, Policy policy, PolicySource policySource) {
      Objects.requireNonNull(policy, "policy");
      return new PolicySnapshot(
          policyVersion,
          policy.watch(),
          policy.correct(),
          policy.quarantine(),
          policy.suspend(),
          policy.halfLifeMs(),
          policy.windowMs(),
          policy.quarantineViolationCap(),
          policy.suspendViolationCap(),
          policySource);
    }
  }

  /** 单条信号离线复盘记录（固化 8 项必备复盘字段及原裁决分数、等级、权重来源）。 */
  public record SignalEvidenceRecord(
      long at,
      long owner,
      Signal.Kind kind,
      int weight,
      double observed,
      double allowed,
      boolean hard,
      double recordedScore,
      Grade recordedVerdict,
      WeightSource weightSource) {
    public SignalEvidenceRecord {
      if (at < 0 || owner <= 0 || weight < 0) {
        throw new IllegalArgumentException("at/owner/weight");
      }
      Objects.requireNonNull(kind, "kind");
      Objects.requireNonNull(recordedVerdict, "recordedVerdict");
      Objects.requireNonNull(weightSource, "weightSource");
      if (!Double.isFinite(observed)
          || !Double.isFinite(allowed)
          || !Double.isFinite(recordedScore)
          || recordedScore < 0) {
        throw new IllegalArgumentException("numeric");
      }
    }

    public Signal toSignal() {
      return new Signal(kind, weight, observed, allowed, hard);
    }

    public Signal toSignalWithWeight(int overrideWeight) {
      return new Signal(kind, overrideWeight, observed, allowed, hard);
    }

    public static SignalEvidenceRecord fromDecision(FairPlayEnforcementEngine.Decision decision) {
      Objects.requireNonNull(decision, "decision");
      Signal s = decision.signal();
      return new SignalEvidenceRecord(
          decision.at(),
          decision.owner(),
          s.kind(),
          s.weight(),
          s.observed(),
          s.allowed(),
          s.hard(),
          decision.score(),
          decision.grade(),
          WeightSource.EXACT_SIGNAL);
    }
  }

  /** L116-L119 交叉佐证条目（会话遥测、战斗轨迹、经济账本、协议序列）。 */
  public record CrossEvidenceItem(String source, long at, String summary, String digest) {
    public CrossEvidenceItem {
      if (source == null || source.isBlank() || at < 0) {
        throw new IllegalArgumentException("source/at");
      }
      if (summary == null || digest == null) {
        throw new IllegalArgumentException("summary/digest");
      }
    }

    public boolean isCorroboratingLayer() {
      String upper = source.toUpperCase(java.util.Locale.ROOT);
      return upper.startsWith("L116")
          || upper.startsWith("L117")
          || upper.startsWith("L118")
          || upper.startsWith("L119");
    }
  }

  /** 逐节哈希、总链哈希及可选 HMAC 完整性清单。 */
  public record IntegrityManifest(
      Map<String, String> sectionHashes, String chainHash, String hmacSha256) {
    public IntegrityManifest {
      Objects.requireNonNull(sectionHashes, "sectionHashes");
      sectionHashes = Collections.unmodifiableMap(new LinkedHashMap<>(sectionHashes));
      if (chainHash == null || chainHash.isBlank()) {
        throw new IllegalArgumentException("chainHash");
      }
      hmacSha256 = hmacSha256 == null ? "" : hmacSha256;
    }
  }

  /** 完整的 L120 证据包内存表示。 */
  public record EvidenceBundle(
      BundleHeader header,
      PolicySnapshot policySnapshot,
      List<SignalEvidenceRecord> signals,
      List<CrossEvidenceItem> crossEvidence,
      IntegrityManifest integrity) {
    public EvidenceBundle {
      Objects.requireNonNull(header, "header");
      Objects.requireNonNull(policySnapshot, "policySnapshot");
      signals = List.copyOf(Objects.requireNonNull(signals, "signals"));
      crossEvidence = List.copyOf(Objects.requireNonNull(crossEvidence, "crossEvidence"));
      Objects.requireNonNull(integrity, "integrity");
    }
  }

  /** 单步重放差异记录。 */
  public record StepReplayDiff(
      int stepIndex,
      long at,
      Signal.Kind kind,
      double recordedScore,
      double replayedScore,
      double scoreDelta,
      Grade recordedVerdict,
      Grade replayedVerdict,
      boolean matched) {}

  /** 策略阈值漂移对照报告。 */
  public record ThresholdDriftReport(
      boolean detected,
      PolicySnapshot baselinePolicy,
      List<String> changedParameters,
      Grade originalFinalGrade,
      Grade baselineFinalGrade,
      double originalFinalScore,
      double baselineFinalScore) {
    public ThresholdDriftReport {
      changedParameters = List.copyOf(Objects.requireNonNull(changedParameters, "changedParameters"));
    }
  }

  /** 历史多权重歧义信号（如 RESOURCE 60/65）的上下界重放结果。 */
  public record WeightBoundReplay(
      int minWeightApplied,
      int maxWeightApplied,
      double minFinalScore,
      Grade minFinalGrade,
      double maxFinalScore,
      Grade maxFinalGrade,
      boolean recordedWithinBounds) {}

  /** 离线核验综合报告。 */
  public record VerificationReport(
      boolean integrityValid,
      boolean hmacVerified,
      List<String> tamperedSections,
      boolean replayMatched,
      ReplayConfidence replayConfidence,
      double maxScoreDelta,
      Grade recordedFinalGrade,
      Grade replayedFinalGrade,
      List<StepReplayDiff> stepDiffs,
      boolean thresholdDriftDetected,
      ThresholdDriftReport thresholdDrift,
      boolean singleEvidenceIsolationRisk,
      String isolationDiagnosis,
      WeightBoundReplay legacyWeightBounds,
      long elapsedNanos) {
    public VerificationReport {
      tamperedSections = List.copyOf(Objects.requireNonNull(tamperedSections, "tamperedSections"));
      stepDiffs = List.copyOf(Objects.requireNonNull(stepDiffs, "stepDiffs"));
      Objects.requireNonNull(replayConfidence, "replayConfidence");
      isolationDiagnosis = isolationDiagnosis == null ? "" : isolationDiagnosis;
    }
  }
}

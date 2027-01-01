// 【模块职责】定义 L118 统一只读取证流水线的不可变值对象、分桶基线、单局判定与账号级可审计证据表模型。
// 【上游入口与下游输出】由 L118UnifiedForensicsPipeline 构造并只读输出；供反作弊审计报表与回归测试消费。
// 【线程模型与不变量】全程不可变且线程安全；缺失遥测用 OptionalDouble 显式表达，绝不伪造战力或伪 DPS。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增信号枚举或证据列后需同步验证 L118UnifiedForensicsPipelineTest 断言。

package org.jfzr.forensics;

import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalDouble;
import java.util.Set;
import org.jfzr.forensics.L118DamageConservationChecker.CheckResult;
import org.jfzr.forensics.L118StageClearSample.TelemetryCompleteness;
import org.jfzr.forensics.L118StageTransitPhysicsBound.AuditVerdict;

public record L118UnifiedAuditReport(
    Map<L118UnifiedAuditReport.BucketKey, L118UnifiedAuditReport.UnifiedBucketBaseline> baselines,
    List<L118UnifiedAuditReport.SampleVerdict> verdicts,
    List<L118UnifiedAuditReport.AccountEvidenceRow> accountRows,
    int fullTelemetryCount,
    int partialTelemetryCount,
    int physicsDegradedCount,
    int damageSkippedPartialCount,
    int damageSkippedMissingRefCount,
    long scanElapsedNanos) {

  public static final int UNBUCKETED_LEGACY_DECILE = 0;

  public enum VerdictSeverity {
    CLEAN,
    SOFT_SIGNAL,
    HARD_VIOLATION
  }

  public enum SignalReason {
    PHYSICS_CLEAR_TIME_BREACH(true),
    PHYSICS_SECTOR_HOPS_BREACH(true),
    PHYSICS_MANDATORY_SECTOR_MISSING(true),
    PHYSICS_SEGMENT_TRANSIT_BREACH(true),
    DAMAGE_UNDER_CONSERVATION_HARD(true),
    DAMAGE_UNDER_CONSERVATION_SOFT(false),
    DAMAGE_OVER_CONSERVATION_SOFT(false),
    CRIT_CEILING_HARD_BREACH(true),
    CRIT_CEILING_SOFT_BREACH(false),
    STAT_ROBUST_DPS_OUTLIER(false),
    STAT_P01_LOW_CASTS(false),
    STAT_P01_CLEAR_TIME_ONLY(false);

    private final boolean hard;

    SignalReason(boolean hard) {
      this.hard = hard;
    }

    public boolean isHard() {
      return hard;
    }
  }

  public record BucketKey(
      String stageId, String difficulty, int classType, int combatPowerDecile) {
    public BucketKey {
      stageId = requireNonBlank(stageId, "stageId");
      difficulty = requireNonBlank(difficulty, "difficulty");
      if (classType < 0) {
        throw new IllegalArgumentException("classType must be non-negative: " + classType);
      }
      if (combatPowerDecile < UNBUCKETED_LEGACY_DECILE || combatPowerDecile > 10) {
        throw new IllegalArgumentException(
            "combatPowerDecile must be in [0, 10]: " + combatPowerDecile);
      }
    }

    public boolean isUnbucketedLegacy() {
      return combatPowerDecile == UNBUCKETED_LEGACY_DECILE;
    }
  }

  public record RobustMetricBaseline(double median, double mad, int sampleCount) {
    public RobustMetricBaseline {
      requireFinite(median, "median");
      requirePositiveFinite(mad, "mad");
      if (sampleCount < 1) {
        throw new IllegalArgumentException("sampleCount must be >= 1: " + sampleCount);
      }
    }

    public double modifiedZ(double value) {
      return (value - median) / mad;
    }
  }

  public record UnifiedBucketBaseline(
      BucketKey bucketKey,
      int sampleCount,
      int fullTelemetryCount,
      int partialTelemetryCount,
      double medianLogClearTime,
      double madLogClearTime,
      double logNormalP01ClearTimeMs,
      RobustMetricBaseline effectiveDpsBaseline,
      RobustMetricBaseline skillCastBaseline,
      RobustMetricBaseline damagePerCastBaseline) {

    public UnifiedBucketBaseline {
      Objects.requireNonNull(bucketKey, "bucketKey");
      if (sampleCount < 1) {
        throw new IllegalArgumentException("sampleCount must be >= 1: " + sampleCount);
      }
      if (fullTelemetryCount < 0 || partialTelemetryCount < 0) {
        throw new IllegalArgumentException("telemetry counts must be non-negative");
      }
      requireFinite(medianLogClearTime, "medianLogClearTime");
      requirePositiveFinite(madLogClearTime, "madLogClearTime");
      requirePositiveFinite(logNormalP01ClearTimeMs, "logNormalP01ClearTimeMs");
    }

    public double modifiedZLogClearTime(long clearTimeMs) {
      if (clearTimeMs <= 0L) {
        throw new IllegalArgumentException("clearTimeMs must be positive: " + clearTimeMs);
      }
      return (Math.log(clearTimeMs) - medianLogClearTime) / madLogClearTime;
    }

    public boolean isInP01SpeedZone(long clearTimeMs) {
      return clearTimeMs <= logNormalP01ClearTimeMs;
    }

    public OptionalDouble modifiedZEffectiveDps(OptionalDouble effectiveDps) {
      if (effectiveDpsBaseline == null || effectiveDps.isEmpty()) {
        return OptionalDouble.empty();
      }
      return OptionalDouble.of(effectiveDpsBaseline.modifiedZ(effectiveDps.getAsDouble()));
    }

    public OptionalDouble modifiedZSkillCasts(int skillCastCount) {
      if (skillCastBaseline == null) {
        return OptionalDouble.empty();
      }
      return OptionalDouble.of(skillCastBaseline.modifiedZ(skillCastCount));
    }

    public OptionalDouble modifiedZDamagePerCast(double damagePerCast) {
      if (damagePerCastBaseline == null) {
        return OptionalDouble.empty();
      }
      return OptionalDouble.of(damagePerCastBaseline.modifiedZ(damagePerCast));
    }
  }

  public record SampleVerdict(
      int sampleIndex,
      long accountId,
      String stageId,
      String difficulty,
      int classType,
      BucketKey bucketKey,
      TelemetryCompleteness completeness,
      long clearTimeMs,
      VerdictSeverity severity,
      boolean hardViolation,
      boolean softAnomaly,
      boolean flagged,
      Set<SignalReason> reasons,
      AuditVerdict physicsVerdict,
      boolean physicsDegraded,
      CheckResult damageResult,
      double zLogClearTime,
      OptionalDouble zEffectiveDps,
      OptionalDouble zSkillCasts,
      double clearTimePValue,
      boolean inP01LowCastZone) {

    public SampleVerdict {
      Objects.requireNonNull(stageId, "stageId");
      Objects.requireNonNull(difficulty, "difficulty");
      Objects.requireNonNull(bucketKey, "bucketKey");
      Objects.requireNonNull(completeness, "completeness");
      Objects.requireNonNull(severity, "severity");
      Objects.requireNonNull(reasons, "reasons");
      Objects.requireNonNull(physicsVerdict, "physicsVerdict");
      Objects.requireNonNull(damageResult, "damageResult");
      Objects.requireNonNull(zEffectiveDps, "zEffectiveDps");
      Objects.requireNonNull(zSkillCasts, "zSkillCasts");
      reasons = freezeReasons(reasons);
    }
  }

  public record AccountEvidenceRow(
      long accountId,
      int totalRuns,
      int hardViolationRuns,
      int softOnlyRuns,
      int flaggedRuns,
      int p01LowCastRuns,
      double fisherChiSquare,
      int fisherDegreesOfFreedom,
      double fisherCombinedPValue,
      boolean fisherTriggered,
      boolean accountFlagged,
      VerdictSeverity severity,
      Set<SignalReason> triggeredReasons,
      String primaryCategory,
      String evidenceSummary) {

    public AccountEvidenceRow {
      if (accountId < 0L) {
        throw new IllegalArgumentException("accountId must be non-negative: " + accountId);
      }
      if (totalRuns < 1 || hardViolationRuns < 0 || softOnlyRuns < 0 || flaggedRuns < 0) {
        throw new IllegalArgumentException("Invalid run counts");
      }
      if (p01LowCastRuns < 0 || fisherDegreesOfFreedom < 0) {
        throw new IllegalArgumentException("Invalid Fisher counts");
      }
      Objects.requireNonNull(severity, "severity");
      Objects.requireNonNull(triggeredReasons, "triggeredReasons");
      Objects.requireNonNull(primaryCategory, "primaryCategory");
      Objects.requireNonNull(evidenceSummary, "evidenceSummary");
      triggeredReasons = freezeReasons(triggeredReasons);
    }
  }

  public L118UnifiedAuditReport {
    Objects.requireNonNull(baselines, "baselines");
    Objects.requireNonNull(verdicts, "verdicts");
    Objects.requireNonNull(accountRows, "accountRows");
    baselines = Collections.unmodifiableMap(new LinkedHashMap<>(baselines));
    verdicts = List.copyOf(verdicts);
    accountRows = List.copyOf(accountRows);
  }

  public double scanElapsedMs() {
    return scanElapsedNanos / 1_000_000.0;
  }

  public String formatEvidenceTable(int maxRows) {
    StringBuilder sb = new StringBuilder();
    sb.append(
        "AccountID | Severity | Runs | Hard | Soft | P0.1+LowCast | FisherChi2(df) | FisherP | Category | Evidence\n");
    sb.append(
        "----------|----------|------|------|------|--------------|----------------|---------|----------|---------\n");
    int limit = Math.min(Math.max(0, maxRows), accountRows.size());
    for (int i = 0; i < limit; i++) {
      AccountEvidenceRow row = accountRows.get(i);
      sb.append(
          String.format(
              Locale.US,
              "%d | %s | %d | %d | %d | %d | %.2f(%d) | %.3e | %s | %s%n",
              row.accountId(),
              row.severity(),
              row.totalRuns(),
              row.hardViolationRuns(),
              row.softOnlyRuns(),
              row.p01LowCastRuns(),
              row.fisherChiSquare(),
              row.fisherDegreesOfFreedom(),
              row.fisherCombinedPValue(),
              row.primaryCategory(),
              row.evidenceSummary()));
    }
    return sb.toString();
  }

  private static Set<SignalReason> freezeReasons(Set<SignalReason> raw) {
    if (raw.isEmpty()) {
      return Set.of();
    }
    return Collections.unmodifiableSet(EnumSet.copyOf(raw));
  }

  private static String requireNonBlank(String value, String name) {
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException(name + " must be non-blank");
    }
    return value.trim();
  }

  private static void requireFinite(double value, String field) {
    if (!Double.isFinite(value)) {
      throw new IllegalArgumentException(field + " must be finite: " + value);
    }
  }

  private static void requirePositiveFinite(double value, String field) {
    if (!Double.isFinite(value) || value <= 0.0) {
      throw new IllegalArgumentException(field + " must be finite and > 0: " + value);
    }
  }
}

// 【模块职责】只读统一取证编排门面，整合旧表快照适配、经验战力十分位分桶、物理拓扑下界、双向伤害守恒与 Fisher 聚合。
// 【上游入口与下游输出】接收只读 SQLite 快照路径或 L118StageClearSample 列表与 StageGraph 映射；输出不可变 L118UnifiedAuditReport。
// 【线程模型与不变量】无状态编排器配线程安全物理下界缓存；严守零写库边界，缺失遥测显式降级且绝不伪造战力或伪 DPS。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持只读门面与现有 L118 内核零改动；变更后跑 build.py 与 L118UnifiedForensicsPipelineTest。

package org.jfzr.forensics;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalDouble;
import java.util.Set;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.fairplay.MovementConsistencyValidator.Authority;
import org.jfzr.forensics.L118DamageConservationChecker.CheckResult;
import org.jfzr.forensics.L118DamageConservationChecker.Thresholds;
import org.jfzr.forensics.L118DamageConservationChecker.Violation;
import org.jfzr.forensics.L118StageClearSample.TelemetryCompleteness;
import org.jfzr.forensics.L118StageTransitPhysicsBound.AuditVerdict;
import org.jfzr.forensics.L118StageTransitPhysicsBound.ClearSample;
import org.jfzr.forensics.L118StageTransitPhysicsBound.PhysicsBound;
import org.jfzr.forensics.L118StageTransitPhysicsBound.TransitConfig;
import org.jfzr.forensics.L118StageTransitPhysicsBound.UnavailableReason;
import org.jfzr.forensics.L118StageTransitPhysicsBound.ViolationDetail;
import org.jfzr.forensics.L118UnifiedAuditReport.AccountEvidenceRow;
import org.jfzr.forensics.L118UnifiedAuditReport.BucketKey;
import org.jfzr.forensics.L118UnifiedAuditReport.SampleVerdict;
import org.jfzr.forensics.L118UnifiedAuditReport.SignalReason;
import org.jfzr.forensics.L118UnifiedAuditReport.UnifiedBucketBaseline;
import org.jfzr.forensics.L118UnifiedAuditReport.VerdictSeverity;
import org.jfzr.world.stage.StageGraph;

public final class L118UnifiedForensicsPipeline {

  public enum SnapshotSource {
    STAGE_CLEAR_COMMIT,
    STAGE_SETTLEMENT_RUN,
    WAVE_RANK
  }

  public static final Set<SnapshotSource> DEFAULT_SNAPSHOT_SOURCES =
      Set.of(SnapshotSource.STAGE_CLEAR_COMMIT, SnapshotSource.WAVE_RANK);

  public record Config(
      double minMadLogClearTime,
      double minMadEffectiveDps,
      double minMadSkillCasts,
      double dpsOutlierZThreshold,
      double fastClearZThreshold,
      double lowCastZThreshold,
      int minBucketSizeForStats,
      int minSoftRunsForAccountFlag,
      int minFisherRuns,
      double fisherPValueThreshold,
      TransitConfig transitConfig,
      Thresholds damageThresholds) {

    public Config {
      requirePositive(minMadLogClearTime, "minMadLogClearTime");
      requirePositive(minMadEffectiveDps, "minMadEffectiveDps");
      requirePositive(minMadSkillCasts, "minMadSkillCasts");
      requirePositive(dpsOutlierZThreshold, "dpsOutlierZThreshold");
      requirePositive(fastClearZThreshold, "fastClearZThreshold");
      requirePositive(lowCastZThreshold, "lowCastZThreshold");
      if (minBucketSizeForStats < 1 || minSoftRunsForAccountFlag < 1 || minFisherRuns < 1) {
        throw new IllegalArgumentException("minimum run/bucket thresholds must be >= 1");
      }
      if (!Double.isFinite(fisherPValueThreshold)
          || fisherPValueThreshold <= 0.0
          || fisherPValueThreshold >= 1.0) {
        throw new IllegalArgumentException("fisherPValueThreshold must be in (0, 1)");
      }
      Objects.requireNonNull(transitConfig, "transitConfig");
      Objects.requireNonNull(damageThresholds, "damageThresholds");
    }

    public static Config defaults() {
      return new Config(
          0.03,
          1.0,
          0.5,
          4.0,
          2.5,
          1.8,
          5,
          2,
          2,
          1.0e-4,
          TransitConfig.DEFAULT,
          Thresholds.STRICT_DEFAULT);
    }

    private static void requirePositive(double value, String field) {
      if (!Double.isFinite(value) || value <= 0.0) {
        throw new IllegalArgumentException(field + " must be finite and > 0: " + value);
      }
    }
  }

  private final Config config;
  private final L118StageTransitPhysicsBound physicsBoundCalculator;
  private final L118DamageConservationChecker damageChecker;

  public L118UnifiedForensicsPipeline() {
    this(Config.defaults());
  }

  public L118UnifiedForensicsPipeline(Config config) {
    this.config = Objects.requireNonNull(config, "config");
    this.physicsBoundCalculator = new L118StageTransitPhysicsBound();
    this.damageChecker = new L118DamageConservationChecker(config.damageThresholds());
  }

  public Config config() {
    return config;
  }

  public L118UnifiedAuditReport analyzeSnapshot(
      Path dbPath,
      int limitPerTable,
      Map<String, StageGraph> stageGraphs,
      Authority movementAuthority)
      throws SQLException {
    return analyzeSnapshot(
        dbPath, limitPerTable, DEFAULT_SNAPSHOT_SOURCES, stageGraphs, movementAuthority);
  }

  public L118UnifiedAuditReport analyzeSnapshot(
      Path dbPath,
      int limitPerTable,
      Set<SnapshotSource> sources,
      Map<String, StageGraph> stageGraphs,
      Authority movementAuthority)
      throws SQLException {
    Objects.requireNonNull(dbPath, "dbPath");
    Objects.requireNonNull(sources, "sources");
    if (limitPerTable <= 0) {
      throw new IllegalArgumentException("limitPerTable must be positive");
    }
    List<L118StageClearSample> loaded = loadSnapshotSamples(dbPath, limitPerTable, sources);
    return analyze(loaded, stageGraphs, movementAuthority);
  }

  public L118UnifiedAuditReport analyze(
      List<L118StageClearSample> samples,
      Map<String, StageGraph> stageGraphs,
      Authority movementAuthority) {
    Objects.requireNonNull(samples, "samples");
    Map<String, StageGraph> safeGraphs = stageGraphs == null ? Map.of() : stageGraphs;
    long startNanos = System.nanoTime();
    if (samples.isEmpty()) {
      return new L118UnifiedAuditReport(
          Map.of(), List.of(), List.of(), 0, 0, 0, 0, 0, System.nanoTime() - startNanos);
    }
    BucketKey[] bucketKeys = L118UnifiedForensicsSupport.assignBucketKeys(samples);
    Map<BucketKey, UnifiedBucketBaseline> baselines =
        L118UnifiedForensicsSupport.computeBaselines(samples, bucketKeys, config);
    Map<String, PhysicsBound> physicsBounds =
        precomputePhysicsBounds(samples, safeGraphs, movementAuthority);
    return evaluateAndSummarize(samples, bucketKeys, baselines, physicsBounds, startNanos);
  }

  private List<L118StageClearSample> loadSnapshotSamples(
      Path dbPath, int limitPerTable, Set<SnapshotSource> sources) throws SQLException {
    if (sources.isEmpty()) {
      return List.of();
    }
    List<L118StageClearSample> result = new ArrayList<>();
    try (Database db = Database.readOnlySnapshot(dbPath, SoloBalance.VANILLA);
        Connection conn = db.open()) {
      if (sources.contains(SnapshotSource.STAGE_CLEAR_COMMIT)) {
        result.addAll(L118ReadOnlySettlementAdapter.loadStageClearCommits(conn, limitPerTable));
      }
      if (sources.contains(SnapshotSource.STAGE_SETTLEMENT_RUN)) {
        result.addAll(L118ReadOnlySettlementAdapter.loadStageSettlementRuns(conn, limitPerTable));
      }
      if (sources.contains(SnapshotSource.WAVE_RANK)) {
        result.addAll(L118ReadOnlySettlementAdapter.loadWaveRankSamples(conn, limitPerTable));
      }
    }
    return List.copyOf(result);
  }

  private Map<String, PhysicsBound> precomputePhysicsBounds(
      List<L118StageClearSample> samples,
      Map<String, StageGraph> stageGraphs,
      Authority movementAuthority) {
    Map<String, PhysicsBound> bounds = new HashMap<>();
    for (L118StageClearSample sample : samples) {
      String stageId = sample.stageId();
      if (bounds.containsKey(stageId)) {
        continue;
      }
      StageGraph graph = stageGraphs.get(stageId);
      if (graph == null || movementAuthority == null) {
        bounds.put(stageId, PhysicsBound.unavailable(stageId, UnavailableReason.NULL_STAGE));
      } else {
        bounds.put(
            stageId,
            physicsBoundCalculator.computeBound(graph, movementAuthority, config.transitConfig()));
      }
    }
    return bounds;
  }

  private L118UnifiedAuditReport evaluateAndSummarize(
      List<L118StageClearSample> samples,
      BucketKey[] bucketKeys,
      Map<BucketKey, UnifiedBucketBaseline> baselines,
      Map<String, PhysicsBound> physicsBounds,
      long startNanos) {
    List<SampleVerdict> verdicts = new ArrayList<>(samples.size());
    int[] stats = new int[5];
    for (int i = 0; i < samples.size(); i++) {
      L118StageClearSample sample = samples.get(i);
      UnifiedBucketBaseline baseline = baselines.get(bucketKeys[i]);
      PhysicsBound bound = physicsBounds.get(sample.stageId());
      SampleVerdict verdict = evaluateSingleSample(i, sample, bucketKeys[i], baseline, bound);
      verdicts.add(verdict);
      accumulateSummaryCounters(verdict, stats);
    }
    List<AccountEvidenceRow> accountRows =
        L118UnifiedForensicsSupport.aggregateAccounts(verdicts, config);
    return new L118UnifiedAuditReport(
        baselines,
        verdicts,
        accountRows,
        stats[0],
        stats[1],
        stats[2],
        stats[3],
        stats[4],
        System.nanoTime() - startNanos);
  }

  private static void accumulateSummaryCounters(SampleVerdict verdict, int[] stats) {
    if (verdict.completeness() == TelemetryCompleteness.FULL_TELEMETRY) {
      stats[0]++;
    } else {
      stats[1]++;
    }
    if (verdict.physicsDegraded()) {
      stats[2]++;
    }
    L118DamageConservationChecker.Status dmgStatus = verdict.damageResult().status();
    if (dmgStatus == L118DamageConservationChecker.Status.SKIPPED_PARTIAL_TELEMETRY) {
      stats[3]++;
    } else if (dmgStatus == L118DamageConservationChecker.Status.SKIPPED_MISSING_REFERENCE) {
      stats[4]++;
    }
  }

  private SampleVerdict evaluateSingleSample(
      int index,
      L118StageClearSample sample,
      BucketKey bucketKey,
      UnifiedBucketBaseline baseline,
      PhysicsBound bound) {
    AuditVerdict physicsVerdict =
        physicsBoundCalculator.evaluate(bound, toPhysicsClearSample(sample, bound));
    CheckResult damageResult = damageChecker.evaluate(sample);
    double zLogTime = baseline.modifiedZLogClearTime(sample.clearTimeMs());
    double clearTimeP = L118ForensicsMath.standardNormalCdf(zLogTime);
    OptionalDouble zDps = baseline.modifiedZEffectiveDps(sample.effectiveDps());
    OptionalDouble zCasts =
        sample.skillCastCount().isPresent()
            ? baseline.modifiedZSkillCasts(sample.skillCastCount().getAsInt())
            : OptionalDouble.empty();
    boolean inP01LowCast =
        baseline.isInP01SpeedZone(sample.clearTimeMs())
            && zCasts.isPresent()
            && zCasts.getAsDouble() <= -config.lowCastZThreshold();

    EnumSet<SignalReason> reasons = collectAllReasons(
        sample, baseline, physicsVerdict, damageResult, zLogTime, zDps, zCasts, inP01LowCast);
    boolean hard = reasons != null && hasHardReason(reasons);
    boolean soft = !hard && reasons != null && !reasons.isEmpty();
    Set<SignalReason> finalReasons = reasons == null ? Set.of() : reasons;
    return new SampleVerdict(
        index, sample.accountId(), sample.stageId(), sample.difficulty(), sample.classType(),
        bucketKey, sample.completeness(), sample.clearTimeMs(), resolveSeverity(hard, soft),
        hard, soft, hard || soft, finalReasons, physicsVerdict,
        physicsVerdict.fallbackToStatisticalBaseline(), damageResult,
        zLogTime, zDps, zCasts, clearTimeP, inP01LowCast);
  }

  private EnumSet<SignalReason> collectAllReasons(
      L118StageClearSample sample,
      UnifiedBucketBaseline baseline,
      AuditVerdict physicsVerdict,
      CheckResult damageResult,
      double zLogTime,
      OptionalDouble zDps,
      OptionalDouble zCasts,
      boolean inP01LowCast) {
    EnumSet<SignalReason> reasons = null;
    if (physicsVerdict.physicsViolated()) {
      reasons = EnumSet.noneOf(SignalReason.class);
      collectPhysicsReasons(physicsVerdict, reasons);
    }
    if (damageResult.flagged()) {
      if (reasons == null) {
        reasons = EnumSet.noneOf(SignalReason.class);
      }
      collectDamageReasons(damageResult, reasons);
    }
    return collectStatisticalReasons(sample, baseline, zLogTime, zDps, zCasts, inP01LowCast, reasons);
  }

  private static ClearSample toPhysicsClearSample(
      L118StageClearSample sample, PhysicsBound bound) {
    return L118UnifiedForensicsSupport.toPhysicsClearSample(sample, bound);
  }

  private static void collectPhysicsReasons(
      AuditVerdict verdict, EnumSet<SignalReason> reasons) {
    for (ViolationDetail detail : verdict.violations()) {
      switch (detail.reason()) {
        case CLEAR_TIME_BELOW_PHYSICS_BOUND -> reasons.add(SignalReason.PHYSICS_CLEAR_TIME_BREACH);
        case SECTOR_HOPS_BELOW_MINIMUM -> reasons.add(SignalReason.PHYSICS_SECTOR_HOPS_BREACH);
        case MISSING_MANDATORY_SECTOR -> reasons.add(SignalReason.PHYSICS_MANDATORY_SECTOR_MISSING);
        case SEGMENT_TRANSIT_BELOW_PHYSICS_BOUND ->
            reasons.add(SignalReason.PHYSICS_SEGMENT_TRANSIT_BREACH);
      }
    }
  }

  private static void collectDamageReasons(
      CheckResult damageResult, EnumSet<SignalReason> reasons) {
    for (Violation violation : damageResult.violations()) {
      switch (violation.kind()) {
        case UNDER_DAMAGE_CONSERVATION ->
            reasons.add(
                violation.hard()
                    ? SignalReason.DAMAGE_UNDER_CONSERVATION_HARD
                    : SignalReason.DAMAGE_UNDER_CONSERVATION_SOFT);
        case OVER_DAMAGE_CONSERVATION -> reasons.add(SignalReason.DAMAGE_OVER_CONSERVATION_SOFT);
        case SINGLE_HIT_EXCEEDS_CRIT_CEILING ->
            reasons.add(
                violation.hard()
                    ? SignalReason.CRIT_CEILING_HARD_BREACH
                    : SignalReason.CRIT_CEILING_SOFT_BREACH);
      }
    }
  }

  private EnumSet<SignalReason> collectStatisticalReasons(
      L118StageClearSample sample,
      UnifiedBucketBaseline baseline,
      double zLogTime,
      OptionalDouble zDps,
      OptionalDouble zCasts,
      boolean inP01LowCast,
      EnumSet<SignalReason> reasons) {
    if (baseline.sampleCount() < config.minBucketSizeForStats()) {
      return reasons;
    }
    boolean dpsSpike =
        zDps.isPresent()
            && zDps.getAsDouble() >= config.dpsOutlierZThreshold()
            && zLogTime <= -config.fastClearZThreshold();
    boolean dpcSpike = isDamagePerCastSpike(sample, baseline, zLogTime, zCasts);
    EnumSet<SignalReason> out = reasons;
    if (dpsSpike || dpcSpike) {
      out = addReason(out, SignalReason.STAT_ROBUST_DPS_OUTLIER);
    }
    if (inP01LowCast) {
      out = addReason(out, SignalReason.STAT_P01_LOW_CASTS);
    } else if (sample.skillCastCount().isEmpty()
        && baseline.isInP01SpeedZone(sample.clearTimeMs())) {
      out = addReason(out, SignalReason.STAT_P01_CLEAR_TIME_ONLY);
    }
    return out;
  }

  private static EnumSet<SignalReason> addReason(
      EnumSet<SignalReason> current, SignalReason reason) {
    EnumSet<SignalReason> target = current == null ? EnumSet.noneOf(SignalReason.class) : current;
    target.add(reason);
    return target;
  }

  private boolean isDamagePerCastSpike(
      L118StageClearSample sample,
      UnifiedBucketBaseline baseline,
      double zLogTime,
      OptionalDouble zCasts) {
    if (sample.totalDamage().isEmpty() || sample.skillCastCount().isEmpty() || zCasts.isEmpty()) {
      return false;
    }
    int casts = sample.skillCastCount().getAsInt();
    if (casts <= 0 || zCasts.getAsDouble() > -config.lowCastZThreshold() || zLogTime > -1.5) {
      return false;
    }
    double dpc = sample.totalDamage().getAsLong() / (double) casts;
    OptionalDouble zDpc = baseline.modifiedZDamagePerCast(dpc);
    return zDpc.isPresent() && zDpc.getAsDouble() >= config.dpsOutlierZThreshold();
  }

  private static boolean hasHardReason(Set<SignalReason> reasons) {
    for (SignalReason reason : reasons) {
      if (reason.isHard()) {
        return true;
      }
    }
    return false;
  }

  private static VerdictSeverity resolveSeverity(boolean hard, boolean soft) {
    if (hard) {
      return VerdictSeverity.HARD_VIOLATION;
    }
    if (soft) {
      return VerdictSeverity.SOFT_SIGNAL;
    }
    return VerdictSeverity.CLEAN;
  }
}

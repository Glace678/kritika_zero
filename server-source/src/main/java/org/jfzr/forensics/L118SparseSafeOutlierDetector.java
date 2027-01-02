// 【模块职责】稀疏安全只读取证检测器，联立账号去重分层基线、确定性物理/伤害硬规则与账号级 Fisher 汇总。
// 【上游入口与下游输出】接收通关样本列表与 StageGraph 映射，输出不可变 SparseSafeAuditReport（含不足基线桶清单）。
// 【线程模型与不变量】无状态线程安全；INSUFFICIENT_BASELINE 桶仅执行确定性硬规则并跳过统计告警，不写入任何游戏状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更判定逻辑或阈值后须运行 L118SparseSafeOutlierDetectorTest 验证回归指标。

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.jfzr.world.stage.StageGraph;

public final class L118SparseSafeOutlierDetector {
  public record Config(
      L118HierarchicalBaselineBuilder.Config baselineConfig,
      double traversalSafetyFactor,
      double damageConservationFloor,
      double critCeilingTolerance,
      double dpsOutlierZThreshold,
      double fastClearZThreshold,
      double lowCastZThreshold,
      int minFisherRuns,
      double fisherPValueThreshold) {

    public Config {
      Objects.requireNonNull(baselineConfig, "baselineConfig");
      requireUnitInterval(traversalSafetyFactor, "traversalSafetyFactor");
      requireUnitInterval(damageConservationFloor, "damageConservationFloor");
      if (!Double.isFinite(critCeilingTolerance) || critCeilingTolerance < 1.0) {
        throw new IllegalArgumentException("critCeilingTolerance must be >= 1.0");
      }
      requirePositiveFinite(dpsOutlierZThreshold, "dpsOutlierZThreshold");
      requirePositiveFinite(fastClearZThreshold, "fastClearZThreshold");
      requirePositiveFinite(lowCastZThreshold, "lowCastZThreshold");
      if (minFisherRuns < 1) {
        throw new IllegalArgumentException("minFisherRuns must be >= 1");
      }
      if (!Double.isFinite(fisherPValueThreshold)
          || fisherPValueThreshold <= 0.0
          || fisherPValueThreshold >= 1.0) {
        throw new IllegalArgumentException("fisherPValueThreshold must be in (0, 1)");
      }
    }

    public static Config defaults() {
      return new Config(
          L118HierarchicalBaselineBuilder.Config.defaults(),
          0.92,
          0.95,
          1.05,
          4.0,
          2.5,
          1.8,
          2,
          1.0e-4);
    }

    public Config withBaselineConfig(L118HierarchicalBaselineBuilder.Config nextBaselineConfig) {
      return new Config(
          nextBaselineConfig,
          traversalSafetyFactor,
          damageConservationFloor,
          critCeilingTolerance,
          dpsOutlierZThreshold,
          fastClearZThreshold,
          lowCastZThreshold,
          minFisherRuns,
          fisherPValueThreshold);
    }

    private static void requireUnitInterval(double value, String field) {
      if (!Double.isFinite(value) || value <= 0.0 || value > 1.0) {
        throw new IllegalArgumentException(field + " must be in (0, 1]: " + value);
      }
    }

    private static void requirePositiveFinite(double value, String field) {
      if (!Double.isFinite(value) || value <= 0.0) {
        throw new IllegalArgumentException(field + " must be finite and > 0: " + value);
      }
    }
  }

  public record SparseSafeAuditReport(
      Map<L118StageClearSample_PR1487.BucketKey, L118BaselineTier.L118HierarchicalBaseline>
          hierarchicalBaselines,
      List<L118OutlierVerdict> verdicts,
      List<L118AccountAuditRow> accountAuditRows,
      List<L118StageClearSample_PR1487.BucketKey> insufficientBaselineBuckets,
      long scanElapsedNanos) {

    public SparseSafeAuditReport {
      Objects.requireNonNull(hierarchicalBaselines, "hierarchicalBaselines");
      Objects.requireNonNull(verdicts, "verdicts");
      Objects.requireNonNull(accountAuditRows, "accountAuditRows");
      Objects.requireNonNull(insufficientBaselineBuckets, "insufficientBaselineBuckets");
      hierarchicalBaselines =
          Collections.unmodifiableMap(new LinkedHashMap<>(hierarchicalBaselines));
      verdicts = List.copyOf(verdicts);
      accountAuditRows = List.copyOf(accountAuditRows);
      insufficientBaselineBuckets = List.copyOf(insufficientBaselineBuckets);
    }

    public double scanElapsedMs() {
      return scanElapsedNanos / 1_000_000.0;
    }

    public String formatAuditSummary(int maxRows) {
      StringBuilder sb = new StringBuilder();
      sb.append("Buckets=")
          .append(hierarchicalBaselines.size())
          .append(", InsufficientBaselineBuckets=")
          .append(insufficientBaselineBuckets.size())
          .append(", Verdicts=")
          .append(verdicts.size())
          .append(", Accounts=")
          .append(accountAuditRows.size())
          .append('\n');
      if (!insufficientBaselineBuckets.isEmpty()) {
        sb.append("[MANUAL_REVIEW_HINT] Low-confidence sparse buckets (hard-rules only): ")
            .append(insufficientBaselineBuckets.size())
            .append('\n');
      }
      int limit = Math.min(Math.max(0, maxRows), accountAuditRows.size());
      for (int i = 0; i < limit; i++) {
        L118AccountAuditRow row = accountAuditRows.get(i);
        sb.append(
            String.format(
                Locale.US,
                "%d | %d | %d | %d | %.2f(%d) | %.3e | %s | %s%n",
                row.accountId(),
                row.totalRuns(),
                row.flaggedRuns(),
                row.p01LowCastRuns(),
                row.fisherChiSquare(),
                row.fisherDegreesOfFreedom(),
                row.fisherCombinedPValue(),
                row.primarySuspectCategory(),
                row.evidenceSummary()));
      }
      return sb.toString();
    }
  }

  private final Config config;
  private final L118HierarchicalBaselineBuilder baselineBuilder;

  public L118SparseSafeOutlierDetector() {
    this(Config.defaults());
  }

  public L118SparseSafeOutlierDetector(Config config) {
    this.config = Objects.requireNonNull(config, "config");
    this.baselineBuilder = new L118HierarchicalBaselineBuilder(config.baselineConfig());
  }

  public Config config() {
    return config;
  }

  public SparseSafeAuditReport analyze(
      List<L118StageClearSample_PR1487> samples, Map<String, StageGraph> stageGraphs) {
    Objects.requireNonNull(samples, "samples");
    Map<String, StageGraph> safeGraphs = stageGraphs == null ? Map.of() : stageGraphs;
    long startNanos = System.nanoTime();
    if (samples.isEmpty()) {
      return new SparseSafeAuditReport(
          Map.of(), List.of(), List.of(), List.of(), System.nanoTime() - startNanos);
    }

    Map<L118StageClearSample_PR1487.BucketKey, L118BaselineTier.L118HierarchicalBaseline>
        baselines = baselineBuilder.buildBaselines(samples);
    List<L118StageClearSample_PR1487.BucketKey> insufficientBuckets =
        collectInsufficientBuckets(baselines);
    Map<String, Double> stageDistances = precomputeStageDistances(safeGraphs);
    List<L118OutlierVerdict> verdicts = evaluateSamples(samples, baselines, stageDistances);
    List<L118AccountAuditRow> accountRows = aggregateAccounts(verdicts);
    return new SparseSafeAuditReport(
        baselines, verdicts, accountRows, insufficientBuckets, System.nanoTime() - startNanos);
  }

  private static List<L118StageClearSample_PR1487.BucketKey> collectInsufficientBuckets(
      Map<L118StageClearSample_PR1487.BucketKey, L118BaselineTier.L118HierarchicalBaseline>
          baselines) {
    List<L118StageClearSample_PR1487.BucketKey> insufficient = new ArrayList<>();
    for (Map.Entry<
            L118StageClearSample_PR1487.BucketKey, L118BaselineTier.L118HierarchicalBaseline>
        entry : baselines.entrySet()) {
      if (entry.getValue().tier() == L118BaselineTier.INSUFFICIENT_BASELINE) {
        insufficient.add(entry.getKey());
      }
    }
    return insufficient;
  }

  private static Map<String, Double> precomputeStageDistances(Map<String, StageGraph> stageGraphs) {
    Map<String, Double> distances = new HashMap<>(stageGraphs.size() * 2);
    for (Map.Entry<String, StageGraph> entry : stageGraphs.entrySet()) {
      distances.put(
          entry.getKey(), L118StageTraversalBounds.shortestTraversalDistance(entry.getValue()));
    }
    return distances;
  }

  private List<L118OutlierVerdict> evaluateSamples(
      List<L118StageClearSample_PR1487> samples,
      Map<L118StageClearSample_PR1487.BucketKey, L118BaselineTier.L118HierarchicalBaseline>
          baselines,
      Map<String, Double> stageDistances) {
    List<L118OutlierVerdict> verdicts = new ArrayList<>(samples.size());
    for (L118StageClearSample_PR1487 sample : samples) {
      L118BaselineTier.L118HierarchicalBaseline hb = baselines.get(sample.bucketKey());
      double distance = stageDistances.getOrDefault(sample.stageId(), 0.0);
      verdicts.add(evaluateSingleSample(sample, hb, distance));
    }
    return verdicts;
  }

  private L118OutlierVerdict evaluateSingleSample(
      L118StageClearSample_PR1487 sample,
      L118BaselineTier.L118HierarchicalBaseline hierarchicalBaseline,
      double shortestDistance) {
    long minTraversalMs =
        L118StageTraversalBounds.minPhysicalTraversalMs(
            shortestDistance, sample.maxLegitimateMoveSpeed(), config.traversalSafetyFactor());
    double dmgToHp = sample.damageToHpRatio();
    double hitToCrit = sample.hitToCritCeilingRatio();
    EnumSet<L118OutlierVerdict.FlagReason> reasons =
        collectDeterministicReasons(sample.clearTimeMs(), minTraversalMs, dmgToHp, hitToCrit);

    if (hierarchicalBaseline == null || !hierarchicalBaseline.hasUsableBaseline()) {
      return new L118OutlierVerdict(
          sample.runId(),
          sample.accountId(),
          sample.bucketKey(),
          sample.clearTimeMs(),
          minTraversalMs,
          0.0,
          0.0,
          0.0,
          1.0,
          dmgToHp,
          hitToCrit,
          false,
          !reasons.isEmpty(),
          reasons);
    }

    return evaluateWithStatisticalBaseline(
        sample, hierarchicalBaseline.baseline(), minTraversalMs, dmgToHp, hitToCrit, reasons);
  }

  private L118OutlierVerdict evaluateWithStatisticalBaseline(
      L118StageClearSample_PR1487 sample,
      L118BucketBaseline baseline,
      long minTraversalMs,
      double dmgToHp,
      double hitToCrit,
      EnumSet<L118OutlierVerdict.FlagReason> reasons) {
    double zLogTime = baseline.modifiedZLogClearTime(sample.clearTimeMs());
    double zDps = baseline.modifiedZEffectiveDps(sample.effectiveDps());
    double zCasts = baseline.modifiedZSkillCasts(sample.skillCastCount());
    double zDmgPerCast = baseline.modifiedZDamagePerCast(sample.damagePerCast());
    double clearTimeP = L118ForensicsMath.standardNormalCdf(zLogTime);
    boolean inP01LowCast =
        baseline.isInP01SpeedZone(sample.clearTimeMs()) && zCasts <= -config.lowCastZThreshold();

    appendStatisticalReasons(reasons, zLogTime, zDps, zCasts, zDmgPerCast, inP01LowCast);
    return new L118OutlierVerdict(
        sample.runId(),
        sample.accountId(),
        sample.bucketKey(),
        sample.clearTimeMs(),
        minTraversalMs,
        zLogTime,
        zDps,
        zCasts,
        clearTimeP,
        dmgToHp,
        hitToCrit,
        inP01LowCast,
        !reasons.isEmpty(),
        reasons);
  }

  private EnumSet<L118OutlierVerdict.FlagReason> collectDeterministicReasons(
      long clearTimeMs, long minTraversalMs, double dmgToHp, double hitToCrit) {
    EnumSet<L118OutlierVerdict.FlagReason> reasons =
        EnumSet.noneOf(L118OutlierVerdict.FlagReason.class);
    if (minTraversalMs > 0L && clearTimeMs < minTraversalMs) {
      reasons.add(L118OutlierVerdict.FlagReason.PHYSICAL_TRAVERSAL_BREACH);
    }
    if (dmgToHp < config.damageConservationFloor()) {
      reasons.add(L118OutlierVerdict.FlagReason.DAMAGE_CONSERVATION_BREACH);
    }
    if (hitToCrit > config.critCeilingTolerance()) {
      reasons.add(L118OutlierVerdict.FlagReason.THEORETICAL_CRIT_CEILING_BREACH);
    }
    return reasons;
  }

  private void appendStatisticalReasons(
      EnumSet<L118OutlierVerdict.FlagReason> reasons,
      double zLogTime,
      double zDps,
      double zCasts,
      double zDmgPerCast,
      boolean inP01LowCast) {
    boolean dpsSpike =
        zDps >= config.dpsOutlierZThreshold() && zLogTime <= -config.fastClearZThreshold();
    boolean dmgPerCastSpike =
        zDmgPerCast >= config.dpsOutlierZThreshold()
            && zCasts <= -config.lowCastZThreshold()
            && zLogTime <= -1.5;
    if (dpsSpike || dmgPerCastSpike) {
      reasons.add(L118OutlierVerdict.FlagReason.ROBUST_DPS_OUTLIER);
    }
    if (inP01LowCast) {
      reasons.add(L118OutlierVerdict.FlagReason.ROBUST_CLEAR_TIME_P01_LOW_CASTS);
    }
  }

  private List<L118AccountAuditRow> aggregateAccounts(List<L118OutlierVerdict> verdicts) {
    Map<Long, List<L118OutlierVerdict>> byAccount = new HashMap<>();
    for (L118OutlierVerdict verdict : verdicts) {
      byAccount.computeIfAbsent(verdict.accountId(), ignored -> new ArrayList<>()).add(verdict);
    }
    List<L118AccountAuditRow> rows = new ArrayList<>(byAccount.size());
    for (Map.Entry<Long, List<L118OutlierVerdict>> entry : byAccount.entrySet()) {
      rows.add(buildAccountRow(entry.getKey(), entry.getValue()));
    }
    rows.sort(
        Comparator.comparing(L118AccountAuditRow::accountFlagged)
            .reversed()
            .thenComparingDouble(L118AccountAuditRow::fisherCombinedPValue)
            .thenComparing(
                Comparator.comparingInt(L118AccountAuditRow::flaggedRuns).reversed())
            .thenComparingLong(L118AccountAuditRow::accountId));
    return rows;
  }

  private L118AccountAuditRow buildAccountRow(
      long accountId, List<L118OutlierVerdict> accountVerdicts) {
    int total = accountVerdicts.size();
    int flaggedCount = 0;
    int p01LowCastCount = 0;
    double[] fisherPValues = new double[total];
    EnumSet<L118OutlierVerdict.FlagReason> triggered =
        EnumSet.noneOf(L118OutlierVerdict.FlagReason.class);
    for (L118OutlierVerdict v : accountVerdicts) {
      if (v.flagged()) {
        flaggedCount++;
        triggered.addAll(v.reasons());
      }
      if (v.inP01LowCastZone()) {
        fisherPValues[p01LowCastCount++] = v.clearTimePValue();
      }
    }
    double chi2 = L118ForensicsMath.fisherStatistic(fisherPValues, p01LowCastCount);
    int df = 2 * p01LowCastCount;
    double combinedP = L118ForensicsMath.chiSquareUpperTailEvenDf(chi2, p01LowCastCount);
    boolean fisherTriggered =
        p01LowCastCount >= config.minFisherRuns() && combinedP <= config.fisherPValueThreshold();
    boolean accountFlagged = flaggedCount > 0 || fisherTriggered;
    String category = classifySuspectCategory(triggered, fisherTriggered);
    String summary = buildEvidenceSummary(total, flaggedCount, p01LowCastCount, combinedP, triggered);
    return new L118AccountAuditRow(
        accountId,
        total,
        flaggedCount,
        p01LowCastCount,
        chi2,
        df,
        combinedP,
        triggered,
        accountFlagged,
        category,
        summary);
  }

  private static String classifySuspectCategory(
      Set<L118OutlierVerdict.FlagReason> reasons, boolean fisherTriggered) {
    if (reasons.isEmpty() && !fisherTriggered) {
      return "CLEAN";
    }
    if (reasons.contains(L118OutlierVerdict.FlagReason.PHYSICAL_TRAVERSAL_BREACH)) {
      return "CROSS_ROOM_SKIP";
    }
    boolean conservation =
        reasons.contains(L118OutlierVerdict.FlagReason.DAMAGE_CONSERVATION_BREACH);
    boolean critBreach =
        reasons.contains(L118OutlierVerdict.FlagReason.THEORETICAL_CRIT_CEILING_BREACH);
    boolean p01LowCast =
        reasons.contains(L118OutlierVerdict.FlagReason.ROBUST_CLEAR_TIME_P01_LOW_CASTS);
    if (conservation && (critBreach || p01LowCast)) {
      return "NO_CD_INSTANT_KILL";
    }
    boolean dpsOutlier = reasons.contains(L118OutlierVerdict.FlagReason.ROBUST_DPS_OUTLIER);
    if (critBreach || dpsOutlier || p01LowCast || fisherTriggered) {
      return "DAMAGE_MULTIPLIER";
    }
    return "DAMAGE_CONSERVATION_ANOMALY";
  }

  private static String buildEvidenceSummary(
      int total,
      int flagged,
      int p01LowCast,
      double combinedP,
      Set<L118OutlierVerdict.FlagReason> reasons) {
    if (reasons.isEmpty() && p01LowCast == 0) {
      return "No anomalies across " + total + " runs";
    }
    return String.format(
        Locale.US,
        "flagged=%d/%d, p01LowCast=%d, fisherP=%.2e, reasons=%s",
        flagged,
        total,
        p01LowCast,
        combinedP,
        reasons);
  }
}

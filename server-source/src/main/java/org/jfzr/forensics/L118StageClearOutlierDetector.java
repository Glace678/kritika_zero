// 【模块职责】只读分层稳健统计学副本通关取证引擎，联合分桶 MAD/对数正态、物理跑图、伤害守恒与 Fisher 合并 p-value。
// 【上游入口与下游输出】接收只读通关样本集与 StageGraph 映射，输出不可变 AuditReport（分桶基线、单局判定与账号证据表）。
// 【线程模型与不变量】无状态线程安全引擎；不修改任何存量排行榜、角色数据或数据库状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整检测阈值后必须运行 L118StageClearOutlierDetectorTest_PR1487 验证召回率、误报率与耗时。

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.Arrays;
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

public final class L118StageClearOutlierDetector {
  public record Config(
      double minMadLogClearTime,
      double minMadEffectiveDps,
      double minMadSkillCasts,
      double traversalSafetyFactor,
      double damageConservationFloor,
      double critCeilingTolerance,
      double dpsOutlierZThreshold,
      double fastClearZThreshold,
      double lowCastZThreshold,
      int minFisherRuns,
      double fisherPValueThreshold) {

    public Config {
      requirePositive(minMadLogClearTime, "minMadLogClearTime");
      requirePositive(minMadEffectiveDps, "minMadEffectiveDps");
      requirePositive(minMadSkillCasts, "minMadSkillCasts");
      if (!Double.isFinite(traversalSafetyFactor)
          || traversalSafetyFactor <= 0.0
          || traversalSafetyFactor > 1.0) {
        throw new IllegalArgumentException("traversalSafetyFactor must be in (0, 1]");
      }
      if (!Double.isFinite(damageConservationFloor)
          || damageConservationFloor <= 0.0
          || damageConservationFloor > 1.0) {
        throw new IllegalArgumentException("damageConservationFloor must be in (0, 1]");
      }
      if (!Double.isFinite(critCeilingTolerance) || critCeilingTolerance < 1.0) {
        throw new IllegalArgumentException("critCeilingTolerance must be >= 1.0");
      }
      requirePositive(dpsOutlierZThreshold, "dpsOutlierZThreshold");
      requirePositive(fastClearZThreshold, "fastClearZThreshold");
      requirePositive(lowCastZThreshold, "lowCastZThreshold");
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
      return new Config(0.03, 1.0, 0.5, 0.92, 0.95, 1.05, 4.0, 2.5, 1.8, 2, 1.0e-4);
    }

    private static void requirePositive(double value, String field) {
      if (!Double.isFinite(value) || value <= 0.0) {
        throw new IllegalArgumentException(field + " must be finite and > 0: " + value);
      }
    }
  }

  public record AuditReport(
      Map<L118StageClearSample_PR1487.BucketKey, L118BucketBaseline> baselines,
      List<L118OutlierVerdict> verdicts,
      List<L118AccountAuditRow> accountAuditRows,
      long scanElapsedNanos) {

    public AuditReport {
      baselines = Collections.unmodifiableMap(new LinkedHashMap<>(baselines));
      verdicts = List.copyOf(verdicts);
      accountAuditRows = List.copyOf(accountAuditRows);
    }

    public double scanElapsedMs() {
      return scanElapsedNanos / 1_000_000.0;
    }

    public String formatEvidenceTable(int maxRows) {
      StringBuilder sb = new StringBuilder();
      sb.append("AccountID | Runs | Flagged | P0.1+LowCast | FisherChi2(df) | FisherP | Category | Evidence\n");
      sb.append("----------|------|---------|--------------|----------------|---------|----------|---------\n");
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

  public L118StageClearOutlierDetector() {
    this(Config.defaults());
  }

  public L118StageClearOutlierDetector(Config config) {
    this.config = Objects.requireNonNull(config, "config");
  }

  public Config config() {
    return config;
  }

  public AuditReport analyze(
      List<L118StageClearSample_PR1487> samples, Map<String, StageGraph> stageGraphs) {
    Objects.requireNonNull(samples, "samples");
    Map<String, StageGraph> safeGraphs = stageGraphs == null ? Map.of() : stageGraphs;
    long startNanos = System.nanoTime();
    if (samples.isEmpty()) {
      return new AuditReport(Map.of(), List.of(), List.of(), System.nanoTime() - startNanos);
    }
    Map<L118StageClearSample_PR1487.BucketKey, List<L118StageClearSample_PR1487>> buckets = groupByBucket(samples);
    Map<L118StageClearSample_PR1487.BucketKey, L118BucketBaseline> baselines = computeBaselines(buckets);
    Map<String, Double> stageDistances = precomputeStageDistances(safeGraphs);
    List<L118OutlierVerdict> verdicts = evaluateSamples(samples, baselines, stageDistances);
    List<L118AccountAuditRow> accountRows = aggregateAccounts(verdicts);
    return new AuditReport(baselines, verdicts, accountRows, System.nanoTime() - startNanos);
  }

  private Map<L118StageClearSample_PR1487.BucketKey, List<L118StageClearSample_PR1487>> groupByBucket(
      List<L118StageClearSample_PR1487> samples) {
    Map<L118StageClearSample_PR1487.BucketKey, List<L118StageClearSample_PR1487>> grouped = new LinkedHashMap<>();
    for (L118StageClearSample_PR1487 sample : samples) {
      Objects.requireNonNull(sample, "sample element must not be null");
      grouped.computeIfAbsent(sample.bucketKey(), ignored -> new ArrayList<>()).add(sample);
    }
    return grouped;
  }

  private Map<L118StageClearSample_PR1487.BucketKey, L118BucketBaseline> computeBaselines(
      Map<L118StageClearSample_PR1487.BucketKey, List<L118StageClearSample_PR1487>> buckets) {
    Map<L118StageClearSample_PR1487.BucketKey, L118BucketBaseline> baselines =
        new LinkedHashMap<>(buckets.size() * 2);
    for (Map.Entry<L118StageClearSample_PR1487.BucketKey, List<L118StageClearSample_PR1487>> entry :
        buckets.entrySet()) {
      baselines.put(entry.getKey(), computeSingleBaseline(entry.getKey(), entry.getValue()));
    }
    return baselines;
  }

  private L118BucketBaseline computeSingleBaseline(
      L118StageClearSample_PR1487.BucketKey key, List<L118StageClearSample_PR1487> bucketSamples) {
    int n = bucketSamples.size();
    double[] logTimes = new double[n];
    double[] dpsValues = new double[n];
    double[] castCounts = new double[n];
    double[] dmgPerCast = new double[n];
    for (int i = 0; i < n; i++) {
      L118StageClearSample_PR1487 s = bucketSamples.get(i);
      logTimes[i] = s.logClearTime();
      dpsValues[i] = s.effectiveDps();
      castCounts[i] = s.skillCastCount();
      dmgPerCast[i] = s.damagePerCast();
    }
    Arrays.sort(logTimes);
    Arrays.sort(dpsValues);
    Arrays.sort(castCounts);
    Arrays.sort(dmgPerCast);

    double medLogTime = L118ForensicsMath.medianOfSorted(logTimes);
    double madLogTime =
        L118ForensicsMath.scaledMad(logTimes, medLogTime, config.minMadLogClearTime());
    double p01Ms = Math.exp(medLogTime - L118ForensicsMath.NORMAL_P01_Z * madLogTime);
    double medDps = L118ForensicsMath.medianOfSorted(dpsValues);
    double madDps = L118ForensicsMath.scaledMad(dpsValues, medDps, config.minMadEffectiveDps());
    double medCasts = L118ForensicsMath.medianOfSorted(castCounts);
    double madCasts = L118ForensicsMath.scaledMad(castCounts, medCasts, config.minMadSkillCasts());
    double medDmgPerCast = L118ForensicsMath.medianOfSorted(dmgPerCast);
    double madDmgPerCast =
        L118ForensicsMath.scaledMad(dmgPerCast, medDmgPerCast, config.minMadEffectiveDps());

    return new L118BucketBaseline(
        key,
        n,
        medLogTime,
        madLogTime,
        p01Ms,
        medDps,
        madDps,
        medCasts,
        madCasts,
        medDmgPerCast,
        madDmgPerCast);
  }

  private Map<String, Double> precomputeStageDistances(Map<String, StageGraph> stageGraphs) {
    Map<String, Double> distances = new HashMap<>(stageGraphs.size() * 2);
    for (Map.Entry<String, StageGraph> entry : stageGraphs.entrySet()) {
      distances.put(
          entry.getKey(), L118StageTraversalBounds.shortestTraversalDistance(entry.getValue()));
    }
    return distances;
  }

  private List<L118OutlierVerdict> evaluateSamples(
      List<L118StageClearSample_PR1487> samples,
      Map<L118StageClearSample_PR1487.BucketKey, L118BucketBaseline> baselines,
      Map<String, Double> stageDistances) {
    List<L118OutlierVerdict> verdicts = new ArrayList<>(samples.size());
    for (L118StageClearSample_PR1487 sample : samples) {
      L118BucketBaseline baseline = baselines.get(sample.bucketKey());
      double distance = stageDistances.getOrDefault(sample.stageId(), 0.0);
      verdicts.add(evaluateSingleSample(sample, baseline, distance));
    }
    return verdicts;
  }

  private L118OutlierVerdict evaluateSingleSample(
      L118StageClearSample_PR1487 sample, L118BucketBaseline baseline, double shortestDistance) {
    long minTraversalMs =
        L118StageTraversalBounds.minPhysicalTraversalMs(
            shortestDistance, sample.maxLegitimateMoveSpeed(), config.traversalSafetyFactor());
    double zLogTime = baseline.modifiedZLogClearTime(sample.clearTimeMs());
    double zDps = baseline.modifiedZEffectiveDps(sample.effectiveDps());
    double zCasts = baseline.modifiedZSkillCasts(sample.skillCastCount());
    double zDmgPerCast = baseline.modifiedZDamagePerCast(sample.damagePerCast());
    double clearTimeP = L118ForensicsMath.standardNormalCdf(zLogTime);
    double dmgToHp = sample.damageToHpRatio();
    double hitToCrit = sample.hitToCritCeilingRatio();
    boolean inP01LowCast =
        baseline.isInP01SpeedZone(sample.clearTimeMs()) && zCasts <= -config.lowCastZThreshold();

    EnumSet<L118OutlierVerdict.FlagReason> reasons =
        collectReasons(
            sample.clearTimeMs(),
            minTraversalMs,
            dmgToHp,
            hitToCrit,
            zLogTime,
            zDps,
            zCasts,
            zDmgPerCast,
            inP01LowCast);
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

  private EnumSet<L118OutlierVerdict.FlagReason> collectReasons(
      long clearTimeMs,
      long minTraversalMs,
      double dmgToHp,
      double hitToCrit,
      double zLogTime,
      double zDps,
      double zCasts,
      double zDmgPerCast,
      boolean inP01LowCast) {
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
    return reasons;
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
    boolean traversal = reasons.contains(L118OutlierVerdict.FlagReason.PHYSICAL_TRAVERSAL_BREACH);
    boolean conservation =
        reasons.contains(L118OutlierVerdict.FlagReason.DAMAGE_CONSERVATION_BREACH);
    boolean critBreach =
        reasons.contains(L118OutlierVerdict.FlagReason.THEORETICAL_CRIT_CEILING_BREACH);
    boolean dpsOutlier = reasons.contains(L118OutlierVerdict.FlagReason.ROBUST_DPS_OUTLIER);
    boolean p01LowCast =
        reasons.contains(L118OutlierVerdict.FlagReason.ROBUST_CLEAR_TIME_P01_LOW_CASTS);
    if (traversal) {
      return "CROSS_ROOM_SKIP";
    }
    if (conservation && (critBreach || p01LowCast)) {
      return "NO_CD_INSTANT_KILL";
    }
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

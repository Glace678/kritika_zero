// 【模块职责】为 L118UnifiedForensicsPipeline 提供经验十分位分桶、稳健统计基线与账号级 Fisher 聚合辅助算法。
// 【上游入口与下游输出】仅由同包 L118UnifiedForensicsPipeline 调用；输出 BucketKey 数组、UnifiedBucketBaseline 映射与 AccountEvidenceRow 列表。
// 【线程模型与不变量】纯无状态静态方法，线程安全；绝不伪造缺失 combatPower 或伪 DPS，保证所有尺度 MAD 施加正地板。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持单函数 <= 50 行与嵌套 <= 3 层；变更后跑 L118UnifiedForensicsPipelineTest 验证。

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.jfzr.forensics.L118StageTransitPhysicsBound.ClearSample;
import org.jfzr.forensics.L118StageTransitPhysicsBound.PhysicsBound;
import org.jfzr.forensics.L118UnifiedAuditReport.AccountEvidenceRow;
import org.jfzr.forensics.L118UnifiedAuditReport.BucketKey;
import org.jfzr.forensics.L118UnifiedAuditReport.RobustMetricBaseline;
import org.jfzr.forensics.L118UnifiedAuditReport.SampleVerdict;
import org.jfzr.forensics.L118UnifiedAuditReport.SignalReason;
import org.jfzr.forensics.L118UnifiedAuditReport.UnifiedBucketBaseline;
import org.jfzr.forensics.L118UnifiedAuditReport.VerdictSeverity;
import org.jfzr.forensics.L118UnifiedForensicsPipeline.Config;

final class L118UnifiedForensicsSupport {

  private record DimensionKey(String stageId, String difficulty, int classType) {}

  private L118UnifiedForensicsSupport() {}

  static BucketKey[] assignBucketKeys(List<L118StageClearSample> samples) {
    Map<DimensionKey, List<Integer>> powerGroups = new HashMap<>();
    int size = samples.size();
    BucketKey[] keys = new BucketKey[size];
    for (int i = 0; i < size; i++) {
      L118StageClearSample sample = Objects.requireNonNull(samples.get(i), "sample element");
      if (sample.combatPower().isEmpty()) {
        keys[i] =
            new BucketKey(
                sample.stageId(),
                sample.difficulty(),
                sample.classType(),
                L118UnifiedAuditReport.UNBUCKETED_LEGACY_DECILE);
      } else {
        DimensionKey dim =
            new DimensionKey(sample.stageId(), sample.difficulty(), sample.classType());
        powerGroups.computeIfAbsent(dim, ignored -> new ArrayList<>()).add(i);
      }
    }
    for (Map.Entry<DimensionKey, List<Integer>> entry : powerGroups.entrySet()) {
      assignEmpiricalDeciles(entry.getKey(), entry.getValue(), samples, keys);
    }
    return keys;
  }

  private static void assignEmpiricalDeciles(
      DimensionKey dim,
      List<Integer> indices,
      List<L118StageClearSample> samples,
      BucketKey[] keys) {
    int n = indices.size();
    long[] sortedPowers = new long[n];
    for (int i = 0; i < n; i++) {
      sortedPowers[i] = samples.get(indices.get(i)).combatPower().getAsLong();
    }
    Arrays.sort(sortedPowers);
    for (int idx : indices) {
      long cp = samples.get(idx).combatPower().getAsLong();
      int decile = empiricalDecile(sortedPowers, cp);
      keys[idx] = new BucketKey(dim.stageId(), dim.difficulty(), dim.classType(), decile);
    }
  }

  private static int empiricalDecile(long[] sorted, long value) {
    int n = sorted.length;
    int low = lowerBound(sorted, value);
    int high = upperBound(sorted, value);
    double midRank = low + 0.5 * (high - low - 1);
    int decile = (int) Math.floor((midRank * 10.0) / n) + 1;
    return Math.max(1, Math.min(10, decile));
  }

  private static int lowerBound(long[] sorted, long target) {
    int lo = 0;
    int hi = sorted.length;
    while (lo < hi) {
      int mid = (lo + hi) >>> 1;
      if (sorted[mid] < target) {
        lo = mid + 1;
      } else {
        hi = mid;
      }
    }
    return lo;
  }

  private static int upperBound(long[] sorted, long target) {
    int lo = 0;
    int hi = sorted.length;
    while (lo < hi) {
      int mid = (lo + hi) >>> 1;
      if (sorted[mid] <= target) {
        lo = mid + 1;
      } else {
        hi = mid;
      }
    }
    return lo;
  }

  static Map<BucketKey, UnifiedBucketBaseline> computeBaselines(
      List<L118StageClearSample> samples, BucketKey[] bucketKeys, Config config) {
    Map<BucketKey, List<L118StageClearSample>> grouped = new LinkedHashMap<>();
    for (int i = 0; i < samples.size(); i++) {
      grouped.computeIfAbsent(bucketKeys[i], ignored -> new ArrayList<>()).add(samples.get(i));
    }
    Map<BucketKey, UnifiedBucketBaseline> baselines = new LinkedHashMap<>(grouped.size() * 2);
    for (Map.Entry<BucketKey, List<L118StageClearSample>> entry : grouped.entrySet()) {
      baselines.put(
          entry.getKey(), computeSingleBaseline(entry.getKey(), entry.getValue(), config));
    }
    return baselines;
  }

  private static UnifiedBucketBaseline computeSingleBaseline(
      BucketKey key, List<L118StageClearSample> bucketSamples, Config config) {
    int n = bucketSamples.size();
    double[] logTimes = new double[n];
    double[] dpsBuf = new double[n];
    double[] castBuf = new double[n];
    double[] dpcBuf = new double[n];
    int[] counts = collectBucketMetricArrays(bucketSamples, logTimes, dpsBuf, castBuf, dpcBuf);
    Arrays.sort(logTimes);
    double medLog = L118ForensicsMath.medianOfSorted(logTimes);
    double madLog = L118ForensicsMath.scaledMad(logTimes, medLog, config.minMadLogClearTime());
    double p01Ms = Math.exp(medLog - L118ForensicsMath.NORMAL_P01_Z * madLog);
    return new UnifiedBucketBaseline(
        key,
        n,
        counts[3],
        n - counts[3],
        medLog,
        madLog,
        p01Ms,
        buildOptionalBaseline(dpsBuf, counts[0], config.minMadEffectiveDps()),
        buildOptionalBaseline(castBuf, counts[1], config.minMadSkillCasts()),
        buildOptionalBaseline(dpcBuf, counts[2], config.minMadEffectiveDps()));
  }

  private static int[] collectBucketMetricArrays(
      List<L118StageClearSample> bucketSamples,
      double[] logTimes,
      double[] dpsBuf,
      double[] castBuf,
      double[] dpcBuf) {
    int dpsCount = 0;
    int castCount = 0;
    int dpcCount = 0;
    int fullCount = 0;
    for (int i = 0; i < bucketSamples.size(); i++) {
      L118StageClearSample s = bucketSamples.get(i);
      logTimes[i] = Math.log(s.clearTimeMs());
      if (s.isFullTelemetry()) {
        fullCount++;
      }
      if (s.totalDamage().isPresent()) {
        dpsBuf[dpsCount++] = s.effectiveDps().getAsDouble();
      }
      if (s.skillCastCount().isPresent()) {
        int casts = s.skillCastCount().getAsInt();
        castBuf[castCount++] = casts;
        if (s.totalDamage().isPresent() && casts > 0) {
          dpcBuf[dpcCount++] = s.totalDamage().getAsLong() / (double) casts;
        }
      }
    }
    return new int[] {dpsCount, castCount, dpcCount, fullCount};
  }

  private static RobustMetricBaseline buildOptionalBaseline(
      double[] buffer, int count, double minScaleFloor) {
    if (count == 0) {
      return null;
    }
    double[] slice = Arrays.copyOf(buffer, count);
    Arrays.sort(slice);
    double med = L118ForensicsMath.medianOfSorted(slice);
    double mad = L118ForensicsMath.scaledMad(slice, med, minScaleFloor);
    return new RobustMetricBaseline(med, mad, count);
  }

  static List<AccountEvidenceRow> aggregateAccounts(List<SampleVerdict> verdicts, Config config) {
    Map<Long, List<SampleVerdict>> byAccount = new HashMap<>();
    for (SampleVerdict verdict : verdicts) {
      byAccount.computeIfAbsent(verdict.accountId(), ignored -> new ArrayList<>()).add(verdict);
    }
    List<AccountEvidenceRow> rows = new ArrayList<>(byAccount.size());
    for (Map.Entry<Long, List<SampleVerdict>> entry : byAccount.entrySet()) {
      rows.add(buildAccountRow(entry.getKey(), entry.getValue(), config));
    }
    rows.sort(
        Comparator.comparing(AccountEvidenceRow::accountFlagged)
            .reversed()
            .thenComparing(
                Comparator.comparingInt(AccountEvidenceRow::hardViolationRuns).reversed())
            .thenComparingDouble(AccountEvidenceRow::fisherCombinedPValue)
            .thenComparing(Comparator.comparingInt(AccountEvidenceRow::flaggedRuns).reversed())
            .thenComparingLong(AccountEvidenceRow::accountId));
    return rows;
  }

  private static AccountEvidenceRow buildAccountRow(
      long accountId, List<SampleVerdict> accountVerdicts, Config config) {
    int total = accountVerdicts.size();
    int hardRuns = 0;
    int softOnlyRuns = 0;
    int p01LowCastCount = 0;
    int fisherCount = 0;
    double[] fisherPValues = new double[total];
    EnumSet<SignalReason> triggered = EnumSet.noneOf(SignalReason.class);
    for (SampleVerdict v : accountVerdicts) {
      if (v.hardViolation()) {
        hardRuns++;
        triggered.addAll(v.reasons());
      } else if (v.softAnomaly()) {
        softOnlyRuns++;
        triggered.addAll(v.reasons());
      }
      if (v.inP01LowCastZone()) {
        p01LowCastCount++;
        fisherPValues[fisherCount++] = v.clearTimePValue();
      } else if (v.reasons().contains(SignalReason.STAT_P01_CLEAR_TIME_ONLY)) {
        fisherPValues[fisherCount++] = v.clearTimePValue();
      }
    }
    double chi2 = L118ForensicsMath.fisherStatistic(fisherPValues, fisherCount);
    double combinedP = L118ForensicsMath.chiSquareUpperTailEvenDf(chi2, fisherCount);
    boolean fisherTriggered =
        fisherCount >= config.minFisherRuns() && combinedP <= config.fisherPValueThreshold();
    boolean accountFlagged =
        hardRuns > 0 || softOnlyRuns >= config.minSoftRunsForAccountFlag() || fisherTriggered;
    VerdictSeverity severity = resolveAccountSeverity(hardRuns, accountFlagged);
    String category = classifyAccountCategory(triggered, accountFlagged, fisherTriggered);
    String summary =
        buildEvidenceSummary(total, hardRuns, softOnlyRuns, p01LowCastCount, combinedP, triggered);
    return new AccountEvidenceRow(
        accountId, total, hardRuns, softOnlyRuns, hardRuns + softOnlyRuns, p01LowCastCount,
        chi2, 2 * fisherCount, combinedP, fisherTriggered, accountFlagged,
        severity, triggered, category, summary);
  }

  private static VerdictSeverity resolveAccountSeverity(int hardRuns, boolean accountFlagged) {
    if (hardRuns > 0) {
      return VerdictSeverity.HARD_VIOLATION;
    }
    if (accountFlagged) {
      return VerdictSeverity.SOFT_SIGNAL;
    }
    return VerdictSeverity.CLEAN;
  }

  private static String classifyAccountCategory(
      Set<SignalReason> reasons, boolean accountFlagged, boolean fisherTriggered) {
    if (!accountFlagged) {
      return "CLEAN";
    }
    if (reasons.contains(SignalReason.PHYSICS_CLEAR_TIME_BREACH)
        || reasons.contains(SignalReason.PHYSICS_SECTOR_HOPS_BREACH)
        || reasons.contains(SignalReason.PHYSICS_MANDATORY_SECTOR_MISSING)
        || reasons.contains(SignalReason.PHYSICS_SEGMENT_TRANSIT_BREACH)) {
      return "CROSS_ROOM_SKIP";
    }
    boolean underDmg =
        reasons.contains(SignalReason.DAMAGE_UNDER_CONSERVATION_HARD)
            || reasons.contains(SignalReason.DAMAGE_UNDER_CONSERVATION_SOFT);
    boolean critBreach =
        reasons.contains(SignalReason.CRIT_CEILING_HARD_BREACH)
            || reasons.contains(SignalReason.CRIT_CEILING_SOFT_BREACH);
    if (underDmg && (critBreach || reasons.contains(SignalReason.STAT_P01_LOW_CASTS))) {
      return "NO_CD_INSTANT_KILL";
    }
    if (critBreach
        || reasons.contains(SignalReason.STAT_ROBUST_DPS_OUTLIER)
        || reasons.contains(SignalReason.STAT_P01_LOW_CASTS)
        || fisherTriggered) {
      return "DAMAGE_MULTIPLIER";
    }
    return "DAMAGE_CONSERVATION_ANOMALY";
  }

  private static String buildEvidenceSummary(
      int total,
      int hardRuns,
      int softRuns,
      int p01LowCast,
      double combinedP,
      Set<SignalReason> reasons) {
    if (reasons.isEmpty()) {
      return "No anomalies across " + total + " runs";
    }
    return String.format(
        Locale.US,
        "hard=%d, soft=%d, total=%d, p01LowCast=%d, fisherP=%.2e, reasons=%s",
        hardRuns,
        softRuns,
        total,
        p01LowCast,
        combinedP,
        reasons);
  }

  static ClearSample toPhysicsClearSample(L118StageClearSample sample, PhysicsBound bound) {
    if (sample.sectorTransitTimes().isEmpty()) {
      return new ClearSample(sample.stageId(), sample.clearTimeMs(), -1, Map.of());
    }
    List<Long> rawTimes = sample.sectorTransitTimes().get();
    if (!bound.available() || bound.shortestSectorPath().size() < 2) {
      return new ClearSample(sample.stageId(), sample.clearTimeMs(), rawTimes.size(), Map.of());
    }
    List<String> path = bound.shortestSectorPath();
    int intermediateCount = Math.max(0, path.size() - 2);
    int rawSize = rawTimes.size();
    int offset = rawSize == path.size() ? 1 : 0;
    int limit = Math.min(rawSize - offset, intermediateCount);
    Map<String, Long> mapped = buildSectorTransitMap(path, rawTimes, offset, limit);
    int reportedHops = resolveReportedHops(path.size(), intermediateCount, rawSize);
    return new ClearSample(sample.stageId(), sample.clearTimeMs(), reportedHops, mapped);
  }

  private static Map<String, Long> buildSectorTransitMap(
      List<String> path, List<Long> rawTimes, int offset, int limit) {
    if (limit <= 0) {
      return Map.of();
    }
    if (limit == 1) {
      return Map.of(path.get(1), rawTimes.get(offset));
    }
    if (limit == 2) {
      return Map.of(path.get(1), rawTimes.get(offset), path.get(2), rawTimes.get(offset + 1));
    }
    if (limit == 3) {
      return Map.of(
          path.get(1), rawTimes.get(offset),
          path.get(2), rawTimes.get(offset + 1),
          path.get(3), rawTimes.get(offset + 2));
    }
    Map<String, Long> mapped = new LinkedHashMap<>(limit * 2);
    for (int i = 0; i < limit; i++) {
      mapped.put(path.get(i + 1), rawTimes.get(offset + i));
    }
    return mapped;
  }

  private static int resolveReportedHops(int pathSize, int intermediateCount, int rawSize) {
    if (rawSize == pathSize) {
      return pathSize - 1;
    }
    if (rawSize == intermediateCount && intermediateCount > 0) {
      return intermediateCount + 1;
    }
    return rawSize;
  }
}

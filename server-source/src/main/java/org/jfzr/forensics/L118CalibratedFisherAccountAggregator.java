// 【模块职责】提供二项多重检验与连续游程双轨校准的只读账号级 Fisher 统计聚合器。
// 【上游入口与下游输出】消费 L118StageClearOutlierDetector 产出的有序单局判定或样本集，输出校准后的不可变账号审计行与 AuditReport。
// 【线程模型与不变量】无状态线程安全；硬违规单局直通、软统计双轨门控，不修改任何存量状态、数据库或排行榜。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整校准阈值或双轨聚合逻辑后须运行 L118CalibratedFisherAccountAggregatorTest 全量验证。

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.jfzr.world.stage.StageGraph;

public final class L118CalibratedFisherAccountAggregator {
  private static final int TWO_TRACK_FISHER_K = 2;
  private static final int TWO_TRACK_FISHER_DF = 4;

  public record Config(
      double truncationTau,
      double nullHitProbabilityUpperBound,
      int minGlobalHits,
      int minConsecutiveRuns,
      double calibratedAlpha) {

    public Config {
      if (!Double.isFinite(truncationTau) || truncationTau <= 0.0 || truncationTau > 1.0) {
        throw new IllegalArgumentException("truncationTau must be in (0, 1]: " + truncationTau);
      }
      if (!Double.isFinite(nullHitProbabilityUpperBound)
          || nullHitProbabilityUpperBound <= 0.0
          || nullHitProbabilityUpperBound >= 1.0) {
        throw new IllegalArgumentException(
            "nullHitProbabilityUpperBound must be in (0, 1): " + nullHitProbabilityUpperBound);
      }
      if (minGlobalHits < 1) {
        throw new IllegalArgumentException("minGlobalHits must be >= 1: " + minGlobalHits);
      }
      if (minConsecutiveRuns < 1) {
        throw new IllegalArgumentException(
            "minConsecutiveRuns must be >= 1: " + minConsecutiveRuns);
      }
      if (!Double.isFinite(calibratedAlpha) || calibratedAlpha <= 0.0 || calibratedAlpha >= 1.0) {
        throw new IllegalArgumentException("calibratedAlpha must be in (0, 1): " + calibratedAlpha);
      }
    }

    public static Config defaults() {
      return new Config(0.001, 0.001, 2, 2, 1.0e-4);
    }
  }

  private record AccountStats(
      int totalRuns,
      int flaggedRuns,
      int p01LowCastRuns,
      int maxStreak,
      double globalCondChi2,
      double bestStreakCondChi2,
      boolean hardBreach,
      EnumSet<L118OutlierVerdict.FlagReason> triggeredReasons) {}

  private record TrackEvaluation(
      boolean qualified, double jointChi2, double jointPValue, boolean triggered) {
    private static final TrackEvaluation UNQUALIFIED =
        new TrackEvaluation(false, 0.0, 1.0, false);
  }

  private final Config config;

  public L118CalibratedFisherAccountAggregator() {
    this(Config.defaults());
  }

  public L118CalibratedFisherAccountAggregator(Config config) {
    this.config = Objects.requireNonNull(config, "config");
  }

  public Config config() {
    return config;
  }

  public List<L118AccountAuditRow> aggregate(List<L118OutlierVerdict> orderedVerdicts) {
    Objects.requireNonNull(orderedVerdicts, "orderedVerdicts");
    if (orderedVerdicts.isEmpty()) {
      return List.of();
    }
    Map<Long, List<L118OutlierVerdict>> byAccount = groupByAccountPreservingOrder(orderedVerdicts);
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
    return List.copyOf(rows);
  }

  public L118StageClearOutlierDetector.AuditReport analyze(
      List<L118StageClearSample_PR1487> samples, Map<String, StageGraph> stageGraphs) {
    return analyze(new L118StageClearOutlierDetector(), samples, stageGraphs);
  }

  public L118StageClearOutlierDetector.AuditReport analyze(
      L118StageClearOutlierDetector detector,
      List<L118StageClearSample_PR1487> samples,
      Map<String, StageGraph> stageGraphs) {
    Objects.requireNonNull(detector, "detector");
    long startNanos = System.nanoTime();
    L118StageClearOutlierDetector.AuditReport raw = detector.analyze(samples, stageGraphs);
    List<L118AccountAuditRow> calibratedRows = aggregate(raw.verdicts());
    return new L118StageClearOutlierDetector.AuditReport(
        raw.baselines(), raw.verdicts(), calibratedRows, System.nanoTime() - startNanos);
  }

  private Map<Long, List<L118OutlierVerdict>> groupByAccountPreservingOrder(
      List<L118OutlierVerdict> orderedVerdicts) {
    Map<Long, List<L118OutlierVerdict>> byAccount = new LinkedHashMap<>();
    for (L118OutlierVerdict verdict : orderedVerdicts) {
      Objects.requireNonNull(verdict, "verdict element must not be null");
      byAccount.computeIfAbsent(verdict.accountId(), ignored -> new ArrayList<>()).add(verdict);
    }
    return byAccount;
  }

  private L118AccountAuditRow buildAccountRow(
      long accountId, List<L118OutlierVerdict> accountVerdicts) {
    AccountStats stats = collectAccountStats(accountVerdicts);
    double pBinom =
        stats.p01LowCastRuns() > 0
            ? L118MultipleTestingMath.binomialUpperTail(
                stats.totalRuns(), stats.p01LowCastRuns(), config.nullHitProbabilityUpperBound())
            : 1.0;
    double pCond =
        stats.p01LowCastRuns() > 0
            ? L118ForensicsMath.chiSquareUpperTailEvenDf(
                stats.globalCondChi2(), stats.p01LowCastRuns())
            : 1.0;

    TrackEvaluation globalTrack = evaluateGlobalTrack(stats.p01LowCastRuns(), pBinom, pCond);
    TrackEvaluation streakTrack = evaluateStreakTrack(stats);

    boolean calibratedSoftTriggered = globalTrack.triggered() || streakTrack.triggered();
    boolean accountFlagged = stats.hardBreach() || calibratedSoftTriggered;
    double calibratedP = selectMinPValue(globalTrack, streakTrack);
    double selectedChi2 = selectJointChi2(globalTrack, streakTrack);
    int df = (globalTrack.qualified() || streakTrack.qualified()) ? TWO_TRACK_FISHER_DF : 0;

    String category =
        classifySuspectCategory(accountFlagged, stats.triggeredReasons(), calibratedSoftTriggered);
    String summary =
        buildEvidenceSummary(stats, pBinom, pCond, calibratedP);

    return new L118AccountAuditRow(
        accountId,
        stats.totalRuns(),
        stats.flaggedRuns(),
        stats.p01LowCastRuns(),
        selectedChi2,
        df,
        calibratedP,
        stats.triggeredReasons(),
        accountFlagged,
        category,
        summary);
  }

  private AccountStats collectAccountStats(List<L118OutlierVerdict> accountVerdicts) {
    int total = accountVerdicts.size();
    int flaggedCount = 0;
    int p01Count = 0;
    int curStreak = 0;
    int maxStreak = 0;
    double globalCondChi2 = 0.0;
    double curStreakChi2 = 0.0;
    double bestStreakChi2 = 0.0;
    boolean hardBreach = false;
    EnumSet<L118OutlierVerdict.FlagReason> triggered =
        EnumSet.noneOf(L118OutlierVerdict.FlagReason.class);

    for (L118OutlierVerdict verdict : accountVerdicts) {
      if (verdict.flagged()) {
        flaggedCount++;
        triggered.addAll(verdict.reasons());
      }
      if (!hardBreach && hasHardBreach(verdict.reasons())) {
        hardBreach = true;
      }
      if (verdict.inP01LowCastZone()) {
        double u =
            L118MultipleTestingMath.conditionalTruncatedPValue(
                verdict.clearTimePValue(), config.truncationTau());
        double contrib = -2.0 * Math.log(u);
        p01Count++;
        globalCondChi2 += contrib;
        curStreak++;
        curStreakChi2 += contrib;
        if (curStreak > maxStreak || (curStreak == maxStreak && curStreakChi2 > bestStreakChi2)) {
          maxStreak = curStreak;
          bestStreakChi2 = curStreakChi2;
        }
      } else {
        curStreak = 0;
        curStreakChi2 = 0.0;
      }
    }

    return new AccountStats(
        total,
        flaggedCount,
        p01Count,
        maxStreak,
        globalCondChi2,
        bestStreakChi2,
        hardBreach,
        triggered);
  }

  private TrackEvaluation evaluateGlobalTrack(int p01Count, double pBinom, double pCond) {
    if (p01Count < config.minGlobalHits()) {
      return TrackEvaluation.UNQUALIFIED;
    }
    return combineTwoPValues(pBinom, pCond);
  }

  private TrackEvaluation evaluateStreakTrack(AccountStats stats) {
    int maxStreak = stats.maxStreak();
    if (maxStreak < config.minConsecutiveRuns()) {
      return TrackEvaluation.UNQUALIFIED;
    }
    double windowBound =
        L118MultipleTestingMath.consecutiveWindowUpperBound(
            stats.totalRuns(), maxStreak, config.nullHitProbabilityUpperBound());
    double pStreakCond =
        L118ForensicsMath.chiSquareUpperTailEvenDf(stats.bestStreakCondChi2(), maxStreak);
    return combineTwoPValues(windowBound, pStreakCond);
  }

  private TrackEvaluation combineTwoPValues(double pFirst, double pSecond) {
    double[] pair = {pFirst, pSecond};
    double jointChi2 = L118ForensicsMath.fisherStatistic(pair, TWO_TRACK_FISHER_K);
    double jointP = L118ForensicsMath.chiSquareUpperTailEvenDf(jointChi2, TWO_TRACK_FISHER_K);
    return new TrackEvaluation(true, jointChi2, jointP, jointP <= config.calibratedAlpha());
  }

  private static double selectMinPValue(
      TrackEvaluation globalTrack, TrackEvaluation streakTrack) {
    if (globalTrack.qualified() && streakTrack.qualified()) {
      return Math.min(globalTrack.jointPValue(), streakTrack.jointPValue());
    }
    if (globalTrack.qualified()) {
      return globalTrack.jointPValue();
    }
    if (streakTrack.qualified()) {
      return streakTrack.jointPValue();
    }
    return 1.0;
  }

  private static double selectJointChi2(
      TrackEvaluation globalTrack, TrackEvaluation streakTrack) {
    if (globalTrack.qualified() && streakTrack.qualified()) {
      return streakTrack.jointPValue() < globalTrack.jointPValue()
          ? streakTrack.jointChi2()
          : globalTrack.jointChi2();
    }
    if (globalTrack.qualified()) {
      return globalTrack.jointChi2();
    }
    if (streakTrack.qualified()) {
      return streakTrack.jointChi2();
    }
    return 0.0;
  }

  private static boolean hasHardBreach(Set<L118OutlierVerdict.FlagReason> reasons) {
    return reasons.contains(L118OutlierVerdict.FlagReason.PHYSICAL_TRAVERSAL_BREACH)
        || reasons.contains(L118OutlierVerdict.FlagReason.DAMAGE_CONSERVATION_BREACH)
        || reasons.contains(L118OutlierVerdict.FlagReason.THEORETICAL_CRIT_CEILING_BREACH);
  }

  private static String classifySuspectCategory(
      boolean accountFlagged,
      Set<L118OutlierVerdict.FlagReason> reasons,
      boolean calibratedSoftTriggered) {
    if (!accountFlagged) {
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
    if (critBreach || dpsOutlier || p01LowCast || calibratedSoftTriggered) {
      return "DAMAGE_MULTIPLIER";
    }
    return "DAMAGE_CONSERVATION_ANOMALY";
  }

  private static String buildEvidenceSummary(
      AccountStats stats, double pBinom, double pCond, double calibratedP) {
    if (stats.triggeredReasons().isEmpty() && stats.p01LowCastRuns() == 0) {
      return "No anomalies across " + stats.totalRuns() + " runs";
    }
    return String.format(
        Locale.US,
        "flagged=%d/%d, p01LowCast=%d, maxStreak=%d, binomP=%.2e, condP=%.2e, calibratedP=%.2e, reasons=%s",
        stats.flaggedRuns(),
        stats.totalRuns(),
        stats.p01LowCastRuns(),
        stats.maxStreak(),
        pBinom,
        pCond,
        calibratedP,
        stats.triggeredReasons());
  }
}

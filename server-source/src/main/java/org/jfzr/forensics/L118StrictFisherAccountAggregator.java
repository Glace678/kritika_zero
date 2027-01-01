// 【模块职责】账号级严控 Fisher 多局门控聚合器，区分单局硬违规与 P0.1+LowCast 软统计信号，消除单局软信号短路误报。
// 【上游入口与下游输出】无状态只读消费 L118OutlierVerdict 列表与门控配置，输出兼容的不可变 L118AccountAuditRow 列表。
// 【线程模型与不变量】无状态线程安全；严守只读边界，不修改任何排行、结算或数据库状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整硬违规集合或门控规则后必须运行 L118StrictFisherAccountAggregatorTest 验证。

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

public final class L118StrictFisherAccountAggregator {
  public static final Set<L118OutlierVerdict.FlagReason> HARD_VIOLATION_REASONS =
      Collections.unmodifiableSet(
          EnumSet.of(
              L118OutlierVerdict.FlagReason.PHYSICAL_TRAVERSAL_BREACH,
              L118OutlierVerdict.FlagReason.DAMAGE_CONSERVATION_BREACH,
              L118OutlierVerdict.FlagReason.THEORETICAL_CRIT_CEILING_BREACH,
              L118OutlierVerdict.FlagReason.ROBUST_DPS_OUTLIER));

  public static final Set<L118OutlierVerdict.FlagReason> SOFT_STATISTICAL_REASONS =
      Collections.unmodifiableSet(
          EnumSet.of(L118OutlierVerdict.FlagReason.ROBUST_CLEAR_TIME_P01_LOW_CASTS));

  private static final double[] EMPTY_P_VALUES = new double[0];

  private static final Comparator<L118AccountAuditRow> ROW_COMPARATOR =
      (a, b) -> {
        int cmp = Boolean.compare(b.accountFlagged(), a.accountFlagged());
        if (cmp != 0) {
          return cmp;
        }
        cmp = Double.compare(a.fisherCombinedPValue(), b.fisherCombinedPValue());
        if (cmp != 0) {
          return cmp;
        }
        cmp = Integer.compare(b.flaggedRuns(), a.flaggedRuns());
        if (cmp != 0) {
          return cmp;
        }
        return Long.compare(a.accountId(), b.accountId());
      };

  public record GateConfig(int minFisherRuns, double fisherPValueThreshold) {
    public GateConfig {
      if (minFisherRuns < 1) {
        throw new IllegalArgumentException("minFisherRuns must be >= 1: " + minFisherRuns);
      }
      if (!Double.isFinite(fisherPValueThreshold)
          || fisherPValueThreshold <= 0.0
          || fisherPValueThreshold >= 1.0) {
        throw new IllegalArgumentException(
            "fisherPValueThreshold must be in (0, 1): " + fisherPValueThreshold);
      }
    }

    public static GateConfig defaults() {
      return from(L118StageClearOutlierDetector.Config.defaults());
    }

    public static GateConfig from(L118StageClearOutlierDetector.Config config) {
      Objects.requireNonNull(config, "config");
      return new GateConfig(config.minFisherRuns(), config.fisherPValueThreshold());
    }
  }

  private static final class AccountAccumulator {
    final long accountId;
    int totalRuns;
    int hardFlaggedRuns;
    int p01LowCastCount;
    double[] fisherPValues = EMPTY_P_VALUES;
    EnumSet<L118OutlierVerdict.FlagReason> triggered;

    AccountAccumulator(long accountId) {
      this.accountId = accountId;
    }

    void accept(L118OutlierVerdict verdict) {
      totalRuns++;
      if (!verdict.reasons().isEmpty() && recordHardViolations(verdict.reasons())) {
        hardFlaggedRuns++;
      }
      if (verdict.inP01LowCastZone()) {
        appendFisherPValue(verdict.clearTimePValue());
      }
    }

    private boolean recordHardViolations(Set<L118OutlierVerdict.FlagReason> reasons) {
      boolean hasHard = false;
      for (L118OutlierVerdict.FlagReason reason : reasons) {
        if (HARD_VIOLATION_REASONS.contains(reason)) {
          if (triggered == null) {
            triggered = EnumSet.noneOf(L118OutlierVerdict.FlagReason.class);
          }
          triggered.add(reason);
          hasHard = true;
        }
      }
      return hasHard;
    }

    private void appendFisherPValue(double pValue) {
      if (p01LowCastCount == fisherPValues.length) {
        int nextCap = fisherPValues.length == 0 ? 4 : fisherPValues.length * 2;
        fisherPValues = Arrays.copyOf(fisherPValues, nextCap);
      }
      fisherPValues[p01LowCastCount++] = pValue;
    }
  }

  private final GateConfig gateConfig;

  public L118StrictFisherAccountAggregator() {
    this(GateConfig.defaults());
  }

  public L118StrictFisherAccountAggregator(GateConfig gateConfig) {
    this.gateConfig = Objects.requireNonNull(gateConfig, "gateConfig");
  }

  public L118StrictFisherAccountAggregator(L118StageClearOutlierDetector.Config config) {
    this(GateConfig.from(config));
  }

  public GateConfig gateConfig() {
    return gateConfig;
  }

  public static boolean isHardViolation(L118OutlierVerdict.FlagReason reason) {
    return reason != null && HARD_VIOLATION_REASONS.contains(reason);
  }

  public static List<L118AccountAuditRow> aggregate(
      List<L118OutlierVerdict> verdicts, L118StageClearOutlierDetector.Config config) {
    return new L118StrictFisherAccountAggregator(config).aggregate(verdicts);
  }

  public static List<L118AccountAuditRow> aggregate(
      List<L118OutlierVerdict> verdicts, GateConfig gateConfig) {
    return new L118StrictFisherAccountAggregator(gateConfig).aggregate(verdicts);
  }

  public List<L118AccountAuditRow> aggregate(List<L118OutlierVerdict> verdicts) {
    Objects.requireNonNull(verdicts, "verdicts");
    if (verdicts.isEmpty()) {
      return List.of();
    }
    Map<Long, AccountAccumulator> accumulators = accumulateByAccount(verdicts);
    List<L118AccountAuditRow> rows = new ArrayList<>(accumulators.size());
    for (AccountAccumulator acc : accumulators.values()) {
      rows.add(buildAccountRow(acc));
    }
    rows.sort(ROW_COMPARATOR);
    return Collections.unmodifiableList(rows);
  }

  private static Map<Long, AccountAccumulator> accumulateByAccount(
      List<L118OutlierVerdict> verdicts) {
    int initialCap = Math.max(16, verdicts.size() / 3);
    Map<Long, AccountAccumulator> byAccount = new HashMap<>(initialCap);
    AccountAccumulator last = null;
    for (L118OutlierVerdict verdict : verdicts) {
      Objects.requireNonNull(verdict, "verdict element must not be null");
      long accountId = verdict.accountId();
      AccountAccumulator acc = last != null && last.accountId == accountId ? last : null;
      if (acc == null) {
        acc = byAccount.get(accountId);
        if (acc == null) {
          acc = new AccountAccumulator(accountId);
          byAccount.put(accountId, acc);
        }
        last = acc;
      }
      acc.accept(verdict);
    }
    return byAccount;
  }

  private L118AccountAuditRow buildAccountRow(AccountAccumulator acc) {
    double chi2 = L118ForensicsMath.fisherStatistic(acc.fisherPValues, acc.p01LowCastCount);
    int df = 2 * acc.p01LowCastCount;
    double combinedP = L118ForensicsMath.chiSquareUpperTailEvenDf(chi2, acc.p01LowCastCount);
    boolean fisherTriggered =
        acc.p01LowCastCount >= gateConfig.minFisherRuns()
            && combinedP <= gateConfig.fisherPValueThreshold();
    Set<L118OutlierVerdict.FlagReason> triggered = resolveTriggeredReasons(acc, fisherTriggered);
    boolean accountFlagged = acc.hardFlaggedRuns > 0 || fisherTriggered;
    String category = classifySuspectCategory(triggered, fisherTriggered);
    String summary =
        buildEvidenceSummary(
            acc.totalRuns, acc.hardFlaggedRuns, acc.p01LowCastCount, combinedP, triggered);
    return new L118AccountAuditRow(
        acc.accountId,
        acc.totalRuns,
        acc.hardFlaggedRuns,
        acc.p01LowCastCount,
        chi2,
        df,
        combinedP,
        triggered,
        accountFlagged,
        category,
        summary);
  }

  private static Set<L118OutlierVerdict.FlagReason> resolveTriggeredReasons(
      AccountAccumulator acc, boolean fisherTriggered) {
    if (!fisherTriggered) {
      return acc.triggered == null ? Set.of() : acc.triggered;
    }
    EnumSet<L118OutlierVerdict.FlagReason> reasons =
        acc.triggered == null
            ? EnumSet.noneOf(L118OutlierVerdict.FlagReason.class)
            : acc.triggered;
    reasons.add(L118OutlierVerdict.FlagReason.ROBUST_CLEAR_TIME_P01_LOW_CASTS);
    return reasons;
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
      int hardFlagged,
      int p01LowCast,
      double combinedP,
      Set<L118OutlierVerdict.FlagReason> reasons) {
    if (reasons.isEmpty() && p01LowCast == 0) {
      return "No anomalies across " + total + " runs";
    }
    StringBuilder sb = new StringBuilder(96);
    sb.append("hardFlagged=").append(hardFlagged).append('/').append(total);
    sb.append(", p01LowCast=").append(p01LowCast);
    sb.append(", fisherP=");
    appendScientific2(sb, combinedP);
    sb.append(", reasons=").append(reasons);
    return sb.toString();
  }

  private static void appendScientific2(StringBuilder sb, double value) {
    if (!Double.isFinite(value) || value == 0.0) {
      sb.append(value == 0.0 ? "0.00e+00" : Double.toString(value));
      return;
    }
    double abs = Math.abs(value);
    if (value < 0.0) {
      sb.append('-');
    }
    int exp = (int) Math.floor(Math.log10(abs));
    long scaled = Math.round((abs / Math.pow(10.0, exp)) * 100.0);
    if (scaled >= 1000L) {
      scaled /= 10L;
      exp++;
    }
    sb.append(scaled / 100L).append('.');
    long frac = scaled % 100L;
    if (frac < 10L) {
      sb.append('0');
    }
    sb.append(frac).append(exp >= 0 ? "e+" : "e-");
    int absExp = Math.abs(exp);
    if (absExp < 10) {
      sb.append('0');
    }
    sb.append(absExp);
  }
}

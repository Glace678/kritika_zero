// 【模块职责】对离线轨迹中的冲刺位移技能掩码执行单次时长、滑窗占空比与瞬时速率硬上限预算审计。
// 【上游入口与下游输出】安全取证流水线调用 audit()/auditSequential()，清洗超预算掩码后委派 L117KinematicOutlierAnalyzer 并输出不可变 BudgetAuditReport。
// 【线程模型与不变量】无状态纯函数、无全局可变静态字段；不修改输入样本列表与在线会话状态，相同输入保证逐字段确定性输出。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整默认预算阈值或校验逻辑后，必须运行 L117DashBudgetGuardTest 验证检出率、误报率与万点性能。

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import org.jfzr.forensics.L117ForensicReport.AnomalyType;
import org.jfzr.physics.SweptColliderCCD.Box;
import org.jfzr.physics.navigation.NavigationMesh;

/**
 * 冲刺技能窗口预算守卫（纯只读、无状态、确定性）。
 */
public final class L117DashBudgetGuard {
  public static final String ABUSE_TAG = "DASH_MASK_ABUSE";
  private static final double MIN_STEP_DT_SEC = 0.05;
  private static final double MAX_CLIENT_DT_SEC = 0.5;

  public enum ViolationReason {
    CONTINUOUS_DURATION_EXCEEDED,
    DUTY_RATIO_EXCEEDED,
    DASH_SPEED_CAP_EXCEEDED
  }

  public record BudgetConfig(
      long maxContinuousDashMs, long graceMs, long dutyWindowMs,
      double maxDutyRatio, double maxDashSpeedMultiplier, int maxOverSpeedConsecutiveFrames) {
    public BudgetConfig {
      if (maxContinuousDashMs <= 0L || graceMs < 0L || dutyWindowMs <= 0L) {
        throw new IllegalArgumentException("冲刺预算时间参数越界");
      }
      if (!Double.isFinite(maxDutyRatio) || maxDutyRatio <= 0.0 || maxDutyRatio > 1.0) {
        throw new IllegalArgumentException("maxDutyRatio 必须位于 (0, 1]: " + maxDutyRatio);
      }
      if (!Double.isFinite(maxDashSpeedMultiplier) || maxDashSpeedMultiplier <= 1.0) {
        throw new IllegalArgumentException("maxDashSpeedMultiplier 必须 > 1.0: " + maxDashSpeedMultiplier);
      }
      if (maxOverSpeedConsecutiveFrames < 1) {
        throw new IllegalArgumentException("maxOverSpeedConsecutiveFrames 必须 >= 1");
      }
    }

    public static BudgetConfig defaults() {
      return new BudgetConfig(600L, 200L, 10_000L, 0.35, 2.6, 2);
    }
  }

  public record DashMaskAbuseSegment(
      String tag, long startServerMs, long endServerMs,
      int startSampleIndex, int endSampleIndex,
      long continuousMaskDurationMs, double peakDutyRatio,
      double estimatedSpeedMultiplier, List<ViolationReason> reasons) {
    public DashMaskAbuseSegment {
      Objects.requireNonNull(tag, "tag 不可为空");
      if (startServerMs < 0L || endServerMs < startServerMs) {
        throw new IllegalArgumentException("滥用片段时间戳非法");
      }
      if (startSampleIndex < 0 || endSampleIndex < startSampleIndex || continuousMaskDurationMs < 0L) {
        throw new IllegalArgumentException("滥用片段索引或时长非法");
      }
      if (!Double.isFinite(peakDutyRatio) || !Double.isFinite(estimatedSpeedMultiplier)) {
        throw new IllegalArgumentException("滥用片段统计指标必须为有限数");
      }
      reasons = List.copyOf(reasons);
    }
  }

  public record BudgetAuditReport(
      boolean hasViolation, int strippedFrameCount,
      List<Boolean> trustedDashMask, List<DashMaskAbuseSegment> abuseSegments,
      L117ForensicReport forensicReport) {
    public BudgetAuditReport {
      if (strippedFrameCount < 0) {
        throw new IllegalArgumentException("strippedFrameCount 不可为负");
      }
      trustedDashMask = List.copyOf(trustedDashMask);
      abuseSegments = List.copyOf(abuseSegments);
      Objects.requireNonNull(forensicReport, "forensicReport 不可为空");
    }

    public boolean hasAbuseReason(ViolationReason reason) {
      for (DashMaskAbuseSegment seg : abuseSegments) {
        if (seg.reasons().contains(reason)) {
          return true;
        }
      }
      return false;
    }

    public boolean hasForensicAnomaly(AnomalyType type) {
      return forensicReport.hasAnomaly(type);
    }

    public boolean hasMicroSpeedHack() {
      return forensicReport.hasAnomaly(AnomalyType.MICRO_SPEED_HACK);
    }
  }

  private record IndexedFrame(int originalIndex, L117TrajectorySample_PR1502 sample) {}

  private L117DashBudgetGuard() {}

  public static BudgetAuditReport audit(List<L117TrajectorySample_PR1502> samples) {
    return audit(samples, BudgetConfig.defaults(), L117ForensicConfig.defaults(), null, List.of());
  }

  public static BudgetAuditReport audit(
      List<L117TrajectorySample_PR1502> samples, BudgetConfig budgetConfig) {
    return audit(samples, budgetConfig, L117ForensicConfig.defaults(), null, List.of());
  }

  public static BudgetAuditReport audit(
      List<L117TrajectorySample_PR1502> samples,
      BudgetConfig budgetConfig,
      L117ForensicConfig forensicConfig,
      NavigationMesh navMesh,
      List<Box> obstacles) {
    Objects.requireNonNull(samples, "samples 不可为空");
    Objects.requireNonNull(budgetConfig, "budgetConfig 不可为空");
    Objects.requireNonNull(forensicConfig, "forensicConfig 不可为空");
    if (samples.isEmpty()) {
      L117ForensicReport empty =
          L117KinematicOutlierAnalyzer.analyze(samples, forensicConfig, navMesh, obstacles);
      return new BudgetAuditReport(false, 0, List.of(), List.of(), empty);
    }

    List<IndexedFrame> sorted = sortByServerTime(samples);
    BudgetState state = new BudgetState(sorted, samples.size(), budgetConfig);
    state.run();
    List<L117TrajectorySample_PR1502> sanitized =
        buildSanitizedCopy(samples, state.stripOriginal, state.strippedCount);
    L117ForensicReport forensicReport =
        L117KinematicOutlierAnalyzer.analyze(sanitized, forensicConfig, navMesh, obstacles);
    boolean hasViolation = !state.abuseSegments.isEmpty() || forensicReport.hasAnomalies();
    return new BudgetAuditReport(
        hasViolation,
        state.strippedCount,
        toBooleanList(state.trustedOriginal),
        state.abuseSegments,
        forensicReport);
  }

  public static List<L117TrajectorySample_PR1502> fromSequentialSamples(
      List<L117SequentialSpeedDetector.TrajectorySample> samples) {
    Objects.requireNonNull(samples, "samples 不可为空");
    List<L117TrajectorySample_PR1502> converted = new ArrayList<>(samples.size());
    for (int i = 0; i < samples.size(); i++) {
      L117SequentialSpeedDetector.TrajectorySample s = samples.get(i);
      if (s == null) {
        throw new IllegalArgumentException("样本列表不可包含 null，索引: " + i);
      }
      converted.add(new L117TrajectorySample_PR1502(
          s.serverTimeMs(), s.serverTimeMs(), s.x(), s.y(), s.z(),
          s.moveSpeedCap(), s.dashSkillId(), 0));
    }
    return List.copyOf(converted);
  }

  public static BudgetAuditReport auditSequential(
      List<L117SequentialSpeedDetector.TrajectorySample> samples) {
    return audit(fromSequentialSamples(samples));
  }

  public static BudgetAuditReport auditSequential(
      List<L117SequentialSpeedDetector.TrajectorySample> samples, BudgetConfig budgetConfig) {
    return audit(fromSequentialSamples(samples), budgetConfig);
  }

  private static List<IndexedFrame> sortByServerTime(List<L117TrajectorySample_PR1502> rawSamples) {
    int n = rawSamples.size();
    List<IndexedFrame> indexed = new ArrayList<>(n);
    boolean alreadySorted = true;
    long prevTs = Long.MIN_VALUE;
    for (int i = 0; i < n; i++) {
      L117TrajectorySample_PR1502 sample = rawSamples.get(i);
      if (sample == null) {
        throw new IllegalArgumentException("样本列表不可包含 null，索引: " + i);
      }
      if (sample.tsServerMs() < prevTs) {
        alreadySorted = false;
      }
      prevTs = sample.tsServerMs();
      indexed.add(new IndexedFrame(i, sample));
    }
    if (!alreadySorted) {
      indexed.sort(
          Comparator.comparingLong((IndexedFrame f) -> f.sample().tsServerMs())
              .thenComparingInt(IndexedFrame::originalIndex));
    }
    return indexed;
  }

  private static final class AbuseAccumulator {
    boolean active;
    long startMs;
    long endMs;
    int startOrigIdx;
    int endOrigIdx;
    long maxContinuousMs;
    double peakDutyRatio;
    double sumRatio;
    int ratioCount;
    boolean continuousFlag;
    boolean dutyFlag;
    boolean speedFlag;

    void record(
        long tsMs, int origIdx, long continuousMs, double dutyRatio, double speedMult,
        boolean continuousHit, boolean dutyHit, boolean speedHit) {
      if (!active) {
        reset(tsMs, origIdx);
      }
      endMs = tsMs;
      endOrigIdx = origIdx;
      maxContinuousMs = Math.max(maxContinuousMs, continuousMs);
      peakDutyRatio = Math.max(peakDutyRatio, dutyRatio);
      if (speedMult > 0.0 && Double.isFinite(speedMult)) {
        sumRatio += speedMult;
        ratioCount++;
      }
      continuousFlag = continuousFlag || continuousHit;
      dutyFlag = dutyFlag || dutyHit;
      speedFlag = speedFlag || speedHit;
    }

    private void reset(long tsMs, int origIdx) {
      active = true;
      startMs = tsMs;
      startOrigIdx = origIdx;
      maxContinuousMs = 0L;
      peakDutyRatio = 0.0;
      sumRatio = 0.0;
      ratioCount = 0;
      continuousFlag = false;
      dutyFlag = false;
      speedFlag = false;
    }

    void flushInto(List<DashMaskAbuseSegment> out) {
      if (!active) {
        return;
      }
      List<ViolationReason> reasons = new ArrayList<>(3);
      if (continuousFlag) {
        reasons.add(ViolationReason.CONTINUOUS_DURATION_EXCEEDED);
      }
      if (dutyFlag) {
        reasons.add(ViolationReason.DUTY_RATIO_EXCEEDED);
      }
      if (speedFlag) {
        reasons.add(ViolationReason.DASH_SPEED_CAP_EXCEEDED);
      }
      double avgSpeed = ratioCount > 0 ? sumRatio / ratioCount : 1.0;
      out.add(new DashMaskAbuseSegment(
          ABUSE_TAG, startMs, endMs, startOrigIdx, endOrigIdx,
          maxContinuousMs, peakDutyRatio, avgSpeed, reasons));
      active = false;
    }
  }

  private static final class BudgetState {
    private final BudgetConfig config;
    private final List<IndexedFrame> sorted;
    final boolean[] stripOriginal;
    final boolean[] trustedOriginal;
    private final long[] frameRawMaskedMs;
    private final boolean[] rawMasked;
    final List<DashMaskAbuseSegment> abuseSegments = new ArrayList<>();
    private final AbuseAccumulator acc = new AbuseAccumulator();

    private long episodeStartMs = Long.MIN_VALUE;
    private long lastRawDashMs = Long.MIN_VALUE;
    private long lastTrustedDashMs = Long.MIN_VALUE;
    private long windowMaskedSumMs;
    private int windowLeft;
    private int consecutiveOverSpeed;
    int strippedCount;

    BudgetState(List<IndexedFrame> sorted, int originalSize, BudgetConfig config) {
      this.sorted = sorted;
      this.config = config;
      this.stripOriginal = new boolean[originalSize];
      this.trustedOriginal = new boolean[originalSize];
      this.frameRawMaskedMs = new long[sorted.size()];
      this.rawMasked = new boolean[sorted.size()];
    }

    void run() {
      for (int i = 0; i < sorted.size(); i++) {
        processFrame(i);
      }
      acc.flushInto(abuseSegments);
    }

    private void processFrame(int i) {
      IndexedFrame frame = sorted.get(i);
      long ts = frame.sample().tsServerMs();
      boolean hasDash = frame.sample().dashSkillId() != 0;
      long prevRawDashMs = lastRawDashMs;

      rawMasked[i] = hasDash || isWithinGrace(ts, prevRawDashMs, config.graceMs());
      double dutyRatio = updateDutyWindow(i, ts, prevRawDashMs);
      long continuousMs = updateContinuousEpisode(ts, hasDash, rawMasked[i], prevRawDashMs);
      double speedMult = computeStepSpeedMultiplier(sorted, i, rawMasked[i]);
      consecutiveOverSpeed =
          (rawMasked[i] && speedMult > config.maxDashSpeedMultiplier())
              ? consecutiveOverSpeed + 1
              : 0;

      boolean continuousHit = hasDash && continuousMs > config.maxContinuousDashMs();
      boolean dutyHit = rawMasked[i] && dutyRatio > config.maxDutyRatio();
      boolean speedHit = consecutiveOverSpeed > config.maxOverSpeedConsecutiveFrames();
      applyVerdict(
          frame, ts, hasDash, continuousMs, dutyRatio, speedMult, continuousHit, dutyHit, speedHit);
    }

    private double updateDutyWindow(int i, long ts, long prevRawDashMs) {
      if (i > 0) {
        frameRawMaskedMs[i] = computeMaskedIntervalMs(
            sorted.get(i - 1).sample().tsServerMs(), ts,
            rawMasked[i - 1], rawMasked[i], prevRawDashMs, config);
      }
      windowMaskedSumMs += frameRawMaskedMs[i];
      long windowStart = ts - config.dutyWindowMs();
      while (windowLeft < i && sorted.get(windowLeft).sample().tsServerMs() < windowStart) {
        windowMaskedSumMs -= frameRawMaskedMs[windowLeft];
        windowLeft++;
      }
      return (double) windowMaskedSumMs / (double) config.dutyWindowMs();
    }

    private long updateContinuousEpisode(
        long ts, boolean hasDash, boolean isRawMasked, long prevRawDashMs) {
      if (hasDash) {
        if (episodeStartMs == Long.MIN_VALUE || ts - prevRawDashMs > config.graceMs()) {
          episodeStartMs = ts;
        }
        lastRawDashMs = ts;
        return ts - episodeStartMs;
      }
      if (!isRawMasked) {
        episodeStartMs = Long.MIN_VALUE;
      }
      return 0L;
    }

    private void applyVerdict(
        IndexedFrame frame, long ts, boolean hasDash,
        long continuousMs, double dutyRatio, double speedMult,
        boolean continuousHit, boolean dutyHit, boolean speedHit) {
      if (continuousHit || dutyHit || speedHit) {
        if (hasDash) {
          stripOriginal[frame.originalIndex()] = true;
          strippedCount++;
        }
        acc.record(
            ts, frame.originalIndex(), continuousMs, dutyRatio, speedMult,
            continuousHit, dutyHit, speedHit);
        return;
      }
      if (hasDash) {
        lastTrustedDashMs = ts;
        trustedOriginal[frame.originalIndex()] = true;
      } else if (isWithinGrace(ts, lastTrustedDashMs, config.graceMs())) {
        trustedOriginal[frame.originalIndex()] = true;
      }
      if (acc.active && ts - acc.endMs > config.graceMs()) {
        acc.flushInto(abuseSegments);
      }
    }
  }

  private static boolean isWithinGrace(long tsMs, long lastDashMs, long graceMs) {
    return lastDashMs != Long.MIN_VALUE && tsMs - lastDashMs <= graceMs;
  }

  private static long computeMaskedIntervalMs(
      long prevTs, long currTs, boolean prevMasked, boolean currMasked,
      long prevRawDashMs, BudgetConfig config) {
    long dt = Math.max(0L, currTs - prevTs);
    if (dt == 0L || !prevMasked) {
      return 0L;
    }
    if (currMasked) {
      return Math.min(dt, config.dutyWindowMs());
    }
    long partial = Math.max(0L, (prevRawDashMs + config.graceMs()) - prevTs);
    return Math.min(Math.min(partial, dt), config.dutyWindowMs());
  }

  private static double computeStepSpeedMultiplier(
      List<IndexedFrame> sorted, int index, boolean isMasked) {
    if (index <= 0 || !isMasked) {
      return 0.0;
    }
    L117TrajectorySample_PR1502 prev = sorted.get(index - 1).sample();
    L117TrajectorySample_PR1502 curr = sorted.get(index).sample();
    double baseCap = Math.max(prev.moveSpeedCap(), curr.moveSpeedCap());
    if (baseCap <= 0.0) {
      return 0.0;
    }
    double dtServerSec = Math.max(0.0, (curr.tsServerMs() - prev.tsServerMs()) * 0.001);
    double dtClientSec = (curr.tsClientMs() - prev.tsClientMs()) * 0.001;
    double effectiveDt = resolveEffectiveDtSec(dtServerSec, dtClientSec);
    return prev.planarDistanceTo(curr) / (baseCap * effectiveDt);
  }

  private static double resolveEffectiveDtSec(double dtServerSec, double dtClientSec) {
    boolean validClient = dtClientSec >= 0.015 && dtClientSec <= MAX_CLIENT_DT_SEC;
    boolean suspiciousClientInflation = dtServerSec >= 0.03 && dtClientSec > dtServerSec * 1.5;
    if (validClient && !suspiciousClientInflation) {
      return dtClientSec;
    }
    return Math.max(MIN_STEP_DT_SEC, Math.min(dtServerSec, MAX_CLIENT_DT_SEC));
  }

  private static List<L117TrajectorySample_PR1502> buildSanitizedCopy(
      List<L117TrajectorySample_PR1502> samples, boolean[] stripOriginal, int strippedCount) {
    if (strippedCount == 0) {
      return samples;
    }
    List<L117TrajectorySample_PR1502> copy = new ArrayList<>(samples.size());
    for (int i = 0; i < samples.size(); i++) {
      L117TrajectorySample_PR1502 s = samples.get(i);
      if (stripOriginal[i] && s.dashSkillId() != 0) {
        copy.add(new L117TrajectorySample_PR1502(
            s.tsServerMs(), s.tsClientMs(), s.x(), s.y(), s.z(),
            s.moveSpeedCap(), 0, s.pingRttMs()));
      } else {
        copy.add(s);
      }
    }
    return copy;
  }

  private static List<Boolean> toBooleanList(boolean[] values) {
    List<Boolean> list = new ArrayList<>(values.length);
    for (boolean v : values) {
      list.add(v);
    }
    return List.copyOf(list);
  }
}

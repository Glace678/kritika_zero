// 【模块职责】执行技能掩码时间窗聚合、等效超额时间 CUSUM/Page-Hinkley 变点检测与单帧越界瞬移识别。
// 【上游入口与下游输出】L117KinematicOutlierAnalyzer 调用；输出微加速与瞬移异常片段列表。
// 【线程模型与不变量】无状态纯函数；窗内积分抵消 RTT 抖动与 TCP 积压，冲刺与回弹不触发误报。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 CUSUM 阈值或窗长须重跑 200 轨迹蒙特卡洛回归。

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.List;
import org.jfzr.forensics.L117ForensicReport.AnomalySegment;
import org.jfzr.forensics.L117ForensicReport.AnomalyType;
import org.jfzr.forensics.L117TrajectorySanitizer_PR1502.IndexedSample;
import org.jfzr.forensics.L117TrajectorySanitizer_PR1502.SanitizedTrajectory;

final class L117SpeedChangePointDetector {
  private static final double MIN_STEP_DT_SEC = 0.05;
  private static final double MAX_CLIENT_DT_SEC = 0.5;
  private static final double MIN_WINDOW_DURATION_SEC = 0.25;
  private static final double[] T_CRIT_95 = {
    12.706, 4.303, 3.182, 2.776, 2.571, 2.447, 2.365, 2.306, 2.262, 2.228,
    2.201, 2.179, 2.160, 2.145, 2.131, 2.120, 2.110, 2.101, 2.093, 2.086,
    2.080, 2.074, 2.069, 2.064, 2.060, 2.056, 2.052, 2.048, 2.045, 2.042
  };

  private record SpeedWindow(
      int startIdx, int endIdx, double durationSec, double equivalentFullSpeedSec) {
    double ratio() {
      return equivalentFullSpeedSec / durationSec;
    }
  }

  private L117SpeedChangePointDetector() {}

  static List<AnomalySegment> detect(SanitizedTrajectory trajectory, L117ForensicConfig config) {
    List<IndexedSample> samples = trajectory.samples();
    if (samples.size() < 2) {
      return List.of();
    }
    boolean[] teleportEdge = new boolean[samples.size()];
    List<AnomalySegment> results = new ArrayList<>();
    detectTeleports(trajectory, config, teleportEdge, results);
    List<SpeedWindow> windows = buildSpeedWindows(trajectory, config, teleportEdge);
    detectMicroSpeedCusum(samples, windows, config, results);
    return results;
  }

  private static void detectTeleports(
      SanitizedTrajectory trajectory,
      L117ForensicConfig config,
      boolean[] teleportEdge,
      List<AnomalySegment> out) {
    List<IndexedSample> samples = trajectory.samples();
    boolean[] reboundEdge = trajectory.reboundEdge();
    double[] clientMs = trajectory.unwrappedClientMs();
    for (int i = 1; i < samples.size(); i++) {
      if (reboundEdge[i]) {
        continue;
      }
      L117TrajectorySample_PR1502 prev = samples.get(i - 1).sample();
      L117TrajectorySample_PR1502 curr = samples.get(i).sample();
      double dist = prev.planarDistanceTo(curr);
      if (dist < config.minTeleportDistance()) {
        continue;
      }
      double ratio = computeTeleportRatio(prev, curr, clientMs[i - 1], clientMs[i], dist, config);
      if (ratio > config.teleportMultiplier()) {
        teleportEdge[i] = true;
        out.add(buildTeleportSegment(samples, i - 1, i, ratio));
      }
    }
  }

  private static double computeTeleportRatio(
      L117TrajectorySample_PR1502 prev,
      L117TrajectorySample_PR1502 curr,
      double prevClientMs,
      double currClientMs,
      double dist,
      L117ForensicConfig config) {
    double dtServerSec = Math.max(0.0, (curr.tsServerMs() - prev.tsServerMs()) * 0.001);
    double dtClientSec = Math.max(0.0, (currClientMs - prevClientMs) * 0.001);
    double effectiveDt;
    if (dtClientSec >= 0.015) {
      effectiveDt = Math.min(dtClientSec, MAX_CLIENT_DT_SEC);
    } else {
      effectiveDt = Math.max(MIN_STEP_DT_SEC, Math.min(dtServerSec, MAX_CLIENT_DT_SEC));
    }
    double baseCap = Math.max(prev.moveSpeedCap(), curr.moveSpeedCap());
    boolean isDash = prev.dashSkillId() != 0 || curr.dashSkillId() != 0;
    double skillCap = isDash ? baseCap * config.dashSpeedMultiplier() : baseCap;
    if (skillCap <= 0.0) {
      return Double.MAX_VALUE / 4.0;
    }
    return dist / (skillCap * effectiveDt);
  }

  private static AnomalySegment buildTeleportSegment(
      List<IndexedSample> samples, int startIdx, int endIdx, double ratio) {
    IndexedSample first = samples.get(startIdx);
    IndexedSample second = samples.get(endIdx);
    double clampedRatio = Math.min(ratio, 1_000.0);
    return new AnomalySegment(
        AnomalyType.TELEPORT_DISCONTINUITY,
        first.sample().tsServerMs(),
        second.sample().tsServerMs(),
        first.originalIndex(),
        second.originalIndex(),
        clampedRatio,
        clampedRatio,
        clampedRatio,
        0.0,
        clampedRatio,
        List.of(first.originalIndex(), second.originalIndex()));
  }

  private static List<SpeedWindow> buildSpeedWindows(
      SanitizedTrajectory trajectory, L117ForensicConfig config, boolean[] teleportEdge) {
    List<IndexedSample> samples = trajectory.samples();
    boolean[] dashMasked = trajectory.dashMasked();
    int[] reboundTarget = trajectory.reboundJumpTarget();
    double targetWindowSec = config.microSpeedWindowMs() * 0.001;
    List<SpeedWindow> windows = new ArrayList<>();
    int winStart = -1;
    double accDt = 0.0;
    double accEqSec = 0.0;
    int i = 0;
    while (i < samples.size() - 1) {
      int next = reboundTarget[i] > i ? reboundTarget[i] : i + 1;
      if (isMaskedStep(i, next, dashMasked, teleportEdge)) {
        flushWindow(windows, winStart, i, accDt, accEqSec);
        winStart = -1;
        accDt = 0.0;
        accEqSec = 0.0;
        i = next;
        continue;
      }
      L117TrajectorySample_PR1502 from = samples.get(i).sample();
      L117TrajectorySample_PR1502 to = samples.get(next).sample();
      double dtSec = Math.max(0.0, (to.tsServerMs() - from.tsServerMs()) * 0.001);
      double cap = 0.5 * (from.moveSpeedCap() + to.moveSpeedCap());
      if (cap > 0.0) {
        if (winStart < 0) {
          winStart = i;
        }
        accDt += dtSec;
        accEqSec += from.planarDistanceTo(to) / cap;
        if (accDt >= targetWindowSec) {
          flushWindow(windows, winStart, next, accDt, accEqSec);
          winStart = -1;
          accDt = 0.0;
          accEqSec = 0.0;
        }
      }
      i = next;
    }
    flushWindow(windows, winStart, samples.size() - 1, accDt, accEqSec);
    return windows;
  }

  private static boolean isMaskedStep(
      int from, int to, boolean[] dashMasked, boolean[] teleportEdge) {
    for (int k = from; k <= to; k++) {
      if (dashMasked[k]) {
        return true;
      }
      if (k > from && teleportEdge[k]) {
        return true;
      }
    }
    return false;
  }

  private static void flushWindow(
      List<SpeedWindow> windows, int startIdx, int endIdx, double accDt, double accEqSec) {
    if (startIdx >= 0 && endIdx > startIdx && accDt >= MIN_WINDOW_DURATION_SEC) {
      windows.add(new SpeedWindow(startIdx, endIdx, accDt, accEqSec));
    }
  }

  private static void detectMicroSpeedCusum(
      List<IndexedSample> samples,
      List<SpeedWindow> windows,
      L117ForensicConfig config,
      List<AnomalySegment> out) {
    double cusum = 0.0;
    double peakCusum = 0.0;
    int runStart = -1;
    int peakIdx = -1;
    for (int w = 0; w < windows.size(); w++) {
      SpeedWindow win = windows.get(w);
      double excess = win.equivalentFullSpeedSec() - (1.0 + config.cusumSlack()) * win.durationSec();
      double nextCusum = cusum + excess;
      if (nextCusum <= 0.0) {
        maybeEmitMicroSpeed(samples, windows, runStart, peakIdx, peakCusum, config, out);
        cusum = 0.0;
        peakCusum = 0.0;
        runStart = -1;
        peakIdx = -1;
        continue;
      }
      if (runStart < 0) {
        runStart = w;
      }
      cusum = nextCusum;
      if (cusum > peakCusum) {
        peakCusum = cusum;
        peakIdx = w;
      }
    }
    maybeEmitMicroSpeed(samples, windows, runStart, peakIdx, peakCusum, config, out);
  }

  private static void maybeEmitMicroSpeed(
      List<IndexedSample> samples,
      List<SpeedWindow> windows,
      int runStart,
      int peakIdx,
      double peakCusum,
      L117ForensicConfig config,
      List<AnomalySegment> out) {
    if (runStart < 0 || peakIdx < runStart || peakCusum < config.cusumThresholdSeconds()) {
      return;
    }
    double totalDurSec = 0.0;
    double totalEqSec = 0.0;
    int count = peakIdx - runStart + 1;
    for (int w = runStart; w <= peakIdx; w++) {
      SpeedWindow win = windows.get(w);
      totalDurSec += win.durationSec();
      totalEqSec += win.equivalentFullSpeedSec();
    }
    if (totalDurSec * 1000.0 < config.minMicroSpeedDurationMs() || count < 2) {
      return;
    }
    double meanRatio = totalEqSec / totalDurSec;
    double se = computeRatioStandardError(windows, runStart, peakIdx, meanRatio);
    double tCrit = studentTCritical95(count - 1);
    double ciLow = meanRatio - tCrit * se;
    double ciHigh = meanRatio + tCrit * se;
    if (ciLow < config.microSpeedMinLowerCi()) {
      return;
    }
    int sampleStart = windows.get(runStart).startIdx();
    int sampleEnd = windows.get(peakIdx).endIdx();
    List<Integer> slice =
        L117TrajectorySanitizer_PR1502.buildSliceIndices(
            samples, sampleStart, sampleEnd, config.maxSlicePoints());
    out.add(
        new AnomalySegment(
            AnomalyType.MICRO_SPEED_HACK,
            samples.get(sampleStart).sample().tsServerMs(),
            samples.get(sampleEnd).sample().tsServerMs(),
            samples.get(sampleStart).originalIndex(),
            samples.get(sampleEnd).originalIndex(),
            meanRatio,
            ciLow,
            ciHigh,
            0.0,
            peakCusum,
            slice));
  }

  private static double computeRatioStandardError(
      List<SpeedWindow> windows, int start, int end, double meanRatio) {
    int count = end - start + 1;
    double sumSq = 0.0;
    for (int w = start; w <= end; w++) {
      double diff = windows.get(w).ratio() - meanRatio;
      sumSq += diff * diff;
    }
    double variance = sumSq / (count - 1);
    return Math.sqrt(variance / count);
  }

  private static double studentTCritical95(int df) {
    if (df <= 0) {
      return 12.706;
    }
    if (df <= T_CRIT_95.length) {
      return T_CRIT_95[df - 1];
    }
    return 1.96;
  }
}

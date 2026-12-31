// 【模块职责】对原始轨迹样本执行只读清洗、时序对齐、32位客户端时钟解环、冲刺掩码与瞬卡回弹识别。
// 【上游入口与下游输出】L117KinematicOutlierAnalyzer 调用；输出不可变 SanitizedTrajectory 供下游检测器消费。
// 【线程模型与不变量】无状态纯函数；不修改输入列表，保留原始样本索引以确保异常切片可复现。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整回弹或掩码规则时须保证不抹除真实瞬移与微加速。

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

final class L117TrajectorySanitizer_PR1502 {
  private static final long U32_WRAP_MOD = 1L << 32;
  private static final long U32_WRAP_MARGIN_MS = 60_000L;
  private static final double MIN_REBOUND_SPIKE_RATIO = 1.6;
  private static final double REBOUND_RETURN_FACTOR = 1.45;
  private static final double REBOUND_MIN_FLOOR = 15.0;

  record IndexedSample(int originalIndex, L117TrajectorySample_PR1502 sample) {}

  record SanitizedTrajectory(
      int totalSamples,
      int droppedSamples,
      List<IndexedSample> samples,
      double[] unwrappedClientMs,
      boolean[] dashMasked,
      boolean[] reboundEdge,
      int[] reboundJumpTarget) {}

  private L117TrajectorySanitizer_PR1502() {}

  static SanitizedTrajectory sanitize(
      List<L117TrajectorySample_PR1502> rawSamples, L117ForensicConfig config) {
    int total = rawSamples.size();
    List<IndexedSample> sorted = sortByServerTime(rawSamples);
    List<IndexedSample> cleaned = deduplicate(sorted);
    int dropped = total - cleaned.size();
    double[] unwrappedClient = unwrapClientClock(cleaned);
    boolean[] dashMasked = buildDashMask(cleaned, config.dashMaskGraceMs());
    boolean[] reboundEdge = new boolean[cleaned.size()];
    int[] reboundJumpTarget = new int[cleaned.size()];
    markLagRebounds(cleaned, unwrappedClient, config, reboundEdge, reboundJumpTarget);
    return new SanitizedTrajectory(
        total, dropped, List.copyOf(cleaned), unwrappedClient, dashMasked, reboundEdge, reboundJumpTarget);
  }

  static List<Integer> buildSliceIndices(
      List<IndexedSample> samples, int startIdx, int endIdx, int maxPoints) {
    int count = endIdx - startIdx + 1;
    if (count <= maxPoints) {
      List<Integer> full = new ArrayList<>(count);
      for (int i = startIdx; i <= endIdx; i++) {
        full.add(samples.get(i).originalIndex());
      }
      return List.copyOf(full);
    }
    List<Integer> sampled = new ArrayList<>(maxPoints);
    double step = (double) (count - 1) / (double) (maxPoints - 1);
    for (int k = 0; k < maxPoints; k++) {
      int idx = startIdx + (int) Math.round(k * step);
      sampled.add(samples.get(Math.min(idx, endIdx)).originalIndex());
    }
    return List.copyOf(sampled);
  }

  private static List<IndexedSample> sortByServerTime(List<L117TrajectorySample_PR1502> rawSamples) {
    List<IndexedSample> indexed = new ArrayList<>(rawSamples.size());
    for (int i = 0; i < rawSamples.size(); i++) {
      L117TrajectorySample_PR1502 sample = rawSamples.get(i);
      if (sample == null) {
        throw new IllegalArgumentException("样本列表不可包含 null，索引: " + i);
      }
      indexed.add(new IndexedSample(i, sample));
    }
    indexed.sort(
        Comparator.comparingLong((IndexedSample item) -> item.sample().tsServerMs())
            .thenComparingInt(IndexedSample::originalIndex));
    return indexed;
  }

  private static List<IndexedSample> deduplicate(List<IndexedSample> sorted) {
    List<IndexedSample> cleaned = new ArrayList<>(sorted.size());
    L117TrajectorySample_PR1502 previous = null;
    for (IndexedSample item : sorted) {
      L117TrajectorySample_PR1502 current = item.sample();
      if (previous != null && isExactDuplicate(previous, current)) {
        continue;
      }
      cleaned.add(item);
      previous = current;
    }
    return cleaned;
  }

  private static boolean isExactDuplicate(L117TrajectorySample_PR1502 a, L117TrajectorySample_PR1502 b) {
    return a.tsServerMs() == b.tsServerMs()
        && a.tsClientMs() == b.tsClientMs()
        && Double.compare(a.x(), b.x()) == 0
        && Double.compare(a.y(), b.y()) == 0
        && Double.compare(a.z(), b.z()) == 0;
  }

  private static double[] unwrapClientClock(List<IndexedSample> samples) {
    int n = samples.size();
    double[] unwrapped = new double[n];
    if (n == 0) {
      return unwrapped;
    }
    long wrapOffset = 0L;
    long prevRaw = samples.get(0).sample().tsClientMs();
    unwrapped[0] = (double) prevRaw;
    for (int i = 1; i < n; i++) {
      long raw = samples.get(i).sample().tsClientMs();
      if (isU32Wrap(prevRaw, raw)) {
        wrapOffset += U32_WRAP_MOD;
      }
      unwrapped[i] = (double) (raw + wrapOffset);
      prevRaw = raw;
    }
    return unwrapped;
  }

  private static boolean isU32Wrap(long previous, long current) {
    if (previous < U32_WRAP_MOD - U32_WRAP_MARGIN_MS || previous >= U32_WRAP_MOD) {
      return false;
    }
    if (current < 0L || current > U32_WRAP_MARGIN_MS) {
      return false;
    }
    long wrappedDelta = (current + U32_WRAP_MOD) - previous;
    return wrappedDelta >= 0L && wrappedDelta <= U32_WRAP_MARGIN_MS;
  }

  private static boolean[] buildDashMask(List<IndexedSample> samples, long graceMs) {
    boolean[] masked = new boolean[samples.size()];
    long lastDashServerMs = Long.MIN_VALUE;
    for (int i = 0; i < samples.size(); i++) {
      L117TrajectorySample_PR1502 current = samples.get(i).sample();
      if (current.dashSkillId() != 0) {
        lastDashServerMs = current.tsServerMs();
        masked[i] = true;
      } else if (lastDashServerMs != Long.MIN_VALUE
          && current.tsServerMs() - lastDashServerMs <= graceMs) {
        masked[i] = true;
      }
    }
    return masked;
  }

  private static void markLagRebounds(
      List<IndexedSample> samples,
      double[] clientMs,
      L117ForensicConfig config,
      boolean[] reboundEdge,
      int[] reboundJumpTarget) {
    int n = samples.size();
    for (int i = 1; i < n - 1; i++) {
      if (reboundEdge[i]) {
        continue;
      }
      int target = findReboundReturn(samples, clientMs, i, config);
      if (target > i) {
        reboundJumpTarget[i - 1] = target;
        for (int k = i; k <= target; k++) {
          reboundEdge[k] = true;
        }
      }
    }
  }

  private static int findReboundReturn(
      List<IndexedSample> samples, double[] clientMs, int spikeIdx, L117ForensicConfig config) {
    L117TrajectorySample_PR1502 before = samples.get(spikeIdx - 1).sample();
    L117TrajectorySample_PR1502 spike = samples.get(spikeIdx).sample();
    double spikeDist = before.planarDistanceTo(spike);
    double clientDtSec = Math.max(0.05, (clientMs[spikeIdx] - clientMs[spikeIdx - 1]) * 0.001);
    double spikeCap = effectiveCap(before, spike, config.dashSpeedMultiplier());
    if (spikeDist <= Math.max(REBOUND_MIN_FLOOR, spikeCap * Math.min(clientDtSec, 0.5) * MIN_REBOUND_SPIKE_RATIO)) {
      return -1;
    }
    int maxLook = Math.min(samples.size() - 1, spikeIdx + 2);
    for (int j = spikeIdx + 1; j <= maxLook; j++) {
      L117TrajectorySample_PR1502 after = samples.get(j).sample();
      long serverSpanMs = after.tsServerMs() - before.tsServerMs();
      if (serverSpanMs > config.reboundWindowMs()) {
        break;
      }
      if (!isBackwardReversal(before, spike, after)) {
        continue;
      }
      double spanSec = Math.max(serverSpanMs * 0.001, (clientMs[j] - clientMs[spikeIdx - 1]) * 0.001);
      double spanCap = Math.max(spikeCap, effectiveCap(spike, after, config.dashSpeedMultiplier()));
      double netDist = before.planarDistanceTo(after);
      double allowedNet = Math.max(REBOUND_MIN_FLOOR, spanCap * spanSec * REBOUND_RETURN_FACTOR);
      if (netDist <= allowedNet && spikeDist > 2.0 * Math.max(netDist, 1.0)) {
        return j;
      }
    }
    return -1;
  }

  private static double effectiveCap(
      L117TrajectorySample_PR1502 a, L117TrajectorySample_PR1502 b, double dashMultiplier) {
    double base = Math.max(a.moveSpeedCap(), b.moveSpeedCap());
    boolean isDash = a.dashSkillId() != 0 || b.dashSkillId() != 0;
    return isDash ? base * dashMultiplier : base;
  }

  private static boolean isBackwardReversal(
      L117TrajectorySample_PR1502 before, L117TrajectorySample_PR1502 spike, L117TrajectorySample_PR1502 after) {
    double v1x = spike.x() - before.x();
    double v1z = spike.z() - before.z();
    double v2x = after.x() - spike.x();
    double v2z = after.z() - spike.z();
    return v1x * v2x + v1z * v2z < 0.0;
  }
}

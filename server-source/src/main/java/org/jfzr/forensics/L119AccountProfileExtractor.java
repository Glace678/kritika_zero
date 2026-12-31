// 【模块职责】提取单账号行为画像（IAI 熵、FFT 周期峰比、24h 活跃向量、3-gram 余弦特征与脚本似然分）。
// 【上游入口与下游输出】由 L119BotClusterCorrelator 调用，输入 AccountTelemetry，输出只读 AccountProfile。
// 【线程模型与不变量】无共享可变状态、全确定性排序与浮点计算，不依赖外部库。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持 FFT 长度 2 的幂与熵/周期归一化边界，改后运行 L119BotClusterCorrelatorTest_PR1439。

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.forensics.L119ForensicsModels.AccountTelemetry;
import org.jfzr.forensics.L119ForensicsModels.ActionEvent;

final class L119AccountProfileExtractor {
  private static final int FFT_BINS = 256;
  private static final double ACTIVE_HOUR_RATIO_FLOOR = 0.05;
  private static final double ACTIVE_HOUR_ABS_FLOOR = 0.01;
  private static final Comparator<ActionEvent> EVENT_ORDER =
      Comparator.comparingLong(ActionEvent::timestampMs)
          .thenComparingInt(e -> e.type().ordinal())
          .thenComparing(ActionEvent::stageOrTarget);

  private L119AccountProfileExtractor() {}

  record AccountProfile(
      int index,
      String accountId,
      String subnetCidr,
      String deviceHash,
      List<ActionEvent> sortedEvents,
      double iaiEntropy,
      double fftPeakRatio,
      int activeHours24,
      double[] hourlyNorm24,
      Map<Integer, Double> ngramNorm,
      double botLikelihood) {}

  static AccountProfile extract(int index, AccountTelemetry telemetry) {
    List<ActionEvent> sorted = sortEvents(telemetry.events());
    double iaiEntropy = computeIaiEntropy(sorted);
    double fftPeakRatio = computeFftPeakRatio(sorted);
    double[] hourlyRaw = telemetry.hourlyActivity24();
    int activeHours24 = countActiveHours(hourlyRaw);
    double[] hourlyNorm24 = normalizeHourly(hourlyRaw);
    Map<Integer, Double> ngramNorm = buildNormalizedNgrams(sorted);
    double botLikelihood = computeBotLikelihood(sorted.size(), iaiEntropy, fftPeakRatio, activeHours24);
    return new AccountProfile(
        index,
        telemetry.accountId(),
        telemetry.subnetCidr(),
        telemetry.deviceHash(),
        sorted,
        iaiEntropy,
        fftPeakRatio,
        activeHours24,
        hourlyNorm24,
        ngramNorm,
        botLikelihood);
  }

  static double sparseCosine(Map<Integer, Double> a, Map<Integer, Double> b) {
    if (a.isEmpty() || b.isEmpty()) {
      return 0.0;
    }
    Map<Integer, Double> smaller = a.size() <= b.size() ? a : b;
    Map<Integer, Double> larger = a.size() <= b.size() ? b : a;
    double dot = 0.0;
    for (Map.Entry<Integer, Double> entry : smaller.entrySet()) {
      Double other = larger.get(entry.getKey());
      if (other != null) {
        dot += entry.getValue() * other;
      }
    }
    return clamp01(dot);
  }

  static double denseCosine(double[] a, double[] b) {
    double dot = 0.0;
    for (int i = 0; i < a.length; i++) {
      dot += a[i] * b[i];
    }
    return clamp01(dot);
  }

  private static List<ActionEvent> sortEvents(List<ActionEvent> events) {
    if (events.size() <= 1) {
      return events;
    }
    List<ActionEvent> copy = new ArrayList<>(events);
    copy.sort(EVENT_ORDER);
    return List.copyOf(copy);
  }

  private static double computeIaiEntropy(List<ActionEvent> sorted) {
    if (sorted.size() < 4) {
      return 3.5;
    }
    Map<Integer, Integer> histogram = new HashMap<>();
    int positiveCount = 0;
    for (int i = 1; i < sorted.size(); i++) {
      long delta = sorted.get(i).timestampMs() - sorted.get(i - 1).timestampMs();
      if (delta > 0L) {
        int bin = (int) Math.floor(Math.log1p(delta) * 2.0);
        histogram.merge(bin, 1, Integer::sum);
        positiveCount++;
      }
    }
    if (positiveCount == 0) {
      return 0.0;
    }
    double entropy = 0.0;
    for (int count : histogram.values()) {
      double p = (double) count / positiveCount;
      entropy -= p * (Math.log(p) / Math.log(2.0));
    }
    return entropy;
  }

  private static double computeFftPeakRatio(List<ActionEvent> sorted) {
    if (sorted.size() < 8) {
      return 0.0;
    }
    long minTs = sorted.getFirst().timestampMs();
    long maxTs = sorted.getLast().timestampMs();
    long span = maxTs - minTs;
    if (span <= 0L) {
      return 0.0;
    }
    double[] re = new double[FFT_BINS];
    double[] im = new double[FFT_BINS];
    for (ActionEvent event : sorted) {
      int bin = (int) (((event.timestampMs() - minTs) * (FFT_BINS - 1)) / span);
      re[bin] += 1.0;
    }
    removeMean(re);
    fftRadix2(re, im);
    return spectrumPeakRatio(re, im);
  }

  private static void removeMean(double[] signal) {
    double sum = 0.0;
    for (double v : signal) {
      sum += v;
    }
    double mean = sum / signal.length;
    for (int i = 0; i < signal.length; i++) {
      signal[i] -= mean;
    }
  }

  private static void fftRadix2(double[] re, double[] im) {
    int n = re.length;
    bitReversePermute(re, im, n);
    for (int len = 2; len <= n; len <<= 1) {
      double angle = -2.0 * Math.PI / len;
      double wLenRe = Math.cos(angle);
      double wLenIm = Math.sin(angle);
      applyButterflyStage(re, im, n, len, wLenRe, wLenIm);
    }
  }

  private static void bitReversePermute(double[] re, double[] im, int n) {
    for (int i = 1, j = 0; i < n; i++) {
      int bit = n >> 1;
      while ((j & bit) != 0) {
        j ^= bit;
        bit >>= 1;
      }
      j ^= bit;
      if (i < j) {
        double tmpRe = re[i];
        re[i] = re[j];
        re[j] = tmpRe;
        double tmpIm = im[i];
        im[i] = im[j];
        im[j] = tmpIm;
      }
    }
  }

  private static void applyButterflyStage(
      double[] re, double[] im, int n, int len, double wLenRe, double wLenIm) {
    int half = len >> 1;
    for (int i = 0; i < n; i += len) {
      double wRe = 1.0;
      double wIm = 0.0;
      for (int j = 0; j < half; j++) {
        int u = i + j;
        int v = u + half;
        double tRe = re[v] * wRe - im[v] * wIm;
        double tIm = re[v] * wIm + im[v] * wRe;
        re[v] = re[u] - tRe;
        im[v] = im[u] - tIm;
        re[u] += tRe;
        im[u] += tIm;
        double nextWRe = wRe * wLenRe - wIm * wLenIm;
        wIm = wRe * wLenIm + wIm * wLenRe;
        wRe = nextWRe;
      }
    }
  }

  private static double spectrumPeakRatio(double[] re, double[] im) {
    int half = re.length >> 1;
    double maxPower = 0.0;
    double sumPower = 0.0;
    for (int k = 1; k <= half; k++) {
      double power = re[k] * re[k] + im[k] * im[k];
      sumPower += power;
      if (power > maxPower) {
        maxPower = power;
      }
    }
    if (sumPower <= 1e-12) {
      return 0.0;
    }
    double meanPower = sumPower / half;
    return maxPower / meanPower;
  }

  private static int countActiveHours(double[] hourlyRaw) {
    double maxVal = 0.0;
    for (double v : hourlyRaw) {
      if (v > maxVal) {
        maxVal = v;
      }
    }
    if (maxVal <= ACTIVE_HOUR_ABS_FLOOR) {
      return 0;
    }
    double floor = Math.max(ACTIVE_HOUR_ABS_FLOOR, maxVal * ACTIVE_HOUR_RATIO_FLOOR);
    int active = 0;
    for (double v : hourlyRaw) {
      if (v >= floor) {
        active++;
      }
    }
    return active;
  }

  private static double[] normalizeHourly(double[] hourlyRaw) {
    double normSq = 0.0;
    for (double v : hourlyRaw) {
      normSq += v * v;
    }
    double[] norm = new double[24];
    if (normSq <= 1e-12) {
      return norm;
    }
    double inv = 1.0 / Math.sqrt(normSq);
    for (int i = 0; i < 24; i++) {
      norm[i] = hourlyRaw[i] * inv;
    }
    return norm;
  }

  private static Map<Integer, Double> buildNormalizedNgrams(List<ActionEvent> sorted) {
    if (sorted.size() < 3) {
      return Map.of();
    }
    Map<Integer, Integer> counts = new HashMap<>();
    for (int i = 0; i <= sorted.size() - 3; i++) {
      int k0 = tokenCode(sorted.get(i));
      int k1 = tokenCode(sorted.get(i + 1));
      int k2 = tokenCode(sorted.get(i + 2));
      int key = ((k0 * 31) + k1) * 31 + k2;
      counts.merge(key, 1, Integer::sum);
    }
    double normSq = 0.0;
    for (int c : counts.values()) {
      normSq += (double) c * c;
    }
    double inv = 1.0 / Math.sqrt(normSq);
    Map<Integer, Double> normalized = new HashMap<>(counts.size() * 2);
    for (Map.Entry<Integer, Integer> entry : counts.entrySet()) {
      normalized.put(entry.getKey(), entry.getValue() * inv);
    }
    return normalized;
  }

  private static int tokenCode(ActionEvent event) {
    return (event.type().ordinal() + 1) * 37 + event.stageOrTarget().hashCode();
  }

  private static double computeBotLikelihood(
      int eventCount, double iaiEntropy, double fftPeakRatio, int activeHours24) {
    if (eventCount < 4) {
      return 0.0;
    }
    double iaiScore = clamp01((3.2 - iaiEntropy) / 2.2);
    double fftScore = clamp01((fftPeakRatio - 5.0) / 10.0);
    double hoursScore = clamp01((activeHours24 - 8.0) / 12.0);
    return clamp01(0.40 * iaiScore + 0.30 * fftScore + 0.30 * hoursScore);
  }

  static double clamp01(double value) {
    if (value <= 0.0) {
      return 0.0;
    }
    return Math.min(1.0, value);
  }
}

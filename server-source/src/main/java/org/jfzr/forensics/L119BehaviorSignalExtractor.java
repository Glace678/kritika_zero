// 【模块职责】从账号动作时间戳序列提取 IAI 香农熵、Welch-FFT 周期峰比与综合脚本似然度。
// 【上游入口与下游输出】由 L119BotClusterCorrelator 调用，输入动作时间戳与在线占比，输出 BehaviorFingerprint。
// 【线程模型与不变量】无状态纯函数实现；稀疏账号（动作数不足）默认保守判为低似然度，避免误伤。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整分桶或权重后须回归 L119BotClusterCorrelatorTest 的网吧对抗用例。

package org.jfzr.forensics;

import java.util.Arrays;
import org.jfzr.forensics.L119ForensicModels.BehaviorFingerprint;

/**
 * Stateless behavioral signal extractor computing IAI Shannon entropy, Welch-averaged radix-2 FFT
 * periodic peak ratio, and weighted bot likelihood.
 */
public final class L119BehaviorSignalExtractor {
  public static final int MIN_ACTIONS_FOR_SIGNAL = 4;
  private static final double IAI_LOG_BIN_SCALE = 12.0;
  private static final int IAI_BIN_COUNT = 256;
  private static final long FFT_BIN_MS = 200L;
  private static final int FFT_WINDOW_BINS = 256;
  private static final int FFT_MAX_WINDOWS = 16;

  private static final double ENTROPY_HUMAN_FLOOR = 4.0;
  private static final double ENTROPY_BOT_CEILING = 1.2;
  private static final double FFT_NOISE_FLOOR = 4.5;
  private static final double FFT_BOT_CEILING = 14.0;
  private static final double ONLINE_CASUAL_FLOOR = 0.30;
  private static final double ONLINE_BOT_CEILING = 0.85;

  private static final double WEIGHT_ENTROPY = 0.50;
  private static final double WEIGHT_FFT = 0.30;
  private static final double WEIGHT_ONLINE = 0.20;
  private static final double DEFAULT_SPARSE_ENTROPY = 5.0;

  private L119BehaviorSignalExtractor() {}

  public static BehaviorFingerprint extract(
      String accountId, long[] timestampsMs, double onlineRatio24h) {
    if (timestampsMs == null || timestampsMs.length < MIN_ACTIONS_FOR_SIGNAL) {
      int count = timestampsMs == null ? 0 : timestampsMs.length;
      return new BehaviorFingerprint(
          accountId, DEFAULT_SPARSE_ENTROPY, 1.0, onlineRatio24h, 0.0, count);
    }
    long[] sorted = timestampsMs.clone();
    Arrays.sort(sorted);
    double entropy = computeIaiEntropyBits(sorted);
    double fftPeak = computeFftPeakRatio(sorted);
    double likelihood = computeBotLikelihood(entropy, fftPeak, onlineRatio24h);
    return new BehaviorFingerprint(
        accountId, entropy, fftPeak, onlineRatio24h, likelihood, sorted.length);
  }

  public static double computeIaiEntropyBits(long[] sortedTimestampsMs) {
    if (sortedTimestampsMs.length < 2) {
      return DEFAULT_SPARSE_ENTROPY;
    }
    int[] bins = new int[IAI_BIN_COUNT];
    int totalIntervals = sortedTimestampsMs.length - 1;
    for (int i = 1; i < sortedTimestampsMs.length; i++) {
      long delta = Math.max(0L, sortedTimestampsMs[i] - sortedTimestampsMs[i - 1]);
      int bucket =
          Math.min(IAI_BIN_COUNT - 1, (int) Math.floor(Math.log1p(delta) * IAI_LOG_BIN_SCALE));
      bins[bucket]++;
    }
    double entropy = 0.0;
    double invLog2 = 1.0 / Math.log(2.0);
    for (int count : bins) {
      if (count > 0) {
        double p = (double) count / totalIntervals;
        entropy -= p * (Math.log(p) * invLog2);
      }
    }
    return Math.max(0.0, entropy);
  }

  public static double computeFftPeakRatio(long[] sortedTimestampsMs) {
    if (sortedTimestampsMs.length < MIN_ACTIONS_FOR_SIGNAL) {
      return 1.0;
    }
    long windowSpanMs = FFT_WINDOW_BINS * FFT_BIN_MS;
    double[] avgPower = new double[FFT_WINDOW_BINS / 2];
    int windowsUsed = accumulateWelchWindows(sortedTimestampsMs, windowSpanMs, avgPower);
    if (windowsUsed == 0) {
      return 1.0;
    }
    double sum = 0.0;
    double peak = 0.0;
    for (int k = 1; k < avgPower.length; k++) {
      double p = avgPower[k] / windowsUsed;
      sum += p;
      if (p > peak) {
        peak = p;
      }
    }
    double mean = sum / (avgPower.length - 1);
    return mean <= 1e-12 ? 1.0 : peak / mean;
  }

  public static double computeBotLikelihood(
      double iaiEntropyBits, double fftPeakRatio, double onlineRatio24h) {
    double entropyScore =
        clamp01((ENTROPY_HUMAN_FLOOR - iaiEntropyBits) / (ENTROPY_HUMAN_FLOOR - ENTROPY_BOT_CEILING));
    double fftScore =
        clamp01((fftPeakRatio - FFT_NOISE_FLOOR) / (FFT_BOT_CEILING - FFT_NOISE_FLOOR));
    double onlineScore =
        clamp01((onlineRatio24h - ONLINE_CASUAL_FLOOR) / (ONLINE_BOT_CEILING - ONLINE_CASUAL_FLOOR));
    double weighted =
        WEIGHT_ENTROPY * entropyScore + WEIGHT_FFT * fftScore + WEIGHT_ONLINE * onlineScore;
    return clamp01(weighted);
  }

  private static int accumulateWelchWindows(
      long[] sortedTimestampsMs, long windowSpanMs, double[] avgPower) {
    int windowsUsed = 0;
    int idx = 0;
    while (idx < sortedTimestampsMs.length && windowsUsed < FFT_MAX_WINDOWS) {
      long startMs = sortedTimestampsMs[idx];
      long endMs = startMs + windowSpanMs;
      double[] real = new double[FFT_WINDOW_BINS];
      int countInWindow = 0;
      while (idx < sortedTimestampsMs.length && sortedTimestampsMs[idx] < endMs) {
        int bin = (int) ((sortedTimestampsMs[idx] - startMs) / FFT_BIN_MS);
        real[Math.min(bin, FFT_WINDOW_BINS - 1)] += 1.0;
        countInWindow++;
        idx++;
      }
      if (countInWindow >= MIN_ACTIONS_FOR_SIGNAL) {
        addWindowSpectrum(real, avgPower);
        windowsUsed++;
      }
    }
    return windowsUsed;
  }

  private static void addWindowSpectrum(double[] real, double[] avgPower) {
    double mean = 0.0;
    for (double v : real) {
      mean += v;
    }
    mean /= real.length;
    for (int i = 0; i < real.length; i++) {
      real[i] -= mean;
    }
    double[] imag = new double[real.length];
    fftRadix2(real, imag);
    for (int k = 1; k < avgPower.length; k++) {
      avgPower[k] += real[k] * real[k] + imag[k] * imag[k];
    }
  }

  private static void fftRadix2(double[] real, double[] imag) {
    int n = real.length;
    bitReversePermute(real, imag, n);
    for (int len = 2; len <= n; len <<= 1) {
      double angle = -2.0 * Math.PI / len;
      double wStepRe = Math.cos(angle);
      double wStepIm = Math.sin(angle);
      butterflyStage(real, imag, n, len, wStepRe, wStepIm);
    }
  }

  private static void bitReversePermute(double[] real, double[] imag, int n) {
    int j = 0;
    for (int i = 1; i < n; i++) {
      int bit = n >> 1;
      while ((j & bit) != 0) {
        j ^= bit;
        bit >>= 1;
      }
      j ^= bit;
      if (i < j) {
        double tmpRe = real[i];
        real[i] = real[j];
        real[j] = tmpRe;
        double tmpIm = imag[i];
        imag[i] = imag[j];
        imag[j] = tmpIm;
      }
    }
  }

  private static void butterflyStage(
      double[] real, double[] imag, int n, int len, double wStepRe, double wStepIm) {
    int half = len >> 1;
    for (int i = 0; i < n; i += len) {
      double wRe = 1.0;
      double wIm = 0.0;
      for (int k = 0; k < half; k++) {
        int even = i + k;
        int odd = even + half;
        double tRe = wRe * real[odd] - wIm * imag[odd];
        double tIm = wRe * imag[odd] + wIm * real[odd];
        real[odd] = real[even] - tRe;
        imag[odd] = imag[even] - tIm;
        real[even] += tRe;
        imag[even] += tIm;
        double nextWRe = wRe * wStepRe - wIm * wStepIm;
        wIm = wRe * wStepIm + wIm * wStepRe;
        wRe = nextWRe;
      }
    }
  }

  private static double clamp01(double value) {
    if (value <= 0.0) {
      return 0.0;
    }
    return Math.min(1.0, value);
  }
}

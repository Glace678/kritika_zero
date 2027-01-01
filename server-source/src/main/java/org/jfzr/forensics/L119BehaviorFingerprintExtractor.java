/* 【模块职责】从单账号动作时序抽取 IAI 熵、Radix-2 FFT 周期峰、3-gram 相似度与 24 小时活跃热力指纹。
 * 【上游入口与下游输出】接收 L119ReadOnlySnapshotReader 或离线取证管线的动作序列，输出不可变 BehaviorFingerprint。
 * 【线程模型与不变量】无状态纯函数组件，不修改输入列表且不访问数据库，可安全并发调用。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 FFT 或熵分桶参数后，须运行 L119BotClusterCorrelatorTest 验证主频与熵阈值。
 */

package org.jfzr.forensics;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.forensics.L119ReadOnlySnapshotReader.AccountTelemetry;
import org.jfzr.forensics.L119ReadOnlySnapshotReader.TimestampResolution;

public final class L119BehaviorFingerprintExtractor {
  public static final String ACTION_DUNGEON_ENTER = "DUNGEON_ENTER";
  public static final String ACTION_DUNGEON_EXIT = "DUNGEON_EXIT";
  public static final String ACTION_QUEST_ACCEPT = "QUEST_ACCEPT";
  public static final String ACTION_QUEST_COMPLETE = "QUEST_COMPLETE";
  public static final String ACTION_QUEST_SUBMIT = "QUEST_SUBMIT";
  public static final String ACTION_MERCHANT_SALE = "MERCHANT_SALE";

  public static final int IAI_BUCKET_STEP_MS = 50;
  public static final int IAI_BUCKET_COUNT = 101;
  public static final int FFT_SAMPLE_STEP_MS = 100;
  public static final double FFT_SAMPLE_RATE_HZ = 10.0;
  public static final int FFT_WINDOW_SIZE = 256;
  private static final int HOURS_PER_DAY = 24;
  private static final double SUBHARMONIC_RATIO_THRESHOLD = 0.75;
  private static final FftPeak EMPTY_FFT_PEAK = new FftPeak(0.0, 0.0, 0.0, 0.0, 0);

  private L119BehaviorFingerprintExtractor() {}

  public record ActionEvent(long timestampMs, String actionCode) {
    public ActionEvent {
      if (actionCode == null || actionCode.isBlank()) {
        throw new IllegalArgumentException("actionCode must not be null or blank");
      }
    }
  }

  public record FftPeak(
      double dominantFrequencyHz,
      double peakMagnitude,
      double averageMagnitude,
      double peakToAverageRatio,
      int dominantBin) {}

  public record BehaviorFingerprint(
      long accountId,
      int eventCount,
      double iaiMeanMs,
      double iaiVarianceMs,
      double iaiEntropyBits,
      FftPeak fftPeak,
      Map<String, Integer> trigramCounts,
      double[] hourlyActivity,
      double continuousActiveHourRatio,
      TimestampResolution resolution,
      boolean subSecondMetricsAvailable) {
    public BehaviorFingerprint {
      Objects.requireNonNull(fftPeak, "fftPeak must not be null");
      trigramCounts = Map.copyOf(Objects.requireNonNull(trigramCounts, "trigramCounts must not be null"));
      if (hourlyActivity == null || hourlyActivity.length != HOURS_PER_DAY) {
        throw new IllegalArgumentException("hourlyActivity must have length 24");
      }
      hourlyActivity = Arrays.copyOf(hourlyActivity, HOURS_PER_DAY);
      Objects.requireNonNull(resolution, "resolution must not be null");
    }

    public BehaviorFingerprint(
        long accountId,
        int eventCount,
        double iaiMeanMs,
        double iaiVarianceMs,
        double iaiEntropyBits,
        FftPeak fftPeak,
        Map<String, Integer> trigramCounts,
        double[] hourlyActivity,
        double continuousActiveHourRatio) {
      this(
          accountId,
          eventCount,
          iaiMeanMs,
          iaiVarianceMs,
          iaiEntropyBits,
          fftPeak,
          trigramCounts,
          hourlyActivity,
          continuousActiveHourRatio,
          TimestampResolution.MILLISECOND_LEVEL,
          true);
    }

    @Override
    public double[] hourlyActivity() {
      return Arrays.copyOf(hourlyActivity, HOURS_PER_DAY);
    }
  }

  private record IaiStats(double meanMs, double varianceMs, double entropyBits) {}

  private record HourlyStats(double[] normalizedVector, double continuousActiveRatio) {}

  public static BehaviorFingerprint extract(long accountId, List<ActionEvent> events) {
    return extract(accountId, events, ZoneOffset.UTC, TimestampResolution.MILLISECOND_LEVEL);
  }

  public static BehaviorFingerprint extract(
      long accountId, List<ActionEvent> events, ZoneOffset zoneOffset) {
    return extract(accountId, events, zoneOffset, TimestampResolution.MILLISECOND_LEVEL);
  }

  public static BehaviorFingerprint extract(AccountTelemetry telemetry) {
    return extract(telemetry, ZoneOffset.UTC);
  }

  public static BehaviorFingerprint extract(AccountTelemetry telemetry, ZoneOffset zoneOffset) {
    Objects.requireNonNull(telemetry, "telemetry must not be null");
    return extract(telemetry.accountId(), telemetry.events(), zoneOffset, telemetry.resolution());
  }

  public static BehaviorFingerprint extract(
      long accountId,
      List<ActionEvent> events,
      ZoneOffset zoneOffset,
      TimestampResolution resolution) {
    Objects.requireNonNull(events, "events must not be null");
    Objects.requireNonNull(zoneOffset, "zoneOffset must not be null");
    Objects.requireNonNull(resolution, "resolution must not be null");
    boolean subSecondAvailable = resolution == TimestampResolution.MILLISECOND_LEVEL;
    if (events.isEmpty()) {
      double emptyEntropy = subSecondAvailable ? 0.0 : Double.NaN;
      return new BehaviorFingerprint(
          accountId,
          0,
          0.0,
          0.0,
          emptyEntropy,
          EMPTY_FFT_PEAK,
          Map.of(),
          new double[HOURS_PER_DAY],
          0.0,
          resolution,
          subSecondAvailable);
    }
    List<ActionEvent> sorted = new ArrayList<>(events);
    sorted.sort(Comparator.comparingLong(ActionEvent::timestampMs));
    IaiStats iai = computeIaiStats(sorted, subSecondAvailable);
    FftPeak peak = subSecondAvailable ? computeFftPeak(sorted) : EMPTY_FFT_PEAK;
    Map<String, Integer> trigrams = extractTrigrams(sorted);
    HourlyStats hourly = computeHourlyStats(sorted, zoneOffset);
    return new BehaviorFingerprint(
        accountId,
        sorted.size(),
        iai.meanMs(),
        iai.varianceMs(),
        iai.entropyBits(),
        peak,
        trigrams,
        hourly.normalizedVector(),
        hourly.continuousActiveRatio(),
        resolution,
        subSecondAvailable);
  }

  public static double trigramCosineSimilarity(
      Map<String, Integer> left, Map<String, Integer> right) {
    if (left == null || right == null || left.isEmpty() || right.isEmpty()) {
      return 0.0;
    }
    double dot = 0.0;
    double leftNormSq = 0.0;
    for (Map.Entry<String, Integer> entry : left.entrySet()) {
      int lv = entry.getValue();
      leftNormSq += (double) lv * lv;
      Integer rv = right.get(entry.getKey());
      if (rv != null) {
        dot += (double) lv * rv;
      }
    }
    double rightNormSq = 0.0;
    for (int rv : right.values()) {
      rightNormSq += (double) rv * rv;
    }
    if (leftNormSq <= 0.0 || rightNormSq <= 0.0) {
      return 0.0;
    }
    return dot / (Math.sqrt(leftNormSq) * Math.sqrt(rightNormSq));
  }

  private static IaiStats computeIaiStats(
      List<ActionEvent> sorted, boolean computeSubSecondEntropy) {
    int intervalCount = sorted.size() - 1;
    if (intervalCount <= 0) {
      return new IaiStats(0.0, 0.0, computeSubSecondEntropy ? 0.0 : Double.NaN);
    }
    double[] deltas = new double[intervalCount];
    int[] buckets = computeSubSecondEntropy ? new int[IAI_BUCKET_COUNT] : null;
    double sum = 0.0;
    for (int i = 0; i < intervalCount; i++) {
      long delta = Math.max(0L, sorted.get(i + 1).timestampMs() - sorted.get(i).timestampMs());
      deltas[i] = delta;
      sum += delta;
      if (buckets != null) {
        int bucket = (int) Math.min(IAI_BUCKET_COUNT - 1L, delta / IAI_BUCKET_STEP_MS);
        buckets[bucket]++;
      }
    }
    double mean = sum / intervalCount;
    double sqDiffSum = 0.0;
    for (double delta : deltas) {
      double diff = delta - mean;
      sqDiffSum += diff * diff;
    }
    double variance = sqDiffSum / intervalCount;
    double entropy =
        buckets != null ? computeShannonEntropy(buckets, intervalCount) : Double.NaN;
    return new IaiStats(mean, variance, entropy);
  }

  private static double computeShannonEntropy(int[] buckets, int total) {
    double entropy = 0.0;
    double log2 = Math.log(2.0);
    for (int count : buckets) {
      if (count > 0) {
        double p = (double) count / total;
        entropy -= p * (Math.log(p) / log2);
      }
    }
    return entropy;
  }

  private static FftPeak computeFftPeak(List<ActionEvent> sorted) {
    if (sorted.size() < 2) {
      return new FftPeak(0.0, 0.0, 0.0, 0.0, 0);
    }
    long windowStartMs = selectDensestWindowStart(sorted);
    double[] real = new double[FFT_WINDOW_SIZE];
    double[] imag = new double[FFT_WINDOW_SIZE];
    for (ActionEvent event : sorted) {
      long offset = event.timestampMs() - windowStartMs;
      if (offset >= 0L) {
        long sampleIndex = offset / FFT_SAMPLE_STEP_MS;
        if (sampleIndex < FFT_WINDOW_SIZE) {
          real[(int) sampleIndex] += 1.0;
        }
      }
    }
    removeDcAndApplyHannWindow(real);
    fftInPlace(real, imag);
    return detectDominantPeak(real, imag);
  }

  private static long selectDensestWindowStart(List<ActionEvent> sorted) {
    long spanMs = (long) FFT_WINDOW_SIZE * FFT_SAMPLE_STEP_MS;
    long bestStart = sorted.get(0).timestampMs();
    int bestCount = 0;
    int right = 0;
    for (int left = 0; left < sorted.size(); left++) {
      long limit = sorted.get(left).timestampMs() + spanMs;
      while (right < sorted.size() && sorted.get(right).timestampMs() < limit) {
        right++;
      }
      int count = right - left;
      if (count > bestCount) {
        bestCount = count;
        bestStart = sorted.get(left).timestampMs();
      }
    }
    return bestStart;
  }

  private static void removeDcAndApplyHannWindow(double[] signal) {
    double sum = 0.0;
    for (double value : signal) {
      sum += value;
    }
    double mean = sum / signal.length;
    double denom = signal.length - 1.0;
    for (int i = 0; i < signal.length; i++) {
      double hann = 0.5 * (1.0 - Math.cos(2.0 * Math.PI * i / denom));
      signal[i] = (signal[i] - mean) * hann;
    }
  }

  static void fftInPlace(double[] real, double[] imag) {
    int n = real.length;
    if (n == 0 || (n & (n - 1)) != 0 || imag.length != n) {
      throw new IllegalArgumentException("FFT length must be a positive power of two");
    }
    bitReversePermute(real, imag, n);
    for (int len = 2; len <= n; len <<= 1) {
      double angle = -2.0 * Math.PI / len;
      double wLenRe = Math.cos(angle);
      double wLenIm = Math.sin(angle);
      for (int start = 0; start < n; start += len) {
        butterflyBlock(real, imag, start, len, wLenRe, wLenIm);
      }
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

  private static void butterflyBlock(
      double[] real, double[] imag, int start, int len, double wLenRe, double wLenIm) {
    int half = len >> 1;
    double wRe = 1.0;
    double wIm = 0.0;
    for (int k = 0; k < half; k++) {
      int even = start + k;
      int odd = even + half;
      double uRe = real[even];
      double uIm = imag[even];
      double vRe = real[odd] * wRe - imag[odd] * wIm;
      double vIm = real[odd] * wIm + imag[odd] * wRe;
      real[even] = uRe + vRe;
      imag[even] = uIm + vIm;
      real[odd] = uRe - vRe;
      imag[odd] = uIm - vIm;
      double nextRe = wRe * wLenRe - wIm * wLenIm;
      wIm = wRe * wLenIm + wIm * wLenRe;
      wRe = nextRe;
    }
  }

  private static FftPeak detectDominantPeak(double[] real, double[] imag) {
    int half = real.length / 2;
    double[] magnitudes = new double[half];
    double magSum = 0.0;
    int bestBin = 1;
    double bestMag = -1.0;
    for (int k = 1; k < half; k++) {
      double mag = Math.hypot(real[k], imag[k]);
      magnitudes[k] = mag;
      magSum += mag;
      if (mag > bestMag) {
        bestMag = mag;
        bestBin = k;
      }
    }
    double avgMag = magSum / (half - 1);
    if (avgMag <= 0.0 || bestMag <= 0.0) {
      return new FftPeak(0.0, 0.0, 0.0, 0.0, 0);
    }
    int fundamentalBin = resolveFundamentalBin(magnitudes, bestBin, bestMag);
    double peakMag = magnitudes[fundamentalBin];
    double freqHz = fundamentalBin * FFT_SAMPLE_RATE_HZ / real.length;
    return new FftPeak(freqHz, peakMag, avgMag, peakMag / avgMag, fundamentalBin);
  }

  private static int resolveFundamentalBin(double[] magnitudes, int peakBin, double peakMag) {
    double threshold = peakMag * SUBHARMONIC_RATIO_THRESHOLD;
    for (int divisor = 4; divisor >= 2; divisor--) {
      int center = (int) Math.round((double) peakBin / divisor);
      if (center < 1) {
        continue;
      }
      int localBest = findLocalBestBin(magnitudes, center);
      if (magnitudes[localBest] >= threshold) {
        return localBest;
      }
    }
    return peakBin;
  }

  private static int findLocalBestBin(double[] magnitudes, int center) {
    int lo = Math.max(1, center - 1);
    int hi = Math.min(magnitudes.length - 1, center + 1);
    int best = center;
    for (int k = lo; k <= hi; k++) {
      if (magnitudes[k] > magnitudes[best]) {
        best = k;
      }
    }
    return best;
  }

  private static Map<String, Integer> extractTrigrams(List<ActionEvent> sorted) {
    if (sorted.size() < 3) {
      return Collections.emptyMap();
    }
    Map<String, Integer> counts = new HashMap<>();
    for (int i = 0; i <= sorted.size() - 3; i++) {
      String key =
          sorted.get(i).actionCode()
              + "->"
              + sorted.get(i + 1).actionCode()
              + "->"
              + sorted.get(i + 2).actionCode();
      counts.merge(key, 1, Integer::sum);
    }
    return counts;
  }

  private static HourlyStats computeHourlyStats(List<ActionEvent> sorted, ZoneOffset zoneOffset) {
    int[] counts = new int[HOURS_PER_DAY];
    for (ActionEvent event : sorted) {
      int hour = Instant.ofEpochMilli(event.timestampMs()).atOffset(zoneOffset).getHour();
      counts[hour]++;
    }
    double[] vector = new double[HOURS_PER_DAY];
    double total = sorted.size();
    for (int h = 0; h < HOURS_PER_DAY; h++) {
      vector[h] = counts[h] / total;
    }
    int maxRun = longestCircularActiveRun(counts);
    return new HourlyStats(vector, (double) maxRun / HOURS_PER_DAY);
  }

  private static int longestCircularActiveRun(int[] counts) {
    int maxRun = 0;
    int currentRun = 0;
    for (int step = 0; step < HOURS_PER_DAY * 2; step++) {
      if (counts[step % HOURS_PER_DAY] > 0) {
        currentRun = Math.min(HOURS_PER_DAY, currentRun + 1);
        if (currentRun > maxRun) {
          maxRun = currentRun;
        }
      } else {
        currentRun = 0;
      }
    }
    return maxRun;
  }
}

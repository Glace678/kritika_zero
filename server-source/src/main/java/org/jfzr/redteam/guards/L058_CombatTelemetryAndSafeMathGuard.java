// 【模块职责】提供独立的鞭尸频次遥测、防溢出饱和治疗计算与暴击率滑窗异常检测胶囊。
// 【上游入口与下游输出】供 StageProjectileContact 与 FairPlayReportBridge 接线调用；输出结构化遥测报告、FairPlay Signal 与告警日志。
// 【线程模型与不变量】内部使用 ConcurrentHashMap 与单键同步锁保证线程安全并限制追踪上限；safeHealAfter 恒返回非负且不超 Long.MAX_VALUE。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 server-source/build.py 与 org.jfzr.redteam.fuzz.L058_CombatHitSpoofFuzzTest 验证边界。

package org.jfzr.redteam.guards;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.jfzr.fairplay.Signal;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Isolated anti-cheat telemetry and safe-math guard capsule for L058 audit findings:
 * corpse-hit telemetry (VULN-7), saturating heal arithmetic (VULN-4), and sliding-window
 * critical-hit anomaly detection.
 */
public final class L058_CombatTelemetryAndSafeMathGuard {
  private static final Logger log =
      LoggerFactory.getLogger(L058_CombatTelemetryAndSafeMathGuard.class);

  public static final long DEFAULT_CORPSE_GRACE_NANOS = TimeUnit.MILLISECONDS.toNanos(500L);
  public static final int DEFAULT_CORPSE_HIT_THRESHOLD = 5;
  public static final int DEFAULT_CRIT_WINDOW_SIZE = 50;
  public static final int DEFAULT_CRIT_MIN_SAMPLES = 30;
  public static final double DEFAULT_CRIT_Z_THRESHOLD = 4.0;
  public static final double DEFAULT_CRIT_MIN_EXCESS = 0.25;
  public static final double DEFAULT_CRIT_FULL_RATE_THRESHOLD = 0.98;
  public static final double DEFAULT_CRIT_EXPECTED_EXEMPT = 0.95;
  public static final double DEFAULT_CRIT_FULL_EXPECTED_CAP = 0.85;
  private static final int MAX_TRACKED_KEYS = 16_384;

  private static final L058_CombatTelemetryAndSafeMathGuard SHARED =
      new L058_CombatTelemetryAndSafeMathGuard();

  private final long corpseGraceNanos;
  private final int corpseHitThreshold;
  private final int critWindowSize;
  private final int critMinSamples;
  private final ConcurrentHashMap<Long, CorpseHitState> corpseStates = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<Integer, CritWindowState> critStates = new ConcurrentHashMap<>();

  public record CorpseHitReport(
      int attackerSerial,
      int targetSerial,
      long elapsedNanos,
      boolean withinGraceWindow,
      int postGraceHitCount,
      long tamperIncrement,
      long totalTamperCount,
      boolean telemetryEmitted,
      Signal signal) {}

  public record CritWindowReport(
      int charId,
      int sampleCount,
      int critCount,
      double observedRate,
      double expectedRate,
      double zScore,
      boolean alertTriggered,
      Signal signal) {}

  private static final class CorpseHitState {
    int postGraceHits;
    long totalTamperCount;
  }

  private static final class CritWindowState {
    final boolean[] ring;
    int cursor;
    int sampleCount;
    int critCount;

    CritWindowState(int capacity) {
      this.ring = new boolean[capacity];
    }

    void push(boolean crit) {
      if (sampleCount == ring.length) {
        if (ring[cursor]) {
          critCount--;
        }
      } else {
        sampleCount++;
      }
      ring[cursor] = crit;
      if (crit) {
        critCount++;
      }
      cursor = (cursor + 1) % ring.length;
    }
  }

  public L058_CombatTelemetryAndSafeMathGuard() {
    this(
        DEFAULT_CORPSE_GRACE_NANOS,
        DEFAULT_CORPSE_HIT_THRESHOLD,
        DEFAULT_CRIT_WINDOW_SIZE,
        DEFAULT_CRIT_MIN_SAMPLES);
  }

  public L058_CombatTelemetryAndSafeMathGuard(
      long corpseGraceNanos, int corpseHitThreshold, int critWindowSize, int critMinSamples) {
    if (corpseGraceNanos < 0L) {
      throw new IllegalArgumentException("corpseGraceNanos must be non-negative");
    }
    if (corpseHitThreshold < 1) {
      throw new IllegalArgumentException("corpseHitThreshold must be >= 1");
    }
    if (critWindowSize < 1 || critMinSamples < 1 || critMinSamples > critWindowSize) {
      throw new IllegalArgumentException("invalid crit sliding window configuration");
    }
    this.corpseGraceNanos = corpseGraceNanos;
    this.corpseHitThreshold = corpseHitThreshold;
    this.critWindowSize = critWindowSize;
    this.critMinSamples = critMinSamples;
  }

  public static L058_CombatTelemetryAndSafeMathGuard shared() {
    return SHARED;
  }

  /**
   * Records a hit packet targeting an already-dead actor.
   * Hits arriving within the post-death grace window (default 500ms) are ignored as normal
   * trailing hits; hits beyond the grace window increment the counter and emit risk telemetry
   * plus a tamper increment once the threshold is reached.
   */
  public CorpseHitReport recordCorpseHit(
      int attackerSerial, int targetSerial, long deathNanos, long hitNanos) {
    long elapsedNanos = safeElapsedNanos(deathNanos, hitNanos);
    if (elapsedNanos <= corpseGraceNanos) {
      return new CorpseHitReport(
          attackerSerial, targetSerial, elapsedNanos, true, 0, 0L, 0L, false, Signal.OK);
    }

    long key = packPairKey(attackerSerial, targetSerial);
    CorpseHitState state = obtainCorpseState(key);
    int hits;
    long tamperInc = 0L;
    long totalTamper;
    synchronized (state) {
      state.postGraceHits = satIncInt(state.postGraceHits);
      hits = state.postGraceHits;
      if (hits >= corpseHitThreshold) {
        tamperInc = 1L;
        state.totalTamperCount = satAddLong(state.totalTamperCount, 1L);
      }
      totalTamper = state.totalTamperCount;
    }

    boolean alert = tamperInc > 0L;
    Signal signal = Signal.OK;
    if (alert) {
      signal = new Signal(Signal.Kind.RATE, 55, hits, corpseHitThreshold, false);
      log.warn(
          "[L058][corpse-hit] attacker={} target={} elapsedMs={} postGraceHits={} totalTamper={}",
          attackerSerial,
          targetSerial,
          TimeUnit.NANOSECONDS.toMillis(elapsedNanos),
          hits,
          totalTamper);
    }
    return new CorpseHitReport(
        attackerSerial, targetSerial, elapsedNanos, false, hits, tamperInc, totalTamper, alert, signal);
  }

  /**
   * Overflow-safe replacement for {@code expected + (deltaHp - maxAllowed)} in heal validation.
   * Clamps negative bounds to zero and saturates upward at {@link Long#MAX_VALUE}.
   */
  public static long safeHealAfter(long expected, long deltaHp, long maxAllowed) {
    long safeExpected = Math.max(0L, expected);
    long safeMaxAllowed = Math.max(0L, maxAllowed);
    if (deltaHp <= 0L || deltaHp <= safeMaxAllowed) {
      return safeExpected;
    }
    long excess = deltaHp - safeMaxAllowed;
    if (excess > Long.MAX_VALUE - safeExpected) {
      return Long.MAX_VALUE;
    }
    return safeExpected + excess;
  }

  /**
   * Tracks per-character critical hit outcomes in a fixed sliding window and raises an alert
   * when sustained abnormal crit rates (such as 100% crit streaks) exceed statistical bounds.
   */
  public CritWindowReport recordCritOutcome(int charId, boolean crit, double expectedRate) {
    double clampedExpected = sanitizeRate(expectedRate);
    CritWindowState state = obtainCritState(charId);
    int samples;
    int crits;
    synchronized (state) {
      state.push(crit);
      samples = state.sampleCount;
      crits = state.critCount;
    }

    double observedRate = (double) crits / (double) samples;
    if (samples < critMinSamples || clampedExpected >= DEFAULT_CRIT_EXPECTED_EXEMPT) {
      return new CritWindowReport(
          charId, samples, crits, observedRate, clampedExpected, 0.0, false, Signal.OK);
    }

    double zScore = computeCritZScore(observedRate, clampedExpected, samples);
    boolean alert = isCritAnomalous(observedRate, clampedExpected, zScore);
    Signal signal = Signal.OK;
    if (alert) {
      signal = new Signal(Signal.Kind.RATE, 65, observedRate, clampedExpected, false);
      log.warn(
          "[L058][crit-anomaly] charId={} samples={} crits={} observed={} expected={} zScore={}",
          charId,
          samples,
          crits,
          String.format("%.4f", observedRate),
          String.format("%.4f", clampedExpected),
          String.format("%.2f", zScore));
    }
    return new CritWindowReport(
        charId, samples, crits, observedRate, clampedExpected, zScore, alert, signal);
  }

  public void reset() {
    corpseStates.clear();
    critStates.clear();
  }

  public void clearTarget(int attackerSerial, int targetSerial) {
    corpseStates.remove(packPairKey(attackerSerial, targetSerial));
  }

  public void clearCharacter(int charId) {
    critStates.remove(charId);
  }

  private CorpseHitState obtainCorpseState(long key) {
    CorpseHitState existing = corpseStates.get(key);
    if (existing != null) {
      return existing;
    }
    if (corpseStates.size() >= MAX_TRACKED_KEYS) {
      corpseStates.clear();
    }
    return corpseStates.computeIfAbsent(key, ignored -> new CorpseHitState());
  }

  private CritWindowState obtainCritState(int charId) {
    CritWindowState existing = critStates.get(charId);
    if (existing != null) {
      return existing;
    }
    if (critStates.size() >= MAX_TRACKED_KEYS) {
      critStates.clear();
    }
    return critStates.computeIfAbsent(charId, ignored -> new CritWindowState(critWindowSize));
  }

  private static double computeCritZScore(double observedRate, double expectedRate, int samples) {
    if (observedRate <= expectedRate) {
      return 0.0;
    }
    double p = Math.min(Math.max(expectedRate, 0.01), 0.99);
    double stdErr = Math.sqrt(p * (1.0 - p) / (double) samples);
    if (stdErr <= 0.0 || !Double.isFinite(stdErr)) {
      return 0.0;
    }
    return (observedRate - expectedRate) / stdErr;
  }

  private static boolean isCritAnomalous(double observedRate, double expectedRate, double zScore) {
    if (observedRate <= expectedRate) {
      return false;
    }
    boolean sustainedFullCrit =
        observedRate >= DEFAULT_CRIT_FULL_RATE_THRESHOLD
            && expectedRate <= DEFAULT_CRIT_FULL_EXPECTED_CAP;
    boolean statisticalOutlier =
        zScore >= DEFAULT_CRIT_Z_THRESHOLD
            && (observedRate - expectedRate) >= DEFAULT_CRIT_MIN_EXCESS;
    return sustainedFullCrit || statisticalOutlier;
  }

  private static double sanitizeRate(double expectedRate) {
    if (!Double.isFinite(expectedRate) || expectedRate <= 0.0) {
      return 0.0;
    }
    return Math.min(1.0, expectedRate);
  }

  private static long safeElapsedNanos(long deathNanos, long hitNanos) {
    if (hitNanos <= deathNanos) {
      return 0L;
    }
    if (deathNanos < 0L && hitNanos > Long.MAX_VALUE + deathNanos) {
      return Long.MAX_VALUE;
    }
    return hitNanos - deathNanos;
  }

  private static long packPairKey(int attackerSerial, int targetSerial) {
    return (((long) attackerSerial) << 32) | (targetSerial & 0xFFFF_FFFFL);
  }

  private static int satIncInt(int value) {
    return value == Integer.MAX_VALUE ? Integer.MAX_VALUE : value + 1;
  }

  private static long satAddLong(long a, long b) {
    if (b > Long.MAX_VALUE - a) {
      return Long.MAX_VALUE;
    }
    return a + b;
  }
}

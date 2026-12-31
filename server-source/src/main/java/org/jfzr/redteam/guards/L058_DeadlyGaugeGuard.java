// 【模块职责】为觉醒能量上报（OP_DEADLY_GAUGE）提供服务端战斗命中配额桶与时间窗频控防御胶囊。
// 【上游入口与下游输出】StageProjectileContact 注入命中配额，P12CombatReports.applyDeadlyGauge 核销并消费风控信号；不直接落库或修改原版上限。
// 【线程模型与不变量】ConcurrentHashMap.compute 按角色原子更新配额与频控窗口；切图/登出须调用 clear(charId) 释放条目；正向增量绝不超过已授配额与步长上限。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整配额系数或频控窗后须执行 python3 server-source/build.py 并运行 L058_CombatHitSpoofFuzzTest 全量用例。

package org.jfzr.redteam.guards;

import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.fairplay.Signal;

/**
 * L058 defense capsule closing VULN-5 (zero-combat / high-frequency awakening gauge spoofing on
 * opcode 32596 {@code OP_DEADLY_GAUGE}).
 */
public final class L058_DeadlyGaugeGuard {
  public static final long MAX_GAUGE_STEP = 100L;
  public static final long MIN_REPORT_INTERVAL_NANOS = 100_000_000L;
  public static final long WINDOW_DURATION_NANOS = 1_000_000_000L;
  public static final long MAX_GAUGE_GAIN_PER_WINDOW = 250L;
  public static final long QUOTA_TTL_NANOS = 15_000_000_000L;
  public static final long MAX_STORED_QUOTA = 300L;
  public static final long BASE_QUOTA_PER_HIT = 15L;
  public static final double DAMAGE_PER_BONUS_QUOTA = 500.0;
  public static final long MAX_DAMAGE_BONUS_PER_HIT = 35L;

  private static final double NANOS_PER_MS = 1_000_000.0;
  private static final ConcurrentHashMap<Integer, CharQuotaBucket> BUCKETS =
      new ConcurrentHashMap<>();

  public enum RejectReason {
    NONE,
    INVALID_CHARACTER,
    INVALID_GAUGE_RANGE,
    STEP_EXCEEDED,
    RATE_LIMIT_INTERVAL,
    RATE_LIMIT_WINDOW_CAP,
    INSUFFICIENT_HIT_QUOTA
  }

  public record ValidationResult(
      boolean allowed,
      long acceptedGauge,
      long consumedQuota,
      long remainingQuota,
      RejectReason rejectReason,
      boolean riskFlagged,
      Signal fairPlaySignal) {}

  private static final class CharQuotaBucket {
    long availableQuota;
    boolean hasHit;
    long lastHitNanos;
    boolean hasIncreaseReport;
    long lastIncreaseReportNanos;
    boolean hasWindow;
    long windowStartNanos;
    long windowGained;
  }

  private L058_DeadlyGaugeGuard() {}

  /**
   * Records an authoritative server-validated player combat hit and credits bounded awakening
   * gauge quota to the character's bucket.
   */
  public static void recordCombatHit(int charId, double authoritativeDamage, long nowNanos) {
    if (charId <= 0 || !Double.isFinite(authoritativeDamage) || authoritativeDamage <= 0.0) {
      return;
    }
    long grant = computeHitQuotaGrant(authoritativeDamage);
    BUCKETS.compute(
        charId,
        (id, existing) -> {
          CharQuotaBucket bucket = existing == null ? new CharQuotaBucket() : existing;
          expireStaleQuota(bucket, nowNanos);
          bucket.availableQuota = Math.min(MAX_STORED_QUOTA, bucket.availableQuota + grant);
          bucket.hasHit = true;
          bucket.lastHitNanos = nowNanos;
          return bucket;
        });
  }

  /**
   * Validates an incoming {@code OP_DEADLY_GAUGE} report against range, single-step, minimum
   * report interval, per-window gain cap, and server-issued combat hit quota.
   */
  public static ValidationResult validateAndConsume(
      int charId, long currentGauge, long reportedNewGauge, long maxGauge, long nowNanos) {
    long safeCurrent = Math.max(0L, currentGauge);
    if (charId <= 0) {
      return reject(safeCurrent, 0L, RejectReason.INVALID_CHARACTER, false, Signal.OK);
    }
    if (maxGauge <= 0L) {
      return reject(safeCurrent, 0L, RejectReason.INVALID_GAUGE_RANGE, false, Signal.OK);
    }
    if (currentGauge < 0L || reportedNewGauge < 0L || reportedNewGauge > maxGauge) {
      Signal sig = new Signal(Signal.Kind.RESOURCE, 40, Math.max(0L, reportedNewGauge), maxGauge, false);
      return reject(safeCurrent, availableQuota(charId, nowNanos), RejectReason.INVALID_GAUGE_RANGE, true, sig);
    }
    if (reportedNewGauge <= currentGauge) {
      long quota = availableQuota(charId, nowNanos);
      return new ValidationResult(true, reportedNewGauge, 0L, quota, RejectReason.NONE, false, Signal.OK);
    }
    long delta = reportedNewGauge - currentGauge;
    ValidationResult[] outcome = new ValidationResult[1];
    BUCKETS.compute(
        charId,
        (id, existing) -> {
          CharQuotaBucket bucket = existing == null ? new CharQuotaBucket() : existing;
          outcome[0] = evaluateIncrease(bucket, currentGauge, reportedNewGauge, delta, nowNanos);
          return bucket;
        });
    return outcome[0];
  }

  /** Clears per-character quota and rate-limit state on stage change or logout. */
  public static void clear(int charId) {
    if (charId > 0) {
      BUCKETS.remove(charId);
    }
  }

  /** Clears all tracked buckets (for test isolation or server shutdown). */
  public static void clearAll() {
    BUCKETS.clear();
  }

  /** Returns the character's currently unexpired hit quota without mutating state. */
  public static long availableQuota(int charId, long nowNanos) {
    if (charId <= 0) {
      return 0L;
    }
    long[] snapshot = {0L};
    BUCKETS.computeIfPresent(
        charId,
        (id, bucket) -> {
          expireStaleQuota(bucket, nowNanos);
          snapshot[0] = bucket.availableQuota;
          return bucket;
        });
    return snapshot[0];
  }

  static long computeHitQuotaGrant(double authoritativeDamage) {
    long damageBonus = (long) Math.floor(authoritativeDamage / DAMAGE_PER_BONUS_QUOTA);
    long clampedBonus = Math.min(MAX_DAMAGE_BONUS_PER_HIT, Math.max(0L, damageBonus));
    return BASE_QUOTA_PER_HIT + clampedBonus;
  }

  private static ValidationResult evaluateIncrease(
      CharQuotaBucket bucket,
      long currentGauge,
      long reportedNewGauge,
      long delta,
      long nowNanos) {
    expireStaleQuota(bucket, nowNanos);
    if (delta > MAX_GAUGE_STEP) {
      bucket.hasIncreaseReport = true;
      bucket.lastIncreaseReportNanos = nowNanos;
      Signal sig = new Signal(Signal.Kind.RESOURCE, 60, delta, MAX_GAUGE_STEP, false);
      return reject(currentGauge, bucket.availableQuota, RejectReason.STEP_EXCEEDED, true, sig);
    }
    if (isIntervalViolation(bucket, nowNanos)) {
      long elapsedNanos = nowNanos - bucket.lastIncreaseReportNanos;
      bucket.lastIncreaseReportNanos = nowNanos;
      Signal sig =
          new Signal(
              Signal.Kind.RATE,
              50,
              elapsedNanos / NANOS_PER_MS,
              MIN_REPORT_INTERVAL_NANOS / NANOS_PER_MS,
              false);
      return reject(currentGauge, bucket.availableQuota, RejectReason.RATE_LIMIT_INTERVAL, true, sig);
    }
    bucket.hasIncreaseReport = true;
    bucket.lastIncreaseReportNanos = nowNanos;
    refreshWindow(bucket, nowNanos);
    if (bucket.windowGained + delta > MAX_GAUGE_GAIN_PER_WINDOW) {
      Signal sig =
          new Signal(
              Signal.Kind.RATE, 60, bucket.windowGained + delta, MAX_GAUGE_GAIN_PER_WINDOW, false);
      return reject(
          currentGauge, bucket.availableQuota, RejectReason.RATE_LIMIT_WINDOW_CAP, true, sig);
    }
    if (bucket.availableQuota < delta) {
      Signal sig = new Signal(Signal.Kind.RESOURCE, 70, delta, bucket.availableQuota, false);
      return reject(
          currentGauge, bucket.availableQuota, RejectReason.INSUFFICIENT_HIT_QUOTA, true, sig);
    }
    bucket.availableQuota -= delta;
    bucket.windowGained += delta;
    return new ValidationResult(
        true, reportedNewGauge, delta, bucket.availableQuota, RejectReason.NONE, false, Signal.OK);
  }

  private static boolean isIntervalViolation(CharQuotaBucket bucket, long nowNanos) {
    if (!bucket.hasIncreaseReport || nowNanos < bucket.lastIncreaseReportNanos) {
      return false;
    }
    return nowNanos - bucket.lastIncreaseReportNanos < MIN_REPORT_INTERVAL_NANOS;
  }

  private static void refreshWindow(CharQuotaBucket bucket, long nowNanos) {
    if (!bucket.hasWindow
        || nowNanos < bucket.windowStartNanos
        || nowNanos - bucket.windowStartNanos >= WINDOW_DURATION_NANOS) {
      bucket.hasWindow = true;
      bucket.windowStartNanos = nowNanos;
      bucket.windowGained = 0L;
    }
  }

  private static void expireStaleQuota(CharQuotaBucket bucket, long nowNanos) {
    if (!bucket.hasHit || nowNanos < bucket.lastHitNanos) {
      return;
    }
    if (nowNanos - bucket.lastHitNanos > QUOTA_TTL_NANOS) {
      bucket.availableQuota = 0L;
    }
  }

  private static ValidationResult reject(
      long currentGauge,
      long remainingQuota,
      RejectReason reason,
      boolean riskFlagged,
      Signal signal) {
    return new ValidationResult(
        false, currentGauge, 0L, remainingQuota, reason, riskFlagged, signal);
  }
}

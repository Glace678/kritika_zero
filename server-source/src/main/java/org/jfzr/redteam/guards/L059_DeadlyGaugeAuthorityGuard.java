// 【模块职责】维护按角色隔离的 EX 觉醒槽权威账本，以服务端命中预算与单调时钟门禁拦截伪造 OP_DEADLY_GAUGE 上报。
// 【上游入口与下游输出】上游承接 CombatHandler.onHitReport 命中充能与 P12CombatReports.applyDeadlyGauge 客户端上报，下游输出结构化 ValidationResult 与消费结果。
// 【线程模型与不变量】基于 ConcurrentHashMap 按 characterId 原子更新账本，保证 0 <= authoritativeGauge <= 1000 且 authoritativeGauge + earnedHitBudget <= 1000。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后执行 python3 server-source/build.py 并运行 L059_SkillCooldownCancelFuzzTest 验证 0ms 刷槽与闭环用例。

package org.jfzr.redteam.guards;

import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * L059 security capsule: authoritative EX deadly-gauge hit-budget and monotonic-rate guard.
 *
 * <p>Prevents client-side 0ms EX gauge burst fills, forged {@code reportedOld} transitions,
 * negative deltas, and arbitrary client-initiated resets on {@code OP_DEADLY_GAUGE (32596)}.
 */
public final class L059_DeadlyGaugeAuthorityGuard {
  public static final long MIN_GAUGE = 0L;
  public static final long MAX_GAUGE = 1000L;
  public static final long MAX_REPORT_STEP = 100L;
  public static final long DEFAULT_GAIN_PER_HIT = 10L;
  public static final long DEFAULT_MIN_REPORT_INTERVAL_NANOS = 100_000_000L;

  private static final L059_DeadlyGaugeAuthorityGuard DEFAULT_INSTANCE =
      new L059_DeadlyGaugeAuthorityGuard(DEFAULT_MIN_REPORT_INTERVAL_NANOS, MAX_REPORT_STEP);

  private final long minReportIntervalNanos;
  private final long maxReportStep;
  private final ConcurrentHashMap<Integer, ServerGaugeLedger> ledgers = new ConcurrentHashMap<>();

  /** Explicit rejection reasons returned by client report or consumption checks. */
  public enum RejectReason {
    NONE,
    INVALID_CHARACTER_ID,
    GAUGE_OUT_OF_RANGE,
    INVALID_REPORTED_OLD,
    NEGATIVE_DELTA_OR_RESET_FORBIDDEN,
    STALE_OR_FORGED_OLD_GAUGE,
    NON_MONOTONIC_TIMESTAMP,
    REPORT_RATE_LIMITED,
    STEP_EXCEEDS_MAX,
    INSUFFICIENT_HIT_BUDGET,
    INVALID_CONSUME_COST,
    INSUFFICIENT_GAUGE
  }

  /** Immutable per-character authoritative gauge ledger snapshot. */
  public record ServerGaugeLedger(
      long authoritativeGauge,
      long earnedHitBudget,
      long lastReportNanos,
      boolean hasReported) {
    public static final ServerGaugeLedger EMPTY = new ServerGaugeLedger(0L, 0L, 0L, false);

    public long effectiveGauge() {
      return Math.min(MAX_GAUGE, authoritativeGauge + earnedHitBudget);
    }
  }

  /** Structured result for client OP_DEADLY_GAUGE validation. */
  public record ValidationResult(
      boolean accepted,
      RejectReason rejectReason,
      long authoritativeGauge,
      long remainingHitBudget) {
    public static ValidationResult accept(long authoritativeGauge, long remainingHitBudget) {
      return new ValidationResult(true, RejectReason.NONE, authoritativeGauge, remainingHitBudget);
    }

    public static ValidationResult reject(
        RejectReason reason, long authoritativeGauge, long remainingHitBudget) {
      Objects.requireNonNull(reason, "reason");
      return new ValidationResult(false, reason, authoritativeGauge, remainingHitBudget);
    }
  }

  /** Structured result for server-side EX gauge consumption. */
  public record ConsumeResult(boolean accepted, RejectReason rejectReason, long remainingGauge) {
    public static ConsumeResult accept(long remainingGauge) {
      return new ConsumeResult(true, RejectReason.NONE, remainingGauge);
    }

    public static ConsumeResult reject(RejectReason reason, long remainingGauge) {
      Objects.requireNonNull(reason, "reason");
      return new ConsumeResult(false, reason, remainingGauge);
    }
  }

  public L059_DeadlyGaugeAuthorityGuard() {
    this(DEFAULT_MIN_REPORT_INTERVAL_NANOS, MAX_REPORT_STEP);
  }

  public L059_DeadlyGaugeAuthorityGuard(long minReportIntervalNanos, long maxReportStep) {
    if (minReportIntervalNanos < 0L) {
      throw new IllegalArgumentException("minReportIntervalNanos must be >= 0");
    }
    if (maxReportStep <= 0L || maxReportStep > MAX_GAUGE) {
      throw new IllegalArgumentException("maxReportStep must be in [1, 1000]");
    }
    this.minReportIntervalNanos = minReportIntervalNanos;
    this.maxReportStep = maxReportStep;
  }

  public static L059_DeadlyGaugeAuthorityGuard defaultGuard() {
    return DEFAULT_INSTANCE;
  }

  /**
   * Records server-verified hits and adds earned EX gauge budget, clamped to {@code [0, 1000]}.
   *
   * @return updated effective authoritative gauge ({@code authoritativeGauge + earnedHitBudget})
   */
  public long recordAuthoritativeHit(int characterId, long hitCount, long gainPerHit) {
    if (characterId <= 0) {
      return 0L;
    }
    if (hitCount <= 0L || gainPerHit <= 0L) {
      return snapshot(characterId).effectiveGauge();
    }
    ServerGaugeLedger updated =
        ledgers.compute(
            characterId,
            (id, prev) -> applyHitBudget(prev == null ? ServerGaugeLedger.EMPTY : prev, hitCount, gainPerHit));
    return updated.effectiveGauge();
  }

  /** Validates a client OP_DEADLY_GAUGE report using {@link System#nanoTime()}. */
  public ValidationResult validateClientDeadlyGaugeReport(
      int characterId, long reportedOld, long reportedNew) {
    return validateClientDeadlyGaugeReport(characterId, reportedOld, reportedNew, System.nanoTime());
  }

  /** Validates a client OP_DEADLY_GAUGE report against hit budget and monotonic clock rate limit. */
  public ValidationResult validateClientDeadlyGaugeReport(
      int characterId, long reportedOld, long reportedNew, long nowNanos) {
    RejectReason precheck = precheckReportBounds(characterId, reportedOld, reportedNew);
    if (precheck != RejectReason.NONE) {
      ServerGaugeLedger cur = snapshot(characterId);
      return ValidationResult.reject(precheck, cur.authoritativeGauge(), cur.earnedHitBudget());
    }
    ValidationResult[] outcome = new ValidationResult[1];
    ledgers.compute(
        characterId,
        (id, prev) -> {
          ServerGaugeLedger base = prev == null ? ServerGaugeLedger.EMPTY : prev;
          RejectReason reason = evaluateAgainstLedger(base, reportedOld, reportedNew, nowNanos);
          if (reason != RejectReason.NONE) {
            outcome[0] =
                ValidationResult.reject(reason, base.authoritativeGauge(), base.earnedHitBudget());
            return prev;
          }
          long delta = reportedNew - base.authoritativeGauge();
          long remainingBudget = base.earnedHitBudget() - delta;
          ServerGaugeLedger next =
              new ServerGaugeLedger(reportedNew, remainingBudget, nowNanos, true);
          outcome[0] = ValidationResult.accept(reportedNew, remainingBudget);
          return next;
        });
    return outcome[0];
  }

  /**
   * Consumes EX gauge exclusively from the server-authoritative side (e.g. EX skill cast / special
   * attack start), reconciling any pending hit-earned budget before deduction.
   */
  public ConsumeResult consumeAuthoritativeGauge(int characterId, long cost) {
    if (characterId <= 0) {
      return ConsumeResult.reject(RejectReason.INVALID_CHARACTER_ID, 0L);
    }
    if (cost <= 0L || cost > MAX_GAUGE) {
      return ConsumeResult.reject(RejectReason.INVALID_CONSUME_COST, snapshot(characterId).effectiveGauge());
    }
    ConsumeResult[] outcome = new ConsumeResult[1];
    ledgers.compute(
        characterId,
        (id, prev) -> {
          ServerGaugeLedger base = prev == null ? ServerGaugeLedger.EMPTY : prev;
          long available = base.effectiveGauge();
          if (available < cost) {
            outcome[0] = ConsumeResult.reject(RejectReason.INSUFFICIENT_GAUGE, available);
            return prev;
          }
          long remaining = available - cost;
          outcome[0] = ConsumeResult.accept(remaining);
          return new ServerGaugeLedger(remaining, 0L, base.lastReportNanos(), base.hasReported());
        });
    return outcome[0];
  }

  public ServerGaugeLedger snapshot(int characterId) {
    if (characterId <= 0) {
      return ServerGaugeLedger.EMPTY;
    }
    return ledgers.getOrDefault(characterId, ServerGaugeLedger.EMPTY);
  }

  public void clearCharacter(int characterId) {
    if (characterId > 0) {
      ledgers.remove(characterId);
    }
  }

  private static ServerGaugeLedger applyHitBudget(
      ServerGaugeLedger base, long hitCount, long gainPerHit) {
    long remainingCapacity = MAX_GAUGE - base.effectiveGauge();
    if (remainingCapacity <= 0L) {
      return base;
    }
    long gain =
        hitCount > remainingCapacity / gainPerHit ? remainingCapacity : hitCount * gainPerHit;
    return new ServerGaugeLedger(
        base.authoritativeGauge(),
        base.earnedHitBudget() + gain,
        base.lastReportNanos(),
        base.hasReported());
  }

  private static RejectReason precheckReportBounds(
      int characterId, long reportedOld, long reportedNew) {
    if (characterId <= 0) {
      return RejectReason.INVALID_CHARACTER_ID;
    }
    if (reportedNew < MIN_GAUGE || reportedNew > MAX_GAUGE) {
      return RejectReason.GAUGE_OUT_OF_RANGE;
    }
    if (reportedOld < MIN_GAUGE || reportedOld > MAX_GAUGE) {
      return RejectReason.INVALID_REPORTED_OLD;
    }
    if (reportedNew < reportedOld) {
      return RejectReason.NEGATIVE_DELTA_OR_RESET_FORBIDDEN;
    }
    return RejectReason.NONE;
  }

  private RejectReason evaluateAgainstLedger(
      ServerGaugeLedger base, long reportedOld, long reportedNew, long nowNanos) {
    if (reportedNew < base.authoritativeGauge()) {
      return RejectReason.NEGATIVE_DELTA_OR_RESET_FORBIDDEN;
    }
    if (reportedOld != base.authoritativeGauge()) {
      return RejectReason.STALE_OR_FORGED_OLD_GAUGE;
    }
    if (base.hasReported()) {
      long elapsedNanos = nowNanos - base.lastReportNanos();
      if (elapsedNanos < 0L) {
        return RejectReason.NON_MONOTONIC_TIMESTAMP;
      }
      if (elapsedNanos < minReportIntervalNanos) {
        return RejectReason.REPORT_RATE_LIMITED;
      }
    }
    long delta = reportedNew - base.authoritativeGauge();
    if (delta > maxReportStep) {
      return RejectReason.STEP_EXCEEDS_MAX;
    }
    if (delta > base.earnedHitBudget()) {
      return RejectReason.INSUFFICIENT_HIT_BUDGET;
    }
    return RejectReason.NONE;
  }
}

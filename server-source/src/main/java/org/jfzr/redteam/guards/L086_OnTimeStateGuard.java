/* 【模块职责】提供 OnTime 状态机的纯静态守卫逻辑，涵盖事务内单调时钟激活、营业日隔离有效时长、领奖状态校验与断线暂停结算。
 * 【上游入口与下游输出】供 P12OnTimeAndPeriodEventService 与断线钩子在 runAtomic 事务内调用；返回不可变状态记录或布尔判定，不直接访问数据库。
 * 【线程模型与不变量】无共享可变状态、完全线程安全；调用方必须在写锁事务内采集 txNowMillis，严禁修改任何原版配置表或状态表 DDL。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更营业日边界或单调时钟规则后，编译并运行 org.jfzr.redteam.race.L086_OnTimeRaceTest 验证全部探针。
 */

package org.jfzr.redteam.guards;

import java.time.Instant;
import java.util.Objects;
import java.util.function.Function;
import org.jfzr.feature.DailyGrants;

/**
 * Pure-static, zero-conflict state machine guard capsule for {@code P12OnTimeAndPeriodEventService}.
 *
 * <p>Enforces in-transaction monotonic timestamps, 06:00 CST logical business-day scoping using the
 * existing {@code updated_at} column, {@code REMOVED} claim rejection, and disconnect pause
 * settlement without altering any existing table schema or production class.
 */
public final class L086_OnTimeStateGuard {
  public static final String STATUS_ACTIVE = "ACTIVE";
  public static final String STATUS_PAUSED = "PAUSED";
  public static final String STATUS_REMOVED = "REMOVED";

  private L086_OnTimeStateGuard() {}

  /** Immutable activation transition computed inside a write-locked transaction. */
  public record ActivationResolution(
      String status,
      long startedAtMs,
      long accumulatedSeconds,
      long updatedAtMs,
      boolean dayResetApplied,
      boolean staleClockClamped) {}

  /** Immutable disconnect-pause transition computed inside a write-locked transaction. */
  public record DisconnectPauseResolution(
      String status,
      long startedAtMs,
      long accumulatedSeconds,
      long updatedAtMs,
      boolean dayResetApplied) {}

  /** Resolves an epoch-millisecond timestamp to the 06:00 CST business day string ({@code YYYY-MM-DD}). */
  public static String resolveCstBusinessDay(long epochMillis) {
    return DailyGrants.businessDay(Instant.ofEpochMilli(epochMillis)).toString();
  }

  /**
   * Resolves the next {@code ACTIVE} state inside a write-locked transaction.
   *
   * <p>Resets accumulated seconds to zero if {@code prevUpdatedAtMs} belongs to a non-current
   * business day. Preserves {@code prevStartedAtMs} only when already {@code ACTIVE} on the same
   * business day; otherwise clamps the new start time to {@code Math.max(txNowMillis, prevUpdatedAtMs)}
   * so stale out-of-transaction timestamps cannot rewind {@code started_at_ms} into the past.
   */
  public static ActivationResolution resolveActivation(
      String prevStatus,
      long prevStartedAtMs,
      long prevAccumulatedSec,
      long prevUpdatedAtMs,
      long txNowMillis,
      String currentBusinessDayCst,
      Function<Long, String> businessDayResolver) {
    validateInputs(currentBusinessDayCst, businessDayResolver);
    long safeTxNow = Math.max(0L, txNowMillis);
    if (prevStatus == null) {
      return new ActivationResolution(STATUS_ACTIVE, safeTxNow, 0L, safeTxNow, false, false);
    }

    long safePrevAcc = Math.max(0L, prevAccumulatedSec);
    long safePrevUpdated = Math.max(0L, prevUpdatedAtMs);
    boolean sameDay = isSameBusinessDay(safePrevUpdated, currentBusinessDayCst, businessDayResolver);
    boolean staleClamped = safeTxNow < safePrevUpdated;
    long monotonicNow = Math.max(safeTxNow, safePrevUpdated);

    if (STATUS_ACTIVE.equals(prevStatus) && sameDay && prevStartedAtMs > 0L) {
      return new ActivationResolution(
          STATUS_ACTIVE, prevStartedAtMs, safePrevAcc, monotonicNow, false, staleClamped);
    }

    long dayScopedAcc = sameDay ? safePrevAcc : 0L;
    boolean dayReset = !sameDay;
    return new ActivationResolution(
        STATUS_ACTIVE, monotonicNow, dayScopedAcc, monotonicNow, dayReset, staleClamped);
  }

  /**
   * Computes effective online seconds scoped strictly to {@code currentBusinessDayCst}.
   *
   * <p>Returns {@code 0L} when the state is missing, {@code REMOVED}, unknown, or last updated on a
   * different business day. Uses {@link Math#addExact(long, long)} and non-negative clamping to
   * prevent clock-rollback underflow or silent integer overflow.
   */
  public static long computeDayScopedEffectiveSeconds(
      String status,
      long startedAtMs,
      long accumulatedSeconds,
      long updatedAtMs,
      String currentBusinessDayCst,
      long txNowMillis,
      Function<Long, String> businessDayResolver) {
    validateInputs(currentBusinessDayCst, businessDayResolver);
    if (!isTrackableStatus(status)) {
      return 0L;
    }
    if (!isSameBusinessDay(updatedAtMs, currentBusinessDayCst, businessDayResolver)) {
      return 0L;
    }
    long safeAcc = Math.max(0L, accumulatedSeconds);
    if (STATUS_ACTIVE.equals(status) && startedAtMs > 0L) {
      long elapsedSec = txNowMillis > startedAtMs ? (txNowMillis - startedAtMs) / 1000L : 0L;
      return Math.addExact(safeAcc, elapsedSec);
    }
    return safeAcc;
  }

  /**
   * Evaluates whether an OnTime event state is eligible to claim a reward tier.
   *
   * <p>Explicitly rejects {@code null}, {@code REMOVED}, and unrecognized statuses. When
   * {@code minOnlineSeconds > 0}, requires the current business day's effective online seconds to
   * meet or exceed {@code minOnlineSeconds}.
   */
  public static boolean isClaimEligible(
      String status,
      long startedAtMs,
      long accumulatedSeconds,
      long updatedAtMs,
      String currentBusinessDayCst,
      long txNowMillis,
      long minOnlineSeconds,
      Function<Long, String> businessDayResolver) {
    validateInputs(currentBusinessDayCst, businessDayResolver);
    if (!isTrackableStatus(status)) {
      return false;
    }
    if (minOnlineSeconds <= 0L) {
      return true;
    }
    long effectiveSeconds =
        computeDayScopedEffectiveSeconds(
            status,
            startedAtMs,
            accumulatedSeconds,
            updatedAtMs,
            currentBusinessDayCst,
            txNowMillis,
            businessDayResolver);
    return effectiveSeconds >= minOnlineSeconds;
  }

  /**
   * Computes the settled {@code PAUSED} state when a player session disconnects.
   *
   * <p>Settles same-day {@code ACTIVE} sessions into {@code PAUSED} with {@code startedAtMs = 0L},
   * preserving accumulated seconds for reconnect on the same business day. Cross-day stale states
   * are zeroed and paused.
   */
  public static DisconnectPauseResolution computeDisconnectPause(
      String status,
      long startedAtMs,
      long accumulatedSeconds,
      long updatedAtMs,
      String currentBusinessDayCst,
      long txNowMillis,
      Function<Long, String> businessDayResolver) {
    validateInputs(currentBusinessDayCst, businessDayResolver);
    long monotonicNow = Math.max(Math.max(0L, txNowMillis), Math.max(0L, updatedAtMs));
    if (status == null) {
      return new DisconnectPauseResolution(STATUS_PAUSED, 0L, 0L, monotonicNow, false);
    }
    if (STATUS_REMOVED.equals(status)) {
      return new DisconnectPauseResolution(STATUS_REMOVED, 0L, 0L, monotonicNow, false);
    }
    if (!isSameBusinessDay(updatedAtMs, currentBusinessDayCst, businessDayResolver)) {
      return new DisconnectPauseResolution(STATUS_PAUSED, 0L, 0L, monotonicNow, true);
    }
    long settledSec =
        computeDayScopedEffectiveSeconds(
            status,
            startedAtMs,
            accumulatedSeconds,
            updatedAtMs,
            currentBusinessDayCst,
            monotonicNow,
            businessDayResolver);
    return new DisconnectPauseResolution(STATUS_PAUSED, 0L, settledSec, monotonicNow, false);
  }

  private static boolean isTrackableStatus(String status) {
    return STATUS_ACTIVE.equals(status) || STATUS_PAUSED.equals(status);
  }

  private static boolean isSameBusinessDay(
      long updatedAtMs, String currentBusinessDayCst, Function<Long, String> businessDayResolver) {
    if (updatedAtMs <= 0L) {
      return false;
    }
    String prevDay = businessDayResolver.apply(updatedAtMs);
    return currentBusinessDayCst.equals(prevDay);
  }

  private static void validateInputs(
      String currentBusinessDayCst, Function<Long, String> businessDayResolver) {
    Objects.requireNonNull(businessDayResolver, "businessDayResolver");
    if (currentBusinessDayCst == null || currentBusinessDayCst.isBlank()) {
      throw new IllegalArgumentException("currentBusinessDayCst must be non-blank");
    }
  }
}

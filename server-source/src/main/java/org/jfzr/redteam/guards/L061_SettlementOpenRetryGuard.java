// 【模块职责】封装普通副本结算开局的瞬态库错分类、占坑回滚重试与任务事件后置编排契约。
// 【上游入口与下游输出】供 CombatActionRouter.settleOnOwner 与 StageSettlementSync.prepareAtomicOpen 解冻后接入，委托 StageCombatState.retrySettlement(claim) 回滚占坑。
// 【线程模型与不变量】无状态纯编排工具，线程安全；仅可重试存储异常触发 retrySettlement(claim)，仅开局成功后触发任务通关事件，配置错不误重试。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更异常分类或状态机回滚后运行 python3 server-source/build.py、python3 server-source/test.py --skip-probes 与 L061_SettlementTransientLockoutTest。

package org.jfzr.redteam.guards;

import java.sql.SQLException;
import java.util.IdentityHashMap;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.LongConsumer;
import org.jfzr.data.dao.StageSettlementDao;
import org.jfzr.protocol.StageCombatState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L061_SettlementOpenRetryGuard {
  private static final Logger log = LoggerFactory.getLogger(L061_SettlementOpenRetryGuard.class);
  private static final int MAX_CAUSE_DEPTH = 32;

  public enum FailureKind {
    RETRYABLE_STORAGE,
    NON_RETRYABLE_CONFIG,
    NON_RETRYABLE_OTHER
  }

  public enum Outcome {
    OPENED,
    RETRY_SCHEDULED,
    PERMANENT_FAILURE,
    ALREADY_RESERVED_OR_STALE
  }

  public record ExecutionResult(
      Outcome outcome,
      long claim,
      FailureKind failureKind,
      boolean questEventDispatched) {
    public boolean opened() {
      return outcome == Outcome.OPENED;
    }

    public boolean retryScheduled() {
      return outcome == Outcome.RETRY_SCHEDULED;
    }
  }

  private L061_SettlementOpenRetryGuard() {}

  /**
   * Classifies a settlement-open failure by walking its cause chain.
   *
   * <p>Configuration and argument validation errors ({@link StageSettlementDao.RewardConfigurationException}
   * and {@link IllegalArgumentException}) are strictly non-retryable. Transient storage errors
   * ({@link SQLException} directly or wrapped in {@link IllegalStateException} / {@link RuntimeException})
   * are retryable.
   */
  public static FailureKind classifyFailure(Throwable failure) {
    if (failure == null) {
      return FailureKind.NON_RETRYABLE_OTHER;
    }
    IdentityHashMap<Throwable, Boolean> visited = new IdentityHashMap<>();
    boolean sawSqlException = false;
    Throwable current = failure;
    int depth = 0;
    while (current != null && depth < MAX_CAUSE_DEPTH && visited.put(current, Boolean.TRUE) == null) {
      if (current instanceof StageSettlementDao.RewardConfigurationException
          || current instanceof IllegalArgumentException) {
        return FailureKind.NON_RETRYABLE_CONFIG;
      }
      if (current instanceof SQLException) {
        sawSqlException = true;
      }
      current = current.getCause();
      depth++;
    }
    if (sawSqlException) {
      return FailureKind.RETRYABLE_STORAGE;
    }
    return FailureKind.NON_RETRYABLE_OTHER;
  }

  public static boolean isRetryableStorageFailure(Throwable failure) {
    return classifyFailure(failure) == FailureKind.RETRYABLE_STORAGE;
  }

  public static boolean isNonRetryableFailure(Throwable failure) {
    return !isRetryableStorageFailure(failure);
  }

  /**
   * Reserves the settlement epoch on {@link StageCombatState}, runs standard dungeon settlement open,
   * rolls back the reservation via {@link StageCombatState#retrySettlement(long)} only on retryable
   * storage failures, and dispatches the quest stage clear event strictly after open succeeds.
   */
  public static ExecutionResult executeStandardSettlement(
      StageCombatState state,
      long epoch,
      Runnable openSettlement,
      Runnable publishQuestEvent) {
    Objects.requireNonNull(openSettlement, "openSettlement");
    return executeStandardSettlement(
        state,
        epoch,
        () -> {
          openSettlement.run();
          return true;
        },
        publishQuestEvent);
  }

  public static ExecutionResult executeStandardSettlement(
      StageCombatState state,
      long epoch,
      BooleanSupplier openSettlement,
      Runnable publishQuestEvent) {
    Objects.requireNonNull(state, "state");
    Objects.requireNonNull(openSettlement, "openSettlement");
    Objects.requireNonNull(publishQuestEvent, "publishQuestEvent");
    long claim = state.reserveSettlement(epoch);
    if (claim < 0) {
      return new ExecutionResult(Outcome.ALREADY_RESERVED_OR_STALE, -1L, null, false);
    }
    return executeClaimedSettlement(claim, openSettlement, state::retrySettlement, publishQuestEvent);
  }

  /**
   * Orchestrates an already-claimed settlement (for 1-line delegation after {@code reserveSettlement}
   * in {@code CombatActionRouter.settleOnOwner}).
   */
  public static ExecutionResult executeClaimedSettlement(
      long claim,
      Runnable openSettlement,
      LongConsumer retryCallback,
      Runnable publishQuestEvent) {
    Objects.requireNonNull(openSettlement, "openSettlement");
    return executeClaimedSettlement(
        claim,
        () -> {
          openSettlement.run();
          return true;
        },
        retryCallback,
        publishQuestEvent);
  }

  public static ExecutionResult executeClaimedSettlement(
      long claim,
      BooleanSupplier openSettlement,
      LongConsumer retryCallback,
      Runnable publishQuestEvent) {
    Objects.requireNonNull(openSettlement, "openSettlement");
    Objects.requireNonNull(retryCallback, "retryCallback");
    Objects.requireNonNull(publishQuestEvent, "publishQuestEvent");
    if (claim < 0) {
      return new ExecutionResult(Outcome.ALREADY_RESERVED_OR_STALE, -1L, null, false);
    }
    try {
      if (!openSettlement.getAsBoolean()) {
        return new ExecutionResult(
            Outcome.PERMANENT_FAILURE, claim, FailureKind.NON_RETRYABLE_CONFIG, false);
      }
    } catch (RuntimeException failure) {
      return handleOpenFailure(claim, failure, retryCallback);
    }
    publishQuestEvent.run();
    return new ExecutionResult(Outcome.OPENED, claim, null, true);
  }

  private static ExecutionResult handleOpenFailure(
      long claim, RuntimeException failure, LongConsumer retryCallback) {
    FailureKind kind = classifyFailure(failure);
    if (kind == FailureKind.RETRYABLE_STORAGE) {
      retryCallback.accept(claim);
      log.warn(
          "[settlement][L061] transient storage failure on claim={}; settlement rolled back to pending",
          claim,
          failure);
      return new ExecutionResult(Outcome.RETRY_SCHEDULED, claim, kind, false);
    }
    log.warn(
        "[settlement][L061] non-retryable failure ({}) on claim={}; settlement not retried",
        kind,
        claim,
        failure);
    return new ExecutionResult(Outcome.PERMANENT_FAILURE, claim, kind, false);
  }
}

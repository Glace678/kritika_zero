// 【模块职责】提供通关最短耗时风控裁决（含 0ms 拦截）与 G12 同步游标/竞技场计数一致性守卫。
// 【上游入口与下游输出】供 StageG12LifecycleBridge、StageRankingStore 与 StageGradedRewardStore 单行委托调用；输出 ClearTimeVerdict 与审计日志。
// 【线程模型与不变量】无状态纯函数与线程安全 SLF4J 日志；强制 minValidMs > 0 且 clearTimeMs >= minValidMs，明确拒绝 0ms 与异常极速记录。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 server-source/build.py 并执行 org.jfzr.redteam.fuzz.L061_StageClearLootFuzzTest_PR1178 验证 0ms/500ms/1000ms 边界。

package org.jfzr.redteam.guards;

import org.jfzr.feature.StageRankingStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L061_StageSettlementModeGuard_PR1178 {
  private static final Logger log = LoggerFactory.getLogger(L061_StageSettlementModeGuard_PR1178.class);

  public static final long DEFAULT_MIN_VALID_CLEAR_TIME_MS = StageRankingStore.MIN_VALID_CLEAR_TIME_MS;
  public static final long DEFAULT_MAX_VALID_CLEAR_TIME_MS = StageRankingStore.MAX_CLEAR_TIME_MS;

  private L061_StageSettlementModeGuard_PR1178() {}

  public enum ClearTimeRejectReason {
    NONE,
    INVALID_THRESHOLD,
    NEGATIVE_CLEAR_TIME,
    ZERO_CLEAR_TIME,
    BELOW_MIN_CLEAR_TIME,
    EXCEEDS_MAX_CLEAR_TIME
  }

  public record ClearTimeVerdict(
      boolean valid,
      long clearTimeMs,
      long minValidClearTimeMs,
      ClearTimeRejectReason rejectReason) {
    public boolean rejected() {
      return !valid;
    }
  }

  public static boolean isValidTimedClearMs(long clearTimeMs) {
    return isValidTimedClearMs(clearTimeMs, DEFAULT_MIN_VALID_CLEAR_TIME_MS);
  }

  public static boolean isValidTimedClearMs(long clearTimeMs, long minValidMs) {
    return evaluateClearTime(clearTimeMs, minValidMs).valid();
  }

  public static ClearTimeVerdict evaluateClearTime(long clearTimeMs) {
    return evaluateClearTime(clearTimeMs, DEFAULT_MIN_VALID_CLEAR_TIME_MS);
  }

  public static ClearTimeVerdict evaluateClearTime(long clearTimeMs, long minValidClearTimeMs) {
    if (minValidClearTimeMs <= 0L || minValidClearTimeMs > DEFAULT_MAX_VALID_CLEAR_TIME_MS) {
      return new ClearTimeVerdict(
          false, clearTimeMs, minValidClearTimeMs, ClearTimeRejectReason.INVALID_THRESHOLD);
    }
    if (clearTimeMs < 0L) {
      return new ClearTimeVerdict(
          false, clearTimeMs, minValidClearTimeMs, ClearTimeRejectReason.NEGATIVE_CLEAR_TIME);
    }
    if (clearTimeMs == 0L) {
      return new ClearTimeVerdict(
          false, clearTimeMs, minValidClearTimeMs, ClearTimeRejectReason.ZERO_CLEAR_TIME);
    }
    if (clearTimeMs < minValidClearTimeMs) {
      return new ClearTimeVerdict(
          false, clearTimeMs, minValidClearTimeMs, ClearTimeRejectReason.BELOW_MIN_CLEAR_TIME);
    }
    if (clearTimeMs > DEFAULT_MAX_VALID_CLEAR_TIME_MS) {
      return new ClearTimeVerdict(
          false, clearTimeMs, minValidClearTimeMs, ClearTimeRejectReason.EXCEEDS_MAX_CLEAR_TIME);
    }
    return new ClearTimeVerdict(
        true, clearTimeMs, minValidClearTimeMs, ClearTimeRejectReason.NONE);
  }

  public static ClearTimeVerdict auditAndEvaluateBridgeClear(
      int characterId, String runId, String stageId, long clearTimeMs) {
    return auditAndEvaluateBridgeClear(
        characterId, runId, stageId, clearTimeMs, DEFAULT_MIN_VALID_CLEAR_TIME_MS);
  }

  public static ClearTimeVerdict auditAndEvaluateBridgeClear(
      int characterId,
      String runId,
      String stageId,
      long clearTimeMs,
      long minValidClearTimeMs) {
    ClearTimeVerdict verdict = evaluateClearTime(clearTimeMs, minValidClearTimeMs);
    if (verdict.rejected()) {
      log.warn(
          "[L061][ClearTimeGuard] 拦截非法通关计时: characterId={} runId={} stageId={} clearTimeMs={} minValidMs={} reason={}",
          characterId,
          runId,
          stageId,
          clearTimeMs,
          minValidClearTimeMs,
          verdict.rejectReason());
    }
    return verdict;
  }

  public static boolean shouldAdvanceArenaCounter(
      boolean rankingAccepted, boolean cursorClaimed) {
    return rankingAccepted && cursorClaimed;
  }

  public static long toClearTimeMs(double clearTimeSec) {
    if (!Double.isFinite(clearTimeSec) || clearTimeSec <= 0.0) {
      return 0L;
    }
    double millis = clearTimeSec * 1000.0;
    if (millis > DEFAULT_MAX_VALID_CLEAR_TIME_MS) {
      return DEFAULT_MAX_VALID_CLEAR_TIME_MS + 1L;
    }
    return Math.max(1L, Math.round(millis));
  }
}

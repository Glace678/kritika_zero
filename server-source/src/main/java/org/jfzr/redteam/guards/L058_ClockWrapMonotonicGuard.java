// 【模块职责】单窗口单次回绕与单调窗口推进时钟防御胶囊，阻断 U32 高位重装与二次回绕抹除加速增量。
// 【上游入口与下游输出】接收服务端/客户端单调毫秒样本或接线钩子调用，输出不可变 Signal（OK 或 CLOCK）。
// 【线程模型与不变量】按单角色实例串行推进；单 6s 窗口最多允许一次合法 U32 回绕，高位回跳绝不污染 lastClient。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持与 MovementConsistencyValidator 同源常量及公式，改后运行 build.py 与 L058_ClockDoubleWrapFuzzTest。

package org.jfzr.redteam.guards;

import org.jfzr.fairplay.MovementConsistencyValidator.Transition;
import org.jfzr.fairplay.Signal;

/**
 * L058 单窗口单次 U32 回绕与单调窗口推进防御胶囊。
 *
 * <p>针对 {@code MovementConsistencyValidator.clock()}（169-225 行）与 {@code observe()}（381-384 行）
 * 的双次回绕抹除时钟加速漏洞，提供即插即用的独立状态机与最小接线钩子：
 * 1) 同一 6s 窗口内最多允许一次合法 U32 跨零回绕，二次回绕严禁覆写 {@code windowMaxClient} 并返回硬 CLOCK 信号；
 * 2) {@code windowWrapped == true} 后落入高位回绕保护带的样本严禁污染 {@code lastClient}，
 *    仅在 {@code <= 150ms} 真实跨零乱序窗口内按乱序记账，其余直接返回硬 CLOCK 信号；
 * 3) 完整保留原版单次 U32 跨零增量公式与 {@code STAGE_ENTRY} 切图重置语义，零误杀 49.7 天连续在线客户端。
 */
public final class L058_ClockWrapMonotonicGuard {
  public static final long MAX_CLIENT_REORDER_MS = 150L;
  public static final long MAX_CLOCK_ROLLBACK_MS = 1000L;
  public static final int MAX_REORDERS_PER_WINDOW = 6;
  public static final int MAX_MID_ROLLBACKS_PER_WINDOW = 2;
  public static final long LONG_DRIFT_WINDOW_MS = 30_000L;
  public static final long ROLLBACK_WINDOW_MS = 10_000L;
  public static final int MAX_ROLLBACKS_IN_WINDOW = 4;
  public static final long CLIENT_STALL_WINDOW_MS = 6_000L;
  public static final long CLOCK_WINDOW_MS = 6_000L;
  public static final long U32_WRAP_MOD = 1L << 32;
  public static final long U32_WRAP_MARGIN_MS = 60_000L;
  public static final long HIGH_WRAP_BAND_START = U32_WRAP_MOD - U32_WRAP_MARGIN_MS;
  public static final int MAX_WRAPS_PER_WINDOW = 1;

  private static final double CLOCK_DEBT_RATIO = 1.03;
  private static final double CLOCK_DEBT_DECAY_MS = 180.0;
  private static final double CLOCK_DEBT_THRESHOLD_MS = 1200.0;
  private static final double CLOCK_EXCESS_THRESHOLD_MS = 2500.0;
  private static final double CLOCK_DEBT_DECAY_RATE = 0.15;
  private static final int CLEAN_WINDOWS_FOR_DRIFT_DECAY = 2;
  private static final int WEIGHT_ISSUE = 65;
  private static final int WEIGHT_CRITICAL = 100;

  private long last = -1L;
  private long lastClient = -1L;
  private long start;
  private long clientStart;
  private long windowMaxClient;
  private boolean windowWrapped;
  private int windowWrapCount;
  private long longWindowDt;
  private long longWindowAdvanced;
  private long lastClientAdvanceAt = -1L;
  private long rollbackT0 = -1L;
  private long rollbackT1 = -1L;
  private long rollbackT2 = -1L;
  private double clockDebtMs;
  private double clockExcessMs;
  private int drift;
  private int reorderCount;
  private int midRollbackCount;
  private int cleanClockWindows;

  public static boolean isU32Wrap(long previous, long current) {
    if (previous < HIGH_WRAP_BAND_START || previous >= U32_WRAP_MOD) {
      return false;
    }
    if (current < 0L || current > U32_WRAP_MARGIN_MS) {
      return false;
    }
    long wrappedDelta = (current + U32_WRAP_MOD) - previous;
    return wrappedDelta >= 0L && wrappedDelta <= U32_WRAP_MARGIN_MS;
  }

  public static boolean isInHighWrapBand(long client) {
    return client >= HIGH_WRAP_BAND_START;
  }

  public static long preWrapReorderDistance(long currentLowClient, long delayedHighClient) {
    if (currentLowClient < 0L || currentLowClient > U32_WRAP_MARGIN_MS) {
      return -1L;
    }
    if (delayedHighClient < HIGH_WRAP_BAND_START || delayedHighClient >= U32_WRAP_MOD) {
      return -1L;
    }
    return (currentLowClient + U32_WRAP_MOD) - delayedHighClient;
  }

  public Signal observe(long at, long client) {
    return observe(at, client, Transition.NONE);
  }

  public Signal observe(long at, long client, Transition authorized) {
    if (at < 0L || client < 0L || authorized == null) {
      throw new IllegalArgumentException("clock");
    }
    if (last < 0L || authorized != Transition.NONE) {
      return handleTransition(at, client, authorized);
    }
    Signal timing = evaluateClock(at, client);
    if (!timing.allowedEvent()) {
      return timing;
    }
    last = at;
    if (shouldAdvanceLastClient(lastClient, client)) {
      lastClient = client;
      lastClientAdvanceAt = at;
    }
    return Signal.OK;
  }

  /**
   * 1 行接线钩子（供 {@code MovementConsistencyValidator.clock} 第 196-207 行调用）：
   * 在 {@code recordWindowClient} 之前校验单窗口单次回绕与高位保护带禁入不变量。
   */
  public Signal validateAndRecordWrap(long prevLastClient, long client, boolean wrapped) {
    if (wrapped) {
      if (windowWrapped || windowWrapCount >= MAX_WRAPS_PER_WINDOW) {
        return clockCritical(windowWrapCount + 1, MAX_WRAPS_PER_WINDOW);
      }
      windowWrapped = true;
      windowWrapCount = 1;
      return Signal.OK;
    }
    if (windowWrapped && isInHighWrapBand(client)) {
      long preWrapRollback = preWrapReorderDistance(prevLastClient, client);
      if (preWrapRollback > 0L && preWrapRollback <= MAX_CLIENT_REORDER_MS) {
        return Signal.OK;
      }
      return clockCritical(client, HIGH_WRAP_BAND_START - 1L);
    }
    return Signal.OK;
  }

  /**
   * 1 行接线钩子（供 {@code MovementConsistencyValidator.observe} 第 381-384 行调用）：
   * 禁止已回绕窗口内的高位时间戳污染 {@code lastClient}。
   */
  public boolean shouldAdvanceLastClient(long prevLastClient, long client) {
    if (windowWrapped && isInHighWrapBand(client)) {
      return false;
    }
    if (isU32Wrap(prevLastClient, client)) {
      return windowWrapCount <= MAX_WRAPS_PER_WINDOW;
    }
    return client > prevLastClient;
  }

  /** 1 行接线钩子：在 6s 窗口滚动或 {@code STAGE_ENTRY} 切图时重置窗口回绕状态。 */
  public void resetWindow() {
    windowWrapped = false;
    windowWrapCount = 0;
  }

  public void reset() {
    last = -1L;
    lastClient = -1L;
    start = 0L;
    clientStart = 0L;
    windowMaxClient = 0L;
    resetWindow();
    longWindowDt = 0L;
    longWindowAdvanced = 0L;
    lastClientAdvanceAt = -1L;
    rollbackT0 = -1L;
    rollbackT1 = -1L;
    rollbackT2 = -1L;
    clockDebtMs = 0.0;
    clockExcessMs = 0.0;
    drift = 0;
    reorderCount = 0;
    midRollbackCount = 0;
    cleanClockWindows = 0;
  }

  public boolean isWindowWrapped() {
    return windowWrapped;
  }

  public int windowWrapCount() {
    return windowWrapCount;
  }

  public long windowMaxClient() {
    return windowMaxClient;
  }

  public long lastClient() {
    return lastClient;
  }

  public long clientStart() {
    return clientStart;
  }

  public int reorderCount() {
    return reorderCount;
  }

  private Signal handleTransition(long at, long client, Transition authorized) {
    if (last >= 0L && at < last) {
      return clockIssue(at, last);
    }
    if (last < 0L || authorized == Transition.STAGE_ENTRY) {
      initializeBaseline(at, client);
      return Signal.OK;
    }
    boolean wrapped = isU32Wrap(lastClient, client);
    Signal wrapSignal = validateAndRecordWrap(lastClient, client, wrapped);
    if (!wrapSignal.allowedEvent()) {
      return wrapSignal;
    }
    recordWindowClient(client, wrapped);
    last = at;
    if (shouldAdvanceLastClient(lastClient, client)) {
      lastClient = client;
      lastClientAdvanceAt = at;
    }
    return Signal.OK;
  }

  private void initializeBaseline(long at, long client) {
    start = at;
    clientStart = client;
    windowMaxClient = client;
    resetWindow();
    drift = 0;
    reorderCount = 0;
    midRollbackCount = 0;
    longWindowDt = 0L;
    longWindowAdvanced = 0L;
    clockDebtMs = 0.0;
    clockExcessMs = 0.0;
    cleanClockWindows = 0;
    rollbackT0 = -1L;
    rollbackT1 = -1L;
    rollbackT2 = -1L;
    last = at;
    lastClient = client;
    lastClientAdvanceAt = at;
  }

  private Signal evaluateClock(long at, long client) {
    if (at < last) {
      return clockIssue(at - last, 0.0);
    }
    if (windowWrapped && isInHighWrapBand(client)) {
      return handlePostWrapHighBandSample(at, client);
    }
    boolean wrapped = false;
    if (client < lastClient) {
      Signal backward = evaluateBackwardSample(at, client);
      if (!backward.allowedEvent()) {
        return backward;
      }
      wrapped = isU32Wrap(lastClient, client);
    }
    recordWindowClient(client, wrapped);
    return evaluateClockWindow(at, client);
  }

  private Signal handlePostWrapHighBandSample(long at, long client) {
    long preWrapRollback = preWrapReorderDistance(lastClient, client);
    if (preWrapRollback > 0L && preWrapRollback <= MAX_CLIENT_REORDER_MS) {
      Signal reorderSignal = evaluateRollbackDistance(at, preWrapRollback);
      if (!reorderSignal.allowedEvent()) {
        return reorderSignal;
      }
      return evaluateClockWindow(at, lastClient);
    }
    return clockCritical(client, HIGH_WRAP_BAND_START - 1L);
  }

  private Signal evaluateBackwardSample(long at, long client) {
    if (isU32Wrap(lastClient, client)) {
      if (windowWrapped || windowWrapCount >= MAX_WRAPS_PER_WINDOW) {
        return clockCritical(windowWrapCount + 1, MAX_WRAPS_PER_WINDOW);
      }
      windowWrapped = true;
      windowWrapCount = 1;
      return Signal.OK;
    }
    return evaluateRollbackDistance(at, lastClient - client);
  }

  private Signal evaluateRollbackDistance(long at, long rollback) {
    if (rollback > MAX_CLOCK_ROLLBACK_MS) {
      return clockIssue(-rollback, 0.0);
    }
    if (rollbackT2 >= 0L && at - rollbackT2 <= ROLLBACK_WINDOW_MS) {
      return clockIssue(MAX_ROLLBACKS_IN_WINDOW, MAX_ROLLBACKS_IN_WINDOW - 1);
    }
    rollbackT2 = rollbackT1;
    rollbackT1 = rollbackT0;
    rollbackT0 = at;
    if (lastClientAdvanceAt >= 0L && at - lastClientAdvanceAt >= CLIENT_STALL_WINDOW_MS) {
      return clockIssue(at - lastClientAdvanceAt, CLIENT_STALL_WINDOW_MS);
    }
    if (rollback <= MAX_CLIENT_REORDER_MS) {
      reorderCount++;
      if (reorderCount > MAX_REORDERS_PER_WINDOW) {
        return clockIssue(reorderCount, MAX_REORDERS_PER_WINDOW);
      }
      return Signal.OK;
    }
    midRollbackCount++;
    if (midRollbackCount >= MAX_MID_ROLLBACKS_PER_WINDOW) {
      return clockIssue(-rollback, 0.0);
    }
    return Signal.OK;
  }

  private void recordWindowClient(long client, boolean wrapped) {
    if (wrapped) {
      windowWrapped = true;
      windowMaxClient = client;
      return;
    }
    if (client > windowMaxClient && (!windowWrapped || client < HIGH_WRAP_BAND_START)) {
      windowMaxClient = client;
    }
  }

  private long computeAdvanced(long effectiveClient) {
    if (!windowWrapped && effectiveClient >= clientStart) {
      return effectiveClient - clientStart;
    }
    if (windowWrapped || (clientStart < U32_WRAP_MOD && effectiveClient < U32_WRAP_MOD)) {
      return (effectiveClient + U32_WRAP_MOD) - clientStart;
    }
    return effectiveClient - clientStart;
  }

  private Signal evaluateClockWindow(long at, long client) {
    long dt = at - start;
    if (dt < CLOCK_WINDOW_MS) {
      return Signal.OK;
    }
    long effectiveClient = windowWrapped ? windowMaxClient : Math.max(client, windowMaxClient);
    long advanced = computeAdvanced(effectiveClient);
    start = at;
    clientStart = effectiveClient;
    windowMaxClient = effectiveClient;
    resetWindow();
    reorderCount = 0;
    midRollbackCount = 0;

    if (advanced > 2.0 * dt + 500L) {
      return clockCritical((double) advanced / dt, 2.0);
    }
    return evaluateDriftAndLongWindow(dt, advanced);
  }

  private Signal evaluateDriftAndLongWindow(long dt, long advanced) {
    double excess = advanced - (1.06 * dt + 300.0);
    if (excess > 0.0) {
      drift++;
      cleanClockWindows = 0;
      clockExcessMs += excess;
    } else {
      cleanClockWindows++;
      clockExcessMs = Math.max(0.0, clockExcessMs - CLOCK_DEBT_DECAY_RATE * dt);
      if (cleanClockWindows >= CLEAN_WINDOWS_FOR_DRIFT_DECAY && clockExcessMs <= 0.0) {
        drift = Math.max(0, drift - 1);
      }
    }
    double debtExcess = advanced - CLOCK_DEBT_RATIO * dt;
    if (debtExcess > 0.0) {
      clockDebtMs += debtExcess;
    } else {
      clockDebtMs = Math.max(0.0, clockDebtMs - CLOCK_DEBT_DECAY_MS);
    }
    if (drift >= 2
        || clockDebtMs >= CLOCK_DEBT_THRESHOLD_MS
        || clockExcessMs >= CLOCK_EXCESS_THRESHOLD_MS) {
      return clockCritical((double) advanced / dt, 1.06);
    }
    return evaluateLongWindow(dt, advanced);
  }

  private Signal evaluateLongWindow(long dt, long advanced) {
    longWindowDt += dt;
    longWindowAdvanced += Math.max(0L, advanced);
    if (longWindowDt >= LONG_DRIFT_WINDOW_MS) {
      long totalDt = longWindowDt;
      long totalAdvanced = longWindowAdvanced;
      longWindowDt = 0L;
      longWindowAdvanced = 0L;
      if (totalAdvanced > 1.06 * totalDt + 600.0) {
        return clockCritical((double) totalAdvanced / totalDt, 1.06);
      }
    }
    return Signal.OK;
  }

  private static Signal clockIssue(double observed, double allowed) {
    return new Signal(Signal.Kind.CLOCK, WEIGHT_ISSUE, observed, allowed, false);
  }

  private static Signal clockCritical(double observed, double allowed) {
    return new Signal(Signal.Kind.CLOCK, WEIGHT_CRITICAL, observed, allowed, true);
  }
}

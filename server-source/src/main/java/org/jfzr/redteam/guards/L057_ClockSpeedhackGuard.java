// 【模块职责】独立滑动窗口时钟守卫胶囊，检测变速齿轮脉冲、轻度超频与微回退时钟冻结。
// 【上游入口与下游输出】接收服务端/客户端单调毫秒样本，输出不可变 Signal（OK 或 CLOCK）。
// 【线程模型与不变量】按单角色实例串行调用；绝不因微回退跳过 6s 漂移窗口核验，不修改业务状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持阈值与窗口常量一致，改后运行 build.py 与 MovementTeleportFuzzTest。

package org.jfzr.redteam.guards;

import java.util.ArrayDeque;
import org.jfzr.fairplay.MovementConsistencyValidator.Transition;
import org.jfzr.fairplay.Signal;

/**
 * L057 防变速齿轮与微回退时钟守卫胶囊。
 *
 * <p>针对 {@code MovementConsistencyValidator.clock()} 的两处绕过提供无冲突替代校验：
 * 1) 严格执行 150ms 乱序回退上限与 10s 滑动回退计数，且绝不跳过 6s 漂移/冻结窗口核验；
 * 2) 维护 30s 跨窗口累计漏桶与衰减积分，拦截单窗严重脉冲（>1.5x+300ms）与轻度交替超频。
 */
public final class L057_ClockSpeedhackGuard {
  public static final long MAX_CLIENT_REORDER_MS = 150L;
  public static final long ROLLBACK_WINDOW_MS = 10_000L;
  public static final int MAX_ROLLBACKS_PER_WINDOW = 3;

  public static final long SHORT_WINDOW_MS = 6_000L;
  public static final long LONG_WINDOW_MS = 30_000L;
  public static final long LONG_WINDOW_MIN_SERVER_MS = 12_000L;

  public static final double SEVERE_SPEED_RATIO = 1.50;
  public static final double MILD_SPEED_RATIO = 1.06;
  public static final double SHORT_WINDOW_MARGIN_MS = 300.0;
  public static final double LONG_WINDOW_MARGIN_MS = 450.0;
  public static final double MIN_FREEZE_RATIO = 0.25;

  public static final double DRIFT_TRIGGER_THRESHOLD = 2.0;
  public static final double DRIFT_NORMAL_DECAY = 0.5;

  private static final int WEIGHT_ROLLBACK = 65;
  private static final int WEIGHT_FREEZE = 75;
  private static final int WEIGHT_LONG_WINDOW = 85;
  private static final int WEIGHT_CRITICAL = 100;

  private static final long U32_WRAP_MOD = 1L << 32;
  private static final long U32_WRAP_MARGIN_MS = 60_000L;

  private record WindowSlice(long endServerMs, long serverDeltaMs, long clientDeltaMs) {}

  private final ArrayDeque<Long> rollbackTimestamps = new ArrayDeque<>();
  private final ArrayDeque<WindowSlice> longWindowSlices = new ArrayDeque<>();

  private long lastServerMs = -1L;
  private long lastRawClientMs = -1L;
  private long lastEffectiveClientMs = -1L;
  private long wrapOffset = 0L;

  private long windowStartServerMs = 0L;
  private long windowStartClientMs = 0L;
  private long totalServerDeltaMs = 0L;
  private long totalClientDeltaMs = 0L;

  private double driftIntegral = 0.0;
  private double lastWindowRatio = 1.0;

  public Signal observe(long serverAtMs, long clientMs) {
    return observe(serverAtMs, clientMs, Transition.NONE);
  }

  public Signal observe(long serverAtMs, long clientMs, Transition transition) {
    if (serverAtMs < 0L || clientMs < 0L || transition == null) {
      throw new IllegalArgumentException("clock");
    }
    if (lastServerMs >= 0L && serverAtMs < lastServerMs) {
      return clockIssue(WEIGHT_ROLLBACK, serverAtMs - lastServerMs, 0.0);
    }
    if (lastServerMs < 0L || transition == Transition.STAGE_ENTRY) {
      initializeBaseline(serverAtMs, clientMs);
      return Signal.OK;
    }

    long effectiveClientMs = resolveEffectiveClientMs(clientMs);
    lastServerMs = serverAtMs;

    if (effectiveClientMs < lastEffectiveClientMs) {
      return handleClientRollback(serverAtMs, effectiveClientMs);
    }

    lastRawClientMs = clientMs;
    lastEffectiveClientMs = effectiveClientMs;
    return evaluateShortWindow(serverAtMs, effectiveClientMs);
  }

  public void reset() {
    rollbackTimestamps.clear();
    longWindowSlices.clear();
    lastServerMs = -1L;
    lastRawClientMs = -1L;
    lastEffectiveClientMs = -1L;
    wrapOffset = 0L;
    windowStartServerMs = 0L;
    windowStartClientMs = 0L;
    totalServerDeltaMs = 0L;
    totalClientDeltaMs = 0L;
    driftIntegral = 0.0;
    lastWindowRatio = 1.0;
  }

  public double driftIntegral() {
    return driftIntegral;
  }

  public int recentRollbackCount() {
    return rollbackTimestamps.size();
  }

  public long totalServerDeltaMs() {
    return totalServerDeltaMs;
  }

  public long totalClientDeltaMs() {
    return totalClientDeltaMs;
  }

  public double lastWindowRatio() {
    return lastWindowRatio;
  }

  public static boolean isU32Wrap(long previous, long current) {
    if (previous < U32_WRAP_MOD - U32_WRAP_MARGIN_MS || previous >= U32_WRAP_MOD) {
      return false;
    }
    if (current < 0L || current > U32_WRAP_MARGIN_MS) {
      return false;
    }
    long wrappedDelta = (current + U32_WRAP_MOD) - previous;
    return wrappedDelta >= 0L && wrappedDelta <= U32_WRAP_MARGIN_MS;
  }

  private void initializeBaseline(long serverAtMs, long clientMs) {
    rollbackTimestamps.clear();
    longWindowSlices.clear();
    lastServerMs = serverAtMs;
    lastRawClientMs = clientMs;
    lastEffectiveClientMs = clientMs;
    wrapOffset = 0L;
    windowStartServerMs = serverAtMs;
    windowStartClientMs = clientMs;
    totalServerDeltaMs = 0L;
    totalClientDeltaMs = 0L;
    driftIntegral = 0.0;
    lastWindowRatio = 1.0;
  }

  private long resolveEffectiveClientMs(long clientMs) {
    if (isU32Wrap(lastRawClientMs, clientMs)) {
      wrapOffset += U32_WRAP_MOD;
      return clientMs + wrapOffset;
    }
    if (wrapOffset >= U32_WRAP_MOD && isPreWrapReorder(lastRawClientMs, clientMs)) {
      return clientMs + (wrapOffset - U32_WRAP_MOD);
    }
    return clientMs + wrapOffset;
  }

  private static boolean isPreWrapReorder(long previous, long current) {
    if (previous < 0L || previous > U32_WRAP_MARGIN_MS) {
      return false;
    }
    return current >= U32_WRAP_MOD - U32_WRAP_MARGIN_MS && current < U32_WRAP_MOD;
  }

  private Signal handleClientRollback(long serverAtMs, long effectiveClientMs) {
    long rollbackMs = lastEffectiveClientMs - effectiveClientMs;
    if (rollbackMs > MAX_CLIENT_REORDER_MS) {
      evaluateShortWindow(serverAtMs, effectiveClientMs);
      return clockIssue(WEIGHT_ROLLBACK, -rollbackMs, -MAX_CLIENT_REORDER_MS);
    }

    recordMinorRollback(serverAtMs);
    Signal windowSignal = evaluateShortWindow(serverAtMs, effectiveClientMs);
    if (!windowSignal.allowedEvent()) {
      return windowSignal;
    }
    if (rollbackTimestamps.size() > MAX_ROLLBACKS_PER_WINDOW) {
      return clockIssue(WEIGHT_ROLLBACK, rollbackTimestamps.size(), MAX_ROLLBACKS_PER_WINDOW);
    }
    return Signal.OK;
  }

  private void recordMinorRollback(long serverAtMs) {
    rollbackTimestamps.addLast(serverAtMs);
    long cutoff = serverAtMs - ROLLBACK_WINDOW_MS;
    while (!rollbackTimestamps.isEmpty() && rollbackTimestamps.peekFirst() < cutoff) {
      rollbackTimestamps.removeFirst();
    }
  }

  private Signal evaluateShortWindow(long serverAtMs, long effectiveClientMs) {
    long serverDelta = serverAtMs - windowStartServerMs;
    if (serverDelta < SHORT_WINDOW_MS) {
      return Signal.OK;
    }

    long clientDelta = effectiveClientMs - windowStartClientMs;
    double ratio = (double) clientDelta / serverDelta;
    lastWindowRatio = ratio;
    windowStartServerMs = serverAtMs;
    windowStartClientMs = effectiveClientMs;
    recordLongWindowSlice(serverAtMs, serverDelta, clientDelta);

    if (clientDelta > SEVERE_SPEED_RATIO * serverDelta + SHORT_WINDOW_MARGIN_MS) {
      driftIntegral += DRIFT_TRIGGER_THRESHOLD;
      return clockCritical(ratio, SEVERE_SPEED_RATIO);
    }
    if (clientDelta <= 0L || clientDelta < MIN_FREEZE_RATIO * serverDelta - SHORT_WINDOW_MARGIN_MS) {
      return clockIssue(WEIGHT_FREEZE, ratio, MIN_FREEZE_RATIO);
    }
    return evaluateMildAndLongWindow(serverDelta, clientDelta, ratio);
  }

  private Signal evaluateMildAndLongWindow(long serverDelta, long clientDelta, double ratio) {
    if (clientDelta > MILD_SPEED_RATIO * serverDelta + SHORT_WINDOW_MARGIN_MS) {
      driftIntegral += 1.0;
    } else {
      driftIntegral = Math.max(0.0, driftIntegral - DRIFT_NORMAL_DECAY);
    }

    if (driftIntegral >= DRIFT_TRIGGER_THRESHOLD) {
      return clockCritical(ratio, MILD_SPEED_RATIO);
    }
    if (totalServerDeltaMs >= LONG_WINDOW_MIN_SERVER_MS
        && totalClientDeltaMs > MILD_SPEED_RATIO * totalServerDeltaMs + LONG_WINDOW_MARGIN_MS) {
      double cumulativeRatio = (double) totalClientDeltaMs / totalServerDeltaMs;
      return clockIssue(WEIGHT_LONG_WINDOW, cumulativeRatio, MILD_SPEED_RATIO);
    }
    return Signal.OK;
  }

  private void recordLongWindowSlice(long serverAtMs, long serverDelta, long clientDelta) {
    longWindowSlices.addLast(new WindowSlice(serverAtMs, serverDelta, clientDelta));
    totalServerDeltaMs += serverDelta;
    totalClientDeltaMs += clientDelta;
    long cutoff = serverAtMs - LONG_WINDOW_MS;
    while (longWindowSlices.size() > 1 && longWindowSlices.peekFirst().endServerMs() < cutoff) {
      WindowSlice evicted = longWindowSlices.removeFirst();
      totalServerDeltaMs -= evicted.serverDeltaMs();
      totalClientDeltaMs -= evicted.clientDeltaMs();
    }
  }

  private static Signal clockIssue(int weight, double observed, double allowed) {
    return new Signal(Signal.Kind.CLOCK, weight, observed, allowed, false);
  }

  private static Signal clockCritical(double observed, double allowed) {
    return new Signal(Signal.Kind.CLOCK, WEIGHT_CRITICAL, observed, allowed, true);
  }
}

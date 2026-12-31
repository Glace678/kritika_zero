// 【模块职责】独立显式时间戳静态冻结守卫胶囊，检测持续冻结或极慢速客户端时钟并阻断干净窗衰减。
// 【上游入口与下游输出】接收显式时间戳标记、服务端/客户端单调毫秒及窗口移动包计数，输出不可变 Signal（OK 或 CLOCK）。
// 【线程模型与不变量】按单角色实例串行调用；无显式时间戳报文（clientTs < 0）恒跳过，挂机低包量（<4）不误杀。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持 6s 窗口、0.25 推进比与 4 包门槛一致，改后运行 build.py 与 L057_ClockFreezeFuzzTest。

package org.jfzr.redteam.guards;

import org.jfzr.fairplay.Signal;

/**
 * L057 显式时间戳静态冻结守卫胶囊。
 *
 * <p>针对 {@code MovementConsistencyValidator.java:141-215} 中 {@code CLIENT_STALL_WINDOW_MS}
 * 仅在严格倒退（{@code client < lastClient}）分支触发的 N06 缺陷，提供零冲突独立校验：
 * 1) 当 {@code hasExplicitClientTs == false}（如 {@code OP_DIRECTION_SYNC} 传入 {@code clientTs = -1L}）
 *    直接跳过，保证原地转身 0 误杀；
 * 2) 当窗口内有效移动包数 {@code < 4} 时仅重锚窗口基线，避免村庄静止挂机后首包误杀；
 * 3) 对携带显式时间戳的持续移动包，若 {@code serverDt >= 6000ms} 且客户端时间推进比 {@code < 0.25}
 *    （含恒定不变 {@code advanced == 0}），立即返回 {@code CLOCK} 告警并标记阻断干净窗衰减
 *    {@code drift}/{@code clockDebtMs}。
 */
public final class L057_ClockFreezeGuard {
  public static final long FREEZE_WINDOW_MS = 6_000L;
  public static final double MIN_ADVANCE_RATIO = 0.25;
  public static final int MIN_MOVED_PACKETS_IN_WINDOW = 4;
  public static final int WEIGHT_FREEZE = 75;

  private static final int WEIGHT_SERVER_REGRESSION = 65;
  private static final long U32_WRAP_MOD = 1L << 32;
  private static final long U32_WRAP_MARGIN_MS = 60_000L;

  private long lastServerMs = -1L;
  private long lastRawClientMs = -1L;
  private long lastEffectiveClientMs = -1L;
  private long wrapOffset = 0L;

  private long windowStartServerMs = -1L;
  private long windowStartClientMs = -1L;
  private long windowMaxClientMs = -1L;

  private double lastWindowRatio = 1.0;
  private boolean lastWindowBlockedDecay = false;
  private int freezeViolationCount = 0;

  /**
   * 评估单帧移动样本是否存在显式时间戳冻结或极慢速推进。
   *
   * @param hasExplicitClientTs 报文是否携带显式客户端时间戳（{@code OP_DIRECTION_SYNC} 应为 {@code false}）
   * @param serverMs 服务端单调毫秒
   * @param clientMs 客户端无符号毫秒（无显式时间戳时可为 {@code -1L}）
   * @param movedPacketsInWindow 当前 6 秒窗口内累计的有效移动包数量
   * @return {@code Signal.OK} 或 {@code Signal(CLOCK, WEIGHT_FREEZE, ratio, MIN_ADVANCE_RATIO, false)}
   */
  public Signal evaluateFreeze(
      boolean hasExplicitClientTs, long serverMs, long clientMs, int movedPacketsInWindow) {
    if (serverMs < 0L || movedPacketsInWindow < 0) {
      throw new IllegalArgumentException("clockFreeze");
    }
    if (!hasExplicitClientTs || clientMs < 0L) {
      lastWindowBlockedDecay = false;
      return Signal.OK;
    }
    if (lastServerMs >= 0L && serverMs < lastServerMs) {
      lastWindowBlockedDecay = true;
      return clockIssue(WEIGHT_SERVER_REGRESSION, serverMs - lastServerMs, 0.0);
    }
    if (windowStartServerMs < 0L) {
      initializeBaseline(serverMs, clientMs);
      return Signal.OK;
    }

    long effectiveClientMs = resolveEffectiveClientMs(clientMs);
    lastServerMs = serverMs;
    if (effectiveClientMs >= lastEffectiveClientMs) {
      lastRawClientMs = clientMs;
      lastEffectiveClientMs = effectiveClientMs;
    }
    if (effectiveClientMs > windowMaxClientMs) {
      windowMaxClientMs = effectiveClientMs;
    }

    long serverDt = serverMs - windowStartServerMs;
    if (serverDt < FREEZE_WINDOW_MS) {
      return Signal.OK;
    }
    return evaluateCompletedWindow(serverMs, effectiveClientMs, serverDt, movedPacketsInWindow);
  }

  /**
   * 对已完成 6 秒窗口的 {@code (serverDtMs, clientAdvancedMs)} 执行无状态冻结判定，供主干 1 行接线复用。
   */
  public static Signal evaluateWindowFreeze(
      boolean hasExplicitClientTs, long serverDtMs, long clientAdvancedMs, int movedPacketsInWindow) {
    if (serverDtMs < 0L || movedPacketsInWindow < 0) {
      throw new IllegalArgumentException("clockFreezeWindow");
    }
    if (!hasExplicitClientTs || serverDtMs < FREEZE_WINDOW_MS) {
      return Signal.OK;
    }
    if (movedPacketsInWindow < MIN_MOVED_PACKETS_IN_WINDOW) {
      return Signal.OK;
    }
    double ratio = (double) clientAdvancedMs / serverDtMs;
    if (clientAdvancedMs <= 0L || ratio < MIN_ADVANCE_RATIO) {
      return clockIssue(WEIGHT_FREEZE, ratio, MIN_ADVANCE_RATIO);
    }
    return Signal.OK;
  }

  public void reset() {
    lastServerMs = -1L;
    lastRawClientMs = -1L;
    lastEffectiveClientMs = -1L;
    wrapOffset = 0L;
    windowStartServerMs = -1L;
    windowStartClientMs = -1L;
    windowMaxClientMs = -1L;
    lastWindowRatio = 1.0;
    lastWindowBlockedDecay = false;
    freezeViolationCount = 0;
  }

  public boolean shouldBlockCleanWindowDecay() {
    return lastWindowBlockedDecay;
  }

  public double lastWindowRatio() {
    return lastWindowRatio;
  }

  public int freezeViolationCount() {
    return freezeViolationCount;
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

  private Signal evaluateCompletedWindow(
      long serverMs, long effectiveClientMs, long serverDt, int movedPacketsInWindow) {
    long clientAdvanced = Math.max(0L, windowMaxClientMs - windowStartClientMs);
    long anchorClientMs = Math.max(effectiveClientMs, windowMaxClientMs);
    reanchorWindow(serverMs, anchorClientMs);

    if (movedPacketsInWindow < MIN_MOVED_PACKETS_IN_WINDOW) {
      lastWindowBlockedDecay = false;
      return Signal.OK;
    }

    double ratio = (double) clientAdvanced / serverDt;
    lastWindowRatio = ratio;
    Signal windowSignal = evaluateWindowFreeze(true, serverDt, clientAdvanced, movedPacketsInWindow);
    if (!windowSignal.allowedEvent()) {
      lastWindowBlockedDecay = true;
      freezeViolationCount++;
      return windowSignal;
    }

    lastWindowBlockedDecay = false;
    return Signal.OK;
  }

  private void initializeBaseline(long serverMs, long clientMs) {
    lastServerMs = serverMs;
    lastRawClientMs = clientMs;
    lastEffectiveClientMs = clientMs;
    wrapOffset = 0L;
    windowStartServerMs = serverMs;
    windowStartClientMs = clientMs;
    windowMaxClientMs = clientMs;
    lastWindowRatio = 1.0;
    lastWindowBlockedDecay = false;
  }

  private void reanchorWindow(long serverMs, long anchorClientMs) {
    windowStartServerMs = serverMs;
    windowStartClientMs = anchorClientMs;
    windowMaxClientMs = anchorClientMs;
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

  private static Signal clockIssue(int weight, double observed, double allowed) {
    return new Signal(Signal.Kind.CLOCK, weight, observed, allowed, false);
  }
}

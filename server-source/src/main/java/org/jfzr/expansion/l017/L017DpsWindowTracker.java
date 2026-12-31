// 【模块职责】按角色维护基于显式时钟的 5 秒滑动窗口世界 Boss 累计伤害与 DPS 封顶校验。
// 【上游入口与下游输出】供 L017WorldBossDamageGuard 调用；输出不可变 WindowCheckResult，不操作数据库。
// 【线程模型与不变量】按角色分片同步；禁止隐式墙钟，时钟回拨或非法数值一律 fail-closed 拒绝。
// 【安全修改指南（供人类与轻量 AI 阅读）】勿放宽窗口溢出与时钟回拨校验；修改后运行 L017AntiOneShotTest。

package org.jfzr.expansion.l017;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.ConcurrentHashMap;

public final class L017DpsWindowTracker {
  public static final long DEFAULT_WINDOW_NANOS = 5_000_000_000L;
  private static final double NANOS_PER_SECOND = 1_000_000_000.0;
  private static final int MAX_ENTRIES_PER_WINDOW = 4096;

  public record WindowCheckResult(
      boolean allowed,
      boolean invalidInput,
      long currentWindowDamage,
      long projectedWindowDamage,
      long windowBudget) {}

  private record Sample(long timestampNanos, long damage) {}

  private static final class CharacterWindow {
    private final Deque<Sample> samples = new ArrayDeque<>();
    private long cumulativeDamage;
    private long lastTimestampNanos = Long.MIN_VALUE;
  }

  private final long windowNanos;
  private final ConcurrentHashMap<Long, CharacterWindow> windows = new ConcurrentHashMap<>();

  public L017DpsWindowTracker() {
    this(DEFAULT_WINDOW_NANOS);
  }

  public L017DpsWindowTracker(long windowNanos) {
    if (windowNanos <= 0L) {
      throw new IllegalArgumentException("windowNanos must be positive");
    }
    this.windowNanos = windowNanos;
  }

  public long windowNanos() {
    return windowNanos;
  }

  public WindowCheckResult tryConsume(
      long characterId, long candidateDamage, double authoritativeMaxDps, long nowNanos) {
    if (characterId <= 0L || candidateDamage <= 0L || nowNanos < 0L) {
      return new WindowCheckResult(false, true, 0L, 0L, 0L);
    }
    long budget = computeWindowBudget(authoritativeMaxDps);
    if (budget <= 0L) {
      return new WindowCheckResult(false, true, 0L, 0L, 0L);
    }
    CharacterWindow state = windows.computeIfAbsent(characterId, ignored -> new CharacterWindow());
    synchronized (state) {
      return consumeLocked(state, candidateDamage, budget, nowNanos);
    }
  }

  public long currentWindowDamage(long characterId, long nowNanos) {
    if (characterId <= 0L || nowNanos < 0L) {
      return 0L;
    }
    CharacterWindow state = windows.get(characterId);
    if (state == null) {
      return 0L;
    }
    synchronized (state) {
      evictExpiredLocked(state, nowNanos);
      return state.cumulativeDamage;
    }
  }

  public void resetCharacter(long characterId) {
    windows.remove(characterId);
  }

  public void resetAll() {
    windows.clear();
  }

  private WindowCheckResult consumeLocked(
      CharacterWindow state, long candidateDamage, long budget, long nowNanos) {
    if (state.lastTimestampNanos != Long.MIN_VALUE && nowNanos < state.lastTimestampNanos) {
      return new WindowCheckResult(false, true, state.cumulativeDamage, state.cumulativeDamage, budget);
    }
    evictExpiredLocked(state, nowNanos);
    long before = state.cumulativeDamage;
    long remaining = budget - before;
    if (state.samples.size() >= MAX_ENTRIES_PER_WINDOW || candidateDamage > remaining) {
      long projected = saturateAdd(before, candidateDamage);
      return new WindowCheckResult(false, false, before, projected, budget);
    }
    state.samples.addLast(new Sample(nowNanos, candidateDamage));
    state.cumulativeDamage = before + candidateDamage;
    state.lastTimestampNanos = nowNanos;
    return new WindowCheckResult(true, false, before, state.cumulativeDamage, budget);
  }

  private void evictExpiredLocked(CharacterWindow state, long nowNanos) {
    while (!state.samples.isEmpty()) {
      Sample oldest = state.samples.peekFirst();
      if (nowNanos - oldest.timestampNanos() < windowNanos) {
        break;
      }
      state.samples.removeFirst();
      state.cumulativeDamage = Math.max(0L, state.cumulativeDamage - oldest.damage());
    }
  }

  private long computeWindowBudget(double authoritativeMaxDps) {
    if (!Double.isFinite(authoritativeMaxDps) || authoritativeMaxDps <= 0.0) {
      return 0L;
    }
    double windowSeconds = windowNanos / NANOS_PER_SECOND;
    double rawBudget = authoritativeMaxDps * windowSeconds;
    if (!Double.isFinite(rawBudget) || rawBudget < 1.0 || rawBudget >= 0x1p63) {
      return 0L;
    }
    return (long) Math.floor(rawBudget);
  }

  private static long saturateAdd(long a, long b) {
    if (a > Long.MAX_VALUE - b) {
      return Long.MAX_VALUE;
    }
    return a + b;
  }
}

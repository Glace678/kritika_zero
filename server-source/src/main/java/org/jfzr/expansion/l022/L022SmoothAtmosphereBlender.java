/* 【模块职责】在 900 秒天气窗口切换过渡带内使用三次埃尔米特 smoothstep 对湿度与环境光 RGB 做连续插值。
 * 【上游入口与下游输出】封装 L022CelestialAlmanacEngine，输出消除 1ms 阶跃闪烁的 L022ClampedAtmosphere。
 * 【线程模型与不变量】无锁纯函数，仅读取 windowIndex - 1 与 windowIndex 门控后状态，任意时刻输出严格在 [0,1]。
 * 【安全修改指南（供人类与轻量 AI 阅读）】保持过渡带端点连续（t=0 对齐前窗、t=1 对齐当窗），修改后运行 L022CelestialAlmanacTest。
 */

package org.jfzr.expansion.l022;

import java.time.Instant;
import java.util.Objects;

public final class L022SmoothAtmosphereBlender {
  public static final long WEATHER_WINDOW_MS = L022CelestialAlmanacEngine.WEATHER_WINDOW_MS;
  public static final long DEFAULT_BLEND_DURATION_MS = 60_000L;

  private final L022CelestialAlmanacEngine engine;
  private final long blendDurationMs;

  public L022SmoothAtmosphereBlender() {
    this(new L022CelestialAlmanacEngine(), DEFAULT_BLEND_DURATION_MS);
  }

  public L022SmoothAtmosphereBlender(L022CelestialAlmanacEngine engine) {
    this(engine, DEFAULT_BLEND_DURATION_MS);
  }

  public L022SmoothAtmosphereBlender(L022CelestialAlmanacEngine engine, long blendDurationMs) {
    this.engine = Objects.requireNonNull(engine, "engine required");
    if (blendDurationMs <= 0L || blendDurationMs > WEATHER_WINDOW_MS) {
      throw new IllegalArgumentException(
          "blendDurationMs must be in [1, " + WEATHER_WINDOW_MS + "], got " + blendDurationMs);
    }
    this.blendDurationMs = blendDurationMs;
  }

  public long blendDurationMs() {
    return blendDurationMs;
  }

  public L022ClampedAtmosphere sampleAtInstant(Instant instant) {
    return sampleAt(Objects.requireNonNull(instant, "instant required").toEpochMilli());
  }

  public L022ClampedAtmosphere sampleAt(long epochMillis) {
    long windowIndex = Math.floorDiv(epochMillis, WEATHER_WINDOW_MS);
    long elapsedInWindow = Math.floorMod(epochMillis, WEATHER_WINDOW_MS);
    L022ClampedAtmosphere current = engine.sampleWindowAt(windowIndex, epochMillis, epochMillis);
    if (elapsedInWindow >= blendDurationMs || windowIndex == Long.MIN_VALUE) {
      return current;
    }
    long windowStartMs = epochMillis - elapsedInWindow;
    if (windowStartMs == Long.MIN_VALUE) {
      return current;
    }
    L022ClampedAtmosphere previous =
        engine.sampleWindowAt(windowIndex - 1L, windowStartMs - 1L, epochMillis);
    double t = smoothstep(elapsedInWindow / (double) blendDurationMs);
    return new L022ClampedAtmosphere(
        current.gameHour(),
        current.solarElevationDeg(),
        current.weather(),
        current.celestialEvent(),
        lerp(previous.surfaceWetness(), current.surfaceWetness(), t),
        lerp(previous.ambientR(), current.ambientR(), t),
        lerp(previous.ambientG(), current.ambientG(), t),
        lerp(previous.ambientB(), current.ambientB(), t));
  }

  public static double smoothstep(double x) {
    if (!Double.isFinite(x) || x <= 0.0) {
      return 0.0;
    }
    if (x >= 1.0) {
      return 1.0;
    }
    return x * x * (3.0 - 2.0 * x);
  }

  private static double lerp(double start, double end, double t) {
    return start + (end - start) * t;
  }
}

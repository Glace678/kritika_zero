/* 【模块职责】在 900 秒天气窗口切换过渡带与 [-10°, -6°] 晨昏门控带内使用三次埃尔米特 smoothstep 对湿度与环境光 RGB 做连续插值。
 * 【上游入口与下游输出】封装 L022CelestialAlmanacEngine，输出消除窗口边界与窗口中段晨昏阶跃闪烁的 L022ClampedAtmosphere。
 * 【线程模型与不变量】无锁纯函数，仅读取 windowIndex - 1 与 windowIndex 门控后状态，太阳仰角 > -6° 零白昼极光/夜间天象，任意时刻输出严格在 [0,1]。
 * 【安全修改指南（供人类与轻量 AI 阅读）】保持窗口过渡带与晨昏带端点连续，修改后运行 L022CelestialAlmanacTest。
 */

package org.jfzr.expansion.l022;

import java.time.Instant;
import java.util.Objects;

public final class L022SmoothAtmosphereBlender {
  public static final long WEATHER_WINDOW_MS = L022CelestialAlmanacEngine.WEATHER_WINDOW_MS;
  public static final long DEFAULT_BLEND_DURATION_MS = 60_000L;
  public static final double TWILIGHT_BLEND_MIN_ELEVATION_DEG = -10.0;
  public static final double TWILIGHT_BLEND_MAX_ELEVATION_DEG =
      L022CelestialAlmanacEngine.NIGHT_SOLAR_ELEVATION_MAX_DEG;
  private static final double TWILIGHT_BLEND_SPAN_DEG =
      TWILIGHT_BLEND_MAX_ELEVATION_DEG - TWILIGHT_BLEND_MIN_ELEVATION_DEG;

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
    L022ClampedAtmosphere current =
        sampleTwilightBlendedWindow(windowIndex, epochMillis, epochMillis);
    if (elapsedInWindow >= blendDurationMs || windowIndex == Long.MIN_VALUE) {
      return current;
    }
    long windowStartMs = epochMillis - elapsedInWindow;
    if (windowStartMs == Long.MIN_VALUE) {
      return current;
    }
    L022ClampedAtmosphere previous =
        sampleTwilightBlendedWindow(windowIndex - 1L, windowStartMs - 1L, epochMillis);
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

  private L022ClampedAtmosphere sampleTwilightBlendedWindow(
      long windowIndex, long eventAnchorMs, long solarMs) {
    L022ClampedAtmosphere gated = engine.sampleWindowAt(windowIndex, eventAnchorMs, solarMs);
    double elevation = gated.solarElevationDeg();
    if (!Double.isFinite(elevation)
        || elevation > TWILIGHT_BLEND_MAX_ELEVATION_DEG
        || elevation <= TWILIGHT_BLEND_MIN_ELEVATION_DEG) {
      return gated;
    }
    L022ClampedAtmosphere nightState =
        engine.sampleWindowWithNightGate(windowIndex, eventAnchorMs, solarMs, true);
    L022ClampedAtmosphere dayState =
        engine.sampleWindowWithNightGate(windowIndex, eventAnchorMs, solarMs, false);
    double t = smoothstep((elevation - TWILIGHT_BLEND_MIN_ELEVATION_DEG) / TWILIGHT_BLEND_SPAN_DEG);
    return new L022ClampedAtmosphere(
        gated.gameHour(),
        elevation,
        gated.weather(),
        gated.celestialEvent(),
        lerp(nightState.surfaceWetness(), dayState.surfaceWetness(), t),
        lerp(nightState.ambientR(), dayState.ambientR(), t),
        lerp(nightState.ambientG(), dayState.ambientG(), t),
        lerp(nightState.ambientB(), dayState.ambientB(), t));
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

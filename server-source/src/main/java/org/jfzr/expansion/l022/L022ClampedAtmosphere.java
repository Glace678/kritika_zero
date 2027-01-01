/* 【模块职责】提供 L022 不可变主城渲染氛围值域契约，拦截非有限值并将光照/湿度严格钳制在安全区间。
 * 【上游入口与下游输出】由 L022CelestialAlmanacEngine 与 L022SmoothAtmosphereBlender 构建，供广播与客户端着色器消费。
 * 【线程模型与不变量】不可变 record，线程安全；所有浮点字段恒有限，ambientR/G/B 与 surfaceWetness ∈ [0,1]，gameHour ∈ [0,24)，solarElevationDeg ∈ [-90,90]。
 * 【安全修改指南（供人类与轻量 AI 阅读）】禁止放宽有限值校验或 [0,1] 钳制，修改后运行 L022CelestialAlmanacTest。
 */

package org.jfzr.expansion.l022;

import java.util.Objects;
import org.jfzr.feature.zenith.TownWeatherClockService;

public record L022ClampedAtmosphere(
    double gameHour,
    double solarElevationDeg,
    TownWeatherClockService.Weather weather,
    CelestialEvent celestialEvent,
    double surfaceWetness,
    double ambientR,
    double ambientG,
    double ambientB) {

  private static final double HOURS_PER_DAY = 24.0;
  private static final double MIN_SOLAR_DEG = -90.0;
  private static final double MAX_SOLAR_DEG = 90.0;

  public L022ClampedAtmosphere {
    Objects.requireNonNull(weather, "weather required");
    Objects.requireNonNull(celestialEvent, "celestialEvent required");
    requireFinite(gameHour, "gameHour");
    requireFinite(solarElevationDeg, "solarElevationDeg");
    requireFinite(surfaceWetness, "surfaceWetness");
    requireFinite(ambientR, "ambientR");
    requireFinite(ambientG, "ambientG");
    requireFinite(ambientB, "ambientB");

    gameHour = normalizeHour(gameHour);
    solarElevationDeg = clamp(solarElevationDeg, MIN_SOLAR_DEG, MAX_SOLAR_DEG);
    surfaceWetness = clampUnit(surfaceWetness);
    ambientR = clampUnit(ambientR);
    ambientG = clampUnit(ambientG);
    ambientB = clampUnit(ambientB);
  }

  public static L022ClampedAtmosphere fromTownAtmosphere(
      TownWeatherClockService.TownAtmosphere raw, CelestialEvent celestialEvent) {
    Objects.requireNonNull(raw, "raw atmosphere required");
    return new L022ClampedAtmosphere(
        raw.gameHour(),
        raw.solarElevationDeg(),
        raw.weather(),
        celestialEvent,
        raw.surfaceWetness(),
        raw.ambientR(),
        raw.ambientG(),
        raw.ambientB());
  }

  public static L022ClampedAtmosphere ofSanitized(
      double gameHour,
      double solarElevationDeg,
      TownWeatherClockService.Weather weather,
      CelestialEvent celestialEvent,
      double surfaceWetness,
      double ambientR,
      double ambientG,
      double ambientB) {
    TownWeatherClockService.Weather safeWeather =
        weather != null ? weather : TownWeatherClockService.Weather.SUNNY;
    CelestialEvent safeEvent = celestialEvent != null ? celestialEvent : CelestialEvent.NONE;
    return new L022ClampedAtmosphere(
        finiteOrDefault(gameHour, 0.0),
        finiteOrDefault(solarElevationDeg, 0.0),
        safeWeather,
        safeEvent,
        finiteOrDefault(surfaceWetness, safeWeather.wetness),
        finiteOrDefault(ambientR, safeWeather.tintR),
        finiteOrDefault(ambientG, safeWeather.tintG),
        finiteOrDefault(ambientB, safeWeather.tintB));
  }

  private static void requireFinite(double value, String fieldName) {
    if (!Double.isFinite(value)) {
      throw new IllegalArgumentException(fieldName + " must be finite, got " + value);
    }
  }

  private static double finiteOrDefault(double value, double fallback) {
    return Double.isFinite(value) ? value : fallback;
  }

  private static double normalizeHour(double hour) {
    double normalized = ((hour % HOURS_PER_DAY) + HOURS_PER_DAY) % HOURS_PER_DAY;
    if (normalized >= HOURS_PER_DAY || normalized == 0.0) {
      return 0.0;
    }
    return normalized;
  }

  private static double clampUnit(double value) {
    return clamp(value, 0.0, 1.0);
  }

  private static double clamp(double value, double min, double max) {
    if (value <= min) {
      return min == 0.0 ? 0.0 : min;
    }
    if (value >= max) {
      return max == 0.0 ? 0.0 : max;
    }
    return value == 0.0 ? 0.0 : value;
  }

  /** Four-channel preview uses its own weather/event palette, not the authoritative sky formula. */
  public record Preview(double wetness, double tintR, double tintG, double tintB) {
    public Preview {
      wetness = clamp01(wetness);
      tintR = clamp01(tintR);
      tintG = clamp01(tintG);
      tintB = clamp01(tintB);
    }

    public static double clamp01(double value) {
      if (!Double.isFinite(value)) {
        return 0.0;
      }
      // Preview preserves signed zero; the authoritative town snapshot canonicalizes it.
      if (value == 0.0) {
        return value;
      }
      return clampUnit(value);
    }

    public static Preview compute(
        TownWeatherClockService.TownAtmosphere baseAtmosphere,
        TownWeatherClockService.Weather effectiveWeather,
        L022CelestialEvent celestialEvent) {
      Objects.requireNonNull(baseAtmosphere, "baseAtmosphere required");
      Objects.requireNonNull(effectiveWeather, "effectiveWeather required");
      Objects.requireNonNull(celestialEvent, "celestialEvent required");

      double solarRad = ((baseAtmosphere.gameHour() - 6.0) / 24.0) * 2.0 * Math.PI;
      double daylight = 0.25 + 0.75 * Math.max(0.0, Math.sin(solarRad));
      double rawWetness = effectiveWeather.wetness + celestialEvent.wetnessDelta();
      double rawR = daylight * effectiveWeather.tintR * celestialEvent.tintScaleR();
      double rawG = daylight * effectiveWeather.tintG * celestialEvent.tintScaleG();
      double rawB = daylight * effectiveWeather.tintB * celestialEvent.tintScaleB();
      return new Preview(rawWetness, rawR, rawG, rawB);
    }
  }
}

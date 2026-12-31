// 【模块职责】对天气与稀缺天象合成的湿度与环境光 RGB 渲染输出执行 [0.0, 1.0] 强钳制。
// 【上游入口与下游输出】接收历法时钟与天象调制后的原始浮点值，输出永不越界、无 NaN/Infinity 的安全渲染参数。
// 【线程模型与不变量】不可变 record，天然线程安全；所有字段在构造期强制满足 0.0 <= value <= 1.0。
// 【安全修改指南】不得移除非有限数（NaN/Infinity）归零保护或 [0.0, 1.0] 边界钳制；改后运行 L022GmPreviewRbacTest。
package org.jfzr.expansion.l022;

import java.util.Objects;
import org.jfzr.feature.zenith.TownWeatherClockService;

public record L022ClampedAtmosphere_PR1052(double wetness, double tintR, double tintG, double tintB) {
  public L022ClampedAtmosphere_PR1052 {
    wetness = clamp01(wetness);
    tintR = clamp01(tintR);
    tintG = clamp01(tintG);
    tintB = clamp01(tintB);
  }

  public static double clamp01(double value) {
    if (!Double.isFinite(value)) {
      return 0.0;
    }
    if (value < 0.0) {
      return 0.0;
    }
    if (value > 1.0) {
      return 1.0;
    }
    return value;
  }

  public static L022ClampedAtmosphere_PR1052 fromCanonical(L022ClampedAtmosphere canonical) {
    Objects.requireNonNull(canonical, "canonical atmosphere required");
    return new L022ClampedAtmosphere_PR1052(
        canonical.surfaceWetness(),
        canonical.ambientR(),
        canonical.ambientG(),
        canonical.ambientB());
  }

  public L022ClampedAtmosphere toCanonical(
      double gameHour,
      double solarElevationDeg,
      TownWeatherClockService.Weather weather,
      CelestialEvent celestialEvent) {
    return L022ClampedAtmosphere.ofSanitized(
        gameHour, solarElevationDeg, weather, celestialEvent, wetness, tintR, tintG, tintB);
  }

  public static L022ClampedAtmosphere_PR1052 compute(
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
    return new L022ClampedAtmosphere_PR1052(rawWetness, rawR, rawG, rawB);
  }
}

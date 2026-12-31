// 【模块职责】定义稀缺天象彩蛋枚举白名单及其渲染色温与湿度调制参数。
// 【上游入口与下游输出】供 L022GmWeatherPreviewController 与 L022WeatherObservabilityView 校验与合成渲染参数。
// 【线程模型与不变量】不可变枚举常量，天然线程安全；所有调制参数均为有限实数，最终输出经由 L022ClampedAtmosphere_PR1052 钳制。
// 【安全修改指南】仅允许通过枚举白名单扩展新天象，禁止接受任意未校验字符串直通渲染层；改后运行 L022GmPreviewRbacTest。
package org.jfzr.expansion.l022;

import java.util.Locale;

public enum L022CelestialEvent {
  NONE(0.00, 1.00, 1.00, 1.00),
  BLOOD_MOON(0.05, 1.15, 0.35, 0.32),
  SOLAR_ECLIPSE(0.00, 0.45, 0.42, 0.58),
  METEOR_SHOWER(0.00, 0.80, 0.88, 1.05),
  AURORA_BOREALIS(0.08, 0.58, 1.05, 0.94),
  STARFALL(0.00, 0.84, 0.88, 1.08);

  private final double wetnessDelta;
  private final double tintScaleR;
  private final double tintScaleG;
  private final double tintScaleB;

  L022CelestialEvent(
      double wetnessDelta, double tintScaleR, double tintScaleG, double tintScaleB) {
    this.wetnessDelta = wetnessDelta;
    this.tintScaleR = tintScaleR;
    this.tintScaleG = tintScaleG;
    this.tintScaleB = tintScaleB;
  }

  public double wetnessDelta() {
    return wetnessDelta;
  }

  public double tintScaleR() {
    return tintScaleR;
  }

  public double tintScaleG() {
    return tintScaleG;
  }

  public double tintScaleB() {
    return tintScaleB;
  }

  public CelestialEvent toCanonical() {
    return switch (this) {
      case NONE, SOLAR_ECLIPSE -> CelestialEvent.NONE;
      case BLOOD_MOON -> CelestialEvent.BLOOD_MOON;
      case METEOR_SHOWER -> CelestialEvent.METEOR_SHOWER;
      case AURORA_BOREALIS -> CelestialEvent.WINTER_SOLSTICE_AURORA;
      case STARFALL -> CelestialEvent.ANNIVERSARY_STARFALL;
    };
  }

  public static L022CelestialEvent fromCanonical(CelestialEvent canonical) {
    if (canonical == null) {
      return NONE;
    }
    return switch (canonical) {
      case BLOOD_MOON -> BLOOD_MOON;
      case METEOR_SHOWER -> METEOR_SHOWER;
      case WINTER_SOLSTICE_AURORA -> AURORA_BOREALIS;
      case ANNIVERSARY_STARFALL -> STARFALL;
      case NONE, SPRING_EQUINOX, SUMMER_SOLSTICE, AUTUMN_EQUINOX, FULL_MOON -> NONE;
    };
  }

  public static L022CelestialEvent parseOrNull(String rawName) {
    if (rawName == null || rawName.isBlank()) {
      return null;
    }
    String normalized = rawName.strip().toUpperCase(Locale.ROOT);
    for (L022CelestialEvent candidate : values()) {
      if (candidate.name().equals(normalized)) {
        return candidate;
      }
    }
    return null;
  }
}

/* 【模块职责】驱动主城确定性 24 小时昼夜时钟与马尔可夫天气状态机，输出光照与地面湿滑度。
 * 【上游入口与下游输出】供游戏广播与控制台只读查询；输出太阳仰角、环境光色温与路面湿度 [0..1]。
 * 【线程模型与不变量】纯函数按 epochMillis 确定性求值，无锁、无可变全局状态，多服一致。
 * 【安全修改指南（供人类与轻量 AI 阅读）】天气转移矩阵行和必须恒为 1.0，禁止引入非确定性随机源。
 */

package org.jfzr.feature.zenith;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Locale;
import java.util.Objects;
import java.util.SplittableRandom;
import java.util.regex.Pattern;

public final class TownWeatherClockService {
  public enum Weather {
    SUNNY(0.05, 1.00, 0.98, 0.94),
    OVERCAST(0.20, 0.80, 0.84, 0.90),
    RAIN(0.85, 0.62, 0.70, 0.82),
    STORM(1.00, 0.48, 0.54, 0.68),
    SNOW(0.45, 0.86, 0.92, 1.00),
    AURORA(0.25, 0.56, 0.94, 0.88);

    public final double wetness;
    public final double tintR;
    public final double tintG;
    public final double tintB;

    Weather(double wetness, double tintR, double tintG, double tintB) {
      this.wetness = wetness;
      this.tintR = tintR;
      this.tintG = tintG;
      this.tintB = tintB;
    }
  }

  public enum DayPhase {
    NIGHT,
    DAWN,
    DAY,
    DUSK
  }

  public record TownAtmosphere(
      double gameHour,
      double solarElevationDeg,
      Weather weather,
      double surfaceWetness,
      double ambientR,
      double ambientG,
      double ambientB) {}

  public record ZoneWeatherBuff(
      String zoneId,
      Weather weather,
      DayPhase dayPhase,
      double expBonusRate,
      double staminaRegenRate,
      double elementalBonusRate,
      String elementalAffinity,
      double movementSpeedRate) {}

  // 1 game day = 72 real minutes (4,320,000 ms); weather step = 15 real minutes (900,000 ms)
  private static final long GAME_DAY_MS = 4_320_000L;
  private static final long WEATHER_WINDOW_MS = 900_000L;
  private static final Pattern ZONE_TOKEN_SEPARATOR = Pattern.compile("[^a-z0-9]+");
  private static final double[][] MARKOV = {
      {0.55, 0.25, 0.10, 0.02, 0.04, 0.04}, // SUNNY
      {0.25, 0.35, 0.25, 0.08, 0.05, 0.02}, // OVERCAST
      {0.15, 0.30, 0.35, 0.15, 0.03, 0.02}, // RAIN
      {0.10, 0.30, 0.40, 0.15, 0.03, 0.02}, // STORM
      {0.25, 0.25, 0.05, 0.02, 0.35, 0.08}, // SNOW
      {0.35, 0.20, 0.05, 0.02, 0.13, 0.25}  // AURORA
  };

  private final Clock utcClock;

  public TownWeatherClockService() {
    this(Clock.systemUTC());
  }

  public TownWeatherClockService(Clock clock) {
    this.utcClock = Objects.requireNonNull(clock, "clock required").withZone(ZoneOffset.UTC);
  }

  public TownAtmosphere sampleNow() {
    return sampleAt(utcClock.millis());
  }

  public TownAtmosphere sampleAtInstant(Instant instant) {
    return sampleAt(Objects.requireNonNull(instant, "instant required").toEpochMilli());
  }

  public TownAtmosphere sampleAtUtcDateTime(LocalDate utcDate, int hour, int minute, int second) {
    Objects.requireNonNull(utcDate, "utcDate required");
    return sampleAt(utcDate.atTime(hour, minute, second).toInstant(ZoneOffset.UTC).toEpochMilli());
  }

  public DayPhase dayPhaseAt(double gameHour) {
    if (!Double.isFinite(gameHour)) {
      throw new IllegalArgumentException("gameHour must be finite");
    }
    double normalized = ((gameHour % 24.0) + 24.0) % 24.0;
    if (normalized >= 5.0 && normalized < 7.0) {
      return DayPhase.DAWN;
    }
    if (normalized >= 7.0 && normalized < 18.0) {
      return DayPhase.DAY;
    }
    if (normalized >= 18.0 && normalized < 20.0) {
      return DayPhase.DUSK;
    }
    return DayPhase.NIGHT;
  }

  public ZoneWeatherBuff queryZoneBuffNow(String zoneId) {
    return queryZoneBuff(zoneId, utcClock.millis());
  }

  public ZoneWeatherBuff queryZoneBuff(String zoneId, long epochMillis) {
    if (zoneId == null || zoneId.isBlank()) {
      throw new IllegalArgumentException("zoneId must be non-blank");
    }
    String normalizedZone = zoneId.strip();
    TownAtmosphere atmo = sampleAt(epochMillis);
    DayPhase phase = dayPhaseAt(atmo.gameHour());
    double zoneScale = zoneMultiplier(normalizedZone);
    double exp = (baseExpBonus(atmo.weather()) + phaseExpBonus(phase)) * zoneScale;
    double stamina = (baseStaminaRegen(atmo.weather()) + (phase == DayPhase.DAWN ? 0.03 : 0.0)) * zoneScale;
    double elem = baseElementalBonus(atmo.weather()) * zoneScale;
    double move = atmo.weather() == Weather.STORM ? -0.02 : (atmo.weather() == Weather.SUNNY ? 0.03 : 0.0);
    return new ZoneWeatherBuff(
        normalizedZone, atmo.weather(), phase, exp, stamina, elem, elementalAffinity(atmo.weather()), move);
  }

  private static double zoneMultiplier(String zoneId) {
    String[] tokens = ZONE_TOKEN_SEPARATOR.split(zoneId.toLowerCase(Locale.ROOT));
    boolean hasHarborOrPort = false;
    for (String token : tokens) {
      if ("citadel".equals(token) || "sanctum".equals(token)) {
        return 1.20;
      }
      if ("harbor".equals(token) || "port".equals(token)) {
        hasHarborOrPort = true;
      }
    }
    return hasHarborOrPort ? 1.10 : 1.00;
  }

  private static double baseExpBonus(Weather weather) {
    return switch (weather) {
      case SUNNY -> 0.02;
      case OVERCAST -> 0.03;
      case RAIN -> 0.04;
      case STORM -> 0.06;
      case SNOW -> 0.05;
      case AURORA -> 0.10;
    };
  }

  private static double phaseExpBonus(DayPhase phase) {
    return switch (phase) {
      case NIGHT -> 0.03;
      case DAWN, DUSK -> 0.02;
      case DAY -> 0.00;
    };
  }

  private static double baseStaminaRegen(Weather weather) {
    return switch (weather) {
      case SUNNY -> 0.10;
      case OVERCAST -> 0.08;
      case RAIN -> 0.05;
      case STORM -> 0.03;
      case SNOW -> 0.06;
      case AURORA -> 0.12;
    };
  }

  private static double baseElementalBonus(Weather weather) {
    return switch (weather) {
      case SUNNY -> 0.04;
      case OVERCAST -> 0.02;
      case RAIN -> 0.06;
      case STORM -> 0.08;
      case SNOW -> 0.06;
      case AURORA -> 0.10;
    };
  }

  private static String elementalAffinity(Weather weather) {
    return switch (weather) {
      case SUNNY -> "Fire";
      case OVERCAST -> "Neutral";
      case RAIN -> "Ice";
      case STORM -> "Lightning";
      case SNOW -> "Ice";
      case AURORA -> "All";
    };
  }

  public TownAtmosphere sampleAt(long epochMillis) {
    long dayOffset = Math.floorMod(epochMillis, GAME_DAY_MS);
    double gameHour = (dayOffset / (double) GAME_DAY_MS) * 24.0;
    double solarRad = ((gameHour - 6.0) / 24.0) * 2.0 * Math.PI;
    double solarDeg = Math.toDegrees(Math.asin(Math.max(-1.0, Math.min(1.0, Math.sin(solarRad)))));
    Weather weather = weatherForWindow(Math.floorDiv(epochMillis, WEATHER_WINDOW_MS));
    double daylight = 0.25 + 0.75 * Math.max(0.0, Math.sin(solarRad));
    return new TownAtmosphere(
        gameHour,
        solarDeg,
        weather,
        weather.wetness,
        daylight * weather.tintR,
        daylight * weather.tintG,
        daylight * weather.tintB);
  }

  public Weather weatherForWindow(long windowIndex) {
    int state = 0;
    long base;
    if (windowIndex >= 0L) {
      base = Math.max(0L, windowIndex - 16L);
    } else if (windowIndex < Long.MIN_VALUE + 16L) {
      base = Long.MIN_VALUE;
    } else {
      base = windowIndex - 16L;
    }
    int span = (int) (windowIndex - base);
    for (int offset = 0; offset <= span; offset++) {
      long step = base + offset;
      double u = new SplittableRandom(step * 0x9E3779B97F4A7C15L ^ 0x517CC1B727220A95L).nextDouble();
      double acc = 0.0;
      int next = Weather.values().length - 1;
      for (int j = 0; j < MARKOV[state].length; j++) {
        acc += MARKOV[state][j];
        if (u <= acc) {
          next = j;
          break;
        }
      }
      state = next;
    }
    return Weather.values()[state];
  }
}

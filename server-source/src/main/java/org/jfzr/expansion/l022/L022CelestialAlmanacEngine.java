/* 【模块职责】实现纯 UTC 确定性天象历叠加层与昼夜氛围忠实门控，补齐节气/满月/血月/流星雨/周年庆星空。
 * 【上游入口与下游输出】读取 TownWeatherClockService 原始采样，输出门控与值域钳制后的 L022ClampedAtmosphere。
 * 【线程模型与不变量】无锁纯函数、无本地时区依赖、无随机源；太阳仰角 > -6.0° 时绝不输出极光或夜间天象。
 * 【安全修改指南（供人类与轻量 AI 阅读）】严禁引入系统默认时区或非确定性随机源，修改后运行 L022CelestialAlmanacTest。
 */

package org.jfzr.expansion.l022;

import java.time.Instant;
import java.time.LocalDate;
import java.time.MonthDay;
import java.time.ZoneOffset;
import java.util.Objects;
import org.jfzr.feature.zenith.TownWeatherClockService;
import org.jfzr.feature.zenith.TownWeatherClockService.TownAtmosphere;
import org.jfzr.feature.zenith.TownWeatherClockService.Weather;

public final class L022CelestialAlmanacEngine {
  public static final long WEATHER_WINDOW_MS = 900_000L;
  public static final double NIGHT_SOLAR_ELEVATION_MAX_DEG = -6.0;
  public static final long REFERENCE_NEW_MOON_EPOCH_MS =
      Instant.parse("2000-01-06T18:14:00Z").toEpochMilli();
  public static final double SYNODIC_MONTH_DAYS = 29.530588853;
  public static final double FULL_MOON_PHASE_MIN = 0.47;
  public static final double FULL_MOON_PHASE_MAX = 0.53;
  public static final double BLOOD_MOON_PHASE_MIN = 0.485;
  public static final double BLOOD_MOON_PHASE_MAX = 0.515;
  public static final long BLOOD_MOON_LUNATION_STRIDE = 6L;

  public static final MonthDay DEFAULT_ANNIVERSARY_START = MonthDay.of(2, 26);
  public static final MonthDay DEFAULT_ANNIVERSARY_END = MonthDay.of(2, 27);

  private static final double MILLIS_PER_DAY = 86_400_000.0;
  private static final MonthDay SPRING_EQUINOX_START = MonthDay.of(3, 20);
  private static final MonthDay SPRING_EQUINOX_END = MonthDay.of(3, 21);
  private static final MonthDay SUMMER_SOLSTICE_START = MonthDay.of(6, 20);
  private static final MonthDay SUMMER_SOLSTICE_END = MonthDay.of(6, 21);
  private static final MonthDay AUTUMN_EQUINOX_START = MonthDay.of(9, 22);
  private static final MonthDay AUTUMN_EQUINOX_END = MonthDay.of(9, 23);
  private static final MonthDay WINTER_SOLSTICE_START = MonthDay.of(12, 21);
  private static final MonthDay WINTER_SOLSTICE_END = MonthDay.of(12, 22);
  private static final MonthDay PERSEIDS_START = MonthDay.of(8, 12);
  private static final MonthDay PERSEIDS_END = MonthDay.of(8, 13);
  private static final MonthDay GEMINIDS_START = MonthDay.of(12, 13);
  private static final MonthDay GEMINIDS_END = MonthDay.of(12, 14);

  private final TownWeatherClockService clockService;
  private final MonthDay anniversaryStart;
  private final MonthDay anniversaryEnd;

  public L022CelestialAlmanacEngine() {
    this(new TownWeatherClockService(), DEFAULT_ANNIVERSARY_START, DEFAULT_ANNIVERSARY_END);
  }

  public L022CelestialAlmanacEngine(TownWeatherClockService clockService) {
    this(clockService, DEFAULT_ANNIVERSARY_START, DEFAULT_ANNIVERSARY_END);
  }

  public L022CelestialAlmanacEngine(
      TownWeatherClockService clockService,
      MonthDay anniversaryStart,
      MonthDay anniversaryEnd) {
    this.clockService = Objects.requireNonNull(clockService, "clockService required");
    this.anniversaryStart = Objects.requireNonNull(anniversaryStart, "anniversaryStart required");
    this.anniversaryEnd = Objects.requireNonNull(anniversaryEnd, "anniversaryEnd required");
  }

  public L022ClampedAtmosphere sampleAt(long epochMillis) {
    long windowIndex = Math.floorDiv(epochMillis, WEATHER_WINDOW_MS);
    return sampleWindowAt(windowIndex, epochMillis, epochMillis);
  }

  public L022ClampedAtmosphere sampleAtInstant(Instant instant) {
    return sampleAt(Objects.requireNonNull(instant, "instant required").toEpochMilli());
  }

  public boolean isNightSky(double solarElevationDeg) {
    return Double.isFinite(solarElevationDeg) && solarElevationDeg <= NIGHT_SOLAR_ELEVATION_MAX_DEG;
  }

  public double lunarPhaseAt(long epochMillis) {
    double cycles = lunarCyclesAt(epochMillis);
    double phase = cycles - Math.floor(cycles);
    if (phase >= 1.0 || phase <= 0.0) {
      return 0.0;
    }
    return phase;
  }

  public CelestialEvent resolveCelestialEvent(long epochMillis, double solarElevationDeg) {
    return resolveCelestialEventByNight(epochMillis, isNightSky(solarElevationDeg));
  }

  public Weather gateWeather(Weather rawWeather, long windowIndex, double solarElevationDeg) {
    Objects.requireNonNull(rawWeather, "rawWeather required");
    return gateWeatherByNight(rawWeather, windowIndex, isNightSky(solarElevationDeg));
  }

  L022ClampedAtmosphere sampleWindowAt(
      long windowIndex, long eventAnchorEpochMillis, long solarEpochMillis) {
    TownAtmosphere solarSample = clockService.sampleAt(solarEpochMillis);
    return sampleWindowFromSolarSample(
        windowIndex,
        eventAnchorEpochMillis,
        solarSample,
        isNightSky(solarSample.solarElevationDeg()));
  }

  L022ClampedAtmosphere sampleWindowWithNightGate(
      long windowIndex, long eventAnchorEpochMillis, long solarEpochMillis, boolean nightAllowed) {
    TownAtmosphere solarSample = clockService.sampleAt(solarEpochMillis);
    return sampleWindowFromSolarSample(
        windowIndex, eventAnchorEpochMillis, solarSample, nightAllowed);
  }

  private L022ClampedAtmosphere sampleWindowFromSolarSample(
      long windowIndex,
      long eventAnchorEpochMillis,
      TownAtmosphere solarSample,
      boolean nightAllowed) {
    Weather rawWeather = clockService.weatherForWindow(windowIndex);
    Weather gatedWeather = gateWeatherByNight(rawWeather, windowIndex, nightAllowed);
    CelestialEvent event = resolveCelestialEventByNight(eventAnchorEpochMillis, nightAllowed);
    double daylight = daylightFactor(solarSample.gameHour());
    double wetness = gatedWeather.wetness + event.wetnessOffset();
    double ambientR = daylight * gatedWeather.tintR * event.tintScaleR();
    double ambientG = daylight * gatedWeather.tintG * event.tintScaleG();
    double ambientB = daylight * gatedWeather.tintB * event.tintScaleB();
    return new L022ClampedAtmosphere(
        solarSample.gameHour(),
        solarSample.solarElevationDeg(),
        gatedWeather,
        event,
        wetness,
        ambientR,
        ambientG,
        ambientB);
  }

  private CelestialEvent resolveCelestialEventByNight(long epochMillis, boolean nightAllowed) {
    LocalDate utcDate = Instant.ofEpochMilli(epochMillis).atOffset(ZoneOffset.UTC).toLocalDate();
    MonthDay monthDay = MonthDay.from(utcDate);
    if (nightAllowed) {
      CelestialEvent nocturnal = resolveNocturnalEvent(epochMillis, monthDay);
      if (nocturnal != CelestialEvent.NONE) {
        return nocturnal;
      }
    }
    return resolveSeasonalSolarEvent(monthDay);
  }

  private static Weather gateWeatherByNight(
      Weather rawWeather, long windowIndex, boolean nightAllowed) {
    if (rawWeather == Weather.AURORA && !nightAllowed) {
      return Math.floorMod(windowIndex, 2L) == 0L ? Weather.OVERCAST : Weather.SUNNY;
    }
    return rawWeather;
  }

  private CelestialEvent resolveNocturnalEvent(long epochMillis, MonthDay monthDay) {
    if (isWithinRange(monthDay, anniversaryStart, anniversaryEnd)) {
      return CelestialEvent.ANNIVERSARY_STARFALL;
    }
    double cycles = lunarCyclesAt(epochMillis);
    long lunationIndex = (long) Math.floor(cycles);
    double phase = cycles - Math.floor(cycles);
    if (isBloodMoon(lunationIndex, phase)) {
      return CelestialEvent.BLOOD_MOON;
    }
    if (isWithinRange(monthDay, WINTER_SOLSTICE_START, WINTER_SOLSTICE_END)) {
      return CelestialEvent.WINTER_SOLSTICE_AURORA;
    }
    if (isMeteorShowerDate(monthDay)) {
      return CelestialEvent.METEOR_SHOWER;
    }
    if (phase >= FULL_MOON_PHASE_MIN && phase <= FULL_MOON_PHASE_MAX) {
      return CelestialEvent.FULL_MOON;
    }
    return CelestialEvent.NONE;
  }

  private static CelestialEvent resolveSeasonalSolarEvent(MonthDay monthDay) {
    if (isWithinRange(monthDay, SPRING_EQUINOX_START, SPRING_EQUINOX_END)) {
      return CelestialEvent.SPRING_EQUINOX;
    }
    if (isWithinRange(monthDay, SUMMER_SOLSTICE_START, SUMMER_SOLSTICE_END)) {
      return CelestialEvent.SUMMER_SOLSTICE;
    }
    if (isWithinRange(monthDay, AUTUMN_EQUINOX_START, AUTUMN_EQUINOX_END)) {
      return CelestialEvent.AUTUMN_EQUINOX;
    }
    return CelestialEvent.NONE;
  }

  private static boolean isBloodMoon(long lunationIndex, double phase) {
    return Math.floorMod(lunationIndex, BLOOD_MOON_LUNATION_STRIDE) == 0L
        && phase >= BLOOD_MOON_PHASE_MIN
        && phase <= BLOOD_MOON_PHASE_MAX;
  }

  private static boolean isMeteorShowerDate(MonthDay monthDay) {
    return isWithinRange(monthDay, PERSEIDS_START, PERSEIDS_END)
        || isWithinRange(monthDay, GEMINIDS_START, GEMINIDS_END);
  }

  private static boolean isWithinRange(MonthDay target, MonthDay start, MonthDay end) {
    if (!start.isAfter(end)) {
      return !target.isBefore(start) && !target.isAfter(end);
    }
    return !target.isBefore(start) || !target.isAfter(end);
  }

  private static double lunarCyclesAt(long epochMillis) {
    double elapsedDays = (epochMillis - REFERENCE_NEW_MOON_EPOCH_MS) / MILLIS_PER_DAY;
    return elapsedDays / SYNODIC_MONTH_DAYS;
  }

  private static double daylightFactor(double gameHour) {
    double solarRad = ((gameHour - 6.0) / 24.0) * 2.0 * Math.PI;
    return 0.25 + 0.75 * Math.max(0.0, Math.sin(solarRad));
  }
}

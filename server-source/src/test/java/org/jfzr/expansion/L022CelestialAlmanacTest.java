/* 【模块职责】L022 确定性天象历、夜间门控、900 秒边界平滑插值与 [0,1] 值域契约回归测试。
 * 【上游入口与下游输出】独立 main() 入口，扫描 2026 全年 35,040 个窗口并校验所有断言，退出码 0 表示全绿。
 * 【线程模型与不变量】纯内存无 IO 隔离测试，不修改数据库、配置文件或原版资源，且恢复 JVM 默认时区。
 * 【安全修改指南（供人类与轻量 AI 阅读）】扩展 L022 天象规则或插值曲线时同步补齐本测试正反例断言。
 */

package org.jfzr.expansion;

import java.time.Instant;
import java.util.EnumMap;
import java.util.Map;
import java.util.TimeZone;
import org.jfzr.expansion.l022.CelestialEvent;
import org.jfzr.expansion.l022.L022CelestialAlmanacEngine;
import org.jfzr.expansion.l022.L022ClampedAtmosphere;
import org.jfzr.expansion.l022.L022SmoothAtmosphereBlender;
import org.jfzr.feature.zenith.TownWeatherClockService;
import org.jfzr.feature.zenith.TownWeatherClockService.TownAtmosphere;
import org.jfzr.feature.zenith.TownWeatherClockService.Weather;

public final class L022CelestialAlmanacTest {
  private static final long YEAR_2026_START_MS =
      Instant.parse("2026-01-01T00:00:00Z").toEpochMilli();
  private static final int WINDOWS_IN_2026 = 35_040; // 365 * 24 * 4
  private static final long WINDOW_MS = L022CelestialAlmanacEngine.WEATHER_WINDOW_MS;
  private static final double BOUNDARY_DELTA_LIMIT = 0.002;
  private static final double TWILIGHT_STEP_DELTA_LIMIT = 0.015;
  private static final long SECOND_MS = 1_000L;
  private static final long DAYS_30_SECONDS = 30L * 86_400L;

  private L022CelestialAlmanacTest() {}

  public static void main(String[] args) {
    verifyFullYear2026GatingAndDeterminism();
    verifyCrossTimezoneDeterminism();
    verifyBoundarySmoothInterpolation();
    verifyMidWindowTwilightSmoothTransition();
    verifyClampedAtmosphereContract();
    System.out.println("L022_CELESTIAL_ALMANAC_TEST_PASSED");
  }

  private static void verifyFullYear2026GatingAndDeterminism() {
    TownWeatherClockService rawClock = new TownWeatherClockService();
    L022CelestialAlmanacEngine channelA = new L022CelestialAlmanacEngine();
    L022CelestialAlmanacEngine channelB =
        new L022CelestialAlmanacEngine(new TownWeatherClockService());
    L022SmoothAtmosphereBlender blenderA = new L022SmoothAtmosphereBlender(channelA);
    L022SmoothAtmosphereBlender blenderB = new L022SmoothAtmosphereBlender(channelB);

    int rawDaytimeAurora = 0;
    int gatedDaytimeAurora = 0;
    int gatedDaytimeNightEvent = 0;
    Map<CelestialEvent, Integer> eventCounts = new EnumMap<>(CelestialEvent.class);
    for (CelestialEvent e : CelestialEvent.values()) {
      eventCounts.put(e, 0);
    }

    for (int i = 0; i < WINDOWS_IN_2026; i++) {
      long sampleMs = YEAR_2026_START_MS + i * WINDOW_MS + 450_000L;
      TownAtmosphere raw = rawClock.sampleAt(sampleMs);
      if (raw.weather() == Weather.AURORA
          && raw.solarElevationDeg() > L022CelestialAlmanacEngine.NIGHT_SOLAR_ELEVATION_MAX_DEG) {
        rawDaytimeAurora++;
      }

      L022ClampedAtmosphere a = channelA.sampleAt(sampleMs);
      L022ClampedAtmosphere b = channelB.sampleAt(sampleMs);
      check(a.equals(b), "Cross-channel engine mismatch at window " + i);

      L022ClampedAtmosphere ba = blenderA.sampleAt(sampleMs);
      L022ClampedAtmosphere bb = blenderB.sampleAt(sampleMs);
      check(ba.equals(bb), "Cross-channel blender mismatch at window " + i);

      checkInBounds(a, "engine window " + i);
      checkInBounds(ba, "blender window " + i);

      boolean isDayOrCivilTwilight =
          a.solarElevationDeg() > L022CelestialAlmanacEngine.NIGHT_SOLAR_ELEVATION_MAX_DEG;
      if (isDayOrCivilTwilight && a.weather() == Weather.AURORA) {
        gatedDaytimeAurora++;
      }
      if (isDayOrCivilTwilight && a.celestialEvent().isNightOnly()) {
        gatedDaytimeNightEvent++;
      }
      eventCounts.merge(a.celestialEvent(), 1, Integer::sum);
    }

    check(rawDaytimeAurora > 0, "Expected raw clock to emit daytime AURORA in 2026");
    check(gatedDaytimeAurora == 0, "Daytime AURORA must be strictly 0, got " + gatedDaytimeAurora);
    check(
        gatedDaytimeNightEvent == 0,
        "Daytime nocturnal celestial events must be strictly 0, got " + gatedDaytimeNightEvent);

    for (CelestialEvent expected : CelestialEvent.values()) {
      int count = eventCounts.get(expected);
      check(count > 0, "Expected 2026 trigger count > 0 for " + expected + ", got " + count);
    }

    System.out.println(
        "[PASS] 2026 full-year scan (35,040 windows): rawDaytimeAurora="
            + rawDaytimeAurora
            + " -> gatedDaytimeAurora=0, events="
            + eventCounts);
  }

  private static void verifyCrossTimezoneDeterminism() {
    TimeZone original = TimeZone.getDefault();
    try {
      L022SmoothAtmosphereBlender utcBlender = new L022SmoothAtmosphereBlender();
      long[] probeTimestamps = {
        Instant.parse("2026-02-26T00:05:00Z").toEpochMilli(),
        Instant.parse("2026-03-20T12:00:00Z").toEpochMilli(),
        Instant.parse("2026-06-21T06:30:00Z").toEpochMilli(),
        Instant.parse("2026-08-12T22:15:00Z").toEpochMilli(),
        Instant.parse("2026-09-22T15:00:00Z").toEpochMilli(),
        Instant.parse("2026-12-13T23:00:00Z").toEpochMilli(),
        Instant.parse("2026-12-21T21:45:00Z").toEpochMilli()
      };

      TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
      L022ClampedAtmosphere[] baseline = new L022ClampedAtmosphere[probeTimestamps.length];
      for (int i = 0; i < probeTimestamps.length; i++) {
        baseline[i] = utcBlender.sampleAt(probeTimestamps[i]);
      }

      for (String tzId : new String[] {"Asia/Shanghai", "America/Los_Angeles", "Pacific/Kiritimati"}) {
        TimeZone.setDefault(TimeZone.getTimeZone(tzId));
        L022SmoothAtmosphereBlender remoteBlender = new L022SmoothAtmosphereBlender();
        for (int i = 0; i < probeTimestamps.length; i++) {
          L022ClampedAtmosphere actual = remoteBlender.sampleAt(probeTimestamps[i]);
          check(
              baseline[i].equals(actual),
              "Timezone " + tzId + " diverged at probe " + i + ": " + actual);
        }
      }
      System.out.println("[PASS] Cross-timezone UTC determinism across 4 JVM timezones");
    } finally {
      TimeZone.setDefault(original);
    }
  }

  private static void verifyBoundarySmoothInterpolation() {
    TownWeatherClockService rawClock = new TownWeatherClockService();
    L022SmoothAtmosphereBlender blender = new L022SmoothAtmosphereBlender();

    double maxRawWetJump = 0.0;
    double maxBlendedWetJump = 0.0;
    double maxBlendedRgbJump = 0.0;
    long sampleTransitionBoundary = -1L;

    for (int i = 0; i < WINDOWS_IN_2026; i++) {
      long boundary = YEAR_2026_START_MS + i * WINDOW_MS;
      TownAtmosphere rawBefore = rawClock.sampleAt(boundary - 1L);
      TownAtmosphere rawAt = rawClock.sampleAt(boundary);
      maxRawWetJump = Math.max(maxRawWetJump, Math.abs(rawAt.surfaceWetness() - rawBefore.surfaceWetness()));

      L022ClampedAtmosphere before = blender.sampleAt(boundary - 1L);
      L022ClampedAtmosphere at = blender.sampleAt(boundary);

      double dWet = Math.abs(at.surfaceWetness() - before.surfaceWetness());
      double dR = Math.abs(at.ambientR() - before.ambientR());
      double dG = Math.abs(at.ambientG() - before.ambientG());
      double dB = Math.abs(at.ambientB() - before.ambientB());
      double dRgb = Math.max(dR, Math.max(dG, dB));

      maxBlendedWetJump = Math.max(maxBlendedWetJump, dWet);
      maxBlendedRgbJump = Math.max(maxBlendedRgbJump, dRgb);

      check(
          dWet < BOUNDARY_DELTA_LIMIT,
          "Boundary dWet exceeded 0.002 at window " + i + ": dWet=" + dWet);
      check(
          dRgb < BOUNDARY_DELTA_LIMIT,
          "Boundary dRGB exceeded 0.002 at window " + i + ": dRgb=" + dRgb);

      if (sampleTransitionBoundary < 0L
          && Math.abs(rawAt.surfaceWetness() - rawBefore.surfaceWetness()) >= 0.15) {
        sampleTransitionBoundary = boundary;
      }
    }

    check(maxRawWetJump >= 0.15, "Expected raw clock to contain >=0.15 wetness step jumps");
    check(sampleTransitionBoundary >= 0L, "Expected to find a weather transition boundary");

    verifySmoothstepCurve(blender, sampleTransitionBoundary);
    System.out.printf(
        "[PASS] 35,040 boundary transitions smooth: maxRawWetJump=%.4f, maxBlendedWetJump=%.6f, maxBlendedRgbJump=%.6f%n",
        maxRawWetJump, maxBlendedWetJump, maxBlendedRgbJump);
  }

  private static void verifySmoothstepCurve(L022SmoothAtmosphereBlender blender, long boundary) {
    L022ClampedAtmosphere t0 = blender.sampleAt(boundary);
    L022ClampedAtmosphere tHalf = blender.sampleAt(boundary + 30_000L);
    L022ClampedAtmosphere tEnd = blender.sampleAt(boundary + 60_000L);
    double expectedMid = 0.5 * (t0.surfaceWetness() + tEnd.surfaceWetness());
    check(
        Math.abs(tHalf.surfaceWetness() - expectedMid) < 1e-6,
        "Smoothstep midpoint wetness mismatch: got " + tHalf.surfaceWetness() + ", expected " + expectedMid);
    check(L022SmoothAtmosphereBlender.smoothstep(-0.1) == 0.0, "smoothstep(-0.1) must be 0.0");
    check(L022SmoothAtmosphereBlender.smoothstep(0.5) == 0.5, "smoothstep(0.5) must be 0.5");
    check(L022SmoothAtmosphereBlender.smoothstep(1.2) == 1.0, "smoothstep(1.2) must be 1.0");
  }

  private static void verifyMidWindowTwilightSmoothTransition() {
    L022SmoothAtmosphereBlender blender = new L022SmoothAtmosphereBlender();
    long solsticeStartMs = Instant.parse("2026-12-21T09:50:00Z").toEpochMilli();
    long solsticeEndMs = Instant.parse("2026-12-21T09:56:00Z").toEpochMilli();
    double[] solsticeMax = scanTwilightRange(blender, solsticeStartMs, solsticeEndMs, "solstice");
    check(solsticeMax[2] > 0.0, "Expected solstice probe to cross -6.0 deg twilight gate");

    long scan30dStartMs = Instant.parse("2026-12-01T00:00:00Z").toEpochMilli();
    double[] scan30dMax = verify30DayTwilightCrossings(blender, scan30dStartMs);
    check(scan30dMax[2] >= 600.0, "Expected >= 600 twilight crossings in 30 days, got " + scan30dMax[2]);

    verifyTwilightCrossTimezoneDeterminism(Instant.parse("2026-12-21T09:52:49Z").toEpochMilli());
    System.out.printf(
        "[PASS] Mid-window twilight smooth transition: solstice(maxWet=%.5f, maxRgb=%.5f), 30d(crossings=%.0f, maxWet=%.5f, maxRgb=%.5f)%n",
        solsticeMax[0], solsticeMax[1], scan30dMax[2], scan30dMax[0], scan30dMax[1]);
  }

  private static double[] scanTwilightRange(
      L022SmoothAtmosphereBlender blender, long startMs, long endMs, String label) {
    L022ClampedAtmosphere prev = blender.sampleAt(startMs);
    checkTwilightSampleContract(prev, label + "@" + startMs);
    double maxWet = 0.0;
    double maxRgb = 0.0;
    int crossings = 0;

    for (long ts = startMs + SECOND_MS; ts <= endMs; ts += SECOND_MS) {
      L022ClampedAtmosphere cur = blender.sampleAt(ts);
      checkTwilightSampleContract(cur, label + "@" + ts);
      double dWet = Math.abs(cur.surfaceWetness() - prev.surfaceWetness());
      double dRgb = maxRgbDelta(prev, cur);
      maxWet = Math.max(maxWet, dWet);
      maxRgb = Math.max(maxRgb, dRgb);
      check(
          dWet <= TWILIGHT_STEP_DELTA_LIMIT,
          label + " 1s dWet exceeded 0.015 at " + Instant.ofEpochMilli(ts) + ": " + dWet);
      check(
          dRgb <= TWILIGHT_STEP_DELTA_LIMIT,
          label + " 1s dRgb exceeded 0.015 at " + Instant.ofEpochMilli(ts) + ": " + dRgb);
      if (crossedTwilightGate(prev.solarElevationDeg(), cur.solarElevationDeg())) {
        crossings++;
      }
      prev = cur;
    }
    return new double[] {maxWet, maxRgb, crossings};
  }

  private static double[] verify30DayTwilightCrossings(
      L022SmoothAtmosphereBlender blender, long startMs) {
    double maxWet = 0.0;
    double maxRgb = 0.0;
    int crossings = 0;
    L022ClampedAtmosphere prev = blender.sampleAt(startMs);
    checkTwilightSampleContract(prev, "30d@0");

    for (long sec = 1L; sec <= DAYS_30_SECONDS; sec++) {
      long ts = startMs + sec * SECOND_MS;
      L022ClampedAtmosphere cur = blender.sampleAt(ts);
      boolean inTwilightBand =
          isNearTwilightBand(prev.solarElevationDeg()) || isNearTwilightBand(cur.solarElevationDeg());
      if (inTwilightBand) {
        checkTwilightSampleContract(cur, "30d@" + sec);
        double dWet = Math.abs(cur.surfaceWetness() - prev.surfaceWetness());
        double dRgb = maxRgbDelta(prev, cur);
        maxWet = Math.max(maxWet, dWet);
        maxRgb = Math.max(maxRgb, dRgb);
        check(
            dWet <= TWILIGHT_STEP_DELTA_LIMIT,
            "30d twilight 1s dWet exceeded 0.015 at " + Instant.ofEpochMilli(ts) + ": " + dWet);
        check(
            dRgb <= TWILIGHT_STEP_DELTA_LIMIT,
            "30d twilight 1s dRgb exceeded 0.015 at " + Instant.ofEpochMilli(ts) + ": " + dRgb);
      }
      if (crossedTwilightGate(prev.solarElevationDeg(), cur.solarElevationDeg())) {
        crossings++;
      }
      prev = cur;
    }
    return new double[] {maxWet, maxRgb, crossings};
  }

  private static void verifyTwilightCrossTimezoneDeterminism(long probeMs) {
    TimeZone original = TimeZone.getDefault();
    try {
      TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
      L022ClampedAtmosphere baseline = new L022SmoothAtmosphereBlender().sampleAt(probeMs);
      for (String tzId : new String[] {"Asia/Shanghai", "America/New_York", "Pacific/Auckland"}) {
        TimeZone.setDefault(TimeZone.getTimeZone(tzId));
        L022ClampedAtmosphere actual = new L022SmoothAtmosphereBlender().sampleAt(probeMs);
        check(baseline.equals(actual), "Twilight timezone " + tzId + " diverged: " + actual);
      }
    } finally {
      TimeZone.setDefault(original);
    }
  }

  private static void checkTwilightSampleContract(L022ClampedAtmosphere atmo, String context) {
    checkInBounds(atmo, context);
    if (atmo.solarElevationDeg() > L022CelestialAlmanacEngine.NIGHT_SOLAR_ELEVATION_MAX_DEG) {
      check(atmo.weather() != Weather.AURORA, context + " leaked daytime AURORA");
      check(!atmo.celestialEvent().isNightOnly(), context + " leaked daytime nightOnly event");
    }
  }

  private static boolean isNearTwilightBand(double elevationDeg) {
    return elevationDeg >= L022SmoothAtmosphereBlender.TWILIGHT_BLEND_MIN_ELEVATION_DEG - 1.0
        && elevationDeg <= L022SmoothAtmosphereBlender.TWILIGHT_BLEND_MAX_ELEVATION_DEG + 1.0;
  }

  private static boolean crossedTwilightGate(double prevElevationDeg, double curElevationDeg) {
    double gate = L022CelestialAlmanacEngine.NIGHT_SOLAR_ELEVATION_MAX_DEG;
    return (prevElevationDeg <= gate && curElevationDeg > gate)
        || (prevElevationDeg > gate && curElevationDeg <= gate);
  }

  private static double maxRgbDelta(L022ClampedAtmosphere a, L022ClampedAtmosphere b) {
    double dR = Math.abs(b.ambientR() - a.ambientR());
    double dG = Math.abs(b.ambientG() - a.ambientG());
    double dB = Math.abs(b.ambientB() - a.ambientB());
    return Math.max(dR, Math.max(dG, dB));
  }

  private static void verifyClampedAtmosphereContract() {
    double[] nonFiniteValues = {Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY};
    for (double bad : nonFiniteValues) {
      checkThrows(
          IllegalArgumentException.class,
          () -> new L022ClampedAtmosphere(bad, 0.0, Weather.SUNNY, CelestialEvent.NONE, 0.5, 0.5, 0.5, 0.5),
          "gameHour non-finite " + bad);
      checkThrows(
          IllegalArgumentException.class,
          () -> new L022ClampedAtmosphere(12.0, bad, Weather.SUNNY, CelestialEvent.NONE, 0.5, 0.5, 0.5, 0.5),
          "solarElevationDeg non-finite " + bad);
      checkThrows(
          IllegalArgumentException.class,
          () -> new L022ClampedAtmosphere(12.0, 0.0, Weather.SUNNY, CelestialEvent.NONE, bad, 0.5, 0.5, 0.5),
          "surfaceWetness non-finite " + bad);
      checkThrows(
          IllegalArgumentException.class,
          () -> new L022ClampedAtmosphere(12.0, 0.0, Weather.SUNNY, CelestialEvent.NONE, 0.5, bad, 0.5, 0.5),
          "ambientR non-finite " + bad);
      checkThrows(
          IllegalArgumentException.class,
          () -> new L022ClampedAtmosphere(12.0, 0.0, Weather.SUNNY, CelestialEvent.NONE, 0.5, 0.5, bad, 0.5),
          "ambientG non-finite " + bad);
      checkThrows(
          IllegalArgumentException.class,
          () -> new L022ClampedAtmosphere(12.0, 0.0, Weather.SUNNY, CelestialEvent.NONE, 0.5, 0.5, 0.5, bad),
          "ambientB non-finite " + bad);
    }

    L022ClampedAtmosphere clampedLow =
        new L022ClampedAtmosphere(-3.0, -120.0, Weather.RAIN, CelestialEvent.NONE, -0.5, -0.5, -0.5, -0.5);
    check(clampedLow.gameHour() == 21.0, "Negative gameHour must wrap to 21.0");
    check(clampedLow.solarElevationDeg() == -90.0, "solarElevationDeg must clamp to -90.0");
    check(clampedLow.surfaceWetness() == 0.0, "wetness -0.5 must clamp to 0.0");
    check(
        clampedLow.ambientR() == 0.0 && clampedLow.ambientG() == 0.0 && clampedLow.ambientB() == 0.0,
        "RGB -0.5 must clamp to 0.0");

    L022ClampedAtmosphere clampedHigh =
        new L022ClampedAtmosphere(27.5, 135.0, Weather.SUNNY, CelestialEvent.SPRING_EQUINOX, 2.5, 2.5, 2.5, 2.5);
    check(clampedHigh.gameHour() == 3.5, "gameHour 27.5 must wrap to 3.5");
    check(clampedHigh.solarElevationDeg() == 90.0, "solarElevationDeg must clamp to 90.0");
    check(clampedHigh.surfaceWetness() == 1.0, "wetness 2.5 must clamp to 1.0");
    check(
        clampedHigh.ambientR() == 1.0 && clampedHigh.ambientG() == 1.0 && clampedHigh.ambientB() == 1.0,
        "RGB 2.5 must clamp to 1.0");

    L022ClampedAtmosphere sanitized =
        L022ClampedAtmosphere.ofSanitized(
            Double.NaN, Double.POSITIVE_INFINITY, Weather.OVERCAST, CelestialEvent.FULL_MOON,
            Double.NEGATIVE_INFINITY, -0.5, 2.5, Double.NaN);
    checkInBounds(sanitized, "ofSanitized");
    check(sanitized.ambientR() == 0.0 && sanitized.ambientG() == 1.0, "ofSanitized must clamp finite out-of-range");

    System.out.println("[PASS] L022ClampedAtmosphere finite rejection, clamping & sanitization");
  }

  private static void checkInBounds(L022ClampedAtmosphere atmo, String context) {
    check(Double.isFinite(atmo.gameHour()) && atmo.gameHour() >= 0.0 && atmo.gameHour() < 24.0,
        context + " gameHour out of range: " + atmo.gameHour());
    check(
        Double.isFinite(atmo.solarElevationDeg())
            && atmo.solarElevationDeg() >= -90.0
            && atmo.solarElevationDeg() <= 90.0,
        context + " solarElevationDeg out of range: " + atmo.solarElevationDeg());
    checkUnit(atmo.surfaceWetness(), context + " surfaceWetness");
    checkUnit(atmo.ambientR(), context + " ambientR");
    checkUnit(atmo.ambientG(), context + " ambientG");
    checkUnit(atmo.ambientB(), context + " ambientB");
  }

  private static void checkUnit(double value, String label) {
    check(Double.isFinite(value) && value >= 0.0 && value <= 1.0, label + " out of [0,1]: " + value);
  }

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static void checkThrows(Class<? extends Throwable> expected, Runnable action, String msg) {
    try {
      action.run();
    } catch (Throwable t) {
      if (expected.isInstance(t)) {
        return;
      }
      throw new AssertionError("FAIL (" + msg + "): expected " + expected.getSimpleName() + ", got " + t, t);
    }
    throw new AssertionError("FAIL (" + msg + "): expected " + expected.getSimpleName() + " but succeeded");
  }
}

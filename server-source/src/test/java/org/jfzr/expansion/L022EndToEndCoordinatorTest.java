/* 【模块职责】验证 L022TownWeatherCoordinator 统一门面的三方一致性、全年零白昼极光、v2 帧编码与 GM 预览自动回退。
 * 【上游入口与下游输出】独立 main() 回归测试入口，串联天象历、平滑插值、缓存、同步中心与 GM 控制面，0 退出码表示全绿。
 * 【线程模型与不变量】纯内存隔离测试，零数据库与外部 IO 依赖，严格校验 [0,1] 钳制与 < 1e-6 插值精度。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 L022 门面、v2 帧布局或预览桥接后须运行本测试套件。
 */

package org.jfzr.expansion;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.expansion.l022.CelestialEvent;
import org.jfzr.expansion.l022.L022CallerPrincipal;
import org.jfzr.expansion.l022.L022CelestialAlmanacEngine;
import org.jfzr.expansion.l022.L022CelestialEvent;
import org.jfzr.expansion.l022.L022ClampedAtmosphere;
import org.jfzr.expansion.l022.L022ClampedAtmosphere_PR1052;
import org.jfzr.expansion.l022.L022CommandResult;
import org.jfzr.expansion.l022.L022GmWeatherPreviewController.ResolvedSkyState;
import org.jfzr.expansion.l022.L022SmoothAtmosphereBlender;
import org.jfzr.expansion.l022.L022TownWeatherCoordinator;
import org.jfzr.expansion.l022.L022TownWeatherSyncHub.BroadcastReport;
import org.jfzr.expansion.l022.L022TownWeatherSyncHub.TownRecipient;
import org.jfzr.expansion.l022.L022WeatherSnapshotCache;
import org.jfzr.expansion.l022.L022WeatherSnapshotCache.CachedWindowSnapshot;
import org.jfzr.feature.zenith.TownWeatherClockService;
import org.jfzr.feature.zenith.TownWeatherClockService.Weather;
import org.jfzr.protocol.PacketReader;

public final class L022EndToEndCoordinatorTest {
  private static final long YEAR_2026_START_MS =
      Instant.parse("2026-01-01T00:00:00Z").toEpochMilli();
  private static final int WINDOWS_IN_2026 = 35_040;
  private static final long WINDOW_MS = L022WeatherSnapshotCache.WEATHER_WINDOW_MS;
  private static final double EPS = 1e-6;

  private L022EndToEndCoordinatorTest() {}

  public static void main(String[] args) {
    verifyThreeWayConsistencyAndFullYear2026();
    verifyWinterSolsticeAuroraV2Encoding();
    verifyBoundaryPlusOneSecondSmoothBlending();
    verifyGmPreviewBridgeAndAutoFallback();
    verifyCompatibilityModelConversions();
    System.out.println("ALL L022 END-TO-END COORDINATOR TESTS PASSED (5/5)!");
  }

  private static void verifyThreeWayConsistencyAndFullYear2026() {
    L022TownWeatherCoordinator coordinator = new L022TownWeatherCoordinator();
    int cacheDaytimeAurora = 0;
    int gmDaytimeAurora = 0;
    Map<CelestialEvent, Integer> encodedEventCounts = new EnumMap<>(CelestialEvent.class);
    for (CelestialEvent e : CelestialEvent.values()) {
      encodedEventCounts.put(e, 0);
    }

    for (int i = 0; i < WINDOWS_IN_2026; i++) {
      long canonicalStableMs =
          YEAR_2026_START_MS + i * WINDOW_MS + L022WeatherSnapshotCache.DEFAULT_TRANSITION_DURATION_MS;
      CachedWindowSnapshot snap = coordinator.snapshotAt(canonicalStableMs);
      ResolvedSkyState sky = coordinator.resolveSky(canonicalStableMs);
      L022ClampedAtmosphere almanac = coordinator.sampleAlmanac(canonicalStableMs);

      check(snap.atmosphere().weather() == almanac.weather(), "cache vs almanac weather mismatch at " + i);
      check(sky.effectiveWeather() == almanac.weather(), "gm vs almanac weather mismatch at " + i);
      check(snap.celestialEvent() == almanac.celestialEvent(), "cache vs almanac event mismatch at " + i);
      check(sky.canonicalCelestialEvent() == almanac.celestialEvent(), "gm vs almanac event mismatch at " + i);
      assertAtmosphereClose(snap.clampedAtmosphere(), almanac, "cache vs almanac at " + i);
      assertAtmosphereClose(sky.canonicalAtmosphere(), almanac, "gm vs almanac at " + i);
      check(Math.abs(sky.atmosphere().wetness() - almanac.surfaceWetness()) < EPS, "legacy wetness mismatch");
      check(Math.abs(sky.atmosphere().tintR() - almanac.ambientR()) < EPS, "legacy tintR mismatch");
      check(Math.abs(sky.atmosphere().tintG() - almanac.ambientG()) < EPS, "legacy tintG mismatch");
      check(Math.abs(sky.atmosphere().tintB() - almanac.ambientB()) < EPS, "legacy tintB mismatch");

      boolean isDayOrTwilight =
          almanac.solarElevationDeg() > L022CelestialAlmanacEngine.NIGHT_SOLAR_ELEVATION_MAX_DEG;
      if (isDayOrTwilight && snap.atmosphere().weather() == Weather.AURORA) {
        cacheDaytimeAurora++;
      }
      if (isDayOrTwilight && sky.effectiveWeather() == Weather.AURORA) {
        gmDaytimeAurora++;
      }

      CelestialEvent decoded = L022WeatherSnapshotCache.decodeCelestialEvent(snap.payloadCopy());
      check(decoded == almanac.celestialEvent(), "v2 decoded event mismatch at " + i);
      encodedEventCounts.merge(decoded, 1, Integer::sum);
    }

    check(cacheDaytimeAurora == 0, "Cache daytime AURORA must be 0, got " + cacheDaytimeAurora);
    check(gmDaytimeAurora == 0, "GM controller daytime AURORA must be 0, got " + gmDaytimeAurora);
    for (CelestialEvent expected : CelestialEvent.values()) {
      check(
          encodedEventCounts.get(expected) > 0,
          "Expected v2 frame to encode " + expected + " at least once in 2026");
    }
    System.out.println("[PASS] 2026 35,040-window 3-way consistency, 0 daytime AURORA, all 9 events encoded");
  }

  private static void verifyWinterSolsticeAuroraV2Encoding() {
    L022TownWeatherCoordinator coordinator = new L022TownWeatherCoordinator();
    long winterSolsticeMs = Instant.parse("2026-12-21T00:00:00Z").toEpochMilli();
    CachedWindowSnapshot snap = coordinator.snapshotAt(winterSolsticeMs);
    ResolvedSkyState sky = coordinator.resolveSky(winterSolsticeMs);
    L022ClampedAtmosphere almanac = coordinator.sampleAlmanac(winterSolsticeMs);

    check(almanac.celestialEvent() == CelestialEvent.WINTER_SOLSTICE_AURORA,
        "Almanac must emit WINTER_SOLSTICE_AURORA at 2026-12-21T00:00:00Z");
    check(snap.celestialEvent() == CelestialEvent.WINTER_SOLSTICE_AURORA,
        "Snapshot must carry WINTER_SOLSTICE_AURORA");
    check(sky.canonicalCelestialEvent() == CelestialEvent.WINTER_SOLSTICE_AURORA,
        "GM resolveSky must carry WINTER_SOLSTICE_AURORA");

    byte[] payload = snap.payloadCopy();
    check(payload.length == L022WeatherSnapshotCache.FRAME_V2_PAYLOAD_LENGTH, "v2 payload length must be 95");
    PacketReader reader = new PacketReader(payload);
    check(reader.u32() == Integer.toUnsignedLong(L022WeatherSnapshotCache.FRAME_MAGIC), "magic mismatch");
    check(reader.u16() == L022WeatherSnapshotCache.FRAME_PROTOCOL_VERSION, "version must be 2");
    CelestialEvent decoded = L022WeatherSnapshotCache.decodeCelestialEvent(payload);
    check(decoded == CelestialEvent.WINTER_SOLSTICE_AURORA,
        "v2 payload tail must encode WINTER_SOLSTICE_AURORA, got " + decoded);
    System.out.println("[PASS] Winter Solstice 2026-12-21T00:00:00Z encodes WINTER_SOLSTICE_AURORA in v2 frame");
  }

  private static void verifyBoundaryPlusOneSecondSmoothBlending() {
    L022TownWeatherCoordinator coordinator = new L022TownWeatherCoordinator();
    long boundaryPlus1s = Instant.parse("2026-01-01T00:15:01Z").toEpochMilli();
    CachedWindowSnapshot snap = coordinator.snapshotAt(boundaryPlus1s);
    L022SmoothAtmosphereBlender referenceBlender =
        new L022SmoothAtmosphereBlender(
            coordinator.almanacEngine(), L022WeatherSnapshotCache.DEFAULT_TRANSITION_DURATION_MS);
    L022ClampedAtmosphere expected = referenceBlender.sampleAt(boundaryPlus1s);

    check(snap.inTransition(), "Snapshot at 900s boundary +1s must be in transition");
    assertAtmosphereClose(snap.clampedAtmosphere(), expected, "900s boundary +1s");
    checkUnitRange(snap.clampedAtmosphere());
    System.out.println("[PASS] 900s boundary +1s matches L022SmoothAtmosphereBlender within < 1e-6");
  }

  private static void verifyGmPreviewBridgeAndAutoFallback() {
    long baseMs = Instant.parse("2026-06-15T12:15:20Z").toEpochMilli();
    Clock fixed = Clock.fixed(Instant.ofEpochMilli(baseMs), ZoneOffset.UTC);
    L022TownWeatherCoordinator coordinator =
        new L022TownWeatherCoordinator(fixed, new TownWeatherClockService(fixed));
    L022CallerPrincipal gm = new L022CallerPrincipal("gm_coordinator", "GM_OPERATOR", false);

    CachedWindowSnapshot before = coordinator.snapshotAt(baseMs);
    check(before.previewVersion() == L022WeatherSnapshotCache.NO_PREVIEW_VERSION, "Initial previewVersion=0");

    L022CommandResult applied =
        coordinator
            .gmPreviewController()
            .setPreview(gm, Weather.STORM, L022CelestialEvent.BLOOD_MOON, 60, "blood_moon_preview", baseMs);
    check(applied.allowed() && applied.statusCode() == 200, "GM preview set must succeed");

    CachedWindowSnapshot during = coordinator.snapshotAt(baseMs + 1_000L);
    ResolvedSkyState duringSky = coordinator.resolveSky(baseMs + 1_000L);
    check(during != before, "Snapshot cache must immediately refresh on GM preview");
    check(during.previewVersion() == applied.activePreview().version(), "previewVersion must match GM version");
    check(during.snapshotVersion() != before.snapshotVersion(), "snapshotVersion must change");
    check(during.atmosphere().weather() == Weather.STORM, "Preview weather must be STORM");
    check(during.celestialEvent() == CelestialEvent.BLOOD_MOON, "Preview event must be BLOOD_MOON");
    check(
        L022WeatherSnapshotCache.decodeCelestialEvent(during.payloadCopy()) == CelestialEvent.BLOOD_MOON,
        "v2 frame must encode BLOOD_MOON during GM preview");
    check(duringSky.effectiveWeather() == Weather.STORM, "resolveSky weather must match STORM");
    check(duringSky.canonicalCelestialEvent() == CelestialEvent.BLOOD_MOON, "resolveSky event must match");

    AtomicReference<byte[]> broadcasted = new AtomicReference<>();
    TownRecipient player = new TownRecipient(9001L, "town_square", true, broadcasted::set);
    BroadcastReport report = coordinator.syncHub().tickTransitionBroadcast(baseMs + 1_000L, List.of(player));
    check(report.sentCount() == 1 && broadcasted.get() != null, "Broadcast must deliver preview frame");
    check(
        L022WeatherSnapshotCache.decodeCelestialEvent(broadcasted.get()) == CelestialEvent.BLOOD_MOON,
        "Broadcasted v2 frame must carry BLOOD_MOON");

    long afterExpiryMs = baseMs + 61_000L;
    CachedWindowSnapshot reverted = coordinator.snapshotAt(afterExpiryMs);
    L022ClampedAtmosphere expectedAlmanac = coordinator.sampleAlmanac(reverted.canonicalEpochMs());
    check(reverted.previewVersion() == L022WeatherSnapshotCache.NO_PREVIEW_VERSION,
        "Expired GM preview must auto-revert previewVersion to 0");
    check(reverted.atmosphere().weather() == expectedAlmanac.weather(),
        "Reverted weather must match almanac");
    check(reverted.celestialEvent() == expectedAlmanac.celestialEvent(),
        "Reverted celestialEvent must match almanac");
    check(
        L022WeatherSnapshotCache.decodeCelestialEvent(reverted.payloadCopy())
            == expectedAlmanac.celestialEvent(),
        "Reverted v2 frame must encode almanac celestialEvent");
    System.out.println("[PASS] GM preview activeOverrideAt bridge, v2 broadcast & TTL auto-fallback");
  }

  private static void verifyCompatibilityModelConversions() {
    check(L022CelestialEvent.BLOOD_MOON.toCanonical() == CelestialEvent.BLOOD_MOON, "BLOOD_MOON map");
    check(L022CelestialEvent.METEOR_SHOWER.toCanonical() == CelestialEvent.METEOR_SHOWER, "METEOR_SHOWER map");
    check(
        L022CelestialEvent.AURORA_BOREALIS.toCanonical() == CelestialEvent.WINTER_SOLSTICE_AURORA,
        "AURORA_BOREALIS map");
    check(
        L022CelestialEvent.STARFALL.toCanonical() == CelestialEvent.ANNIVERSARY_STARFALL,
        "STARFALL map");
    check(CelestialEvent.WINTER_SOLSTICE_AURORA.toLegacy() == L022CelestialEvent.AURORA_BOREALIS, "reverse map");
    check(CelestialEvent.ANNIVERSARY_STARFALL.toLegacy() == L022CelestialEvent.STARFALL, "reverse starfall");

    L022ClampedAtmosphere canonical =
        new L022ClampedAtmosphere(12.0, 45.0, Weather.RAIN, CelestialEvent.FULL_MOON, 0.72, 0.51, 0.63, 0.79);
    L022ClampedAtmosphere_PR1052 legacy = L022ClampedAtmosphere_PR1052.fromCanonical(canonical);
    L022ClampedAtmosphere roundTrip =
        legacy.toCanonical(12.0, 45.0, Weather.RAIN, CelestialEvent.FULL_MOON);
    check(canonical.equals(roundTrip), "Canonical <-> PR1052 atmosphere round-trip must be lossless");
    System.out.println("[PASS] Bidirectional compatibility adapters verified");
  }

  private static void assertAtmosphereClose(
      L022ClampedAtmosphere actual, L022ClampedAtmosphere expected, String label) {
    check(Math.abs(actual.surfaceWetness() - expected.surfaceWetness()) < EPS, label + " wetness mismatch");
    check(Math.abs(actual.ambientR() - expected.ambientR()) < EPS, label + " ambientR mismatch");
    check(Math.abs(actual.ambientG() - expected.ambientG()) < EPS, label + " ambientG mismatch");
    check(Math.abs(actual.ambientB() - expected.ambientB()) < EPS, label + " ambientB mismatch");
  }

  private static void checkUnitRange(L022ClampedAtmosphere atmo) {
    check(atmo.surfaceWetness() >= 0.0 && atmo.surfaceWetness() <= 1.0, "wetness out of [0,1]");
    check(atmo.ambientR() >= 0.0 && atmo.ambientR() <= 1.0, "ambientR out of [0,1]");
    check(atmo.ambientG() >= 0.0 && atmo.ambientG() <= 1.0, "ambientG out of [0,1]");
    check(atmo.ambientB() >= 0.0 && atmo.ambientB() <= 1.0, "ambientB out of [0,1]");
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }
}

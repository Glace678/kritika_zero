// 【模块职责】验证 L022 GM 天气预览控制器的零信任 RBAC 拦截、有界 TTL 自动回退与环形 SHA-256 审计链。
// 【上游入口与下游输出】独立 Java 21 回归测试入口，校验控制器、钳制渲染输出与只读观测视图的全部契约。
// 【线程模型与不变量】使用固定模拟 UTC 时钟隔离执行，零外部 IO 与数据库依赖，失败直接抛出 AssertionError。
// 【安全修改指南】修改 org.jfzr.expansion.l022 任意类后必须运行本测试并确保 0 退出码。
package org.jfzr.expansion;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.expansion.l022.L022AuditChain;
import org.jfzr.expansion.l022.L022CallerPrincipal;
import org.jfzr.expansion.l022.L022CelestialEvent;
import org.jfzr.expansion.l022.L022ClampedAtmosphere_PR1052;
import org.jfzr.expansion.l022.L022CommandResult;
import org.jfzr.expansion.l022.L022GmWeatherPreviewController;
import org.jfzr.expansion.l022.L022WeatherObservabilityView;
import org.jfzr.feature.zenith.TownWeatherClockService;

public final class L022GmPreviewRbacTest {
  private static final long BASE_EPOCH_MS = Instant.parse("2025-01-01T00:00:00Z").toEpochMilli();
  private static int assertions;

  public static void main(String[] args) {
    testZeroTrustRbacDenials();
    testPrivilegedPreviewTtlAndLazyFallback();
    testInvalidTtlBoundsAndBoundedAuditChain();
    testStormBurstInterceptionAndClamping();
    testUnknownActionRbacAndNullSafety();
    testUnknownActionFloodPreservesAuditChain();
    System.out.println("PASS L022GmPreviewRbacTest (" + assertions + " assertions)");
  }

  private static void testZeroTrustRbacDenials() {
    var controller = new L022GmWeatherPreviewController(fixedClock(BASE_EPOCH_MS));
    L022CallerPrincipal[] unauthorized = {
      new L022CallerPrincipal("viewer01", "VIEWER", false),
      new L022CallerPrincipal("anon01", null, false),
      new L022CallerPrincipal("blank01", "   ", false),
      new L022CallerPrincipal("unknown01", "MODERATOR", false),
      new L022CallerPrincipal("lower01", "super_admin", false),
      new L022CallerPrincipal("forgedPlayer1", "SUPER_ADMIN", true),
      new L022CallerPrincipal("forgedPlayer2", "GM_OPERATOR", true),
      null
    };

    long expectedDenials = 0L;
    for (L022CallerPrincipal caller : unauthorized) {
      L022CommandResult setRes =
          controller.setPreview(
              caller,
              TownWeatherClockService.Weather.STORM,
              L022CelestialEvent.BLOOD_MOON,
              60,
              "unauthorized_probe",
              BASE_EPOCH_MS);
      expectedDenials++;
      check(!setRes.allowed(), "unauthorized setPreview must be denied");
      check(setRes.statusCode() == 403, "unauthorized setPreview statusCode must be 403");
      check("FORBIDDEN".equals(setRes.statusText()), "statusText must be FORBIDDEN");
      check(controller.currentActivePreview(BASE_EPOCH_MS) == null, "state must stay null");

      L022CommandResult clearRes = controller.clearPreview(caller, "clear_probe", BASE_EPOCH_MS);
      expectedDenials++;
      check(!clearRes.allowed(), "unauthorized clearPreview must be denied");
      check(clearRes.statusCode() == 403, "unauthorized clearPreview statusCode must be 403");
    }

    check(
        controller.unauthorizedAttemptCount() == expectedDenials,
        "unauthorizedAttemptCount must match denial attempts");
    check(
        controller.auditChain().size() == expectedDenials,
        "all denial attempts must be recorded in audit chain");
    check(controller.auditChain().verifyChain(), "audit chain must verify after denials");
  }

  private static void testPrivilegedPreviewTtlAndLazyFallback() {
    var controller = new L022GmWeatherPreviewController(fixedClock(BASE_EPOCH_MS));
    L022WeatherObservabilityView view = controller.observabilityView();
    var gm = new L022CallerPrincipal("gm_alice", "GM_OPERATOR", false);
    var superAdmin = new L022CallerPrincipal("root_admin", "SUPER_ADMIN", false);
    var forgedPlayer = new L022CallerPrincipal("player_hacker", "SUPER_ADMIN", true);

    L022CommandResult applied =
        controller.setPreview(
            gm,
            TownWeatherClockService.Weather.STORM,
            L022CelestialEvent.BLOOD_MOON,
            60,
            "qa_blood_moon_check",
            BASE_EPOCH_MS);
    check(applied.allowed() && applied.statusCode() == 200, "GM_OPERATOR setPreview must succeed");

    L022CommandResult forgedClear = controller.clearPreview(forgedPlayer, "hijack", BASE_EPOCH_MS);
    check(!forgedClear.allowed() && forgedClear.statusCode() == 403, "forged player clear denied");
    check(
        controller.currentActivePreview(BASE_EPOCH_MS) != null,
        "forged player denial must not clear active preview");

    Map<String, Object> activeSnap = view.snapshotStatus(BASE_EPOCH_MS);
    check(Boolean.TRUE.equals(activeSnap.get("gmPreviewActive")), "gmPreviewActive must be true");
    check("BLOOD_MOON".equals(activeSnap.get("activeCelestialEvent")), "BLOOD_MOON must be active");
    check("STORM".equals(activeSnap.get("effectiveWeather")), "effectiveWeather must be STORM");
    check(Long.valueOf(60L).equals(activeSnap.get("remainingTtlSeconds")), "remainingTtl == 60");
    checkClampedSnapshot(activeSnap);
    checkUnmodifiableMap(activeSnap);

    Map<String, Object> midSnap = view.snapshotStatus(BASE_EPOCH_MS + 30_000L);
    check(Boolean.TRUE.equals(midSnap.get("gmPreviewActive")), "preview still active at +30s");
    check(Long.valueOf(30L).equals(midSnap.get("remainingTtlSeconds")), "remainingTtl == 30");

    long expiredMs = BASE_EPOCH_MS + 61_000L;
    Map<String, Object> fallbackSnap = view.snapshotStatus(expiredMs);
    var referenceClock = new TownWeatherClockService(fixedClock(expiredMs));
    TownWeatherClockService.TownAtmosphere refAtmo = referenceClock.sampleAt(expiredMs);
    check(Boolean.FALSE.equals(fallbackSnap.get("gmPreviewActive")), "must auto-fallback at +61s");
    check(Long.valueOf(0L).equals(fallbackSnap.get("remainingTtlSeconds")), "remainingTtl == 0");
    check("NONE".equals(fallbackSnap.get("activeCelestialEvent")), "celestial must reset to NONE");
    check(
        refAtmo.weather().name().equals(fallbackSnap.get("effectiveWeather")),
        "effectiveWeather must match deterministic UTC calendar clock");
    check(
        refAtmo.weather().name().equals(fallbackSnap.get("baseWeather")),
        "baseWeather must match deterministic UTC calendar clock");
    check(
        controller.currentActivePreview(expiredMs) == null,
        "expired preview must be lazily cleared via CAS");
    checkClampedSnapshot(fallbackSnap);

    L022CommandResult superSet =
        controller.setPreview(
            superAdmin,
            TownWeatherClockService.Weather.AURORA,
            L022CelestialEvent.AURORA_BOREALIS,
            120,
            "super_admin_preview",
            expiredMs);
    check(superSet.allowed() && superSet.statusCode() == 200, "SUPER_ADMIN setPreview must pass");
    L022CommandResult superClear =
        controller.clearPreview(superAdmin, "manual_restore", expiredMs + 5_000L);
    check(superClear.allowed() && superClear.statusCode() == 200, "SUPER_ADMIN clear must pass");
    check(
        controller.currentActivePreview(expiredMs + 5_000L) == null,
        "manual clear must remove active preview");
  }

  private static void testInvalidTtlBoundsAndBoundedAuditChain() {
    var controller = new L022GmWeatherPreviewController(fixedClock(BASE_EPOCH_MS));
    var gm = new L022CallerPrincipal("gm_bob", "GM_OPERATOR", false);
    int[] invalidTtls = {0, -1, 9, 3601, 86400};
    for (int ttl : invalidTtls) {
      L022CommandResult res =
          controller.setPreview(
              gm,
              TownWeatherClockService.Weather.RAIN,
              L022CelestialEvent.METEOR_SHOWER,
              ttl,
              "invalid_ttl_test",
              BASE_EPOCH_MS);
      check(!res.allowed() && res.statusCode() == 400, "invalid TTL must be rejected: " + ttl);
    }

    L022CommandResult nullWeather =
        controller.setPreview(gm, null, L022CelestialEvent.NONE, 60, "null_weather", BASE_EPOCH_MS);
    check(!nullWeather.allowed() && nullWeather.statusCode() == 400, "null weather rejected");
    L022CommandResult nullCelestial =
        controller.setPreview(
            gm, TownWeatherClockService.Weather.SUNNY, null, 60, "null_celestial", BASE_EPOCH_MS);
    check(!nullCelestial.allowed() && nullCelestial.statusCode() == 400, "null celestial rejected");

    for (int i = 0; i < 100; i++) {
      L022CommandResult res =
          controller.setPreview(
              gm,
              TownWeatherClockService.Weather.SUNNY,
              L022CelestialEvent.BLOOD_MOON,
              60,
              "batch_100_" + i,
              BASE_EPOCH_MS + i * 1_000L);
      check(res.allowed() && res.statusCode() == 200, "consecutive preview #" + i + " must pass");
    }
    check(controller.auditChain().size() <= L022AuditChain.MAX_ENTRIES, "audit ring bounded <=256");
    check(controller.auditChain().verifyChain(), "SHA-256 chain valid after 100 previews");

    for (int i = 100; i < 300; i++) {
      L022CommandResult res =
          controller.setPreview(
              gm,
              TownWeatherClockService.Weather.SNOW,
              L022CelestialEvent.STARFALL,
              60,
              "wrap_300_" + i,
              BASE_EPOCH_MS + i * 1_000L);
      check(res.allowed(), "wrap-around preview #" + i + " must pass");
    }
    check(
        controller.auditChain().size() == L022AuditChain.MAX_ENTRIES,
        "audit ring must remain capped at 256 after >300 entries");
    check(
        controller.auditChain().totalRecordedCount() > L022AuditChain.MAX_ENTRIES,
        "totalRecordedCount must exceed 256");
    check(controller.auditChain().verifyChain(), "SHA-256 chain valid after ring wrap-around");

    List<L022AuditChain.AuditEntry> entries = new ArrayList<>(controller.auditChain().snapshotEntries());
    check(L022AuditChain.verifyEntries(entries), "exported snapshot entries must verify");
    L022AuditChain.AuditEntry original = entries.get(10);
    entries.set(
        10,
        new L022AuditChain.AuditEntry(
            original.sequence(),
            original.epochMs(),
            original.actorId(),
            original.roleName(),
            original.fromPlayerChannel(),
            original.action(),
            original.outcome(),
            original.statusCode(),
            "tampered_detail",
            original.prevHash(),
            original.entryHash()));
    check(!L022AuditChain.verifyEntries(entries), "tampered audit entry must fail SHA-256 check");
  }

  private static void testStormBurstInterceptionAndClamping() {
    var controller = new L022GmWeatherPreviewController(fixedClock(BASE_EPOCH_MS), 3);
    var gm = new L022CallerPrincipal("gm_storm", "GM_OPERATOR", false);
    for (int i = 0; i < 3; i++) {
      L022CommandResult ok =
          controller.setPreview(
              gm,
              TownWeatherClockService.Weather.RAIN,
              L022CelestialEvent.NONE,
              30,
              "burst_" + i,
              BASE_EPOCH_MS);
      check(ok.allowed(), "within storm burst limit must pass");
    }
    L022CommandResult blocked =
        controller.setPreview(
            gm,
            TownWeatherClockService.Weather.RAIN,
            L022CelestialEvent.NONE,
            30,
            "burst_overflow",
            BASE_EPOCH_MS);
    check(!blocked.allowed() && blocked.statusCode() == 429, "burst overflow must return 429");
    check(controller.stormInterceptCount() == 1L, "stormInterceptCount must increment to 1");
    Map<String, Object> snap = controller.observabilityView().snapshotStatus(BASE_EPOCH_MS);
    check(Long.valueOf(1L).equals(snap.get("stormInterceptCount")), "snapshot exposes storm count");
    check(controller.observabilityView().verifyAuditChain(), "audit chain valid after storm block");

    var clamped = new L022ClampedAtmosphere_PR1052(1.85, -0.4, Double.NaN, Double.POSITIVE_INFINITY);
    check(clamped.wetness() == 1.0, "wetness > 1.0 must clamp to 1.0");
    check(clamped.tintR() == 0.0, "tintR < 0.0 must clamp to 0.0");
    check(clamped.tintG() == 0.0, "NaN tintG must clamp to 0.0");
    check(clamped.tintB() == 0.0, "Infinity tintB must clamp to 0.0");

    Map<String, Object> actionResp =
        controller.executeControlPlaneAction(
            gm,
            "preview_weather",
            Map.of("weather", "STORM", "celestial", "BLOOD_MOON", "ttlSeconds", "60"));
    check(Boolean.FALSE.equals(actionResp.get("ok")), "same-second burst still guarded in adapter");
  }

  private static void testUnknownActionRbacAndNullSafety() {
    var controller = new L022GmWeatherPreviewController(fixedClock(BASE_EPOCH_MS));
    L022CallerPrincipal[] unauthorized = {
      new L022CallerPrincipal("player_probe", "SUPER_ADMIN", true),
      null,
      new L022CallerPrincipal("viewer_probe", "VIEWER", false)
    };
    String[] unknownActions = {"probe_unknown", null, "   "};

    long expectedDenials = 0L;
    for (int i = 0; i < unauthorized.length; i++) {
      Map<String, Object> resp =
          controller.executeControlPlaneAction(unauthorized[i], unknownActions[i], Map.of());
      expectedDenials++;
      check(Boolean.FALSE.equals(resp.get("ok")), "unknown action for unprivileged must fail");
      check(Integer.valueOf(403).equals(resp.get("statusCode")), "unprivileged unknown -> 403");
      check("FORBIDDEN".equals(resp.get("statusText")), "unprivileged unknown -> FORBIDDEN");
    }
    check(
        controller.unauthorizedAttemptCount() == expectedDenials,
        "unauthorizedAttemptCount must track unknown action denials");

    var gm = new L022CallerPrincipal("gm_unknown", "GM_OPERATOR", false);
    Map<String, Object> gmNullAction = controller.executeControlPlaneAction(gm, null, Map.of());
    check(Boolean.FALSE.equals(gmNullAction.get("ok")), "GM null action must fail");
    check(Integer.valueOf(400).equals(gmNullAction.get("statusCode")), "GM null action -> 400");
    check("unknown_weather_action".equals(gmNullAction.get("message")), "expected message");

    List<L022AuditChain.AuditEntry> entries = controller.auditChain().snapshotEntries();
    L022AuditChain.AuditEntry last = entries.get(entries.size() - 1);
    check("UNKNOWN_ACTION".equals(last.action()), "GM unknown audit action must be UNKNOWN_ACTION");
    check("REJECTED_400".equals(last.outcome()), "GM unknown audit outcome must be REJECTED_400");
    check(last.statusCode() == 400, "GM unknown audit statusCode must be 400");
    check(controller.auditChain().verifyChain(), "audit chain valid after unknown action checks");
  }

  private static void testUnknownActionFloodPreservesAuditChain() {
    var gm = new L022CallerPrincipal("gm_seed", "GM_OPERATOR", false);
    var player = new L022CallerPrincipal("player_flood", "PLAYER", true);
    var viewer = new L022CallerPrincipal("viewer_flood", "VIEWER", false);
    L022CallerPrincipal[] attackers = {player, null, viewer};

    var unauthController = new L022GmWeatherPreviewController(fixedClock(BASE_EPOCH_MS), 4);
    seedForensicEntries(unauthController, gm, player);
    String[] floodActions = {null, "  ", "flood_unknown"};
    for (int i = 0; i < 260; i++) {
      String action = floodActions[i % floodActions.length];
      Map<String, Object> resp =
          unauthController.executeControlPlaneAction(attackers[i % attackers.length], action, null);
      int expectedStatus = i < 4 ? 403 : 429;
      check(Boolean.FALSE.equals(resp.get("ok")), "flood #" + i + " must be rejected");
      check(
          Integer.valueOf(expectedStatus).equals(resp.get("statusCode")),
          "unprivileged flood #" + i + " expected " + expectedStatus);
    }
    check(unauthController.unauthorizedAttemptCount() == 5L, "1 seed + 4 unauth unknown denials");
    check(unauthController.stormInterceptCount() == 256L, "256 storm intercepts expected");
    assertForensicEntriesPreserved(unauthController, 7, 1);

    var gmController = new L022GmWeatherPreviewController(fixedClock(BASE_EPOCH_MS), 4);
    seedForensicEntries(gmController, gm, player);
    for (int i = 0; i < 260; i++) {
      Map<String, Object> resp =
          gmController.executeControlPlaneAction(gm, "gm_unknown_" + i, Map.of());
      int expectedStatus = i < 4 ? 400 : 429;
      check(Boolean.FALSE.equals(resp.get("ok")), "GM unknown flood #" + i + " must fail");
      check(
          Integer.valueOf(expectedStatus).equals(resp.get("statusCode")),
          "GM unknown flood #" + i + " expected " + expectedStatus);
    }
    check(gmController.unauthorizedAttemptCount() == 1L, "only seeded denial counted for GM flood");
    check(gmController.stormInterceptCount() == 256L, "GM unknown flood storm intercepts == 256");
    assertForensicEntriesPreserved(gmController, 7, 1);
  }

  private static void seedForensicEntries(
      L022GmWeatherPreviewController controller,
      L022CallerPrincipal gm,
      L022CallerPrincipal player) {
    L022CommandResult seedSet =
        controller.setPreview(
            gm,
            TownWeatherClockService.Weather.STORM,
            L022CelestialEvent.BLOOD_MOON,
            60,
            "forensic_seed",
            BASE_EPOCH_MS - 2_000L);
    check(seedSet.allowed() && seedSet.statusCode() == 200, "forensic SET_PREVIEW seed must pass");
    L022CommandResult seedDenied =
        controller.clearPreview(player, "forensic_denied_seed", BASE_EPOCH_MS - 1_000L);
    check(!seedDenied.allowed() && seedDenied.statusCode() == 403, "forensic DENIED_403 seed");
  }

  private static void assertForensicEntriesPreserved(
      L022GmWeatherPreviewController controller, int expectedSize, int expectedStormAudits) {
    List<L022AuditChain.AuditEntry> entries = controller.auditChain().snapshotEntries();
    check(entries.size() == expectedSize, "audit chain size must stay bounded at " + expectedSize);
    long setPreviewCount = entries.stream().filter(e -> "SET_PREVIEW".equals(e.action())).count();
    long denied403Count = entries.stream().filter(e -> "DENIED_403".equals(e.outcome())).count();
    long storm429Count =
        entries.stream().filter(e -> "INTERCEPTED_STORM_429".equals(e.outcome())).count();
    check(setPreviewCount >= 1L, "historical SET_PREVIEW forensic entry must be preserved");
    check(denied403Count >= 1L, "historical DENIED_403 forensic entry must be preserved");
    check(storm429Count == expectedStormAudits, "only one INTERCEPTED_STORM_429 per burst window");
    check(controller.auditChain().verifyChain(), "audit chain must remain valid after 260 flood");
  }

  private static void checkClampedSnapshot(Map<String, Object> snapshot) {
    String[] keys = {"wetness", "tintR", "tintG", "tintB"};
    for (String key : keys) {
      double val = ((Number) snapshot.get(key)).doubleValue();
      check(Double.isFinite(val) && val >= 0.0 && val <= 1.0, key + " out of [0,1]: " + val);
    }
  }

  private static void checkUnmodifiableMap(Map<String, Object> map) {
    try {
      map.put("tamper", true);
      throw new AssertionError("snapshotStatus map must be unmodifiable");
    } catch (UnsupportedOperationException expected) {
      assertions++;
    }
  }

  private static Clock fixedClock(long epochMs) {
    return Clock.fixed(Instant.ofEpochMilli(epochMs), ZoneOffset.UTC);
  }

  private static void check(boolean condition, String message) {
    assertions++;
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}

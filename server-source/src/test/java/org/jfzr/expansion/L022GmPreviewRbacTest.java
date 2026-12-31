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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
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
    testClearPreviewRateLimitAndAuditRetention();
    testConcurrentStormBurstWindowAtomicity();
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

  private static void testClearPreviewRateLimitAndAuditRetention() {
    var burstCtrl = new L022GmWeatherPreviewController(fixedClock(BASE_EPOCH_MS), 3);
    var gm = new L022CallerPrincipal("gm_clear_guard", "GM_OPERATOR", false);
    var intruder = new L022CallerPrincipal("player_intruder", "SUPER_ADMIN", true);

    L022CommandResult denied =
        burstCtrl.setPreview(
            intruder, TownWeatherClockService.Weather.STORM, L022CelestialEvent.BLOOD_MOON, 60, "probe", BASE_EPOCH_MS);
    check(denied.statusCode() == 403, "intruder must be denied with 403");
    L022CommandResult setOk =
        burstCtrl.setPreview(
            gm, TownWeatherClockService.Weather.RAIN, L022CelestialEvent.NONE, 60, "valid_set", BASE_EPOCH_MS);
    check(setOk.statusCode() == 200, "GM setPreview must succeed");

    int okClears = 0;
    int blockedClears = 0;
    for (int i = 0; i < 260; i++) {
      L022CommandResult res = burstCtrl.clearPreview(gm, "clear_flood_" + i, BASE_EPOCH_MS);
      if (res.statusCode() == 200) {
        okClears++;
      } else if (res.statusCode() == 429) {
        blockedClears++;
      }
    }
    check(okClears == 2, "remaining 2 calls in limit=3 window must pass, got " + okClears);
    check(blockedClears == 258, "258 overflow clearPreview calls must return 429, got " + blockedClears);
    checkAuditRetainsEvents(burstCtrl.auditChain(), "DENIED_403", "SET_PREVIEW");

    var defaultCtrl = new L022GmWeatherPreviewController(fixedClock(BASE_EPOCH_MS));
    defaultCtrl.setPreview(
        intruder, TownWeatherClockService.Weather.STORM, L022CelestialEvent.BLOOD_MOON, 60, "probe", BASE_EPOCH_MS);
    defaultCtrl.setPreview(
        gm, TownWeatherClockService.Weather.SNOW, L022CelestialEvent.STARFALL, 60, "valid_set", BASE_EPOCH_MS);
    for (int i = 0; i < 260; i++) {
      L022CommandResult res =
          defaultCtrl.clearPreview(gm, "noop_clear_" + i, BASE_EPOCH_MS + i * 1_000L);
      check(res.statusCode() == 200, "spaced idempotent clear must return 200");
    }
    check(defaultCtrl.auditChain().size() == 3, "idempotent no-op clears must not flood audit chain");
    checkAuditRetainsEvents(defaultCtrl.auditChain(), "DENIED_403", "SET_PREVIEW");
  }

  private static void checkAuditRetainsEvents(L022AuditChain chain, String outcome, String action) {
    List<L022AuditChain.AuditEntry> entries = chain.snapshotEntries();
    boolean hasOutcome = entries.stream().anyMatch(e -> outcome.equals(e.outcome()));
    boolean hasAction = entries.stream().anyMatch(e -> action.equals(e.action()));
    check(hasOutcome, "audit chain must retain " + outcome + " entry");
    check(hasAction, "audit chain must retain " + action + " entry");
    check(chain.verifyChain(), "audit chain SHA-256 integrity must remain valid");
  }

  private static void testConcurrentStormBurstWindowAtomicity() {
    int limit = 4;
    int threads = 16;
    var controller = new L022GmWeatherPreviewController(fixedClock(BASE_EPOCH_MS), limit);
    var gm = new L022CallerPrincipal("gm_concurrent", "GM_OPERATOR", false);
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      for (int sec = 0; sec < 3; sec++) {
        long ts = BASE_EPOCH_MS + sec * 1_000L;
        CountDownLatch gate = new CountDownLatch(1);
        AtomicInteger allowed = new AtomicInteger();
        AtomicInteger blocked = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
          int idx = t;
          futures.add(pool.submit(() -> {
            try {
              gate.await();
            } catch (InterruptedException ignored) {
              Thread.currentThread().interrupt();
            }
            L022CommandResult res = (idx % 2 == 0)
                ? controller.setPreview(
                    gm, TownWeatherClockService.Weather.RAIN, L022CelestialEvent.NONE, 30, "race", ts)
                : controller.clearPreview(gm, "race_clear", ts);
            if (res.statusCode() == 200) {
              allowed.incrementAndGet();
            } else if (res.statusCode() == 429) {
              blocked.incrementAndGet();
            }
          }));
        }
        gate.countDown();
        for (Future<?> future : futures) {
          future.get();
        }
        check(allowed.get() == limit, "second " + sec + " must allow exactly " + limit + ", got " + allowed.get());
        check(blocked.get() == threads - limit, "second " + sec + " must block " + (threads - limit));
      }
      check(controller.auditChain().verifyChain(), "audit chain valid after concurrent storm bursts");
    } catch (Exception err) {
      throw new AssertionError("Concurrent storm burst test failed", err);
    } finally {
      pool.shutdownNow();
    }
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

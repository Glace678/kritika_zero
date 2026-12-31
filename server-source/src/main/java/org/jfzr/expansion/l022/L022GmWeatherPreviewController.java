// 【模块职责】实现零信任 RBAC 鉴权、有界 TTL 自动回退与防篡改审计的 GM 天气预览控制器。
// 【上游入口与下游输出】接收控制面或接线层预览/清除命令，输出结构化结果并驱动只读观测视图与历法时钟回退。
// 【线程模型与不变量】单一 AtomicReference 维护 ActivePreview，读取期 CAS 惰性清除过期状态；TTL 强制约束在 [10, 3600] 秒。
// 【安全修改指南】禁止放宽角色白名单、允许玩家通道或取消 TTL 上界；修改后需运行 L022GmPreviewRbacTest。
package org.jfzr.expansion.l022;

import java.time.Clock;
import java.time.ZoneOffset;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.feature.zenith.TownWeatherClockService;

public final class L022GmWeatherPreviewController {
  public static final int MIN_TTL_SECONDS = 10;
  public static final int MAX_TTL_SECONDS = 3600;
  public static final int DEFAULT_STORM_BURST_LIMIT = 1024;
  private static final long STORM_WINDOW_MS = 1_000L;

  public record ActivePreview(
      TownWeatherClockService.Weather weather,
      L022CelestialEvent celestialEvent,
      long expiresAtEpochMs,
      String actorId,
      long version) {}

  public record ResolvedSkyState(
      long authoritativeUtcEpochMs,
      TownWeatherClockService.DayPhase dayPhase,
      double solarElevationDeg,
      TownWeatherClockService.Weather baseWeather,
      TownWeatherClockService.Weather effectiveWeather,
      L022CelestialEvent activeCelestialEvent,
      L022ClampedAtmosphere_PR1052 atmosphere,
      boolean gmPreviewActive,
      long remainingTtlSeconds,
      ActivePreview activePreview,
      CelestialEvent canonicalCelestialEvent,
      L022ClampedAtmosphere canonicalAtmosphere) {
    public ResolvedSkyState(
        long authoritativeUtcEpochMs,
        TownWeatherClockService.DayPhase dayPhase,
        double solarElevationDeg,
        TownWeatherClockService.Weather baseWeather,
        TownWeatherClockService.Weather effectiveWeather,
        L022CelestialEvent activeCelestialEvent,
        L022ClampedAtmosphere_PR1052 atmosphere,
        boolean gmPreviewActive,
        long remainingTtlSeconds,
        ActivePreview activePreview) {
      this(
          authoritativeUtcEpochMs,
          dayPhase,
          solarElevationDeg,
          baseWeather,
          effectiveWeather,
          activeCelestialEvent,
          atmosphere,
          gmPreviewActive,
          remainingTtlSeconds,
          activePreview,
          CelestialEvent.fromLegacy(activeCelestialEvent),
          atmosphere.toCanonical(
              0.0, solarElevationDeg, effectiveWeather, CelestialEvent.fromLegacy(activeCelestialEvent)));
    }
  }

  private final Clock timeSource;
  private final TownWeatherClockService calendarClock;
  private final L022CelestialAlmanacEngine almanacEngine;
  private final int stormBurstLimitPerSecond;
  private final AtomicReference<ActivePreview> activePreview = new AtomicReference<>();
  private final AtomicLong previewVersion = new AtomicLong(0L);
  private final AtomicLong unauthorizedAttemptCount = new AtomicLong(0L);
  private final AtomicLong stormInterceptCount = new AtomicLong(0L);
  private final AtomicLong stormWindowSecond = new AtomicLong(Long.MIN_VALUE);
  private final AtomicInteger stormWindowHits = new AtomicInteger(0);
  private final L022AuditChain auditChain = new L022AuditChain();
  private final L022WeatherObservabilityView observabilityView;

  public L022GmWeatherPreviewController() {
    this(Clock.systemUTC(), DEFAULT_STORM_BURST_LIMIT);
  }

  public L022GmWeatherPreviewController(Clock clock) {
    this(clock, DEFAULT_STORM_BURST_LIMIT);
  }

  public L022GmWeatherPreviewController(Clock clock, int stormBurstLimitPerSecond) {
    this(clock, stormBurstLimitPerSecond, null, null);
  }

  public L022GmWeatherPreviewController(
      Clock clock,
      int stormBurstLimitPerSecond,
      TownWeatherClockService calendarClock,
      L022CelestialAlmanacEngine almanacEngine) {
    if (stormBurstLimitPerSecond < 1) {
      throw new IllegalArgumentException("stormBurstLimitPerSecond must be >= 1");
    }
    this.timeSource = Objects.requireNonNull(clock, "clock required").withZone(ZoneOffset.UTC);
    this.calendarClock =
        calendarClock != null ? calendarClock : new TownWeatherClockService(this.timeSource);
    this.almanacEngine =
        almanacEngine != null ? almanacEngine : new L022CelestialAlmanacEngine(this.calendarClock);
    this.stormBurstLimitPerSecond = stormBurstLimitPerSecond;
    this.observabilityView = new L022WeatherObservabilityView(this);
  }

  public L022CommandResult setPreview(
      L022CallerPrincipal principal,
      TownWeatherClockService.Weather weather,
      L022CelestialEvent celestialEvent,
      int ttlSeconds,
      String reason) {
    return setPreview(principal, weather, celestialEvent, ttlSeconds, reason, timeSource.millis());
  }

  public L022CommandResult setPreview(
      L022CallerPrincipal principal,
      TownWeatherClockService.Weather weather,
      L022CelestialEvent celestialEvent,
      int ttlSeconds,
      String reason,
      long nowEpochMs) {
    L022CommandResult denied = checkAuthorization(principal, "SET_PREVIEW", nowEpochMs);
    if (denied != null) {
      return denied;
    }
    L022CommandResult stormBlocked = checkStormBurst(principal, "SET_PREVIEW", nowEpochMs);
    if (stormBlocked != null) {
      return stormBlocked;
    }
    L022CommandResult invalid =
        validatePreviewArgs(principal, weather, celestialEvent, ttlSeconds, nowEpochMs);
    if (invalid != null) {
      return invalid;
    }
    long expiresAt = nowEpochMs + ttlSeconds * 1_000L;
    long version = previewVersion.incrementAndGet();
    ActivePreview next =
        new ActivePreview(
            weather, celestialEvent, expiresAt, principal.normalizedActorId(), version);
    activePreview.set(next);
    String detail =
        "weather=" + weather.name()
            + ",celestial=" + celestialEvent.name()
            + ",ttlSeconds=" + ttlSeconds
            + ",version=" + version
            + ",reason=" + normalizeReason(reason);
    L022AuditChain.AuditEntry entry =
        auditChain.append(
            nowEpochMs,
            principal.normalizedActorId(),
            principal.normalizedRoleName(),
            principal.fromPlayerChannel(),
            "SET_PREVIEW",
            "ALLOWED",
            200,
            detail);
    return L022CommandResult.ok("preview_applied", next, entry.sequence());
  }

  public L022CommandResult clearPreview(L022CallerPrincipal principal, String reason) {
    return clearPreview(principal, reason, timeSource.millis());
  }

  public L022CommandResult clearPreview(
      L022CallerPrincipal principal, String reason, long nowEpochMs) {
    L022CommandResult denied = checkAuthorization(principal, "CLEAR_PREVIEW", nowEpochMs);
    if (denied != null) {
      return denied;
    }
    ActivePreview previous = activePreview.getAndSet(null);
    String previousState = previous == null ? "none" : "v" + previous.version();
    String detail = "cleared=" + previousState + ",reason=" + normalizeReason(reason);
    L022AuditChain.AuditEntry entry =
        auditChain.append(
            nowEpochMs,
            principal.normalizedActorId(),
            principal.normalizedRoleName(),
            principal.fromPlayerChannel(),
            "CLEAR_PREVIEW",
            "ALLOWED",
            200,
            detail);
    return L022CommandResult.ok("preview_cleared", null, entry.sequence());
  }

  public Map<String, Object> executeControlPlaneAction(
      L022CallerPrincipal principal, String action, Map<String, String> args) {
    Map<String, String> safeArgs = args == null ? Map.of() : args;
    String reason = safeArgs.getOrDefault("reason", "control_plane");
    if ("clear_weather_preview".equals(action)) {
      return clearPreview(principal, reason).toResponseMap();
    }
    if ("preview_weather".equals(action)) {
      TownWeatherClockService.Weather weather = parseWeatherOrNull(safeArgs.get("weather"));
      L022CelestialEvent celestial =
          L022CelestialEvent.parseOrNull(safeArgs.getOrDefault("celestial", "NONE"));
      int ttlSeconds = parseIntOrInvalid(safeArgs.get("ttlSeconds"));
      return setPreview(principal, weather, celestial, ttlSeconds, reason).toResponseMap();
    }
    L022AuditChain.AuditEntry entry =
        auditChain.append(
            timeSource.millis(),
            actorOf(principal),
            roleOf(principal),
            fromPlayerOf(principal),
            "UNKNOWN_ACTION",
            "REJECTED",
            400,
            "action=" + normalizeReason(action));
    return L022CommandResult.badRequest("unknown_weather_action", entry.sequence()).toResponseMap();
  }

  public ActivePreview currentActivePreview(long nowEpochMs) {
    ActivePreview current = activePreview.get();
    if (current != null && nowEpochMs >= current.expiresAtEpochMs()) {
      activePreview.compareAndSet(current, null);
      return null;
    }
    return current;
  }

  public L022WeatherSnapshotCache.PreviewOverride activeOverrideAt(long nowEpochMs) {
    ActivePreview active = currentActivePreview(nowEpochMs);
    if (active == null) {
      return null;
    }
    return new L022WeatherSnapshotCache.PreviewOverride(
        active.version(),
        active.weather(),
        active.celestialEvent().toCanonical(),
        active.expiresAtEpochMs());
  }

  public ResolvedSkyState resolveSky(long nowEpochMs) {
    L022ClampedAtmosphere baseCanonical = almanacEngine.sampleAt(nowEpochMs);
    TownWeatherClockService.DayPhase phase = calendarClock.dayPhaseAt(baseCanonical.gameHour());
    ActivePreview active = currentActivePreview(nowEpochMs);
    if (active == null) {
      L022CelestialEvent legacyEvent = L022CelestialEvent.fromCanonical(baseCanonical.celestialEvent());
      L022ClampedAtmosphere_PR1052 legacyAtmo =
          L022ClampedAtmosphere_PR1052.fromCanonical(baseCanonical);
      return new ResolvedSkyState(
          nowEpochMs,
          phase,
          baseCanonical.solarElevationDeg(),
          baseCanonical.weather(),
          baseCanonical.weather(),
          legacyEvent,
          legacyAtmo,
          false,
          0L,
          null,
          baseCanonical.celestialEvent(),
          baseCanonical);
    }
    CelestialEvent previewCanonicalEvent = active.celestialEvent().toCanonical();
    L022ClampedAtmosphere previewCanonical =
        L022CelestialAlmanacEngine.computeAtmosphere(
            baseCanonical.gameHour(),
            baseCanonical.solarElevationDeg(),
            active.weather(),
            previewCanonicalEvent);
    L022ClampedAtmosphere_PR1052 clamped =
        L022ClampedAtmosphere_PR1052.fromCanonical(previewCanonical);
    long remainingMs = Math.max(0L, active.expiresAtEpochMs() - nowEpochMs);
    long remainingSec = (remainingMs + 999L) / 1_000L;
    return new ResolvedSkyState(
        nowEpochMs,
        phase,
        baseCanonical.solarElevationDeg(),
        baseCanonical.weather(),
        active.weather(),
        active.celestialEvent(),
        clamped,
        true,
        remainingSec,
        active,
        previewCanonicalEvent,
        previewCanonical);
  }

  public L022WeatherObservabilityView observabilityView() {
    return observabilityView;
  }

  public L022AuditChain auditChain() {
    return auditChain;
  }

  public long unauthorizedAttemptCount() {
    return unauthorizedAttemptCount.get();
  }

  public long stormInterceptCount() {
    return stormInterceptCount.get();
  }

  long nowEpochMs() {
    return timeSource.millis();
  }

  public static TownWeatherClockService.Weather parseWeatherOrNull(String rawName) {
    if (rawName == null || rawName.isBlank()) {
      return null;
    }
    String normalized = rawName.strip().toUpperCase(Locale.ROOT);
    for (TownWeatherClockService.Weather candidate : TownWeatherClockService.Weather.values()) {
      if (candidate.name().equals(normalized)) {
        return candidate;
      }
    }
    return null;
  }

  private L022CommandResult checkAuthorization(
      L022CallerPrincipal principal, String action, long nowEpochMs) {
    if (principal != null && principal.isPrivilegedControlPlaneCaller()) {
      return null;
    }
    unauthorizedAttemptCount.incrementAndGet();
    String denialReason = denialReasonFor(principal);
    L022AuditChain.AuditEntry entry =
        auditChain.append(
            nowEpochMs,
            actorOf(principal),
            roleOf(principal),
            fromPlayerOf(principal),
            action,
            "DENIED_403",
            403,
            denialReason);
    return L022CommandResult.forbidden(denialReason, entry.sequence());
  }

  private L022CommandResult checkStormBurst(
      L022CallerPrincipal principal, String action, long nowEpochMs) {
    long bucket = Math.floorDiv(nowEpochMs, STORM_WINDOW_MS);
    long prevBucket = stormWindowSecond.get();
    if (bucket != prevBucket && stormWindowSecond.compareAndSet(prevBucket, bucket)) {
      stormWindowHits.set(0);
    }
    int hits = stormWindowHits.incrementAndGet();
    if (hits <= stormBurstLimitPerSecond) {
      return null;
    }
    stormInterceptCount.incrementAndGet();
    L022AuditChain.AuditEntry entry =
        auditChain.append(
            nowEpochMs,
            principal.normalizedActorId(),
            principal.normalizedRoleName(),
            principal.fromPlayerChannel(),
            action,
            "INTERCEPTED_STORM_429",
            429,
            "burst_limit_exceeded=" + hits);
    return L022CommandResult.tooManyRequests("preview_storm_intercepted", entry.sequence());
  }

  private L022CommandResult validatePreviewArgs(
      L022CallerPrincipal principal,
      TownWeatherClockService.Weather weather,
      L022CelestialEvent celestialEvent,
      int ttlSeconds,
      long nowEpochMs) {
    String error = null;
    if (weather == null) {
      error = "invalid_weather_whitelist";
    } else if (celestialEvent == null) {
      error = "invalid_celestial_whitelist";
    } else if (ttlSeconds < MIN_TTL_SECONDS || ttlSeconds > MAX_TTL_SECONDS) {
      error = "invalid_ttl_bounds:" + ttlSeconds;
    } else if (nowEpochMs > Long.MAX_VALUE - ttlSeconds * 1_000L) {
      error = "timestamp_overflow";
    }
    if (error == null) {
      return null;
    }
    L022AuditChain.AuditEntry entry =
        auditChain.append(
            nowEpochMs,
            principal.normalizedActorId(),
            principal.normalizedRoleName(),
            principal.fromPlayerChannel(),
            "SET_PREVIEW",
            "REJECTED_400",
            400,
            error);
    return L022CommandResult.badRequest(error, entry.sequence());
  }

  private static String denialReasonFor(L022CallerPrincipal principal) {
    if (principal == null) {
      return "null_principal";
    }
    if (principal.fromPlayerChannel()) {
      return "player_channel_forbidden";
    }
    return "role_not_whitelisted:" + principal.normalizedRoleName();
  }

  private static String actorOf(L022CallerPrincipal principal) {
    return principal == null ? "anonymous" : principal.normalizedActorId();
  }

  private static String roleOf(L022CallerPrincipal principal) {
    return principal == null ? "NONE" : principal.normalizedRoleName();
  }

  private static boolean fromPlayerOf(L022CallerPrincipal principal) {
    return principal != null && principal.fromPlayerChannel();
  }

  private static String normalizeReason(String reason) {
    if (reason == null || reason.isBlank()) {
      return "unspecified";
    }
    String cleaned = reason.strip().replace('\r', ' ').replace('\n', ' ');
    if (cleaned.length() > 160) {
      return cleaned.substring(0, 160);
    }
    return cleaned;
  }

  private static int parseIntOrInvalid(String raw) {
    if (raw == null || raw.isBlank()) {
      return -1;
    }
    try {
      return Integer.parseInt(raw.strip());
    } catch (NumberFormatException err) {
      return -1;
    }
  }
}

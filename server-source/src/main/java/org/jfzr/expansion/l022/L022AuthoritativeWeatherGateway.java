// 【模块职责】提供服务端权威天象与主城增益查询网关，封堵客户端伪造时钟、城镇或天气提示提权。
// 【上游入口与下游输出】接收客户端天气查询请求与 Session；按服务端 UTC 时钟、白名单主城与 L022CelestialAlmanacEngine 夜间门控输出权威结果。
// 【线程模型与不变量】不可变配置 + 无锁 AtomicLong 防作弊计数，支持多线程并发；未知城镇恒归一化为 1.00 安全倍率，白昼严禁泄漏极光增益。
// 【安全修改指南】严禁信任任何客户端时间戳/城镇/天气字段；改后运行 L022SecurityAndCalendarTest 验证防伪造、真实主城放行与白昼门控。
package org.jfzr.expansion.l022;

import java.time.Clock;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jfzr.feature.zenith.TownWeatherClockService;
import org.jfzr.feature.zenith.TownWeatherClockService.DayPhase;
import org.jfzr.feature.zenith.TownWeatherClockService.Weather;
import org.jfzr.session.Session;

/**
 * L022 服务端权威防伪造天象网关（封堵红队攻击面①）。
 *
 * <p>所有面向玩家的天气与区域增益查询均强制以服务端 {@link Clock#systemUTC()}（或测试注入的权威 UTC 时钟）、
 * {@link L022CelestialAlmanacEngine} 夜间门控采样与 {@link Session#currentStage()} 经主城白名单核验后的结果为准；
 * 任何客户端上报的 {@code clientEpochMs}、{@code clientZoneId}、{@code clientWeatherHint} 均不参与计算，
 * 并在检测到超过 ±60 秒时钟伪造或主城不一致时递增 {@link #spoofAttemptCount()}。
 */
public final class L022AuthoritativeWeatherGateway {
  public static final long MAX_ALLOWED_CLOCK_SKEW_MS = 60_000L;
  public static final String DEFAULT_SAFE_ZONE_ID = "town_default";
  public static final double DEFAULT_SAFE_MULTIPLIER = 1.00;

  private static final Pattern EPISODE_VILLAGE_PATTERN =
      Pattern.compile("^ep(\\d{2})village(\\d{2})$");
  private static final Pattern RAID_WAITING_VILLAGE_PATTERN =
      Pattern.compile("^rgrd(\\d{2})_waitingvillage$");
  private static final Pattern GENERIC_VILLAGE_PATTERN = Pattern.compile("^village(\\d{2})$");
  private static final Pattern ZONE_TOKEN_SEPARATOR = Pattern.compile("[^a-z0-9]+");

  private static final Set<String> DEFAULT_WHITELISTED_TOWN_ZONES =
      Set.of(
          DEFAULT_SAFE_ZONE_ID,
          "town_square",
          "harbor_port",
          "sky_citadel",
          "royal_sanctum",
          "village_01",
          "village_02",
          "village_03",
          "village_04",
          "Ep01Village01",
          "Ep02Village01",
          "Ep03Village01",
          "Village01",
          "RgRd01_WaitingVillage",
          "RgRd02_WaitingVillage",
          "RgRd03_WaitingVillage",
          "RgRd04_WaitingVillage",
          "RgRd05_WaitingVillage",
          "RgRd06_WaitingVillage",
          "RgRd07_WaitingVillage");

  private final Clock authoritativeClock;
  private final TownWeatherClockService weatherClock;
  private final L022CelestialAlmanacEngine almanacEngine;
  private final Map<String, String> whitelistedZonesByLower;
  private final boolean allowDefaultTownPatterns;
  private final AtomicLong spoofAttemptCount = new AtomicLong(0L);

  /** 客户端天气查询请求载荷；所有字段均视为不可信输入，仅用于防作弊审计，不参与计算。 */
  public record ClientWeatherQueryReq(
      Long clientEpochMs, String clientZoneId, String clientWeatherHint) {
    public ClientWeatherQueryReq(long clientEpochMs, String clientZoneId, String clientWeatherHint) {
      this(Long.valueOf(clientEpochMs), clientZoneId, clientWeatherHint);
    }
  }

  /** 服务端权威天象响应，始终反映服务端 UTC 时钟与玩家真实白名单主城。 */
  public record AuthoritativeWeatherResponse(
      long serverEpochMs,
      String authoritativeZoneId,
      double appliedZoneMultiplier,
      TownWeatherClockService.TownAtmosphere atmosphere,
      TownWeatherClockService.ZoneWeatherBuff zoneBuff,
      boolean spoofDetected,
      String spoofReason) {}

  public L022AuthoritativeWeatherGateway() {
    this(Clock.systemUTC(), DEFAULT_WHITELISTED_TOWN_ZONES, true);
  }

  public L022AuthoritativeWeatherGateway(Clock authoritativeClock) {
    this(authoritativeClock, DEFAULT_WHITELISTED_TOWN_ZONES, true);
  }

  public L022AuthoritativeWeatherGateway(
      Clock authoritativeClock, Collection<String> whitelistedTownZones) {
    this(authoritativeClock, whitelistedTownZones, false);
  }

  private L022AuthoritativeWeatherGateway(
      Clock authoritativeClock,
      Collection<String> whitelistedTownZones,
      boolean allowDefaultTownPatterns) {
    this.authoritativeClock =
        Objects.requireNonNull(authoritativeClock, "authoritativeClock required")
            .withZone(ZoneOffset.UTC);
    this.weatherClock = new TownWeatherClockService(this.authoritativeClock);
    this.almanacEngine = new L022CelestialAlmanacEngine(this.weatherClock);
    this.whitelistedZonesByLower = buildZoneWhitelist(whitelistedTownZones);
    this.allowDefaultTownPatterns = allowDefaultTownPatterns;
  }

  /**
   * 处理面向客户端的天气与增益查询：强制忽略客户端时间、城镇与天气提示，并记录伪造告警。
   */
  public AuthoritativeWeatherResponse handleClientWeatherQuery(
      Session session, ClientWeatherQueryReq req) {
    long serverEpochMs = authoritativeClock.millis();
    String authoritativeZoneId = resolveAuthoritativeZoneId(session);
    String spoofReason = detectSpoofReason(req, serverEpochMs, authoritativeZoneId);
    boolean spoofDetected = spoofReason != null;
    if (spoofDetected) {
      spoofAttemptCount.incrementAndGet();
    }
    L022ClampedAtmosphere clamped = almanacEngine.sampleAt(serverEpochMs);
    TownWeatherClockService.TownAtmosphere atmosphere = toTownAtmosphere(clamped);
    TownWeatherClockService.ZoneWeatherBuff zoneBuff =
        resolveGatedZoneBuff(authoritativeZoneId, serverEpochMs, clamped);
    double appliedMultiplier =
        computeAppliedMultiplier(authoritativeZoneId, serverEpochMs, clamped, zoneBuff);
    return new AuthoritativeWeatherResponse(
        serverEpochMs,
        authoritativeZoneId,
        appliedMultiplier,
        atmosphere,
        zoneBuff,
        spoofDetected,
        spoofReason);
  }

  /**
   * 仅基于服务端权威 UTC 时钟、天象历夜间门控与 {@link Session#currentStage()} 白名单校验结果解析主城增益。
   */
  public TownWeatherClockService.ZoneWeatherBuff resolveAuthoritativeZoneBuff(Session session) {
    long serverEpochMs = authoritativeClock.millis();
    String authoritativeZoneId = resolveAuthoritativeZoneId(session);
    L022ClampedAtmosphere clamped = almanacEngine.sampleAt(serverEpochMs);
    return resolveGatedZoneBuff(authoritativeZoneId, serverEpochMs, clamped);
  }

  /** 返回当前网关累计拦截到的客户端时钟/城镇伪造尝试次数。 */
  public long spoofAttemptCount() {
    return spoofAttemptCount.get();
  }

  /** 解析会话当前真实主城 ID；未登记或包含注入词元的未知主城一律归一化为 {@link #DEFAULT_SAFE_ZONE_ID}。 */
  public String resolveAuthoritativeZoneId(Session session) {
    if (session == null) {
      return DEFAULT_SAFE_ZONE_ID;
    }
    String rawStage = session.currentStage();
    if (rawStage == null || rawStage.isBlank()) {
      return DEFAULT_SAFE_ZONE_ID;
    }
    String normalizedKey = rawStage.strip().toLowerCase(Locale.ROOT);
    String whitelisted = whitelistedZonesByLower.get(normalizedKey);
    if (whitelisted != null) {
      return whitelisted;
    }
    if (allowDefaultTownPatterns) {
      String matched = matchCanonicalRealTownZone(normalizedKey);
      if (matched != null) {
        return matched;
      }
    }
    return DEFAULT_SAFE_ZONE_ID;
  }

  private static String matchCanonicalRealTownZone(String lowerZoneId) {
    Matcher episodeMatcher = EPISODE_VILLAGE_PATTERN.matcher(lowerZoneId);
    if (episodeMatcher.matches()) {
      return "Ep" + episodeMatcher.group(1) + "Village" + episodeMatcher.group(2);
    }
    Matcher raidMatcher = RAID_WAITING_VILLAGE_PATTERN.matcher(lowerZoneId);
    if (raidMatcher.matches()) {
      return "RgRd" + raidMatcher.group(1) + "_WaitingVillage";
    }
    Matcher villageMatcher = GENERIC_VILLAGE_PATTERN.matcher(lowerZoneId);
    if (villageMatcher.matches()) {
      return "Village" + villageMatcher.group(1);
    }
    return null;
  }

  private static TownWeatherClockService.TownAtmosphere toTownAtmosphere(
      L022ClampedAtmosphere clamped) {
    return new TownWeatherClockService.TownAtmosphere(
        clamped.gameHour(),
        clamped.solarElevationDeg(),
        clamped.weather(),
        clamped.surfaceWetness(),
        clamped.ambientR(),
        clamped.ambientG(),
        clamped.ambientB());
  }

  private TownWeatherClockService.ZoneWeatherBuff resolveGatedZoneBuff(
      String authoritativeZoneId, long serverEpochMs, L022ClampedAtmosphere clamped) {
    TownWeatherClockService.ZoneWeatherBuff rawBuff =
        weatherClock.queryZoneBuff(authoritativeZoneId, serverEpochMs);
    if (rawBuff.weather() == clamped.weather()) {
      return rawBuff;
    }
    return buildZoneBuffForWeather(authoritativeZoneId, clamped.weather(), rawBuff.dayPhase());
  }

  private static TownWeatherClockService.ZoneWeatherBuff buildZoneBuffForWeather(
      String zoneId, Weather weather, DayPhase phase) {
    double zoneScale = zoneMultiplier(zoneId);
    double exp = (baseExpBonus(weather) + phaseExpBonus(phase)) * zoneScale;
    double stamina = (baseStaminaRegen(weather) + dawnStaminaBonus(phase)) * zoneScale;
    double elem = baseElementalBonus(weather) * zoneScale;
    double move = movementSpeedRate(weather);
    return new TownWeatherClockService.ZoneWeatherBuff(
        zoneId, weather, phase, exp, stamina, elem, elementalAffinity(weather), move);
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
    return hasHarborOrPort ? 1.10 : DEFAULT_SAFE_MULTIPLIER;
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

  private static double dawnStaminaBonus(DayPhase phase) {
    return phase == DayPhase.DAWN ? 0.03 : 0.0;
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
      case RAIN, SNOW -> "Ice";
      case STORM -> "Lightning";
      case AURORA -> "All";
    };
  }

  private static double movementSpeedRate(Weather weather) {
    return switch (weather) {
      case STORM -> -0.02;
      case SUNNY -> 0.03;
      case OVERCAST, RAIN, SNOW, AURORA -> 0.0;
    };
  }

  private String detectSpoofReason(
      ClientWeatherQueryReq req, long serverEpochMs, String authoritativeZoneId) {
    if (req == null) {
      return null;
    }
    boolean clockSpoof =
        req.clientEpochMs() != null && isClockSkewExceeded(req.clientEpochMs(), serverEpochMs);
    boolean zoneSpoof = isZoneMismatch(req.clientZoneId(), authoritativeZoneId);
    if (clockSpoof && zoneSpoof) {
      return "CLOCK_SKEW+ZONE_MISMATCH";
    }
    if (clockSpoof) {
      return "CLOCK_SKEW";
    }
    if (zoneSpoof) {
      return "ZONE_MISMATCH";
    }
    return null;
  }

  private static boolean isClockSkewExceeded(long clientEpochMs, long serverEpochMs) {
    if (clientEpochMs >= serverEpochMs) {
      return clientEpochMs - MAX_ALLOWED_CLOCK_SKEW_MS > serverEpochMs;
    }
    return serverEpochMs - MAX_ALLOWED_CLOCK_SKEW_MS > clientEpochMs;
  }

  private static boolean isZoneMismatch(String clientZoneId, String authoritativeZoneId) {
    if (clientZoneId == null || clientZoneId.isBlank()) {
      return false;
    }
    String claimed = clientZoneId.strip().toLowerCase(Locale.ROOT);
    return !claimed.equals(authoritativeZoneId.toLowerCase(Locale.ROOT));
  }

  private double computeAppliedMultiplier(
      String authoritativeZoneId,
      long serverEpochMs,
      L022ClampedAtmosphere clamped,
      TownWeatherClockService.ZoneWeatherBuff zoneBuff) {
    if (DEFAULT_SAFE_ZONE_ID.equals(authoritativeZoneId)) {
      return DEFAULT_SAFE_MULTIPLIER;
    }
    TownWeatherClockService.ZoneWeatherBuff baseline =
        resolveGatedZoneBuff(DEFAULT_SAFE_ZONE_ID, serverEpochMs, clamped);
    if (baseline.expBonusRate() <= 0.0) {
      return DEFAULT_SAFE_MULTIPLIER;
    }
    return Math.round((zoneBuff.expBonusRate() / baseline.expBonusRate()) * 100.0) / 100.0;
  }

  private static Map<String, String> buildZoneWhitelist(Collection<String> zones) {
    Map<String, String> map = new LinkedHashMap<>();
    map.put(DEFAULT_SAFE_ZONE_ID, DEFAULT_SAFE_ZONE_ID);
    if (zones == null) {
      return Collections.unmodifiableMap(map);
    }
    for (String zone : zones) {
      if (zone == null || zone.isBlank()) {
        continue;
      }
      String trimmed = zone.strip();
      map.put(trimmed.toLowerCase(Locale.ROOT), trimmed);
    }
    return Collections.unmodifiableMap(map);
  }
}

// 【模块职责】提供服务端权威天象与主城增益查询网关，封堵客户端伪造时钟、城镇或天气提示提权。
// 【上游入口与下游输出】接收客户端天气查询请求与 Session；仅按服务端 UTC 时钟与白名单主城委派 TownWeatherClockService。
// 【线程模型与不变量】不可变配置 + 无锁 AtomicLong 防作弊计数，支持多线程并发；未知城镇恒归一化为 1.00 安全倍率。
// 【安全修改指南】严禁信任任何客户端时间戳/城镇/天气字段；改后运行 L022SecurityAndCalendarTest 验证防伪造与计数。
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
import org.jfzr.feature.zenith.TownWeatherClockService;
import org.jfzr.session.Session;

/**
 * L022 服务端权威防伪造天象网关（封堵红队攻击面①）。
 *
 * <p>所有面向玩家的天气与区域增益查询均强制以服务端 {@link Clock#systemUTC()}（或测试注入的权威 UTC 时钟）
 * 与 {@link Session#currentStage()} 经主城白名单核验后的结果为准；任何客户端上报的
 * {@code clientEpochMs}、{@code clientZoneId}、{@code clientWeatherHint} 均不参与计算，
 * 并在检测到超过 ±60 秒时钟伪造或主城不一致时递增 {@link #spoofAttemptCount()}。
 */
public final class L022AuthoritativeWeatherGateway {
  public static final long MAX_ALLOWED_CLOCK_SKEW_MS = 60_000L;
  public static final String DEFAULT_SAFE_ZONE_ID = "town_default";
  public static final double DEFAULT_SAFE_MULTIPLIER = 1.00;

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
          "village_04");

  private final Clock authoritativeClock;
  private final TownWeatherClockService weatherClock;
  private final Map<String, String> whitelistedZonesByLower;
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
    this(Clock.systemUTC(), DEFAULT_WHITELISTED_TOWN_ZONES);
  }

  public L022AuthoritativeWeatherGateway(Clock authoritativeClock) {
    this(authoritativeClock, DEFAULT_WHITELISTED_TOWN_ZONES);
  }

  public L022AuthoritativeWeatherGateway(
      Clock authoritativeClock, Collection<String> whitelistedTownZones) {
    this.authoritativeClock =
        Objects.requireNonNull(authoritativeClock, "authoritativeClock required")
            .withZone(ZoneOffset.UTC);
    this.weatherClock = new TownWeatherClockService(this.authoritativeClock);
    this.whitelistedZonesByLower = buildZoneWhitelist(whitelistedTownZones);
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
    TownWeatherClockService.TownAtmosphere atmosphere = weatherClock.sampleAt(serverEpochMs);
    TownWeatherClockService.ZoneWeatherBuff zoneBuff =
        weatherClock.queryZoneBuff(authoritativeZoneId, serverEpochMs);
    double appliedMultiplier = computeAppliedMultiplier(authoritativeZoneId, serverEpochMs, zoneBuff);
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
   * 仅基于服务端权威 UTC 时钟与 {@link Session#currentStage()} 白名单校验结果解析主城增益。
   */
  public TownWeatherClockService.ZoneWeatherBuff resolveAuthoritativeZoneBuff(Session session) {
    long serverEpochMs = authoritativeClock.millis();
    String authoritativeZoneId = resolveAuthoritativeZoneId(session);
    return weatherClock.queryZoneBuff(authoritativeZoneId, serverEpochMs);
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
    return whitelistedZonesByLower.getOrDefault(normalizedKey, DEFAULT_SAFE_ZONE_ID);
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
      TownWeatherClockService.ZoneWeatherBuff zoneBuff) {
    if (DEFAULT_SAFE_ZONE_ID.equals(authoritativeZoneId)) {
      return DEFAULT_SAFE_MULTIPLIER;
    }
    TownWeatherClockService.ZoneWeatherBuff baseline =
        weatherClock.queryZoneBuff(DEFAULT_SAFE_ZONE_ID, serverEpochMs);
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

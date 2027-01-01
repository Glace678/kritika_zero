// 【模块职责】提供同源 IP 规范化、单 IP/设备指纹并发配额、建连频率与聚合刷包限流，并联动 FairPlay 风控闭环。
// 【上游入口与下游输出】供 ConnectionQuota.tryAcquire 与 ConnectionHandler.channelRead 挂载；违约回流 FairPlayRiskRegistry 与 FairPlayBanStore。
// 【线程模型与不变量】所有源状态更新在实例锁内原子执行，Permit 幂等归还且计数永不为负，源表按容量有界淘汰。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改规范化、TTL 或阈值后执行 python3 server-source/build.py、GoldFarmStudioSimulationTest 与 L091_SourceQuotaTtlTest。
package org.jfzr.redteam.guards;

import java.net.*;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.FairPlayRiskRegistry;
import org.jfzr.fairplay.Signal;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L091_SourceQuotaAndFloodGuard {
  private static final Logger log = LoggerFactory.getLogger(L091_SourceQuotaAndFloodGuard.class);
  private static final long CHURN_WINDOW_MS = 60_000L;
  private static final long BAN_RECHECK_INTERVAL_MS = 30_000L;
  private static final long RISK_PERSIST_INTERVAL_MS = 1_000L;
  private static final int MAX_PERSIST_KEYS_PER_SOURCE = 256;
  private static final double NANOS_PER_SECOND = 1_000_000_000.0;
  private static final L091_SourceQuotaAndFloodGuard SHARED =
      new L091_SourceQuotaAndFloodGuard(Config.defaults(), null);
  private static final AtomicBoolean SHARED_UNBOUND_WARNED = new AtomicBoolean(false);

  public record Config(
      int maxConnectionsPerIp, int maxConnectionsPerDevice, int maxConnectsPerMinutePerIp,
      int maxAggregatePpsPerIp, int maxAggregateBpsPerIp, int violationBanThreshold,
      long ipBanDurationSeconds, boolean autoBanIp, int maxTrackedSources) {
    public Config {
      if (maxConnectionsPerIp < 2) {
        throw new IllegalArgumentException("maxConnectionsPerIp must be >= 2 for household safety");
      }
      if (maxConnectionsPerDevice < 1 || maxConnectsPerMinutePerIp < 1
          || maxAggregatePpsPerIp < 1 || maxAggregateBpsPerIp < 1
          || violationBanThreshold < 1 || ipBanDurationSeconds < 0 || maxTrackedSources < 16) {
        throw new IllegalArgumentException("invalid quota or enforcement bounds");
      }
    }

    public static Config defaults() {
      return new Config(6, 2, 24, 400, 512 * 1024, 3, 900L, true, 16_384);
    }
  }

  public record ConnectDecision(
      boolean allowed, String reason, String normalizedIp, String deviceKey,
      int activeForIp, int activeForDevice, Permit permit,
      FairPlayEnforcementEngine.Decision riskDecision) {}

  public record TrafficDecision(
      boolean allowed, String reason, String normalizedIp,
      double remainingPpsTokens, double remainingBpsTokens,
      FairPlayEnforcementEngine.Decision riskDecision) {}

  public static final class Permit {
    private final L091_SourceQuotaAndFloodGuard owner;
    private final String normalizedIp;
    private final String deviceKey;
    private final String identity;
    private final AtomicBoolean released = new AtomicBoolean();

    private Permit(
        L091_SourceQuotaAndFloodGuard owner, String normalizedIp, String deviceKey, String identity) {
      this.owner = owner;
      this.normalizedIp = normalizedIp;
      this.deviceKey = deviceKey;
      this.identity = identity;
    }

    public void release() {
      if (released.compareAndSet(false, true)) {
        owner.release(normalizedIp, deviceKey, identity);
      }
    }
  }

  private static final class SourceState {
    int activeConnections;
    final ArrayDeque<Long> connectTimestampsMs = new ArrayDeque<>();
    final Set<String> activeIdentities = new LinkedHashSet<>();
    double ppsTokens;
    double bpsTokens;
    long lastRefillNanos;
    int violations;
    long ipBanExpiresAtMs;
    long lastBanRecheckMs;
    long lastBanEpoch = -1L;
    final Map<String, Long> lastRiskPersistMs = new HashMap<>();

    SourceState(int maxPps, int maxBps, long nowNanos) {
      this.ppsTokens = maxPps;
      this.bpsTokens = maxBps;
      this.lastRefillNanos = nowNanos;
    }
  }

  private final Config config;
  private volatile Database fairPlayDb;
  private final FairPlayEnforcementEngine.Policy riskPolicy;
  private final LongSupplier epochMsClock;
  private final LongSupplier nanoClock;
  private final LinkedHashMap<String, SourceState> sources = new LinkedHashMap<>(128, 0.75f, true);
  private final Map<String, Integer> activeByDevice = new HashMap<>();
  private boolean clockInitialized;
  private long lastMonotonicMs;
  private long lastObservedNanos;

  public L091_SourceQuotaAndFloodGuard(Config config, Database fairPlayDb) {
    this(config, fairPlayDb, FairPlayEnforcementEngine.Policy.standard(),
        System::currentTimeMillis, System::nanoTime);
  }

  public L091_SourceQuotaAndFloodGuard(Config config, Database fairPlayDb, Clock clock) {
    this(config, fairPlayDb, FairPlayEnforcementEngine.Policy.standard(),
        Objects.requireNonNull(clock, "clock")::millis, clockNanoSupplier(clock));
  }

  public L091_SourceQuotaAndFloodGuard(
      Config config, Database fairPlayDb, FairPlayEnforcementEngine.Policy riskPolicy,
      LongSupplier epochMsClock, LongSupplier nanoClock) {
    this.config = Objects.requireNonNull(config, "config");
    this.fairPlayDb = fairPlayDb;
    this.riskPolicy = Objects.requireNonNull(riskPolicy, "riskPolicy");
    this.epochMsClock = Objects.requireNonNull(epochMsClock, "epochMsClock");
    this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
  }

  public static L091_SourceQuotaAndFloodGuard shared() {
    if (!SHARED.isDatabaseBound() && SHARED_UNBOUND_WARNED.compareAndSet(false, true)) {
      log.warn("[L091] shared() called without FairPlay Database bound; "
          + "call bindDatabase(db) or forDatabase(db) to persist risk and IP bans");
    }
    return SHARED;
  }

  public static L091_SourceQuotaAndFloodGuard bindDatabase(Database db) {
    SHARED.attachDatabase(db);
    if (db != null) {
      SHARED_UNBOUND_WARNED.set(false);
    }
    return SHARED;
  }

  public static L091_SourceQuotaAndFloodGuard forDatabase(Database db) {
    return forDatabase(Config.defaults(), db);
  }

  public static L091_SourceQuotaAndFloodGuard forDatabase(Config config, Database db) {
    return new L091_SourceQuotaAndFloodGuard(config, Objects.requireNonNull(db, "fairPlayDb"));
  }

  public static L091_SourceQuotaAndFloodGuard forDatabase(Config config, Database db, Clock clock) {
    return new L091_SourceQuotaAndFloodGuard(config, Objects.requireNonNull(db, "fairPlayDb"), clock);
  }

  public boolean isDatabaseBound() {
    return fairPlayDb != null;
  }

  public synchronized void attachDatabase(Database db) {
    if (this.fairPlayDb != db) {
      this.fairPlayDb = db;
      for (SourceState state : sources.values()) {
        state.lastBanRecheckMs = 0L;
        state.lastBanEpoch = -1L;
        state.lastRiskPersistMs.clear();
      }
    }
  }

  public Config config() {
    return config;
  }

  public ConnectDecision tryAcquire(SocketAddress remoteAddress) {
    return tryAcquire(extractRemoteIp(remoteAddress), null, null, 0L);
  }

  public ConnectDecision tryAcquire(String rawRemoteIp) {
    return tryAcquire(rawRemoteIp, null, null, 0L);
  }

  public synchronized ConnectDecision tryAcquire(
      String rawRemoteIp, String deviceFingerprint, String account, long characterId) {
    return tryAcquire(rawRemoteIp, deviceFingerprint, account, characterId, epochMsClock.getAsLong());
  }

  public synchronized ConnectDecision tryAcquire(
      String rawRemoteIp, String deviceFingerprint, String account, long characterId, long rawNowMs) {
    String ip = resolveSourceIp(rawRemoteIp);
    String deviceKey = normalizeDevice(deviceFingerprint);
    long nowNanos = nanoClock.getAsLong();
    long nowMs = monotonicNowMs(rawNowMs, nowNanos);
    SourceState state = sourceFor(ip, nowNanos);
    int deviceCount = deviceKey.isEmpty() ? 0 : activeByDevice.getOrDefault(deviceKey, 0);

    if (isSourceBanned(fairPlayDb, state, ip, account, characterId, nowMs)) {
      return rejectConnect(state, ip, deviceKey, deviceCount, account, characterId, nowMs, "ip_banned", 85, 1, 0, true);
    }
    pruneChurn(state, nowMs);
    if (state.connectTimestampsMs.size() >= config.maxConnectsPerMinutePerIp()) {
      return rejectConnect(
          state, ip, deviceKey, deviceCount, account, characterId, nowMs,
          "ip_churn_limit", 55, state.connectTimestampsMs.size() + 1, config.maxConnectsPerMinutePerIp(), false);
    }
    if (state.activeConnections >= config.maxConnectionsPerIp()) {
      return rejectConnect(
          state, ip, deviceKey, deviceCount, account, characterId, nowMs,
          "per_ip_limit", 45, state.activeConnections + 1, config.maxConnectionsPerIp(), false);
    }
    if (!deviceKey.isEmpty() && deviceCount >= config.maxConnectionsPerDevice()) {
      return rejectConnect(
          state, ip, deviceKey, deviceCount, account, characterId, nowMs,
          "per_device_limit", 50, deviceCount + 1, config.maxConnectionsPerDevice(), false);
    }
    return grantPermit(state, ip, deviceKey, deviceCount, account, characterId, nowMs);
  }

  public TrafficDecision tryConsumeInbound(SocketAddress remoteAddress, int frames, int bytes) {
    return tryConsumeInbound(extractRemoteIp(remoteAddress), frames, bytes, null, 0L);
  }

  public synchronized TrafficDecision tryConsumeInbound(
      String rawRemoteIp, int frames, int bytes, String account, long characterId) {
    return tryConsumeInbound(rawRemoteIp, frames, bytes, account, characterId, epochMsClock.getAsLong());
  }

  public synchronized TrafficDecision tryConsumeInbound(
      String rawRemoteIp, int frames, int bytes, String account, long characterId, long rawNowMs) {
    if (frames < 0 || bytes < 0) {
      throw new IllegalArgumentException("frames and bytes must be non-negative");
    }
    String ip = resolveSourceIp(rawRemoteIp);
    long nowNanos = nanoClock.getAsLong();
    long nowMs = monotonicNowMs(rawNowMs, nowNanos);
    SourceState state = sourceFor(ip, nowNanos);
    refillTokens(state, nowNanos);

    if (frames > state.ppsTokens) {
      return rejectTraffic(
          state, ip, account, characterId, nowMs, "agg_pps_limit",
          config.maxAggregatePpsPerIp() + frames, config.maxAggregatePpsPerIp());
    }
    if (bytes > state.bpsTokens) {
      return rejectTraffic(
          state, ip, account, characterId, nowMs, "agg_bps_limit",
          config.maxAggregateBpsPerIp() + bytes, config.maxAggregateBpsPerIp());
    }
    state.ppsTokens -= frames;
    state.bpsTokens -= bytes;
    return new TrafficDecision(true, "ok", ip, state.ppsTokens, state.bpsTokens, null);
  }

  public synchronized int activeForIp(String rawRemoteIp) {
    SourceState state = sources.get(resolveSourceIp(rawRemoteIp));
    return state == null ? 0 : state.activeConnections;
  }

  public synchronized int activeForDevice(String deviceFingerprint) {
    String key = normalizeDevice(deviceFingerprint);
    return key.isEmpty() ? 0 : activeByDevice.getOrDefault(key, 0);
  }

  public synchronized int violationsForIp(String rawRemoteIp) {
    SourceState state = sources.get(resolveSourceIp(rawRemoteIp));
    return state == null ? 0 : state.violations;
  }

  public static String extractRemoteIp(SocketAddress remoteAddress) {
    if (!(remoteAddress instanceof InetSocketAddress inet)) {
      return "unknown";
    }
    if (inet.getAddress() != null) {
      return normalizeIp(inet.getAddress().getHostAddress());
    }
    String host = inet.getHostString();
    return (host != null && !host.isBlank()) ? normalizeIp(host) : "unknown";
  }

  public static String normalizeIp(String raw) {
    if (raw == null) {
      return "";
    }
    String text = stripBracketsAndZone(raw.trim());
    if (text.isEmpty()) {
      return "";
    }
    String lower = text.toLowerCase(Locale.ROOT);
    String ipv4 = parseCanonicalIpv4(lower);
    if (ipv4 != null) {
      return ipv4;
    }
    if (lower.indexOf(':') < 0 || !isHexColonDot(lower)) {
      return lower;
    }
    try {
      InetAddress addr = InetAddress.getByName("[" + lower + "]");
      if (addr instanceof Inet4Address || addr.getAddress().length == 4) {
        return addr.getHostAddress();
      }
      return formatRfc5952(addr.getAddress());
    } catch (UnknownHostException invalidLiteral) {
      log.debug("[L091] Non-canonical IPv6 literal '{}', keeping lowercase", lower);
      return lower;
    }
  }

  private ConnectDecision rejectConnect(
      SourceState state, String ip, String deviceKey, int deviceCount,
      String account, long characterId, long nowMs, String reason,
      int weight, double observed, double allowed, boolean hard) {
    var risk = recordViolation(state, ip, account, characterId, nowMs, reason, weight, observed, allowed, hard);
    return new ConnectDecision(false, reason, ip, deviceKey, state.activeConnections, deviceCount, null, risk);
  }

  private TrafficDecision rejectTraffic(
      SourceState state, String ip, String account, long characterId,
      long nowMs, String reason, double observed, double allowed) {
    var risk = recordViolation(state, ip, account, characterId, nowMs, reason, 60, observed, allowed, false);
    flagActiveIdentities(state, ip, nowMs, 60, observed, allowed);
    return new TrafficDecision(false, reason, ip, state.ppsTokens, state.bpsTokens, risk);
  }

  private ConnectDecision grantPermit(
      SourceState state, String ip, String deviceKey, int deviceCount,
      String account, long characterId, long nowMs) {
    state.activeConnections++;
    state.connectTimestampsMs.addLast(nowMs);
    String identity = resolveIdentity(account, characterId);
    if (!identity.isEmpty()) {
      state.activeIdentities.add(identity);
    }
    int nextDeviceCount = deviceCount;
    if (!deviceKey.isEmpty()) {
      nextDeviceCount = deviceCount + 1;
      activeByDevice.put(deviceKey, nextDeviceCount);
    }
    Permit permit = new Permit(this, ip, deviceKey, identity);
    return new ConnectDecision(true, "ok", ip, deviceKey, state.activeConnections, nextDeviceCount, permit, null);
  }

  private synchronized void release(String ip, String deviceKey, String identity) {
    SourceState state = sources.get(ip);
    if (state != null) {
      if (state.activeConnections > 0) {
        state.activeConnections--;
      }
      if (!identity.isEmpty()) {
        state.activeIdentities.remove(identity);
      }
    }
    if (!deviceKey.isEmpty()) {
      Integer current = activeByDevice.get(deviceKey);
      if (current == null || current <= 1) {
        activeByDevice.remove(deviceKey);
      } else {
        activeByDevice.put(deviceKey, current - 1);
      }
    }
  }

  private SourceState sourceFor(String ip, long nowNanos) {
    SourceState existing = sources.get(ip);
    if (existing != null) {
      return existing;
    }
    evictOverflow();
    SourceState created = new SourceState(config.maxAggregatePpsPerIp(), config.maxAggregateBpsPerIp(), nowNanos);
    sources.put(ip, created);
    return created;
  }

  private void evictOverflow() {
    if (sources.size() < config.maxTrackedSources()) {
      return;
    }
    var it = sources.entrySet().iterator();
    while (it.hasNext() && sources.size() >= config.maxTrackedSources()) {
      if (it.next().getValue().activeConnections <= 0) {
        it.remove();
      }
    }
  }

  private void pruneChurn(SourceState state, long nowMs) {
    while (!state.connectTimestampsMs.isEmpty()
        && nowMs - state.connectTimestampsMs.peekFirst() > CHURN_WINDOW_MS) {
      state.connectTimestampsMs.removeFirst();
    }
  }

  private void refillTokens(SourceState state, long nowNanos) {
    long delta = Math.max(0L, nowNanos - state.lastRefillNanos);
    if (delta <= 0L) {
      return;
    }
    double seconds = delta / NANOS_PER_SECOND;
    state.ppsTokens = Math.min(config.maxAggregatePpsPerIp(), state.ppsTokens + seconds * config.maxAggregatePpsPerIp());
    state.bpsTokens = Math.min(config.maxAggregateBpsPerIp(), state.bpsTokens + seconds * config.maxAggregateBpsPerIp());
    state.lastRefillNanos = nowNanos;
  }

  private boolean isSourceBanned(
      Database db, SourceState state, String ip, String account, long characterId, long nowMs) {
    if (state.ipBanExpiresAtMs > 0L) {
      if (nowMs >= state.ipBanExpiresAtMs) {
        clearCachedIpBan(state);
        return hasIdentityBan(db, account, characterId);
      }
      return isActiveCachedIpBanStillValid(db, state, ip, account, characterId, nowMs);
    }
    if (db == null) {
      return false;
    }
    Map<String, Object> ban = FairPlayBanStore.activeBan(db, account, characterId, ip);
    if (ban == null) {
      return false;
    }
    if ("IP".equalsIgnoreCase(Objects.toString(ban.get("target_type"), ""))) {
      long expiresAtSec = ban.get("expires_at") instanceof Number n ? n.longValue() : 0L;
      state.ipBanExpiresAtMs = computeExpiresAtMs(nowMs, expiresAtSec);
      state.lastBanRecheckMs = nowMs;
      state.lastBanEpoch = FairPlayBanStore.banEpoch(db);
    }
    return true;
  }

  private boolean isActiveCachedIpBanStillValid(
      Database db, SourceState state, String ip, String account, long characterId, long nowMs) {
    if (db == null) {
      return true;
    }
    long currentEpoch = FairPlayBanStore.banEpoch(db);
    boolean recheckDue = currentEpoch != state.lastBanEpoch
        || (nowMs - state.lastBanRecheckMs) >= BAN_RECHECK_INTERVAL_MS;
    if (!recheckDue) {
      return true;
    }
    if (!FairPlayBanStore.isBanned(db, null, 0L, ip)) {
      clearCachedIpBan(state);
      return hasIdentityBan(db, account, characterId);
    }
    state.lastBanRecheckMs = nowMs;
    state.lastBanEpoch = currentEpoch;
    return true;
  }

  private boolean hasIdentityBan(Database db, String account, long characterId) {
    if (db == null || ((account == null || account.isBlank()) && characterId <= 0L)) {
      return false;
    }
    return FairPlayBanStore.isBanned(db, account, characterId, null);
  }

  private FairPlayEnforcementEngine.Decision recordViolation(
      SourceState state, String ip, String account, long characterId,
      long nowMs, String reason, int weight, double observed, double allowed, boolean hard) {
    state.violations++;
    Database db = this.fairPlayDb;
    if (db == null) {
      return null;
    }
    Signal signal = new Signal(Signal.Kind.RATE, weight, observed, allowed, hard);
    long sourceOwner = positiveOwnerId("ip:" + ip);
    var sourceEngine = FairPlayRiskRegistry.engineFor(db, "ip:" + ip, sourceOwner, riskPolicy);
    var decision = sourceEngine.assessMonotonic(sourceOwner, nowMs, signal);
    persistRiskIfDue(db, state, "ip:" + ip, sourceOwner, sourceEngine, nowMs);
    String callerIdentity = resolveIdentity(account, characterId);
    if (!callerIdentity.isEmpty()) {
      long owner = characterId > 0 ? characterId : positiveOwnerId(callerIdentity);
      var callerEngine = FairPlayRiskRegistry.engineFor(db, account, owner, riskPolicy);
      callerEngine.assessMonotonic(owner, nowMs, signal);
      persistRiskIfDue(db, state, account, owner, callerEngine, nowMs);
    }
    maybeBanIp(db, state, ip, reason, nowMs);
    return decision;
  }

  private void flagActiveIdentities(
      SourceState state, String ip, long nowMs, int weight, double observed, double allowed) {
    Database db = this.fairPlayDb;
    if (db == null || state.activeIdentities.isEmpty()) {
      return;
    }
    Signal signal = new Signal(Signal.Kind.RATE, weight, observed, allowed, false);
    for (String identity : state.activeIdentities) {
      long owner = positiveOwnerId(identity + "@" + ip);
      var engine = FairPlayRiskRegistry.engineFor(db, identity, owner, riskPolicy);
      engine.assessMonotonic(owner, nowMs, signal);
      persistRiskIfDue(db, state, identity, owner, engine, nowMs);
    }
  }

  private void persistRiskIfDue(
      Database db, SourceState state, String account, long owner,
      FairPlayEnforcementEngine engine, long nowMs) {
    String key = FairPlayRiskRegistry.identityKey(account, owner);
    Long last = state.lastRiskPersistMs.get(key);
    if (last != null && (nowMs - last) < RISK_PERSIST_INTERVAL_MS) {
      return;
    }
    if (last == null && state.lastRiskPersistMs.size() >= MAX_PERSIST_KEYS_PER_SOURCE) {
      state.lastRiskPersistMs.clear();
    }
    FairPlayRiskRegistry.persist(db, account, owner, engine);
    state.lastRiskPersistMs.put(key, nowMs);
  }

  private void maybeBanIp(Database db, SourceState state, String ip, String reason, long nowMs) {
    if (!config.autoBanIp() || isCachedBanActive(state, nowMs)
        || state.violations < config.violationBanThreshold()) {
      return;
    }
    try (var conn = db.open()) {
      FairPlayBanStore.ban(
          conn, "IP", ip, config.ipBanDurationSeconds(), "l091:" + reason, "l091-source-guard");
      long durationSec = config.ipBanDurationSeconds();
      state.ipBanExpiresAtMs = durationSec == 0L ? Long.MAX_VALUE : safeAddSeconds(nowMs, durationSec);
      state.lastBanRecheckMs = nowMs;
      state.lastBanEpoch = FairPlayBanStore.banEpoch(db);
    } catch (Exception failure) {
      log.warn("[L091] Failed to persist short IP ban for ip={} reason={}", ip, reason, failure);
    }
  }

  private long monotonicNowMs(long rawNowMs, long nowNanos) {
    if (!clockInitialized) {
      clockInitialized = true;
      lastMonotonicMs = rawNowMs;
      lastObservedNanos = nowNanos;
      return rawNowMs;
    }
    long elapsedMs = Math.max(0L, nowNanos - lastObservedNanos) / 1_000_000L;
    long floorMs = safeAddMs(lastMonotonicMs, elapsedMs);
    long effectiveMs = rawNowMs >= floorMs ? rawNowMs : floorMs;
    lastMonotonicMs = effectiveMs;
    lastObservedNanos = nowNanos;
    return effectiveMs;
  }

  private static void clearCachedIpBan(SourceState state) {
    state.ipBanExpiresAtMs = 0L;
    state.lastBanRecheckMs = 0L;
    state.lastBanEpoch = -1L;
    state.violations = 0;
  }

  private static boolean isCachedBanActive(SourceState state, long nowMs) {
    return state.ipBanExpiresAtMs > 0L && nowMs < state.ipBanExpiresAtMs;
  }

  private static long computeExpiresAtMs(long nowMs, long dbExpiresAtSec) {
    if (dbExpiresAtSec <= 0L) {
      return Long.MAX_VALUE;
    }
    long remainingMs = dbExpiresAtSec * 1_000L - System.currentTimeMillis();
    return safeAddMs(nowMs, Math.max(1_000L, remainingMs));
  }

  private static long safeAddSeconds(long baseMs, long durationSeconds) {
    if (durationSeconds > (Long.MAX_VALUE - baseMs) / 1_000L) {
      return Long.MAX_VALUE;
    }
    return baseMs + durationSeconds * 1_000L;
  }

  private static long safeAddMs(long baseMs, long deltaMs) {
    if (deltaMs <= 0L) {
      return baseMs;
    }
    return baseMs > Long.MAX_VALUE - deltaMs ? Long.MAX_VALUE : baseMs + deltaMs;
  }

  private static LongSupplier clockNanoSupplier(Clock clock) {
    long baseMs = clock.millis();
    return () -> Math.max(0L, clock.millis() - baseMs) * 1_000_000L;
  }

  private static String resolveSourceIp(String rawRemoteIp) {
    String normalized = normalizeIp(rawRemoteIp);
    return normalized.isEmpty() ? "unknown" : normalized;
  }

  private static String normalizeDevice(String deviceFingerprint) {
    return deviceFingerprint == null ? "" : deviceFingerprint.trim().toLowerCase(Locale.ROOT);
  }

  private static String resolveIdentity(String account, long characterId) {
    if (account != null && !account.isBlank()) {
      return account.trim().toLowerCase(Locale.ROOT);
    }
    return characterId > 0 ? "char:" + characterId : "";
  }

  private static long positiveOwnerId(String key) {
    return ((long) key.hashCode() & 0x7fffffffL) + 1L;
  }

  private static String stripBracketsAndZone(String input) {
    String text = unwrapBrackets(input);
    int zone = text.indexOf('%');
    if (zone >= 0) {
      text = text.substring(0, zone).trim();
    }
    return unwrapBrackets(text);
  }

  private static String unwrapBrackets(String text) {
    if (text.startsWith("[") && text.endsWith("]") && text.length() >= 2) {
      return text.substring(1, text.length() - 1).trim();
    }
    return text;
  }

  private static String parseCanonicalIpv4(String text) {
    String[] parts = text.split("\\.", -1);
    if (parts.length != 4) {
      return null;
    }
    int[] octets = new int[4];
    for (int i = 0; i < 4; i++) {
      String part = parts[i];
      if (part.isEmpty() || part.length() > 3 || !part.chars().allMatch(c -> c >= '0' && c <= '9')) {
        return null;
      }
      int value = Integer.parseInt(part);
      if (value > 255) {
        return null;
      }
      octets[i] = value;
    }
    return octets[0] + "." + octets[1] + "." + octets[2] + "." + octets[3];
  }

  private static boolean isHexColonDot(String text) {
    return text.chars()
        .allMatch(ch -> (ch >= '0' && ch <= '9') || (ch >= 'a' && ch <= 'f') || ch == ':' || ch == '.');
  }

  private static String formatRfc5952(byte[] bytes) {
    int[] hextets = new int[8];
    for (int i = 0; i < 8; i++) {
      hextets[i] = ((bytes[i * 2] & 0xff) << 8) | (bytes[i * 2 + 1] & 0xff);
    }
    int bestStart = -1;
    int bestLen = 1;
    int runStart = -1;
    for (int i = 0; i <= 8; i++) {
      if (i < 8 && hextets[i] == 0) {
        runStart = runStart < 0 ? i : runStart;
      } else if (runStart >= 0) {
        if (i - runStart > bestLen) {
          bestStart = runStart;
          bestLen = i - runStart;
        }
        runStart = -1;
      }
    }
    StringBuilder sb = new StringBuilder(39);
    for (int i = 0; i < 8; i++) {
      if (i == bestStart) {
        sb.append("::");
        i += bestLen - 1;
        continue;
      }
      if (i > 0 && i != bestStart + bestLen) {
        sb.append(':');
      }
      sb.append(Integer.toHexString(hextets[i]));
    }
    return sb.toString();
  }
}

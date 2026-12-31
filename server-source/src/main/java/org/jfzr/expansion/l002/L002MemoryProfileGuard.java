// 【模块职责】实现 5 条 *MemoryProfile 上行协议的四级短路零信任守卫（限长、鉴权、限流、清洗）。
// 【上游入口与下游输出】DevEnvGuardRouter 调用；联动 L002GmRoleLookup、L002FairPlayBridge 与 L002LogSanitizer。
// 【线程模型与不变量】会话令牌桶按有界容量同步维护，默认关闭采集（Fail-Closed）；超限或非 GM 零反序列化直接硬拒。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整阈值或流水线顺序后运行 L002MemoryProfileGuardTest。
package org.jfzr.expansion.l002;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.Signal;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Four-stage short-circuit guard for DevEnvSystem *MemoryProfile packets:
 * 1. Payload length hard cap (zero deserialization)
 * 2. Zero-trust GM role & ban verification (p9_gm_roles)
 * 3. Per-session token bucket rate limiter
 * 4. Raw control-byte rejection & strict log sanitization
 */
public final class L002MemoryProfileGuard {
  private static final Logger log = LoggerFactory.getLogger(L002MemoryProfileGuard.class);

  public static final String PROP_CAPTURE_ENABLED = "jfzr.l002.memoryProfile.enabled";
  public static final String PROP_MAX_BYTES = "jfzr.l002.memoryProfile.maxBytes";
  public static final String PROP_RATE_WINDOW_MS = "jfzr.l002.memoryProfile.rateWindowMs";
  public static final String PROP_ENFORCE_DISCONNECT = "jfzr.l002.memoryProfile.enforceDisconnect";

  public static final int DEFAULT_MAX_PROFILE_BYTES = 2048;
  public static final long DEFAULT_RATE_WINDOW_MS = 10_000L;
  public static final int DEFAULT_BUCKET_CAPACITY = 1;
  private static final int MAX_TRACKED_SESSIONS = 16_384;

  private static final int WEIGHT_OVERSIZE = 55;
  private static final int WEIGHT_NON_GM = 45;
  private static final int WEIGHT_RATE_LIMIT = 35;
  private static final int WEIGHT_CONTROL_CHARS = 50;

  public enum RejectReason {
    NONE,
    PAYLOAD_TOO_LARGE,
    SESSION_INVALID,
    SESSION_BANNED,
    UNAUTHORIZED_NON_GM,
    CAPTURE_DISABLED,
    RATE_LIMITED,
    MALFORMED_CONTROL_CHARS
  }

  public record Config(
      boolean captureEnabled,
      int maxProfileBytes,
      long rateWindowMs,
      int bucketCapacity,
      boolean enforceDisconnect) {
    public Config {
      if (maxProfileBytes <= 0 || rateWindowMs <= 0L || bucketCapacity <= 0) {
        throw new IllegalArgumentException("invalid L002MemoryProfileGuard config");
      }
    }

    public static Config fromSystemProperties() {
      boolean enabled = Boolean.parseBoolean(System.getProperty(PROP_CAPTURE_ENABLED, "false"));
      int maxBytes = readPositiveInt(PROP_MAX_BYTES, DEFAULT_MAX_PROFILE_BYTES);
      long windowMs = readPositiveLong(PROP_RATE_WINDOW_MS, DEFAULT_RATE_WINDOW_MS);
      boolean enforce = !"false".equalsIgnoreCase(System.getProperty(PROP_ENFORCE_DISCONNECT, "true"));
      return new Config(enabled, maxBytes, windowMs, DEFAULT_BUCKET_CAPACITY, enforce);
    }
  }

  public record GuardOutcome(
      boolean accepted,
      RejectReason rejectReason,
      String sanitizedSummary,
      L002FairPlayBridge.EnforcementReceipt receipt) {}

  private static final class TokenBucket {
    int tokens;
    long lastRefillMs;

    TokenBucket(int capacity, long nowMs) {
      this.tokens = capacity;
      this.lastRefillMs = nowMs;
    }

    boolean tryConsume(long nowMs, long windowMs, int capacity) {
      long elapsed = Math.max(0L, nowMs - lastRefillMs);
      long replenished = elapsed / windowMs;
      if (replenished > 0L) {
        long next = Math.min((long) capacity, (long) tokens + replenished);
        tokens = (int) next;
        lastRefillMs += replenished * windowMs;
      }
      if (tokens <= 0) {
        return false;
      }
      tokens--;
      return true;
    }
  }

  private final Config config;
  private final L002FairPlayBridge fairPlay;
  private final LinkedHashMap<String, TokenBucket> buckets =
      new LinkedHashMap<>(64, 0.75f, true);

  public L002MemoryProfileGuard() {
    this(Config.fromSystemProperties());
  }

  public L002MemoryProfileGuard(Config config) {
    this(config, new L002FairPlayBridge(FairPlayEnforcementEngine.Policy.standard(), config.enforceDisconnect()));
  }

  public L002MemoryProfileGuard(Config config, L002FairPlayBridge fairPlay) {
    this.config = config;
    this.fairPlay = fairPlay;
  }

  public Config config() {
    return config;
  }

  public GuardOutcome inspect(
      Database db, SessionManager sessions, Session session, Packet packet, long nowMs) {
    if (packet == null) {
      return new GuardOutcome(false, RejectReason.SESSION_INVALID, "", null);
    }
    int opcode = packet.opcode();
    int bodyLen = packet.bodyLength();

    // Stage 1: Hard length gate before any deserialization or string/buffer allocation.
    if (bodyLen > config.maxProfileBytes()) {
      return rejectOversize(db, sessions, session, opcode, bodyLen, nowMs);
    }

    // Stage 2: Zero-trust GM role & session/ban verification.
    L002GmRoleLookup.CheckResult auth = L002GmRoleLookup.check(db, session);
    if (!auth.isAuthorizedOperator()) {
      return rejectUnauthorized(db, sessions, session, opcode, bodyLen, auth, nowMs);
    }

    // Stage 3: Per-session token bucket rate limit.
    if (!tryAcquireToken(session, nowMs)) {
      return rejectRateLimited(db, sessions, session, opcode, bodyLen, nowMs);
    }

    // Fail-Closed default: even authorized GMs are rejected unless capture is explicitly enabled.
    if (!config.captureEnabled()) {
      log.info(
          "[L002-Guard] capture disabled op={} account={} role={} len={}",
          packet.opcodeHex(),
          L002LogSanitizer.sanitizeMetadata(session.account()),
          auth.role(),
          bodyLen);
      return new GuardOutcome(false, RejectReason.CAPTURE_DISABLED, "", null);
    }

    // Stage 4: Zero-deserialization control-byte gate + sanitized diagnostic summary.
    return inspectAndLogPayload(db, sessions, session, packet, auth.role(), nowMs);
  }

  private GuardOutcome rejectOversize(
      Database db, SessionManager sessions, Session session, int opcode, int bodyLen, long nowMs) {
    Signal signal = new Signal(Signal.Kind.RATE, WEIGHT_OVERSIZE, bodyLen, config.maxProfileBytes(), false);
    String meta = "oversize len=" + bodyLen + " cap=" + config.maxProfileBytes();
    var receipt = fairPlay.reportViolation(db, sessions, session, opcode, bodyLen, signal, "payload_too_large", meta, nowMs);
    return new GuardOutcome(false, RejectReason.PAYLOAD_TOO_LARGE, L002LogSanitizer.sanitizeMetadata(meta), receipt);
  }

  private GuardOutcome rejectUnauthorized(
      Database db,
      SessionManager sessions,
      Session session,
      int opcode,
      int bodyLen,
      L002GmRoleLookup.CheckResult auth,
      long nowMs) {
    RejectReason reason = mapAuthRejectReason(auth);
    Signal signal = new Signal(Signal.Kind.SEQUENCE, WEIGHT_NON_GM, opcode, 0.0, false);
    String meta = "role=" + auth.role() + " why=" + auth.rejectReason();
    var receipt = fairPlay.reportViolation(db, sessions, session, opcode, bodyLen, signal, auth.rejectReason(), meta, nowMs);
    return new GuardOutcome(false, reason, L002LogSanitizer.sanitizeMetadata(meta), receipt);
  }

  private GuardOutcome rejectRateLimited(
      Database db, SessionManager sessions, Session session, int opcode, int bodyLen, long nowMs) {
    Signal signal = new Signal(Signal.Kind.RATE, WEIGHT_RATE_LIMIT, 1.0, config.bucketCapacity(), false);
    String meta = "rate_limited windowMs=" + config.rateWindowMs();
    var receipt = fairPlay.reportViolation(db, sessions, session, opcode, bodyLen, signal, "rate_limited", meta, nowMs);
    return new GuardOutcome(false, RejectReason.RATE_LIMITED, L002LogSanitizer.sanitizeMetadata(meta), receipt);
  }

  private GuardOutcome inspectAndLogPayload(
      Database db,
      SessionManager sessions,
      Session session,
      Packet packet,
      L002GmRoleLookup.Role role,
      long nowMs) {
    byte[] body = packet.body();
    if (L002LogSanitizer.containsControlBytes(body)) {
      String safeHex = L002LogSanitizer.hexSummary(body, L002LogSanitizer.DEFAULT_HEX_PREVIEW_BYTES, 64);
      String meta = "ctrl_bytes hex=" + safeHex;
      Signal signal = new Signal(Signal.Kind.SEQUENCE, WEIGHT_CONTROL_CHARS, packet.bodyLength(), config.maxProfileBytes(), false);
      var receipt = fairPlay.reportViolation(db, sessions, session, packet.opcode(), packet.bodyLength(), signal, "control_chars", meta, nowMs);
      return new GuardOutcome(false, RejectReason.MALFORMED_CONTROL_CHARS, L002LogSanitizer.sanitizeMetadata(meta), receipt);
    }
    String summary = L002LogSanitizer.sanitizeBytes(body, L002LogSanitizer.DEFAULT_MAX_LOG_CHARS);
    log.info(
        "[L002-MemoryProfile] op={} name={} account={} role={} len={} summary={}",
        packet.opcodeHex(),
        DevEnvGuardRouter.opcodeName(packet.opcode()),
        L002LogSanitizer.sanitizeMetadata(session.account()),
        role,
        packet.bodyLength(),
        summary);
    return new GuardOutcome(true, RejectReason.NONE, summary, null);
  }

  private boolean tryAcquireToken(Session session, long nowMs) {
    String key = sessionKey(session);
    long effectiveNow = Math.max(0L, nowMs);
    synchronized (buckets) {
      TokenBucket bucket = buckets.get(key);
      if (bucket == null) {
        evictIfNeeded(effectiveNow);
        bucket = new TokenBucket(config.bucketCapacity(), effectiveNow);
        buckets.put(key, bucket);
      }
      return bucket.tryConsume(effectiveNow, config.rateWindowMs(), config.bucketCapacity());
    }
  }

  private void evictIfNeeded(long nowMs) {
    if (buckets.size() < MAX_TRACKED_SESSIONS) {
      return;
    }
    long expireBefore = nowMs - Math.max(config.rateWindowMs() * 4L, 60_000L);
    Iterator<Map.Entry<String, TokenBucket>> iterator = buckets.entrySet().iterator();
    while (iterator.hasNext() && buckets.size() >= MAX_TRACKED_SESSIONS) {
      Map.Entry<String, TokenBucket> entry = iterator.next();
      if (entry.getValue().lastRefillMs < expireBefore || buckets.size() >= MAX_TRACKED_SESSIONS) {
        iterator.remove();
      }
    }
  }

  private static String sessionKey(Session session) {
    if (session != null && session.id() != null && !session.id().isBlank()) {
      return session.id();
    }
    return "unknown";
  }

  private static RejectReason mapAuthRejectReason(L002GmRoleLookup.CheckResult auth) {
    if (!auth.sessionValid()) {
      return RejectReason.SESSION_INVALID;
    }
    if (auth.banned()) {
      return RejectReason.SESSION_BANNED;
    }
    return RejectReason.UNAUTHORIZED_NON_GM;
  }

  private static int readPositiveInt(String prop, int fallback) {
    String raw = System.getProperty(prop);
    if (raw == null || raw.isBlank()) {
      return fallback;
    }
    try {
      int parsed = Integer.parseInt(raw.trim());
      return parsed > 0 ? parsed : fallback;
    } catch (NumberFormatException failure) {
      log.warn("[L002] invalid int property {}={}, using fallback {}", prop, L002LogSanitizer.sanitizeMetadata(raw), fallback);
      return fallback;
    }
  }

  private static long readPositiveLong(String prop, long fallback) {
    String raw = System.getProperty(prop);
    if (raw == null || raw.isBlank()) {
      return fallback;
    }
    try {
      long parsed = Long.parseLong(raw.trim());
      return parsed > 0L ? parsed : fallback;
    } catch (NumberFormatException failure) {
      log.warn("[L002] invalid long property {}={}, using fallback {}", prop, L002LogSanitizer.sanitizeMetadata(raw), fallback);
      return fallback;
    }
  }
}

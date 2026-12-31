// 【模块职责】识别全零/空哈希伪造并按会话令牌桶与去重窗口压制高频安全遥测洪泛写入。
// 【上游入口与下游输出】接收已解码的 0x35DF/0xA14C 遥测项，输出 GuardVerdict 并受控写入审计表与风控引擎。
// 【线程模型与不变量】按会话桶加锁保证并发安全；窗口内重复或超预算请求严禁写 p9_fairplay_evidence 与审计表。
// 【安全修改指南（供人类与轻量 AI 阅读）】ensureAuditSchema 必须在事务外调用；修改窗口预算后同步运行 L001RedTeamDefenseTest。

package org.jfzr.expansion.l001;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.Signal;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Per-session flood and deduplication guard for security telemetry opcodes ({@code 0x35DF}, {@code
 * 0xA14C}). Classifies all-zero or empty hashes as high-risk spoofing (weight 85) and strictly caps
 * SQLite persistence using a fixed-window token bucket plus a 60-second dedup suppression table.
 */
public final class TelemetryFloodGuard {
  private static final Logger log = LoggerFactory.getLogger(TelemetryFloodGuard.class);
  private static final HexFormat HEX = HexFormat.of();

  public static final int SPOOFED_HASH_WEIGHT = 85;
  public static final int DEFAULT_MAX_WRITES_PER_WINDOW = 5;
  public static final long DEFAULT_BUCKET_WINDOW_MS = 10_000L;
  public static final long DEFAULT_DEDUP_WINDOW_MS = 60_000L;
  public static final long DEFAULT_LOG_SUMMARY_INTERVAL_MS = 10_000L;
  private static final int MAX_DEDUP_ENTRIES_PER_SESSION = 512;
  private static final int MAX_SESSIONS = 16_384;

  public enum SuppressionReason {
    NONE,
    DEDUP_WINDOW,
    RATE_BUCKET
  }

  public record GuardVerdict(
      boolean spoofedHash,
      boolean suppressed,
      boolean shouldPersist,
      SuppressionReason suppressionReason,
      long suppressedCount,
      String normalizedTarget,
      String hashHex,
      Signal signal) {}

  private static final class BucketWindow {
    long windowStartMs;
    int used;

    BucketWindow(long windowStartMs) {
      this.windowStartMs = windowStartMs;
    }
  }

  private static final class DedupEntry {
    long firstSeenMs;
    long suppressedCount;

    DedupEntry(long firstSeenMs) {
      this.firstSeenMs = firstSeenMs;
    }
  }

  private static final class SessionState {
    final Map<Integer, BucketWindow> opcodeBuckets = new LinkedHashMap<>();
    final LinkedHashMap<String, DedupEntry> dedupMap = new LinkedHashMap<>(32, 0.75f, true);
    long totalSuppressed;
    long lastSummaryLogMs = Long.MIN_VALUE;
  }

  private final int maxWritesPerWindow;
  private final long bucketWindowMs;
  private final long dedupWindowMs;
  private final long logSummaryIntervalMs;
  private final ConcurrentHashMap<String, SessionState> sessions = new ConcurrentHashMap<>();

  public TelemetryFloodGuard() {
    this(
        DEFAULT_MAX_WRITES_PER_WINDOW,
        DEFAULT_BUCKET_WINDOW_MS,
        DEFAULT_DEDUP_WINDOW_MS,
        DEFAULT_LOG_SUMMARY_INTERVAL_MS);
  }

  public TelemetryFloodGuard(
      int maxWritesPerWindow,
      long bucketWindowMs,
      long dedupWindowMs,
      long logSummaryIntervalMs) {
    if (maxWritesPerWindow <= 0
        || bucketWindowMs <= 0
        || dedupWindowMs <= 0
        || logSummaryIntervalMs <= 0) {
      throw new IllegalArgumentException("invalid flood guard parameters");
    }
    this.maxWritesPerWindow = maxWritesPerWindow;
    this.bucketWindowMs = bucketWindowMs;
    this.dedupWindowMs = dedupWindowMs;
    this.logSummaryIntervalMs = logSummaryIntervalMs;
  }

  public static boolean isSpoofedHash(byte[] hashBytes) {
    if (hashBytes == null || hashBytes.length == 0) {
      return true;
    }
    for (byte b : hashBytes) {
      if (b != 0) {
        return false;
      }
    }
    return true;
  }

  /** Returns {@code true} if {@code hex} is not a valid non-zero 32- or 64-char hex hash. */
  public static boolean isSpoofedHexHash(String hex) {
    byte[] decoded = decodeHexHashOrEmpty(hex);
    return isSpoofedHash(decoded);
  }

  /** Decodes a 32- or 64-char hex string into bytes, or returns an empty array if invalid. */
  public static byte[] decodeHexHashOrEmpty(String hex) {
    if (hex == null) {
      return new byte[0];
    }
    int len = hex.length();
    if (len != 32 && len != 64) {
      return new byte[0];
    }
    byte[] bytes = new byte[len >>> 1];
    for (int i = 0; i < len; i += 2) {
      int hi = Character.digit(hex.charAt(i), 16);
      int lo = Character.digit(hex.charAt(i + 1), 16);
      if (hi < 0 || lo < 0) {
        return new byte[0];
      }
      bytes[i >>> 1] = (byte) ((hi << 4) | lo);
    }
    return bytes;
  }

  public static String normalizeTarget(String targetPath) {
    if (targetPath == null) {
      return "";
    }
    return targetPath.trim().replace('/', '\\').toLowerCase(Locale.ROOT);
  }

  public static String toHashHex(byte[] hashBytes) {
    if (hashBytes == null || hashBytes.length == 0) {
      return "";
    }
    return HEX.formatHex(hashBytes);
  }

  /** Delegates to the canonical 16-column schema in {@link SecurityTelemetryAuditStore}. */
  public static void ensureAuditSchema(Connection connection) throws SQLException {
    SecurityTelemetryAuditStore.ensureSchema(connection);
  }

  /** Delegates to the canonical 16-column schema in {@link SecurityTelemetryAuditStore}. */
  public static void ensureAuditSchema(Database db) throws SQLException {
    SecurityTelemetryAuditStore.ensureSchema(db);
  }

  public GuardVerdict evaluate(
      String sessionId, int opcode, String targetPath, byte[] hashBytes, long nowMs) {
    if (sessionId == null || sessionId.isBlank()) {
      throw new IllegalArgumentException("sessionId");
    }
    boolean spoofed = isSpoofedHash(hashBytes);
    String normalizedTarget = normalizeTarget(targetPath);
    String hashHex = toHashHex(hashBytes);
    String dedupKey = opcode + "|" + normalizedTarget + "|" + hashHex;

    SessionState state = sessionStateFor(sessionId);
    synchronized (state) {
      pruneExpiredDedup(state, nowMs);
      DedupEntry existing = state.dedupMap.get(dedupKey);
      if (existing != null && nowMs - existing.firstSeenMs < dedupWindowMs) {
        existing.suppressedCount++;
        state.totalSuppressed++;
        maybeLogSummary(sessionId, opcode, state, nowMs);
        return new GuardVerdict(
            spoofed,
            true,
            false,
            SuppressionReason.DEDUP_WINDOW,
            state.totalSuppressed,
            normalizedTarget,
            hashHex,
            Signal.OK);
      }

      if (!consumeBucketToken(state, opcode, nowMs)) {
        state.totalSuppressed++;
        maybeLogSummary(sessionId, opcode, state, nowMs);
        return new GuardVerdict(
            spoofed,
            true,
            false,
            SuppressionReason.RATE_BUCKET,
            state.totalSuppressed,
            normalizedTarget,
            hashHex,
            Signal.OK);
      }

      recordDedupEntry(state, dedupKey, nowMs);
      Signal signal = buildSignal(spoofed);
      return new GuardVerdict(
          spoofed,
          false,
          true,
          SuppressionReason.NONE,
          state.totalSuppressed,
          normalizedTarget,
          hashHex,
          signal);
    }
  }

  /** Acquires audit write quota for non-hash telemetry opcodes or decode errors. */
  public boolean tryAcquireAuditQuota(
      String sessionId, int opcode, String dedupTag, long nowMs) {
    if (sessionId == null || sessionId.isBlank()) {
      return false;
    }
    String normalizedTag = normalizeTarget(dedupTag);
    String dedupKey = opcode + "|audit|" + normalizedTag;
    SessionState state = sessionStateFor(sessionId);
    synchronized (state) {
      pruneExpiredDedup(state, nowMs);
      DedupEntry existing = state.dedupMap.get(dedupKey);
      if (existing != null && nowMs - existing.firstSeenMs < dedupWindowMs) {
        existing.suppressedCount++;
        state.totalSuppressed++;
        maybeLogSummary(sessionId, opcode, state, nowMs);
        return false;
      }
      if (!consumeBucketToken(state, opcode, nowMs)) {
        state.totalSuppressed++;
        maybeLogSummary(sessionId, opcode, state, nowMs);
        return false;
      }
      recordDedupEntry(state, dedupKey, nowMs);
      return true;
    }
  }

  /** Removes per-session flood and dedup tracking state upon disconnect. */
  public void clearSession(String sessionId) {
    if (sessionId != null) {
      sessions.remove(sessionId);
    }
  }

  public FairPlayEnforcementEngine.Decision recordIfPermitted(
      Connection connection,
      FairPlayEnforcementEngine engine,
      long ownerId,
      String sessionId,
      int opcode,
      GuardVerdict verdict,
      long nowMs)
      throws Exception {
    Objects.requireNonNull(connection, "connection");
    Objects.requireNonNull(verdict, "verdict");
    if (!verdict.shouldPersist()) {
      return null;
    }
    FairPlayEnforcementEngine.Decision decision = null;
    if (engine != null && !verdict.signal().allowedEvent()) {
      decision = engine.assessMonotonic(ownerId, nowMs, verdict.signal());
      FairPlayEnforcementEngine.journal(connection, decision);
    }
    SecurityTelemetryAuditStore.AuditEntry entry =
        toCanonicalAuditEntry(sessionId, opcode, verdict, decision, nowMs);
    SecurityTelemetryAuditStore.record(connection, entry);
    return decision;
  }

  public long suppressedCount(String sessionId) {
    SessionState state = sessions.get(sessionId);
    if (state == null) {
      return 0L;
    }
    synchronized (state) {
      return state.totalSuppressed;
    }
  }

  private SessionState sessionStateFor(String sessionId) {
    SessionState existing = sessions.get(sessionId);
    if (existing != null) {
      return existing;
    }
    if (sessions.size() >= MAX_SESSIONS) {
      Iterator<String> it = sessions.keySet().iterator();
      if (it.hasNext()) {
        it.next();
        it.remove();
      }
    }
    return sessions.computeIfAbsent(sessionId, unused -> new SessionState());
  }

  private boolean consumeBucketToken(SessionState state, int opcode, long nowMs) {
    BucketWindow bucket = state.opcodeBuckets.get(opcode);
    if (bucket == null || nowMs - bucket.windowStartMs >= bucketWindowMs) {
      bucket = new BucketWindow(nowMs);
      state.opcodeBuckets.put(opcode, bucket);
    }
    if (bucket.used >= maxWritesPerWindow) {
      return false;
    }
    bucket.used++;
    return true;
  }

  private void recordDedupEntry(SessionState state, String dedupKey, long nowMs) {
    if (state.dedupMap.size() >= MAX_DEDUP_ENTRIES_PER_SESSION) {
      Iterator<String> it = state.dedupMap.keySet().iterator();
      if (it.hasNext()) {
        it.next();
        it.remove();
      }
    }
    state.dedupMap.put(dedupKey, new DedupEntry(nowMs));
  }

  private void pruneExpiredDedup(SessionState state, long nowMs) {
    Iterator<Map.Entry<String, DedupEntry>> it = state.dedupMap.entrySet().iterator();
    while (it.hasNext()) {
      DedupEntry entry = it.next().getValue();
      if (nowMs - entry.firstSeenMs >= dedupWindowMs) {
        it.remove();
      }
    }
  }

  private void maybeLogSummary(String sessionId, int opcode, SessionState state, long nowMs) {
    if (state.lastSummaryLogMs != Long.MIN_VALUE
        && nowMs - state.lastSummaryLogMs < logSummaryIntervalMs) {
      return;
    }
    state.lastSummaryLogMs = nowMs;
    log.warn(
        "L001 telemetry flood suppressed: session={}, opcode=0x{}, totalSuppressed={}",
        sessionId,
        Integer.toHexString(opcode),
        state.totalSuppressed);
  }

  private static Signal buildSignal(boolean spoofed) {
    if (spoofed) {
      return new Signal(Signal.Kind.SEQUENCE, SPOOFED_HASH_WEIGHT, 1, 0, false);
    }
    return Signal.OK;
  }

  private static SecurityTelemetryAuditStore.AuditEntry toCanonicalAuditEntry(
      String sessionId,
      int opcode,
      GuardVerdict verdict,
      FairPlayEnforcementEngine.Decision decision,
      long nowMs) {
    String summary =
        "target="
            + verdict.normalizedTarget()
            + " hash="
            + verdict.hashHex()
            + " spoofed="
            + verdict.spoofedHash();
    double score = decision == null ? 0.0 : decision.score();
    String grade =
        decision == null ? FairPlayEnforcementEngine.Grade.PASS.name() : decision.grade().name();
    return new SecurityTelemetryAuditStore.AuditEntry(
        0L,
        nowMs,
        sessionId,
        "",
        0L,
        "",
        opcode,
        SecurityTelemetryOpcodes.nameOf(opcode),
        true,
        summary,
        verdict.signal().kind().name(),
        verdict.signal().weight(),
        verdict.signal().hard(),
        score,
        grade,
        0L);
  }
}

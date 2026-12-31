// 【模块职责】识别全零/空哈希伪造并按会话令牌桶与去重窗口压制高频安全遥测洪泛写入。
// 【上游入口与下游输出】接收已解码的 0x35DF/0xA14C 遥测项，输出 GuardVerdict 并受控写入审计表与风控引擎。
// 【线程模型与不变量】按会话桶加锁保证并发安全；窗口内重复或超预算请求严禁写 p9_fairplay_evidence 与审计表。
// 【安全修改指南（供人类与轻量 AI 阅读）】ensureAuditSchema 必须在事务外调用；修改窗口预算后同步运行 L001RedTeamDefenseTest。

package org.jfzr.expansion.l001;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.Signal;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Per-session and cross-connection flood/deduplication guard for security telemetry opcodes ({@code
 * 0x35DF}, {@code 0xA14C}). Classifies non-16/32-byte or all-zero hashes as high-risk spoofing
 * (weight 85) and caps SQLite persistence using bounded LRU+TTL session and dimension token buckets.
 */
public final class TelemetryFloodGuard {
  private static final Logger log = LoggerFactory.getLogger(TelemetryFloodGuard.class);
  private static final HexFormat HEX = HexFormat.of();

  public static final int SPOOFED_HASH_WEIGHT = 85;
  public static final int DEFAULT_MAX_WRITES_PER_WINDOW = 5;
  public static final int DEFAULT_MAX_DIMENSION_WRITES_PER_WINDOW = 20;
  public static final long DEFAULT_BUCKET_WINDOW_MS = 10_000L;
  public static final long DEFAULT_DEDUP_WINDOW_MS = 60_000L;
  public static final long DEFAULT_LOG_SUMMARY_INTERVAL_MS = 10_000L;
  public static final int MAX_SESSIONS = 16_384;
  public static final long DEFAULT_SESSION_IDLE_TTL_MS = 15L * 60L * 1000L;
  private static final int MAX_DEDUP_ENTRIES_PER_SESSION = 512;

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
    boolean promotedToSuppressed;
  }

  private static final class DimensionState {
    final Map<Integer, BucketWindow> opcodeBuckets = new LinkedHashMap<>();
  }

  private final int maxWritesPerWindow;
  private final int maxDimensionWritesPerWindow;
  private final long bucketWindowMs;
  private final long dedupWindowMs;
  private final long logSummaryIntervalMs;
  private final int maxSessions;
  private final Object sessionLock = new Object();
  private final BoundedLruTtlMap<String, SessionState> normalSessions;
  private final BoundedLruTtlMap<String, SessionState> suppressedSessions;
  private final BoundedLruTtlMap<String, DimensionState> dimensionBuckets;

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
    this(
        maxWritesPerWindow,
        Math.max(maxWritesPerWindow, DEFAULT_MAX_DIMENSION_WRITES_PER_WINDOW),
        bucketWindowMs,
        dedupWindowMs,
        logSummaryIntervalMs,
        MAX_SESSIONS,
        DEFAULT_SESSION_IDLE_TTL_MS);
  }

  public TelemetryFloodGuard(
      int maxWritesPerWindow,
      int maxDimensionWritesPerWindow,
      long bucketWindowMs,
      long dedupWindowMs,
      long logSummaryIntervalMs,
      int maxSessions,
      long sessionIdleTtlMs) {
    if (maxWritesPerWindow <= 0
        || maxDimensionWritesPerWindow <= 0
        || bucketWindowMs <= 0
        || dedupWindowMs <= 0
        || logSummaryIntervalMs <= 0
        || maxSessions <= 0
        || sessionIdleTtlMs <= 0) {
      throw new IllegalArgumentException("invalid flood guard parameters");
    }
    this.maxWritesPerWindow = maxWritesPerWindow;
    this.maxDimensionWritesPerWindow = maxDimensionWritesPerWindow;
    this.bucketWindowMs = bucketWindowMs;
    this.dedupWindowMs = dedupWindowMs;
    this.logSummaryIntervalMs = logSummaryIntervalMs;
    this.maxSessions = maxSessions;
    this.normalSessions = new BoundedLruTtlMap<>(maxSessions, sessionIdleTtlMs);
    this.suppressedSessions = new BoundedLruTtlMap<>(maxSessions, sessionIdleTtlMs);
    this.dimensionBuckets = new BoundedLruTtlMap<>(maxSessions, sessionIdleTtlMs);
  }

  public static boolean isSpoofedHash(byte[] hashBytes) {
    if (hashBytes == null || (hashBytes.length != 16 && hashBytes.length != 32)) {
      return true;
    }
    for (byte b : hashBytes) {
      if (b != 0) {
        return false;
      }
    }
    return true;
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

  /** Idempotent schema bootstrap; call outside an active write transaction. */
  public static void ensureAuditSchema(Connection connection) throws SQLException {
    Objects.requireNonNull(connection, "connection");
    try (Statement stmt = connection.createStatement()) {
      stmt.executeUpdate(
          "CREATE TABLE IF NOT EXISTS l001_security_telemetry_audit("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "at INTEGER NOT NULL,"
              + "session_id TEXT NOT NULL,"
              + "opcode INTEGER NOT NULL,"
              + "target TEXT NOT NULL,"
              + "hash_hex TEXT NOT NULL,"
              + "spoofed INTEGER NOT NULL,"
              + "weight INTEGER NOT NULL)");
    }
  }

  public GuardVerdict evaluate(
      String sessionId, int opcode, String targetPath, byte[] hashBytes, long nowMs) {
    return evaluate(sessionId, null, opcode, targetPath, hashBytes, nowMs);
  }

  public GuardVerdict evaluate(
      String sessionId,
      String dimensionKey,
      int opcode,
      String targetPath,
      byte[] hashBytes,
      long nowMs) {
    if (sessionId == null || sessionId.isBlank()) {
      throw new IllegalArgumentException("sessionId");
    }
    boolean spoofed = isSpoofedHash(hashBytes);
    String normalizedTarget = normalizeTarget(targetPath);
    String hashHex = toHashHex(hashBytes);
    String dedupKey = opcode + "|" + normalizedTarget + "|" + hashHex;

    SessionState state = sessionStateFor(sessionId, nowMs);
    boolean shouldPromote = false;
    GuardVerdict verdict;
    synchronized (state) {
      pruneExpiredDedup(state, nowMs);
      DedupEntry existing = state.dedupMap.get(dedupKey);
      if (existing != null && nowMs - existing.firstSeenMs < dedupWindowMs) {
        existing.suppressedCount++;
        state.totalSuppressed++;
        shouldPromote = markSuppressedLocked(state);
        maybeLogSummary(sessionId, opcode, state, nowMs);
        verdict =
            suppressedVerdict(
                spoofed, SuppressionReason.DEDUP_WINDOW, state.totalSuppressed, normalizedTarget, hashHex);
      } else if (!hasBucketToken(state.opcodeBuckets, opcode, nowMs, maxWritesPerWindow)
          || !consumeDimensionToken(dimensionKey, opcode, nowMs)) {
        state.totalSuppressed++;
        shouldPromote = markSuppressedLocked(state);
        maybeLogSummary(sessionId, opcode, state, nowMs);
        verdict =
            suppressedVerdict(
                spoofed, SuppressionReason.RATE_BUCKET, state.totalSuppressed, normalizedTarget, hashHex);
      } else {
        consumeBucketToken(state.opcodeBuckets, opcode, nowMs);
        recordDedupEntry(state, dedupKey, nowMs);
        verdict =
            new GuardVerdict(
                spoofed,
                false,
                true,
                SuppressionReason.NONE,
                state.totalSuppressed,
                normalizedTarget,
                hashHex,
                buildSignal(spoofed));
      }
    }
    if (shouldPromote) {
      promoteToSuppressed(sessionId, nowMs);
    }
    return verdict;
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
    insertAuditRow(connection, sessionId, opcode, verdict, nowMs);
    if (engine == null || verdict.signal().allowedEvent()) {
      return null;
    }
    FairPlayEnforcementEngine.Decision decision =
        engine.assessMonotonic(ownerId, nowMs, verdict.signal());
    FairPlayEnforcementEngine.journal(connection, decision);
    return decision;
  }

  public long suppressedCount(String sessionId) {
    SessionState state;
    synchronized (sessionLock) {
      state = suppressedSessions.peek(sessionId);
      if (state == null) {
        state = normalSessions.peek(sessionId);
      }
    }
    if (state == null) {
      return 0L;
    }
    synchronized (state) {
      return state.totalSuppressed;
    }
  }

  public int trackedSessionCount() {
    synchronized (sessionLock) {
      return normalSessions.size() + suppressedSessions.size();
    }
  }

  public int suppressedSessionCount() {
    synchronized (sessionLock) {
      return suppressedSessions.size();
    }
  }

  private SessionState sessionStateFor(String sessionId, long nowMs) {
    synchronized (sessionLock) {
      SessionState suppressed = suppressedSessions.getIfFresh(sessionId, nowMs);
      if (suppressed != null) {
        return suppressed;
      }
      SessionState normal = normalSessions.getIfFresh(sessionId, nowMs);
      if (normal != null) {
        return normal;
      }
      normalSessions.evictExpired(nowMs);
      suppressedSessions.evictExpired(nowMs);
      while (normalSessions.size() + suppressedSessions.size() >= maxSessions) {
        if (!normalSessions.evictEldest()) {
          suppressedSessions.evictEldest();
        }
      }
      SessionState created = new SessionState();
      normalSessions.put(sessionId, created, nowMs);
      return created;
    }
  }

  private void promoteToSuppressed(String sessionId, long nowMs) {
    synchronized (sessionLock) {
      SessionState moved = normalSessions.remove(sessionId);
      if (moved != null) {
        suppressedSessions.put(sessionId, moved, nowMs);
      }
    }
  }

  private static boolean markSuppressedLocked(SessionState state) {
    if (state.promotedToSuppressed) {
      return false;
    }
    state.promotedToSuppressed = true;
    return true;
  }

  private boolean consumeDimensionToken(String dimensionKey, int opcode, long nowMs) {
    if (dimensionKey == null || dimensionKey.isBlank()) {
      return true;
    }
    String normalized = dimensionKey.trim().toLowerCase(Locale.ROOT);
    DimensionState dimState = dimensionBuckets.getOrCreate(normalized, nowMs, DimensionState::new);
    synchronized (dimState) {
      if (!hasBucketToken(dimState.opcodeBuckets, opcode, nowMs, maxDimensionWritesPerWindow)) {
        return false;
      }
      consumeBucketToken(dimState.opcodeBuckets, opcode, nowMs);
      return true;
    }
  }

  private boolean hasBucketToken(
      Map<Integer, BucketWindow> buckets, int opcode, long nowMs, int limit) {
    BucketWindow bucket = buckets.get(opcode);
    if (bucket == null || nowMs - bucket.windowStartMs >= bucketWindowMs) {
      return true;
    }
    return bucket.used < limit;
  }

  private void consumeBucketToken(Map<Integer, BucketWindow> buckets, int opcode, long nowMs) {
    BucketWindow bucket = buckets.get(opcode);
    if (bucket == null || nowMs - bucket.windowStartMs >= bucketWindowMs) {
      bucket = new BucketWindow(nowMs);
      buckets.put(opcode, bucket);
    }
    bucket.used++;
  }

  private static GuardVerdict suppressedVerdict(
      boolean spoofed,
      SuppressionReason reason,
      long totalSuppressed,
      String normalizedTarget,
      String hashHex) {
    return new GuardVerdict(
        spoofed, true, false, reason, totalSuppressed, normalizedTarget, hashHex, Signal.OK);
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

  private static void insertAuditRow(
      Connection connection, String sessionId, int opcode, GuardVerdict verdict, long nowMs)
      throws SQLException {
    String sql =
        "INSERT INTO l001_security_telemetry_audit"
            + "(at,session_id,opcode,target,hash_hex,spoofed,weight) VALUES(?,?,?,?,?,?,?)";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, nowMs);
      ps.setString(2, sessionId);
      ps.setInt(3, opcode);
      ps.setString(4, verdict.normalizedTarget());
      ps.setString(5, verdict.hashHex());
      ps.setInt(6, verdict.spoofedHash() ? 1 : 0);
      ps.setInt(7, verdict.signal().weight());
      ps.executeUpdate();
    }
  }
}

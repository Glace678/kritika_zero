// 【模块职责】为 P12CombatReports 投射物追踪提供会话级容量封顶、单帧配额、副本态门控与 TTL 过期淘汰。
// 【上游入口与下游输出】供 P12CombatReports.handleActionUplink 与 clearState/OP_RENEW_SECTOR 调用，仅读写 ActorReportState.activeProjectiles。
// 【线程模型与不变量】线程安全；以会话桶细粒度锁保证 activeProjectiles 与时间戳表一致，活跃规模恒定 <= 上限且支持降级开关。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改阈值或淘汰逻辑后编译并运行 L060_ProjectileBoundFuzzTest 与 test.py --skip-probes。

package org.jfzr.redteam.guards;

import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.protocol.PacketReader;
import org.jfzr.session.Session;

/**
 * L060 zero-conflict defense capsule for {@code OP_PROJ_BOUND} (63800) and
 * {@code OP_DESTROY_PROJ} (56416).
 *
 * <p>Enforces deterministic per-actor capacity bounds, per-frame batch caps, combat-stage gating,
 * and TTL expiration to eliminate unbounded JVM heap growth in
 * {@link P12CombatReports.ActorReportState#activeProjectiles}.
 *
 * <p>Rollback: {@code -Djfzr.l060.projGuard=false} restores the legacy unbounded tracking path.
 */
public final class L060_ProjectileBoundGuard {
  public static final int MAX_ACTIVE_PROJECTILES_PER_ACTOR = 256;
  public static final int MAX_BATCH_ENTRIES_PER_FRAME = 64;
  public static final long PROJECTILE_TTL_MS = 30_000L;
  public static final int MAX_TRACKED_SESSIONS = 16_384;
  public static final String GUARD_ENABLED_PROP = "jfzr.l060.projGuard";

  private static final int LEGACY_MAX_BATCH_ENTRIES = 256;
  private static final int MIN_BODY_BYTES = 8;

  private static final L060_ProjectileBoundGuard DEFAULT =
      new L060_ProjectileBoundGuard(
          MAX_ACTIVE_PROJECTILES_PER_ACTOR,
          MAX_BATCH_ENTRIES_PER_FRAME,
          PROJECTILE_TTL_MS,
          MAX_TRACKED_SESSIONS);

  /** Structured guard decision counters for audit logging and regression assertions. */
  public record GuardResult(
      int accepted, int rejectedCapacity, int rejectedNonCombat, int evictedExpired) {
    public static final GuardResult EMPTY = new GuardResult(0, 0, 0, 0);
  }

  private final int maxActiveProjectiles;
  private final int maxBatchEntriesPerFrame;
  private final long projectileTtlMs;
  private final int maxTrackedSessions;
  private final ConcurrentHashMap<String, ConcurrentHashMap<Integer, Long>> sessionTimestamps =
      new ConcurrentHashMap<>();

  public L060_ProjectileBoundGuard(
      int maxActiveProjectiles,
      int maxBatchEntriesPerFrame,
      long projectileTtlMs,
      int maxTrackedSessions) {
    if (maxActiveProjectiles <= 0
        || maxBatchEntriesPerFrame <= 0
        || maxBatchEntriesPerFrame > LEGACY_MAX_BATCH_ENTRIES
        || projectileTtlMs <= 0L
        || maxTrackedSessions <= 0) {
      throw new IllegalArgumentException("L060 guard limits must be positive and within wire cap");
    }
    this.maxActiveProjectiles = maxActiveProjectiles;
    this.maxBatchEntriesPerFrame = maxBatchEntriesPerFrame;
    this.projectileTtlMs = projectileTtlMs;
    this.maxTrackedSessions = maxTrackedSessions;
  }

  public static boolean isGuardEnabled() {
    return Boolean.parseBoolean(System.getProperty(GUARD_ENABLED_PROP, "true"));
  }

  public static GuardResult trackBounded(
      Session session,
      P12CombatReports.ActorReportState state,
      byte[] body,
      boolean add,
      long nowMs) {
    return DEFAULT.trackBoundedInstance(session, state, body, add, nowMs);
  }

  public static void clearSession(Session session) {
    DEFAULT.clearSessionInstance(session);
  }

  public static int trackedCount(Session session) {
    return DEFAULT.trackedCountInstance(session);
  }

  public static int activeSessionBuckets() {
    return DEFAULT.activeSessionBucketsInstance();
  }

  public GuardResult trackBoundedInstance(
      Session session,
      P12CombatReports.ActorReportState state,
      byte[] body,
      boolean add,
      long nowMs) {
    if (state == null || body == null || body.length < MIN_BODY_BYTES) {
      return GuardResult.EMPTY;
    }
    if (!isGuardEnabled()) {
      return applyLegacyUnbounded(body, state, add);
    }
    PacketReader reader = new PacketReader(body);
    reader.u32(); // tag+type header
    long rawCount = reader.u32();
    if (rawCount <= 0L) {
      return GuardResult.EMPTY;
    }
    if (!add) {
      return handleDestroy(session, state, reader, rawCount);
    }
    if (!isValidCombatSession(session)) {
      int available = reader.remaining() / 4;
      int rejected = (int) Math.min(rawCount, Math.max(1, available));
      return new GuardResult(0, 0, rejected, 0);
    }
    return handleAdd(session, state, reader, rawCount, nowMs);
  }

  public void clearSessionInstance(Session session) {
    String key = sessionKey(session);
    ConcurrentHashMap<Integer, Long> removed = sessionTimestamps.remove(key);
    if (removed != null) {
      synchronized (removed) {
        removed.clear();
      }
    }
  }

  public int trackedCountInstance(Session session) {
    ConcurrentHashMap<Integer, Long> bucket = sessionTimestamps.get(sessionKey(session));
    return bucket == null ? 0 : bucket.size();
  }

  public int activeSessionBucketsInstance() {
    return sessionTimestamps.size();
  }

  private GuardResult handleAdd(
      Session session,
      P12CombatReports.ActorReportState state,
      PacketReader reader,
      long rawCount,
      long nowMs) {
    String key = sessionKey(session);
    pruneEmptyBucketsIfNeeded(key);
    while (true) {
      ConcurrentHashMap<Integer, Long> bucket =
          sessionTimestamps.computeIfAbsent(key, ignored -> new ConcurrentHashMap<>());
      synchronized (bucket) {
        if (sessionTimestamps.get(key) != bucket) {
          continue;
        }
        return applyAddLocked(key, bucket, state, reader, rawCount, nowMs);
      }
    }
  }

  private GuardResult applyAddLocked(
      String key,
      ConcurrentHashMap<Integer, Long> bucket,
      P12CombatReports.ActorReportState state,
      PacketReader reader,
      long rawCount,
      long nowMs) {
    int evicted = evictExpiredLocked(bucket, state, nowMs);
    int frameCap = (int) Math.min(maxBatchEntriesPerFrame, rawCount);
    int accepted = 0;
    int rejectedCap = 0;
    for (int i = 0; i < frameCap && reader.remaining() >= 4; i++) {
      int serial = (int) reader.u32();
      if (acceptSerialLocked(bucket, state, serial, nowMs)) {
        accepted++;
      } else {
        rejectedCap++;
      }
    }
    if (rawCount > frameCap) {
      rejectedCap += (int) Math.min(rawCount - frameCap, reader.remaining() / 4L);
    }
    if (bucket.isEmpty()) {
      sessionTimestamps.remove(key, bucket);
    }
    return new GuardResult(accepted, rejectedCap, 0, evicted);
  }

  private boolean acceptSerialLocked(
      ConcurrentHashMap<Integer, Long> bucket,
      P12CombatReports.ActorReportState state,
      int serial,
      long nowMs) {
    if (state.activeProjectiles.contains(serial)) {
      bucket.put(serial, nowMs);
      return true;
    }
    if (state.activeProjectiles.size() >= maxActiveProjectiles) {
      return false;
    }
    state.activeProjectiles.add(serial);
    bucket.put(serial, nowMs);
    return true;
  }

  private int evictExpiredLocked(
      ConcurrentHashMap<Integer, Long> bucket,
      P12CombatReports.ActorReportState state,
      long nowMs) {
    int evicted = 0;
    Iterator<Map.Entry<Integer, Long>> it = bucket.entrySet().iterator();
    while (it.hasNext()) {
      Map.Entry<Integer, Long> entry = it.next();
      if (nowMs - entry.getValue() >= projectileTtlMs) {
        it.remove();
        state.activeProjectiles.remove(entry.getKey());
        evicted++;
      } else if (!state.activeProjectiles.contains(entry.getKey())) {
        it.remove();
      }
    }
    return evicted;
  }

  private GuardResult handleDestroy(
      Session session,
      P12CombatReports.ActorReportState state,
      PacketReader reader,
      long rawCount) {
    String key = sessionKey(session);
    int count = (int) Math.min(LEGACY_MAX_BATCH_ENTRIES, rawCount);
    ConcurrentHashMap<Integer, Long> bucket = sessionTimestamps.get(key);
    if (bucket == null) {
      return new GuardResult(removeWithoutBucket(state, reader, count), 0, 0, 0);
    }
    synchronized (bucket) {
      int processed = removeWithBucketLocked(bucket, state, reader, count);
      if (bucket.isEmpty()) {
        sessionTimestamps.remove(key, bucket);
      }
      return new GuardResult(processed, 0, 0, 0);
    }
  }

  private int removeWithoutBucket(
      P12CombatReports.ActorReportState state, PacketReader reader, int count) {
    int processed = 0;
    for (int i = 0; i < count && reader.remaining() >= 4; i++) {
      state.activeProjectiles.remove((int) reader.u32());
      processed++;
    }
    return processed;
  }

  private int removeWithBucketLocked(
      ConcurrentHashMap<Integer, Long> bucket,
      P12CombatReports.ActorReportState state,
      PacketReader reader,
      int count) {
    int processed = 0;
    for (int i = 0; i < count && reader.remaining() >= 4; i++) {
      int serial = (int) reader.u32();
      state.activeProjectiles.remove(serial);
      bucket.remove(serial);
      processed++;
    }
    return processed;
  }

  private void pruneEmptyBucketsIfNeeded(String incomingKey) {
    if (sessionTimestamps.containsKey(incomingKey)
        || sessionTimestamps.size() < maxTrackedSessions) {
      return;
    }
    sessionTimestamps.entrySet().removeIf(entry -> entry.getValue().isEmpty());
  }

  private static GuardResult applyLegacyUnbounded(
      byte[] body, P12CombatReports.ActorReportState state, boolean add) {
    PacketReader reader = new PacketReader(body);
    reader.u32();
    int count = (int) Math.min(LEGACY_MAX_BATCH_ENTRIES, reader.u32());
    int processed = 0;
    for (int i = 0; i < count && reader.remaining() >= 4; i++) {
      int serial = (int) reader.u32();
      if (add) {
        state.activeProjectiles.add(serial);
      } else {
        state.activeProjectiles.remove(serial);
      }
      processed++;
    }
    return new GuardResult(processed, 0, 0, 0);
  }

  private static boolean isValidCombatSession(Session session) {
    return session != null
        && session.playerSerial() > 0
        && !session.villageEntry()
        && session.stageRoom() != null;
  }

  private static String sessionKey(Session session) {
    if (session == null || session.id() == null) {
      return "anonymous";
    }
    return session.id();
  }
}

// 【模块职责】为 L016 位置事件守卫提供 16 分片有界 LRU 幂等锁与重放计数器存储，杜绝全表 clear() 击穿。
// 【上游入口与下游输出】L016LocationFairPlayGuard 调用本存储执行分片内存读写；不执行任何 SQLite 或风控 I/O。
// 【线程模型与不变量】每分片独立 ReentrantLock 保护访问序 LinkedHashMap；活跃未过期 claim 触及分片硬上限时拒绝新写入而不驱逐既有锁。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整分片数、容量或单会话配额后运行 L016LocationEventEngineTest 与 L016RedTeamSecurityTest。

package org.jfzr.expansion.l016;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import org.jfzr.expansion.l016.L016LocationFairPlayGuard.ClaimRecord;

/** Package-private 16-shard bounded LRU cache with per-session quotas for L016 guard state. */
final class L016ShardedGuardStore {
  static final int SHARD_COUNT = 16;
  static final int CLAIM_SHARD_CAPACITY = 1_024;
  static final int REPLAY_SHARD_CAPACITY = 1_024;
  static final int MAX_CLAIMS_PER_SESSION = 128;
  static final int MAX_REPLAYS_PER_SESSION = 64;
  static final long CLAIM_TTL_MS = 30L * 60L * 1000L;
  static final long REPLAY_WINDOW_MS = 10_000L;
  static final long REPLAY_EXPIRE_MS = REPLAY_WINDOW_MS * 6L;

  enum ClaimInsertOutcome {
    INSERTED,
    ALREADY_CLAIMED,
    QUOTA_OR_CAPACITY_LIMITED
  }

  record ReplayHitOutcome(int hits, boolean quotaExceeded) {}

  static final class ReplayCounter {
    final String sessionId;
    long windowStartMs;
    int windowHits;
    int postClaimReplays;

    ReplayCounter(String sessionId, long nowMs) {
      this.sessionId = sessionId;
      this.windowStartMs = nowMs;
    }

    int recordHit(long nowMs) {
      if (nowMs - windowStartMs >= REPLAY_WINDOW_MS) {
        windowStartMs = nowMs;
        windowHits = 0;
      }
      windowHits++;
      return windowHits;
    }

    int recordPostClaimReplay(long nowMs) {
      recordHit(nowMs);
      postClaimReplays++;
      return postClaimReplays;
    }

    boolean isExpired(long nowMs) {
      return nowMs - windowStartMs > REPLAY_EXPIRE_MS;
    }
  }

  private static final class ClaimShard {
    final ReentrantLock lock = new ReentrantLock();
    final LinkedHashMap<String, ClaimRecord> map = new LinkedHashMap<>(64, 0.75F, true);
  }

  private static final class ReplayShard {
    final ReentrantLock lock = new ReentrantLock();
    final LinkedHashMap<String, ReplayCounter> map = new LinkedHashMap<>(64, 0.75F, true);
  }

  private final ClaimShard[] claimShards = new ClaimShard[SHARD_COUNT];
  private final ReplayShard[] replayShards = new ReplayShard[SHARD_COUNT];
  private final ConcurrentHashMap<String, AtomicInteger> sessionClaimCounts =
      new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, AtomicInteger> sessionReplayCounts =
      new ConcurrentHashMap<>();

  L016ShardedGuardStore() {
    for (int i = 0; i < SHARD_COUNT; i++) {
      claimShards[i] = new ClaimShard();
      replayShards[i] = new ReplayShard();
    }
  }

  boolean isClaimed(String key, long nowMs) {
    ClaimShard shard = claimShard(key);
    shard.lock.lock();
    try {
      ClaimRecord rec = shard.map.get(key);
      if (rec == null) {
        return false;
      }
      if (isExpired(rec, nowMs)) {
        shard.map.remove(key);
        decrementCount(sessionClaimCounts, rec.winnerSessionId());
        return false;
      }
      return true;
    } finally {
      shard.lock.unlock();
    }
  }

  ClaimInsertOutcome tryInsertClaim(String key, ClaimRecord candidate, long nowMs) {
    ClaimShard shard = claimShard(key);
    shard.lock.lock();
    try {
      ClaimRecord existing = shard.map.get(key);
      if (existing != null && !isExpired(existing, nowMs)) {
        return ClaimInsertOutcome.ALREADY_CLAIMED;
      }
      if (existing != null) {
        shard.map.remove(key);
        decrementCount(sessionClaimCounts, existing.winnerSessionId());
      }
      if (shard.map.size() >= CLAIM_SHARD_CAPACITY) {
        pruneExpiredClaims(shard, nowMs);
      }
      if (shard.map.size() >= CLAIM_SHARD_CAPACITY) {
        return ClaimInsertOutcome.QUOTA_OR_CAPACITY_LIMITED;
      }
      if (!tryReserveSessionQuota(
          sessionClaimCounts, candidate.winnerSessionId(), MAX_CLAIMS_PER_SESSION)) {
        pruneExpiredClaims(shard, nowMs);
        if (!tryReserveSessionQuota(
            sessionClaimCounts, candidate.winnerSessionId(), MAX_CLAIMS_PER_SESSION)) {
          return ClaimInsertOutcome.QUOTA_OR_CAPACITY_LIMITED;
        }
      }
      shard.map.put(key, candidate);
      return ClaimInsertOutcome.INSERTED;
    } finally {
      shard.lock.unlock();
    }
  }

  ReplayHitOutcome recordReplayHit(String replayKey, String sessionId, long nowMs) {
    ReplayShard shard = replayShard(replayKey);
    shard.lock.lock();
    try {
      ReplayCounter counter = shard.map.get(replayKey);
      if (counter != null) {
        return new ReplayHitOutcome(counter.recordHit(nowMs), false);
      }
      if (shard.map.size() >= REPLAY_SHARD_CAPACITY) {
        pruneExpiredReplays(shard, nowMs);
      }
      if (!tryReserveSessionQuota(sessionReplayCounts, sessionId, MAX_REPLAYS_PER_SESSION)) {
        pruneExpiredReplays(shard, nowMs);
        if (!tryReserveSessionQuota(sessionReplayCounts, sessionId, MAX_REPLAYS_PER_SESSION)) {
          return new ReplayHitOutcome(0, true);
        }
      }
      if (shard.map.size() >= REPLAY_SHARD_CAPACITY) {
        evictEldestReplay(shard);
      }
      ReplayCounter created = new ReplayCounter(sessionId, nowMs);
      int hits = created.recordHit(nowMs);
      shard.map.put(replayKey, created);
      return new ReplayHitOutcome(hits, false);
    } finally {
      shard.lock.unlock();
    }
  }

  int recordPostClaimReplay(String replayKey, String sessionId, long nowMs) {
    ReplayShard shard = replayShard(replayKey);
    shard.lock.lock();
    try {
      ReplayCounter counter = shard.map.get(replayKey);
      if (counter != null) {
        return counter.recordPostClaimReplay(nowMs);
      }
      if (shard.map.size() >= REPLAY_SHARD_CAPACITY) {
        pruneExpiredReplays(shard, nowMs);
      }
      if (!tryReserveSessionQuota(sessionReplayCounts, sessionId, MAX_REPLAYS_PER_SESSION)) {
        return Integer.MAX_VALUE;
      }
      if (shard.map.size() >= REPLAY_SHARD_CAPACITY) {
        evictEldestReplay(shard);
      }
      ReplayCounter created = new ReplayCounter(sessionId, nowMs);
      int replays = created.recordPostClaimReplay(nowMs);
      shard.map.put(replayKey, created);
      return replays;
    } finally {
      shard.lock.unlock();
    }
  }

  void clear() {
    for (int i = 0; i < SHARD_COUNT; i++) {
      claimShards[i].lock.lock();
      try {
        claimShards[i].map.clear();
      } finally {
        claimShards[i].lock.unlock();
      }
      replayShards[i].lock.lock();
      try {
        replayShards[i].map.clear();
      } finally {
        replayShards[i].lock.unlock();
      }
    }
    sessionClaimCounts.clear();
    sessionReplayCounts.clear();
  }

  private void pruneExpiredClaims(ClaimShard shard, long nowMs) {
    Iterator<Map.Entry<String, ClaimRecord>> it = shard.map.entrySet().iterator();
    while (it.hasNext()) {
      ClaimRecord rec = it.next().getValue();
      if (isExpired(rec, nowMs)) {
        it.remove();
        decrementCount(sessionClaimCounts, rec.winnerSessionId());
      }
    }
  }

  private void pruneExpiredReplays(ReplayShard shard, long nowMs) {
    Iterator<Map.Entry<String, ReplayCounter>> it = shard.map.entrySet().iterator();
    while (it.hasNext()) {
      ReplayCounter counter = it.next().getValue();
      if (counter.isExpired(nowMs)) {
        it.remove();
        decrementCount(sessionReplayCounts, counter.sessionId);
      }
    }
  }

  private void evictEldestReplay(ReplayShard shard) {
    Iterator<Map.Entry<String, ReplayCounter>> it = shard.map.entrySet().iterator();
    if (it.hasNext()) {
      ReplayCounter eldest = it.next().getValue();
      it.remove();
      decrementCount(sessionReplayCounts, eldest.sessionId);
    }
  }

  private static boolean tryReserveSessionQuota(
      ConcurrentHashMap<String, AtomicInteger> counts, String sessionId, int limit) {
    AtomicInteger counter = counts.computeIfAbsent(sessionId, ignored -> new AtomicInteger(0));
    while (true) {
      int cur = counter.get();
      if (cur >= limit) {
        return false;
      }
      if (counter.compareAndSet(cur, cur + 1)) {
        return true;
      }
    }
  }

  private static void decrementCount(
      ConcurrentHashMap<String, AtomicInteger> counts, String sessionId) {
    AtomicInteger counter = counts.get(sessionId);
    if (counter == null) {
      return;
    }
    int remaining = counter.decrementAndGet();
    if (remaining <= 0) {
      counts.remove(sessionId, counter);
    }
  }

  private ClaimShard claimShard(String key) {
    return claimShards[shardIndex(key)];
  }

  private ReplayShard replayShard(String key) {
    return replayShards[shardIndex(key)];
  }

  private static int shardIndex(String key) {
    int h = key.hashCode();
    return (h ^ (h >>> 16)) & (SHARD_COUNT - 1);
  }

  private static boolean isExpired(ClaimRecord record, long nowMs) {
    return nowMs - record.claimedAtMs() > CLAIM_TTL_MS;
  }
}

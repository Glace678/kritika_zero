// 【模块职责】按 Database 隔离维护账号级风控计分器，跨越离房、切图、切角与断线延续风险累计。
// 【上游入口与下游输出】StageProjectileContact 查询并复用 FairPlayEnforcementEngine，无数据库写入。
// 【线程模型与不变量】WeakHashMap 按数据库隔离，桶内以访问顺序 LRU 与空闲超时有界淘汰。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持按库隔离与容量上限，改后运行 FairPlayValidatorRegression 与 LiveGmAndBanRegression。

package org.jfzr.fairplay;

import java.util.*;
import org.jfzr.data.Database;

/**
 * Process-local, Database-scoped registry of account-level FairPlayEnforcementEngine instances.
 */
public final class FairPlayRiskRegistry {
  static final int DEFAULT_MAX_ENTRIES = 10_000;
  static final long DEFAULT_IDLE_TTL_MS = 60L * 60L * 1000L;

  private static final class Entry {
    final FairPlayEnforcementEngine engine;
    long lastActiveMs;

    Entry(FairPlayEnforcementEngine engine, long lastActiveMs) {
      this.engine = engine;
      this.lastActiveMs = lastActiveMs;
    }
  }

  private static final class Bucket {
    final LinkedHashMap<String, Entry> entries = new LinkedHashMap<>(64, 0.75f, true);
  }

  private static final Map<Database, Bucket> TABLE = new WeakHashMap<>();

  private FairPlayRiskRegistry() {}

  public static String identityKey(String account, long characterId) {
    if (account != null && !account.isBlank()) {
      return account.trim().toLowerCase(Locale.ROOT);
    }
    if (characterId > 0) {
      return "char:" + characterId;
    }
    throw new IllegalArgumentException("identity");
  }

  public static FairPlayEnforcementEngine engineFor(
      Database db,
      String account,
      long characterId,
      FairPlayEnforcementEngine.Policy policy) {
    return engineFor(
        db,
        account,
        characterId,
        policy,
        System.currentTimeMillis(),
        DEFAULT_MAX_ENTRIES,
        DEFAULT_IDLE_TTL_MS);
  }

  static FairPlayEnforcementEngine engineFor(
      Database db,
      String account,
      long characterId,
      FairPlayEnforcementEngine.Policy policy,
      long nowMs,
      int maxEntries,
      long idleTtlMs) {
    Objects.requireNonNull(db, "db");
    Objects.requireNonNull(policy, "policy");
    if (maxEntries <= 0 || idleTtlMs <= 0) {
      throw new IllegalArgumentException("bounds");
    }
    String key = identityKey(account, characterId);
    Bucket bucket = bucketFor(db);
    synchronized (bucket) {
      Entry existing = bucket.entries.get(key);
      if (existing != null) {
        if (nowMs - existing.lastActiveMs <= idleTtlMs) {
          existing.lastActiveMs = Math.max(existing.lastActiveMs, nowMs);
          existing.engine.configure(policy);
          return existing.engine;
        }
        bucket.entries.remove(key);
      }
      evictExpiredAndOverflow(bucket, nowMs, maxEntries, idleTtlMs);
      FairPlayEnforcementEngine created = new FairPlayEnforcementEngine(policy);
      bucket.entries.put(key, new Entry(created, nowMs));
      return created;
    }
  }

  public static int size(Database db) {
    Objects.requireNonNull(db, "db");
    Bucket bucket;
    synchronized (TABLE) {
      bucket = TABLE.get(db);
    }
    if (bucket == null) {
      return 0;
    }
    synchronized (bucket) {
      return bucket.entries.size();
    }
  }

  private static Bucket bucketFor(Database db) {
    synchronized (TABLE) {
      return TABLE.computeIfAbsent(db, unused -> new Bucket());
    }
  }

  private static void evictExpiredAndOverflow(
      Bucket bucket, long nowMs, int maxEntries, long idleTtlMs) {
    evictExpired(bucket, nowMs, idleTtlMs);
    if (bucket.entries.size() < maxEntries) {
      return;
    }
    evictLowRisk(bucket, nowMs, maxEntries, true);
    if (bucket.entries.size() < maxEntries) {
      return;
    }
    evictLowRisk(bucket, nowMs, maxEntries, false);
    if (bucket.entries.size() < maxEntries) {
      return;
    }
    evictLowestScore(bucket, nowMs, maxEntries);
  }

  private static void evictExpired(Bucket bucket, long nowMs, long idleTtlMs) {
    var iterator = bucket.entries.entrySet().iterator();
    while (iterator.hasNext()) {
      Entry eldest = iterator.next().getValue();
      if (nowMs - eldest.lastActiveMs > idleTtlMs) {
        iterator.remove();
      } else {
        break;
      }
    }
  }

  private static void evictLowRisk(
      Bucket bucket, long nowMs, int maxEntries, boolean zeroScoreOnly) {
    var iterator = bucket.entries.entrySet().iterator();
    while (iterator.hasNext() && bucket.entries.size() >= maxEntries) {
      Entry candidate = iterator.next().getValue();
      if (candidate.engine.hasActiveViolations(nowMs)) {
        continue;
      }
      if (!zeroScoreOnly || candidate.engine.currentScoreSnapshot(nowMs) <= 0.0) {
        iterator.remove();
      }
    }
  }

  private static void evictLowestScore(Bucket bucket, long nowMs, int maxEntries) {
    while (bucket.entries.size() >= maxEntries && !bucket.entries.isEmpty()) {
      String victimKey = null;
      double lowestScore = Double.POSITIVE_INFINITY;
      for (var item : bucket.entries.entrySet()) {
        double score = item.getValue().engine.currentScoreSnapshot(nowMs);
        if (victimKey == null || score < lowestScore) {
          victimKey = item.getKey();
          lowestScore = score;
        }
      }
      if (victimKey == null) {
        break;
      }
      bucket.entries.remove(victimKey);
    }
  }
}

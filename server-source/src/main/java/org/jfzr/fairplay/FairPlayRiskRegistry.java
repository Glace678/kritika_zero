// 【模块职责】按 Database 隔离维护账号级风控计分器，跨越离房、切图、切角与断线延续风险累计。
// 【上游入口与下游输出】StageProjectileContact 查询并复用 FairPlayEnforcementEngine，无数据库写入。
// 【线程模型与不变量】WeakHashMap 按数据库隔离，桶内以访问顺序 LRU 与空闲超时有界淘汰。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持按库隔离与容量上限，改后运行 FairPlayValidatorRegression 与 LiveGmAndBanRegression。

package org.jfzr.fairplay;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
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

  public static boolean reset(Database db, String account, long characterId) {
    if (db == null) {
      return false;
    }
    Bucket bucket = existingBucket(db);
    boolean removed = false;
    if (bucket != null) {
      synchronized (bucket) {
        if (account != null && !account.isBlank()) {
          removed |= bucket.entries.remove(account.trim().toLowerCase(Locale.ROOT)) != null;
        }
        if (characterId > 0) {
          removed |= bucket.entries.remove("char:" + characterId) != null;
        }
      }
    }
    boolean hasAccount = account != null && !account.isBlank();
    if (hasAccount || characterId > 0) {
      removed |= resetKey(db, identityKey(account, characterId));
    }
    return removed;
  }

  static boolean resetByTarget(Database db, String targetType, String targetValue) {
    if (db == null || targetType == null || targetValue == null) {
      return false;
    }
    String type = targetType.trim().toUpperCase(Locale.ROOT);
    String val = targetValue.trim();
    if (val.isEmpty()) {
      return false;
    }
    String key;
    if ("ACCOUNT".equals(type)) {
      key = val.toLowerCase(Locale.ROOT);
    } else if ("CHARACTER".equals(type)) {
      key = "char:" + val;
    } else {
      return false;
    }
    Bucket bucket = existingBucket(db);
    if (bucket == null) {
      return false;
    }
    synchronized (bucket) {
      return bucket.entries.remove(key) != null;
    }
  }

  static boolean resetTarget(Database db, String targetType, String targetValue) {
    if (db == null || targetType == null || targetValue == null) {
      return false;
    }
    String key = keyForTarget(targetType, targetValue);
    return key != null && resetKey(db, key);
  }

  static boolean resetTargetForConnection(
      Connection connection, String targetType, String targetValue) {
    if (connection == null || targetType == null || targetValue == null) {
      return false;
    }
    String key = keyForTarget(targetType, targetValue);
    if (key == null) {
      return false;
    }
    Path connPath = sqlitePath(connection);
    if (connPath == null) {
      return false;
    }
    List<Database> matched = new ArrayList<>();
    synchronized (TABLE) {
      for (Database db : TABLE.keySet()) {
        if (db != null && db.file() != null && connPath.equals(db.file().toAbsolutePath().normalize())) {
          matched.add(db);
        }
      }
    }
    boolean any = false;
    for (Database db : matched) {
      any |= resetKey(db, key);
    }
    return any;
  }

  private static boolean resetKey(Database db, String key) {
    Bucket bucket;
    synchronized (TABLE) {
      bucket = TABLE.get(db);
    }
    if (bucket == null) {
      return false;
    }
    Entry removed;
    synchronized (bucket) {
      removed = bucket.entries.remove(key);
    }
    if (removed != null) {
      removed.engine.reset();
      return true;
    }
    return false;
  }

  private static String keyForTarget(String targetType, String targetValue) {
    String type = targetType.trim().toUpperCase(Locale.ROOT);
    String value = targetValue.trim();
    if ("ACCOUNT".equals(type) && !value.isEmpty()) {
      return value.toLowerCase(Locale.ROOT);
    }
    if ("CHARACTER".equals(type) && !value.isEmpty()) {
      try {
        long charId = Long.parseLong(value);
        return charId > 0 ? "char:" + charId : null;
      } catch (NumberFormatException ignored) {
        return null;
      }
    }
    return null;
  }

  private static Path sqlitePath(Connection connection) {
    try {
      String url = connection.getMetaData().getURL();
      if (url == null || !url.startsWith("jdbc:sqlite:")) {
        return null;
      }
      String raw = url.substring("jdbc:sqlite:".length());
      int queryIdx = raw.indexOf('?');
      if (queryIdx >= 0) {
        raw = raw.substring(0, queryIdx);
      }
      return raw.isEmpty() || ":memory:".equals(raw) ? null : Path.of(raw).toAbsolutePath().normalize();
    } catch (SQLException | IllegalArgumentException ignored) {
      return null;
    }
  }

  public static int size(Database db) {
    Objects.requireNonNull(db, "db");
    Bucket bucket = existingBucket(db);
    if (bucket == null) {
      return 0;
    }
    synchronized (bucket) {
      return bucket.entries.size();
    }
  }

  private static Bucket existingBucket(Database db) {
    synchronized (TABLE) {
      return TABLE.get(db);
    }
  }

  private static Bucket bucketFor(Database db) {
    FairPlayBanStore.registerDatabase(db);
    synchronized (TABLE) {
      return TABLE.computeIfAbsent(db, unused -> new Bucket());
    }
  }

  private static void evictExpiredAndOverflow(
      Bucket bucket, long nowMs, int maxEntries, long idleTtlMs) {
    var iterator = bucket.entries.entrySet().iterator();
    while (iterator.hasNext()) {
      Entry eldest = iterator.next().getValue();
      if (nowMs - eldest.lastActiveMs > idleTtlMs || bucket.entries.size() >= maxEntries) {
        iterator.remove();
      } else {
        break;
      }
    }
  }
}

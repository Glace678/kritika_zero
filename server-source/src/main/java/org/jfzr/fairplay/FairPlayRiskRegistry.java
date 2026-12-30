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

  public static boolean clearAccount(Database db, String account) {
    if (db == null || account == null || account.isBlank()) {
      return false;
    }
    return clearKey(db, account.trim().toLowerCase(Locale.ROOT));
  }

  public static boolean clearCharacter(Database db, long characterId) {
    if (db == null || characterId <= 0) {
      return false;
    }
    return clearKey(db, "char:" + characterId);
  }

  public static boolean clearTarget(Database db, String targetType, String targetValue) {
    if (db == null || targetType == null || targetValue == null || targetValue.isBlank()) {
      return false;
    }
    String type = targetType.trim().toUpperCase(Locale.ROOT);
    if ("ACCOUNT".equals(type)) {
      return clearAccount(db, targetValue);
    }
    if ("CHARACTER".equals(type)) {
      long characterId = parsePositiveLong(targetValue.trim());
      return characterId > 0 && clearCharacter(db, characterId);
    }
    return false;
  }

  static void clearForConnection(Connection connection, String targetType, String targetValue) {
    String key = keyForTarget(targetType, targetValue);
    if (connection == null || key == null) {
      return;
    }
    String url = connectionUrl(connection);
    if (url == null) {
      return;
    }
    List<Bucket> matched = matchingBuckets(url);
    for (Bucket bucket : matched) {
      clearKey(bucket, key);
    }
  }

  private static boolean clearKey(Database db, String key) {
    Bucket bucket = existingBucket(db);
    return bucket != null && clearKey(bucket, key);
  }

  private static boolean clearKey(Bucket bucket, String key) {
    Entry removed;
    synchronized (bucket) {
      removed = bucket.entries.remove(key);
    }
    if (removed == null) {
      return false;
    }
    removed.engine.reset();
    return true;
  }

  private static Bucket existingBucket(Database db) {
    synchronized (TABLE) {
      return TABLE.get(db);
    }
  }

  private static String keyForTarget(String targetType, String targetValue) {
    if (targetType == null || targetValue == null || targetValue.isBlank()) {
      return null;
    }
    String type = targetType.trim().toUpperCase(Locale.ROOT);
    if ("ACCOUNT".equals(type)) {
      return targetValue.trim().toLowerCase(Locale.ROOT);
    }
    if ("CHARACTER".equals(type)) {
      long characterId = parsePositiveLong(targetValue.trim());
      return characterId > 0 ? "char:" + characterId : null;
    }
    return null;
  }

  private static long parsePositiveLong(String text) {
    try {
      long value = Long.parseLong(text);
      return value > 0 ? value : -1L;
    } catch (NumberFormatException ignored) {
      return -1L;
    }
  }

  private static String connectionUrl(Connection connection) {
    try {
      var meta = connection.getMetaData();
      return meta == null ? null : meta.getURL();
    } catch (SQLException ignored) {
      return null;
    }
  }

  private static List<Bucket> matchingBuckets(String url) {
    List<Bucket> matched = new ArrayList<>();
    synchronized (TABLE) {
      for (var entry : TABLE.entrySet()) {
        Database db = entry.getKey();
        if (db != null && matchesUrl(db.file(), url)) {
          matched.add(entry.getValue());
        }
      }
    }
    return matched;
  }

  private static boolean matchesUrl(Path dbFile, String url) {
    if (dbFile == null || url == null) {
      return false;
    }
    String expected = "jdbc:sqlite:" + dbFile;
    if (expected.equals(url)) {
      return true;
    }
    String normalized = "jdbc:sqlite:" + dbFile.toAbsolutePath().normalize();
    return normalized.equals(url);
  }

  private static Bucket bucketFor(Database db) {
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

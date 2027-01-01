// 【模块职责】按 Database 隔离维护账号级风控计分器，支持 SQLite 快照持久化与高危优先淘汰，跨越离房、切图、切角、断线与重启延续风险累计。
// 【上游入口与下游输出】FairPlayReportBridge 与 StageProjectileContact 查询并复用 FairPlayEnforcementEngine；仅在违规或解封重置时同步写入 p9_fairplay_risk_state 表。
// 【线程模型与不变量】WeakHashMap 按数据库隔离，桶内按高危保护 + 低危优先 LRU 与空闲超时有界淘汰；Signal.OK 热路径零写库。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持按库隔离、自举建表（不改 Database/Migration）与容量上限，改后运行 L136RiskPersistenceAndBoundsTest、FairPlayValidatorRegression 与 LiveGmAndBanRegression。

package org.jfzr.fairplay;

import static org.jfzr.admin.AdminSupport.*;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;
import org.jfzr.data.Database;
import org.jfzr.feature.WriteTxn;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Process-local, Database-scoped registry of account-level FairPlayEnforcementEngine instances
 * backed by a self-bootstrapped SQLite risk snapshot table.
 */
public final class FairPlayRiskRegistry {
  private static final Logger log = LoggerFactory.getLogger(FairPlayRiskRegistry.class);
  static final int DEFAULT_MAX_ENTRIES = 10_000;
  static final long DEFAULT_IDLE_TTL_MS = 60L * 60L * 1000L;
  private static final int PERSISTED_KEY_CACHE_LIMIT = 100_000;
  private static final String TABLE_PRESENCE_SQL =
      "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='p9_fairplay_risk_state'";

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
    final Set<String> persistedKeys = new HashSet<>();
    boolean keysLoaded;
    boolean keysComplete;
  }

  private static final Map<Database, Bucket> TABLE = new WeakHashMap<>();
  private static final Object INIT_LOCK = new Object();
  private static final Set<Database> INITIALIZED = Collections.newSetFromMap(new WeakHashMap<>());
  private static final Set<Database> TABLE_PRESENT = Collections.newSetFromMap(new WeakHashMap<>());
  private static final Set<Database> LONG_COLUMN_PRESENT =
      Collections.newSetFromMap(new WeakHashMap<>());
  private static final Map<Database, Object> WRITE_LOCKS =
      Collections.synchronizedMap(new WeakHashMap<>());

  private FairPlayRiskRegistry() {}

  public static void ensureSchema(Connection connection) throws SQLException {
    update(
        connection,
        "CREATE TABLE IF NOT EXISTS p9_fairplay_risk_state("
            + "account_key TEXT PRIMARY KEY,"
            + "score REAL NOT NULL,"
            + "last_at_ms INTEGER NOT NULL,"
            + "violation_window_csv TEXT NOT NULL,"
            + "long_window_csv TEXT NOT NULL DEFAULT '',"
            + "updated_at INTEGER NOT NULL)");
    if (!hasLongWindowColumn(null, connection)) {
      update(
          connection,
          "ALTER TABLE p9_fairplay_risk_state ADD COLUMN long_window_csv TEXT NOT NULL DEFAULT ''");
    }
  }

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
      restoreFromStoreIfPresent(db, bucket, key, created);
      bucket.entries.put(key, new Entry(created, nowMs));
      return created;
    }
  }

  public static boolean reset(Database db, String account, long characterId) {
    if (db == null) {
      return false;
    }
    String key = identityKey(account, characterId);
    Bucket bucket = existingBucket(db);
    boolean removed = false;
    if (bucket != null) {
      synchronized (bucket) {
        if (account != null && !account.isBlank()) {
          Entry acc = bucket.entries.remove(account.trim().toLowerCase(Locale.ROOT));
          if (acc != null) {
            acc.engine.resetState();
            removed = true;
          }
        }
        if (characterId > 0) {
          Entry ch = bucket.entries.remove("char:" + characterId);
          if (ch != null) {
            ch.engine.resetState();
            removed = true;
          }
        }
        bucket.persistedKeys.remove(key);
      }
    }
    if ((account != null && !account.isBlank()) || characterId > 0) {
      removed |= resetKey(db, key);
    }
    return removed;
  }

  private static void deletePersistedRisk(Database db, String key) {
    try {
      deletePersistedRiskOnConnection(db, null, key);
    } catch (SQLException failure) {
      log.warn("[FairPlay] 重置账号风险快照失败 key={}: {}", key, failure.getMessage());
    }
  }

  static void deletePersistedRiskOnConnection(Database db, Connection connection, String key)
      throws SQLException {
    if (db != null && db.isReadOnlySnapshot()) {
      return;
    }
    if (connection != null) {
      if (!hasRiskTable(db, connection)) {
        return;
      }
      update(connection, "DELETE FROM p9_fairplay_risk_state WHERE account_key=?", key);
      return;
    }
    if (db != null) {
      synchronized (writeLock(db)) {
        try (Connection standalone = db.open()) {
          if (!hasRiskTable(db, standalone)) {
            return;
          }
          try (WriteTxn txn = WriteTxn.withFiveSecondWait(standalone)) {
            update(standalone, "DELETE FROM p9_fairplay_risk_state WHERE account_key=?", key);
            txn.commit();
          }
        }
      }
    }
  }

  static boolean resetTargetInTxn(
      Database db, Connection connection, String targetType, String targetValue)
      throws SQLException {
    if (targetType == null || targetValue == null) {
      return false;
    }
    String key = keyForTarget(targetType, targetValue);
    if (key == null) {
      return false;
    }
    deletePersistedRiskOnConnection(db, connection, key);
    if (db != null) {
      return clearBucketKey(db, key);
    }
    if (connection == null) {
      return false;
    }
    Path connPath = sqlitePath(connection);
    if (connPath == null) {
      return false;
    }
    List<Database> matched = new ArrayList<>();
    synchronized (TABLE) {
      for (Database candidate : TABLE.keySet()) {
        if (candidate != null
            && candidate.file() != null
            && connPath.equals(candidate.file().toAbsolutePath().normalize())) {
          matched.add(candidate);
        }
      }
    }
    boolean any = false;
    for (Database candidate : matched) {
      any |= clearBucketKey(candidate, key);
    }
    return any;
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
    if (db == null || key == null) {
      return false;
    }
    deletePersistedRisk(db, key);
    return clearBucketKey(db, key);
  }

  private static boolean clearBucketKey(Database db, String key) {
    Bucket bucket = existingBucket(db);
    if (bucket == null) {
      return false;
    }
    Entry removed;
    synchronized (bucket) {
      removed = bucket.entries.remove(key);
      bucket.persistedKeys.remove(key);
    }
    if (removed != null) {
      removed.engine.reset();
      return true;
    }
    return false;
  }

  public static void persist(
      Database db, String account, long owner, FairPlayEnforcementEngine engine) {
    if (db == null || engine == null || db.isReadOnlySnapshot()) {
      return;
    }
    FairPlayEnforcementEngine.RiskSnapshot snap = engine.snapshot();
    if (snap.score() <= 0.0
        && snap.violationTimestamps().isEmpty()
        && snap.longViolations().isEmpty()) {
      return;
    }
    String key = identityKey(account, owner);
    String csv = encodeWindowCsv(snap.violationTimestamps());
    String longCsv = encodeLongWindowCsv(snap.longViolations());
    long updatedAt = System.currentTimeMillis();
    try {
      synchronized (writeLock(db)) {
        initOnce(db);
        try (Connection connection = db.open();
            WriteTxn txn = WriteTxn.withFiveSecondWait(connection)) {
          update(
              connection,
              "INSERT INTO p9_fairplay_risk_state"
                  + "(account_key,score,last_at_ms,violation_window_csv,long_window_csv,updated_at) "
                  + "VALUES(?,?,?,?,?,?) "
                  + "ON CONFLICT(account_key) DO UPDATE SET "
                  + "score=excluded.score,"
                  + "last_at_ms=excluded.last_at_ms,"
                  + "violation_window_csv=excluded.violation_window_csv,"
                  + "long_window_csv=excluded.long_window_csv,"
                  + "updated_at=excluded.updated_at",
              key,
              snap.score(),
              snap.at(),
              csv,
              longCsv,
              updatedAt);
          txn.commit();
        }
      }
      Bucket bucket = bucketFor(db);
      synchronized (bucket) {
        if (bucket.keysLoaded && bucket.keysComplete) {
          bucket.persistedKeys.add(key);
        }
      }
    } catch (SQLException failure) {
      log.warn("[FairPlay] 持久化账号风险快照失败 key={}: {}", key, failure.getMessage());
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

  private static Object writeLock(Database db) {
    return WRITE_LOCKS.computeIfAbsent(db, unused -> new Object());
  }

  private static void initOnce(Database db) throws SQLException {
    synchronized (INIT_LOCK) {
      if (INITIALIZED.contains(db)) {
        return;
      }
      try (Connection connection = db.open()) {
        ensureSchema(connection);
      }
      INITIALIZED.add(db);
      TABLE_PRESENT.add(db);
      LONG_COLUMN_PRESENT.add(db);
    }
  }

  private static boolean hasRiskTable(Database db, Connection connection) throws SQLException {
    if (db != null) {
      synchronized (INIT_LOCK) {
        if (TABLE_PRESENT.contains(db)) {
          return true;
        }
      }
    }
    if (scalar(connection, TABLE_PRESENCE_SQL) == 0) {
      return false;
    }
    if (db != null) {
      synchronized (INIT_LOCK) {
        TABLE_PRESENT.add(db);
      }
    }
    return true;
  }

  private static boolean hasLongWindowColumn(Database db, Connection connection)
      throws SQLException {
    if (db != null) {
      synchronized (INIT_LOCK) {
        if (LONG_COLUMN_PRESENT.contains(db)) {
          return true;
        }
      }
    }
    for (Map<String, Object> col : rows(connection, "PRAGMA table_info(p9_fairplay_risk_state)")) {
      if ("long_window_csv".equalsIgnoreCase(Objects.toString(col.get("name"), ""))) {
        if (db != null) {
          synchronized (INIT_LOCK) {
            LONG_COLUMN_PRESENT.add(db);
          }
        }
        return true;
      }
    }
    return false;
  }

  private static void restoreFromStoreIfPresent(
      Database db, Bucket bucket, String key, FairPlayEnforcementEngine engine) {
    if (bucket.keysLoaded && bucket.keysComplete && !bucket.persistedKeys.contains(key)) {
      return;
    }
    try (Connection connection = db.open()) {
      if (!hasRiskTable(db, connection)) {
        bucket.keysLoaded = true;
        bucket.keysComplete = true;
        return;
      }
      if (!bucket.keysLoaded) {
        loadPersistedKeyIndex(bucket, connection);
        if (bucket.keysComplete && !bucket.persistedKeys.contains(key)) {
          return;
        }
      }
      boolean withLongCol = hasLongWindowColumn(db, connection);
      String selectSql =
          withLongCol
              ? "SELECT score,last_at_ms,violation_window_csv,long_window_csv FROM p9_fairplay_risk_state WHERE account_key=? LIMIT 1"
              : "SELECT score,last_at_ms,violation_window_csv FROM p9_fairplay_risk_state WHERE account_key=? LIMIT 1";
      List<Map<String, Object>> hit = rows(connection, selectSql, key);
      if (hit.isEmpty()) {
        return;
      }
      Map<String, Object> row = hit.getFirst();
      double score = ((Number) row.get("score")).doubleValue();
      long lastAtMs = ((Number) row.get("last_at_ms")).longValue();
      String csv = Objects.toString(row.get("violation_window_csv"), "");
      if (withLongCol) {
        String longCsv = Objects.toString(row.get("long_window_csv"), "");
        engine.restore(lastAtMs, score, decodeWindowCsv(csv), decodeLongWindowCsv(longCsv));
      } else {
        engine.restore(lastAtMs, score, decodeWindowCsv(csv));
      }
    } catch (Exception failure) {
      log.warn("[FairPlay] 恢复账号风险快照失败 key={}: {}", key, failure.getMessage());
    }
  }

  private static void loadPersistedKeyIndex(Bucket bucket, Connection connection)
      throws SQLException {
    List<Map<String, Object>> keyRows =
        rows(
            connection,
            "SELECT account_key FROM p9_fairplay_risk_state LIMIT ?",
            PERSISTED_KEY_CACHE_LIMIT + 1);
    bucket.persistedKeys.clear();
    if (keyRows.size() <= PERSISTED_KEY_CACHE_LIMIT) {
      for (Map<String, Object> row : keyRows) {
        Object rawKey = row.get("account_key");
        if (rawKey != null) {
          bucket.persistedKeys.add(rawKey.toString());
        }
      }
      bucket.keysComplete = true;
    } else {
      bucket.keysComplete = false;
    }
    bucket.keysLoaded = true;
  }

  private static String encodeWindowCsv(List<Long> timestamps) {
    if (timestamps == null || timestamps.isEmpty()) {
      return "";
    }
    StringBuilder sb = new StringBuilder(timestamps.size() * 14);
    for (int i = 0; i < timestamps.size(); i++) {
      if (i > 0) {
        sb.append(',');
      }
      sb.append(timestamps.get(i));
    }
    return sb.toString();
  }

  private static List<Long> decodeWindowCsv(String csv) {
    if (csv == null || csv.isBlank()) {
      return List.of();
    }
    String[] parts = csv.split(",");
    List<Long> parsed = new ArrayList<>(parts.length);
    for (String part : parts) {
      String trimmed = part.trim();
      if (trimmed.isEmpty()) {
        continue;
      }
      try {
        parsed.add(Long.parseLong(trimmed));
      } catch (NumberFormatException ignored) {
        log.debug("[FairPlay] 跳过非法违规窗口时间戳片段: {}", trimmed);
      }
    }
    return parsed;
  }

  private static String encodeLongWindowCsv(
      List<FairPlayEnforcementEngine.WeightedViolation> entries) {
    if (entries == null || entries.isEmpty()) {
      return "";
    }
    StringBuilder sb = new StringBuilder(entries.size() * 20);
    for (FairPlayEnforcementEngine.WeightedViolation entry : entries) {
      if (entry == null || !Double.isFinite(entry.weight()) || entry.weight() <= 0.0) {
        continue;
      }
      if (!sb.isEmpty()) {
        sb.append(',');
      }
      sb.append(entry.atMs()).append(':').append(entry.weight());
    }
    return sb.toString();
  }

  private static List<FairPlayEnforcementEngine.WeightedViolation> decodeLongWindowCsv(String csv) {
    if (csv == null || csv.isBlank()) {
      return List.of();
    }
    String[] parts = csv.split(",");
    List<FairPlayEnforcementEngine.WeightedViolation> parsed = new ArrayList<>(parts.length);
    for (String part : parts) {
      String trimmed = part.trim();
      if (trimmed.isEmpty()) {
        continue;
      }
      int sep = trimmed.indexOf(':');
      if (sep <= 0 || sep >= trimmed.length() - 1) {
        log.debug("[FairPlay] 跳过非法长窗违规片段: {}", trimmed);
        continue;
      }
      try {
        long atMs = Long.parseLong(trimmed.substring(0, sep).trim());
        double weight = Double.parseDouble(trimmed.substring(sep + 1).trim());
        if (atMs >= 0L && Double.isFinite(weight) && weight > 0.0) {
          parsed.add(new FairPlayEnforcementEngine.WeightedViolation(atMs, weight));
        } else {
          log.debug("[FairPlay] 跳过无效长窗违规数值: {}", trimmed);
        }
      } catch (NumberFormatException ignored) {
        log.debug("[FairPlay] 跳过非法长窗违规片段: {}", trimmed);
      }
    }
    return parsed;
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

  private static String selectOverflowVictim(Bucket bucket, long nowMs) {
    String victimKey = null;
    double lowestScore = Double.POSITIVE_INFINITY;
    for (var item : bucket.entries.entrySet()) {
      FairPlayEnforcementEngine engine = item.getValue().engine;
      if (!engine.hasActiveRisk(nowMs)) {
        return item.getKey();
      }
      double riskScore = engine.currentRiskScore(nowMs);
      if (riskScore < lowestScore) {
        lowestScore = riskScore;
        victimKey = item.getKey();
      }
    }
    return victimKey;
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

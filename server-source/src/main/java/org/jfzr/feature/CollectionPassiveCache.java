// 【模块职责】维护账号级被动属性汇总缓存与版本一致性校验，支持精准失效与自动刷新。
// 【上下游】由 CollectionPassiveService 读写，由卡片/图鉴写路径在事务提交后调用失效接口。
// 【线程模型与不变量】线程安全 ConcurrentHashMap；命中必须同时匹配账号级显式失效纪元与库内图鉴/卡组摘要确定性指纹。
// 【安全修改指南（供人类与轻量 AI 阅读）】禁止跳过版本指纹直接返回旧缓存；改写后运行 LoopG07CollectionSoulRegression。
package org.jfzr.feature;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class CollectionPassiveCache {
  private static final Logger log = LoggerFactory.getLogger(CollectionPassiveCache.class);
  private static final long FNV_OFFSET_BASIS = 0xcbf29ce484222325L;
  private static final long FNV_PRIME = 0x100000001b3L;

  private record CacheKey(Path dbFile, Path resourceRoot, long accountId) {}

  private record StateVersion(
      long accountEpoch,
      long collectionCount,
      long collectionMaxRowid,
      long collectionHash,
      long deckStatCount,
      long deckStatHash) {}

  private record CachedBonuses(StateVersion version, Map<String, Double> bonuses) {}

  private static final Map<CacheKey, CachedBonuses> CACHE = new ConcurrentHashMap<>();
  private static final Map<Long, AtomicLong> ACCOUNT_EPOCHS = new ConcurrentHashMap<>();
  private static final AtomicLong HITS = new AtomicLong();
  private static final AtomicLong MISSES = new AtomicLong();

  private CollectionPassiveCache() {}

  static void invalidateAccount(long accountId) {
    if (accountId <= 0) {
      return;
    }
    ACCOUNT_EPOCHS.computeIfAbsent(accountId, ignored -> new AtomicLong()).incrementAndGet();
    CACHE.keySet().removeIf(key -> key.accountId() == accountId);
  }

  static void invalidateForCharacter(Connection connection, long characterId) throws SQLException {
    if (connection == null || characterId <= 0) {
      return;
    }
    long accountId = resolveAccountId(connection, characterId);
    if (accountId > 0) {
      invalidateAccount(accountId);
    }
  }

  static void invalidateAll() {
    CACHE.clear();
    for (AtomicLong epoch : ACCOUNT_EPOCHS.values()) {
      epoch.incrementAndGet();
    }
  }

  static long hits() {
    return HITS.get();
  }

  static long misses() {
    return MISSES.get();
  }

  private static final class ReadSnapshot implements AutoCloseable {
    private final Connection connection;
    private boolean active;

    ReadSnapshot(Connection connection, boolean allowSnapshot) throws SQLException {
      this.connection = connection;
      if (allowSnapshot && connection.getAutoCommit()) {
        executeSql(connection, "BEGIN DEFERRED");
        this.active = true;
      }
    }

    @Override
    public void close() throws SQLException {
      if (active) {
        active = false;
        executeSql(connection, "ROLLBACK");
      }
    }
  }

  static Map<String, Double> resolveBonuses(Database db, String resourceRoot, long characterId) {
    if (resourceRoot == null || resourceRoot.isBlank()) {
      return Map.of();
    }
    Path dbFile = db.file().toAbsolutePath().normalize();
    Path rootPath = Path.of(resourceRoot).toAbsolutePath().normalize();
    try (Connection connection = db.open()) {
      return resolveBonusesOnConnection(
          connection, dbFile, rootPath, resourceRoot, characterId, !db.isReadOnlySnapshot());
    } catch (SQLException ex) {
      log.error(
          "[collection-cache] failed resolving passive bonuses for character={}: {}",
          characterId,
          ex.getMessage(),
          ex);
      throw new IllegalStateException(
          "Resolve collection passive bonuses failed for character: " + characterId, ex);
    }
  }

  static Map<String, Double> resolveBonusesOnConnection(
      Connection connection,
      Path dbFile,
      Path rootPath,
      String resourceRoot,
      long characterId,
      boolean allowReadSnapshot)
      throws SQLException {
    try (ReadSnapshot ignored = new ReadSnapshot(connection, allowReadSnapshot)) {
      return resolveInCurrentSnapshot(connection, dbFile, rootPath, resourceRoot, characterId);
    }
  }

  private static Map<String, Double> resolveInCurrentSnapshot(
      Connection connection,
      Path dbFile,
      Path rootPath,
      String resourceRoot,
      long characterId)
      throws SQLException {
    long accountId = resolveAccountId(connection, characterId);
    if (accountId <= 0) {
      return Map.of();
    }
    StateVersion version = readVersion(connection, accountId);
    CacheKey key = new CacheKey(dbFile, rootPath, accountId);
    CachedBonuses cached = CACHE.get(key);
    if (cached != null && cached.version().equals(version)) {
      HITS.incrementAndGet();
      return cached.bonuses();
    }
    MISSES.incrementAndGet();
    Map<String, Double> computed = computeBonuses(connection, resourceRoot, accountId);
    CACHE.put(key, new CachedBonuses(version, computed));
    return computed;
  }

  private static void executeSql(Connection connection, String sql) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(sql);
    }
  }

  private static Map<String, Double> computeBonuses(
      Connection connection, String resourceRoot, long accountId) throws SQLException {
    List<String> unlocked = readUnlockedKeys(connection, accountId);
    Map<String, Double> totals =
        new HashMap<>(CollectionPassiveService.bonusesForKeys(resourceRoot, unlocked));
    mergeCardDeckStaticStats(connection, accountId, totals);
    return Map.copyOf(totals);
  }

  private static long resolveAccountId(Connection connection, long characterId)
      throws SQLException {
    if (!CardDeckSupport.tableExists(connection, "game_character")) {
      return 0L;
    }
    try (PreparedStatement ps =
        connection.prepareStatement("SELECT account_id FROM game_character WHERE id=?")) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static StateVersion readVersion(Connection connection, long accountId)
      throws SQLException {
    AtomicLong epochRef = ACCOUNT_EPOCHS.get(accountId);
    long epoch = epochRef == null ? 0L : epochRef.get();
    long[] colSig = readCollectionSignature(connection, accountId);
    long[] deckSig = readDeckSummarySignature(connection, accountId);
    return new StateVersion(epoch, colSig[0], colSig[1], colSig[2], deckSig[0], deckSig[1]);
  }

  private static long[] readCollectionSignature(Connection connection, long accountId)
      throws SQLException {
    if (!CardDeckSupport.tableExists(connection, "p4_account_collection")) {
      return new long[] {0L, 0L, FNV_OFFSET_BASIS};
    }
    long count = 0L;
    long maxRowid = 0L;
    long hash = FNV_OFFSET_BASIS;
    try (PreparedStatement ps =
        connection.prepareStatement(
            "SELECT rowid, category, collection_id FROM p4_account_collection"
                + " WHERE account_id=? ORDER BY category, collection_id")) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          count++;
          maxRowid = Math.max(maxRowid, rs.getLong(1));
          hash = fnvMixString(hash, rs.getString(2));
          hash = fnvMixString(hash, rs.getString(3));
        }
      }
    }
    return new long[] {count, maxRowid, hash};
  }

  private static long[] readDeckSummarySignature(Connection connection, long accountId)
      throws SQLException {
    if (!CardDeckSupport.tableExists(connection, "p9_card_deck_summary")) {
      return new long[] {0L, FNV_OFFSET_BASIS};
    }
    long count = 0L;
    long hash = FNV_OFFSET_BASIS;
    try (PreparedStatement ps =
        connection.prepareStatement(
            "SELECT stat_key, stat_value FROM p9_card_deck_summary"
                + " WHERE account_id=? AND is_static_stat=1 ORDER BY stat_key")) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          count++;
          double value = rs.getDouble(2);
          double normalized = value == 0.0 ? 0.0 : value;
          hash = fnvMixString(hash, rs.getString(1));
          hash = fnvMixLong(hash, Double.doubleToLongBits(normalized));
        }
      }
    }
    return new long[] {count, hash};
  }

  private static long fnvMixLong(long hash, long value) {
    for (int shift = 0; shift < 64; shift += 8) {
      hash ^= (value >>> shift) & 0xffL;
      hash *= FNV_PRIME;
    }
    return hash;
  }

  private static long fnvMixString(long hash, String text) {
    if (text == null) {
      return fnvMixLong(hash, -1L);
    }
    hash = fnvMixLong(hash, text.length());
    for (int i = 0; i < text.length(); i++) {
      char ch = text.charAt(i);
      hash ^= ch & 0xffL;
      hash *= FNV_PRIME;
      hash ^= (ch >>> 8) & 0xffL;
      hash *= FNV_PRIME;
    }
    return hash;
  }

  private static List<String> readUnlockedKeys(Connection connection, long accountId)
      throws SQLException {
    if (!CardDeckSupport.tableExists(connection, "p4_account_collection")) {
      return List.of();
    }
    List<String> out = new ArrayList<>();
    try (PreparedStatement ps =
        connection.prepareStatement(
            "SELECT category, collection_id FROM p4_account_collection"
                + " WHERE account_id=? ORDER BY category, collection_id")) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(rs.getString(1) + ":" + rs.getString(2));
        }
      }
    }
    return out;
  }

  private static void mergeCardDeckStaticStats(
      Connection connection, long accountId, Map<String, Double> totals) throws SQLException {
    if (!CardDeckSupport.tableExists(connection, "p9_card_deck_summary")) {
      return;
    }
    try (PreparedStatement ps =
        connection.prepareStatement(
            "SELECT stat_key, stat_value FROM p9_card_deck_summary"
                + " WHERE account_id=? AND is_static_stat=1")) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String statKey = rs.getString(1);
          double amount = rs.getDouble(2);
          if (Double.isFinite(amount) && amount != 0.0) {
            totals.merge(statKey, amount, CollectionPassiveCache::finiteSum);
          }
        }
      }
    }
  }

  private static double finiteSum(double current, double next) {
    double sum = current + next;
    if (!Double.isFinite(sum)) {
      throw new IllegalArgumentException("Collection total exceeds finite range");
    }
    return sum;
  }
}

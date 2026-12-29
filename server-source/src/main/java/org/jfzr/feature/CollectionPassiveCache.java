// 【模块职责】维护账号级被动属性汇总缓存与版本一致性校验，支持精准失效与自动刷新。
// 【上下游】由 CollectionPassiveService 读写，由卡片/图鉴写路径在事务提交后调用失效接口。
// 【线程模型与不变量】线程安全 ConcurrentHashMap；命中必须同时匹配显式失效纪元与库内行数/修订/卡组摘要指纹。
// 【安全修改指南（供人类与轻量 AI 阅读）】禁止跳过版本指纹直接返回旧缓存；改写后运行 LoopG07CollectionSoulRegression。
package org.jfzr.feature;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;

final class CollectionPassiveCache {
  private record CacheKey(Path dbFile, Path resourceRoot, long accountId) {}

  private record StateVersion(
      long accountEpoch,
      long collectionCount,
      long collectionMaxRowid,
      long statusRevision,
      long deckStatCount,
      long deckStatBits) {}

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

  static Map<String, Double> resolveBonuses(Database db, String resourceRoot, long characterId) {
    if (resourceRoot == null || resourceRoot.isBlank()) {
      return Map.of();
    }
    Path dbFile = db.file().toAbsolutePath().normalize();
    Path rootPath = Path.of(resourceRoot).toAbsolutePath().normalize();
    try (Connection connection = db.open()) {
      long accountId = resolveAccountId(connection, characterId);
      if (accountId <= 0) {
        return Map.of();
      }
      StateVersion version = readVersion(connection, accountId, characterId);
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
    } catch (SQLException ex) {
      return Map.of();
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

  private static StateVersion readVersion(
      Connection connection, long accountId, long characterId) throws SQLException {
    AtomicLong epochRef = ACCOUNT_EPOCHS.get(accountId);
    long epoch = epochRef == null ? 0L : epochRef.get();
    long colCount = 0L;
    long colMaxRowid = 0L;
    if (CardDeckSupport.tableExists(connection, "p4_account_collection")) {
      try (PreparedStatement ps =
          connection.prepareStatement(
              "SELECT count(*), coalesce(max(rowid),0) FROM p4_account_collection"
                  + " WHERE account_id=?")) {
        ps.setLong(1, accountId);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) {
            colCount = rs.getLong(1);
            colMaxRowid = rs.getLong(2);
          }
        }
      }
    }
    long revision = readStatusRevision(connection, characterId);
    long[] deckSig = readDeckSummarySignature(connection, accountId);
    return new StateVersion(epoch, colCount, colMaxRowid, revision, deckSig[0], deckSig[1]);
  }

  private static long readStatusRevision(Connection connection, long characterId)
      throws SQLException {
    if (!CardDeckSupport.tableExists(connection, "p3_status_revision")) {
      return 0L;
    }
    try (PreparedStatement ps =
        connection.prepareStatement(
            "SELECT revision FROM p3_status_revision WHERE character_id=?")) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static long[] readDeckSummarySignature(Connection connection, long accountId)
      throws SQLException {
    if (!CardDeckSupport.tableExists(connection, "p9_card_deck_summary")) {
      return new long[] {0L, 0L};
    }
    try (PreparedStatement ps =
        connection.prepareStatement(
            "SELECT count(*), coalesce(sum(stat_value),0.0) FROM p9_card_deck_summary"
                + " WHERE account_id=? AND is_static_stat=1")) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          return new long[] {rs.getLong(1), Double.doubleToLongBits(rs.getDouble(2))};
        }
      }
    }
    return new long[] {0L, 0L};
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

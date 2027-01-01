// 【模块职责】维护 L011 灵魂石被动属性的版本化缓存与精准失效，杜绝强化/穿脱/切页后的脏读。
// 【上下游】由 L011SoulPassiveBonusEngine 读写，由 L011SoulEquipSetStore 及灵魂写路径在提交后触发失效。
// 【线程模型与不变量】同步有界 LRU 缓存 + 固定分桶/全局原子纪元；命中必须同时匹配库路径、角色、激活页、全局/桶纪元与库内确定性版本指纹。
// 【安全修改指南】严禁跳过 soulRowVersionHash 直接命中缓存；修改后运行 L011SoulEquipResonanceAndCombatPowerTest。
package org.jfzr.expansion.l011;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;
import org.jfzr.feature.CollectionPassiveService;

public final class L011SoulBonusCache {
  private static final long FNV_OFFSET_BASIS = 0xcbf29ce484222325L;
  private static final long FNV_PRIME = 0x100000001b3L;
  public static final int MAX_CACHE_ENTRIES = 8192;
  private static final int EPOCH_BUCKETS = 4096;
  private static final int EPOCH_BUCKET_MASK = EPOCH_BUCKETS - 1;

  public record VersionKey(long owner, int activePage, long soulRowVersionHash) {}

  private record OwnerSlot(Path dbFile, long owner) {}

  private record CachedEntry(VersionKey key, Map<String, Double> bonuses) {}

  @FunctionalInterface
  public interface BonusSupplier {
    Map<String, Double> compute(Connection connection, long owner, int activePage)
        throws SQLException;
  }

  private static final Object CACHE_LOCK = new Object();
  private static final LinkedHashMap<OwnerSlot, CachedEntry> CACHE =
      new LinkedHashMap<>(256, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<OwnerSlot, CachedEntry> eldest) {
          return size() > MAX_CACHE_ENTRIES;
        }
      };
  private static final AtomicLong GLOBAL_EPOCH = new AtomicLong();
  private static final AtomicLong[] OWNER_EPOCH_BUCKETS = initEpochBuckets();
  private static final AtomicLong HITS = new AtomicLong();
  private static final AtomicLong MISSES = new AtomicLong();

  private L011SoulBonusCache() {}

  private static AtomicLong[] initEpochBuckets() {
    AtomicLong[] buckets = new AtomicLong[EPOCH_BUCKETS];
    for (int i = 0; i < EPOCH_BUCKETS; i++) {
      buckets[i] = new AtomicLong();
    }
    return buckets;
  }

  private static int epochBucketIndex(long owner) {
    return Long.hashCode(owner) & EPOCH_BUCKET_MASK;
  }

  public static void invalidate(long owner) {
    if (owner <= 0) {
      return;
    }
    OWNER_EPOCH_BUCKETS[epochBucketIndex(owner)].incrementAndGet();
    synchronized (CACHE_LOCK) {
      CACHE.keySet().removeIf(slot -> slot.owner() == owner);
    }
  }

  public static void invalidateForCharacter(Database db, long owner) {
    invalidate(owner);
    if (db == null || owner <= 0) {
      return;
    }
    try (Connection connection = db.open()) {
      long accountId = resolveAccountId(connection, owner);
      if (accountId > 0) {
        CollectionPassiveService.invalidateAccount(accountId);
      }
    } catch (SQLException ex) {
      throw new IllegalStateException("Invalidate passive cache failed for owner=" + owner, ex);
    }
  }

  public static void invalidateAll() {
    GLOBAL_EPOCH.incrementAndGet();
    synchronized (CACHE_LOCK) {
      CACHE.clear();
    }
  }

  public static long hits() {
    return HITS.get();
  }

  public static long misses() {
    return MISSES.get();
  }

  public static int size() {
    synchronized (CACHE_LOCK) {
      return CACHE.size();
    }
  }

  public static Map<String, Double> getOrCompute(
      Database db, long owner, BonusSupplier supplier) {
    if (db == null || owner <= 0 || supplier == null) {
      return Map.of();
    }
    Path dbFile = db.file().toAbsolutePath().normalize();
    try (Connection connection = db.open()) {
      if (!tableExists(connection, "l011_soul_equip_slot")
          || !tableExists(connection, "p9_souls")) {
        return Map.of();
      }
      int activePage = readActivePage(connection, owner);
      long versionHash = computeSoulRowVersionHash(connection, owner, activePage);
      VersionKey versionKey = new VersionKey(owner, activePage, versionHash);
      OwnerSlot slot = new OwnerSlot(dbFile, owner);
      CachedEntry existing;
      synchronized (CACHE_LOCK) {
        existing = CACHE.get(slot);
      }
      if (existing != null && existing.key().equals(versionKey)) {
        HITS.incrementAndGet();
        return existing.bonuses();
      }
      MISSES.incrementAndGet();
      Map<String, Double> computed = Map.copyOf(supplier.compute(connection, owner, activePage));
      synchronized (CACHE_LOCK) {
        CACHE.put(slot, new CachedEntry(versionKey, computed));
      }
      return computed;
    } catch (SQLException ex) {
      throw new IllegalStateException("Resolve L011 soul bonuses failed for owner=" + owner, ex);
    }
  }

  static long computeSoulRowVersionHash(Connection connection, long owner, int activePage)
      throws SQLException {
    long globalEpoch = GLOBAL_EPOCH.get();
    long bucketEpoch = OWNER_EPOCH_BUCKETS[epochBucketIndex(owner)].get();
    long hash = FNV_OFFSET_BASIS;
    hash = fnvMixLong(hash, owner);
    hash = fnvMixLong(hash, activePage);
    hash = fnvMixLong(hash, globalEpoch);
    hash = fnvMixLong(hash, bucketEpoch);
    hash = mixActiveSlots(connection, owner, activePage, hash);
    hash = mixActiveOptions(connection, owner, activePage, hash);
    return hash;
  }

  private static long mixActiveSlots(
      Connection connection, long owner, int activePage, long seed) throws SQLException {
    long hash = seed;
    String sql =
        "SELECT sl.equip_slot, sl.oid, sl.series_key, s.kind, s.identified, s.equipped, s.lvl"
            + " FROM l011_soul_equip_slot sl"
            + " JOIN p9_souls s ON s.owner = sl.owner AND s.oid = sl.oid"
            + " WHERE sl.owner = ? AND sl.page_index = ?"
            + " ORDER BY sl.equip_slot ASC";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setInt(2, activePage);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          hash = fnvMixLong(hash, rs.getInt(1));
          hash = fnvMixLong(hash, rs.getLong(2));
          hash = fnvMixString(hash, rs.getString(3));
          hash = fnvMixString(hash, rs.getString(4));
          hash = fnvMixLong(hash, rs.getInt(5));
          hash = fnvMixLong(hash, rs.getInt(6));
          hash = fnvMixLong(hash, rs.getInt(7));
        }
      }
    }
    return hash;
  }

  private static long mixActiveOptions(
      Connection connection, long owner, int activePage, long seed) throws SQLException {
    if (!tableExists(connection, "l011_soul_options")) {
      return seed;
    }
    long hash = seed;
    String sql =
        "SELECT o.oid, o.option_index, o.stat_key, o.stat_value, o.active"
            + " FROM l011_soul_options o"
            + " JOIN l011_soul_equip_slot sl ON sl.owner = o.owner AND sl.oid = o.oid"
            + " WHERE o.owner = ? AND sl.page_index = ?"
            + " ORDER BY o.oid ASC, o.option_index ASC";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setInt(2, activePage);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          double raw = rs.getDouble(4);
          double normalized = raw == 0.0 ? 0.0 : raw;
          hash = fnvMixLong(hash, rs.getLong(1));
          hash = fnvMixLong(hash, rs.getInt(2));
          hash = fnvMixString(hash, rs.getString(3));
          hash = fnvMixLong(hash, Double.doubleToLongBits(normalized));
          hash = fnvMixLong(hash, rs.getInt(5));
        }
      }
    }
    return hash;
  }

  private static int readActivePage(Connection connection, long owner) throws SQLException {
    if (!tableExists(connection, "l011_soul_active_page")) {
      return 0;
    }
    try (PreparedStatement ps =
        connection.prepareStatement(
            "SELECT active_page FROM l011_soul_active_page WHERE owner=?")) {
      ps.setLong(1, owner);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static long resolveAccountId(Connection connection, long owner) throws SQLException {
    if (!tableExists(connection, "game_character")) {
      return 0L;
    }
    try (PreparedStatement ps =
        connection.prepareStatement("SELECT account_id FROM game_character WHERE id=?")) {
      ps.setLong(1, owner);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  static boolean tableExists(Connection connection, String tableName) throws SQLException {
    try (PreparedStatement ps =
        connection.prepareStatement(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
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
}

// 【模块职责】维护 L011 灵魂石被动属性的版本化缓存与精准失效，杜绝强化/穿脱/切页后的脏读与撕裂快照毒化。
// 【上下游】由 L011SoulPassiveBonusEngine 读写，由 L011SoulEquipSetStore 及灵魂写路径在提交后触发失效。
// 【线程模型与不变量】线程安全；单连接只读事务快照内完成版本采样与计算，按角色纪元原子条件回填，缓存与纪元表同步受上限保护。
// 【安全修改指南】严禁跳过 soulRowVersionHash 或绕过 ReadSnapshot/纪元校验回填；修改后运行 L011SoulBonusCacheSnapshotEpochTest。
package org.jfzr.expansion.l011;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import org.jfzr.data.Database;
import org.jfzr.feature.CollectionPassiveService;

public final class L011SoulBonusCache {
  public static final int MAX_CACHE_ENTRIES = 4096;
  private static final int LOCK_STRIPES = 64;
  private static final long FNV_OFFSET_BASIS = 0xcbf29ce484222325L;
  private static final long FNV_PRIME = 0x100000001b3L;

  public record VersionKey(long owner, int activePage, long soulRowVersionHash) {}

  private record OwnerSlot(Path dbFile, long owner) {}

  private record CachedEntry(VersionKey key, Map<String, Double> bonuses) {}

  private record EpochSnapshot(long globalEpoch, long ownerEpoch) {}

  @FunctionalInterface
  public interface BonusSupplier {
    Map<String, Double> compute(Connection connection, long owner, int activePage)
        throws SQLException;
  }

  static final class ReadSnapshot implements AutoCloseable {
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

  private static final Map<OwnerSlot, CachedEntry> CACHE = new ConcurrentHashMap<>();
  private static final Map<Long, AtomicLong> OWNER_EPOCHS = new ConcurrentHashMap<>();
  private static final AtomicLong GLOBAL_EPOCH = new AtomicLong();
  private static final ReentrantReadWriteLock EPOCH_LOCK = new ReentrantReadWriteLock();
  private static final Object[] OWNER_LOCKS = createOwnerLocks();
  private static final AtomicLong HITS = new AtomicLong();
  private static final AtomicLong MISSES = new AtomicLong();

  private L011SoulBonusCache() {}

  private static Object[] createOwnerLocks() {
    Object[] locks = new Object[LOCK_STRIPES];
    for (int i = 0; i < locks.length; i++) {
      locks[i] = new Object();
    }
    return locks;
  }

  private static Object ownerLock(long owner) {
    return OWNER_LOCKS[Long.hashCode(owner) & (LOCK_STRIPES - 1)];
  }

  public static void invalidate(long owner) {
    if (owner <= 0) {
      return;
    }
    EPOCH_LOCK.readLock().lock();
    try {
      synchronized (ownerLock(owner)) {
        OWNER_EPOCHS.computeIfAbsent(owner, ignored -> new AtomicLong()).incrementAndGet();
        CACHE.keySet().removeIf(slot -> slot.owner() == owner);
      }
    } finally {
      EPOCH_LOCK.readLock().unlock();
    }
    if (OWNER_EPOCHS.size() > MAX_CACHE_ENTRIES) {
      evictOverflow();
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
    EPOCH_LOCK.writeLock().lock();
    try {
      GLOBAL_EPOCH.incrementAndGet();
      CACHE.clear();
      OWNER_EPOCHS.clear();
    } finally {
      EPOCH_LOCK.writeLock().unlock();
    }
  }

  public static long hits() {
    return HITS.get();
  }

  public static long misses() {
    return MISSES.get();
  }

  public static int size() {
    return CACHE.size();
  }

  public static int epochSize() {
    return OWNER_EPOCHS.size();
  }

  public static Map<String, Double> getOrCompute(
      Database db, long owner, BonusSupplier supplier) {
    if (db == null || owner <= 0 || supplier == null) {
      return Map.of();
    }
    Path dbFile = db.file().toAbsolutePath().normalize();
    try (Connection connection = db.open()) {
      return getOrComputeOnConnection(
          connection, dbFile, owner, supplier, !db.isReadOnlySnapshot());
    } catch (SQLException ex) {
      throw new IllegalStateException("Resolve L011 soul bonuses failed for owner=" + owner, ex);
    }
  }

  static Map<String, Double> getOrComputeOnConnection(
      Connection connection,
      Path dbFile,
      long owner,
      BonusSupplier supplier,
      boolean allowReadSnapshot)
      throws SQLException {
    EpochSnapshot capturedEpoch = captureEpoch(owner);
    try (ReadSnapshot ignored = new ReadSnapshot(connection, allowReadSnapshot)) {
      if (!tableExists(connection, "l011_soul_equip_slot")
          || !tableExists(connection, "p9_souls")) {
        return Map.of();
      }
      int activePage = readActivePage(connection, owner);
      long versionHash =
          computeSoulRowVersionHash(connection, owner, activePage, capturedEpoch.ownerEpoch());
      VersionKey versionKey = new VersionKey(owner, activePage, versionHash);
      OwnerSlot slot = new OwnerSlot(dbFile, owner);
      CachedEntry existing = CACHE.get(slot);
      if (existing != null && existing.key().equals(versionKey)) {
        HITS.incrementAndGet();
        return existing.bonuses();
      }
      MISSES.incrementAndGet();
      Map<String, Double> raw = supplier.compute(connection, owner, activePage);
      Map<String, Double> computed = raw == null ? Map.of() : Map.copyOf(raw);
      putIfEpochMatches(slot, versionKey, computed, capturedEpoch);
      return computed;
    }
  }

  private static EpochSnapshot captureEpoch(long owner) {
    EPOCH_LOCK.readLock().lock();
    try {
      return new EpochSnapshot(GLOBAL_EPOCH.get(), currentOwnerEpoch(owner));
    } finally {
      EPOCH_LOCK.readLock().unlock();
    }
  }

  private static long currentOwnerEpoch(long owner) {
    AtomicLong epochRef = OWNER_EPOCHS.get(owner);
    return epochRef == null ? 0L : epochRef.get();
  }

  private static void putIfEpochMatches(
      OwnerSlot slot,
      VersionKey versionKey,
      Map<String, Double> computed,
      EpochSnapshot capturedEpoch) {
    boolean written = false;
    EPOCH_LOCK.readLock().lock();
    try {
      synchronized (ownerLock(slot.owner())) {
        if (GLOBAL_EPOCH.get() == capturedEpoch.globalEpoch()
            && currentOwnerEpoch(slot.owner()) == capturedEpoch.ownerEpoch()) {
          CACHE.put(slot, new CachedEntry(versionKey, computed));
          written = true;
        }
      }
    } finally {
      EPOCH_LOCK.readLock().unlock();
    }
    if (written && CACHE.size() > MAX_CACHE_ENTRIES) {
      evictOverflow();
    }
  }

  private static void evictOverflow() {
    EPOCH_LOCK.writeLock().lock();
    try {
      if (CACHE.size() <= MAX_CACHE_ENTRIES && OWNER_EPOCHS.size() <= MAX_CACHE_ENTRIES) {
        return;
      }
      Set<Long> evictedOwners = evictCacheExcessLocked();
      boolean removedEpoch = removeEvictedOwnerEpochsLocked(evictedOwners);
      if (trimEpochExcessLocked()) {
        removedEpoch = true;
      }
      if (removedEpoch) {
        GLOBAL_EPOCH.incrementAndGet();
      }
    } finally {
      EPOCH_LOCK.writeLock().unlock();
    }
  }

  private static Set<Long> evictCacheExcessLocked() {
    int excess = CACHE.size() - MAX_CACHE_ENTRIES;
    if (excess <= 0) {
      return Set.of();
    }
    Set<Long> evictedOwners = new HashSet<>();
    var it = CACHE.keySet().iterator();
    while (excess > 0 && it.hasNext()) {
      OwnerSlot victim = it.next();
      it.remove();
      evictedOwners.add(victim.owner());
      excess--;
    }
    return evictedOwners;
  }

  private static boolean removeEvictedOwnerEpochsLocked(Set<Long> evictedOwners) {
    if (evictedOwners.isEmpty()) {
      return false;
    }
    Set<Long> activeOwners = collectCachedOwnersLocked();
    boolean removed = false;
    for (Long ownerId : evictedOwners) {
      if (!activeOwners.contains(ownerId) && OWNER_EPOCHS.remove(ownerId) != null) {
        removed = true;
      }
    }
    return removed;
  }

  private static boolean trimEpochExcessLocked() {
    if (OWNER_EPOCHS.size() <= MAX_CACHE_ENTRIES) {
      return false;
    }
    Set<Long> activeOwners = collectCachedOwnersLocked();
    boolean removed = trimEpochsByPredicateLocked(activeOwners, true);
    if (OWNER_EPOCHS.size() > MAX_CACHE_ENTRIES) {
      removed |= trimEpochsByPredicateLocked(activeOwners, false);
    }
    return removed;
  }

  private static boolean trimEpochsByPredicateLocked(
      Set<Long> activeOwners, boolean skipActiveOwners) {
    boolean removed = false;
    var it = OWNER_EPOCHS.keySet().iterator();
    while (OWNER_EPOCHS.size() > MAX_CACHE_ENTRIES && it.hasNext()) {
      Long ownerId = it.next();
      if (!skipActiveOwners || !activeOwners.contains(ownerId)) {
        it.remove();
        removed = true;
      }
    }
    return removed;
  }

  private static Set<Long> collectCachedOwnersLocked() {
    Set<Long> activeOwners = new HashSet<>();
    for (OwnerSlot slot : CACHE.keySet()) {
      activeOwners.add(slot.owner());
    }
    return activeOwners;
  }

  private static void executeSql(Connection connection, String sql) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(sql);
    }
  }

  static long computeSoulRowVersionHash(Connection connection, long owner, int activePage)
      throws SQLException {
    return computeSoulRowVersionHash(connection, owner, activePage, currentOwnerEpoch(owner));
  }

  private static long computeSoulRowVersionHash(
      Connection connection, long owner, int activePage, long epoch) throws SQLException {
    long hash = FNV_OFFSET_BASIS;
    hash = fnvMixLong(hash, owner);
    hash = fnvMixLong(hash, activePage);
    hash = fnvMixLong(hash, epoch);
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

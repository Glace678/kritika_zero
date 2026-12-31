// 【模块职责】统一协调 L011 灵魂石角色级串行锁、幂等建表缓存、OID 锁真相源、全页销毁守卫与缓存失效。
// 【上下游】被 L011SoulSlotStore、L011SoulForgeService、L011SoulEquipSetStore 与 L011SoulLockAndConcurrencyGuard 共用；读写 p9_soul_* 与 l011_* 扩展表。
// 【线程模型与不变量】按 (normalizedDbPath, owner) 持有 ReentrantLock 串行化，单 WriteTxn.withFiveSecondWait 提交，销毁前必查锁表与全装备页并 5 表级联清理。
// 【安全修改指南（供人类与轻量 AI 阅读）】禁止绕过销毁守卫或写入未解锁槽位；改动后运行 L011SoulLifecycleConsistencyTest 与既有 L011 回归。
package org.jfzr.expansion.l011;

import static org.jfzr.expansion.l011.L011SoulCapacityPolicy.MAX_SOUL_CAPACITY;
import static org.jfzr.expansion.l011.L011SoulCapacityPolicy.exec;
import static org.jfzr.expansion.l011.L011SoulCapacityPolicy.scalarLong;
import static org.jfzr.expansion.l011.L011SoulLockAndConcurrencyGuard.require;
import static org.jfzr.expansion.l011.L011SoulLockAndConcurrencyGuard.requirePositive;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;
import org.jfzr.data.Database;
import org.jfzr.expansion.l011.L011SoulSlotStore.SlotOpResult;
import org.jfzr.feature.WriteTxn;

/** Unified lifecycle coordinator for L011 soul locks, transactions, guards, slots, and cache invalidation. */
public final class L011SoulLifecycleCoordinator {
  private static final List<String> CORE_DDLS =
      List.of(
          L011SoulLockAndConcurrencyGuard.SLOT_TABLE_DDL,
          "CREATE TABLE IF NOT EXISTS l011_soul_slot_meta("
              + "owner INTEGER NOT NULL,slot_index INTEGER NOT NULL,"
              + "page_index INTEGER NOT NULL DEFAULT 0,locked INTEGER NOT NULL DEFAULT 0,"
              + "PRIMARY KEY(owner, slot_index))",
          L011SoulLockAndConcurrencyGuard.LOCK_TABLE_DDL,
          "CREATE TABLE IF NOT EXISTS l011_soul_pity("
              + "owner INTEGER NOT NULL,oid INTEGER NOT NULL,"
              + "fail_count INTEGER NOT NULL DEFAULT 0 CHECK(fail_count>=0),"
              + "updated_at INTEGER NOT NULL,PRIMARY KEY(owner,oid))",
          "CREATE TABLE IF NOT EXISTS l011_soul_combine_pity("
              + "owner INTEGER NOT NULL,grade TEXT NOT NULL,"
              + "fail_count INTEGER NOT NULL DEFAULT 0 CHECK(fail_count>=0),"
              + "updated_at INTEGER NOT NULL,PRIMARY KEY(owner,grade))",
          "CREATE TABLE IF NOT EXISTS l011_soul_equip_slot("
              + "owner INTEGER NOT NULL,page_index INTEGER NOT NULL CHECK(page_index>=0),"
              + "equip_slot INTEGER NOT NULL CHECK(equip_slot>=0),"
              + "oid INTEGER NOT NULL,series_key TEXT NOT NULL,"
              + "PRIMARY KEY(owner,page_index,equip_slot),"
              + "UNIQUE(owner,page_index,oid),UNIQUE(owner,page_index,series_key))",
          "CREATE TABLE IF NOT EXISTS l011_soul_active_page("
              + "owner INTEGER PRIMARY KEY,"
              + "active_page INTEGER NOT NULL DEFAULT 0 CHECK(active_page>=0))");

  private static final List<String> CASCADE_OID_TABLES =
      List.of("p9_soul_slot", "l011_soul_lock", "l011_soul_pity", "l011_soul_options");

  private record OwnerKey(Path dbPath, long owner) {}

  enum DeleteStatus {
    DELETED,
    NOT_FOUND_OR_MODIFIED,
    EQUIPPED,
    EQUIPPED_IN_PAGE,
    LOCKED
  }

  @FunctionalInterface
  public interface TxnWork<T> {
    T run(Connection connection) throws SQLException;
  }

  private static final ConcurrentHashMap<OwnerKey, ReentrantLock> CHARACTER_LOCKS =
      new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<Path, ReentrantLock> SCHEMA_LOCKS =
      new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<Path, Boolean> INITIALIZED_SCHEMAS =
      new ConcurrentHashMap<>();

  private L011SoulLifecycleCoordinator() {}

  public static void ensureCoreSchemas(Database db) throws SQLException {
    Objects.requireNonNull(db, "Database must not be null");
    Path dbPath = normalizeDbPath(db);
    if (Boolean.TRUE.equals(INITIALIZED_SCHEMAS.get(dbPath))) {
      return;
    }
    ReentrantLock schemaLock = SCHEMA_LOCKS.computeIfAbsent(dbPath, ignored -> new ReentrantLock());
    schemaLock.lock();
    try {
      if (Boolean.TRUE.equals(INITIALIZED_SCHEMAS.get(dbPath))) {
        return;
      }
      try (Connection conn = db.open();
          WriteTxn tx = WriteTxn.withFiveSecondWait(conn);
          Statement st = conn.createStatement()) {
        for (String ddl : CORE_DDLS) {
          st.execute(ddl);
        }
        tx.commit();
      }
      INITIALIZED_SCHEMAS.put(dbPath, Boolean.TRUE);
    } finally {
      schemaLock.unlock();
    }
  }

  public static <T> T inCharacterWriteTxn(
      Database db, long owner, boolean invalidateCacheOnCommit, TxnWork<T> work)
      throws SQLException {
    return inConditionalWriteTxn(db, owner, ignored -> true, invalidateCacheOnCommit, work);
  }

  public static <T> T inConditionalWriteTxn(
      Database db, long owner, Predicate<T> shouldCommit,
      boolean invalidateCacheOnCommit, TxnWork<T> work) throws SQLException {
    Objects.requireNonNull(db, "db");
    Objects.requireNonNull(shouldCommit, "shouldCommit");
    Objects.requireNonNull(work, "work");
    requirePositive(owner, "owner");
    ensureCoreSchemas(db);
    ReentrantLock lock = lockFor(db, owner);
    lock.lock();
    try {
      boolean committed = false;
      T result;
      try (Connection conn = db.open();
          WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
        result = work.run(conn);
        if (shouldCommit.test(result)) {
          tx.commit();
          committed = true;
        }
      }
      if (committed && invalidateCacheOnCommit) {
        L011SoulBonusCache.invalidateForCharacter(db, owner);
      }
      return result;
    } finally {
      lock.unlock();
    }
  }

  static ReentrantLock lockFor(Database db, long owner) {
    return CHARACTER_LOCKS.computeIfAbsent(
        new OwnerKey(normalizeDbPath(db), owner), ignored -> new ReentrantLock());
  }

  static boolean setSoulLockedByOid(
      Database db, long owner, long oid, boolean locked, long nowEpochSeconds)
      throws SQLException {
    requirePositive(owner, "owner");
    requirePositive(oid, "oid");
    return inCharacterWriteTxn(
        db,
        owner,
        false,
        conn -> {
          require(
              scalarLong(conn, "SELECT count(*) FROM p9_souls WHERE owner=? AND oid=?", owner, oid)
                  == 1L,
              "Soul stone not found: owner=" + owner + ", oid=" + oid);
          if (locked) {
            upsertOidLockInTxn(conn, owner, oid, nowEpochSeconds);
          } else {
            exec(conn, "DELETE FROM l011_soul_lock WHERE owner=? AND oid=?", owner, oid);
          }
          int slotIndex = readOidSlotInTxn(conn, owner, oid);
          if (slotIndex >= 0) {
            int page = L011SoulCapacityPolicy.pageOfSlot(slotIndex);
            upsertSlotMetaInTxn(conn, owner, slotIndex, page, locked ? 1 : 0);
          }
          return locked;
        });
  }

  static SlotOpResult setSlotLockedInTxn(
      Connection conn, long owner, int slotIndex, boolean locked, int unlocked, long nowEpochSeconds)
      throws SQLException {
    long oid = readSlotOidInTxn(conn, owner, slotIndex);
    int page = L011SoulCapacityPolicy.pageOfSlot(slotIndex);
    if (oid <= 0L) {
      if (!locked && isSlotMetaLockedInTxn(conn, owner, slotIndex)) {
        exec(conn, "DELETE FROM l011_soul_slot_meta WHERE owner=? AND slot_index=?", owner, slotIndex);
        return SlotOpResult.ok(0L, slotIndex, page, unlocked);
      }
      return SlotOpResult.rejected(unlocked, "EMPTY_SLOT");
    }
    if (locked) {
      upsertOidLockInTxn(conn, owner, oid, nowEpochSeconds);
      upsertSlotMetaInTxn(conn, owner, slotIndex, page, 1);
    } else {
      exec(conn, "DELETE FROM l011_soul_lock WHERE owner=? AND oid=?", owner, oid);
      upsertSlotMetaInTxn(conn, owner, slotIndex, page, 0);
    }
    return SlotOpResult.ok(oid, slotIndex, page, unlocked);
  }

  static boolean isSoulLocked(Database db, long owner, long oid) throws SQLException {
    Objects.requireNonNull(db, "db");
    requirePositive(owner, "owner");
    requirePositive(oid, "oid");
    try (Connection conn = db.open()) {
      return isSoulLockedInTxn(conn, owner, oid);
    }
  }

  static boolean isSoulLockedInTxn(Connection conn, long owner, long oid) throws SQLException {
    if (L011SoulBonusCache.tableExists(conn, "l011_soul_lock")
        && existsRow(
            conn, "SELECT 1 FROM l011_soul_lock WHERE owner=? AND oid=? AND locked=1 LIMIT 1",
            owner, oid)) {
      return true;
    }
    if (!L011SoulBonusCache.tableExists(conn, "p9_soul_slot")
        || !L011SoulBonusCache.tableExists(conn, "l011_soul_slot_meta")) {
      return false;
    }
    String sql =
        "SELECT 1 FROM p9_soul_slot sl"
            + " JOIN l011_soul_slot_meta m ON m.owner=sl.owner AND m.slot_index=sl.slot_index"
            + " WHERE sl.owner=? AND sl.oid=? AND m.locked<>0 LIMIT 1";
    return existsRow(conn, sql, owner, oid);
  }

  static boolean healEmptySlotLockAndCheckLockedInTxn(Connection conn, long owner, int slotIndex)
      throws SQLException {
    long oid = readSlotOidInTxn(conn, owner, slotIndex);
    if (oid <= 0L) {
      if (isSlotMetaLockedInTxn(conn, owner, slotIndex)) {
        exec(conn, "DELETE FROM l011_soul_slot_meta WHERE owner=? AND slot_index=?", owner, slotIndex);
      }
      return false;
    }
    return isSoulLockedInTxn(conn, owner, oid);
  }

  static boolean isEquippedInAnyPageInTxn(Connection conn, long owner, long oid) throws SQLException {
    if (!L011SoulBonusCache.tableExists(conn, "l011_soul_equip_slot")) {
      return false;
    }
    return existsRow(
        conn, "SELECT 1 FROM l011_soul_equip_slot WHERE owner=? AND oid=? LIMIT 1", owner, oid);
  }

  static DeleteStatus deleteSoulForConsumptionInTxn(
      Connection conn, long owner, long oid, Integer expectedLevelOrNull) throws SQLException {
    DeleteStatus guardFailure = checkConsumptionGuardsInTxn(conn, owner, oid, expectedLevelOrNull);
    if (guardFailure != null) {
      return guardFailure;
    }
    int slotIndex = readOidSlotInTxn(conn, owner, oid);
    int deleted =
        expectedLevelOrNull == null
            ? exec(conn, "DELETE FROM p9_souls WHERE owner=? AND oid=? AND equipped=0", owner, oid)
            : exec(
                conn,
                "DELETE FROM p9_souls WHERE owner=? AND oid=? AND lvl=? AND equipped=0",
                owner, oid, expectedLevelOrNull);
    if (deleted != 1) {
      return DeleteStatus.NOT_FOUND_OR_MODIFIED;
    }
    cascadeDeleteSoulMetadataInTxn(conn, owner, oid, slotIndex);
    return DeleteStatus.DELETED;
  }

  static void deleteSoulForConsumptionOrThrowInTxn(
      Connection conn, long owner, long oid, Integer expectedLevelOrNull) throws SQLException {
    DeleteStatus status = deleteSoulForConsumptionInTxn(conn, owner, oid, expectedLevelOrNull);
    switch (status) {
      case DELETED -> {
        return;
      }
      case LOCKED -> throw new IllegalStateException("Soul stone is locked: owner=" + owner + ", oid=" + oid);
      case EQUIPPED, EQUIPPED_IN_PAGE ->
          throw new IllegalArgumentException("Cannot consume equipped soul: " + oid);
      case NOT_FOUND_OR_MODIFIED ->
          throw new IllegalArgumentException(
              "Concurrent modification or missing soul prevented deleting oid=" + oid);
    }
  }

  static long insertCombinedSoulInTxn(
      Connection conn, long owner, String kind, boolean identified) throws SQLException {
    int unlocked = L011SoulCapacityPolicy.resolveUnlockedCapacity(conn, owner);
    int currentCount = (int) scalarLong(conn, "SELECT count(*) FROM p9_souls WHERE owner=?", owner);
    require(
        L011SoulCapacityPolicy.canAddSouls(currentCount, 1, unlocked),
        "Soul inventory capacity exceeded: count=" + currentCount + ", unlocked=" + unlocked);
    int freeSlot = findFirstFreeUnlockedSlotInTxn(conn, owner, unlocked);
    require(freeSlot >= 0, "No free unlocked soul slot available");
    exec(
        conn,
        "INSERT INTO p9_souls(owner,kind,identified,equipped,lvl) VALUES(?,?,?,0,0)",
        owner, kind, identified ? 1 : 0);
    long createdOid = scalarLong(conn, "SELECT last_insert_rowid()");
    int inserted =
        exec(conn, "INSERT INTO p9_soul_slot(owner,slot_index,oid) VALUES(?,?,?)",
            owner, freeSlot, createdOid);
    require(inserted == 1, "Failed to assign slot for combined soul");
    upsertSlotMetaInTxn(conn, owner, freeSlot, L011SoulCapacityPolicy.pageOfSlot(freeSlot), 0);
    return createdOid;
  }

  static int findFirstFreeUnlockedSlotInTxn(Connection conn, long owner, int unlocked)
      throws SQLException {
    int limit = L011SoulCapacityPolicy.clampCapacity(unlocked);
    Set<Integer> used = readUsedSlotsInTxn(conn, owner);
    for (int slot = 0; slot < limit; slot++) {
      if (!used.contains(slot) && !healEmptySlotLockAndCheckLockedInTxn(conn, owner, slot)) {
        return slot;
      }
    }
    return -1;
  }

  static void syncMissingSlotsInTxn(Connection conn, long owner, int unlocked) throws SQLException {
    List<Long> missing = findUntrackedSoulOidsInTxn(conn, owner);
    if (missing.isEmpty()) {
      return;
    }
    int limit = L011SoulCapacityPolicy.clampCapacity(unlocked);
    Set<Integer> used = readUsedSlotsInTxn(conn, owner);
    int cursor = fillSlotRange(conn, owner, missing, 0, 0, limit, used, true);
    if (cursor < missing.size()) {
      fillSlotRange(conn, owner, missing, cursor, limit, MAX_SOUL_CAPACITY, used, false);
    }
  }

  static void upsertSlotMetaInTxn(
      Connection conn, long owner, int slotIndex, int pageIndex, int locked) throws SQLException {
    exec(
        conn,
        "INSERT INTO l011_soul_slot_meta(owner,slot_index,page_index,locked) VALUES(?,?,?,?)"
            + " ON CONFLICT(owner,slot_index) DO UPDATE SET"
            + " page_index=excluded.page_index, locked=excluded.locked",
        owner, slotIndex, pageIndex, locked);
  }

  static long readSlotOidInTxn(Connection conn, long owner, int slotIndex) throws SQLException {
    return scalarLong(
        conn, "SELECT oid FROM p9_soul_slot WHERE owner=? AND slot_index=?", owner, slotIndex);
  }

  private static DeleteStatus checkConsumptionGuardsInTxn(
      Connection conn, long owner, long oid, Integer expectedLevelOrNull) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT equipped, lvl FROM p9_souls WHERE owner=? AND oid=?")) {
      ps.setLong(1, owner);
      ps.setLong(2, oid);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return DeleteStatus.NOT_FOUND_OR_MODIFIED;
        }
        if (rs.getInt(1) != 0) {
          return DeleteStatus.EQUIPPED;
        }
        if (expectedLevelOrNull != null && rs.getInt(2) != expectedLevelOrNull) {
          return DeleteStatus.NOT_FOUND_OR_MODIFIED;
        }
      }
    }
    if (isSoulLockedInTxn(conn, owner, oid)) {
      return DeleteStatus.LOCKED;
    }
    if (isEquippedInAnyPageInTxn(conn, owner, oid)) {
      return DeleteStatus.EQUIPPED_IN_PAGE;
    }
    return null;
  }

  private static void cascadeDeleteSoulMetadataInTxn(
      Connection conn, long owner, long oid, int slotIndex) throws SQLException {
    for (String table : CASCADE_OID_TABLES) {
      if (L011SoulBonusCache.tableExists(conn, table)) {
        exec(conn, "DELETE FROM " + table + " WHERE owner=? AND oid=?", owner, oid);
      }
    }
    if (slotIndex >= 0 && L011SoulBonusCache.tableExists(conn, "l011_soul_slot_meta")) {
      exec(conn, "DELETE FROM l011_soul_slot_meta WHERE owner=? AND slot_index=?", owner, slotIndex);
    }
  }

  private static int fillSlotRange(
      Connection conn, long owner, List<Long> missing, int startIndex,
      int fromSlot, int toSlotExclusive, Set<Integer> used, boolean healStaleLocks)
      throws SQLException {
    int idx = startIndex;
    for (int slot = fromSlot; slot < toSlotExclusive && idx < missing.size(); slot++) {
      if (used.contains(slot)) {
        continue;
      }
      boolean blocked =
          healStaleLocks
              ? healEmptySlotLockAndCheckLockedInTxn(conn, owner, slot)
              : isSlotMetaLockedInTxn(conn, owner, slot);
      if (blocked) {
        continue;
      }
      long oid = missing.get(idx++);
      exec(conn, "INSERT INTO p9_soul_slot(owner,slot_index,oid) VALUES(?,?,?)", owner, slot, oid);
      upsertSlotMetaInTxn(conn, owner, slot, L011SoulCapacityPolicy.pageOfSlot(slot), 0);
      used.add(slot);
    }
    return idx;
  }

  private static void upsertOidLockInTxn(
      Connection conn, long owner, long oid, long nowEpochSeconds) throws SQLException {
    exec(
        conn,
        "INSERT INTO l011_soul_lock(owner,oid,locked,updated_at) VALUES(?,?,1,?)"
            + " ON CONFLICT(owner,oid) DO UPDATE SET locked=1, updated_at=excluded.updated_at",
        owner, oid, nowEpochSeconds);
  }

  private static int readOidSlotInTxn(Connection conn, long owner, long oid) throws SQLException {
    if (!L011SoulBonusCache.tableExists(conn, "p9_soul_slot")) {
      return -1;
    }
    return (int)
        scalarLong(
            conn,
            "SELECT COALESCE(MIN(slot_index), -1) FROM p9_soul_slot WHERE owner=? AND oid=?",
            owner, oid);
  }

  private static boolean isSlotMetaLockedInTxn(Connection conn, long owner, int slotIndex)
      throws SQLException {
    if (!L011SoulBonusCache.tableExists(conn, "l011_soul_slot_meta")) {
      return false;
    }
    return existsRow(
        conn,
        "SELECT 1 FROM l011_soul_slot_meta WHERE owner=? AND slot_index=? AND locked<>0 LIMIT 1",
        owner, slotIndex);
  }

  private static Set<Integer> readUsedSlotsInTxn(Connection conn, long owner) throws SQLException {
    Set<Integer> used = new HashSet<>();
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT slot_index FROM p9_soul_slot WHERE owner=?")) {
      ps.setLong(1, owner);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          used.add(rs.getInt(1));
        }
      }
    }
    return used;
  }

  private static List<Long> findUntrackedSoulOidsInTxn(Connection conn, long owner)
      throws SQLException {
    List<Long> oids = new ArrayList<>();
    String sql =
        "SELECT s.oid FROM p9_souls s LEFT JOIN p9_soul_slot sl"
            + " ON sl.owner=s.owner AND sl.oid=s.oid"
            + " WHERE s.owner=? AND sl.oid IS NULL ORDER BY s.oid ASC";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          oids.add(rs.getLong(1));
        }
      }
    }
    return oids;
  }

  private static boolean existsRow(Connection conn, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static Path normalizeDbPath(Database db) {
    return db.file().toAbsolutePath().normalize();
  }
}

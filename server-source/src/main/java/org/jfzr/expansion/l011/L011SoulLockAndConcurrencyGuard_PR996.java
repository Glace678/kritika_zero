// 【模块职责】管理 L011 灵魂石独立锁定表、保底扩展表 DDL、角色级内存串行锁与数据库条件乐观锁守卫。
// 【上下游】由 L011SoulForgeService_PR996 调用；读写 l011_soul_lock、l011_soul_pity、l011_soul_combine_pity、p9_souls 与 p9_soul_slot。
// 【线程模型与不变量】按 characterId 映射固定 4096 分段公平 ReentrantLock 串行化全部灵魂石写操作；更新/删除强制校验 affectedRows==1 且未修改 p9_souls 表结构。
// 【验证入口】编译后运行 org.jfzr.expansion.L011SoulForgeAndAntiDupeTest_PR996（含 16 并发压测）与 LoopG07CollectionSoulRegression。
package org.jfzr.expansion.l011;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.locks.ReentrantLock;
import org.jfzr.data.Database;
import org.jfzr.feature.SoulInventorySlotSupport;
import org.jfzr.feature.WriteTxn;

/** Dual-layer concurrency guard (per-character ReentrantLock + SQLite conditional optimistic lock). */
public final class L011SoulLockAndConcurrencyGuard_PR996 {
  public static final int MAX_SOUL_CAPACITY = SoulInventorySlotSupport.MAX_SOUL_CAPACITY;

  private static final String DDL_SOUL_LOCK =
      "CREATE TABLE IF NOT EXISTS l011_soul_lock("
          + "owner INTEGER NOT NULL,"
          + "oid INTEGER NOT NULL,"
          + "locked INTEGER NOT NULL DEFAULT 1 CHECK(locked IN (0,1)),"
          + "updated_at INTEGER NOT NULL,"
          + "PRIMARY KEY(owner,oid))";

  private static final String DDL_SOUL_PITY =
      "CREATE TABLE IF NOT EXISTS l011_soul_pity("
          + "owner INTEGER NOT NULL,"
          + "oid INTEGER NOT NULL,"
          + "fail_count INTEGER NOT NULL DEFAULT 0 CHECK(fail_count>=0),"
          + "updated_at INTEGER NOT NULL,"
          + "PRIMARY KEY(owner,oid))";

  private static final String DDL_SOUL_COMBINE_PITY =
      "CREATE TABLE IF NOT EXISTS l011_soul_combine_pity("
          + "owner INTEGER NOT NULL,"
          + "grade TEXT NOT NULL,"
          + "fail_count INTEGER NOT NULL DEFAULT 0 CHECK(fail_count>=0),"
          + "updated_at INTEGER NOT NULL,"
          + "PRIMARY KEY(owner,grade))";

  private static final String DDL_SOUL_SLOT =
      "CREATE TABLE IF NOT EXISTS p9_soul_slot("
          + "owner INTEGER NOT NULL,"
          + "slot_index INTEGER NOT NULL CHECK(slot_index>=0 AND slot_index<"
          + MAX_SOUL_CAPACITY
          + "),"
          + "oid INTEGER NOT NULL,"
          + "PRIMARY KEY(owner,slot_index),"
          + "UNIQUE(owner,oid))";

  @FunctionalInterface
  public interface SqlAction<T> {
    T run() throws SQLException;
  }

  public static final int LOCK_STRIPES = 4096;

  private final ReentrantLock[] lockStripes = initLockStripes();
  private final Set<Database> initializedDbs =
      Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

  private static ReentrantLock[] initLockStripes() {
    ReentrantLock[] stripes = new ReentrantLock[LOCK_STRIPES];
    for (int i = 0; i < LOCK_STRIPES; i++) {
      stripes[i] = new ReentrantLock(true);
    }
    return stripes;
  }

  private ReentrantLock lockForOwner(long characterId) {
    return lockStripes[Math.floorMod(Long.hashCode(characterId), LOCK_STRIPES)];
  }

  public <T> T withCharacterLock(long characterId, SqlAction<T> action) throws SQLException {
    if (characterId <= 0 || action == null) {
      throw new IllegalArgumentException("Valid characterId and action are required");
    }
    ReentrantLock lock = lockForOwner(characterId);
    lock.lock();
    try {
      return action.run();
    } finally {
      lock.unlock();
    }
  }

  /** Idempotent schema installer executed outside WriteTxn. */
  public void ensureSchema(Database db) throws SQLException {
    if (db == null) {
      throw new IllegalArgumentException("Database is required");
    }
    try (Connection connection = db.open();
        Statement statement = connection.createStatement()) {
      statement.execute("PRAGMA busy_timeout=5000");
      statement.execute(DDL_SOUL_LOCK);
      statement.execute(DDL_SOUL_PITY);
      statement.execute(DDL_SOUL_COMBINE_PITY);
      statement.execute(DDL_SOUL_SLOT);
    }
    initializedDbs.add(db);
  }

  public void ensureSchemaOnce(Database db) throws SQLException {
    if (db == null) {
      throw new IllegalArgumentException("Database is required");
    }
    if (initializedDbs.contains(db)) {
      return;
    }
    synchronized (db) {
      if (!initializedDbs.contains(db)) {
        ensureSchema(db);
      }
    }
  }

  /** Write-free read-only check; returns false if l011_soul_lock does not exist yet. */
  public boolean isLocked(Database db, long owner, long oid) throws SQLException {
    if (db == null || owner <= 0 || oid <= 0) {
      return false;
    }
    try (Connection connection = db.open()) {
      if (!tableExists(connection, "l011_soul_lock")) {
        return false;
      }
      return isLockedInTxn(connection, owner, oid);
    }
  }

  public boolean isLockedInTxn(Connection connection, long owner, long oid) throws SQLException {
    long unlocked =
        queryLong(
            connection,
            "SELECT NOT EXISTS (SELECT 1 FROM l011_soul_lock"
                + " WHERE owner=? AND oid=? AND locked=1)",
            owner,
            oid);
    return unlocked == 0L;
  }

  public void requireUnlockedInTxn(Connection connection, long owner, long oid)
      throws SQLException {
    if (isLockedInTxn(connection, owner, oid)) {
      throw new IllegalStateException("Soul stone is locked: oid=" + oid);
    }
  }

  public void setSoulLocked(
      Database db, long owner, long oid, boolean locked, long nowEpochSeconds)
      throws SQLException {
    if (db == null || owner <= 0 || oid <= 0) {
      throw new IllegalArgumentException("Valid db, owner, and oid are required");
    }
    ensureSchemaOnce(db);
    withCharacterLock(
        owner,
        () -> {
          try (Connection connection = db.open();
              WriteTxn tx = WriteTxn.withFiveSecondWait(connection)) {
            long exists =
                queryLong(
                    connection,
                    "SELECT count(*) FROM p9_souls WHERE owner=? AND oid=?",
                    owner,
                    oid);
            if (exists != 1L) {
              throw new IllegalArgumentException("Soul stone not found for owner: oid=" + oid);
            }
            if (locked) {
              exec(
                  connection,
                  "INSERT INTO l011_soul_lock(owner,oid,locked,updated_at) VALUES(?,?,1,?)"
                      + " ON CONFLICT(owner,oid) DO UPDATE SET"
                      + " locked=1,updated_at=excluded.updated_at",
                  owner,
                  oid,
                  nowEpochSeconds);
            } else {
              exec(
                  connection,
                  "INSERT INTO l011_soul_lock(owner,oid,locked,updated_at) VALUES(?,?,0,?)"
                      + " ON CONFLICT(owner,oid) DO UPDATE SET"
                      + " locked=0,updated_at=excluded.updated_at",
                  owner,
                  oid,
                  nowEpochSeconds);
            }
            tx.commit();
            return null;
          }
        });
  }

  public void conditionalUpdateLevelInTxn(
      Connection connection, long owner, long oid, int expectedLvl, int newLvl)
      throws SQLException {
    int updated =
        exec(
            connection,
            "UPDATE p9_souls SET lvl=? WHERE owner=? AND oid=? AND lvl=? AND equipped=0"
                + " AND identified=1",
            newLvl,
            owner,
            oid,
            expectedLvl);
    if (updated != 1) {
      throw new IllegalStateException(
          "Optimistic lock failed updating soul oid=" + oid + " expectedLvl=" + expectedLvl);
    }
  }

  public void conditionalDeleteSoulInTxn(
      Connection connection, long owner, long oid, int expectedLvl) throws SQLException {
    int deleted =
        exec(
            connection,
            "DELETE FROM p9_souls WHERE owner=? AND oid=? AND lvl=? AND equipped=0",
            owner,
            oid,
            expectedLvl);
    if (deleted != 1) {
      throw new IllegalStateException(
          "Optimistic lock failed deleting soul oid=" + oid + " expectedLvl=" + expectedLvl);
    }
  }

  public void cleanupSoulAuxInTxn(Connection connection, long owner, long oid)
      throws SQLException {
    exec(connection, "DELETE FROM l011_soul_lock WHERE owner=? AND oid=?", owner, oid);
    exec(connection, "DELETE FROM l011_soul_pity WHERE owner=? AND oid=?", owner, oid);
  }

  public int readEnhancePityInTxn(Connection connection, long owner, long oid) throws SQLException {
    try (PreparedStatement ps =
        connection.prepareStatement(
            "SELECT fail_count FROM l011_soul_pity WHERE owner=? AND oid=?")) {
      ps.setLong(1, owner);
      ps.setLong(2, oid);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  public void writeEnhancePityInTxn(
      Connection connection, long owner, long oid, int failCount, long nowEpochSeconds)
      throws SQLException {
    if (failCount <= 0) {
      exec(connection, "DELETE FROM l011_soul_pity WHERE owner=? AND oid=?", owner, oid);
      return;
    }
    exec(
        connection,
        "INSERT INTO l011_soul_pity(owner,oid,fail_count,updated_at) VALUES(?,?,?,?)"
            + " ON CONFLICT(owner,oid) DO UPDATE SET"
            + " fail_count=excluded.fail_count,updated_at=excluded.updated_at",
        owner,
        oid,
        failCount,
        nowEpochSeconds);
  }

  public int readCombinePityInTxn(Connection connection, long owner, String gradeName)
      throws SQLException {
    try (PreparedStatement ps =
        connection.prepareStatement(
            "SELECT fail_count FROM l011_soul_combine_pity WHERE owner=? AND grade=?")) {
      ps.setLong(1, owner);
      ps.setString(2, gradeName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  public void writeCombinePityInTxn(
      Connection connection, long owner, String gradeName, int failCount, long nowEpochSeconds)
      throws SQLException {
    if (failCount <= 0) {
      exec(
          connection,
          "DELETE FROM l011_soul_combine_pity WHERE owner=? AND grade=?",
          owner,
          gradeName);
      return;
    }
    exec(
        connection,
        "INSERT INTO l011_soul_combine_pity(owner,grade,fail_count,updated_at) VALUES(?,?,?,?)"
            + " ON CONFLICT(owner,grade) DO UPDATE SET"
            + " fail_count=excluded.fail_count,updated_at=excluded.updated_at",
        owner,
        gradeName,
        failCount,
        nowEpochSeconds);
  }

  public void syncMissingSlotsInTxn(Connection connection, long owner) throws SQLException {
    List<Long> missing = findUntrackedSoulOids(connection, owner);
    if (missing.isEmpty()) {
      return;
    }
    Set<Integer> used = readUsedSlots(connection, owner);
    int nextSlot = 0;
    for (long oid : missing) {
      while (nextSlot < MAX_SOUL_CAPACITY && used.contains(nextSlot)) {
        nextSlot++;
      }
      if (nextSlot >= MAX_SOUL_CAPACITY) {
        throw new IllegalStateException("Soul inventory capacity exceeded: " + MAX_SOUL_CAPACITY);
      }
      int inserted =
          exec(
              connection,
              "INSERT INTO p9_soul_slot(owner,slot_index,oid) VALUES(?,?,?)",
              owner,
              nextSlot,
              oid);
      if (inserted != 1) {
        throw new IllegalStateException("Failed to assign slot for oid=" + oid);
      }
      used.add(nextSlot);
      nextSlot++;
    }
  }

  public int assignFirstFreeSlotInTxn(Connection connection, long owner, long oid)
      throws SQLException {
    Set<Integer> used = readUsedSlots(connection, owner);
    for (int slot = 0; slot < MAX_SOUL_CAPACITY; slot++) {
      if (!used.contains(slot)) {
        int inserted =
            exec(
                connection,
                "INSERT INTO p9_soul_slot(owner,slot_index,oid) VALUES(?,?,?)",
                owner,
                slot,
                oid);
        if (inserted != 1) {
          throw new IllegalStateException("Failed to assign free slot for oid=" + oid);
        }
        return slot;
      }
    }
    throw new IllegalStateException("Soul inventory full: capacity=" + MAX_SOUL_CAPACITY);
  }

  public void deleteSlotInTxn(Connection connection, long owner, long oid) throws SQLException {
    exec(connection, "DELETE FROM p9_soul_slot WHERE owner=? AND oid=?", owner, oid);
  }

  public static boolean tableExists(Connection connection, String tableName) throws SQLException {
    long count =
        queryLong(
            connection,
            "SELECT count(*) FROM sqlite_master WHERE type='table' AND name=?",
            tableName);
    return count > 0L;
  }

  public static int exec(Connection connection, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      return ps.executeUpdate();
    }
  }

  public static long queryLong(Connection connection, String sql, Object... args)
      throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalArgumentException("Expected scalar row for query");
        }
        return rs.getLong(1);
      }
    }
  }

  private static List<Long> findUntrackedSoulOids(Connection connection, long owner)
      throws SQLException {
    List<Long> oids = new ArrayList<>();
    try (PreparedStatement ps =
        connection.prepareStatement(
            "SELECT s.oid FROM p9_souls s LEFT JOIN p9_soul_slot sl"
                + " ON sl.owner=s.owner AND sl.oid=s.oid"
                + " WHERE s.owner=? AND sl.oid IS NULL ORDER BY s.oid ASC")) {
      ps.setLong(1, owner);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          oids.add(rs.getLong(1));
        }
      }
    }
    return oids;
  }

  private static Set<Integer> readUsedSlots(Connection connection, long owner) throws SQLException {
    Set<Integer> used = new HashSet<>();
    try (PreparedStatement ps =
        connection.prepareStatement("SELECT slot_index FROM p9_soul_slot WHERE owner=?")) {
      ps.setLong(1, owner);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          used.add(rs.getInt(1));
        }
      }
    }
    return used;
  }
}

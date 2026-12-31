// 【模块职责】管理 L011 独立灵魂石锁定表（l011_soul_lock）、槽位同步辅助与角色维度双层并发防双花守卫。
// 【上下游】由 L011SoulForgeService 调用；读写扩展表 l011_soul_lock 与 p9_soul_slot，不修改 p9_souls DDL。
// 【线程模型与不变量】应用层按 characterId 持有 ReentrantLock 串行化，数据库层全程 WriteTxn(BEGIN IMMEDIATE)。
// 【安全修改指南（供人类与轻量 AI 阅读）】禁止跳过锁或回滚逻辑；变更后运行 L011SoulForgeAndAntiDupeTest 并发压测。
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
import java.util.Objects;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import org.jfzr.data.Database;
import org.jfzr.feature.WriteTxn;

/** Per-character memory serialization guard, SQLite WriteTxn runner, lock table, and slot helpers. */
public final class L011SoulLockAndConcurrencyGuard {
  public static final String LOCK_TABLE_DDL =
      "CREATE TABLE IF NOT EXISTS l011_soul_lock("
          + "owner INTEGER NOT NULL,"
          + "oid INTEGER NOT NULL,"
          + "locked INTEGER NOT NULL DEFAULT 1 CHECK(locked IN (0,1)),"
          + "updated_at INTEGER NOT NULL,"
          + "PRIMARY KEY(owner,oid))";

  public static final String ENHANCE_PITY_DDL =
      "CREATE TABLE IF NOT EXISTS l011_soul_pity("
          + "owner INTEGER NOT NULL,"
          + "oid INTEGER NOT NULL,"
          + "fail_count INTEGER NOT NULL DEFAULT 0 CHECK(fail_count>=0),"
          + "updated_at INTEGER NOT NULL,"
          + "PRIMARY KEY(owner,oid))";

  public static final String COMBINE_PITY_DDL =
      "CREATE TABLE IF NOT EXISTS l011_soul_combine_pity("
          + "owner INTEGER NOT NULL,"
          + "grade TEXT NOT NULL,"
          + "fail_count INTEGER NOT NULL DEFAULT 0 CHECK(fail_count>=0),"
          + "updated_at INTEGER NOT NULL,"
          + "PRIMARY KEY(owner,grade))";

  public static final String SLOT_TABLE_DDL =
      "CREATE TABLE IF NOT EXISTS p9_soul_slot("
          + "owner INTEGER NOT NULL,"
          + "slot_index INTEGER NOT NULL CHECK(slot_index>=0 AND slot_index<"
          + L011SoulForgeTables.MAX_SOUL_CAPACITY
          + "),"
          + "oid INTEGER NOT NULL,"
          + "PRIMARY KEY(owner,slot_index),"
          + "UNIQUE(owner,oid))";

  private final ConcurrentHashMap<Long, ReentrantLock> characterLocks = new ConcurrentHashMap<>();
  private final Set<Database> initializedDbs =
      Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

  @FunctionalInterface
  public interface SqlWork<T> {
    T run(Connection connection) throws SQLException;
  }

  /** Idempotent schema installer executed outside WriteTxn. */
  public void ensureSchema(Database db) throws SQLException {
    Objects.requireNonNull(db, "db");
    try (Connection connection = db.open();
        Statement statement = connection.createStatement()) {
      statement.execute("PRAGMA busy_timeout=5000");
      statement.execute(LOCK_TABLE_DDL);
      statement.execute(ENHANCE_PITY_DDL);
      statement.execute(COMBINE_PITY_DDL);
      statement.execute(SLOT_TABLE_DDL);
    }
    initializedDbs.add(db);
  }

  /** Runs {@link #ensureSchema(Database)} at most once per Database instance outside WriteTxn. */
  public void ensureSchemaOnce(Database db) throws SQLException {
    Objects.requireNonNull(db, "db");
    if (initializedDbs.contains(db)) {
      return;
    }
    synchronized (db) {
      if (!initializedDbs.contains(db)) {
        ensureSchema(db);
      }
    }
  }

  public <T> T inWriteTxn(Database db, long owner, SqlWork<T> work) throws SQLException {
    Objects.requireNonNull(db, "db");
    Objects.requireNonNull(work, "work");
    requirePositive(owner, "owner");
    ensureSchemaOnce(db);
    ReentrantLock lock =
        characterLocks.computeIfAbsent(owner, ignored -> new ReentrantLock(true));
    lock.lock();
    try (Connection connection = db.open();
        WriteTxn tx = WriteTxn.withFiveSecondWait(connection)) {
      T result = work.run(connection);
      tx.commit();
      return result;
    } finally {
      lock.unlock();
    }
  }

  public static void ensureLockAndSlotSchema(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(LOCK_TABLE_DDL);
      statement.execute(SLOT_TABLE_DDL);
    }
  }

  public static boolean isLockedInTxn(Connection connection, long owner, long oid)
      throws SQLException {
    try (PreparedStatement ps =
        connection.prepareStatement(
            "SELECT 1 FROM l011_soul_lock WHERE owner=? AND oid=? AND locked=1")) {
      ps.setLong(1, owner);
      ps.setLong(2, oid);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  public static void requireNotLockedInTxn(Connection connection, long owner, long oid)
      throws SQLException {
    if (isLockedInTxn(connection, owner, oid)) {
      throw new IllegalStateException("Soul stone is locked: owner=" + owner + ", oid=" + oid);
    }
  }

  public static void deleteLockRowInTxn(Connection connection, long owner, long oid)
      throws SQLException {
    execUpdate(connection, "DELETE FROM l011_soul_lock WHERE owner=? AND oid=?", owner, oid);
  }

  public boolean setSoulLocked(
      Database db, long owner, long oid, boolean locked, long nowEpochSeconds)
      throws SQLException {
    requirePositive(owner, "owner");
    requirePositive(oid, "oid");
    return inWriteTxn(
        db,
        owner,
        connection -> {
          require(
              scalarLong(
                      connection,
                      "SELECT count(*) FROM p9_souls WHERE owner=? AND oid=?",
                      owner,
                      oid)
                  == 1,
              "Soul stone not found: owner=" + owner + ", oid=" + oid);
          if (locked) {
            upsertLockRow(connection, owner, oid, nowEpochSeconds);
          } else {
            deleteLockRowInTxn(connection, owner, oid);
          }
          return locked;
        });
  }

  public boolean isSoulLocked(Database db, long owner, long oid) throws SQLException {
    Objects.requireNonNull(db, "db");
    requirePositive(owner, "owner");
    requirePositive(oid, "oid");
    try (Connection connection = db.open()) {
      if (!tableExists(connection, "l011_soul_lock")) {
        return false;
      }
      return isLockedInTxn(connection, owner, oid);
    }
  }

  static void syncMissingSlots(Connection connection, long owner) throws SQLException {
    List<Long> missing = readUntrackedOids(connection, owner);
    if (missing.isEmpty()) {
      return;
    }
    Set<Integer> used = readUsedSlots(connection, owner);
    int nextSlot = 0;
    for (long oid : missing) {
      while (nextSlot < L011SoulForgeTables.MAX_SOUL_CAPACITY && used.contains(nextSlot)) {
        nextSlot++;
      }
      require(nextSlot < L011SoulForgeTables.MAX_SOUL_CAPACITY, "Soul inventory slot overflow");
      execUpdate(
          connection,
          "INSERT INTO p9_soul_slot(owner,slot_index,oid) VALUES(?,?,?)",
          owner,
          nextSlot,
          oid);
      used.add(nextSlot);
      nextSlot++;
    }
  }

  static int findFirstFreeSlot(Connection connection, long owner) throws SQLException {
    Set<Integer> used = readUsedSlots(connection, owner);
    for (int slot = 0; slot < L011SoulForgeTables.MAX_SOUL_CAPACITY; slot++) {
      if (!used.contains(slot)) {
        return slot;
      }
    }
    return -1;
  }

  static int execUpdate(Connection connection, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      return ps.executeUpdate();
    }
  }

  static long scalarLong(Connection connection, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), "Missing expected row for query");
        return rs.getLong(1);
      }
    }
  }

  static void requirePositive(long value, String name) {
    if (value <= 0) {
      throw new IllegalArgumentException(name + " must be positive: " + value);
    }
  }

  static void require(boolean condition, String message) {
    if (!condition) {
      throw new IllegalArgumentException(message);
    }
  }

  private static void upsertLockRow(
      Connection connection, long owner, long oid, long nowEpochSeconds) throws SQLException {
    execUpdate(
        connection,
        "INSERT INTO l011_soul_lock(owner,oid,locked,updated_at) VALUES(?,?,1,?)"
            + " ON CONFLICT(owner,oid) DO UPDATE"
            + " SET locked=1, updated_at=excluded.updated_at",
        owner,
        oid,
        nowEpochSeconds);
  }

  private static List<Long> readUntrackedOids(Connection connection, long owner)
      throws SQLException {
    List<Long> out = new ArrayList<>();
    String sql =
        "SELECT s.oid FROM p9_souls s LEFT JOIN p9_soul_slot sl"
            + " ON sl.owner=s.owner AND sl.oid=s.oid"
            + " WHERE s.owner=? AND sl.oid IS NULL ORDER BY s.oid ASC";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, owner);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(rs.getLong(1));
        }
      }
    }
    return out;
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

  private static boolean tableExists(Connection connection, String tableName) throws SQLException {
    try (PreparedStatement ps =
        connection.prepareStatement(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }
}

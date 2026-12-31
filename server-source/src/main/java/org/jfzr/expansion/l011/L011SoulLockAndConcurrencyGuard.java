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
import java.util.Objects;
import org.jfzr.data.Database;

/** Per-character memory serialization guard, SQLite WriteTxn runner, lock table, and slot helpers. */
public final class L011SoulLockAndConcurrencyGuard {
  public static final String LOCK_TABLE_DDL =
      "CREATE TABLE IF NOT EXISTS l011_soul_lock("
          + "owner INTEGER NOT NULL,"
          + "oid INTEGER NOT NULL,"
          + "locked INTEGER NOT NULL DEFAULT 1 CHECK(locked IN (0,1)),"
          + "updated_at INTEGER NOT NULL,"
          + "PRIMARY KEY(owner,oid))";

  public static final String SLOT_TABLE_DDL =
      "CREATE TABLE IF NOT EXISTS p9_soul_slot("
          + "owner INTEGER NOT NULL,"
          + "slot_index INTEGER NOT NULL CHECK(slot_index>=0 AND slot_index<"
          + L011SoulForgeTables.MAX_SOUL_CAPACITY
          + "),"
          + "oid INTEGER NOT NULL,"
          + "PRIMARY KEY(owner,slot_index),"
          + "UNIQUE(owner,oid))";

  @FunctionalInterface
  public interface SqlWork<T> {
    T run(Connection connection) throws SQLException;
  }

  public <T> T inWriteTxn(Database db, long owner, SqlWork<T> work) throws SQLException {
    Objects.requireNonNull(work, "work");
    return L011SoulLifecycleCoordinator.inCharacterWriteTxn(db, owner, false, work::run);
  }

  public static void ensureLockAndSlotSchema(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(LOCK_TABLE_DDL);
      statement.execute(SLOT_TABLE_DDL);
    }
  }

  public static boolean isLockedInTxn(Connection connection, long owner, long oid)
      throws SQLException {
    return L011SoulLifecycleCoordinator.isSoulLockedInTxn(connection, owner, oid);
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
    return L011SoulLifecycleCoordinator.setSoulLockedByOid(
        db, owner, oid, locked, nowEpochSeconds);
  }

  public boolean isSoulLocked(Database db, long owner, long oid) throws SQLException {
    return L011SoulLifecycleCoordinator.isSoulLocked(db, owner, oid);
  }

  static void syncMissingSlots(Connection connection, long owner) throws SQLException {
    int unlocked = L011SoulCapacityPolicy.resolveUnlockedCapacity(connection, owner);
    L011SoulLifecycleCoordinator.syncMissingSlotsInTxn(connection, owner, unlocked);
  }

  static int findFirstFreeSlot(Connection connection, long owner) throws SQLException {
    int unlocked = L011SoulCapacityPolicy.resolveUnlockedCapacity(connection, owner);
    return L011SoulLifecycleCoordinator.findFirstFreeUnlockedSlotInTxn(connection, owner, unlocked);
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
}

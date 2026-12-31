// 【模块职责】提供金库物品锁交易内校验、槽位交换锁行原子迁移与孤儿锁幂等清理防线。
// 【上游入口与下游输出】供 BankService 与 BankItemTransfers 在既有事务内接入，读写 p12_bank_item_lock。
// 【线程模型与不变量】无状态纯静态守卫，复用调用方 BEGIN IMMEDIATE 事务，不独立提交或吞异常。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 L079_BankItemLockGuardTest 验证拦截、迁移与清理。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import org.jfzr.economy.TradeModels;

/**
 * Zero-conflict transaction guard for {@code p12_bank_item_lock}.
 *
 * <p>Enforces active bank item locks before withdrawal, removal, or cross-container transfer,
 * migrates lock rows across {@code swapBankSlots} ID rotation, and purges historical orphan locks.
 */
public final class L079_BankItemLockGuard {
  private static final String TABLE_BANK_ITEM = "p8_bank_item";
  private static final String TABLE_LOCK = "p12_bank_item_lock";

  private record LockRow(long ownerId, int category, long unlockAtMs) {}

  private L079_BankItemLockGuard() {}

  /**
   * Verifies that the target bank item has no unexpired lock in {@code p12_bank_item_lock}.
   *
   * <p>If the lock table does not exist (legacy/minimal test DBs), this check is a no-op. If an
   * unexpired lock exists ({@code unlock_at_ms > nowMs}), throws {@link IllegalStateException}. If
   * an expired lock exists ({@code unlock_at_ms <= nowMs}), deletes the stale lock row in the same
   * transaction and permits the operation.
   */
  public static void requireNotLockedInTx(
      Connection conn, long bankItemId, long ownerId, int category, long nowMs) throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (bankItemId <= 0L || !TradeModels.tableExists(conn, TABLE_LOCK)) {
      return;
    }
    Long unlockAtMs = queryUnlockAtMs(conn, bankItemId, ownerId, category);
    if (unlockAtMs == null) {
      return;
    }
    if (unlockAtMs > nowMs) {
      throw new IllegalStateException("Bank item is locked");
    }
    deleteExpiredLock(conn, bankItemId, ownerId, category, nowMs);
  }

  /**
   * Atomically migrates lock rows for both sides of a {@code swapBankSlots} ID rotation inside the
   * caller's {@code BEGIN IMMEDIATE} transaction.
   *
   * <p>Reads both existing lock records before modifying {@code p12_bank_item_lock}, deletes the
   * old {@code bank_item_id} rows, and re-binds them to the newly inserted {@code bank_item_id}
   * rows preserving {@code (owner_id, category, unlock_at_ms)}.
   *
   * @return number of lock rows migrated ({@code 0}, {@code 1}, or {@code 2})
   */
  public static int migrateLockOnSwapInTx(
      Connection conn, long oldSourceId, long newSourceId, long oldTargetId, long newTargetId)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (!TradeModels.tableExists(conn, TABLE_LOCK)) {
      return 0;
    }
    LockRow sourceLock = readLockRow(conn, oldSourceId);
    LockRow targetLock = oldTargetId == oldSourceId ? null : readLockRow(conn, oldTargetId);
    if (sourceLock == null && targetLock == null) {
      return 0;
    }
    if (sourceLock != null) {
      deleteLockById(conn, oldSourceId);
    }
    if (targetLock != null) {
      deleteLockById(conn, oldTargetId);
    }
    int migrated = 0;
    if (sourceLock != null && newSourceId > 0L) {
      insertOrReplaceLock(conn, newSourceId, sourceLock);
      migrated++;
    }
    if (targetLock != null && newTargetId > 0L) {
      insertOrReplaceLock(conn, newTargetId, targetLock);
      migrated++;
    }
    return migrated;
  }

  /**
   * Idempotently removes orphan rows in {@code p12_bank_item_lock} whose {@code bank_item_id} no
   * longer exists in {@code p8_bank_item}.
   *
   * @return number of orphan lock rows deleted
   */
  public static int purgeOrphanLocksInTx(Connection conn) throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (!TradeModels.tableExists(conn, TABLE_LOCK)
        || !TradeModels.tableExists(conn, TABLE_BANK_ITEM)) {
      return 0;
    }
    String sql =
        "DELETE FROM p12_bank_item_lock "
            + "WHERE bank_item_id NOT IN (SELECT id FROM p8_bank_item)";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      return stmt.executeUpdate();
    }
  }

  private static Long queryUnlockAtMs(
      Connection conn, long bankItemId, long ownerId, int category) throws SQLException {
    String sql =
        "SELECT unlock_at_ms FROM p12_bank_item_lock "
            + "WHERE bank_item_id = ? AND owner_id = ? AND category = ?";
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setLong(1, bankItemId);
      query.setLong(2, ownerId);
      query.setInt(3, category);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next() ? rows.getLong(1) : null;
      }
    }
  }

  private static void deleteExpiredLock(
      Connection conn, long bankItemId, long ownerId, int category, long nowMs) throws SQLException {
    String sql =
        "DELETE FROM p12_bank_item_lock "
            + "WHERE bank_item_id = ? AND owner_id = ? AND category = ? AND unlock_at_ms <= ?";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, bankItemId);
      stmt.setLong(2, ownerId);
      stmt.setInt(3, category);
      stmt.setLong(4, nowMs);
      stmt.executeUpdate();
    }
  }

  private static LockRow readLockRow(Connection conn, long bankItemId) throws SQLException {
    if (bankItemId <= 0L) {
      return null;
    }
    String sql =
        "SELECT owner_id, category, unlock_at_ms FROM p12_bank_item_lock WHERE bank_item_id = ?";
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setLong(1, bankItemId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return new LockRow(rows.getLong(1), rows.getInt(2), rows.getLong(3));
      }
    }
  }

  private static void deleteLockById(Connection conn, long bankItemId) throws SQLException {
    String sql = "DELETE FROM p12_bank_item_lock WHERE bank_item_id = ?";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, bankItemId);
      stmt.executeUpdate();
    }
  }

  private static void insertOrReplaceLock(Connection conn, long bankItemId, LockRow lock)
      throws SQLException {
    String sql =
        "INSERT OR REPLACE INTO p12_bank_item_lock(bank_item_id, owner_id, category, unlock_at_ms) "
            + "VALUES(?, ?, ?, ?)";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, bankItemId);
      stmt.setLong(2, lock.ownerId());
      stmt.setInt(3, lock.category());
      stmt.setLong(4, lock.unlockAtMs());
      stmt.executeUpdate();
    }
  }
}

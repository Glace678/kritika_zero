/* 【模块职责】提供原子化背包槽位替换防线，在单一 WriteTxn(BEGIN IMMEDIATE) 内执行 DELETE+INSERT 并附带 SQLITE_BUSY 有界退避重试。
 * 【上游入口与下游输出】供 InventoryDao.put 次日 1 行委托及红队回归单测调用；下游通过 Database 与 WriteTxn 原子更新 character_inventory。
 * 【线程模型与不变量】无状态静态工具类，多线程并发安全；INSERT 遇 SQLITE_BUSY 时 DELETE 自动回滚，stackCount<=0 或 SQLITE_CONSTRAINT 立即失败不重试。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 SQL 列清单或重试策略后，执行 L099_AtomicInventorySlotGuardTest 核验零撕裂读、零重复行与零丢装备。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.IdentityHashMap;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.ThreadLocalRandom;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryDao;
import org.jfzr.feature.WriteTxn;
import org.sqlite.SQLiteErrorCode;
import org.sqlite.SQLiteException;

public final class L099_AtomicInventorySlotGuard {
  public static final int DEFAULT_MAX_ATTEMPTS = 8;
  public static final long DEFAULT_BASE_BACKOFF_MS = 5L;
  private static final long MAX_BACKOFF_MS = 100L;

  private static final String DELETE_SLOT_SQL =
      "DELETE FROM character_inventory WHERE character_id = ? AND slot_index = ?";
  private static final String INSERT_SLOT_SQL =
      "INSERT INTO character_inventory "
          + "(character_id, slot_key, slot_index, item_serial, item_serial_hi, "
          + "item_id, item_row_id, grade, durability, stack_count, equipped) "
          + "VALUES (?,?,?,?,?,?,?,?,?,?,0)";

  private L099_AtomicInventorySlotGuard() {}

  public static void putAtomic(
      Database db,
      long characterId,
      int slotIndex,
      long serial,
      long serialHi,
      String itemId,
      long rowId,
      String grade,
      double durability,
      int stackCount) {
    Objects.requireNonNull(db, "db");
    putAtomicWithOpener(
        db::open,
        DEFAULT_MAX_ATTEMPTS,
        DEFAULT_BASE_BACKOFF_MS,
        characterId,
        slotIndex,
        serial,
        serialHi,
        itemId,
        rowId,
        grade,
        durability,
        stackCount);
  }

  public static void putAtomicWithOpener(
      Callable<Connection> connectionOpener,
      int maxAttempts,
      long baseBackoffMs,
      long characterId,
      int slotIndex,
      long serial,
      long serialHi,
      String itemId,
      long rowId,
      String grade,
      double durability,
      int stackCount) {
    Objects.requireNonNull(connectionOpener, "connectionOpener");
    validateInputs(maxAttempts, baseBackoffMs, stackCount);
    Throwable lastBusy = null;
    for (int attempt = 1; attempt <= maxAttempts; attempt++) {
      try {
        executeAtomicReplace(
            connectionOpener,
            characterId,
            slotIndex,
            serial,
            serialHi,
            itemId,
            rowId,
            grade,
            durability,
            stackCount);
        return;
      } catch (SQLException sqlFailure) {
        if (!isSqliteBusy(sqlFailure)) {
          throw wrapWriteFailure(characterId, slotIndex, sqlFailure);
        }
        lastBusy = sqlFailure;
        if (attempt < maxAttempts) {
          sleepBackoff(attempt, baseBackoffMs);
        }
      } catch (RuntimeException runtimeFailure) {
        if (!isSqliteBusy(runtimeFailure)) {
          throw runtimeFailure;
        }
        lastBusy = runtimeFailure;
        if (attempt < maxAttempts) {
          sleepBackoff(attempt, baseBackoffMs);
        }
      } catch (Exception otherFailure) {
        if (!isSqliteBusy(otherFailure)) {
          throw wrapWriteFailure(characterId, slotIndex, otherFailure);
        }
        lastBusy = otherFailure;
        if (attempt < maxAttempts) {
          sleepBackoff(attempt, baseBackoffMs);
        }
      }
    }
    throw new IllegalStateException(
        "写入背包失败(重试耗尽): " + characterId + "/" + slotIndex, lastBusy);
  }

  private static void validateInputs(int maxAttempts, long baseBackoffMs, int stackCount) {
    if (stackCount <= 0) {
      throw new IllegalArgumentException("stackCount 必须大于 0: " + stackCount);
    }
    if (maxAttempts <= 0) {
      throw new IllegalArgumentException("maxAttempts 必须大于 0: " + maxAttempts);
    }
    if (baseBackoffMs < 0L) {
      throw new IllegalArgumentException("baseBackoffMs 不能为负: " + baseBackoffMs);
    }
  }

  private static void executeAtomicReplace(
      Callable<Connection> connectionOpener,
      long characterId,
      int slotIndex,
      long serial,
      long serialHi,
      String itemId,
      long rowId,
      String grade,
      double durability,
      int stackCount)
      throws Exception {
    try (Connection connection = connectionOpener.call();
        WriteTxn tx = WriteTxn.withFiveSecondWait(connection)) {
      deleteSlot(connection, characterId, slotIndex);
      insertSlot(
          connection,
          characterId,
          slotIndex,
          serial,
          serialHi,
          itemId,
          rowId,
          grade,
          durability,
          stackCount);
      tx.commit();
    }
  }

  private static void deleteSlot(Connection connection, long characterId, int slotIndex)
      throws SQLException {
    try (PreparedStatement deleteStmt = connection.prepareStatement(DELETE_SLOT_SQL)) {
      deleteStmt.setLong(1, characterId);
      deleteStmt.setInt(2, slotIndex);
      deleteStmt.executeUpdate();
    }
  }

  private static void insertSlot(
      Connection connection,
      long characterId,
      int slotIndex,
      long serial,
      long serialHi,
      String itemId,
      long rowId,
      String grade,
      double durability,
      int stackCount)
      throws SQLException {
    try (PreparedStatement insertStmt = connection.prepareStatement(INSERT_SLOT_SQL)) {
      insertStmt.setLong(1, characterId);
      insertStmt.setInt(2, InventoryDao.SLOT_KEY_BASE + slotIndex);
      insertStmt.setInt(3, slotIndex);
      insertStmt.setLong(4, serial);
      insertStmt.setLong(5, serialHi);
      insertStmt.setString(6, itemId);
      insertStmt.setLong(7, rowId);
      insertStmt.setString(8, grade);
      insertStmt.setDouble(9, durability);
      insertStmt.setInt(10, stackCount);
      insertStmt.executeUpdate();
    }
  }

  public static boolean isSqliteBusy(Throwable failure) {
    if (failure == null) {
      return false;
    }
    var visited = new IdentityHashMap<Throwable, Boolean>();
    return matchesBusyChain(failure, visited, 0);
  }

  private static boolean matchesBusyChain(
      Throwable current, IdentityHashMap<Throwable, Boolean> visited, int depth) {
    if (current == null || depth >= 16 || visited.put(current, Boolean.TRUE) != null) {
      return false;
    }
    if (matchesBusyCodeOrMessage(current)) {
      return true;
    }
    if (current instanceof SQLException sqlEx
        && matchesBusyChain(sqlEx.getNextException(), visited, depth + 1)) {
      return true;
    }
    return matchesBusyChain(current.getCause(), visited, depth + 1);
  }

  private static boolean matchesBusyCodeOrMessage(Throwable failure) {
    if (failure instanceof SQLException sqlEx) {
      int baseCode = sqlEx.getErrorCode() & 0xFF;
      if (baseCode == SQLiteErrorCode.SQLITE_BUSY.code
          || baseCode == SQLiteErrorCode.SQLITE_LOCKED.code) {
        return true;
      }
      if (sqlEx instanceof SQLiteException sqliteEx) {
        int resultBase = sqliteEx.getResultCode().code & 0xFF;
        if (resultBase == SQLiteErrorCode.SQLITE_BUSY.code
            || resultBase == SQLiteErrorCode.SQLITE_LOCKED.code) {
          return true;
        }
      }
    }
    String message = failure.getMessage();
    if (message == null) {
      return false;
    }
    String upper = message.toUpperCase(Locale.ROOT);
    return upper.contains("SQLITE_BUSY")
        || upper.contains("SQLITE_LOCKED")
        || upper.contains("DATABASE IS LOCKED")
        || upper.contains("DATABASE TABLE IS LOCKED");
  }

  private static void sleepBackoff(int attempt, long baseBackoffMs) {
    if (baseBackoffMs <= 0L) {
      return;
    }
    int shift = Math.min(attempt - 1, 6);
    long delay = Math.min(MAX_BACKOFF_MS, baseBackoffMs << shift);
    long jitter = ThreadLocalRandom.current().nextLong(0L, Math.max(1L, baseBackoffMs) + 1L);
    long sleepMs = Math.min(MAX_BACKOFF_MS, delay + jitter);
    try {
      Thread.sleep(sleepMs);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("等待 SQLite 写锁退避时被中断", interrupted);
    }
  }

  private static IllegalStateException wrapWriteFailure(
      long characterId, int slotIndex, Exception failure) {
    return new IllegalStateException("写入背包失败: " + characterId + "/" + slotIndex, failure);
  }
}

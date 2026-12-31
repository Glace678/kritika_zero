// 【模块职责】提供仓库物品锁校验、删物清锁、金币上界约束与无写锁分页读取防线胶囊。
// 【上游入口与下游输出】供 BankService 在既有 JDBC 连接内单行挂载，读写 p12_bank_item_lock 与只读查询 p8_bank_item。
// 【线程模型与不变量】所有校验在调用方事务内执行且不提交；未解锁活跃物品不可移取删，金币与单笔额严格不超过 0xFFFFFFFFL。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改锁语义或上界后运行 L087_BankLockBypassAndBoundTest 核对拒绝率与并发守恒。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.economy.BankService;

/**
 * Drop-in L087 security guard capsule for {@link BankService}.
 *
 * <p>All business rejections throw {@link IllegalArgumentException} so {@code BankSync.handle} maps
 * them directly to native bank failure replies without wrapping as {@link IllegalStateException}.
 */
public final class L087_BankLockAndBoundGuard {
  /** Upper bound aligned with native u32 BankSync.setBankGold clamping and postBankGold ledger. */
  public static final long MAX_BANK_GOLD = 0xFFFFFFFFL;

  private static final String LOCK_TABLE = "p12_bank_item_lock";
  private static final String BANK_ACCOUNT_TABLE = "p8_bank_account";
  private static final String BANK_ITEM_TABLE = "p8_bank_item";
  private static final int MAX_PAGE_COUNT = BankService.MAX_CAPACITY / BankService.SLOTS_PER_PAGE;

  private static final Set<Database> SCHEMA_READY =
      Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

  private L087_BankLockAndBoundGuard() {}

  /** Checks active bank item lock using current wall-clock time. */
  public static void requireItemNotLocked(
      Connection conn, long bankItemId, long ownerId, int category) throws SQLException {
    requireItemNotLocked(conn, bankItemId, ownerId, category, System.currentTimeMillis());
  }

  /**
   * Rejects withdraw, move, swap, or delete when an active lock row exists in {@code
   * p12_bank_item_lock}. Safely passes through when the lock table has not been created yet.
   */
  public static void requireItemNotLocked(
      Connection conn, long bankItemId, long ownerId, int category, long nowMs) throws SQLException {
    requireConnectionAndKeys(conn, bankItemId, ownerId, category);
    if (!tableExists(conn, LOCK_TABLE)) {
      return;
    }
    Long unlockAtMs = queryLockExpiry(conn, bankItemId, ownerId, category);
    if (unlockAtMs != null && unlockAtMs > nowMs) {
      throw new IllegalArgumentException(
          "Bank item is locked: bankItemId=" + bankItemId + ", unlockAtMs=" + unlockAtMs);
    }
  }

  /** Cleans up expired/stale lock row after item deletion using current wall-clock time. */
  public static int cleanupStaleLockOnDelete(
      Connection conn, long bankItemId, long ownerId, int category) throws SQLException {
    return cleanupStaleLockOnDelete(
        conn, bankItemId, ownerId, category, System.currentTimeMillis());
  }

  /**
   * Removes any expired/stale lock row belonging to a deleted bank item so no dangling locks remain
   * in {@code p12_bank_item_lock}. Refuses to delete an active lock ({@code unlock_at_ms > nowMs}).
   */
  public static int cleanupStaleLockOnDelete(
      Connection conn, long bankItemId, long ownerId, int category, long nowMs) throws SQLException {
    requireConnectionAndKeys(conn, bankItemId, ownerId, category);
    if (!tableExists(conn, LOCK_TABLE)) {
      return 0;
    }
    requireItemNotLocked(conn, bankItemId, ownerId, category, nowMs);
    String sql =
        "DELETE FROM p12_bank_item_lock "
            + "WHERE bank_item_id = ? AND owner_id = ? AND category = ? AND unlock_at_ms <= ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, bankItemId);
      ps.setLong(2, ownerId);
      ps.setInt(3, category);
      ps.setLong(4, nowMs);
      return ps.executeUpdate();
    }
  }

  /**
   * Validates a bank gold transfer delta and resulting balance against {@link #MAX_BANK_GOLD} so
   * {@code BankSync.setBankGold} never silently truncates and {@code postBankGold} never silently
   * skips double-entry ledger recording.
   *
   * @return validated resulting bank gold balance in {@code [0, MAX_BANK_GOLD]}
   */
  public static long validateBankGoldTransferAndCap(long currentBankGold, long bankDelta) {
    if (currentBankGold < 0L || currentBankGold > MAX_BANK_GOLD) {
      throw new IllegalArgumentException("Current bank gold out of bounds: " + currentBankGold);
    }
    if (bankDelta == 0L || bankDelta == Long.MIN_VALUE) {
      throw new IllegalArgumentException("Invalid bank gold delta");
    }
    long transferAmount = Math.abs(bankDelta);
    if (transferAmount > MAX_BANK_GOLD) {
      throw new IllegalArgumentException(
          "Bank gold transfer exceeds u32 upper bound: " + transferAmount);
    }
    if (bankDelta < 0L && currentBankGold < transferAmount) {
      throw new IllegalArgumentException("Insufficient bank gold");
    }
    long nextBankGold = Math.addExact(currentBankGold, bankDelta);
    if (nextBankGold < 0L || nextBankGold > MAX_BANK_GOLD) {
      throw new IllegalArgumentException(
          "Bank gold balance exceeds u32 upper bound: " + nextBankGold);
    }
    return nextBankGold;
  }

  /** Marks bank schema as initialized for this {@link Database} instance to skip repeated DDL. */
  public static void markSchemaReady(Database db) {
    if (db != null) {
      SCHEMA_READY.add(db);
    }
  }

  /** Returns whether this {@link Database} instance has been marked schema-ready. */
  public static boolean isSchemaReady(Database db) {
    return db != null && SCHEMA_READY.contains(db);
  }

  /**
   * Reads a bank page without acquiring SQLite {@code BEGIN IMMEDIATE} write lock and without
   * executing {@code CREATE TABLE IF NOT EXISTS} DDL. Returns an empty list if bank tables or the
   * owner's {@code p8_bank_account} row have not yet been initialized.
   */
  public static List<BankService.BankItem> readPageWithoutWriteLock(
      Database db, long characterId, int category, int page) throws SQLException {
    if (db == null) {
      throw new IllegalArgumentException("Database is required");
    }
    if (page < 0 || page >= MAX_PAGE_COUNT) {
      throw new IllegalArgumentException("Invalid bank page");
    }
    if (category < 0 || category > 4) {
      throw new IllegalArgumentException("Invalid BankCategory: " + category);
    }
    try (Connection conn = db.open()) {
      if (!ensureBankTablesVisibleReadOnly(db, conn)) {
        return List.of();
      }
      long ownerId = resolveOwnerKey(conn, characterId, category);
      if (!hasBankAccountRow(conn, ownerId, category)) {
        return List.of();
      }
      return readBankPageRows(conn, ownerId, category, page);
    }
  }

  private static void requireConnectionAndKeys(
      Connection conn, long bankItemId, long ownerId, int category) {
    if (conn == null) {
      throw new IllegalArgumentException("JDBC connection is required");
    }
    if (bankItemId <= 0L || ownerId <= 0L || category < 0 || category > 4) {
      throw new IllegalArgumentException("Invalid bank lock key");
    }
  }

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static Long queryLockExpiry(
      Connection conn, long bankItemId, long ownerId, int category) throws SQLException {
    String sql =
        "SELECT unlock_at_ms FROM p12_bank_item_lock "
            + "WHERE bank_item_id = ? AND owner_id = ? AND category = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, bankItemId);
      ps.setLong(2, ownerId);
      ps.setInt(3, category);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : null;
      }
    }
  }

  private static boolean ensureBankTablesVisibleReadOnly(Database db, Connection conn)
      throws SQLException {
    if (SCHEMA_READY.contains(db)) {
      return true;
    }
    boolean ready = tableExists(conn, BANK_ACCOUNT_TABLE) && tableExists(conn, BANK_ITEM_TABLE);
    if (ready) {
      SCHEMA_READY.add(db);
    }
    return ready;
  }

  private static long resolveOwnerKey(Connection conn, long characterId, int category)
      throws SQLException {
    if (category == 0) {
      return characterId;
    }
    String sql = "SELECT account_id FROM game_character WHERE id = ? AND delete_at IS NULL";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalArgumentException("Unknown character");
        }
        return rs.getLong(1);
      }
    }
  }

  private static boolean hasBankAccountRow(Connection conn, long ownerId, int category)
      throws SQLException {
    String sql = "SELECT 1 FROM p8_bank_account WHERE owner_id = ? AND category = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, ownerId);
      ps.setInt(2, category);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static List<BankService.BankItem> readBankPageRows(
      Connection conn, long ownerId, int category, int page) throws SQLException {
    String sql =
        "SELECT id, page, slot, item_row_id, item_id, stack_count, enhance_level, "
            + "grade, durability, option_choice "
            + "FROM p8_bank_item WHERE owner_id = ? AND category = ? AND page = ? ORDER BY slot";
    var items = new ArrayList<BankService.BankItem>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, ownerId);
      ps.setInt(2, category);
      ps.setInt(3, page);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          items.add(mapBankItem(rs));
        }
      }
    }
    return List.copyOf(items);
  }

  private static BankService.BankItem mapBankItem(ResultSet rs) throws SQLException {
    return new BankService.BankItem(
        rs.getLong(1),
        rs.getInt(2),
        rs.getInt(3),
        rs.getLong(4),
        rs.getString(5),
        rs.getInt(6),
        rs.getInt(7),
        rs.getString(8),
        rs.getDouble(9),
        rs.getString(10));
  }
}

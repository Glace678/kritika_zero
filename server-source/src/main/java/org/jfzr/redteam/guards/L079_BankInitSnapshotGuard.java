// 【模块职责】在单一 SQLite WAL 只读事务快照内原子加载金库账户状态与第 0 页物品列表。
// 【上游入口与下游输出】供 BankSync.initializeBank 接线调用；只读查询 game_character、p8_bank_account 与 p8_bank_item。
// 【线程模型与不变量】通过 BEGIN DEFERRED 建立单事务 WAL 快照隔离，绝不申请写锁；同一次调用内 totalItems 与 page0Items 严格来自同一提交版本。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 L079_BankInitSnapshotGuardTest 验证高并发写入下撕裂数为 0 及未建表/未建行回退。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.jfzr.data.Database;
import org.jfzr.economy.BankService;

/**
 * Single-transaction WAL read-snapshot guard for bank initialization.
 *
 * <p>Eliminates snapshot tearing between {@code BankService.initialize} and {@code
 * BankService.pageItems(..., 0)} by reading ownerKey, account state, total item count, and page-0
 * items inside one {@code BEGIN DEFERRED} read-only SQLite transaction.
 */
public final class L079_BankInitSnapshotGuard {
  private static final int MIN_CATEGORY = 0;
  private static final int MAX_CATEGORY = 4;
  private static final long DEFAULT_GOLD = 0L;

  public record BankInitSnapshot(
      long ownerId,
      int category,
      int capacity,
      long gold,
      int totalItems,
      List<BankService.BankItem> page0Items) {
    public BankInitSnapshot {
      page0Items = page0Items == null ? List.of() : List.copyOf(page0Items);
    }
  }

  private record AccountRow(int capacity, long gold) {}

  private L079_BankInitSnapshotGuard() {}

  /**
   * Loads a point-in-time consistent initialization snapshot for the given character and bank
   * category using a single SQLite {@code BEGIN DEFERRED} read transaction.
   */
  public static BankInitSnapshot loadAtomicInitSnapshot(
      Database db, long characterId, int category) throws SQLException {
    Objects.requireNonNull(db, "db");
    if (category < MIN_CATEGORY || category > MAX_CATEGORY) {
      throw new IllegalArgumentException("Invalid BankCategory: " + category);
    }

    try (Connection connection = db.open();
        Statement tx = connection.createStatement()) {
      tx.execute("BEGIN DEFERRED");
      try {
        BankInitSnapshot snapshot = readSnapshot(connection, characterId, category);
        tx.execute("COMMIT");
        return snapshot;
      } catch (Exception | Error original) {
        rollbackQuietly(tx, original);
        throw original;
      }
    }
  }

  private static BankInitSnapshot readSnapshot(
      Connection connection, long characterId, int category) throws SQLException {
    long ownerId = resolveOwnerKey(connection, characterId, category);
    AccountRow account = loadAccountOrDefault(connection, ownerId, category);
    if (!tableExists(connection, "p8_bank_item")) {
      return new BankInitSnapshot(
          ownerId, category, account.capacity(), account.gold(), 0, List.of());
    }
    int totalItems = countTotalItems(connection, ownerId, category);
    List<BankService.BankItem> page0Items = readPage0Items(connection, ownerId, category);
    return new BankInitSnapshot(
        ownerId, category, account.capacity(), account.gold(), totalItems, page0Items);
  }

  private static long resolveOwnerKey(Connection connection, long characterId, int category)
      throws SQLException {
    if (category == 0) {
      return characterId;
    }
    String sql = "SELECT account_id FROM game_character WHERE id=? AND delete_at IS NULL";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, characterId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown character");
        }
        return rows.getLong(1);
      }
    }
  }

  private static AccountRow loadAccountOrDefault(
      Connection connection, long ownerId, int category) throws SQLException {
    if (!tableExists(connection, "p8_bank_account")) {
      return new AccountRow(BankService.DEFAULT_CAPACITY, DEFAULT_GOLD);
    }
    String sql = "SELECT capacity, gold FROM p8_bank_account WHERE owner_id=? AND category=?";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, ownerId);
      query.setInt(2, category);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          return new AccountRow(BankService.DEFAULT_CAPACITY, DEFAULT_GOLD);
        }
        return new AccountRow(rows.getInt(1), rows.getLong(2));
      }
    }
  }

  private static int countTotalItems(Connection connection, long ownerId, int category)
      throws SQLException {
    String sql = "SELECT COUNT(*) FROM p8_bank_item WHERE owner_id=? AND category=?";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, ownerId);
      query.setInt(2, category);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  private static List<BankService.BankItem> readPage0Items(
      Connection connection, long ownerId, int category) throws SQLException {
    String sql =
        "SELECT id,page,slot,item_row_id,item_id,stack_count,enhance_level,grade,"
            + "durability,option_choice "
            + "FROM p8_bank_item WHERE owner_id=? AND category=? AND page=0 ORDER BY slot";
    var items = new ArrayList<BankService.BankItem>();
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, ownerId);
      query.setInt(2, category);
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          items.add(mapBankItem(rows));
        }
      }
    }
    return List.copyOf(items);
  }

  private static BankService.BankItem mapBankItem(ResultSet rows) throws SQLException {
    return new BankService.BankItem(
        rows.getLong(1),
        rows.getInt(2),
        rows.getInt(3),
        rows.getLong(4),
        rows.getString(5),
        rows.getInt(6),
        rows.getInt(7),
        rows.getString(8),
        rows.getDouble(9),
        rows.getString(10));
  }

  private static boolean tableExists(Connection connection, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setString(1, tableName);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static void rollbackQuietly(Statement tx, Throwable original) {
    try {
      tx.execute("ROLLBACK");
    } catch (SQLException rollbackFailure) {
      original.addSuppressed(rollbackFailure);
    }
  }
}

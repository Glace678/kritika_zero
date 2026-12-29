/* 【模块职责】维护全局单调递增的低 32 位物品序列号持久化状态，防止删装后 UID 回退撞号。
 * 【上游入口与下游输出】EquipmentMigration 启动建表；RewardInventory、InventoryBagStore 与 BuyBackService 在写事务内取号。
 * 【线程模型与不变量】须在调用方已持有的 SQLite 写事务内调用；序列严格单调递增，超过 0xFFFFFFFF 时拒绝分配。
 * 【安全修改指南（供人类与轻量 AI 阅读）】不向 character_inventory 增列或加外键；修改初始化来源时同步核对 SalvageSerialMonotonicRegression。
 */

package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.SQLException;
import org.jfzr.economy.zenith.StockIdentity;

public final class InventorySerialAllocator {
  private static final long BASE_FLOOR = 100_000L;
  private static final long MAX_LOW_SERIAL = 0xFFFFFFFFL;

  private static final String CREATE_TABLE = """
      CREATE TABLE IF NOT EXISTS item_serial_seq (
        id INTEGER PRIMARY KEY CHECK(id=1),
        next_serial INTEGER NOT NULL
      )
      """;
  private static final String MAX_INVENTORY = """
      SELECT COALESCE(MAX(item_serial), 0) FROM character_inventory
      WHERE COALESCE(item_serial_hi, 0) = 0
      """;
  private static final String MAX_SALVAGE = """
      SELECT COALESCE(MAX(item_serial), 0) FROM p14_salvage_recovery
      WHERE COALESCE(item_serial_hi, 0) = 0
      """;
  private static final String MAX_AUCTION = """
      SELECT COALESCE(MAX(item_uid), 0) FROM economy_auction_escrow
      WHERE (item_uid >> 32) = 0
      """;

  private InventorySerialAllocator() {}

  public static void ensureSchema(Connection connection) throws SQLException {
    try (var statement = connection.createStatement()) {
      statement.execute(CREATE_TABLE);
    }
    if (readCurrent(connection) != null) {
      return;
    }
    long initialNext = computeInitialNext(connection);
    try (var insert = connection.prepareStatement(
        "INSERT OR IGNORE INTO item_serial_seq(id, next_serial) VALUES(1, ?)")) {
      insert.setLong(1, initialNext);
      insert.executeUpdate();
    }
  }

  public static long nextLowSerial(Connection connection) throws SQLException {
    ensureSchema(connection);
    Long current = readCurrent(connection);
    if (current == null) {
      throw new SQLException("Inventory serial sequence row missing");
    }
    long serial = current;
    if (serial <= 0L || serial > MAX_LOW_SERIAL) {
      throw new IllegalArgumentException("Inventory serial limit");
    }
    try (var update = connection.prepareStatement(
        "UPDATE item_serial_seq SET next_serial=? WHERE id=1 AND next_serial=?")) {
      update.setLong(1, serial + 1L);
      update.setLong(2, serial);
      if (update.executeUpdate() != 1) {
        throw new SQLException("Inventory serial sequence update was not persisted");
      }
    }
    return serial;
  }

  private static Long readCurrent(Connection connection) throws SQLException {
    try (var statement = connection.createStatement();
        var rows = statement.executeQuery("SELECT next_serial FROM item_serial_seq WHERE id=1")) {
      return rows.next() ? rows.getLong(1) : null;
    }
  }

  private static long computeInitialNext(Connection connection) throws SQLException {
    long maxExisting = BASE_FLOOR;
    if (StockIdentity.table(connection, "character_inventory")) {
      maxExisting = Math.max(maxExisting, queryMax(connection, MAX_INVENTORY));
    }
    if (StockIdentity.table(connection, "p14_salvage_recovery")) {
      maxExisting = Math.max(maxExisting, queryMax(connection, MAX_SALVAGE));
    }
    if (StockIdentity.table(connection, "economy_auction_escrow")) {
      maxExisting = Math.max(maxExisting, queryMax(connection, MAX_AUCTION));
    }
    if (maxExisting >= MAX_LOW_SERIAL) {
      return MAX_LOW_SERIAL + 1L;
    }
    return maxExisting + 1L;
  }

  private static long queryMax(Connection connection, String sql) throws SQLException {
    try (var statement = connection.createStatement();
        var rows = statement.executeQuery(sql)) {
      return rows.next() ? rows.getLong(1) : 0L;
    }
  }
}

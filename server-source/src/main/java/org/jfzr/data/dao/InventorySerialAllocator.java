/* 【模块职责】维护全局单调递增的低 32 位物品序列号持久化状态，并跨表探测 UID 占用防止删装或托管回退撞号。
 * 【上游入口与下游输出】EquipmentMigration 启动建表；RewardInventory、InventoryBagStore 与 BuyBackService 在写事务内取号与判重。
 * 【线程模型与不变量】须在调用方已持有的 SQLite 写事务内调用；序列严格单调递增且不低于现存表最大低位，超过 0xFFFFFFFF 时拒绝分配。
 * 【安全修改指南（供人类与轻量 AI 阅读）】不向 character_inventory 增列或加外键；同步核对 SalvageSerialMonotonicRegression 与 InventorySerialAllocationRegression。
 */

package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.economy.zenith.StockIdentity;

public final class InventorySerialAllocator {
  private static final long BASE_FLOOR = 0L;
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
      WHERE item_uid BETWEEN 1 AND 4294967295
      """;
  private static final String MAX_MERCHANT_SALE = """
      SELECT COALESCE(MAX(serial_lo), 0) FROM track2_merchant_sale
      WHERE COALESCE(serial_hi, 0) = 0
      """;
  private static final String INVENTORY_UID_EXISTS_SQL =
      "SELECT EXISTS(SELECT 1 FROM character_inventory WHERE COALESCE(item_serial_hi,0)=? AND item_serial=?)";
  private static final String ESCROW_UID_EXISTS_SQL =
      "SELECT EXISTS(SELECT 1 FROM economy_auction_escrow WHERE item_uid=?)";
  private static final String SALVAGE_UID_EXISTS_SQL =
      "SELECT EXISTS(SELECT 1 FROM p14_salvage_recovery WHERE COALESCE(item_serial_hi,0)=? AND item_serial=?)";
  private static final String MERCHANT_SALE_UID_EXISTS_SQL =
      "SELECT EXISTS(SELECT 1 FROM track2_merchant_sale WHERE COALESCE(serial_hi,0)=? AND serial_lo=?)";
  private static final String MERCHANT_SALE_OTHER_UID_EXISTS_SQL =
      "SELECT EXISTS(SELECT 1 FROM track2_merchant_sale WHERE COALESCE(serial_hi,0)=? AND serial_lo=? AND id<>?)";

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
    long liveFloor = computeLiveNext(connection);
    long serial = Math.max(current, liveFloor);
    if (serial <= 0L || serial > MAX_LOW_SERIAL) {
      throw new IllegalArgumentException("Inventory serial limit");
    }
    try (var update = connection.prepareStatement(
        "UPDATE item_serial_seq SET next_serial=? WHERE id=1 AND next_serial=?")) {
      update.setLong(1, serial + 1L);
      update.setLong(2, current);
      if (update.executeUpdate() != 1) {
        throw new SQLException("Inventory serial sequence update was not persisted");
      }
    }
    return serial;
  }

  public static boolean isUidOccupied(Connection connection, long serialHi, long serialLo)
      throws SQLException {
    return isUidOccupiedExcludingSale(connection, serialHi, serialLo, -1L);
  }

  public static boolean isUidOccupiedExcludingSale(
      Connection connection, long serialHi, long serialLo, long excludedSaleId) throws SQLException {
    if (StockIdentity.table(connection, "character_inventory")
        && existsByHiLo(connection, INVENTORY_UID_EXISTS_SQL, serialHi, serialLo)) {
      return true;
    }
    if (existsInEscrow(connection, serialHi, serialLo)) {
      return true;
    }
    if (StockIdentity.table(connection, "p14_salvage_recovery")
        && existsByHiLo(connection, SALVAGE_UID_EXISTS_SQL, serialHi, serialLo)) {
      return true;
    }
    return existsInMerchantSale(connection, serialHi, serialLo, excludedSaleId);
  }

  private static boolean existsByHiLo(
      Connection connection, String sql, long serialHi, long serialLo) throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setLong(1, serialHi);
      statement.setLong(2, serialLo);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next() && rows.getInt(1) != 0;
      }
    }
  }

  private static boolean existsInEscrow(Connection connection, long serialHi, long serialLo)
      throws SQLException {
    if (!StockIdentity.table(connection, "economy_auction_escrow")) {
      return false;
    }
    long uid = (serialHi << 32) | (serialLo & MAX_LOW_SERIAL);
    try (PreparedStatement statement = connection.prepareStatement(ESCROW_UID_EXISTS_SQL)) {
      statement.setLong(1, uid);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next() && rows.getInt(1) != 0;
      }
    }
  }

  private static boolean existsInMerchantSale(
      Connection connection, long serialHi, long serialLo, long excludedSaleId) throws SQLException {
    if (!StockIdentity.table(connection, "track2_merchant_sale")) {
      return false;
    }
    if (excludedSaleId < 0L) {
      return existsByHiLo(connection, MERCHANT_SALE_UID_EXISTS_SQL, serialHi, serialLo);
    }
    try (PreparedStatement statement =
        connection.prepareStatement(MERCHANT_SALE_OTHER_UID_EXISTS_SQL)) {
      statement.setLong(1, serialHi);
      statement.setLong(2, serialLo);
      statement.setLong(3, excludedSaleId);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next() && rows.getInt(1) != 0;
      }
    }
  }

  private static Long readCurrent(Connection connection) throws SQLException {
    try (var statement = connection.createStatement();
        var rows = statement.executeQuery("SELECT next_serial FROM item_serial_seq WHERE id=1")) {
      return rows.next() ? rows.getLong(1) : null;
    }
  }

  private static long computeInitialNext(Connection connection) throws SQLException {
    return Math.max(BASE_FLOOR + 1L, computeLiveNext(connection));
  }

  private static long computeLiveNext(Connection connection) throws SQLException {
    long maxExisting = 0L;
    if (StockIdentity.table(connection, "character_inventory")) {
      maxExisting = Math.max(maxExisting, queryMax(connection, MAX_INVENTORY));
    }
    if (StockIdentity.table(connection, "p14_salvage_recovery")) {
      maxExisting = Math.max(maxExisting, queryMax(connection, MAX_SALVAGE));
    }
    if (StockIdentity.table(connection, "economy_auction_escrow")) {
      maxExisting = Math.max(maxExisting, queryMax(connection, MAX_AUCTION));
    }
    if (StockIdentity.table(connection, "track2_merchant_sale")) {
      maxExisting = Math.max(maxExisting, queryMax(connection, MAX_MERCHANT_SALE));
    }
    if (maxExisting < 0L || maxExisting >= MAX_LOW_SERIAL) {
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

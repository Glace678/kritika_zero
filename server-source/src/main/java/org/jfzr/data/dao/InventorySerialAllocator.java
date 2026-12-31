/* 【模块职责】维护全局单调递增的低 32 位物品序列号持久化状态，并跨表探测 UID 占用防止删装或托管回退撞号。
 * 【上游入口与下游输出】EquipmentMigration 启动建表；RewardInventory、InventoryBagStore 与 BuyBackService 在写事务内取号与判重。
 * 【线程模型与不变量】须在调用方已持有的 SQLite 写事务内调用；序列严格单调递增且不低于现存表最大低位，超过 0xFFFFFFFF 时拒绝分配。
 * 【安全修改指南（供人类与轻量 AI 阅读）】不向 character_inventory 增列或加外键；同步核对 SalvageSerialMonotonicRegression、InventorySerialAllocationRegression 与 L131SerialAllocatorContractTest。
 */

package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.economy.TradeModels;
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
        AND item_serial BETWEEN 0 AND 4294967295
      """;
  private static final String MAX_INVENTORY_LEGACY = """
      SELECT COALESCE(MAX(item_serial), 0) FROM character_inventory
      WHERE item_serial BETWEEN 0 AND 4294967295
      """;
  private static final String MAX_SALVAGE = """
      SELECT COALESCE(MAX(item_serial), 0) FROM p14_salvage_recovery
      WHERE COALESCE(item_serial_hi, 0) = 0
        AND item_serial BETWEEN 0 AND 4294967295
      """;
  private static final String MAX_SALVAGE_LEGACY = """
      SELECT COALESCE(MAX(item_serial), 0) FROM p14_salvage_recovery
      WHERE item_serial BETWEEN 0 AND 4294967295
      """;
  private static final String MAX_AUCTION = """
      SELECT COALESCE(MAX(item_uid), 0) FROM economy_auction_escrow
      WHERE item_uid BETWEEN 0 AND 4294967295
      """;
  private static final String MAX_MAIL_ATTACHMENTS = """
      SELECT COALESCE(MAX(item_uid), 0) FROM mail_attachments
      WHERE item_uid BETWEEN 0 AND 4294967295
      """;
  private static final String MAX_TRADE_ESCROW = """
      SELECT COALESCE(MAX(item_uid), 0) FROM trade_escrow_items
      WHERE item_uid BETWEEN 0 AND 4294967295
      """;
  private static final String MAX_AUCTION_LISTINGS = """
      SELECT COALESCE(MAX(item_uid), 0) FROM auction_listings
      WHERE item_uid BETWEEN 0 AND 4294967295
      """;
  private static final String MAX_MERCHANT_SALE = """
      SELECT COALESCE(MAX(serial_lo), 0) FROM track2_merchant_sale
      WHERE was_full = 1 AND COALESCE(serial_hi, 0) = 0
        AND serial_lo BETWEEN 0 AND 4294967295
      """;
  private static final String MAX_PERMANENT_VEHICLE = """
      SELECT COALESCE(MAX(source_uid), 0) FROM p14_permanent_vehicle
      WHERE source_uid BETWEEN 0 AND 4294967295
      """;
  private static final String INVENTORY_UID_EXISTS_SQL =
      "SELECT EXISTS(SELECT 1 FROM character_inventory WHERE COALESCE(item_serial_hi,0)=? AND item_serial=?)";
  private static final String INVENTORY_UID_EXISTS_LEGACY_SQL =
      "SELECT EXISTS(SELECT 1 FROM character_inventory WHERE item_serial=?)";
  private static final String SALVAGE_UID_EXISTS_SQL =
      "SELECT EXISTS(SELECT 1 FROM p14_salvage_recovery WHERE COALESCE(item_serial_hi,0)=? AND item_serial=?)";
  private static final String SALVAGE_UID_EXISTS_LEGACY_SQL =
      "SELECT EXISTS(SELECT 1 FROM p14_salvage_recovery WHERE item_serial=?)";
  private static final String MERCHANT_SALE_UID_EXISTS_SQL =
      "SELECT EXISTS(SELECT 1 FROM track2_merchant_sale WHERE was_full=1 AND COALESCE(serial_hi,0)=? AND serial_lo=?)";
  private static final String MERCHANT_SALE_UID_EXISTS_EXCLUDING_SQL =
      "SELECT EXISTS(SELECT 1 FROM track2_merchant_sale WHERE was_full=1 AND COALESCE(serial_hi,0)=? AND serial_lo=? AND id<>?)";
  private static final String ESCROW_UID_EXISTS_SQL =
      "SELECT EXISTS(SELECT 1 FROM economy_auction_escrow WHERE item_uid=?)";
  private static final String MAIL_ATTACHMENT_UID_EXISTS_SQL =
      "SELECT EXISTS(SELECT 1 FROM mail_attachments WHERE state='HELD' AND item_uid=?)";
  private static final String TRADE_ESCROW_UID_EXISTS_SQL =
      "SELECT EXISTS(SELECT 1 FROM trade_escrow_items WHERE state='HELD' AND item_uid=?)";
  private static final String AUCTION_LISTING_UID_EXISTS_SQL =
      "SELECT EXISTS(SELECT 1 FROM auction_listings WHERE status='ACTIVE' AND item_uid=?)";
  private static final String PERMANENT_VEHICLE_UID_EXISTS_SQL =
      "SELECT EXISTS(SELECT 1 FROM p14_permanent_vehicle WHERE source_uid=?)";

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
    long nextValue = serial == MAX_LOW_SERIAL ? MAX_LOW_SERIAL + 1L : serial + 1L;
    try (var update = connection.prepareStatement(
        "UPDATE item_serial_seq SET next_serial=? WHERE id=1 AND next_serial=?")) {
      update.setLong(1, nextValue);
      update.setLong(2, current);
      if (update.executeUpdate() != 1) {
        throw new SQLException("Inventory serial sequence update was not persisted");
      }
    }
    return serial;
  }

  public static long allocateUniqueLowSerial(Connection connection) throws SQLException {
    long serial = nextLowSerial(connection);
    if (isUidOccupied(connection, 0L, serial)) {
      throw new IllegalStateException("Inventory serial already occupied: " + serial);
    }
    return serial;
  }

  public static long peekNextLowSerial(Connection connection) throws SQLException {
    long liveFloor = computeLiveNext(connection);
    Long current = StockIdentity.table(connection, "item_serial_seq") ? readCurrent(connection) : null;
    long candidate = current == null ? Math.max(BASE_FLOOR + 1L, liveFloor) : Math.max(current, liveFloor);
    if (candidate <= 0L || candidate > MAX_LOW_SERIAL) {
      throw new IllegalArgumentException("Inventory serial limit");
    }
    return candidate;
  }

  public static boolean isUidOccupied(Connection connection, long serialHi, long serialLo)
      throws SQLException {
    return isUidOccupied(connection, serialHi, serialLo, -1L);
  }

  public static boolean isUidOccupied(
      Connection connection, long serialHi, long serialLo, long excludeMerchantSaleId)
      throws SQLException {
    long normalizedLo = serialLo & MAX_LOW_SERIAL;
    if (existsByPair(connection, "character_inventory", INVENTORY_UID_EXISTS_SQL,
            INVENTORY_UID_EXISTS_LEGACY_SQL, serialHi, normalizedLo)
        || existsByPair(connection, "p14_salvage_recovery", SALVAGE_UID_EXISTS_SQL,
            SALVAGE_UID_EXISTS_LEGACY_SQL, serialHi, normalizedLo)
        || existsInMerchantSale(connection, serialHi, normalizedLo, excludeMerchantSaleId)) {
      return true;
    }
    long uid = (serialHi << 32) | normalizedLo;
    return existsByUid(connection, "economy_auction_escrow", ESCROW_UID_EXISTS_SQL, uid)
        || existsByUid(connection, "mail_attachments", MAIL_ATTACHMENT_UID_EXISTS_SQL, uid)
        || existsByUid(connection, "trade_escrow_items", TRADE_ESCROW_UID_EXISTS_SQL, uid)
        || existsByUid(connection, "auction_listings", AUCTION_LISTING_UID_EXISTS_SQL, uid)
        || existsByUid(connection, "p14_permanent_vehicle", PERMANENT_VEHICLE_UID_EXISTS_SQL, uid);
  }

  private static boolean existsByPair(
      Connection connection,
      String table,
      String sqlWithHi,
      String legacySql,
      long serialHi,
      long serialLo)
      throws SQLException {
    if (!StockIdentity.table(connection, table)) {
      return false;
    }
    if (!TradeModels.columnExists(connection, table, "item_serial_hi")) {
      if (serialHi != 0L) {
        return false;
      }
      return existsBySingleLong(connection, legacySql, serialLo);
    }
    try (PreparedStatement statement = connection.prepareStatement(sqlWithHi)) {
      statement.setLong(1, serialHi);
      statement.setLong(2, serialLo);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next() && rows.getInt(1) != 0;
      }
    }
  }

  private static boolean existsInMerchantSale(
      Connection connection, long serialHi, long serialLo, long excludeMerchantSaleId)
      throws SQLException {
    if (!StockIdentity.table(connection, "track2_merchant_sale")) {
      return false;
    }
    boolean exclude = excludeMerchantSaleId > 0L;
    String sql = exclude ? MERCHANT_SALE_UID_EXISTS_EXCLUDING_SQL : MERCHANT_SALE_UID_EXISTS_SQL;
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setLong(1, serialHi);
      statement.setLong(2, serialLo);
      if (exclude) {
        statement.setLong(3, excludeMerchantSaleId);
      }
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next() && rows.getInt(1) != 0;
      }
    }
  }

  private static boolean existsByUid(Connection connection, String table, String sql, long uid)
      throws SQLException {
    if (!StockIdentity.table(connection, table)) {
      return false;
    }
    return existsBySingleLong(connection, sql, uid);
  }

  private static boolean existsBySingleLong(Connection connection, String sql, long value)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setLong(1, value);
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
    maxExisting = Math.max(maxExisting,
        maxPairTableIfExists(connection, "character_inventory", MAX_INVENTORY, MAX_INVENTORY_LEGACY));
    maxExisting = Math.max(maxExisting,
        maxPairTableIfExists(connection, "p14_salvage_recovery", MAX_SALVAGE, MAX_SALVAGE_LEGACY));
    maxExisting = Math.max(maxExisting, maxIfTableExists(connection, "economy_auction_escrow", MAX_AUCTION));
    maxExisting = Math.max(maxExisting, maxIfTableExists(connection, "mail_attachments", MAX_MAIL_ATTACHMENTS));
    maxExisting = Math.max(maxExisting, maxIfTableExists(connection, "trade_escrow_items", MAX_TRADE_ESCROW));
    maxExisting = Math.max(maxExisting, maxIfTableExists(connection, "auction_listings", MAX_AUCTION_LISTINGS));
    maxExisting = Math.max(maxExisting, maxIfTableExists(connection, "track2_merchant_sale", MAX_MERCHANT_SALE));
    maxExisting = Math.max(maxExisting, maxIfTableExists(connection, "p14_permanent_vehicle", MAX_PERMANENT_VEHICLE));
    if (maxExisting < 0L || maxExisting >= MAX_LOW_SERIAL) {
      return MAX_LOW_SERIAL + 1L;
    }
    return maxExisting + 1L;
  }

  private static long maxPairTableIfExists(
      Connection connection, String table, String sqlWithHi, String legacySql)
      throws SQLException {
    if (!StockIdentity.table(connection, table)) {
      return 0L;
    }
    String sql = TradeModels.columnExists(connection, table, "item_serial_hi") ? sqlWithHi : legacySql;
    return queryMax(connection, sql);
  }

  private static long maxIfTableExists(Connection connection, String table, String sql)
      throws SQLException {
    if (!StockIdentity.table(connection, table)) {
      return 0L;
    }
    return queryMax(connection, sql);
  }

  private static long queryMax(Connection connection, String sql) throws SQLException {
    try (var statement = connection.createStatement();
        var rows = statement.executeQuery(sql)) {
      return rows.next() ? rows.getLong(1) : 0L;
    }
  }
}

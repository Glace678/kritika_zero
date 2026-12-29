/* 【模块职责】在已有写事务连接上安全分配低 32 位库存序列号并跨表探测 UID 占用。
 * 【上游入口与下游输出】RewardInventory 与 BuyBackService 传入写事务连接；读取 character_inventory 与按需存在的 economy_auction_escrow。
 * 【线程模型与不变量】依赖调用方持有的 BEGIN IMMEDIATE 写锁，禁止自开连接或提交；过滤 item_serial_hi=0 并校验 0xFFFFFFFFL 上界。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增物品托管表时同步纳入本分配器，并运行 ZenithLedgerRegression 与 InventorySerialAllocationRegression。
 */

package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;

public final class InventorySerialAllocator {
  private static final long MAX_LOW_SERIAL = 0xFFFFFFFFL;
  private static final String MAX_INVENTORY_LOW_SQL =
      "SELECT COALESCE(MAX(item_serial),0) FROM character_inventory WHERE COALESCE(item_serial_hi,0)=0";
  private static final String HAS_ESCROW_TABLE_SQL =
      "SELECT EXISTS(SELECT 1 FROM sqlite_master WHERE type='table' AND name='economy_auction_escrow')";
  private static final String MAX_ESCROW_LOW_SQL =
      "SELECT COALESCE(MAX(item_uid),0) FROM economy_auction_escrow WHERE item_uid BETWEEN 1 AND 4294967295";
  private static final String INVENTORY_UID_EXISTS_SQL =
      "SELECT EXISTS(SELECT 1 FROM character_inventory WHERE COALESCE(item_serial_hi,0)=? AND item_serial=?)";
  private static final String ESCROW_UID_EXISTS_SQL =
      "SELECT EXISTS(SELECT 1 FROM economy_auction_escrow WHERE item_uid=?)";

  private InventorySerialAllocator() {}

  public static long nextLowSerial(Connection connection) throws SQLException {
    long inventoryMax = queryLong(connection, MAX_INVENTORY_LOW_SQL);
    long escrowMax = hasEscrowTable(connection) ? queryLong(connection, MAX_ESCROW_LOW_SQL) : 0L;
    if (inventoryMax < 0 || escrowMax < 0) {
      throw new BusinessRejectionException("Inventory serial limit");
    }
    long currentMax = Math.max(inventoryMax, escrowMax);
    if (currentMax >= MAX_LOW_SERIAL) {
      throw new BusinessRejectionException("Inventory serial limit");
    }
    long next = currentMax + 1L;
    if (next <= 0 || next > MAX_LOW_SERIAL) {
      throw new BusinessRejectionException("Inventory serial limit");
    }
    return next;
  }

  public static boolean isUidOccupied(Connection connection, long serialHi, long serialLo)
      throws SQLException {
    if (existsInInventory(connection, serialHi, serialLo)) {
      return true;
    }
    if (!hasEscrowTable(connection)) {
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

  private static boolean existsInInventory(Connection connection, long serialHi, long serialLo)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(INVENTORY_UID_EXISTS_SQL)) {
      statement.setLong(1, serialHi);
      statement.setLong(2, serialLo);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next() && rows.getInt(1) != 0;
      }
    }
  }

  private static boolean hasEscrowTable(Connection connection) throws SQLException {
    return queryLong(connection, HAS_ESCROW_TABLE_SQL) != 0L;
  }

  private static long queryLong(Connection connection, String sql) throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(sql);
        ResultSet rows = statement.executeQuery()) {
      rows.next();
      return rows.getLong(1);
    }
  }
}

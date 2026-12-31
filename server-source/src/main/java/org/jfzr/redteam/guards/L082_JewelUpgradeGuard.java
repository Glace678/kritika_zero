/* 【模块职责】提供 L082 宝石升阶的单颗拆堆、CAS 扣减与过期过滤防御胶囊。
 * 【上下游】次日由 P12StockSaveBridge.upgradeJewel 接入，在调用方已有 SQLite 写事务内操作 character_inventory。
 * 【线程模型与不变量】无独立连接，依赖调用方 BEGIN IMMEDIATE/SAVEPOINT 事务；单次升阶仅消耗 1 颗未过期宝石，零负堆叠且满包整笔回滚。
 * 【修改指南】运行 org.jfzr.redteam.race.JewelImprintCraftRaceTest 校验拆堆、过期拒单、满包回滚与 32 线程并发互斥。
 */
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.data.dao.InventoryDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;

public final class L082_JewelUpgradeGuard {
  private static final long SPLIT_UID_FLOOR = 0x6000000000000000L;
  private static final AtomicLong UID_SEQUENCE = new AtomicLong(0L);
  private static final String JEWEL_LIKE = "item_id LIKE 'Jewel!_Tier!_%' ESCAPE '!'";
  private static final String UNEXPIRED_CLAUSE =
      " AND (COALESCE(expire_time,'')='' OR julianday(expire_time) > julianday('now'))";

  private L082_JewelUpgradeGuard() {}

  private record JewelRow(long rowId, long uid, int stackCount, int enhanceLevel) {}

  /**
   * Upgrades exactly one unexpired, unequipped jewel in the caller's active SQLite transaction.
   *
   * <ul>
   *   <li>If an unexpired jewel has {@code stack_count == 1}, upgrades it in-place with CAS guard.
   *   <li>If an unexpired jewel has {@code stack_count > 1}, decrements {@code stack_count} by 1
   *       via CAS and grants 1 new {@code Jewel_Tier_<tier>} in the same transaction.
   *   <li>If only expired jewels exist, rejects with {@link BusinessRejectionException}.
   *   <li>If no unequipped jewels exist at all, grants 1 fresh {@code Jewel_Tier_<tier>}.
   * </ul>
   */
  public static long upgradeSingleUnexpiredJewelInTx(
      Connection connection, int characterId, int tier) throws SQLException {
    if (connection == null || characterId <= 0 || tier <= 0) {
      throw new BusinessRejectionException("Invalid jewel upgrade parameters");
    }
    String nextItem = "Jewel_Tier_" + tier;
    boolean hasExpireTime = TradeModels.columnExists(connection, "character_inventory", "expire_time");
    JewelRow current = findUnequippedUnexpiredJewel(connection, characterId, hasExpireTime);
    if (current == null) {
      if (hasExpireTime && hasExpiredUnequippedJewel(connection, characterId)) {
        throw new BusinessRejectionException("Expired jewel cannot be upgraded");
      }
      return grantSingleJewelInTx(connection, characterId, nextItem, tier, 0);
    }
    if (current.stackCount() == 1) {
      upgradeSingleStackInPlace(connection, characterId, current, nextItem, hasExpireTime);
      return current.uid();
    }
    decrementStackByOneCas(connection, characterId, current, hasExpireTime);
    int nextEnhance = current.enhanceLevel() + 1;
    return grantSingleJewelInTx(connection, characterId, nextItem, tier, nextEnhance);
  }

  private static JewelRow findUnequippedUnexpiredJewel(
      Connection connection, int characterId, boolean hasExpireTime) throws SQLException {
    boolean hasEnhance = TradeModels.columnExists(connection, "character_inventory", "enhance_level");
    String enhanceExpr = hasEnhance ? "COALESCE(enhance_level, 0)" : "0";
    String expireFilter = hasExpireTime ? UNEXPIRED_CLAUSE : "";
    String sql =
        "SELECT id, item_serial, COALESCE(item_serial_hi, 0), stack_count, "
            + enhanceExpr
            + " FROM character_inventory WHERE character_id = ? AND "
            + JEWEL_LIKE
            + " AND equipped = 0 AND stack_count > 0"
            + expireFilter
            + " ORDER BY id ASC LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setInt(1, characterId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        long rowId = rows.getLong(1);
        long uid = readInventoryUid(rowId, rows.getLong(2), rows.getLong(3));
        int stackCount = rows.getInt(4);
        int enhanceLevel = rows.getInt(5);
        return new JewelRow(rowId, uid, stackCount, enhanceLevel);
      }
    }
  }

  private static boolean hasExpiredUnequippedJewel(Connection connection, int characterId)
      throws SQLException {
    String sql =
        "SELECT 1 FROM character_inventory WHERE character_id = ? AND "
            + JEWEL_LIKE
            + " AND equipped = 0 AND COALESCE(expire_time,'') <> '' "
            + "AND julianday(expire_time) <= julianday('now') LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setInt(1, characterId);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static void upgradeSingleStackInPlace(
      Connection connection,
      int characterId,
      JewelRow current,
      String nextItem,
      boolean hasExpireTime)
      throws SQLException {
    String expireFilter = hasExpireTime ? UNEXPIRED_CLAUSE : "";
    String sql =
        "UPDATE character_inventory SET item_id = ?, enhance_level = enhance_level + 1 "
            + "WHERE id = ? AND character_id = ? AND equipped = 0 AND stack_count = 1"
            + expireFilter;
    try (PreparedStatement update = connection.prepareStatement(sql)) {
      update.setString(1, nextItem);
      update.setLong(2, current.rowId());
      update.setInt(3, characterId);
      if (update.executeUpdate() != 1) {
        throw new BusinessRejectionException("Inventory jewel upgrade was not applied");
      }
    }
  }

  private static void decrementStackByOneCas(
      Connection connection, int characterId, JewelRow current, boolean hasExpireTime)
      throws SQLException {
    if (current.stackCount() <= 1) {
      throw new BusinessRejectionException("Invalid jewel stack count for split upgrade");
    }
    String expireFilter = hasExpireTime ? UNEXPIRED_CLAUSE : "";
    String sql =
        "UPDATE character_inventory SET stack_count = stack_count - 1 "
            + "WHERE id = ? AND character_id = ? AND equipped = 0 AND stack_count = ?"
            + expireFilter;
    try (PreparedStatement update = connection.prepareStatement(sql)) {
      update.setLong(1, current.rowId());
      update.setInt(2, characterId);
      update.setInt(3, current.stackCount());
      if (update.executeUpdate() != 1) {
        throw new BusinessRejectionException("Concurrent jewel stack modification detected");
      }
    }
  }

  private static long grantSingleJewelInTx(
      Connection connection, int characterId, String itemId, long itemRowId, int enhanceLevel)
      throws SQLException {
    boolean hasTab = TradeModels.columnExists(connection, "character_inventory", "tab");
    boolean hasEnhance = TradeModels.columnExists(connection, "character_inventory", "enhance_level");
    int effectiveTab = 0;
    int capacity = resolveTabCapacityInTx(connection, characterId, effectiveTab);
    int freeSlot = nextUnusedSlot(loadUsedSlots(connection, characterId, effectiveTab, hasTab), capacity);
    if (freeSlot < 0) {
      throw new BusinessRejectionException("Inventory full for character " + characterId);
    }
    long uid = allocateInventoryUidInTx(connection);
    insertJewelRow(connection, characterId, freeSlot, uid, itemId, itemRowId, enhanceLevel, hasTab, hasEnhance);
    return uid;
  }

  private static void insertJewelRow(
      Connection connection,
      int characterId,
      int freeSlot,
      long uid,
      String itemId,
      long itemRowId,
      int enhanceLevel,
      boolean hasTab,
      boolean hasEnhance)
      throws SQLException {
    String extraCols = (hasTab ? ", tab" : "") + (hasEnhance ? ", enhance_level" : "");
    String extraParams = (hasTab ? ", ?" : "") + (hasEnhance ? ", ?" : "");
    String sql =
        "INSERT INTO character_inventory "
            + "(character_id, slot_key, slot_index, item_serial, item_serial_hi, item_id, "
            + "item_row_id, grade, durability, stack_count, equipped"
            + extraCols
            + ") VALUES (?, ?, ?, ?, ?, ?, ?, 'RARE', 100.0, 1, 0"
            + extraParams
            + ")";
    try (PreparedStatement insert = connection.prepareStatement(sql)) {
      insert.setInt(1, characterId);
      insert.setInt(2, InventoryDao.SLOT_KEY_BASE + freeSlot);
      insert.setInt(3, freeSlot);
      insert.setLong(4, uid & 0xFFFFFFFFL);
      insert.setLong(5, (uid >>> 32) & 0xFFFFFFFFL);
      insert.setString(6, itemId);
      insert.setLong(7, itemRowId);
      int idx = 8;
      if (hasTab) {
        insert.setInt(idx++, 0);
      }
      if (hasEnhance) {
        insert.setInt(idx, enhanceLevel);
      }
      if (insert.executeUpdate() != 1) {
        throw new BusinessRejectionException("Inventory jewel grant was not applied");
      }
    }
  }

  private static Set<Integer> loadUsedSlots(
      Connection connection, int characterId, int tab, boolean hasTab) throws SQLException {
    Set<Integer> used = new HashSet<>();
    String sql =
        hasTab
            ? "SELECT slot_index FROM character_inventory WHERE character_id = ? AND tab = ? AND equipped = 0"
            : "SELECT slot_index FROM character_inventory WHERE character_id = ? AND equipped = 0";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setInt(1, characterId);
      if (hasTab) {
        query.setInt(2, tab);
      }
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          used.add(rows.getInt(1));
        }
      }
    }
    return used;
  }

  private static int nextUnusedSlot(Set<Integer> used, int capacity) {
    int limit = Math.max(0, capacity);
    for (int slot = 0; slot < limit; slot++) {
      if (!used.contains(slot)) {
        return slot;
      }
    }
    return -1;
  }

  private static int resolveTabCapacityInTx(Connection connection, int characterId, int tab)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "inventory_tab_map")) {
      return InventoryDao.SLOT_COUNT;
    }
    try {
      int capacity = InventoryCapacityDao.capacity(connection, characterId, tab);
      return capacity > 0 ? capacity : InventoryDao.SLOT_COUNT;
    } catch (SQLException failure) {
      throw failure;
    } catch (Exception failure) {
      throw new SQLException("Failed to resolve inventory capacity", failure);
    }
  }

  private static long allocateInventoryUidInTx(Connection connection) throws SQLException {
    long invMax = queryMaxInventoryUid(connection);
    long escrowMax = queryMaxEscrowUid(connection);
    long floor = Math.max(invMax, escrowMax);
    long next = UID_SEQUENCE.accumulateAndGet(floor, (cur, dbMax) -> Math.max(cur, dbMax) + 1L);
    if (next <= 0L || next >= SPLIT_UID_FLOOR) {
      throw new BusinessRejectionException("Inventory UID space exhausted");
    }
    return next;
  }

  private static long queryMaxInventoryUid(Connection connection) throws SQLException {
    boolean hasHi = TradeModels.columnExists(connection, "character_inventory", "item_serial_hi");
    String serialExpr =
        hasHi
            ? "COALESCE(NULLIF(((COALESCE(item_serial_hi,0) << 32) | (item_serial & 4294967295)), 0), id)"
            : "COALESCE(NULLIF((item_serial & 4294967295), 0), id)";
    String sql =
        "SELECT COALESCE(MAX(uid), 0) FROM (SELECT "
            + serialExpr
            + " AS uid FROM character_inventory) WHERE uid > 0 AND uid < ?";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, SPLIT_UID_FLOOR);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }

  private static long queryMaxEscrowUid(Connection connection) throws SQLException {
    if (!TradeModels.tableExists(connection, "economy_auction_escrow")) {
      return 0L;
    }
    String sql =
        "SELECT COALESCE(MAX(item_uid), 0) FROM economy_auction_escrow "
            + "WHERE item_uid > 0 AND item_uid < ?";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, SPLIT_UID_FLOOR);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }

  private static long readInventoryUid(long rowId, long serialLo, long serialHi) {
    long serial = (serialHi << 32) | (serialLo & 0xFFFFFFFFL);
    return serial != 0L ? serial : rowId;
  }
}

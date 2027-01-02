/* 【模块职责】提供 L065 宝石升阶的单颗拆堆、正槽隔离、过期拒单、托管核查与双式账本防御胶囊。
 * 【上下游】次日由 P12StockSaveBridge.upgradeJewel 接入，在调用方已有 SQLite 写事务内操作 character_inventory 与复式账本。
 * 【线程模型与不变量】不自建连接与事务，依赖调用方 BEGIN IMMEDIATE/SAVEPOINT；单次仅升阶 1 颗合法未托管正槽未过期宝石。
 * 【修改指南】运行 org.jfzr.redteam.fuzz.L065_JewelUpgradeStackGuardTest 验证拆堆、过期、负槽、托管、满包、账本与并发。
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
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.P12InventoryTransformService;

public final class L065_JewelUpgradeStackGuard {
  private static final long SPLIT_UID_FLOOR = 0x6000000000000000L;
  private static final AtomicLong UID_SEQUENCE = new AtomicLong(0L);
  private static final String LEDGER_REASON = "jewel_upgrade";
  private static final String JEWEL_LIKE = "item_id LIKE 'Jewel!_Tier!_%' ESCAPE '!'";
  private static final String UNEXPIRED_CLAUSE =
      " AND (COALESCE(expire_time,'')='' OR julianday(expire_time) > julianday('now'))";
  private static final String[] ESCROW_UID_TABLES = {
    "economy_auction_escrow", "auction_listings", "mail_attachments", "trade_escrow_items",
    "economy_escrow_enchants", "economy_escrow_pity", "economy_escrow_dye",
    "economy_escrow_instance_status", "economy_escrow_jewel_sockets",
    "economy_escrow_star_engrave", "economy_escrow_star_engrave_pieces",
    "economy_escrow_base_status", "economy_escrow_dice_reforge"
  };

  private L065_JewelUpgradeStackGuard() {}

  private record JewelRow(long rowId, String itemId, long uid, int stackCount, int enhanceLevel) {}

  private record SchemaFlags(
      boolean hasExpireTime, boolean hasEnhance, boolean hasTab, boolean hasIdentity) {}

  /** Upgrades one valid jewel in the caller's active SQLite write transaction. */
  public static long upgradeSingleValidJewelInTx(
      Connection connection, int characterId, int tier) throws SQLException {
    return upgradeSingleValidJewelInTx(connection, characterId, tier, null);
  }

  /**
   * Upgrades one valid, unexpired, unequipped, non-escrowed positive-slot jewel in the caller's
   * active SQLite write transaction and writes paired double-entry item postings when enabled.
   */
  public static long upgradeSingleValidJewelInTx(
      Connection connection, int characterId, int tier, UnifiedGameLedgerRepository journal)
      throws SQLException {
    if (connection == null || characterId <= 0 || tier <= 0) {
      throw new BusinessRejectionException("Invalid jewel upgrade parameters");
    }
    String nextItem = "Jewel_Tier_" + tier;
    SchemaFlags flags = inspectSchema(connection);
    JewelRow current = findUnequippedValidJewel(connection, characterId, flags);
    if (current == null) {
      return handleNoValidJewel(connection, characterId, tier, nextItem, flags, journal);
    }
    long sourceUid = flags.hasIdentity()
        ? StockIdentity.owned(connection, characterId, current.rowId())
        : current.uid();
    if (current.stackCount() == 1) {
      return upgradeSingleStack(connection, characterId, current, sourceUid, nextItem, flags, journal);
    }
    return splitAndUpgradeStack(connection, characterId, current, sourceUid, tier, nextItem, flags, journal);
  }

  private static SchemaFlags inspectSchema(Connection connection) throws SQLException {
    return new SchemaFlags(
        TradeModels.columnExists(connection, "character_inventory", "expire_time"),
        TradeModels.columnExists(connection, "character_inventory", "enhance_level"),
        TradeModels.columnExists(connection, "character_inventory", "tab"),
        StockIdentity.hasIdentityColumns(connection));
  }

  private static long handleNoValidJewel(
      Connection connection, int characterId, int tier, String nextItem,
      SchemaFlags flags, UnifiedGameLedgerRepository callerJournal) throws SQLException {
    if (flags.hasExpireTime() && hasExpiredPositiveSlotJewel(connection, characterId)) {
      throw new BusinessRejectionException("Expired jewel cannot be upgraded");
    }
    long targetUid = grantSingleJewelInTx(connection, characterId, nextItem, tier, 0, flags);
    if (flags.hasIdentity()) {
      StockIdentity.assertStack(connection, characterId, targetUid, nextItem, 1);
    }
    recordGrantOnly(connection, characterId, nextItem, targetUid, callerJournal, flags);
    return targetUid;
  }

  private static long upgradeSingleStack(
      Connection connection, int characterId, JewelRow current, long sourceUid,
      String nextItem, SchemaFlags flags, UnifiedGameLedgerRepository callerJournal)
      throws SQLException {
    upgradeSingleStackInPlace(connection, characterId, current, nextItem, flags);
    if (flags.hasIdentity()) {
      StockIdentity.assertStack(connection, characterId, sourceUid, nextItem, 1);
    }
    recordUpgradePair(
        connection, characterId, current.itemId(), sourceUid, 0L, nextItem, sourceUid, callerJournal, flags);
    return sourceUid;
  }

  private static long splitAndUpgradeStack(
      Connection connection, int characterId, JewelRow current, long sourceUid,
      int tier, String nextItem, SchemaFlags flags, UnifiedGameLedgerRepository callerJournal)
      throws SQLException {
    decrementStackByOneCas(connection, characterId, current, flags.hasExpireTime());
    int remainingAfter = current.stackCount() - 1;
    long targetUid =
        grantSingleJewelInTx(connection, characterId, nextItem, tier, current.enhanceLevel() + 1, flags);
    if (flags.hasIdentity()) {
      StockIdentity.assertStack(connection, characterId, sourceUid, current.itemId(), remainingAfter);
      StockIdentity.assertStack(connection, characterId, targetUid, nextItem, 1);
    }
    recordUpgradePair(
        connection, characterId, current.itemId(), sourceUid, remainingAfter,
        nextItem, targetUid, callerJournal, flags);
    return targetUid;
  }

  private static void recordGrantOnly(
      Connection connection, int characterId, String nextItem, long targetUid,
      UnifiedGameLedgerRepository callerJournal, SchemaFlags flags) throws SQLException {
    UnifiedGameLedgerRepository ledger = resolveJournal(connection, callerJournal, flags);
    if (ledger != null) {
      ledger.grant(characterId, LEDGER_REASON, UnifiedGameLedgerRepository.item(nextItem), targetUid, 1L, 1L);
    }
  }

  private static void recordUpgradePair(
      Connection connection, int characterId, String sourceItemId, long sourceUid,
      long remainingAfter, String nextItem, long targetUid,
      UnifiedGameLedgerRepository callerJournal, SchemaFlags flags) throws SQLException {
    UnifiedGameLedgerRepository ledger = resolveJournal(connection, callerJournal, flags);
    if (ledger != null) {
      ledger.consume(
          characterId, LEDGER_REASON, UnifiedGameLedgerRepository.item(sourceItemId),
          sourceUid, 1L, remainingAfter);
      ledger.grant(
          characterId, LEDGER_REASON, UnifiedGameLedgerRepository.item(nextItem), targetUid, 1L, 1L);
    }
  }

  private static UnifiedGameLedgerRepository resolveJournal(
      Connection connection, UnifiedGameLedgerRepository callerJournal, SchemaFlags flags)
      throws SQLException {
    if (callerJournal != null) {
      return callerJournal;
    }
    if (UnifiedGameLedgerRepository.enabled() && flags.hasIdentity()) {
      return new UnifiedGameLedgerRepository(
          connection, P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM, null);
    }
    return null;
  }

  private static JewelRow findUnequippedValidJewel(
      Connection connection, int characterId, SchemaFlags flags) throws SQLException {
    String enhanceExpr = flags.hasEnhance() ? "COALESCE(enhance_level, 0)" : "0";
    String expireFilter = flags.hasExpireTime() ? UNEXPIRED_CLAUSE : "";
    String sql =
        "SELECT id, item_id, item_serial, COALESCE(item_serial_hi, 0), stack_count, "
            + enhanceExpr
            + " FROM character_inventory WHERE character_id = ? AND "
            + JEWEL_LIKE
            + " AND equipped = 0 AND slot_index >= 0 AND stack_count > 0"
            + expireFilter
            + " ORDER BY id ASC LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setInt(1, characterId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        long rowId = rows.getLong(1);
        long uid = readInventoryUid(rowId, rows.getLong(3), rows.getLong(4));
        return new JewelRow(rowId, rows.getString(2), uid, rows.getInt(5), rows.getInt(6));
      }
    }
  }

  private static boolean hasExpiredPositiveSlotJewel(Connection connection, int characterId)
      throws SQLException {
    String sql =
        "SELECT 1 FROM character_inventory WHERE character_id = ? AND "
            + JEWEL_LIKE
            + " AND equipped = 0 AND slot_index >= 0 AND stack_count > 0 "
            + "AND COALESCE(expire_time,'') <> '' "
            + "AND julianday(expire_time) <= julianday('now') LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setInt(1, characterId);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static void upgradeSingleStackInPlace(
      Connection connection, int characterId, JewelRow current, String nextItem, SchemaFlags flags)
      throws SQLException {
    String enhanceSet = flags.hasEnhance() ? ", enhance_level = enhance_level + 1" : "";
    String expireFilter = flags.hasExpireTime() ? UNEXPIRED_CLAUSE : "";
    String sql =
        "UPDATE character_inventory SET item_id = ?"
            + enhanceSet
            + " WHERE id = ? AND character_id = ? AND equipped = 0 AND slot_index >= 0"
            + " AND stack_count = 1"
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
            + "WHERE id = ? AND character_id = ? AND equipped = 0 AND slot_index >= 0 "
            + "AND stack_count = ? AND stack_count > 1"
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
      Connection connection, int characterId, String itemId, long itemRowId,
      int enhanceLevel, SchemaFlags flags) throws SQLException {
    int capacity = resolveTabCapacityInTx(connection, characterId, 0);
    Set<Integer> used = loadUsedSlots(connection, characterId, 0, flags.hasTab());
    int freeSlot = nextUnusedSlot(used, capacity);
    if (freeSlot < 0) {
      throw new BusinessRejectionException("Inventory full for character " + characterId);
    }
    long uid = allocateInventoryUidInTx(connection, flags.hasIdentity());
    insertJewelRow(connection, characterId, freeSlot, uid, itemId, itemRowId, enhanceLevel, flags);
    return uid;
  }

  private static void insertJewelRow(
      Connection connection, int characterId, int freeSlot, long uid,
      String itemId, long itemRowId, int enhanceLevel, SchemaFlags flags) throws SQLException {
    String tabCol = flags.hasTab() ? ", tab" : "";
    String enhanceCol = flags.hasEnhance() ? ", enhance_level" : "";
    String tabParam = flags.hasTab() ? ", ?" : "";
    String enhanceParam = flags.hasEnhance() ? ", ?" : "";
    String sql =
        "INSERT INTO character_inventory "
            + "(character_id, slot_key, slot_index, item_serial, item_serial_hi, item_id, "
            + "item_row_id, grade, durability, stack_count, equipped"
            + tabCol + enhanceCol + ") VALUES (?, ?, ?, ?, ?, ?, ?, 'RARE', 100.0, 1, 0"
            + tabParam + enhanceParam + ")";
    try (PreparedStatement insert = connection.prepareStatement(sql)) {
      insert.setInt(1, characterId);
      insert.setInt(2, InventoryDao.SLOT_KEY_BASE + freeSlot);
      insert.setInt(3, freeSlot);
      insert.setLong(4, uid & 0xFFFFFFFFL);
      insert.setLong(5, (uid >>> 32) & 0xFFFFFFFFL);
      insert.setString(6, itemId);
      insert.setLong(7, itemRowId);
      int idx = 8;
      if (flags.hasTab()) {
        insert.setInt(idx++, 0);
      }
      if (flags.hasEnhance()) {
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
            ? "SELECT slot_index FROM character_inventory "
                + "WHERE character_id = ? AND tab = ? AND equipped = 0 AND slot_index >= 0"
            : "SELECT slot_index FROM character_inventory "
                + "WHERE character_id = ? AND equipped = 0 AND slot_index >= 0";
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

  private static long allocateInventoryUidInTx(Connection connection, boolean hasIdentity)
      throws SQLException {
    long floor = Math.max(queryMaxInventoryUid(connection), queryMaxEscrowUid(connection));
    long next = UID_SEQUENCE.accumulateAndGet(floor, (cur, dbMax) -> Math.max(cur, dbMax) + 1L);
    if (next <= 0L || next >= SPLIT_UID_FLOOR) {
      throw new BusinessRejectionException("Inventory UID space exhausted");
    }
    if (hasIdentity) {
      StockIdentity.verify(connection, next, 0);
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
    long maxUid = 0L;
    for (String table : ESCROW_UID_TABLES) {
      if (TradeModels.tableExists(connection, table)) {
        maxUid = Math.max(maxUid, queryMaxItemUid(connection, table));
      }
    }
    return maxUid;
  }

  private static long queryMaxItemUid(Connection connection, String table) throws SQLException {
    String sql =
        "SELECT COALESCE(MAX(item_uid), 0) FROM " + table + " WHERE item_uid > 0 AND item_uid < ?";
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

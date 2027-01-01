/* 【模块职责】读取原始库存槽位，执行出售与宝石/宠物物品入库。
 * 【上下游】P12StockSaveBridge 的现役业务和同包组件共同使用。
 * 【线程模型与不变量】接收已有事务；按原格子、价格、税率和 UID 规则处理，不创建新玩家资料。
 * 【修改指南】配对运行 ZenithLedgerRegression、库存与经济回归并核对隔离账本。
 */
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.data.dao.InventoryDao;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.data.dao.P12ContentCatalogDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12StockSaveBridge.InventorySlotSync;
import org.jfzr.feature.P12StockSaveBridge.Outcome;
import org.jfzr.feature.P12StockSaveBridge.StockActionResult;
import org.jfzr.feature.P12StockSaveBridge.SellItemRequest;

final class StockInventoryTransactions {
  private static final long SPLIT_UID_FLOOR = 0x6000000000000000L;
  private static final AtomicLong UID_SEQUENCE = new AtomicLong(0L);

  private StockInventoryTransactions() {}

  record GrantedItem(long uid, int tab, int slot) {}

  static long resolveSlot(
      P12WaveStateDao stateDao, int characterId, int tabIndex, int slotIndex) {
    if (!P12StockSaveBridge.isEnabled() || stateDao == null || characterId <= 0 || slotIndex < 0) {
      return -1L;
    }
    try (Connection connection = stateDao.database().open()) {
      if (!TradeModels.tableExists(connection, "character_inventory")) {
        return -1L;
      }
      boolean withTab = tabIndex >= 0 && StockLedgerRows.hasColumn(connection, "character_inventory", "tab");
      return findSlotUid(connection, characterId, tabIndex, slotIndex, withTab);
    } catch (SQLException failure) {
      org.slf4j.LoggerFactory.getLogger(StockInventoryTransactions.class)
          .warn("Unable to look up the stock inventory slot", failure);
      return -1L;
    }
  }

  private static long findSlotUid(Connection connection, int character, int tab, int slot, boolean withTab)
      throws SQLException {
    boolean hasItemInfo = TradeModels.tableExists(connection, "ItemInfo");
    boolean hasExpireTime = TradeModels.columnExists(connection, "character_inventory", "expire_time");
    String filter = withTab ? "AND v.tab=? " : "";
    String expireCol = hasExpireTime ? ",v.expire_time" : ",NULL";
    String itemCols = hasItemInfo ? ",i.BindType,i.InventoryTab" : ",NULL,NULL";
    String joinItemInfo =
        hasItemInfo ? "LEFT JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id " : "";
    String sql =
        "SELECT v.id,v.item_serial,COALESCE(v.item_serial_hi,0)"
            + expireCol
            + itemCols
            + " FROM character_inventory v "
            + joinItemInfo
            + "WHERE v.character_id=? "
            + filter
            + "AND v.slot_index=? AND v.equipped=0 LIMIT 2";
    try (var query = connection.prepareStatement(sql)) {
      query.setInt(1, character);
      int slotParameter = 2;
      if (withTab) {
        query.setInt(2, tab);
        slotParameter = 3;
      }
      query.setInt(slotParameter, slot);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return -1L;
        }
        long uid = readInventoryUid(rows);
        if (!isTradableSlotRow(rows, hasItemInfo, hasExpireTime)) {
          return -1L;
        }
        return rows.next() ? -1L : uid;
      }
    }
  }

  private static boolean isTradableSlotRow(
      ResultSet rows, boolean hasItemInfo, boolean hasExpireTime) throws SQLException {
    if (hasExpireTime) {
      String expireTime = rows.getString(4);
      if (expireTime != null && !expireTime.isBlank()) {
        return false;
      }
    }
    return !hasItemInfo || TradeModels.isTradable(rows.getString(5), rows.getString(6));
  }

  private static long readInventoryUid(ResultSet rows) throws SQLException {
    long serial = (rows.getLong(3) << 32) | (rows.getLong(2) & 0xFFFFFFFFL);
    return serial != 0L ? serial : rows.getLong(1);
  }

  static Set<Integer> loadUsedSlots(
      Connection connection, int characterId, int tab, boolean hasTab, Set<Long> excludeRowIds)
      throws SQLException {
    Set<Integer> used = new HashSet<>();
    String sql =
        hasTab
            ? "SELECT id, slot_index FROM character_inventory "
                + "WHERE character_id = ? AND tab = ? AND equipped = 0"
            : "SELECT id, slot_index FROM character_inventory "
                + "WHERE character_id = ? AND equipped = 0";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      if (hasTab) {
        statement.setInt(2, tab);
      }
      try (ResultSet rows = statement.executeQuery()) {
        readOccupiedSlots(rows, excludeRowIds, used);
      }
    }
    return used;
  }

  private static void readOccupiedSlots(ResultSet rows, Set<Long> excluded, Set<Integer> used)
      throws SQLException {
    while (rows.next()) {
      if (!excluded.contains(rows.getLong(1))) {
        used.add(rows.getInt(2));
      }
    }
  }

  static int nextUnusedSlot(Set<Integer> used) {
    return nextUnusedSlot(used, InventoryDao.SLOT_COUNT);
  }

  static int nextUnusedSlot(Set<Integer> used, int capacity) {
    int limit = Math.max(0, capacity);
    for (int slot = 0; slot < limit; slot++) {
      if (!used.contains(slot)) {
        return slot;
      }
    }
    return -1;
  }

  static StockActionResult executeInventoryBatchSaleInTx(
      Connection connection, int characterId, List<SellItemRequest> items, long nowMillis)
      throws SQLException {
    boolean hasTab = StockLedgerRows.hasColumn(connection, "character_inventory", "tab");
    var journal = new UnifiedGameLedgerRepository(connection, 0xFA1F, null);
    Set<Long> touched = new HashSet<>();
    List<InventorySlotSync> syncedSlots = new ArrayList<>(items.size());
    long totalGold = 0L;
    for (SellItemRequest req : items) {
      long pieceGold =
          executeSingleSlotSaleInTx(connection, characterId, req, hasTab, journal, touched, syncedSlots);
      try {
        totalGold = Math.addExact(totalGold, pieceGold);
      } catch (ArithmeticException overflow) {
        throw new BusinessRejectionException("Batch sale gold overflow");
      }
    }
    long[] after = StockLedgerRows.adjustCharacterWallet(connection, characterId, totalGold, 0L);
    StockIdentity.assertWallet(connection, characterId, after[0], after[1]);
    long nextGold = after[0];
    journal.grant(characterId, "shop", "GOLD", 0, totalGold, nextGold);
    StockLedgerRows.incrementProgressionInTx(
        connection, characterId, "shop_batch_sells", "SOLD", items.size(), nowMillis);
    return new StockActionResult(Outcome.COMMITTED, totalGold, nextGold, List.copyOf(syncedSlots));
  }

  private static long executeSingleSlotSaleInTx(
      Connection connection, int characterId, SellItemRequest req, boolean hasTab,
      UnifiedGameLedgerRepository journal, Set<Long> touched, List<InventorySlotSync> syncedSlots)
      throws SQLException {
    if (req == null || req.slotIndex() < 0 || req.count() < 0 || req.tabCategory() < -1
        || req.tabCategory() >= 0 && (!hasTab || req.count() == 0)) {
      throw new BusinessRejectionException("Invalid sell slot request");
    }
    boolean filterTab = hasTab && req.tabCategory() >= 0;
    boolean hasExpireTime = StockLedgerRows.hasColumn(connection, "character_inventory", "expire_time");
    String tabSelect = hasTab ? ", tab" : ", 0";
    String expireFilter =
        hasExpireTime
            ? " AND (COALESCE(expire_time,'')='' OR julianday(expire_time)>julianday('now'))"
            : "";
    String selectSql =
        filterTab
            ? "SELECT id, item_id, stack_count" + tabSelect + " FROM character_inventory "
                + "WHERE character_id = ? AND tab = ? AND slot_index = ? AND equipped = 0"
                + expireFilter + " LIMIT 2"
            : "SELECT id, item_id, stack_count" + tabSelect + " FROM character_inventory "
                + "WHERE character_id = ? AND slot_index = ? AND equipped = 0"
                + expireFilter + " LIMIT 2";
    long rowId;
    String itemId;
    int stackCount;
    int resolvedTab;
    try (PreparedStatement query = connection.prepareStatement(selectSql)) {
      query.setInt(1, characterId);
      if (filterTab) {
        query.setInt(2, req.tabCategory());
        query.setInt(3, req.slotIndex());
      } else {
        query.setInt(2, req.slotIndex());
      }
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException(
              "No sellable unequipped item at slot " + req.slotIndex());
        }
        rowId = rows.getLong(1);
        itemId = rows.getString(2);
        long quantity = rows.getLong(3);
        resolvedTab = rows.getInt(4);
        if (quantity < 1 || quantity > Integer.MAX_VALUE || rows.next() || !touched.add(rowId)) {
          throw new BusinessRejectionException("Ambiguous sale or invalid stack count");
        }
        stackCount = (int) quantity;
      }
    }
    int sellCount = req.count() > 0 ? req.count() : stackCount;
    if (sellCount > stackCount) {
      throw new BusinessRejectionException("Sell count exceeds stack size");
    }
    long unitPrice = resolveSafeSellPriceInTx(connection, itemId);
    long slotGold;
    try {
      slotGold = Math.multiplyExact(unitPrice, (long) sellCount);
    } catch (ArithmeticException overflow) {
      throw new BusinessRejectionException("Sale price arithmetic overflow");
    }
    long uid = StockIdentity.owned(connection, characterId, rowId);
    applyInventoryDeductionInTx(connection, characterId, rowId, stackCount, sellCount);
    StockIdentity.assertStack(connection, characterId, uid, itemId, stackCount - sellCount);
    journal.consume(characterId, "shop", UnifiedGameLedgerRepository.item(itemId),
        uid, sellCount, stackCount - sellCount);
    syncedSlots.add(new InventorySlotSync(resolvedTab, req.slotIndex(), 0));
    return slotGold;
  }

  private static long resolveSafeSellPriceInTx(Connection connection, String itemId)
      throws SQLException {
    Optional<P12ContentCatalogDao.ItemPriceRecord> priceRec =
        P12ContentCatalogDao.findItemPriceInConnection(connection, itemId);
    if (priceRec.isEmpty() || !priceRec.get().canSell() || priceRec.get().sellPrice() <= 0L) {
      throw new BusinessRejectionException("Item not sellable in catalog: " + itemId);
    }
    long unitPrice = priceRec.get().sellPrice();
    if (itemId != null && itemId.startsWith("P12_Pet_") && unitPrice > P12StockSaveBridge.PET_ADOPT_GOLD_COST) {
      throw new BusinessRejectionException("Synthetic pet sell arbitrage blocked");
    }
    if (itemId != null && itemId.startsWith("Jewel_Tier_")
        && unitPrice > P12StockSaveBridge.JEWEL_UPGRADE_GOLD_COST) {
      throw new BusinessRejectionException("Synthetic jewel sell arbitrage blocked");
    }
    var minUnitBuy = P12ContentCatalogDao.findMinUnitBuyGoldInConnection(connection, itemId);
    if (minUnitBuy.isPresent() && unitPrice > minUnitBuy.getAsLong()) {
      throw new BusinessRejectionException("Sell price exceeds shop buy price: " + itemId);
    }
    return unitPrice;
  }

  private static void applyInventoryDeductionInTx(
      Connection connection, int characterId, long rowId, int stackCount, int sellCount)
      throws SQLException {
    if (sellCount < stackCount) {
      String updateSql =
          "UPDATE character_inventory SET stack_count = stack_count - ? "
              + "WHERE id = ? AND character_id = ? AND equipped = 0 AND stack_count >= ?";
      try (PreparedStatement update = connection.prepareStatement(updateSql)) {
        update.setInt(1, sellCount);
        update.setLong(2, rowId);
        update.setInt(3, characterId);
        update.setInt(4, sellCount);
        if (update.executeUpdate() != 1) {
          throw new BusinessRejectionException("Concurrent stack modification on row " + rowId);
        }
      }
      return;
    }
    cleanupEquipmentAuxTablesInTx(connection, characterId, rowId);
    try (var clear = connection.prepareStatement("DELETE FROM economy_enhance_pity WHERE instance_id=?")) {
      clear.setLong(1, rowId);
      clear.executeUpdate();
    }
    String deleteSql =
        "DELETE FROM character_inventory WHERE id = ? AND character_id = ? AND equipped = 0";
    try (PreparedStatement delete = connection.prepareStatement(deleteSql)) {
      delete.setLong(1, rowId);
      delete.setInt(2, characterId);
      if (delete.executeUpdate() != 1) {
        throw new BusinessRejectionException("Item already sold or moved");
      }
    }
  }

  private static void cleanupEquipmentAuxTablesInTx(
      Connection connection, int characterId, long rowId) throws SQLException {
    if (TradeModels.tableExists(connection, "equipment_instance_status")) {
      try (PreparedStatement clean =
          connection.prepareStatement("DELETE FROM equipment_instance_status WHERE instance_id = ?")) {
        clean.setLong(1, rowId);
        clean.executeUpdate();
      }
    }
    if (TradeModels.tableExists(connection, "solo_enhance_blessing")) {
      try (PreparedStatement clean =
          connection.prepareStatement(
              "DELETE FROM solo_enhance_blessing WHERE instance_id = ? AND character_id = ?")) {
        clean.setLong(1, rowId);
        clean.setInt(2, characterId);
        clean.executeUpdate();
      }
    }
  }

  static long upgradeOrGrantJewelInTx(Connection connection, int characterId, int tier)
      throws SQLException {
    String nextItem = "Jewel_Tier_" + tier;
    var current = findUnequippedJewel(connection, characterId);
    if (current == null) {
      return grantInventoryItemInTx(connection, characterId, nextItem, tier, "RARE", 1);
    }
    String sql = "UPDATE character_inventory SET item_id=?, enhance_level=enhance_level+1 "
        + "WHERE id=? AND character_id=? AND equipped=0";
    try (var update = connection.prepareStatement(sql)) {
      update.setString(1, nextItem);
      update.setLong(2, current.row());
      update.setInt(3, characterId);
      if (update.executeUpdate() != 1) {
        throw new BusinessRejectionException("Inventory jewel upgrade was not applied");
      }
    }
    return current.uid();
  }

  private record Jewel(long row, long uid) {}

  private static Jewel findUnequippedJewel(Connection connection, int character) throws SQLException {
    // The underscores in authored item IDs are literal, not single-character wildcards.
    String sql = "SELECT id,item_serial,COALESCE(item_serial_hi,0) FROM character_inventory "
        + "WHERE character_id=? AND item_id LIKE 'Jewel!_Tier!_%' ESCAPE '!' AND equipped=0 LIMIT 1";
    try (var query = connection.prepareStatement(sql)) {
      query.setInt(1, character);
      try (var rows = query.executeQuery()) {
        return rows.next() ? new Jewel(rows.getLong(1), readInventoryUid(rows)) : null;
      }
    }
  }

  static long grantInventoryItemInTx(
      Connection connection,
      int characterId,
      String itemId,
      long itemRowId,
      String grade,
      int stackCount)
      throws SQLException {
    return grantInventoryItemWithSlotInTx(
            connection, characterId, itemId, itemRowId, grade, stackCount)
        .uid();
  }

  static GrantedItem grantInventoryItemWithSlotInTx(
      Connection connection,
      int characterId,
      String itemId,
      long itemRowId,
      String grade,
      int stackCount)
      throws SQLException {
    return grantInventoryItemWithSlotInTx(
        connection, characterId, itemId, itemRowId, grade, stackCount, 0, 0);
  }

  static GrantedItem grantInventoryItemWithSlotInTx(
      Connection connection,
      int characterId,
      String itemId,
      long itemRowId,
      String grade,
      int stackCount,
      int targetTab,
      int maxPossessionLimit)
      throws SQLException {
    int grantCount = Math.max(1, stackCount);
    if (targetTab < 0) {
      throw new BusinessRejectionException("Invalid inventory tab: " + targetTab);
    }
    if (maxPossessionLimit > 0) {
      long owned = countOwnedItemInTx(connection, characterId, itemId);
      long nextOwned;
      try {
        nextOwned = Math.addExact(owned, (long) grantCount);
      } catch (ArithmeticException overflow) {
        throw new BusinessRejectionException("Possession limit arithmetic overflow");
      }
      if (nextOwned > maxPossessionLimit) {
        throw new BusinessRejectionException(
            "Possession limit exceeded for item " + itemId + " (limit=" + maxPossessionLimit + ")");
      }
    }
    boolean hasTab = StockLedgerRows.hasColumn(connection, "character_inventory", "tab");
    int effectiveTab = hasTab ? targetTab : 0;
    int capacity = resolveTabCapacityInTx(connection, characterId, effectiveTab);
    int freeSlot =
        nextUnusedSlot(
            loadUsedSlots(connection, characterId, effectiveTab, hasTab, Set.of()), capacity);
    if (freeSlot < 0) {
      throw new BusinessRejectionException("Inventory full for character " + characterId);
    }
    long uid = allocateInventoryUidInTx(connection);
    long lo = uid & 0xFFFFFFFFL;
    long hi = (uid >>> 32) & 0xFFFFFFFFL;
    String tabColumn = hasTab ? ",tab" : "";
    String tabPlaceholder = hasTab ? ",?" : "";
    String insertSql =
        "INSERT INTO character_inventory "
            + "(character_id, slot_key, slot_index, item_serial, item_serial_hi, item_id, "
            + "item_row_id, grade, durability, stack_count, equipped" + tabColumn + ") "
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, 100.0, ?, 0" + tabPlaceholder + ")";
    try (PreparedStatement insert = connection.prepareStatement(insertSql)) {
      insert.setInt(1, characterId);
      insert.setInt(2, InventoryDao.SLOT_KEY_BASE + freeSlot);
      insert.setInt(3, freeSlot);
      insert.setLong(4, lo);
      insert.setLong(5, hi);
      insert.setString(6, itemId);
      insert.setLong(7, itemRowId);
      insert.setString(8, grade);
      insert.setInt(9, grantCount);
      if (hasTab) {
        insert.setInt(10, effectiveTab);
      }
      if (insert.executeUpdate() != 1) {
        throw new BusinessRejectionException("Inventory grant was not applied");
      }
    }
    return new GrantedItem(uid, effectiveTab, freeSlot);
  }

  private static long countOwnedItemInTx(Connection connection, int characterId, String itemId)
      throws SQLException {
    try {
      return RewardInventory.totalCount(connection, characterId, itemId);
    } catch (SQLException failure) {
      throw failure;
    } catch (Exception failure) {
      throw new SQLException("Failed to count owned items for item " + itemId, failure);
    }
  }

  static int resolveTabCapacityInTx(Connection connection, int characterId, int tab)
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
    long recoveryMax = queryMaxRecoveryUid(connection);
    long floor = Math.max(Math.max(invMax, escrowMax), recoveryMax);
    long next = advanceUidSequence(floor);
    syncItemSerialSeqInTx(connection, next);
    return next;
  }

  private static long advanceUidSequence(long floor) {
    try {
      return UID_SEQUENCE.accumulateAndGet(
          floor,
          (current, dbMax) -> {
            long candidate = Math.addExact(Math.max(current, dbMax), 1L);
            if (candidate <= 0L || candidate >= SPLIT_UID_FLOOR) {
              throw new BusinessRejectionException("Inventory UID space exhausted");
            }
            return candidate;
          });
    } catch (ArithmeticException overflow) {
      throw new BusinessRejectionException("Inventory UID space exhausted");
    }
  }

  private static long queryMaxInventoryUid(Connection connection) throws SQLException {
    boolean hasHi = StockLedgerRows.hasColumn(connection, "character_inventory", "item_serial_hi");
    String serialExpr =
        hasHi
            ? "COALESCE(NULLIF(((COALESCE(item_serial_hi,0) << 32) | (item_serial & 4294967295)), 0), id)"
            : "COALESCE(NULLIF((item_serial & 4294967295), 0), id)";
    String sql =
        "SELECT COALESCE(MAX(uid), 0) FROM (SELECT " + serialExpr + " AS uid FROM character_inventory) "
            + "WHERE uid > 0 AND uid < ?";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, SPLIT_UID_FLOOR);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }

  private static final String[] ESCROW_UID_TABLES = {
    "economy_auction_escrow",
    "auction_listings",
    "mail_attachments",
    "trade_escrow_items",
    "economy_escrow_enchants",
    "economy_escrow_pity",
    "economy_escrow_dye",
    "economy_escrow_instance_status",
    "economy_escrow_jewel_sockets",
    "economy_escrow_star_engrave",
    "economy_escrow_star_engrave_pieces",
    "economy_escrow_base_status",
    "economy_escrow_dice_reforge",
    "economy_escrow_given_name"
  };

  private static long queryMaxEscrowUid(Connection connection) throws SQLException {
    long maxUid = 0L;
    for (String table : ESCROW_UID_TABLES) {
      if (TradeModels.tableExists(connection, table)
          && TradeModels.columnExists(connection, table, "item_uid")) {
        maxUid = Math.max(maxUid, queryMaxBoundedColumn(connection, table, "item_uid"));
      }
    }
    return maxUid;
  }

  private static long queryMaxRecoveryUid(Connection connection) throws SQLException {
    long maxUid = queryMaxSerialPair(connection, "p14_salvage_recovery", "item_serial", "item_serial_hi");
    if (TradeModels.tableExists(connection, "p14_salvage_recovery")
        && TradeModels.columnExists(connection, "p14_salvage_recovery", "uid")) {
      maxUid = Math.max(maxUid, queryMaxBoundedColumn(connection, "p14_salvage_recovery", "uid"));
    }
    maxUid = Math.max(maxUid, queryMaxSerialPair(connection, "track2_merchant_sale", "serial_lo", "serial_hi"));
    if (TradeModels.tableExists(connection, "item_serial_seq")
        && TradeModels.columnExists(connection, "item_serial_seq", "next_serial")) {
      maxUid = Math.max(maxUid, queryMaxBoundedColumn(connection, "item_serial_seq", "next_serial"));
    }
    return maxUid;
  }

  private static long queryMaxSerialPair(
      Connection connection, String table, String loColumn, String hiColumn) throws SQLException {
    if (!TradeModels.tableExists(connection, table)
        || !TradeModels.columnExists(connection, table, loColumn)) {
      return 0L;
    }
    boolean hasHi = TradeModels.columnExists(connection, table, hiColumn);
    String serialExpr =
        hasHi
            ? "((COALESCE(" + hiColumn + ", 0) << 32) | (" + loColumn + " & 4294967295))"
            : "(" + loColumn + " & 4294967295)";
    String sql =
        "SELECT COALESCE(MAX(uid), 0) FROM (SELECT " + serialExpr + " AS uid FROM " + table + ") "
            + "WHERE uid > 0 AND uid < ?";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, SPLIT_UID_FLOOR);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }

  private static long queryMaxBoundedColumn(Connection connection, String table, String column)
      throws SQLException {
    String sql =
        "SELECT COALESCE(MAX(" + column + "), 0) FROM " + table + " WHERE " + column + " > 0 AND " + column + " < ?";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, SPLIT_UID_FLOOR);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }

  private static void syncItemSerialSeqInTx(Connection connection, long allocatedUid)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "item_serial_seq")
        || !TradeModels.columnExists(connection, "item_serial_seq", "id")
        || !TradeModels.columnExists(connection, "item_serial_seq", "next_serial")) {
      return;
    }
    long nextSerial = Math.addExact(allocatedUid, 1L);
    String upsertSql =
        "INSERT INTO item_serial_seq(id, next_serial) VALUES(1, ?) "
            + "ON CONFLICT(id) DO UPDATE SET next_serial = MAX(item_serial_seq.next_serial, excluded.next_serial)";
    try (PreparedStatement upsert = connection.prepareStatement(upsertSql)) {
      upsert.setLong(1, nextSerial);
      upsert.executeUpdate();
    }
  }
}

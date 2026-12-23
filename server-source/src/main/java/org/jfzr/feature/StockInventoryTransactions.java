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
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.dao.InventoryDao;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.data.dao.P12ContentCatalogDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12StockSaveBridge.Outcome;
import org.jfzr.feature.P12StockSaveBridge.StockActionResult;
import org.jfzr.feature.P12StockSaveBridge.SellItemRequest;

final class StockInventoryTransactions {
  private StockInventoryTransactions() {}

  private static final AtomicLong UID_SEQUENCE =
      new AtomicLong((System.currentTimeMillis() & 0x7FFFFFFFL) << 16);

  static long resolveSlot(
      P12WaveStateDao stateDao, int characterId, int tabIndex, int slotIndex) {
    if (!P12StockSaveBridge.isEnabled() || stateDao == null || characterId <= 0 || slotIndex < 0) {
      return -1L;
    }
    try (Connection connection = stateDao.database().open()) {
      if (!StockLedgerRows.hasStockTable(connection, "character_inventory")) {
        return -1L;
      }
      boolean filterTab = tabIndex >= 0 && StockLedgerRows.hasColumn(connection, "character_inventory", "tab");
      String sql =
          filterTab
              ? "SELECT id, item_serial, COALESCE(item_serial_hi, 0) FROM character_inventory "
                  + "WHERE character_id = ? AND tab = ? AND slot_index = ? AND equipped = 0 LIMIT 2"
              : "SELECT id, item_serial, COALESCE(item_serial_hi, 0) FROM character_inventory "
                  + "WHERE character_id = ? AND slot_index = ? AND equipped = 0 LIMIT 2";
      try (PreparedStatement statement = connection.prepareStatement(sql)) {
        statement.setInt(1, characterId);
        if (filterTab) {
          statement.setInt(2, tabIndex);
          statement.setInt(3, slotIndex);
        } else {
          statement.setInt(2, slotIndex);
        }
        try (ResultSet rows = statement.executeQuery()) {
          if (rows.next()) {
            long serial64 = (rows.getLong(3) << 32) | (rows.getLong(2) & 0xFFFFFFFFL);
            long uid = serial64 != 0L ? serial64 : rows.getLong(1);
            return rows.next() ? -1L : uid;
          }
        }
      }
    } catch (SQLException failure) {
      org.slf4j.LoggerFactory.getLogger(StockInventoryTransactions.class)
          .warn("Unable to look up the stock inventory slot", failure);
      return -1L;
    }
    return -1L;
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
        while (rows.next()) {
          if (!excludeRowIds.contains(rows.getLong(1))) {
            used.add(rows.getInt(2));
          }
        }
      }
    }
    return used;
  }

  static int nextUnusedSlot(Set<Integer> used) {
    for (int slot = 0; slot < InventoryDao.SLOT_COUNT; slot++) {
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
    long totalGold = 0L;
    for (SellItemRequest req : items) {
      long pieceGold = executeSingleSlotSaleInTx(connection, characterId, req, hasTab, journal, touched);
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
    return new StockActionResult(Outcome.COMMITTED, totalGold, nextGold);
  }

  private static long executeSingleSlotSaleInTx(
      Connection connection, int characterId, SellItemRequest req, boolean hasTab,
      UnifiedGameLedgerRepository journal, Set<Long> touched)
      throws SQLException {
    if (req == null || req.slotIndex() < 0 || req.count() < 0 || req.tabCategory() < -1
        || req.tabCategory() >= 0 && (!hasTab || req.count() == 0)) {
      throw new BusinessRejectionException("Invalid sell slot request");
    }
    boolean filterTab = hasTab && req.tabCategory() >= 0;
    String selectSql =
        filterTab
            ? "SELECT id, item_id, stack_count FROM character_inventory "
                + "WHERE character_id = ? AND tab = ? AND slot_index = ? AND equipped = 0 LIMIT 2"
            : "SELECT id, item_id, stack_count FROM character_inventory "
                + "WHERE character_id = ? AND slot_index = ? AND equipped = 0 LIMIT 2";
    long rowId;
    String itemId;
    int stackCount;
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
    if (itemId != null && itemId.startsWith("Jewel_Tier_") && unitPrice > P12StockSaveBridge.JEWEL_UPGRADE_GOLD_COST) {
      throw new BusinessRejectionException("Synthetic jewel sell arbitrage blocked");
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
    if (StockLedgerRows.hasStockTable(connection, "equipment_instance_status")) {
      try (PreparedStatement clean =
          connection.prepareStatement("DELETE FROM equipment_instance_status WHERE instance_id = ?")) {
        clean.setLong(1, rowId);
        clean.executeUpdate();
      }
    }
    if (StockLedgerRows.hasStockTable(connection, "solo_enhance_blessing")) {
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
    String findSql =
        "SELECT id, item_serial, COALESCE(item_serial_hi, 0) FROM character_inventory "
            + "WHERE character_id = ? AND item_id LIKE 'Jewel_Tier_%' AND equipped = 0 LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(findSql)) {
      query.setInt(1, characterId);
      try (ResultSet rows = query.executeQuery()) {
        if (rows.next()) {
          long rowId = rows.getLong(1);
          long uid = (rows.getLong(3) << 32) | (rows.getLong(2) & 0xFFFFFFFFL);
          try (PreparedStatement update =
              connection.prepareStatement(
                  "UPDATE character_inventory SET item_id = ?, enhance_level = enhance_level + 1 "
                      + "WHERE id = ? AND character_id = ?")) {
            update.setString(1, "Jewel_Tier_" + tier);
            update.setLong(2, rowId);
            update.setInt(3, characterId);
            update.executeUpdate();
          }
          return uid != 0L ? uid : rowId;
        }
      }
    }
    return grantInventoryItemInTx(connection, characterId, "Jewel_Tier_" + tier, tier, "RARE", 1);
  }

  static long grantInventoryItemInTx(
      Connection connection,
      int characterId,
      String itemId,
      long itemRowId,
      String grade,
      int stackCount)
      throws SQLException {
    boolean hasTab = StockLedgerRows.hasColumn(connection, "character_inventory", "tab");
    int freeSlot = nextUnusedSlot(loadUsedSlots(connection, characterId, 0, hasTab, Set.of()));
    if (freeSlot < 0) {
      throw new BusinessRejectionException("Inventory full for character " + characterId);
    }
    long uid = UID_SEQUENCE.incrementAndGet();
    long lo = uid & 0xFFFFFFFFL;
    long hi = (uid >>> 32) & 0xFFFFFFFFL;
    String insertSql =
        "INSERT INTO character_inventory "
            + "(character_id, slot_key, slot_index, item_serial, item_serial_hi, item_id, "
            + "item_row_id, grade, durability, stack_count, equipped) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, 100.0, ?, 0)";
    try (PreparedStatement insert = connection.prepareStatement(insertSql)) {
      insert.setInt(1, characterId);
      insert.setInt(2, InventoryDao.SLOT_KEY_BASE + freeSlot);
      insert.setInt(3, freeSlot);
      insert.setLong(4, lo);
      insert.setLong(5, hi);
      insert.setString(6, itemId);
      insert.setLong(7, itemRowId);
      insert.setString(8, grade);
      insert.setInt(9, Math.max(1, stackCount));
      insert.executeUpdate();
    }
    return uid;
  }
}

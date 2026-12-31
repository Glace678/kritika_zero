/* 【模块职责】处理库存重排与删除。
 * 【上游入口与下游输出】InventoryActions 提供角色、包裹以及槽数据，更新 character_inventory。
 * 【线程模型与不变量】同一事务验证槽上限并提交行更新，重复槽或行变化拒绝。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用重复槽、越界与残余数量反例；不要绕过容量校验。
 */

package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.WriteTxn;
import org.jfzr.protocol.InventoryActionCodec;
import org.jfzr.util.SlotKey;

public final class InventoryActionDao {
  private final Database database;

  public InventoryActionDao(Database inputDatabase) {
    this.database = inputDatabase;
  }

  public void rearrange(long characterId, int tab, List<InventoryActionCodec.Swap> swaps) {
    try (Connection connection = database.open(); WriteTxn tx = new WriteTxn(connection)) {
      requireTab(connection, tab);
      Map<Integer, Long> initial = inventorySlots(connection, characterId, tab);
      var arranged = new HashMap<>(initial);
      int capacity = InventoryCapacityDao.capacity(connection, characterId, tab);
      for (var swap : swaps) {
        checkSlot(swap.source(), capacity);
        checkSlot(swap.target(), capacity);
        swapSlots(arranged, swap.source(), swap.target());
      }
      updateMovedRows(connection, characterId, tab, initial, arranged);
      tx.commit();
    } catch (Exception failure) {
      throw new IllegalStateException("Inventory sort rolled back", failure);
    }
  }

  private static Map<Integer, Long> inventorySlots(Connection connection, long characterId, int tab)
      throws SQLException {
    String sql = "SELECT id,slot_index FROM character_inventory WHERE character_id=? AND tab=? AND equipped=0";
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, characterId);
      query.setInt(2, tab);
      try (var rows = query.executeQuery()) {
        return readSlots(rows);
      }
    }
  }

  private static Map<Integer, Long> readSlots(ResultSet rows) throws SQLException {
    var slots = new HashMap<Integer, Long>();
    while (rows.next()) {
      int slot = rows.getInt(2);
      if (slot >= 0 && slots.put(slot, rows.getLong(1)) != null) {
        throw new IllegalArgumentException("Duplicate inventory slot");
      }
    }
    return slots;
  }

  private static void swapSlots(Map<Integer, Long> slots, int source, int target) {
    Long from = slots.remove(source);
    Long to = slots.remove(target);
    if (from != null) {
      slots.put(target, from);
    }
    if (to != null) {
      slots.put(source, to);
    }
  }

  private static void updateMovedRows(Connection connection, long characterId, int tab,
      Map<Integer, Long> initial, Map<Integer, Long> arranged) throws SQLException {
    String sql = "UPDATE character_inventory SET slot_index=?,slot_key=? WHERE id=? AND"
        + " character_id=? AND tab=? AND equipped=0";
    try (var update = connection.prepareStatement(sql)) {
      for (var entry : arranged.entrySet()) {
        int slot = entry.getKey();
        long rowId = entry.getValue();
        if (entry.getValue().equals(initial.get(slot))) {
          continue;
        }
        update.setInt(1, slot);
        update.setInt(2, SlotKey.of(slot));
        update.setLong(3, rowId);
        update.setLong(4, characterId);
        update.setInt(5, tab);
        if (update.executeUpdate() != 1) {
          throw new IllegalStateException("Inventory row changed while sorting");
        }
      }
    }
  }

  private static void requireTab(Connection connection, int tab) throws SQLException {
    String sql = "SELECT 1 FROM inventory_tab_map WHERE tab_value=? AND code<>'PENDING'";
    try (var query = connection.prepareStatement(sql)) {
      query.setInt(1, tab);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown inventory tab");
        }
      }
    }
  }

  private static void checkSlot(int slot, int capacity) {
    if (slot < 0 || slot >= capacity) {
      throw new IllegalArgumentException("Slot outside inventory capacity");
    }
  }

  public static record Removal(String code, FeatureDb.InvRow before, int remaining) {
    public boolean ok() {
      return "SUCCESS".equals(this.code);
    }
  }

  public Removal remove(long characterId, String tabCode, int slot, int quantity) {
    if (quantity <= 0) {
      return new Removal("INVALID_QUANTITY", null, 0);
    }
    try (Connection connection = database.open(); WriteTxn tx = new WriteTxn(connection)) {
      DiscardTab tab = discardTab(connection, tabCode);
      if (tab == null) {
        return new Removal("INVALID_TAB", null, 0);
      }
      checkSlot(slot, InventoryCapacityDao.capacity(connection, characterId, tab.number()));
      DiscardableSlot item = readDiscardableSlot(connection, characterId, slot, tab.number());
      if (item == null) {
        return new Removal("NO_ITEM", null, 0);
      }
      var row = item.row();
      if ("AVATAR".equals(tab.scope()) || !tabCode.equals(item.inventoryTab()) || !item.permitsDiscard()) {
        return new Removal("CANNOT_DISCARD", row, row.count());
      }
      if (quantity > row.count()) {
        return new Removal("INVALID_QUANTITY", row, row.count());
      }
      int remaining = row.count() - quantity;
      if (remaining == 0) {
        deleteItemAuxRowsInTx(connection, characterId, row.id());
      }
      updateDiscardedStack(connection, remaining, row.id(), characterId, tab.number());
      tx.commit();
      return new Removal("SUCCESS", row, remaining);
    } catch (Exception failure) {
      throw new IllegalStateException("Inventory removal rolled back", failure);
    }
  }

  private record DiscardTab(int number, String scope) {}

  private static DiscardTab discardTab(Connection connection, String tabCode) throws SQLException {
    String sql = "SELECT tab_value,scope FROM inventory_tab_map WHERE code=? AND code<>'PENDING'";
    try (var query = connection.prepareStatement(sql)) {
      query.setString(1, tabCode);
      try (var rows = query.executeQuery()) {
        return rows.next() ? new DiscardTab(rows.getInt(1), rows.getString(2)) : null;
      }
    }
  }

  private static void updateDiscardedStack(Connection connection, int remaining, long rowId,
      long characterId, int tab) throws SQLException {
    if (remaining == 0) {
      cleanupInventoryAuxTablesInTx(connection, characterId, rowId);
    }
    String sql = remaining == 0
        ? "DELETE FROM character_inventory WHERE id=? AND character_id=? AND tab=? AND equipped=0"
        : "UPDATE character_inventory SET stack_count=? WHERE id=? AND character_id=? AND tab=? AND equipped=0";
    try (var update = connection.prepareStatement(sql)) {
      int field = 1;
      if (remaining > 0) {
        update.setInt(field++, remaining);
      }
      update.setLong(field++, rowId);
      update.setLong(field++, characterId);
      update.setInt(field, tab);
      if (update.executeUpdate() != 1) {
        throw new IllegalStateException("Removal row changed");
      }
    }
  }

  private static DiscardableSlot readDiscardableSlot(Connection connection, long characterId,
      int slot, int tab) throws SQLException {
    String sql = "SELECT v.id,v.item_row_id,v.item_id,v.stack_count,v.option_choice,i.Discardable,i.InventoryTab"
        + " FROM character_inventory v JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id"
        + " WHERE v.character_id=? AND v.tab=? AND v.slot_index=? AND v.equipped=0";
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, characterId);
      query.setInt(2, tab);
      query.setInt(3, slot);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        var row = FeatureDb.InvRow.fromBagResultSet(rows, tab, slot);
        var item = new DiscardableSlot(row, rows.getString(6), rows.getString(7));
        if (rows.next()) {
          throw new IllegalStateException("Duplicate inventory slot");
        }
        return item;
      }
    }
  }

  private static final int DEFAULT_QUEST_TAB = 4;
  private static final Set<String> FORBIDDEN_SELL_TABS = Set.of("QUEST_TAB", "PENDING");
  private static final Set<String> SELL_UNLOCKED_VALUES =
      Set.of("", "0", "false", "no", "n", "unlocked");
  private static final List<String> SELL_LOCK_COLUMNS =
      List.of("is_locked", "locked", "lock_state");

  /**
   * Enforces NPC sell eligibility (tab, {@code ItemInfo.InventoryTab}, and lock columns) inside an
   * active transaction without taking over pricing. Missing tables/columns are skipped safely.
   */
  public static void assertNpcSellEligibleInTx(
      Connection connection,
      long characterId,
      long inventoryRowId,
      int tab,
      long itemRowId,
      String itemId)
      throws SQLException {
    if (connection == null) {
      throw new BusinessRejectionException("Missing database connection for NPC sell eligibility");
    }
    assertSellableTabInTx(connection, tab);
    assertSellableItemTabInTx(connection, itemRowId, itemId);
    assertInventoryRowUnlockedInTx(connection, characterId, inventoryRowId);
  }

  private static void assertSellableTabInTx(Connection connection, int tab) throws SQLException {
    if (tab < 0) {
      throw new BusinessRejectionException("Invalid inventory tab for NPC sale: " + tab);
    }
    String mappedCode = lookupInventoryTabCode(connection, tab);
    if (isForbiddenSellTabCode(mappedCode)) {
      throw new BusinessRejectionException("Forbidden inventory tab for NPC sale: " + mappedCode);
    }
    if (tab == DEFAULT_QUEST_TAB && (mappedCode == null || mappedCode.isBlank())) {
      throw new BusinessRejectionException("Default QUEST_TAB (tab=4) cannot be sold");
    }
  }

  private static String lookupInventoryTabCode(Connection connection, int tab) throws SQLException {
    if (!TradeModels.tableExists(connection, "inventory_tab_map")
        || !TradeModels.columnExists(connection, "inventory_tab_map", "tab_value")
        || !TradeModels.columnExists(connection, "inventory_tab_map", "code")) {
      return null;
    }
    String sql = "SELECT code FROM inventory_tab_map WHERE tab_value = ? LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setInt(1, tab);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next() ? rows.getString(1) : null;
      }
    }
  }

  private static void assertSellableItemTabInTx(
      Connection connection, long itemRowId, String itemId) throws SQLException {
    if (!TradeModels.tableExists(connection, "ItemInfo")
        || !TradeModels.columnExists(connection, "ItemInfo", "InventoryTab")) {
      return;
    }
    String itemTab = lookupItemInfoInventoryTab(connection, itemRowId, itemId);
    if (isForbiddenSellTabCode(itemTab)) {
      throw new BusinessRejectionException("Item InventoryTab cannot be sold to NPC: " + itemTab);
    }
  }

  private static String lookupItemInfoInventoryTab(
      Connection connection, long itemRowId, String itemId) throws SQLException {
    if (itemRowId > 0L && TradeModels.columnExists(connection, "ItemInfo", "row_id")) {
      String sql = "SELECT InventoryTab FROM ItemInfo WHERE row_id = ? LIMIT 1";
      try (PreparedStatement query = connection.prepareStatement(sql)) {
        query.setLong(1, itemRowId);
        try (ResultSet rows = query.executeQuery()) {
          if (rows.next()) {
            return rows.getString(1);
          }
        }
      }
    }
    if (itemId == null || itemId.isBlank()
        || !TradeModels.columnExists(connection, "ItemInfo", "Id")) {
      return null;
    }
    String sql = "SELECT InventoryTab FROM ItemInfo WHERE Id = ? LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setString(1, itemId);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next() ? rows.getString(1) : null;
      }
    }
  }

  private static void assertInventoryRowUnlockedInTx(
      Connection connection, long characterId, long inventoryRowId) throws SQLException {
    if (!TradeModels.tableExists(connection, "character_inventory")) {
      return;
    }
    List<String> lockCols = new ArrayList<>(SELL_LOCK_COLUMNS.size());
    for (String column : SELL_LOCK_COLUMNS) {
      if (TradeModels.columnExists(connection, "character_inventory", column)) {
        lockCols.add(column);
      }
    }
    if (lockCols.isEmpty()) {
      return;
    }
    StringBuilder select = new StringBuilder("SELECT ");
    for (int i = 0; i < lockCols.size(); i++) {
      if (i > 0) {
        select.append(", ");
      }
      select.append("COALESCE(CAST(").append(lockCols.get(i)).append(" AS TEXT), '')");
    }
    select.append(" FROM character_inventory WHERE id = ? AND character_id = ? LIMIT 1");
    try (PreparedStatement query = connection.prepareStatement(select.toString())) {
      query.setLong(1, inventoryRowId);
      query.setLong(2, characterId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          return;
        }
        for (int i = 1; i <= lockCols.size(); i++) {
          if (isLockedSellValue(rows.getString(i))) {
            throw new BusinessRejectionException("Locked item cannot be sold to NPC");
          }
        }
      }
    }
  }

  private static boolean isForbiddenSellTabCode(String tabCode) {
    return tabCode != null
        && !tabCode.isBlank()
        && FORBIDDEN_SELL_TABS.contains(tabCode.trim().toUpperCase(Locale.ROOT));
  }

  private static boolean isLockedSellValue(String value) {
    if (value == null) {
      return false;
    }
    return !SELL_UNLOCKED_VALUES.contains(value.trim().toLowerCase(Locale.ROOT));
  }

  /**
   * Deletes all auxiliary item-instance rows for a full-stack removal inside an active transaction,
   * guarding each table with {@link TradeModels#tableExists} for minimal SQLite fixtures.
   */
  public static void deleteItemAuxRowsInTx(Connection connection, long characterId, long rowId)
      throws SQLException {
    cleanupInventoryAuxTablesInTx(connection, characterId, rowId);
    deleteEquipGivenNameRow(connection, characterId, rowId);
  }

  private static void deleteEquipGivenNameRow(
      Connection connection, long characterId, long rowId) throws SQLException {
    if (!TradeModels.tableExists(connection, "p12_equipment_given_name")
        || !TradeModels.tableExists(connection, "character_inventory")
        || !TradeModels.columnExists(connection, "character_inventory", "item_serial")) {
      return;
    }
    boolean hasSerialHi =
        TradeModels.columnExists(connection, "character_inventory", "item_serial_hi");
    String selectSql =
        "SELECT item_serial, "
            + (hasSerialHi ? "COALESCE(item_serial_hi, 0)" : "0")
            + " FROM character_inventory WHERE id = ? AND character_id = ? LIMIT 1";
    long fullSerial;
    try (PreparedStatement query = connection.prepareStatement(selectSql)) {
      query.setLong(1, rowId);
      query.setLong(2, characterId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          return;
        }
        fullSerial = (rows.getLong(1) & 0xFFFFFFFFL) | (rows.getLong(2) << 32);
      }
    }
    String deleteSql =
        "DELETE FROM p12_equipment_given_name WHERE character_id = ? AND item_serial = ?";
    try (PreparedStatement clean = connection.prepareStatement(deleteSql)) {
      clean.setLong(1, characterId);
      clean.setLong(2, fullSerial);
      clean.executeUpdate();
    }
  }

  private static void deleteAuxRowByKey(
      Connection connection, String table, String sql, long rowId) throws SQLException {
    if (!TradeModels.tableExists(connection, table)) {
      return;
    }
    try (var clean = connection.prepareStatement(sql)) {
      clean.setLong(1, rowId);
      clean.executeUpdate();
    }
  }

  private static void deleteBlessingRow(Connection connection, long characterId, long rowId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "solo_enhance_blessing")) {
      return;
    }
    String sql = "DELETE FROM solo_enhance_blessing WHERE instance_id = ? AND character_id = ?";
    try (var clean = connection.prepareStatement(sql)) {
      clean.setLong(1, rowId);
      clean.setLong(2, characterId);
      clean.executeUpdate();
    }
  }

  private record DiscardableSlot(FeatureDb.InvRow row, String discardable, String inventoryTab) {
    boolean permitsDiscard() {
      return discardable == null || discardable.isBlank()
          || "true".equalsIgnoreCase(discardable.trim()) || "1".equals(discardable.trim());
    }
  }

  public static final String CASH_OPTION_STATUS_SOURCE = "p12:cash_option";
  private static final String[][] AUX_BY_ID = {
    {"equipment_instance_status", "DELETE FROM equipment_instance_status WHERE instance_id = ?"},
    {"economy_enhance_pity", "DELETE FROM economy_enhance_pity WHERE instance_id = ?"},
    {"p3_dye", "DELETE FROM p3_dye WHERE instance = ?"},
    {"character_item_enchants", "DELETE FROM character_item_enchants WHERE inventory_id = ?"}
  };
  private static final String[][] AUX_BY_OWNER = {
    {"solo_enhance_blessing", "DELETE FROM solo_enhance_blessing WHERE character_id = ? AND instance_id = ?"},
    {"p12_item_jewel_sockets", "DELETE FROM p12_item_jewel_sockets WHERE character_id = ? AND item_row_id = ?"},
    {"p12_item_star_engrave", "DELETE FROM p12_item_star_engrave WHERE character_id = ? AND item_row_id = ?"},
    {"p12_item_star_engrave_pieces", "DELETE FROM p12_item_star_engrave_pieces WHERE character_id = ? AND item_row_id = ?"},
    {"p12_base_status_state", "DELETE FROM p12_base_status_state WHERE character_id = ? AND instance_id = ?"},
    {"p12_dice_reforge_state", "DELETE FROM p12_dice_reforge_state WHERE character_id = ? AND instance_id = ?"}
  };

  public record ConsumedItem(long rowId, String itemId, int tab, int slot, int remaining) {}

  public record CashOptionTarget(
      long instanceId, String itemId, int tab, int slot, boolean equipped) {}

  public record BankItemLock(long bankItemId, int page, int slot, long unlockAtMs) {
    public int linearSlot() {
      return page * 48 + slot;
    }
  }

  public static void ensureBankItemLockSchema(Connection connection) throws SQLException {
    try (var st = connection.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS p12_bank_item_lock ("
              + "bank_item_id INTEGER PRIMARY KEY, owner_id INTEGER NOT NULL, "
              + "category INTEGER NOT NULL, unlock_at_ms INTEGER NOT NULL)");
    }
  }

  public static List<BankItemLock> loadActiveBankLocks(
      Connection connection, long ownerId, int category, long nowMillis) throws SQLException {
    if (!TradeModels.tableExists(connection, "p12_bank_item_lock")
        || !TradeModels.tableExists(connection, "p8_bank_item")) {
      return List.of();
    }
    String sql =
        "SELECT b.id, b.page, b.slot, l.unlock_at_ms FROM p12_bank_item_lock l "
            + "JOIN p8_bank_item b ON b.id = l.bank_item_id "
            + "AND b.owner_id = l.owner_id AND b.category = l.category "
            + "WHERE l.owner_id = ? AND l.category = ? AND l.unlock_at_ms > ? "
            + "ORDER BY b.page, b.slot";
    List<BankItemLock> locks = new ArrayList<>();
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, ownerId);
      query.setInt(2, category);
      query.setLong(3, nowMillis);
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          locks.add(
              new BankItemLock(
                  rows.getLong(1), rows.getInt(2), rows.getInt(3), rows.getLong(4)));
        }
      }
    }
    return List.copyOf(locks);
  }

  public static void requireBankItemUnlockedInTx(
      Connection connection, long ownerId, int category, long bankItemId, long nowMillis)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "p12_bank_item_lock")) {
      return;
    }
    String sql =
        "SELECT unlock_at_ms FROM p12_bank_item_lock "
            + "WHERE bank_item_id = ? AND owner_id = ? AND category = ? LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, bankItemId);
      query.setLong(2, ownerId);
      query.setInt(3, category);
      try (ResultSet rows = query.executeQuery()) {
        if (rows.next() && rows.getLong(1) > nowMillis) {
          throw new IllegalArgumentException("Bank item is locked until " + rows.getLong(1));
        }
      }
    }
  }

  public static void deleteBankItemLockInTx(Connection connection, long bankItemId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "p12_bank_item_lock")) {
      return;
    }
    execUpdate(connection, "DELETE FROM p12_bank_item_lock WHERE bank_item_id = ?", bankItemId);
  }

  public static long unlockExpiredBankItemInTx(
      Connection connection, int characterId, int category, int page, int slot, long nowMillis)
      throws SQLException {
    if (characterId <= 0 || page < 0 || page >= 6 || slot < 0 || slot >= 48) {
      throw new BusinessRejectionException("Invalid bank slot coordinates");
    }
    if (!TradeModels.tableExists(connection, "p8_bank_item")
        || !TradeModels.tableExists(connection, "p12_bank_item_lock")) {
      throw new BusinessRejectionException("Bank lock tables unavailable");
    }
    long ownerId = resolveBankOwner(connection, characterId, category);
    long[] itemAndExpiry = findLockedBankItem(connection, ownerId, category, page, slot);
    if (itemAndExpiry[1] > nowMillis) {
      throw new BusinessRejectionException("Bank item lock has not expired");
    }
    execSingleUpdate(
        connection,
        "DELETE FROM p12_bank_item_lock "
            + "WHERE bank_item_id = ? AND owner_id = ? AND category = ? AND unlock_at_ms <= ?",
        "Bank item lock state changed concurrently",
        itemAndExpiry[0], ownerId, category, nowMillis);
    return itemAndExpiry[0];
  }

  private static long resolveBankOwner(Connection connection, int characterId, int category)
      throws SQLException {
    if (category < 0 || category > 4) {
      throw new BusinessRejectionException("Invalid bank category: " + category);
    }
    if (category == 0) {
      return characterId;
    }
    String sql = "SELECT account_id FROM game_character WHERE id = ? AND delete_at IS NULL";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setInt(1, characterId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Unknown bank character: " + characterId);
        }
        return rows.getLong(1);
      }
    }
  }

  private static long[] findLockedBankItem(
      Connection connection, long ownerId, int category, int page, int slot) throws SQLException {
    String sql =
        "SELECT b.id, l.unlock_at_ms FROM p8_bank_item b "
            + "JOIN p12_bank_item_lock l ON l.bank_item_id = b.id "
            + "AND l.owner_id = b.owner_id AND l.category = b.category "
            + "WHERE b.owner_id = ? AND b.category = ? AND b.page = ? AND b.slot = ?";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, ownerId);
      query.setInt(2, category);
      query.setInt(3, page);
      query.setInt(4, slot);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Locked bank item not found");
        }
        return new long[] {rows.getLong(1), rows.getLong(2)};
      }
    }
  }

  public static ConsumedItem consumeInventoryStackInTx(
      Connection connection, int characterId, int tab, int slot, int quantity) throws SQLException {
    if (characterId <= 0 || tab < 0 || slot < 0 || quantity <= 0
        || !TradeModels.tableExists(connection, "character_inventory")) {
      throw new BusinessRejectionException("Invalid inventory consumption state");
    }
    String sql =
        "SELECT id, item_id, stack_count FROM character_inventory "
            + "WHERE character_id = ? AND tab = ? AND slot_index = ? AND equipped = 0 LIMIT 2";
    long rowId;
    String itemId;
    int currentCount;
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setInt(1, characterId);
      query.setInt(2, tab);
      query.setInt(3, slot);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Consumed item slot is empty");
        }
        rowId = rows.getLong(1);
        itemId = rows.getString(2);
        currentCount = rows.getInt(3);
        if (rows.next() || currentCount < quantity) {
          throw new BusinessRejectionException("Insufficient item stack or ambiguous slot");
        }
      }
    }
    int remaining = currentCount - quantity;
    if (remaining > 0) {
      execSingleUpdate(
          connection,
          "UPDATE character_inventory SET stack_count = stack_count - ? "
              + "WHERE id = ? AND character_id = ? AND equipped = 0 AND stack_count >= ?",
          "Concurrent stack mutation on row " + rowId,
          quantity, rowId, characterId, quantity);
    } else {
      cleanupInventoryAuxTablesInTx(connection, characterId, rowId);
      execSingleUpdate(
          connection,
          "DELETE FROM character_inventory WHERE id = ? AND character_id = ? AND equipped = 0",
          "Depleted inventory row changed concurrently",
          rowId, characterId);
    }
    return new ConsumedItem(rowId, itemId, tab, slot, remaining);
  }

  private static void cleanupInventoryAuxTablesInTx(
      Connection connection, long characterId, long rowId) throws SQLException {
    for (String[] spec : AUX_BY_ID) {
      if (TradeModels.tableExists(connection, spec[0])) {
        execUpdate(connection, spec[1], rowId);
      }
    }
    for (String[] spec : AUX_BY_OWNER) {
      if (TradeModels.tableExists(connection, spec[0])) {
        execUpdate(connection, spec[1], characterId, rowId);
      }
    }
    deleteEquipGivenNameRow(connection, characterId, rowId);
    cleanupOrphanEquipGivenNamesInTx(connection, characterId);
  }

  private static void cleanupOrphanEquipGivenNamesInTx(Connection connection, long characterId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "p12_equipment_given_name")
        || !TradeModels.tableExists(connection, "character_inventory")
        || !TradeModels.columnExists(connection, "character_inventory", "item_serial")) {
      return;
    }
    boolean hasSerialHi =
        TradeModels.columnExists(connection, "character_inventory", "item_serial_hi");
    String serialExpr =
        hasSerialHi
            ? "((v.item_serial & 4294967295) | (COALESCE(v.item_serial_hi, 0) << 32))"
            : "(v.item_serial & 4294967295)";
    String sql =
        "DELETE FROM p12_equipment_given_name WHERE character_id = ? AND NOT EXISTS ("
            + "SELECT 1 FROM character_inventory v "
            + "WHERE v.character_id = p12_equipment_given_name.character_id "
            + "AND "
            + serialExpr
            + " = p12_equipment_given_name.item_serial)";
    execUpdate(connection, sql, characterId);
  }

  public static CashOptionTarget applyCashOptionStatusInTx(
      Connection connection,
      int characterId,
      long targetInstanceId,
      String cashOptionId,
      String statusKey,
      double statusValue)
      throws SQLException {
    if (characterId <= 0 || targetInstanceId <= 0L || cashOptionId == null || cashOptionId.isBlank()
        || statusKey == null || statusKey.isBlank() || !Double.isFinite(statusValue)
        || !TradeModels.tableExists(connection, "character_inventory")
        || !TradeModels.tableExists(connection, "equipment_instance_status")) {
      throw new BusinessRejectionException("Invalid cash option persistence state");
    }
    CashOptionTarget target = loadOwnedInventoryTarget(connection, characterId, targetInstanceId);
    execSingleUpdate(
        connection,
        "UPDATE character_inventory SET option_choice = ? WHERE id = ? AND character_id = ?",
        "Cash option target changed concurrently",
        cashOptionId, targetInstanceId, characterId);
    execUpdate(
        connection,
        "DELETE FROM equipment_instance_status WHERE instance_id = ? AND kind = 'STATUS' AND source = ?",
        targetInstanceId, CASH_OPTION_STATUS_SOURCE);
    ensureCashOptionStatusKeyUnoccupied(connection, targetInstanceId, statusKey);
    execSingleUpdate(
        connection,
        "INSERT INTO equipment_instance_status(instance_id, kind, status_key, value, source) "
            + "VALUES (?, 'STATUS', ?, ?, ?)",
        "Cash option status failed to persist",
        targetInstanceId, statusKey, statusValue, CASH_OPTION_STATUS_SOURCE);
    return target;
  }

  private static void ensureCashOptionStatusKeyUnoccupied(
      Connection connection, long instanceId, String statusKey) throws SQLException {
    String sql =
        "SELECT source FROM equipment_instance_status "
            + "WHERE instance_id = ? AND kind = 'STATUS' AND status_key = ? LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, instanceId);
      query.setString(2, statusKey);
      try (ResultSet rows = query.executeQuery()) {
        if (rows.next()) {
          throw new BusinessRejectionException(
              "Cash option status key occupied by another subsystem: " + rows.getString(1));
        }
      }
    }
  }

  private static CashOptionTarget loadOwnedInventoryTarget(
      Connection connection, int characterId, long instanceId) throws SQLException {
    String sql =
        "SELECT id, item_id, tab, slot_index, equipped FROM character_inventory "
            + "WHERE id = ? AND character_id = ? LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, instanceId);
      query.setInt(2, characterId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Target equipment not owned by character");
        }
        return new CashOptionTarget(
            rows.getLong(1), rows.getString(2), rows.getInt(3), rows.getInt(4), rows.getInt(5) != 0);
      }
    }
  }

  private static void execSingleUpdate(
      Connection connection, String sql, String rejectionMessage, Object... params)
      throws SQLException {
    if (execUpdate(connection, sql, params) != 1) {
      throw new BusinessRejectionException(rejectionMessage);
    }
  }

  private static int execUpdate(Connection connection, String sql, Object... params)
      throws SQLException {
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        stmt.setObject(i + 1, params[i]);
      }
      return stmt.executeUpdate();
    }
  }
}

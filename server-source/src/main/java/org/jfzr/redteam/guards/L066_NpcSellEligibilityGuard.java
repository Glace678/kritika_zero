// 【模块职责】统一校验 NPC 出售槽位的页签、穿戴、锁定、过期、可售标志与单机价格回退资格。
// 【上游入口与下游输出】供 TownShopSync(0xBE87) 与 P12TownConvenienceService(0xFA1F) 在事务内调用；违规抛出 BusinessRejectionException，通过返回安全单价。
// 【线程模型与不变量】无状态纯事务内只读守卫，不改写钱包或背包；QUEST_TAB/PENDING/非正显式价/锁定/穿戴/过期 100% 拒绝且绝不触发 SoloEconomy.sell 兜底。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 build.py 并复跑 L066_ShopBuyBackSellFuzzTest 及 6 项既有商店回归。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.jfzr.balance.SoloEconomy;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;

/** Reusable in-transaction eligibility guard for NPC single and batch item sales. */
public final class L066_NpcSellEligibilityGuard {
  private static final int DEFAULT_QUEST_TAB = 4;
  private static final Set<String> FORBIDDEN_TABS = Set.of("QUEST_TAB", "PENDING");
  private static final Set<String> UNSELLABLE_FLAGS = Set.of("false", "no", "n", "0");
  private static final Set<String> UNLOCKED_VALUES = Set.of("", "0", "false", "no", "n", "unlocked");
  private static final List<String> LOCK_COLUMNS = List.of("is_locked", "locked", "lock_state");

  private record SlotSnapshot(
      long rowId,
      long itemRowId,
      String itemId,
      int tab,
      int stackCount,
      int equipped,
      boolean expired,
      String lockValue) {}

  private record ItemSnapshot(
      long rowId,
      String inventoryTab,
      String canSellFlag,
      String rawSellPrice,
      String priceCategory,
      String grade,
      int itemLevel) {}

  private L066_NpcSellEligibilityGuard() {}

  /**
   * Verifies that the target inventory slot is eligible to be sold to an NPC merchant.
   *
   * @return validated positive unit sell price in gold
   */
  public static long assertSellableSlotInTx(
      Connection connection,
      long characterId,
      int tab,
      int slotIndex,
      long itemRowId,
      boolean soloEnabled)
      throws SQLException {
    return assertSellableSlotInTx(connection, characterId, tab, slotIndex, itemRowId, 1, soloEnabled);
  }

  /**
   * Quantity-aware overload verifying slot eligibility and requested sell count within the same TX.
   *
   * @return validated positive unit sell price in gold
   */
  public static long assertSellableSlotInTx(
      Connection connection,
      long characterId,
      int tab,
      int slotIndex,
      long itemRowId,
      int sellCount,
      boolean soloEnabled)
      throws SQLException {
    validateInputs(connection, characterId, tab, slotIndex, sellCount);
    if (tab >= 0) {
      assertTabAllowed(connection, tab);
    }
    SlotSnapshot slot = loadSlot(connection, characterId, tab, slotIndex);
    assertSlotStateSellable(slot, itemRowId, sellCount);
    assertTabAllowed(connection, slot.tab());
    long effectiveRowId = itemRowId > 0L ? itemRowId : slot.itemRowId();
    ItemSnapshot item = loadItemMetadata(connection, effectiveRowId, slot.itemId());
    assertItemTabAllowed(connection, slot.tab(), item.inventoryTab());
    if (isUnsellableFlag(item.canSellFlag())) {
      throw new BusinessRejectionException("Item is marked unsellable in ItemInfo");
    }
    return resolveAndValidatePrice(item, soloEnabled);
  }

  private static void validateInputs(
      Connection connection, long characterId, int tab, int slotIndex, int sellCount) {
    if (connection == null) {
      throw new BusinessRejectionException("Missing database connection");
    }
    if (characterId <= 0L) {
      throw new BusinessRejectionException("Invalid character id");
    }
    if (tab < -1) {
      throw new BusinessRejectionException("Invalid inventory tab");
    }
    if (slotIndex < 0) {
      throw new BusinessRejectionException("Invalid inventory slot index");
    }
    if (sellCount <= 0) {
      throw new BusinessRejectionException("Sell quantity must be positive");
    }
  }

  private static void assertTabAllowed(Connection connection, int tab) throws SQLException {
    if (tab < 0) {
      throw new BusinessRejectionException("Invalid inventory tab");
    }
    String mappedCode = lookupTabCode(connection, tab);
    if (isForbiddenTabCode(mappedCode)) {
      throw new BusinessRejectionException("Forbidden inventory tab for NPC sale: " + mappedCode);
    }
    if (tab == DEFAULT_QUEST_TAB && (mappedCode == null || mappedCode.isBlank())) {
      throw new BusinessRejectionException("Default QUEST_TAB (tab=4) cannot be sold");
    }
  }

  private static void assertItemTabAllowed(Connection connection, int slotTab, String itemTab)
      throws SQLException {
    if (isForbiddenTabCode(itemTab)) {
      throw new BusinessRejectionException("Quest or pending item cannot be sold: " + itemTab);
    }
    String mappedCode = lookupTabCode(connection, slotTab);
    if (isForbiddenTabCode(mappedCode)) {
      throw new BusinessRejectionException("Slot tab maps to forbidden tab: " + mappedCode);
    }
  }

  private static String lookupTabCode(Connection connection, int tab) throws SQLException {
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

  private static SlotSnapshot loadSlot(
      Connection connection, long characterId, int tab, int slotIndex) throws SQLException {
    boolean hasTab = TradeModels.columnExists(connection, "character_inventory", "tab");
    boolean hasRowId = TradeModels.columnExists(connection, "character_inventory", "item_row_id");
    boolean hasExpire = TradeModels.columnExists(connection, "character_inventory", "expire_time");
    List<String> lockColumns = detectLockColumns(connection);
    boolean filterTab = hasTab && tab >= 0;
    String sql = buildSlotQuery(hasTab, hasRowId, hasExpire, lockColumns, filterTab);
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, characterId);
      if (filterTab) {
        query.setInt(2, tab);
        query.setInt(3, slotIndex);
      } else {
        query.setInt(2, slotIndex);
      }
      return readUniqueSlot(query, slotIndex);
    }
  }

  private static String buildSlotQuery(
      boolean hasTab,
      boolean hasRowId,
      boolean hasExpire,
      List<String> lockColumns,
      boolean filterTab) {
    String tabExpr = hasTab ? "tab" : "0";
    String rowIdExpr = hasRowId ? "COALESCE(item_row_id, 0)" : "0";
    String expiredExpr =
        hasExpire
            ? "CASE WHEN COALESCE(expire_time, '') = '' THEN 0 "
                + "WHEN julianday(expire_time) > julianday('now') THEN 0 ELSE 1 END"
            : "0";
    String lockExpr = buildLockExpr(lockColumns);
    String whereTab = filterTab ? " AND tab = ?" : "";
    return "SELECT id, "
        + rowIdExpr
        + ", item_id, "
        + tabExpr
        + ", stack_count, COALESCE(equipped, 0), "
        + expiredExpr
        + ", "
        + lockExpr
        + " FROM character_inventory WHERE character_id = ?"
        + whereTab
        + " AND slot_index = ? LIMIT 2";
  }

  private static String buildLockExpr(List<String> lockColumns) {
    if (lockColumns.isEmpty()) {
      return "''";
    }
    var expr = new StringBuilder("CASE ");
    for (String col : lockColumns) {
      expr.append("WHEN LOWER(TRIM(COALESCE(CAST(")
          .append(col)
          .append(" AS TEXT), ''))) NOT IN ('','0','false','no','n','unlocked') THEN 'LOCKED' ");
    }
    expr.append("ELSE '' END");
    return expr.toString();
  }

  private static SlotSnapshot readUniqueSlot(PreparedStatement query, int slotIndex)
      throws SQLException {
    try (ResultSet rows = query.executeQuery()) {
      if (!rows.next()) {
        throw new BusinessRejectionException("No sellable item found at slot " + slotIndex);
      }
      SlotSnapshot slot =
          new SlotSnapshot(
              rows.getLong(1),
              rows.getLong(2),
              rows.getString(3),
              rows.getInt(4),
              rows.getInt(5),
              rows.getInt(6),
              rows.getInt(7) != 0,
              rows.getString(8));
      if (rows.next()) {
        throw new BusinessRejectionException("Ambiguous inventory slot " + slotIndex);
      }
      return slot;
    }
  }

  private static List<String> detectLockColumns(Connection connection) throws SQLException {
    var found = new java.util.ArrayList<String>(LOCK_COLUMNS.size());
    for (String column : LOCK_COLUMNS) {
      if (TradeModels.columnExists(connection, "character_inventory", column)) {
        found.add(column);
      }
    }
    return found;
  }

  private static void assertSlotStateSellable(
      SlotSnapshot slot, long requestedItemRowId, int sellCount) {
    if (slot.equipped() != 0) {
      throw new BusinessRejectionException("Equipped item cannot be sold");
    }
    if (isLockedValue(slot.lockValue())) {
      throw new BusinessRejectionException("Locked item cannot be sold");
    }
    if (slot.expired()) {
      throw new BusinessRejectionException("Expired item cannot be sold");
    }
    if (slot.stackCount() <= 0 || sellCount > slot.stackCount()) {
      throw new BusinessRejectionException("Invalid or insufficient item stack count");
    }
    if (requestedItemRowId > 0L
        && slot.itemRowId() > 0L
        && requestedItemRowId != slot.itemRowId()) {
      throw new BusinessRejectionException("Item row id mismatch for inventory slot");
    }
  }

  private static ItemSnapshot loadItemMetadata(
      Connection connection, long itemRowId, String itemId) throws SQLException {
    if (!TradeModels.tableExists(connection, "ItemInfo")
        || !TradeModels.columnExists(connection, "ItemInfo", "SellPrice")) {
      throw new BusinessRejectionException("ItemInfo catalog missing SellPrice");
    }
    boolean byRowId = itemRowId > 0L;
    if (!byRowId && (itemId == null || itemId.isBlank())) {
      throw new BusinessRejectionException("Missing item identifier for ItemInfo lookup");
    }
    String sql = buildItemQuery(connection, byRowId);
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      if (byRowId) {
        query.setLong(1, itemRowId);
      } else {
        query.setString(1, itemId);
      }
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Item metadata missing in ItemInfo");
        }
        return new ItemSnapshot(
            rows.getLong(1),
            rows.getString(2),
            rows.getString(3),
            rows.getString(4),
            rows.getString(5),
            rows.getString(6),
            rows.getInt(7));
      }
    }
  }

  private static String buildItemQuery(Connection connection, boolean byRowId) throws SQLException {
    String tabCol =
        TradeModels.columnExists(connection, "ItemInfo", "InventoryTab") ? "InventoryTab" : "''";
    String canSellCol =
        TradeModels.columnExists(connection, "ItemInfo", "CanSellTotheShop")
            ? "CanSellTotheShop"
            : "''";
    String categoryCol =
        TradeModels.columnExists(connection, "ItemInfo", "PriceCategory") ? "PriceCategory" : "''";
    String gradeCol = TradeModels.columnExists(connection, "ItemInfo", "Grade") ? "Grade" : "''";
    String levelCol =
        TradeModels.columnExists(connection, "ItemInfo", "ItemLevel")
            ? "COALESCE(CAST(ItemLevel AS INTEGER), 1)"
            : "1";
    String where = byRowId ? "WHERE row_id = ? LIMIT 1" : "WHERE Id = ? ORDER BY row_id LIMIT 1";
    return "SELECT row_id, "
        + tabCol
        + ", "
        + canSellCol
        + ", SellPrice, "
        + categoryCol
        + ", "
        + gradeCol
        + ", "
        + levelCol
        + " FROM ItemInfo "
        + where;
  }

  private static long resolveAndValidatePrice(ItemSnapshot item, boolean soloEnabled) {
    String raw = item.rawSellPrice();
    if (raw != null && !raw.isBlank()) {
      long explicitPrice = parseLongStrict(raw);
      if (explicitPrice <= 0L) {
        throw new BusinessRejectionException(
            "Explicit non-positive SellPrice cannot be sold: " + explicitPrice);
      }
      return explicitPrice;
    }
    if (!soloEnabled) {
      throw new BusinessRejectionException("No canonical SellPrice configured for item");
    }
    int soloPrice = SoloEconomy.sell(item.itemLevel(), item.grade(), item.priceCategory());
    if (soloPrice <= 0) {
      throw new BusinessRejectionException("Unsellable item in solo mode");
    }
    return soloPrice;
  }

  private static boolean isForbiddenTabCode(String tabCode) {
    if (tabCode == null || tabCode.isBlank()) {
      return false;
    }
    return FORBIDDEN_TABS.contains(tabCode.trim().toUpperCase(Locale.ROOT));
  }

  private static boolean isUnsellableFlag(String flag) {
    if (flag == null || flag.isBlank()) {
      return false;
    }
    return UNSELLABLE_FLAGS.contains(flag.trim().toLowerCase(Locale.ROOT));
  }

  private static boolean isLockedValue(String lockValue) {
    if (lockValue == null) {
      return false;
    }
    return !UNLOCKED_VALUES.contains(lockValue.trim().toLowerCase(Locale.ROOT));
  }

  private static long parseLongStrict(String raw) {
    try {
      return Long.parseLong(raw.trim());
    } catch (NumberFormatException ex) {
      throw new BusinessRejectionException("Malformed SellPrice in ItemInfo: " + raw);
    }
  }
}

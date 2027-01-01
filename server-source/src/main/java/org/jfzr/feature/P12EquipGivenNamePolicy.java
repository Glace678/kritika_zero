// 【模块职责】解析原版装备刻名消耗配置、执行 fail-closed 门禁、校验 ItemInfo 可装备性并原子扣减道具或金币。
// 【上游入口与下游输出】供 P12TownRenameGivenNameService 在 0xF0A6->0x12A8 链路调用；读写 character_inventory 与 game_character。
// 【线程模型与不变量】默认未实证消耗配置时强制拒绝且零写库；扣费与目标校验必须在同一 SQLite 写事务内完成。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更消耗解析、可装备校验或 64 位序号策略后运行 TownRenameAndEquipGivenNameRegression 与 P12AllWavesRegression。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.jfzr.data.dao.InventoryActionDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12StockSaveBridge.InventorySlotSync;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class P12EquipGivenNamePolicy {
  public static final String COST_ITEM_ID_PROP = "jfzr.equipGivenName.costItemId";
  public static final String COST_ITEM_COUNT_PROP = "jfzr.equipGivenName.costItemCount";
  public static final String COST_GOLD_PROP = "jfzr.equipGivenName.costGold";
  public static final String COST_CONFIG_TABLE = "p12_equip_given_name_cost";

  private static final String CREATE_COST_CONFIG_SQL =
      "CREATE TABLE IF NOT EXISTS "
          + COST_CONFIG_TABLE
          + " ("
          + "id INTEGER PRIMARY KEY, "
          + "cost_item_id TEXT NOT NULL DEFAULT '', "
          + "cost_item_count INTEGER NOT NULL DEFAULT 0 CHECK (cost_item_count >= 0), "
          + "cost_gold INTEGER NOT NULL DEFAULT 0 CHECK (cost_gold >= 0), "
          + "verified INTEGER NOT NULL DEFAULT 0 CHECK (verified IN (0, 1)), "
          + "source_note TEXT NOT NULL DEFAULT '', "
          + "updated_at INTEGER NOT NULL DEFAULT 0)";

  private static final Logger log = LoggerFactory.getLogger(P12EquipGivenNamePolicy.class);
  private static final Set<String> EQUIPPABLE_TABS = Set.of("EQUIPMENT_TAB", "AVATAR_TAB");

  record CostRule(String itemId, int itemCount, long goldCost) {
    boolean hasItemCost() {
      return itemId != null && !itemId.isBlank() && itemCount > 0;
    }

    boolean isValid() {
      return hasItemCost() || goldCost > 0L;
    }
  }

  record TargetEquipment(long rowId, long fullSerial) {}

  record DeductionSync(List<InventorySlotSync> syncedSlots, boolean goldSynced) {}

  private record StackRow(long rowId, int stackCount, int tab, int slotIndex) {}

  private P12EquipGivenNamePolicy() {}

  /** Idempotently creates the cost config table without inserting any unverified default cost. */
  public static void ensureCostConfigSchema(Connection conn) throws SQLException {
    if (conn == null) {
      return;
    }
    try (Statement st = conn.createStatement()) {
      st.execute(CREATE_COST_CONFIG_SQL);
    }
  }

  static CostRule resolveVerifiedCost(P12WaveStateDao stateDao, int characterId, int serial) {
    CostRule fromProps = parseSystemPropertyCost();
    if (fromProps != null) {
      return fromProps;
    }
    if (hasAnyCostPropertySet()) {
      log.warn("equip_given_name_cost_unverified characterId={} serial={}", characterId, serial);
      return null;
    }
    CostRule fromSdb = stateDao.runRead(P12EquipGivenNamePolicy::loadVerifiedCostFromSdb);
    if (fromSdb != null && fromSdb.isValid()) {
      return fromSdb;
    }
    log.warn("equip_given_name_cost_unverified characterId={} serial={}", characterId, serial);
    return null;
  }

  private static boolean hasAnyCostPropertySet() {
    return System.getProperty(COST_ITEM_ID_PROP) != null
        || System.getProperty(COST_ITEM_COUNT_PROP) != null
        || System.getProperty(COST_GOLD_PROP) != null;
  }

  private static CostRule parseSystemPropertyCost() {
    String rawItemId = System.getProperty(COST_ITEM_ID_PROP);
    String rawItemCount = System.getProperty(COST_ITEM_COUNT_PROP);
    String rawGold = System.getProperty(COST_GOLD_PROP);
    if (rawItemId == null && rawItemCount == null && rawGold == null) {
      return null;
    }
    String itemId = rawItemId == null ? "" : rawItemId.trim();
    int itemCount = parseItemCount(itemId, rawItemCount);
    long goldCost = parseGoldCost(rawGold);
    if (itemCount < 0 || goldCost < 0L) {
      return null;
    }
    CostRule rule = new CostRule(itemId, itemCount, goldCost);
    return rule.isValid() ? rule : null;
  }

  private static int parseItemCount(String itemId, String rawCount) {
    if (itemId.isEmpty()) {
      if (rawCount == null || rawCount.isBlank() || "0".equals(rawCount.trim())) {
        return 0;
      }
      return -1;
    }
    if (rawCount == null || rawCount.isBlank()) {
      return 1;
    }
    try {
      int parsed = Integer.parseInt(rawCount.trim());
      return parsed > 0 ? parsed : -1;
    } catch (NumberFormatException bad) {
      return -1;
    }
  }

  private static long parseGoldCost(String rawGold) {
    if (rawGold == null || rawGold.isBlank()) {
      return 0L;
    }
    try {
      long parsed = Long.parseLong(rawGold.trim());
      return parsed >= 0L ? parsed : -1L;
    } catch (NumberFormatException bad) {
      return -1L;
    }
  }

  private static CostRule loadVerifiedCostFromSdb(Connection conn) throws SQLException {
    if (!TradeModels.tableExists(conn, COST_CONFIG_TABLE)) {
      return null;
    }
    String sql =
        "SELECT COALESCE(cost_item_id, ''), COALESCE(cost_item_count, 0), "
            + "COALESCE(cost_gold, 0) FROM "
            + COST_CONFIG_TABLE
            + " WHERE verified = 1 LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rows = ps.executeQuery()) {
      if (!rows.next()) {
        return null;
      }
      String itemId = rows.getString(1) == null ? "" : rows.getString(1).trim();
      int itemCount = rows.getInt(2);
      long goldCost = rows.getLong(3);
      if (itemCount < 0 || goldCost < 0L) {
        return null;
      }
      CostRule rule = new CostRule(itemId, itemId.isEmpty() ? 0 : itemCount, goldCost);
      return rule.isValid() ? rule : null;
    }
  }

  static TargetEquipment validateAndLoadTarget(Connection conn, int characterId, int wireSerial)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "character_inventory")
        || !TradeModels.tableExists(conn, "ItemInfo")) {
      throw new BusinessRejectionException("EQUIP_NOT_OWNED");
    }
    boolean hasSerialHi = TradeModels.columnExists(conn, "character_inventory", "item_serial_hi");
    boolean hasItemRowId = TradeModels.columnExists(conn, "character_inventory", "item_row_id");
    String sql =
        "SELECT id, "
            + (hasItemRowId ? "COALESCE(item_row_id, 0)" : "0")
            + ", item_id, "
            + (hasSerialHi ? "COALESCE(item_serial_hi, 0)" : "0")
            + " FROM character_inventory WHERE character_id = ? AND item_serial = ? LIMIT 2";
    long rowId;
    long itemRowId;
    String itemId;
    long serialHi;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setLong(2, Integer.toUnsignedLong(wireSerial));
      try (ResultSet rows = ps.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("EQUIP_NOT_OWNED");
        }
        rowId = rows.getLong(1);
        itemRowId = rows.getLong(2);
        itemId = rows.getString(3);
        serialHi = rows.getLong(4);
        if (rows.next()) {
          log.warn("equip_given_name_serial_ambiguous characterId={} serial={}", characterId, wireSerial);
          throw new BusinessRejectionException("EQUIP_SERIAL_AMBIGUOUS");
        }
      }
    }
    if (serialHi != 0L) {
      log.warn(
          "equip_given_name_serial_hi_unsupported characterId={} serial={} serialHi={}",
          characterId,
          wireSerial,
          serialHi);
      throw new BusinessRejectionException("EQUIP_SERIAL_HI_UNSUPPORTED");
    }
    requireEquippableItemInfo(conn, itemRowId, itemId);
    long fullSerial = (Integer.toUnsignedLong(wireSerial) & 0xFFFFFFFFL) | (serialHi << 32);
    return new TargetEquipment(rowId, fullSerial);
  }

  private static void requireEquippableItemInfo(Connection conn, long itemRowId, String itemId)
      throws SQLException {
    boolean hasEquipPart = TradeModels.columnExists(conn, "ItemInfo", "EquipInfo_EquipPart");
    boolean hasInventoryTab = TradeModels.columnExists(conn, "ItemInfo", "InventoryTab");
    if (!hasEquipPart && !hasInventoryTab) {
      throw new BusinessRejectionException("EQUIP_NOT_EQUIPPABLE");
    }
    String partCol = hasEquipPart ? "COALESCE(EquipInfo_EquipPart, '')" : "''";
    String tabCol = hasInventoryTab ? "COALESCE(InventoryTab, '')" : "''";
    String sql =
        itemRowId > 0L
            ? "SELECT " + partCol + ", " + tabCol + " FROM ItemInfo WHERE row_id = ? AND Id = ? LIMIT 1"
            : "SELECT " + partCol + ", " + tabCol + " FROM ItemInfo WHERE Id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      if (itemRowId > 0L) {
        ps.setLong(1, itemRowId);
        ps.setString(2, itemId);
      } else {
        ps.setString(1, itemId);
      }
      try (ResultSet rows = ps.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("EQUIP_NOT_EQUIPPABLE");
        }
        verifyEquippableColumns(hasEquipPart, rows.getString(1), hasInventoryTab, rows.getString(2));
      }
    }
  }

  private static void verifyEquippableColumns(
      boolean hasEquipPart, String rawPart, boolean hasInventoryTab, String rawTab) {
    String part = rawPart == null ? "" : rawPart.trim();
    String tab = rawTab == null ? "" : rawTab.trim().toUpperCase(Locale.ROOT);
    if (hasEquipPart) {
      if (part.isEmpty() || "NULL".equalsIgnoreCase(part) || "PET".equalsIgnoreCase(part)) {
        throw new BusinessRejectionException("EQUIP_NOT_EQUIPPABLE");
      }
    }
    if (hasInventoryTab) {
      if (!tab.isEmpty() && !EQUIPPABLE_TABS.contains(tab)) {
        throw new BusinessRejectionException("EQUIP_NOT_EQUIPPABLE");
      }
      if (!hasEquipPart && tab.isEmpty()) {
        throw new BusinessRejectionException("EQUIP_NOT_EQUIPPABLE");
      }
    }
  }

  static DeductionSync deductCostInTx(
      Connection conn, int characterId, long targetRowId, CostRule rule) throws SQLException {
    List<InventorySlotSync> syncedSlots = List.of();
    if (rule.hasItemCost()) {
      syncedSlots = consumeCostItems(conn, characterId, targetRowId, rule.itemId(), rule.itemCount());
    }
    boolean goldSynced = false;
    if (rule.goldCost() > 0L) {
      deductGold(conn, characterId, rule.goldCost());
      goldSynced = true;
    }
    return new DeductionSync(syncedSlots, goldSynced);
  }

  private static List<InventorySlotSync> consumeCostItems(
      Connection conn, int characterId, long targetRowId, String itemId, int required)
      throws SQLException {
    List<StackRow> stacks = loadCandidateStacks(conn, characterId, targetRowId, itemId);
    long available = 0L;
    for (StackRow stack : stacks) {
      available += stack.stackCount();
    }
    if (available < required) {
      throw new BusinessRejectionException("INSUFFICIENT_COST_ITEM");
    }
    List<InventorySlotSync> synced = new ArrayList<>();
    int remaining = required;
    for (StackRow stack : stacks) {
      if (remaining <= 0) {
        break;
      }
      int take = Math.min(remaining, stack.stackCount());
      deductStackRow(conn, characterId, stack, take);
      synced.add(new InventorySlotSync(stack.tab(), stack.slotIndex(), 0));
      remaining -= take;
    }
    return List.copyOf(synced);
  }

  private static List<StackRow> loadCandidateStacks(
      Connection conn, int characterId, long targetRowId, String itemId) throws SQLException {
    boolean hasTab = TradeModels.columnExists(conn, "character_inventory", "tab");
    boolean hasSlot = TradeModels.columnExists(conn, "character_inventory", "slot_index");
    String sql =
        "SELECT id, stack_count, "
            + (hasTab ? "tab" : "0")
            + ", "
            + (hasSlot ? "slot_index" : "0")
            + " FROM character_inventory WHERE character_id = ? AND equipped = 0 "
            + "AND stack_count > 0 AND item_id = ? AND id <> ? ORDER BY id ASC";
    List<StackRow> stacks = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, itemId);
      ps.setLong(3, targetRowId);
      try (ResultSet rows = ps.executeQuery()) {
        while (rows.next()) {
          stacks.add(new StackRow(rows.getLong(1), rows.getInt(2), rows.getInt(3), rows.getInt(4)));
        }
      }
    }
    return stacks;
  }

  private static void deductStackRow(Connection conn, int characterId, StackRow stack, int take)
      throws SQLException {
    if (take < stack.stackCount()) {
      String sql =
          "UPDATE character_inventory SET stack_count = stack_count - ? "
              + "WHERE id = ? AND character_id = ? AND equipped = 0 AND stack_count = ?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, take);
        ps.setLong(2, stack.rowId());
        ps.setInt(3, characterId);
        ps.setInt(4, stack.stackCount());
        if (ps.executeUpdate() != 1) {
          throw new BusinessRejectionException("COST_ITEM_CONFLICT");
        }
      }
      return;
    }
    InventoryActionDao.deleteItemAuxRowsInTx(conn, characterId, stack.rowId());
    String sql =
        "DELETE FROM character_inventory "
            + "WHERE id = ? AND character_id = ? AND equipped = 0 AND stack_count = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, stack.rowId());
      ps.setInt(2, characterId);
      ps.setInt(3, stack.stackCount());
      if (ps.executeUpdate() != 1) {
        throw new BusinessRejectionException("COST_ITEM_CONFLICT");
      }
    }
  }

  private static void deductGold(Connection conn, int characterId, long goldCost)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "game_character")
        || !TradeModels.columnExists(conn, "game_character", "gold")) {
      throw new BusinessRejectionException("INSUFFICIENT_GOLD");
    }
    boolean hasDeleteAt = TradeModels.columnExists(conn, "game_character", "delete_at");
    String sql =
        "UPDATE game_character SET gold = gold - ? WHERE id = ? AND gold >= ?"
            + (hasDeleteAt ? " AND delete_at IS NULL" : "");
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, goldCost);
      ps.setInt(2, characterId);
      ps.setLong(3, goldCost);
      if (ps.executeUpdate() != 1) {
        throw new BusinessRejectionException("INSUFFICIENT_GOLD");
      }
    }
  }
}

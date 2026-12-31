// 【模块职责】在单笔 SQLite 写事务内三表扫描不兼容常规装备、p3_worn 时装/宠物与 p8_imprinting_slot 刻印，校验容量后原子卸回背包并递增 p3_status_revision。
// 【上游入口与下游输出】转职编排层在扣券与改职同一 WriteTxn 中调用 unequipIncompatibleInTxn；读写 character_equipment、p3_worn、p8_imprinting_slot、character_inventory 与 p3_status_revision。
// 【线程模型与不变量】所有读写共享调用方 Connection/WriteTxn；任一页签空槽不足立即抛 InsufficientInventorySpaceException 整笔回滚，绝不落库 slot_index=-1 且不触碰强化/镶嵌/附魔副表。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改扫描、页签映射或槽位分配逻辑后运行 org.jfzr.expansion.L003EquipmentRollbackTest。

package org.jfzr.expansion.l003;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.WriteTxn;
import org.jfzr.util.SlotKey;

/** Atomic single-transaction incompatible equipment and wardrobe/pet unequip service. */
public final class L003EquipmentCompatibilityService {
  public static final String SOURCE_EQUIPMENT = "character_equipment";
  public static final String SOURCE_WORN = "p3_worn";
  public static final String SOURCE_IMPRINTING = L003ImprintingScanSupport.SOURCE_IMPRINTING;
  private static final String DEFAULT_EQUIPMENT_TAB = "EQUIPMENT_TAB";

  private L003EquipmentCompatibilityService() {}

  public record UnequippedItem(
      String sourceTable,
      String slotRef,
      long instanceId,
      String itemId,
      String equipCategory,
      String bagTabCode,
      int bagTabValue,
      int bagSlotIndex,
      int bagSlotKey) {}

  public record UnequipResult(
      long characterId, int targetClassId, List<UnequippedItem> unequippedItems) {
    public UnequipResult {
      unequippedItems = List.copyOf(unequippedItems);
    }
  }

  record PendingUnequip(
      String sourceTable,
      String equipSlot,
      int wornTab,
      int wornSlot,
      long instanceId,
      String itemId,
      String equipCategory,
      String bagTabCode,
      int bagTabValue) {
    String slotRef() {
      if (SOURCE_EQUIPMENT.equals(sourceTable)) {
        return equipSlot;
      }
      if (SOURCE_IMPRINTING.equals(sourceTable)) {
        return Integer.toString(wornSlot);
      }
      return wornTab + ":" + wornSlot;
    }
  }

  private record PlannedMove(PendingUnequip item, int bagSlotIndex, int bagSlotKey) {}

  /** Convenience wrapper opening a single WriteTxn when no outer transaction exists. */
  public static UnequipResult unequipIncompatible(
      Database db, long characterId, int targetClassId) {
    if (db == null) {
      throw new IllegalArgumentException("Database is required");
    }
    try (Connection connection = db.open();
        WriteTxn tx = WriteTxn.withFiveSecondWait(connection)) {
      UnequipResult result = unequipIncompatibleInTxn(connection, characterId, targetClassId);
      tx.commit();
      return result;
    } catch (RuntimeException businessFailure) {
      throw businessFailure;
    } catch (Exception failure) {
      throw new IllegalStateException("Atomic incompatible equipment unequip failed", failure);
    }
  }

  /**
   * Scans character_equipment and p3_worn within the caller's active WriteTxn, verifies free bag
   * slots per target tab via InventoryCapacityDao.capacity, and atomically returns all
   * class-incompatible items to valid [0, cap) bag slots.
   */
  public static UnequipResult unequipIncompatibleInTxn(
      Connection connection, long characterId, int targetClassId) throws Exception {
    if (connection == null) {
      throw new IllegalArgumentException("Connection is required");
    }
    if (characterId <= 0L) {
      throw new IllegalArgumentException("Character id must be positive");
    }

    Set<String> allowedCategories = readAllowedCategories(connection, targetClassId);
    List<PendingUnequip> pending = new ArrayList<>();
    scanRegularEquipment(connection, characterId, allowedCategories, pending);
    if (TradeModels.tableExists(connection, SOURCE_WORN)) {
      scanWornGear(connection, characterId, allowedCategories, pending);
    }
    L003ImprintingScanSupport.scanImprintingSlots(connection, characterId, allowedCategories, pending);
    if (pending.isEmpty()) {
      L003StatusRevisionSupport.bumpStatusRevisionInTxn(connection, characterId);
      return new UnequipResult(characterId, targetClassId, List.of());
    }

    List<PlannedMove> plan = allocateBagSlots(connection, characterId, pending);
    List<UnequippedItem> moved = executePlan(connection, characterId, plan);
    L003StatusRevisionSupport.bumpStatusRevisionInTxn(connection, characterId);
    return new UnequipResult(characterId, targetClassId, moved);
  }

  private static Set<String> readAllowedCategories(Connection connection, int targetClassId)
      throws SQLException {
    String sql =
        "SELECT EquipCategories FROM ClassInfo"
            + " WHERE CAST(ClassType AS INTEGER)=? ORDER BY row_id LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setInt(1, targetClassId);
      try (ResultSet rows = ps.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown target class: " + targetClassId);
        }
        return parseAllowedCategories(rows.getString(1));
      }
    }
  }

  private static Set<String> parseAllowedCategories(String raw) {
    if (raw == null || raw.isBlank()) {
      return Set.of();
    }
    Set<String> allowed = new HashSet<>();
    for (String token : raw.split("\\|")) {
      String trimmed = token.trim();
      if (!trimmed.isEmpty()) {
        allowed.add(trimmed);
      }
    }
    return Set.copyOf(allowed);
  }

  static boolean isIncompatibleCategory(String category, Set<String> allowedCategories) {
    if (category == null || category.isBlank()) {
      return false;
    }
    return !allowedCategories.contains(category.trim());
  }

  private static void scanRegularEquipment(
      Connection connection,
      long characterId,
      Set<String> allowedCategories,
      List<PendingUnequip> out)
      throws SQLException {
    boolean hasSlotMap = TradeModels.tableExists(connection, "equipment_slot_map");
    String sql = buildRegularScanSql(hasSlotMap);
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rows = ps.executeQuery()) {
        while (rows.next()) {
          String category = rows.getString(4);
          if (!isIncompatibleCategory(category, allowedCategories)) {
            continue;
          }
          String bagCode = normalizeBagCode(rows.getString(5));
          int bagTab = resolveTabValue(connection, bagCode, "ROLE");
          out.add(
              new PendingUnequip(
                  SOURCE_EQUIPMENT,
                  rows.getString(1),
                  -1,
                  -1,
                  rows.getLong(2),
                  rows.getString(3),
                  category.trim(),
                  bagCode,
                  bagTab));
        }
      }
    }
  }

  private static String buildRegularScanSql(boolean hasSlotMap) {
    if (hasSlotMap) {
      return "SELECT e.slot, v.id, v.item_id, i.EquipInfo_EquipCategory,"
          + " COALESCE(m.inventory_tab, 'EQUIPMENT_TAB')"
          + " FROM character_equipment e"
          + " JOIN character_inventory v ON v.id=e.instance_id"
          + "   AND v.character_id=e.character_id AND v.equipped=1"
          + L003ImprintingScanSupport.ITEM_INFO_JOIN
          + " LEFT JOIN equipment_slot_map m ON m.slot=e.slot"
          + " WHERE e.character_id=?"
          + " ORDER BY e.slot, v.id";
    }
    return "SELECT e.slot, v.id, v.item_id, i.EquipInfo_EquipCategory, 'EQUIPMENT_TAB'"
        + " FROM character_equipment e"
        + " JOIN character_inventory v ON v.id=e.instance_id"
        + "   AND v.character_id=e.character_id AND v.equipped=1"
        + L003ImprintingScanSupport.ITEM_INFO_JOIN
        + " WHERE e.character_id=?"
        + " ORDER BY e.slot, v.id";
  }

  private static String normalizeBagCode(String raw) {
    if (raw == null || raw.isBlank()) {
      return DEFAULT_EQUIPMENT_TAB;
    }
    return raw.trim();
  }

  private static void scanWornGear(
      Connection connection,
      long characterId,
      Set<String> allowedCategories,
      List<PendingUnequip> out)
      throws SQLException {
    String sql =
        "SELECT w.tab, w.slot, v.id, v.item_id, i.EquipInfo_EquipCategory"
            + " FROM p3_worn w"
            + " JOIN character_inventory v ON v.id=w.instance"
            + "   AND v.character_id=w.character_id AND v.equipped=1"
            + L003ImprintingScanSupport.ITEM_INFO_JOIN
            + " WHERE w.character_id=?"
            + " ORDER BY w.tab, w.slot, v.id";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rows = ps.executeQuery()) {
        while (rows.next()) {
          String category = rows.getString(5);
          if (!isIncompatibleCategory(category, allowedCategories)) {
            continue;
          }
          int wornTab = rows.getInt(1);
          String bagCode = wornTab == 3 ? "PET_TAB" : "AVATAR_TAB";
          String scope = wornTab == 3 ? "PET" : "AVATAR";
          int bagTab = resolveTabValue(connection, bagCode, scope);
          out.add(
              new PendingUnequip(
                  SOURCE_WORN,
                  null,
                  wornTab,
                  rows.getInt(2),
                  rows.getLong(3),
                  rows.getString(4),
                  category.trim(),
                  bagCode,
                  bagTab));
        }
      }
    }
  }

  private static int resolveTabValue(Connection connection, String code, String scope)
      throws SQLException {
    String sql =
        "SELECT tab_value FROM inventory_tab_map WHERE code=? AND scope=? LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setString(1, code);
      ps.setString(2, scope);
      try (ResultSet rows = ps.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalStateException(
              "Missing inventory_tab_map entry for code=" + code + ", scope=" + scope);
        }
        return rows.getInt(1);
      }
    }
  }

  private static List<PlannedMove> allocateBagSlots(
      Connection connection, long characterId, List<PendingUnequip> pending) throws Exception {
    Map<Integer, List<PendingUnequip>> byTab = new LinkedHashMap<>();
    for (PendingUnequip item : pending) {
      byTab.computeIfAbsent(item.bagTabValue(), ignored -> new ArrayList<>()).add(item);
    }

    List<PlannedMove> plan = new ArrayList<>(pending.size());
    for (Map.Entry<Integer, List<PendingUnequip>> entry : byTab.entrySet()) {
      int bagTabValue = entry.getKey();
      List<PendingUnequip> group = entry.getValue();
      String bagTabCode = group.get(0).bagTabCode();
      int cap = InventoryCapacityDao.capacity(connection, characterId, bagTabValue);
      List<Integer> freeSlots = findFreeSlotsAscending(connection, characterId, bagTabValue, cap);
      if (freeSlots.size() < group.size()) {
        throw new InsufficientInventorySpaceException(
            bagTabCode, bagTabValue, group.size(), freeSlots.size(), cap);
      }
      for (int i = 0; i < group.size(); i++) {
        int slotIndex = freeSlots.get(i);
        plan.add(new PlannedMove(group.get(i), slotIndex, SlotKey.of(slotIndex)));
      }
    }
    return plan;
  }

  private static List<Integer> findFreeSlotsAscending(
      Connection connection, long characterId, int bagTabValue, int capacity) throws SQLException {
    Set<Integer> occupied = new HashSet<>();
    String sql =
        "SELECT slot_index FROM character_inventory"
            + " WHERE character_id=? AND tab=? AND equipped=0 AND slot_index>=0";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setInt(2, bagTabValue);
      try (ResultSet rows = ps.executeQuery()) {
        while (rows.next()) {
          occupied.add(rows.getInt(1));
        }
      }
    }
    List<Integer> freeSlots = new ArrayList<>(Math.max(0, capacity - occupied.size()));
    for (int slot = 0; slot < capacity; slot++) {
      if (!occupied.contains(slot)) {
        freeSlots.add(slot);
      }
    }
    return freeSlots;
  }

  private static List<UnequippedItem> executePlan(
      Connection connection, long characterId, List<PlannedMove> plan) throws SQLException {
    List<UnequippedItem> moved = new ArrayList<>(plan.size());
    for (PlannedMove move : plan) {
      PendingUnequip item = move.item();
      if (SOURCE_EQUIPMENT.equals(item.sourceTable())) {
        deleteEquipmentRow(connection, characterId, item.equipSlot(), item.instanceId());
      } else if (SOURCE_IMPRINTING.equals(item.sourceTable())) {
        L003ImprintingScanSupport.deleteImprintingRow(
            connection, characterId, item.wornSlot(), item.instanceId());
      } else {
        deleteWornRow(connection, characterId, item.wornTab(), item.wornSlot(), item.instanceId());
      }
      moveInventoryRowToBag(
          connection,
          characterId,
          item.instanceId(),
          item.bagTabValue(),
          move.bagSlotIndex(),
          move.bagSlotKey());
      moved.add(
          new UnequippedItem(
              item.sourceTable(),
              item.slotRef(),
              item.instanceId(),
              item.itemId(),
              item.equipCategory(),
              item.bagTabCode(),
              item.bagTabValue(),
              move.bagSlotIndex(),
              move.bagSlotKey()));
    }
    return moved;
  }

  private static void deleteEquipmentRow(
      Connection connection, long characterId, String slot, long instanceId) throws SQLException {
    String sql =
        "DELETE FROM character_equipment WHERE character_id=? AND slot=? AND instance_id=?";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setString(2, slot);
      ps.setLong(3, instanceId);
      if (ps.executeUpdate() != 1) {
        throw new SQLException(
            "Expected 1 deleted character_equipment row for slot=" + slot + ", id=" + instanceId);
      }
    }
  }

  private static void deleteWornRow(
      Connection connection, long characterId, int wornTab, int wornSlot, long instanceId)
      throws SQLException {
    String sql =
        "DELETE FROM p3_worn WHERE character_id=? AND tab=? AND slot=? AND instance=?";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setInt(2, wornTab);
      ps.setInt(3, wornSlot);
      ps.setLong(4, instanceId);
      if (ps.executeUpdate() != 1) {
        throw new SQLException(
            "Expected 1 deleted p3_worn row for tab="
                + wornTab
                + ", slot="
                + wornSlot
                + ", id="
                + instanceId);
      }
    }
  }

  private static void moveInventoryRowToBag(
      Connection connection,
      long characterId,
      long instanceId,
      int bagTabValue,
      int bagSlotIndex,
      int bagSlotKey)
      throws SQLException {
    if (bagSlotIndex < 0) {
      throw new IllegalStateException("Refusing to persist negative slot_index: " + bagSlotIndex);
    }
    String sql =
        "UPDATE character_inventory SET equipped=0,tab=?,slot_index=?,slot_key=?"
            + " WHERE id=? AND character_id=? AND equipped=1";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setInt(1, bagTabValue);
      ps.setInt(2, bagSlotIndex);
      ps.setInt(3, bagSlotKey);
      ps.setLong(4, instanceId);
      ps.setLong(5, characterId);
      if (ps.executeUpdate() != 1) {
        throw new SQLException(
            "Expected 1 updated character_inventory row for instance=" + instanceId);
      }
    }
  }
}

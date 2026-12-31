// 【模块职责】扫描 p8_imprinting_slot 中与目标职业不兼容的穿戴刻印实例并执行原子行删除，同时提供 ItemInfo 按 Id 容错关联片段。
// 【上游入口与下游输出】仅由 L003EquipmentCompatibilityService 在写事务内调用；读取 p8_imprinting_slot/character_inventory/ItemInfo/inventory_tab_map。
// 【线程模型与不变量】共享调用方 Connection/WriteTxn；缺表或缺 instance_id 列时安全跳过，删除严格校验影响行数 == 1。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更刻印扫描或页签解析后必须运行 org.jfzr.expansion.L003EquipmentRollbackTest。

package org.jfzr.expansion.l003;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Set;
import org.jfzr.economy.TradeModels;
import org.jfzr.expansion.l003.L003EquipmentCompatibilityService.PendingUnequip;

final class L003ImprintingScanSupport {
  static final String SOURCE_IMPRINTING = "p8_imprinting_slot";
  static final String DEFAULT_IMPRINTING_TAB_CODE = "MATERIAL_TAB";
  static final int DEFAULT_IMPRINTING_TAB_VALUE = 3;

  /** Matches ItemInfo by v.item_id first (preferring exact item_row_id, tolerating row_id drift). */
  static final String ITEM_INFO_JOIN =
      " JOIN ItemInfo i ON i.row_id = COALESCE("
          + "(SELECT j.row_id FROM ItemInfo j WHERE j.Id=v.item_id AND j.row_id=v.item_row_id LIMIT 1),"
          + "(SELECT MIN(j.row_id) FROM ItemInfo j WHERE j.Id=v.item_id))";

  private record TabTarget(String code, int value) {}

  private L003ImprintingScanSupport() {}

  static void scanImprintingSlots(
      Connection connection,
      long characterId,
      Set<String> allowedCategories,
      List<PendingUnequip> out)
      throws SQLException {
    if (!TradeModels.tableExists(connection, SOURCE_IMPRINTING)
        || !TradeModels.columnExists(connection, SOURCE_IMPRINTING, "instance_id")) {
      return;
    }
    String sql =
        "SELECT p.slot_type, v.id, v.item_id, v.tab, i.EquipInfo_EquipCategory, i.InventoryTab"
            + " FROM p8_imprinting_slot p"
            + " JOIN character_inventory v ON v.id=p.instance_id"
            + "   AND v.character_id=p.character_id AND v.equipped=1"
            + ITEM_INFO_JOIN
            + " WHERE p.character_id=? AND p.instance_id IS NOT NULL"
            + " ORDER BY p.slot_type, v.id";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rows = ps.executeQuery()) {
        while (rows.next()) {
          String category = rows.getString(5);
          if (!L003EquipmentCompatibilityService.isIncompatibleCategory(category, allowedCategories)) {
            continue;
          }
          TabTarget target = resolveImprintingBagTab(connection, rows.getInt(4), rows.getString(6));
          out.add(
              new PendingUnequip(
                  SOURCE_IMPRINTING,
                  null,
                  -1,
                  rows.getInt(1),
                  rows.getLong(2),
                  rows.getString(3),
                  category.trim(),
                  target.code(),
                  target.value()));
        }
      }
    }
  }

  static void deleteImprintingRow(
      Connection connection, long characterId, int slotType, long instanceId) throws SQLException {
    String sql =
        "DELETE FROM p8_imprinting_slot WHERE character_id=? AND slot_type=? AND instance_id=?";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setInt(2, slotType);
      ps.setLong(3, instanceId);
      if (ps.executeUpdate() != 1) {
        throw new SQLException(
            "Expected 1 deleted p8_imprinting_slot row for slot_type="
                + slotType
                + ", id="
                + instanceId);
      }
    }
  }

  private static TabTarget resolveImprintingBagTab(
      Connection connection, int currentTab, String itemInventoryTab) throws SQLException {
    if (TradeModels.tableExists(connection, "inventory_tab_map")) {
      TabTarget byCode = lookupByCode(connection, itemInventoryTab);
      if (byCode != null) {
        return byCode;
      }
      TabTarget byValue = lookupByValue(connection, currentTab);
      if (byValue != null) {
        return byValue;
      }
    }
    int fallbackTab = currentTab >= 0 ? currentTab : DEFAULT_IMPRINTING_TAB_VALUE;
    String fallbackCode =
        (itemInventoryTab != null && !itemInventoryTab.isBlank())
            ? itemInventoryTab.trim()
            : DEFAULT_IMPRINTING_TAB_CODE;
    return new TabTarget(fallbackCode, fallbackTab);
  }

  private static TabTarget lookupByCode(Connection connection, String code) throws SQLException {
    if (code == null || code.isBlank()) {
      return null;
    }
    String sql = "SELECT tab_value, code FROM inventory_tab_map WHERE code=? LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setString(1, code.trim());
      try (ResultSet rows = ps.executeQuery()) {
        return rows.next() ? new TabTarget(rows.getString(2), rows.getInt(1)) : null;
      }
    }
  }

  private static TabTarget lookupByValue(Connection connection, int tabValue) throws SQLException {
    if (tabValue < 0) {
      return null;
    }
    String sql = "SELECT tab_value, code FROM inventory_tab_map WHERE tab_value=? LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setInt(1, tabValue);
      try (ResultSet rows = ps.executeQuery()) {
        return rows.next() ? new TabTarget(rows.getString(2), rows.getInt(1)) : null;
      }
    }
  }
}

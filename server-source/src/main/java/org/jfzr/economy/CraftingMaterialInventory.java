// 【模块职责】读取并原子扣减未过期、未穿戴、页签对齐且正堆叠的合成与鉴定材料库存。
// 【上游入口与下游输出】由 CraftingService.removeUnexpiredMaterials 委派，服务 CraftingService 与 RepairAndOptionService。
// 【线程模型与不变量】在调用方 EconomyTransaction.write 事务内执行；读筛选与写前 CAS 守卫保持一致，失配即抛 SQLException 回滚。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后编译 server.jar 并运行 PhaseDProgressionRegression、CatalystRulesAndOptionPoolsRegression、JewelImprintCraftRaceTest_PR1265 与 CraftingMaterialInventoryRegression。

package org.jfzr.economy;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.feature.FeatureDb;

final class CraftingMaterialInventory {
  private static final String WRITE_CONFLICT = "Material inventory removal was not persisted";

  private CraftingMaterialInventory() {}

  static List<RewardInventory.Removed> removeUnexpiredMaterials(
      Connection connection, long owner, String item, int quantity) throws SQLException {
    if (quantity < 0) {
      throw new IllegalArgumentException("Required reward item missing: " + item);
    }
    var candidates = readUnexpiredMaterialRows(connection, owner, item);
    if (sumPositiveCounts(candidates) < quantity) {
      throw new IllegalArgumentException("Required reward item missing: " + item);
    }
    String writeGuard = unboundEquipmentGuard(connection, "character_inventory");
    var changes = new ArrayList<RewardInventory.Removed>();
    int remaining = quantity;
    for (var row : candidates) {
      if (remaining == 0) {
        break;
      }
      if (row.count() <= 0) {
        continue;
      }
      int taken = Math.min(remaining, row.count());
      if (taken <= 0) {
        continue;
      }
      changes.add(
          new RewardInventory.Removed(
              row, removeMaterialStack(connection, owner, row, taken, writeGuard)));
      remaining -= taken;
    }
    if (remaining != 0) {
      throw new IllegalArgumentException("Required unequipped items missing: " + item);
    }
    return changes;
  }

  private static long sumPositiveCounts(List<FeatureDb.InvRow> candidates) {
    long total = 0L;
    for (var row : candidates) {
      if (row.count() > 0) {
        total += row.count();
      }
    }
    return total;
  }

  private static List<FeatureDb.InvRow> readUnexpiredMaterialRows(
      Connection connection, long owner, String item) throws SQLException {
    String sql = buildCandidateQuery(connection);
    var entries = new ArrayList<FeatureDb.InvRow>();
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, owner);
      query.setString(2, item);
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          entries.add(
              new FeatureDb.InvRow(
                  rows.getLong(1),
                  rows.getInt(2),
                  rows.getInt(3),
                  rows.getLong(4),
                  rows.getString(5),
                  rows.getInt(6),
                  rows.getInt(7) != 0,
                  rows.getString(8)));
        }
      }
    }
    return entries;
  }

  private static String buildCandidateQuery(Connection connection) throws SQLException {
    var sql =
        new StringBuilder(
            "SELECT v.id,v.slot_index,v.tab,v.item_row_id,v.item_id,v.stack_count,v.equipped,v.option_choice"
                + " FROM character_inventory v"
                + " WHERE v.character_id=? AND v.item_id=? AND v.equipped=0 AND v.slot_index>=0 AND v.stack_count>0");
    if (TradeModels.columnExists(connection, "character_inventory", "expire_time")) {
      sql.append(" AND (COALESCE(v.expire_time,'')='' OR julianday(v.expire_time)>julianday('now'))");
    }
    if (TradeModels.tableExists(connection, "ItemInfo")
        && TradeModels.tableExists(connection, "inventory_tab_map")) {
      sql.append(
          " AND EXISTS (SELECT 1 FROM ItemInfo i JOIN inventory_tab_map m"
              + " ON m.code=i.InventoryTab AND m.tab_value=v.tab AND m.code<>'PENDING' AND m.scope='ROLE'"
              + " WHERE i.Id=v.item_id)");
    }
    sql.append(unboundEquipmentGuard(connection, "v"));
    sql.append(" ORDER BY v.tab, v.slot_index, v.id");
    return sql.toString();
  }

  private static String unboundEquipmentGuard(Connection connection, String alias)
      throws SQLException {
    var sql = new StringBuilder();
    if (TradeModels.tableExists(connection, "character_equipment")) {
      sql.append(" AND NOT EXISTS (SELECT 1 FROM character_equipment e WHERE e.instance_id=")
          .append(alias)
          .append(".id)");
    }
    if (TradeModels.tableExists(connection, "p3_worn")) {
      sql.append(" AND NOT EXISTS (SELECT 1 FROM p3_worn w WHERE w.instance=")
          .append(alias)
          .append(".id)");
    }
    if (TradeModels.tableExists(connection, "p8_imprinting_slot")) {
      sql.append(" AND NOT EXISTS (SELECT 1 FROM p8_imprinting_slot p WHERE p.character_id=")
          .append(alias)
          .append(".character_id AND p.instance_id=")
          .append(alias)
          .append(".id)");
    }
    return sql.toString();
  }

  private static FeatureDb.InvRow removeMaterialStack(
      Connection connection, long owner, FeatureDb.InvRow row, int taken, String writeGuard)
      throws SQLException {
    if (taken <= 0 || row.count() <= 0 || taken > row.count()) {
      throw new SQLException(WRITE_CONFLICT);
    }
    if (taken == row.count()) {
      String deleteSql =
          "DELETE FROM character_inventory"
              + " WHERE id=? AND character_id=? AND tab=? AND equipped=0 AND slot_index>=0 AND stack_count=?"
              + writeGuard;
      int changed =
          EconomyTransaction.change(connection, deleteSql, row.id(), owner, row.tab(), row.count());
      if (changed != 1) {
        throw new SQLException(WRITE_CONFLICT);
      }
      return null;
    }
    String updateSql =
        "UPDATE character_inventory SET stack_count=stack_count-?"
            + " WHERE id=? AND character_id=? AND tab=? AND equipped=0 AND slot_index>=0 AND stack_count=? AND stack_count>?"
            + writeGuard;
    int changed =
        EconomyTransaction.change(
            connection, updateSql, taken, row.id(), owner, row.tab(), row.count(), taken);
    if (changed != 1) {
      throw new SQLException(WRITE_CONFLICT);
    }
    return new FeatureDb.InvRow(
        row.id(),
        row.slot(),
        row.tab(),
        row.itemRowId(),
        row.itemId(),
        row.count() - taken,
        false,
        row.optionChoice());
  }
}

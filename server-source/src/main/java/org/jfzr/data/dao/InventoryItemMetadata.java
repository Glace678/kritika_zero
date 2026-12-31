/* 【职责】维护库存实例的附属状态：丢弃时按所有者清理；现金选项只修改目标实例。
 * 【入口】InventoryActionDao 在现有事务中调用，本类不另开连接或提交。
 * 【不变量】保留独立老库的可选表、高低位序列号与其他角色记录；业务 SQL 错误向上传递。
 * 【验证】核对完整/精简表、角色隔离、事务回滚和序列号高位。
 */
package org.jfzr.data.dao;

import static org.jfzr.data.dao.InventoryActionDao.CASH_OPTION_STATUS_SOURCE;
import static org.jfzr.data.dao.InventoryActionDao.execSingleUpdate;
import static org.jfzr.data.dao.InventoryActionDao.execUpdate;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.Set;
import java.util.StringJoiner;
import org.jfzr.data.dao.InventoryActionDao.CashOptionTarget;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;

final class InventoryItemMetadata {
  private InventoryItemMetadata() {}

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

  private static final String PRESENT_FIELDS = schemaQuery();

  private static String schemaQuery() {
    var tables = new StringJoiner("','", "'", "'");
    for (String[] spec : AUX_BY_ID) {
      tables.add(spec[0]);
    }
    for (String[] spec : AUX_BY_OWNER) {
      tables.add(spec[0]);
    }
    tables.add("character_inventory").add("p12_equipment_given_name");
    return "SELECT name FROM sqlite_master WHERE type='table' AND name IN (" + tables + ") "
        + "UNION ALL SELECT 'column:' || name FROM pragma_table_info('character_inventory') "
        + "WHERE name IN ('item_serial','item_serial_hi')";
  }

  private static Set<String> presentFields(Connection connection) throws SQLException {
    var present = new HashSet<String>();
    try (var query = connection.createStatement(); var rows = query.executeQuery(PRESENT_FIELDS)) {
      while (rows.next()) {
        present.add(rows.getString(1));
      }
    }
    return present;
  }

  static void remove(Connection connection, long characterId, long rowId) throws SQLException {
    Set<String> present = presentFields(connection);
    for (String[] spec : AUX_BY_ID) {
      if (present.contains(spec[0])) {
        execUpdate(connection, spec[1], rowId);
      }
    }
    for (String[] spec : AUX_BY_OWNER) {
      if (present.contains(spec[0])) {
        execUpdate(connection, spec[1], characterId, rowId);
      }
    }
    if (present.contains("p12_equipment_given_name") && present.contains("character_inventory")
        && present.contains("column:item_serial")) {
      boolean hasSerialHi = present.contains("column:item_serial_hi");
      deleteGivenName(connection, characterId, rowId, hasSerialHi);
      deleteOrphanNames(connection, characterId, hasSerialHi);
    }
  }

  private static void deleteGivenName(
      Connection connection, long characterId, long rowId, boolean hasSerialHi) throws SQLException {
    String serial = "(COALESCE(item_serial, 0) & 4294967295)";
    if (hasSerialHi) {
      serial = "(" + serial + " | (COALESCE(item_serial_hi, 0) << 32))";
    }
    String sql = "DELETE FROM p12_equipment_given_name WHERE character_id = ? AND item_serial = ("
        + "SELECT " + serial + " FROM character_inventory WHERE id = ? AND character_id = ? LIMIT 1)";
    execUpdate(connection, sql, characterId, rowId, characterId);
  }

  private static void deleteOrphanNames(
      Connection connection, long characterId, boolean hasSerialHi) throws SQLException {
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

  static CashOptionTarget applyCashOption(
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
}

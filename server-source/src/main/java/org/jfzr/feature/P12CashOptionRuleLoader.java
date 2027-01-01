/* 【模块职责】解析点券词条 SDB 规则（真实 CashOption/CashOptionElement/IncreaseStatus 链与旧测试夹具兼容）并校验装备部位。
 * 【上游入口与下游输出】由 P12TownBankTeleportService.executeCashOptionInTx 调用；只读查询静态 SDB 与 character_inventory。
 * 【线程模型与不变量】复用调用方写事务连接只读查询；缺表、缺列或部位不匹配一律抛 BusinessRejectionException 触发原子回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动 SDB 列映射后运行 P12TownConvenienceRegression 与 L131CashOptionPkCollisionTest。
 */

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;

final class P12CashOptionRuleLoader {
  private P12CashOptionRuleLoader() {}

  record CashOptionRule(
      String cashOptionId, String statusKey, double statusValue, String equipPart) {}

  static String loadTargetItemId(Connection connection, int characterId, long targetInstanceId)
      throws SQLException {
    String sql =
        "SELECT item_id FROM character_inventory WHERE id = ? AND character_id = ? LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, targetInstanceId);
      query.setInt(2, characterId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Target equipment not owned by character");
        }
        String itemId = rows.getString(1);
        if (itemId == null || itemId.isBlank()) {
          throw new BusinessRejectionException("Target equipment item_id missing");
        }
        return itemId.trim();
      }
    }
  }

  static CashOptionRule loadRule(
      Connection connection, String cashItemId, String targetItemId, String requestedOptionId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "CashOptionTable")
        || !TradeModels.tableExists(connection, "CashOption")) {
      throw new BusinessRejectionException("CashOption SDB tables unavailable");
    }
    if (TradeModels.tableExists(connection, "CashOptionElement")
        && TradeModels.tableExists(connection, "IncreaseStatus")) {
      return loadCanonicalRule(connection, cashItemId, targetItemId, requestedOptionId);
    }
    if (TradeModels.columnExists(connection, "CashOption", "StatusKey")
        && TradeModels.columnExists(connection, "CashOption", "StatusValue")) {
      return loadLegacyFixtureRule(connection, cashItemId, requestedOptionId);
    }
    throw new BusinessRejectionException("CashOption status tables/columns unavailable");
  }

  private static CashOptionRule loadCanonicalRule(
      Connection connection, String cashItemId, String targetItemId, String requestedOptionId)
      throws SQLException {
    String trimmed = requestedOptionId.trim();
    int sep = trimmed.indexOf(':');
    String optionId = sep > 0 ? trimmed.substring(0, sep).trim() : trimmed;
    String elementIndex = sep > 0 ? trimmed.substring(sep + 1).trim() : "0";
    if (optionId.isEmpty() || elementIndex.isEmpty()) {
      throw new BusinessRejectionException("Malformed CashOption selector");
    }
    boolean hasItemInfo =
        TradeModels.tableExists(connection, "ItemInfo")
            && TradeModels.columnExists(connection, "ItemInfo", "EquipInfo_EquipPart");
    String partSelect = hasItemInfo ? "COALESCE(i.EquipInfo_EquipPart, '')" : "''";
    String itemJoin =
        hasItemInfo
            ? " LEFT JOIN ItemInfo i ON (c.Item_row_id IS NOT NULL AND i.row_id = c.Item_row_id) OR i.Id = c.Id"
            : "";
    String sql =
        "SELECT o.Id, s.Id, s.Value, "
            + partSelect
            + " FROM CashOptionTable c"
            + " JOIN CashOption o ON (c.CashOption_row_id IS NOT NULL AND o.row_id = c.CashOption_row_id)"
            + " OR o.Id = c.CashOptionId"
            + " JOIN CashOptionElement e ON e._parent_table = 'CashOption'"
            + " AND CAST(e._parent_row_id AS INTEGER) = o.row_id"
            + " JOIN IncreaseStatus s ON s._parent_table = 'CashOptionElement'"
            + " AND CAST(s._parent_row_id AS INTEGER) = e.row_id"
            + itemJoin
            + " WHERE (c.Id = ? OR c.Id = ?) AND o.Id = ? AND e.\"Index\" = ?"
            + " ORDER BY CAST(s._ordinal AS INTEGER), s.row_id LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setString(1, targetItemId);
      query.setString(2, cashItemId);
      query.setString(3, optionId);
      query.setString(4, elementIndex);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Item does not match canonical CashOption rule");
        }
        return parseRule(trimmed, rows.getString(2), parseStatusValue(rows.getString(3)), rows.getString(4));
      }
    }
  }

  private static CashOptionRule loadLegacyFixtureRule(
      Connection connection, String cashItemId, String requestedOptionId) throws SQLException {
    boolean hasEquipPart = TradeModels.columnExists(connection, "CashOption", "EquipPart");
    String partCol = hasEquipPart ? ", o.EquipPart" : ", ''";
    String sql =
        "SELECT o.Id, o.StatusKey, o.StatusValue"
            + partCol
            + " FROM CashOptionTable c "
            + "JOIN CashOption o ON o.Id = c.CashOptionId "
            + "WHERE c.Id = ? AND o.Id = ? LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setString(1, cashItemId);
      query.setString(2, requestedOptionId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Cash item does not match CashOption rule");
        }
        return parseRule(rows.getString(1), rows.getString(2), rows.getDouble(3), rows.getString(4));
      }
    }
  }

  private static double parseStatusValue(String raw) {
    if (raw == null || raw.isBlank()) {
      throw new BusinessRejectionException("Malformed CashOption status value");
    }
    try {
      return Double.parseDouble(raw.trim());
    } catch (NumberFormatException invalid) {
      throw new BusinessRejectionException("Non-numeric CashOption status value: " + raw);
    }
  }

  private static CashOptionRule parseRule(
      String optionId, String key, double value, String equipPart) {
    if (key == null || key.isBlank() || !Double.isFinite(value)) {
      throw new BusinessRejectionException("Malformed CashOption status definition");
    }
    String normalizedPart = equipPart == null ? "" : equipPart.trim();
    return new CashOptionRule(optionId, key.trim(), value, normalizedPart);
  }

  static void verifyTargetEquipPart(
      Connection connection, int characterId, long targetInstanceId, String requiredPart)
      throws SQLException {
    if (requiredPart.isEmpty()) {
      return;
    }
    if (!TradeModels.tableExists(connection, "ItemInfo")
        || !TradeModels.columnExists(connection, "ItemInfo", "EquipInfo_EquipPart")) {
      throw new BusinessRejectionException("ItemInfo equip part metadata unavailable");
    }
    String sql =
        "SELECT i.EquipInfo_EquipPart FROM character_inventory v "
            + "JOIN ItemInfo i ON i.row_id = v.item_row_id AND i.Id = v.item_id "
            + "WHERE v.id = ? AND v.character_id = ? LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, targetInstanceId);
      query.setInt(2, characterId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Target item metadata missing");
        }
        String actual = rows.getString(1);
        if (actual == null || !requiredPart.equalsIgnoreCase(actual.trim())) {
          throw new BusinessRejectionException("Target equipment part does not match CashOption");
        }
      }
    }
  }
}

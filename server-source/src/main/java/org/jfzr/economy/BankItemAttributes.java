// 【模块职责】在背包与银行之间成组保存染色、附魔、宝石、刻印及冠名等八类装备属性。
// 【上游入口与下游输出】BankItemTransfers 在既有写事务内读装备表，往返 p8_bank_item_ext_attr。
// 【线程模型与不变量】仅用传入连接；已保存的属性不能因缺表或未写入而消失，任一错误整笔回滚。
// 【安全修改指南】保留旧库无序列号的既有冠名规则；运行 BankExtendedAttributesRegression 的迁移和往返用例。
package org.jfzr.economy;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.jfzr.util.JsonStrings;

final class BankItemAttributes {
  private BankItemAttributes() {}

  private static final String T_DYE = "p3_dye";
  private static final String T_ENCHANTS = "character_item_enchants";
  private static final String T_JEWEL = "p12_item_jewel_sockets";
  private static final String T_STAR = "p12_item_star_engrave";
  private static final String T_STAR_PIECES = "p12_item_star_engrave_pieces";
  private static final String T_BASE_STATUS = "p12_base_status_state";
  private static final String T_DICE_REFORGE = "p12_dice_reforge_state";
  private static final String T_GIVEN_NAME = "p12_equipment_given_name";

  private static final List<String> ATTR_TABLES = List.of(
      T_DYE, T_ENCHANTS, T_JEWEL, T_STAR, T_STAR_PIECES, T_BASE_STATUS, T_DICE_REFORGE, T_GIVEN_NAME);

  record ExtAttrRow(String attrTable, int rowSeq, String payloadJson) {}

  static Set<String> availableTables(Connection connection) throws SQLException {
    var tables = new HashSet<String>();
    String sql = "SELECT name FROM sqlite_schema WHERE type='table' AND name IN (?,?,?,?,?,?,?,?)";
    try (var query = connection.prepareStatement(sql)) {
      int position = 1;
      for (String table : ATTR_TABLES) {
        query.setString(position++, table);
      }
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          tables.add(rows.getString(1));
        }
      }
    }
    return tables;
  }

  static boolean hasBankExtAttrs(Connection connection, long bankItemId) throws SQLException {
    try (var query = connection.prepareStatement(
        "SELECT 1 FROM p8_bank_item_ext_attr WHERE bank_item_id=? LIMIT 1")) {
      query.setLong(1, bankItemId);
      try (var rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  static List<ExtAttrRow> readBankExtAttrs(Connection connection, long bankItemId)
      throws SQLException {
    var out = new ArrayList<ExtAttrRow>();
    String sql =
        "SELECT attr_table,row_seq,payload_json FROM p8_bank_item_ext_attr "
            + "WHERE bank_item_id=? ORDER BY attr_table,row_seq";
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, bankItemId);
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          out.add(new ExtAttrRow(rows.getString(1), rows.getInt(2), rows.getString(3)));
        }
      }
    }
    return out;
  }

  static void writeBankExtAttrs(
      Connection connection, long bankItemId, List<ExtAttrRow> rows) throws SQLException {
    if (rows.isEmpty()) {
      return;
    }
    String sql =
        "INSERT INTO p8_bank_item_ext_attr(bank_item_id,attr_table,row_seq,payload_json) "
            + "VALUES(?,?,?,?)";
    try (var insert = connection.prepareStatement(sql)) {
      for (ExtAttrRow row : rows) {
        insert.setLong(1, bankItemId);
        insert.setString(2, row.attrTable());
        insert.setInt(3, row.rowSeq());
        insert.setString(4, row.payloadJson());
        insert.addBatch();
      }
      insert.executeBatch();
    }
  }

  static List<ExtAttrRow> readEquipmentExtAttrs(
      Connection connection, Set<String> tables, long characterId, long instanceId, long itemSerial)
      throws SQLException {
    var out = new ArrayList<ExtAttrRow>();
    collectExtRows(connection, tables, T_DYE,
        "SELECT channel,color FROM p3_dye WHERE instance=? ORDER BY channel",
        out, instanceId, null, rs -> encodeJsonArray(rs.getInt(1), rs.getInt(2)));
    collectExtRows(connection, tables, T_ENCHANTS,
        "SELECT slot_index,enchant_id,scroll_item_id,grade,stat_key,increase_type,"
            + "stat_value,relative_rate,market_product_id,applied_at "
            + "FROM character_item_enchants WHERE inventory_id=? ORDER BY slot_index",
        out, instanceId, null, rs -> encodeJsonArray(
            rs.getInt(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
            rs.getString(6), rs.getDouble(7), rs.getDouble(8), rs.getLong(9), rs.getLong(10)));
    collectExtRows(connection, tables, T_JEWEL,
        "SELECT socket_count,primary_socket_shape_id,secondary_socket_shape_id,"
            + "primary_jewel_id,secondary_jewel_id,updated_at "
            + "FROM p12_item_jewel_sockets WHERE character_id=? AND item_row_id=?",
        out, characterId, instanceId, rs -> encodeJsonArray(
            rs.getInt(1), rs.getString(2), rs.getString(3),
            rs.getString(4), rs.getString(5), rs.getLong(6)));
    collectExtRows(connection, tables, T_STAR,
        "SELECT star_level,updated_at FROM p12_item_star_engrave "
            + "WHERE character_id=? AND item_row_id=?",
        out, characterId, instanceId, rs -> encodeJsonArray(rs.getInt(1), rs.getLong(2)));
    collectExtRows(connection, tables, T_STAR_PIECES,
        "SELECT piece_slot,active,attempt_count,updated_at FROM p12_item_star_engrave_pieces "
            + "WHERE character_id=? AND item_row_id=? ORDER BY piece_slot",
        out, characterId, instanceId, rs -> encodeJsonArray(
            rs.getInt(1), rs.getInt(2), rs.getInt(3), rs.getLong(4)));
    collectExtRows(connection, tables, T_BASE_STATUS,
        "SELECT base_status_id,current_value,increase_steps,override_count,"
            + "block_expiration_ms,updated_at FROM p12_base_status_state "
            + "WHERE character_id=? AND instance_id=?",
        out, characterId, instanceId, rs -> encodeJsonArray(
            rs.getString(1), rs.getDouble(2), rs.getInt(3),
            rs.getInt(4), rs.getLong(5), rs.getLong(6)));
    collectExtRows(connection, tables, T_DICE_REFORGE,
        "SELECT option_slot,event_option_id,reforge_count,updated_at "
            + "FROM p12_dice_reforge_state WHERE character_id=? AND instance_id=? ORDER BY option_slot",
        out, characterId, instanceId, rs -> encodeJsonArray(
            rs.getInt(1), rs.getString(2), rs.getInt(3), rs.getLong(4)));
    if (itemSerial > 0L) {
      collectExtRows(connection, tables, T_GIVEN_NAME,
          "SELECT given_name,updated_at FROM p12_equipment_given_name "
              + "WHERE character_id=? AND item_serial=?",
          out, characterId, itemSerial, rs -> encodeJsonArray(rs.getString(1), rs.getLong(2)));
    }
    return out;
  }

  @FunctionalInterface
  private interface RowEncoder {
    String encode(ResultSet rows) throws SQLException;
  }

  private static void collectExtRows(
      Connection connection, Set<String> tables,
      String table,
      String sql,
      List<ExtAttrRow> out,
      long firstKey,
      Long secondKey,
      RowEncoder encoder)
      throws SQLException {
    if (!tables.contains(table)) {
      return;
    }
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, firstKey);
      if (secondKey != null) {
        query.setLong(2, secondKey);
      }
      int seq = 0;
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          out.add(new ExtAttrRow(table, seq++, encoder.encode(rows)));
        }
      }
    }
  }

  static void deleteEquipmentExtAttrs(
      Connection connection, Set<String> tables, long characterId, long instanceId, long itemSerial)
      throws SQLException {
    deleteIfPresent(connection, tables, T_DYE, "DELETE FROM p3_dye WHERE instance=?", instanceId);
    deleteIfPresent(
        connection, tables, T_ENCHANTS, "DELETE FROM character_item_enchants WHERE inventory_id=?", instanceId);
    deleteIfPresent(
        connection, tables, T_JEWEL,
        "DELETE FROM p12_item_jewel_sockets WHERE character_id=? AND item_row_id=?",
        characterId, instanceId);
    deleteIfPresent(
        connection, tables, T_STAR,
        "DELETE FROM p12_item_star_engrave WHERE character_id=? AND item_row_id=?",
        characterId, instanceId);
    deleteIfPresent(
        connection, tables, T_STAR_PIECES,
        "DELETE FROM p12_item_star_engrave_pieces WHERE character_id=? AND item_row_id=?",
        characterId, instanceId);
    deleteIfPresent(
        connection, tables, T_BASE_STATUS,
        "DELETE FROM p12_base_status_state WHERE character_id=? AND instance_id=?",
        characterId, instanceId);
    deleteIfPresent(
        connection, tables, T_DICE_REFORGE,
        "DELETE FROM p12_dice_reforge_state WHERE character_id=? AND instance_id=?",
        characterId, instanceId);
    if (itemSerial > 0L) {
      deleteIfPresent(
          connection, tables, T_GIVEN_NAME,
          "DELETE FROM p12_equipment_given_name WHERE character_id=? AND item_serial=?",
          characterId, itemSerial);
    }
  }

  private static void deleteIfPresent(
      Connection connection, Set<String> tables, String table, String sql, Object... args) throws SQLException {
    if (tables.contains(table)) {
      EconomyTransaction.change(connection, sql, args);
    }
  }

  static void restoreBankExtAttrsToEquipment(
      Connection connection, long bankItemId, long characterId, long instanceId, long itemSerial)
      throws SQLException {
    List<ExtAttrRow> rows = readBankExtAttrs(connection, bankItemId);
    for (ExtAttrRow row : rows) {
      // A saved row is mandatory: an unavailable destination must roll back the withdrawal.
      List<String> v = decodeJsonArray(row.payloadJson());
      restoreExtAttrRow(connection, row.attrTable(), characterId, instanceId, itemSerial, v);
    }
  }

  private static void restoreExtAttrRow(
      Connection connection,
      String table,
      long characterId,
      long instanceId,
      long itemSerial,
      List<String> v)
      throws SQLException {
    try {
      switch (table) {
        case T_DYE -> {
          requireFields(table, v, 2);
          restoreOne(connection,
              "INSERT INTO p3_dye(instance,channel,color) VALUES(?,?,?)",
              instanceId, Integer.parseInt(v.get(0)), Integer.parseInt(v.get(1)));
        }
        case T_ENCHANTS -> {
          requireFields(table, v, 10);
          restoreOne(connection,
              "INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,"
                  + "enchant_id,scroll_item_id,grade,stat_key,increase_type,stat_value,"
                  + "relative_rate,market_product_id,applied_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
              characterId, instanceId, Integer.parseInt(v.get(0)), v.get(1), v.get(2),
              v.get(3), v.get(4), v.get(5), Double.parseDouble(v.get(6)),
              Double.parseDouble(v.get(7)), Long.parseLong(v.get(8)), Long.parseLong(v.get(9)));
        }
        case T_JEWEL -> {
          requireFields(table, v, 6);
          restoreOne(connection,
              "INSERT INTO p12_item_jewel_sockets(character_id,item_row_id,socket_count,"
                  + "primary_socket_shape_id,secondary_socket_shape_id,primary_jewel_id,"
                  + "secondary_jewel_id,updated_at) VALUES(?,?,?,?,?,?,?,?)",
              characterId, instanceId, Integer.parseInt(v.get(0)), v.get(1), v.get(2),
              v.get(3), v.get(4), Long.parseLong(v.get(5)));
        }
        case T_STAR -> {
          requireFields(table, v, 2);
          restoreOne(connection,
              "INSERT INTO p12_item_star_engrave(character_id,item_row_id,star_level,updated_at) "
                  + "VALUES(?,?,?,?)",
              characterId, instanceId, Integer.parseInt(v.get(0)), Long.parseLong(v.get(1)));
        }
        case T_STAR_PIECES -> {
          requireFields(table, v, 4);
          restoreOne(connection,
              "INSERT INTO p12_item_star_engrave_pieces(character_id,item_row_id,piece_slot,"
                  + "active,attempt_count,updated_at) VALUES(?,?,?,?,?,?)",
              characterId, instanceId, Integer.parseInt(v.get(0)), Integer.parseInt(v.get(1)),
              Integer.parseInt(v.get(2)), Long.parseLong(v.get(3)));
        }
        case T_BASE_STATUS -> {
          requireFields(table, v, 6);
          restoreOne(connection,
              "INSERT INTO p12_base_status_state(character_id,instance_id,base_status_id,"
                  + "current_value,increase_steps,override_count,block_expiration_ms,updated_at) "
                  + "VALUES(?,?,?,?,?,?,?,?)",
              characterId, instanceId, v.get(0), Double.parseDouble(v.get(1)),
              Integer.parseInt(v.get(2)), Integer.parseInt(v.get(3)),
              Long.parseLong(v.get(4)), Long.parseLong(v.get(5)));
        }
        case T_DICE_REFORGE -> {
          requireFields(table, v, 4);
          restoreOne(connection,
              "INSERT INTO p12_dice_reforge_state(character_id,instance_id,option_slot,"
                  + "event_option_id,reforge_count,updated_at) VALUES(?,?,?,?,?,?)",
              characterId, instanceId, Integer.parseInt(v.get(0)), v.get(1),
              Integer.parseInt(v.get(2)), Long.parseLong(v.get(3)));
        }
        case T_GIVEN_NAME -> {
          requireFields(table, v, 2);
          long updatedAt = Long.parseLong(v.get(1));
          if (itemSerial > 0L) {
            restoreOne(connection,
                "INSERT INTO p12_equipment_given_name(character_id,item_serial,given_name,updated_at) "
                    + "VALUES(?,?,?,?) ON CONFLICT(character_id,item_serial) DO UPDATE SET "
                    + "given_name=excluded.given_name, updated_at=excluded.updated_at",
                characterId, itemSerial, v.get(0), updatedAt);
          }
        }
        default -> throw new SQLException("Unknown bank extended attribute table: " + table);
      }
    } catch (NumberFormatException ex) {
      throw new SQLException("Malformed numeric field in bank extended attribute: " + table, ex);
    }
  }

  private static void restoreOne(Connection connection, String sql, Object... fields)
      throws SQLException {
    int written = EconomyTransaction.change(connection, sql, fields);
    if (written != 1) {
      throw new SQLException("Expected one restored bank attribute, wrote " + written);
    }
  }

  private static void requireFields(String table, List<String> values, int expected)
      throws SQLException {
    if (values.size() != expected) {
      throw new SQLException(
          "Unexpected field count for " + table + ": " + values.size() + " != " + expected);
    }
  }

  private static String encodeJsonArray(Object... values) {
    var sb = new StringBuilder("[");
    for (int i = 0; i < values.length; i++) {
      if (i > 0) {
        sb.append(',');
      }
      Object val = values[i];
      if (val instanceof String text) {
        JsonStrings.appendQuoted(sb, text);
      } else {
        sb.append(val);
      }
    }
    return sb.append(']').toString();
  }

  private static List<String> decodeJsonArray(String json) throws SQLException {
    if (json == null || json.length() < 2 || json.charAt(0) != '[') {
      throw new SQLException("Malformed bank extended attribute payload");
    }
    var out = new ArrayList<String>();
    int idx = 1;
    int len = json.length();
    while (idx < len && json.charAt(idx) != ']') {
      while (idx < len && Character.isWhitespace(json.charAt(idx))) {
        idx++;
      }
      if (idx >= len) {
        throw new SQLException("Unterminated bank extended attribute payload");
      }
      if (json.charAt(idx) == '"') {
        idx = readJsonString(json, idx + 1, out);
      } else {
        idx = readJsonNumber(json, idx, out);
      }
      while (idx < len && Character.isWhitespace(json.charAt(idx))) {
        idx++;
      }
      if (idx < len && json.charAt(idx) == ',') {
        idx++;
      } else if (idx >= len || json.charAt(idx) != ']') {
        throw new SQLException("Expected delimiter in bank extended attribute payload");
      }
    }
    return out;
  }

  private static int readJsonString(String json, int start, List<String> out) throws SQLException {
    var sb = new StringBuilder();
    int i = start;
    while (i < json.length()) {
      char ch = json.charAt(i++);
      if (ch == '"') {
        out.add(sb.toString());
        return i;
      }
      if (ch != '\\') {
        sb.append(ch);
        continue;
      }
      if (i >= json.length()) {
        throw new SQLException("Unterminated escape in bank extended attribute payload");
      }
      char esc = json.charAt(i++);
      switch (esc) {
        case '"', '\\', '/' -> sb.append(esc);
        case 'b' -> sb.append('\b');
        case 'f' -> sb.append('\f');
        case 'n' -> sb.append('\n');
        case 'r' -> sb.append('\r');
        case 't' -> sb.append('\t');
        case 'u' -> {
          if (i + 4 > json.length()) {
            throw new SQLException("Truncated unicode escape in bank extended attribute payload");
          }
          sb.append((char) Integer.parseInt(json.substring(i, i + 4), 16));
          i += 4;
        }
        default -> throw new SQLException("Invalid escape in bank extended attribute payload: " + esc);
      }
    }
    throw new SQLException("Unterminated string in bank extended attribute payload");
  }

  private static int readJsonNumber(String json, int start, List<String> out) throws SQLException {
    int i = start;
    while (i < json.length()) {
      char ch = json.charAt(i);
      if (ch == ',' || ch == ']' || Character.isWhitespace(ch)) {
        break;
      }
      i++;
    }
    if (i == start) {
      throw new SQLException("Empty token in bank extended attribute payload");
    }
    out.add(json.substring(start, i));
    return i;
  }
}

/* 【模块职责】校验装备存仓删除背包行前，按真实 item_serial 关联的 p12_equipment_given_name 已完整迁移至 p8_bank_item_ext_attr。
 * 【上游入口与下游输出】供 BankService.putItemWithSnapshot 在 debitBag 前单行调用；只读查询 character_inventory、p12_equipment_given_name 与 p8_bank_item_ext_attr。
 * 【线程模型与不变量】复用调用方既有 SQLite 写事务连接，不自建事务；发现漏迁或错迁立即抛出 IllegalStateException 触发整笔事务回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整表名、列检查或 payload 核对后，编译并运行 org.jfzr.redteam.race.L081_BankSerialLossTest 复验。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.jfzr.economy.TradeModels;

public final class L081_BankDepositExtAttrGuard {
  public static final String TABLE_INVENTORY = "character_inventory";
  public static final String TABLE_GIVEN_NAME = "p12_equipment_given_name";
  public static final String TABLE_BANK_EXT_ATTR = "p8_bank_item_ext_attr";

  private record GivenNameRow(String givenName, long updatedAt) {}

  private L081_BankDepositExtAttrGuard() {}

  /**
   * Reads the authoritative {@code item_serial} for a bag row from {@code character_inventory}.
   * Returns {@code 0L} on legacy databases without {@code item_serial} or when the row is absent.
   */
  public static long resolveTrueItemSerial(
      Connection connection, long characterId, long inventoryId) throws SQLException {
    Objects.requireNonNull(connection, "connection");
    if (characterId <= 0L || inventoryId <= 0L) {
      return 0L;
    }
    if (!TradeModels.tableExists(connection, TABLE_INVENTORY)
        || !TradeModels.columnExists(connection, TABLE_INVENTORY, "item_serial")) {
      return 0L;
    }
    String sql =
        "SELECT COALESCE(item_serial, 0) FROM character_inventory "
            + "WHERE id = ? AND character_id = ?";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, inventoryId);
      query.setLong(2, characterId);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }

  /**
   * Convenience overload that resolves {@code trueSerial} from {@code character_inventory} before
   * verifying {@code p12_equipment_given_name} migration into {@code p8_bank_item_ext_attr}.
   */
  public static void assertExtAttrsMigrated(
      Connection connection, long characterId, long inventoryId, long bankItemId)
      throws SQLException {
    long trueSerial = resolveTrueItemSerial(connection, characterId, inventoryId);
    assertExtAttrsMigrated(connection, characterId, inventoryId, trueSerial, bankItemId);
  }

  /**
   * Verifies that any {@code p12_equipment_given_name} rows associated with {@code trueSerial}
   * have been migrated into {@code p8_bank_item_ext_attr} for {@code bankItemId}. Throws
   * {@link IllegalStateException} to roll back the enclosing transaction if migration was missed
   * or populated with a mismatched serial's payload.
   */
  public static void assertExtAttrsMigrated(
      Connection connection, long characterId, long inventoryId, long trueSerial, long bankItemId)
      throws SQLException {
    Objects.requireNonNull(connection, "connection");
    if (characterId <= 0L || trueSerial <= 0L) {
      return;
    }
    if (!TradeModels.tableExists(connection, TABLE_GIVEN_NAME)) {
      return;
    }
    List<GivenNameRow> sourceRows = readSourceGivenNames(connection, characterId, trueSerial);
    if (sourceRows.isEmpty()) {
      return;
    }
    if (bankItemId <= 0L || !TradeModels.tableExists(connection, TABLE_BANK_EXT_ATTR)) {
      throw new IllegalStateException(
          buildMissingMessage(characterId, inventoryId, trueSerial, bankItemId, sourceRows.size(), 0));
    }
    List<String> migratedPayloads = readMigratedGivenNamePayloads(connection, bankItemId);
    if (migratedPayloads.size() < sourceRows.size()) {
      throw new IllegalStateException(
          buildMissingMessage(
              characterId,
              inventoryId,
              trueSerial,
              bankItemId,
              sourceRows.size(),
              migratedPayloads.size()));
    }
    verifyAllPayloadsPresent(characterId, inventoryId, trueSerial, bankItemId, sourceRows, migratedPayloads);
  }

  private static List<GivenNameRow> readSourceGivenNames(
      Connection connection, long characterId, long trueSerial) throws SQLException {
    String sql =
        "SELECT given_name, updated_at FROM p12_equipment_given_name "
            + "WHERE character_id = ? AND item_serial = ?";
    var out = new ArrayList<GivenNameRow>();
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, characterId);
      query.setLong(2, trueSerial);
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          out.add(new GivenNameRow(rows.getString(1), rows.getLong(2)));
        }
      }
    }
    return out;
  }

  private static List<String> readMigratedGivenNamePayloads(
      Connection connection, long bankItemId) throws SQLException {
    String sql =
        "SELECT payload_json FROM p8_bank_item_ext_attr "
            + "WHERE bank_item_id = ? AND attr_table = ? ORDER BY row_seq";
    var out = new ArrayList<String>();
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, bankItemId);
      query.setString(2, TABLE_GIVEN_NAME);
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          out.add(rows.getString(1));
        }
      }
    }
    return out;
  }

  private static void verifyAllPayloadsPresent(
      long characterId,
      long inventoryId,
      long trueSerial,
      long bankItemId,
      List<GivenNameRow> sourceRows,
      List<String> migratedPayloads) {
    for (GivenNameRow row : sourceRows) {
      String expected = encodeGivenNamePayload(row.givenName(), row.updatedAt());
      if (!migratedPayloads.contains(expected)) {
        throw new IllegalStateException(
            "L081 bank deposit ext-attr mismatch: characterId="
                + characterId
                + ", inventoryId="
                + inventoryId
                + ", trueSerial="
                + trueSerial
                + ", bankItemId="
                + bankItemId
                + ", expectedPayload="
                + expected
                + ", actualCount="
                + migratedPayloads.size());
      }
    }
  }

  private static String buildMissingMessage(
      long characterId,
      long inventoryId,
      long trueSerial,
      long bankItemId,
      int expectedCount,
      int actualCount) {
    return "L081 bank deposit ext-attr migration missing: characterId="
        + characterId
        + ", inventoryId="
        + inventoryId
        + ", trueSerial="
        + trueSerial
        + ", bankItemId="
        + bankItemId
        + ", expectedRows="
        + expectedCount
        + ", migratedRows="
        + actualCount;
  }

  private static String encodeGivenNamePayload(String givenName, long updatedAt) {
    var sb = new StringBuilder("[");
    appendJsonString(sb, givenName == null ? "" : givenName);
    sb.append(',').append(updatedAt).append(']');
    return sb.toString();
  }

  private static void appendJsonString(StringBuilder sb, String text) {
    sb.append('"');
    for (int i = 0; i < text.length(); i++) {
      appendJsonChar(sb, text.charAt(i));
    }
    sb.append('"');
  }

  private static void appendJsonChar(StringBuilder sb, char ch) {
    switch (ch) {
      case '"' -> sb.append("\\\"");
      case '\\' -> sb.append("\\\\");
      case '\b' -> sb.append("\\b");
      case '\f' -> sb.append("\\f");
      case '\n' -> sb.append("\\n");
      case '\r' -> sb.append("\\r");
      case '\t' -> sb.append("\\t");
      default -> {
        if (ch < 0x20) {
          sb.append(String.format("\\u%04x", (int) ch));
        } else {
          sb.append(ch);
        }
      }
    }
  }
}

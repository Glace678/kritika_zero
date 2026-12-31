// 【职责】保存、读取、列出和移除玩家尚未确认的装备鉴定候选。
// 【上下游】普通装备鉴定事务调用；用同一 SQLite 连接读写候选、原词条和锁定序号。
// 【不变量】按角色与装备实例隔离；未点确认前不会修改实际装备属性。
// 【修改指南】回归保存→重新读取→确认或取消，非法候选不能当成空结果。
package org.jfzr.economy;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;

final class ReidentifyDrafts {
  private ReidentifyDrafts() {}

  record PendingRecord(
      long instanceId,
      Map<String, Double> candidateOptions,
      Map<String, Double> baselineOptions,
      List<Integer> lockedIndices,
      String protectorItemId,
      String evaluationItemId,
      String catalystItemId,
      long createdAtMs) {}

  private static void ensurePendingTable(Connection connection) throws SQLException {
    try (var st = connection.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS pending_reidentify_options("
              + "character_id INTEGER NOT NULL,"
              + "instance_id INTEGER NOT NULL,"
              + "candidate_options_json TEXT NOT NULL,"
              + "baseline_options_json TEXT NOT NULL DEFAULT '',"
              + "locked_indices_json TEXT NOT NULL,"
              + "protector_item_id TEXT NOT NULL DEFAULT '',"
              + "evaluation_item_id TEXT NOT NULL DEFAULT '',"
              + "catalyst_item_id TEXT NOT NULL DEFAULT '',"
              + "created_at_ms INTEGER NOT NULL,"
              + "PRIMARY KEY(character_id, instance_id))");
    }
    if (!TradeModels.columnExists(
        connection, "pending_reidentify_options", "baseline_options_json")) {
      try (var st = connection.createStatement()) {
        st.execute(
            "ALTER TABLE pending_reidentify_options "
                + "ADD COLUMN baseline_options_json TEXT NOT NULL DEFAULT ''");
      }
    }
  }

  static void savePending(Connection connection, long owner, PendingRecord record)
      throws SQLException {
    ensurePendingTable(connection);
    String sql =
        "INSERT INTO pending_reidentify_options("
            + "character_id,instance_id,candidate_options_json,baseline_options_json,"
            + "locked_indices_json,protector_item_id,evaluation_item_id,catalyst_item_id,"
            + "created_at_ms) "
            + "VALUES(?,?,?,?,?,?,?,?,?) "
            + "ON CONFLICT(character_id,instance_id) DO UPDATE SET "
            + "candidate_options_json=excluded.candidate_options_json,"
            + "baseline_options_json=excluded.baseline_options_json,"
            + "locked_indices_json=excluded.locked_indices_json,"
            + "protector_item_id=excluded.protector_item_id,"
            + "evaluation_item_id=excluded.evaluation_item_id,"
            + "catalyst_item_id=excluded.catalyst_item_id,"
            + "created_at_ms=excluded.created_at_ms";
    if (EconomyTransaction.change(
            connection,
            sql,
            owner,
            record.instanceId(),
            encodeOptionsJson(record.candidateOptions()),
            encodeBaselineOptionsJson(record.baselineOptions()),
            encodeIndicesJson(record.lockedIndices()),
            record.protectorItemId(),
            record.evaluationItemId(),
            record.catalystItemId(),
            record.createdAtMs()) != 1) {
      throw new SQLException("Pending reidentify record not persisted");
    }
  }

  static PendingRecord loadPending(Connection connection, long owner, Long instanceId)
      throws SQLException {
    ensurePendingTable(connection);
    String suffix = instanceId == null
        ? " ORDER BY created_at_ms DESC, instance_id DESC LIMIT 1" : " AND instance_id=?";
    String sql = "SELECT instance_id,candidate_options_json,baseline_options_json,locked_indices_json,"
        + "protector_item_id,evaluation_item_id,catalyst_item_id,created_at_ms,"
        + "json_valid(candidate_options_json),json_valid(baseline_options_json) "
        + "FROM pending_reidentify_options WHERE character_id=?" + suffix;
    try (var statement = connection.prepareStatement(sql)) {
      statement.setLong(1, owner);
      if (instanceId != null) {
        statement.setLong(2, instanceId);
      }
      try (var rows = statement.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        String baselineJson = rows.getString(3);
        boolean savedBaseline = baselineJson != null && !baselineJson.isBlank();
        if (rows.getInt(9) != 1 || (savedBaseline && rows.getInt(10) != 1)) {
          throw new IllegalArgumentException("Corrupt pending options JSON");
        }
        return new PendingRecord(
            rows.getLong(1),
            decodeOptionsJson(connection, rows.getString(2)),
            decodeBaselineOptionsJson(connection, baselineJson),
            decodeIndicesJson(rows.getString(4)),
            rows.getString(5),
            rows.getString(6),
            rows.getString(7),
            rows.getLong(8));
      }
    }
  }

  static List<Long> listPendingInstanceIds(Connection connection, long owner) throws SQLException {
    if (!TradeModels.tableExists(connection, "pending_reidentify_options")) {
      return List.of();
    }
    var ids = new ArrayList<Long>();
    String sql =
        "SELECT instance_id FROM pending_reidentify_options "
            + "WHERE character_id=? ORDER BY created_at_ms DESC, instance_id DESC";
    try (var statement = connection.prepareStatement(sql)) {
      statement.setLong(1, owner);
      try (var rows = statement.executeQuery()) {
        while (rows.next()) {
          ids.add(rows.getLong(1));
        }
      }
    }
    return ids;
  }

  static int deletePending(Connection connection, long owner, long instanceId) throws SQLException {
    if (!TradeModels.tableExists(connection, "pending_reidentify_options")) {
      return 0;
    }
    return EconomyTransaction.change(
        connection,
        "DELETE FROM pending_reidentify_options WHERE character_id=? AND instance_id=?",
        owner,
        instanceId);
  }

  private static String encodeBaselineOptionsJson(Map<String, Double> baselineOptions) {
    if (baselineOptions == null || baselineOptions.isEmpty()) {
      return "";
    }
    return encodeOptionsJson(baselineOptions);
  }

  private static Map<String, Double> decodeBaselineOptionsJson(Connection connection, String json)
      throws SQLException {
    if (json == null || json.isBlank()) {
      return Map.of();
    }
    return decodeOptionsJson(connection, json);
  }

  private static String encodeOptionsJson(Map<String, Double> options) {
    var values = new StringJoiner(",", "{", "}");
    for (var entry : options.entrySet()) {
      if (!Double.isFinite(entry.getValue())) {
        throw new IllegalArgumentException("Non-finite pending option value");
      }
      values.add(quoteKey(entry.getKey()) + ":" + entry.getValue());
    }
    return values.toString();
  }

  private static String quoteKey(String key) {
    var quoted = new StringBuilder().append('"');
    for (int index = 0; index < key.length(); index++) {
      char letter = key.charAt(index);
      if (letter == '"' || letter == '\\') {
        quoted.append('\\').append(letter);
      } else if (letter < 0x20) {
        quoted.append("\\u00").append(Character.forDigit(letter >> 4, 16))
            .append(Character.forDigit(letter & 15, 16));
      } else {
        quoted.append(letter);
      }
    }
    return quoted.append('"').toString();
  }

  private static LinkedHashMap<String, Double> decodeOptionsJson(Connection connection, String json)
      throws SQLException {
    if (json == null || !json.stripLeading().startsWith("{")) {
      throw new IllegalArgumentException("Corrupt pending options object");
    }
    // SQLite already parses the saved JSON; splitting on commas/colons changes legitimate status names.
    var options = new LinkedHashMap<String, Double>();
    try (var query = connection.prepareStatement("SELECT key,type,atom FROM json_each(?)")) {
      query.setString(1, json);
      try (var entries = query.executeQuery()) {
        while (entries.next()) {
          String type = entries.getString(2);
          double value = entries.getDouble(3);
          if (!("integer".equals(type) || "real".equals(type)) || !Double.isFinite(value)) {
            throw new IllegalArgumentException("Non-numeric or non-finite pending option value");
          }
          options.put(entries.getString(1), value);
        }
      }
    }
    return options;
  }

  private static String encodeIndicesJson(List<Integer> indices) {
    var sb = new StringBuilder("[");
    for (int i = 0; i < indices.size(); i++) {
      if (i > 0) {
        sb.append(',');
      }
      sb.append(indices.get(i));
    }
    return sb.append(']').toString();
  }

  private static List<Integer> decodeIndicesJson(String json) {
    String trimmed = json == null ? "" : json.trim();
    if (!trimmed.startsWith("[") || !trimmed.endsWith("]")) {
      throw new IllegalArgumentException("Corrupt pending locked_indices_json");
    }
    String inner = trimmed.substring(1, trimmed.length() - 1).trim();
    if (inner.isEmpty()) {
      return List.of();
    }
    var list = new ArrayList<Integer>();
    for (String token : inner.split(",")) {
      list.add(Integer.parseInt(token.trim()));
    }
    return List.copyOf(list);
  }

}

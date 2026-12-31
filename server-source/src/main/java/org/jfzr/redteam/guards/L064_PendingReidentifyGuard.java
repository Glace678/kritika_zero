// 【模块职责】提供重鉴定待确认队列同事务作废与孤儿记录自动清理扫描防御胶囊（L064 V2A/V2B）。
// 【上游入口与下游输出】供 0xCA0C/0xDAFF/分解/出售及 confirmPendingReidentify 接线调用；仅操作既有 pending_reidentify_options 并只读关联 character_inventory。
// 【线程模型与不变量】无共享可变状态；invalidatePendingInTx 严格复用调用方事务，pruneOrphanPendingStandalone 在独立写事务中提交，不新增或修改表结构。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更后运行 python3 server-source/build.py 与 java -ea org.jfzr.redteam.fuzz.L064_EnhanceEnchantFuzzTest 验证。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.data.Database;

/**
 * Zero-conflict defense capsule for pending reidentify queue state machine (L064 V2A & V2B).
 */
public final class L064_PendingReidentifyGuard {
  private static final String PENDING_TABLE = "pending_reidentify_options";
  private static final String INVENTORY_TABLE = "character_inventory";

  public record PendingEntry(
      long characterId,
      long instanceId,
      Map<String, Double> candidateOptions,
      List<Integer> lockedIndices,
      String protectorItemId,
      String evaluationItemId,
      String catalystItemId,
      long createdAtMs) {}

  private L064_PendingReidentifyGuard() {}

  /**
   * Deletes any pending reidentify snapshot for (characterId, instanceId) inside the caller's
   * active SQLite transaction (e.g. 0xCA0C single-line reroll, 0xDAFF reroll, disassemble, sell,
   * or ownership transfer). Does not commit or roll back {@code conn}.
   */
  public static int invalidatePendingInTx(Connection conn, long characterId, long instanceId)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    validatePositiveId(characterId, "characterId");
    validatePositiveId(instanceId, "instanceId");
    if (!tableExists(conn, PENDING_TABLE)) {
      return 0;
    }
    String sql = "DELETE FROM pending_reidentify_options WHERE character_id=? AND instance_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setLong(2, instanceId);
      return ps.executeUpdate();
    }
  }

  /**
   * Prunes orphan pending rows for {@code characterId} in an independent BEGIN IMMEDIATE
   * transaction so cleanup is durably committed even if a subsequent business transaction rolls
   * back.
   */
  public static int pruneOrphanPendingStandalone(Database db, long characterId)
      throws SQLException {
    Objects.requireNonNull(db, "db");
    validatePositiveId(characterId, "characterId");
    try (Connection conn = db.open();
        Statement tx = conn.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      return commitOrRollbackPrune(conn, tx, characterId);
    }
  }

  /**
   * Deletes orphan rows in {@code pending_reidentify_options} for {@code characterId} where the
   * referenced equipment no longer exists in {@code character_inventory}, has changed owner, is no
   * longer an active bag/worn equipment row, or has expired.
   */
  public static int pruneOrphanPending(Connection conn, long characterId) throws SQLException {
    Objects.requireNonNull(conn, "conn");
    validatePositiveId(characterId, "characterId");
    if (!tableExists(conn, PENDING_TABLE) || !tableExists(conn, INVENTORY_TABLE)) {
      return 0;
    }
    String expireFilter = expireFilterSql(conn);
    String sql =
        "DELETE FROM pending_reidentify_options "
            + "WHERE character_id=? "
            + "AND NOT EXISTS ("
            + "  SELECT 1 FROM character_inventory v "
            + "  WHERE v.id = pending_reidentify_options.instance_id "
            + "    AND v.character_id = pending_reidentify_options.character_id "
            + "    AND v.stack_count = 1 "
            + "    AND (v.equipped = 1 OR v.slot_index >= 0)"
            + expireFilter
            + ")";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      return ps.executeUpdate();
    }
  }

  /**
   * First prunes orphan pending rows for {@code characterId}, then selects either the specified
   * {@code optionalInstanceId} or the latest valid pending record ordered by
   * {@code created_at_ms DESC, instance_id DESC LIMIT 1}.
   *
   * <p>When invoked on a standalone connection (auto-commit pre-step before opening a business
   * transaction), orphan deletion commits immediately and survives subsequent business rollbacks.
   */
  public static PendingEntry pruneOrphanPendingAndSelectLatest(
      Connection conn, long characterId, Long optionalInstanceId) throws SQLException {
    Objects.requireNonNull(conn, "conn");
    validatePositiveId(characterId, "characterId");
    if (optionalInstanceId != null) {
      validatePositiveId(optionalInstanceId, "optionalInstanceId");
    }
    if (!tableExists(conn, PENDING_TABLE)) {
      return null;
    }
    pruneOrphanPending(conn, characterId);
    return selectValidPending(conn, characterId, optionalInstanceId);
  }

  private static int commitOrRollbackPrune(Connection conn, Statement tx, long characterId)
      throws SQLException {
    try {
      int removed = pruneOrphanPending(conn, characterId);
      tx.execute("COMMIT");
      return removed;
    } catch (SQLException | RuntimeException | Error original) {
      rollbackQuietly(tx, original);
      throw original;
    }
  }

  private static void rollbackQuietly(Statement tx, Throwable original) {
    try {
      tx.execute("ROLLBACK");
    } catch (SQLException rollbackError) {
      original.addSuppressed(rollbackError);
    }
  }

  private static PendingEntry selectValidPending(
      Connection conn, long characterId, Long optionalInstanceId) throws SQLException {
    String sql = buildSelectSql(optionalInstanceId != null);
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      if (optionalInstanceId != null) {
        ps.setLong(2, optionalInstanceId);
      }
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return mapEntry(characterId, rs);
      }
    }
  }

  private static String buildSelectSql(boolean byInstance) {
    String base =
        "SELECT instance_id, candidate_options_json, locked_indices_json, "
            + "protector_item_id, evaluation_item_id, catalyst_item_id, created_at_ms "
            + "FROM pending_reidentify_options WHERE character_id=? ";
    if (byInstance) {
      return base + "AND instance_id=?";
    }
    return base + "ORDER BY created_at_ms DESC, instance_id DESC LIMIT 1";
  }

  private static PendingEntry mapEntry(long characterId, ResultSet rs) throws SQLException {
    Map<String, Double> options = decodeOptionsJson(rs.getString(2));
    List<Integer> locked = decodeIndicesJson(rs.getString(3));
    return new PendingEntry(
        characterId,
        rs.getLong(1),
        Collections.unmodifiableMap(options),
        locked,
        nonNull(rs.getString(4)),
        nonNull(rs.getString(5)),
        nonNull(rs.getString(6)),
        rs.getLong(7));
  }

  private static String expireFilterSql(Connection conn) throws SQLException {
    if (!columnExists(conn, INVENTORY_TABLE, "expire_time")) {
      return "";
    }
    return " AND (COALESCE(v.expire_time,'')='' OR julianday(v.expire_time)>julianday('now'))";
  }

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean columnExists(Connection conn, String tableName, String columnName)
      throws SQLException {
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("PRAGMA table_info(" + tableName + ")")) {
      while (rs.next()) {
        if (columnName.equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }

  private static Map<String, Double> decodeOptionsJson(String json) {
    var map = new LinkedHashMap<String, Double>();
    String trimmed = nonNull(json).trim();
    if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) {
      throw new IllegalArgumentException("Corrupt pending candidate_options_json");
    }
    String inner = trimmed.substring(1, trimmed.length() - 1).trim();
    if (inner.isEmpty()) {
      return map;
    }
    for (String pair : inner.split(",")) {
      parseOptionPair(pair, map);
    }
    return map;
  }

  private static void parseOptionPair(String pair, Map<String, Double> out) {
    int colon = pair.indexOf(':');
    if (colon <= 0) {
      throw new IllegalArgumentException("Corrupt pending option entry");
    }
    String rawKey = pair.substring(0, colon).trim();
    String rawVal = pair.substring(colon + 1).trim();
    if (!rawKey.startsWith("\"") || !rawKey.endsWith("\"") || rawKey.length() < 2) {
      throw new IllegalArgumentException("Corrupt pending option key");
    }
    double parsed = Double.parseDouble(rawVal);
    if (!Double.isFinite(parsed)) {
      throw new IllegalArgumentException("Non-finite pending option value");
    }
    out.put(rawKey.substring(1, rawKey.length() - 1), parsed);
  }

  private static List<Integer> decodeIndicesJson(String json) {
    String trimmed = nonNull(json).trim();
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

  private static void validatePositiveId(long id, String field) {
    if (id <= 0) {
      throw new IllegalArgumentException("Invalid " + field + ": " + id);
    }
  }

  private static String nonNull(String value) {
    return value == null ? "" : value;
  }
}

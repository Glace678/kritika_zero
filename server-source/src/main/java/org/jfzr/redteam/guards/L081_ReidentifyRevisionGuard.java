// 【模块职责】提供重鉴定暂存防覆盖、装备词条版本摘要校验、孤儿行自愈与同事务清理防护胶囊。
// 【上游入口与下游输出】供 RepairAndOptionService、EconomyPacketRouter、TradeModels、DisassembleService 在既有写事务内调用。
// 【线程模型与不变量】无状态纯静态工具，全部 SQL 在调用方 BEGIN IMMEDIATE 连接内执行；不修改原版词条权重与池子分布。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更校验或清理规则后必须全量运行 EnhanceReidentifyRaceTest 验证 3A/3B/3C。

package org.jfzr.redteam.guards;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.jfzr.economy.TradeModels;

/**
 * L081 standalone revision and anti-overwrite guard capsule for equipment reidentify pending state.
 */
public final class L081_ReidentifyRevisionGuard {
  public static final String PENDING_TABLE = "pending_reidentify_options";
  public static final String REVISION_TABLE = "l081_pending_reidentify_revisions";
  private static final String IDENTIFY_SOURCE = "p3:SDB-identify";
  private static final char[] HEX = "0123456789abcdef".toCharArray();

  private static final String OWNED_GEAR_SQL =
      "SELECT 1 FROM character_inventory v "
          + "JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id "
          + "LEFT JOIN character_equipment e ON e.character_id=v.character_id AND e.instance_id=v.id "
          + "WHERE v.character_id=? AND v.id=? AND v.stack_count=1 "
          + "AND ((e.slot IS NOT NULL AND v.equipped=1) "
          + "OR (e.slot IS NULL AND v.equipped=0 AND v.slot_index>=0)) "
          + "AND i.InventoryTab='EQUIPMENT_TAB' AND COALESCE(i.EquipInfo_EquipPart,'')<>''";

  public record SelectedPending(
      long instanceId,
      String candidateOptionsJson,
      String lockedIndicesJson,
      String protectorItemId,
      String evaluationItemId,
      String catalystItemId,
      long createdAtMs) {}

  public record PendingSelection(SelectedPending active, List<Long> purgedInstanceIds) {}

  private L081_ReidentifyRevisionGuard() {}

  /** Idempotently creates the sidecar revision table; safe to call outside or inside a write tx. */
  public static void ensureRevisionTable(Connection connection) throws SQLException {
    Objects.requireNonNull(connection, "connection");
    try (Statement st = connection.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS "
              + REVISION_TABLE
              + "("
              + "character_id INTEGER NOT NULL,"
              + "instance_id INTEGER NOT NULL,"
              + "base_option_digest TEXT NOT NULL,"
              + "created_at_ms INTEGER NOT NULL,"
              + "PRIMARY KEY(character_id, instance_id))");
    }
  }

  /**
   * (a) Rejects staging a new pending reidentify candidate while an unconfirmed pending row exists
   * for the same (owner, instanceId), preventing silent ON CONFLICT DO UPDATE overwrites and wasted
   * catalysts under concurrent 0xD73C requests.
   */
  public static void assertNoActivePending(Connection connection, long owner, long instanceId)
      throws SQLException {
    Objects.requireNonNull(connection, "connection");
    requirePositiveIds(owner, instanceId);
    if (!TradeModels.tableExists(connection, PENDING_TABLE)) {
      return;
    }
    String sql =
        "SELECT 1 FROM " + PENDING_TABLE + " WHERE character_id=? AND instance_id=? LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setLong(2, instanceId);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          throw new IllegalArgumentException(
              "Active pending reidentify already exists for owner="
                  + owner
                  + " instanceId="
                  + instanceId);
        }
      }
    }
  }

  /**
   * (b) Computes a deterministic SHA-256 revision digest of an owned equipment's current
   * identified options and metadata so confirmation can detect intervening 0xCA0C / 0xDAFF changes.
   */
  public static String computeOptionRevisionDigest(
      Connection connection, long owner, long instanceId) throws SQLException {
    Objects.requireNonNull(connection, "connection");
    requirePositiveIds(owner, instanceId);
    String header = readOwnedGearHeader(connection, owner, instanceId);
    StringBuilder payload = new StringBuilder(header).append("|opts=");
    String sql =
        "SELECT status_key, value FROM equipment_instance_status "
            + "WHERE instance_id=? AND kind='STATUS' AND source=? ORDER BY status_key ASC";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      ps.setString(2, IDENTIFY_SOURCE);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          double normalized = rs.getDouble(2) == 0.0d ? 0.0d : rs.getDouble(2);
          payload
              .append(rs.getString(1))
              .append('=')
              .append(Long.toHexString(Double.doubleToLongBits(normalized)))
              .append(';');
        }
      }
    }
    return sha256Hex(payload.toString());
  }

  /**
   * Records the baseline option digest for a newly staged pending reidentify. Refuses to overwrite
   * an existing active revision record for the same (owner, instanceId).
   */
  public static void recordPendingRevision(
      Connection connection, long owner, long instanceId, String baseOptionDigest)
      throws SQLException {
    Objects.requireNonNull(connection, "connection");
    requirePositiveIds(owner, instanceId);
    if (baseOptionDigest == null || baseOptionDigest.isBlank()) {
      throw new IllegalArgumentException("Missing base option revision digest");
    }
    ensureRevisionTable(connection);
    String sql =
        "INSERT INTO "
            + REVISION_TABLE
            + "(character_id,instance_id,base_option_digest,created_at_ms) VALUES(?,?,?,?)";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setLong(2, instanceId);
      ps.setString(3, baseOptionDigest);
      ps.setLong(4, System.currentTimeMillis());
      if (ps.executeUpdate() != 1) {
        throw new SQLException("Pending revision digest not persisted");
      }
    } catch (SQLException conflict) {
      if (isConstraintViolation(conflict)) {
        throw new IllegalArgumentException(
            "Active pending revision already exists for owner="
                + owner
                + " instanceId="
                + instanceId,
            conflict);
      }
      throw conflict;
    }
  }

  /**
   * Verifies before confirmation that the equipment's current option revision digest still matches
   * the baseline digest captured when pending was staged. If expectedDigest is null, reads it from
   * {@link #REVISION_TABLE}.
   */
  public static void verifyOptionRevisionUnchanged(
      Connection connection, long owner, long instanceId, String expectedDigest)
      throws SQLException {
    Objects.requireNonNull(connection, "connection");
    requirePositiveIds(owner, instanceId);
    String baseline = expectedDigest;
    if (baseline == null || baseline.isBlank()) {
      baseline = loadRecordedRevision(connection, owner, instanceId);
    }
    if (baseline == null || baseline.isBlank()) {
      throw new IllegalArgumentException(
          "Missing baseline option revision for owner=" + owner + " instanceId=" + instanceId);
    }
    String current = computeOptionRevisionDigest(connection, owner, instanceId);
    if (!baseline.equals(current)) {
      throw new IllegalArgumentException(
          "Stale pending reidentify rejected: equipment options changed since staging");
    }
  }

  /**
   * (c) Purges orphan pending rows whose equipment is no longer owned by {@code owner} (e.g.
   * escrowed into Live Trade, disassembled, mailed, or expired) and returns the newest still-valid
   * pending record.
   */
  public static PendingSelection purgeOrphanAndSelectValidPending(
      Connection connection, long owner, Long instanceId) throws SQLException {
    Objects.requireNonNull(connection, "connection");
    if (owner <= 0L) {
      throw new IllegalArgumentException("Invalid owner: " + owner);
    }
    if (instanceId != null && instanceId <= 0L) {
      throw new IllegalArgumentException("Invalid instanceId: " + instanceId);
    }
    if (!TradeModels.tableExists(connection, PENDING_TABLE)) {
      return new PendingSelection(null, List.of());
    }
    List<SelectedPending> candidates = queryPendingCandidates(connection, owner, instanceId);
    SelectedPending active = null;
    List<Long> purged = new ArrayList<>();
    for (SelectedPending row : candidates) {
      if (isOwnedEquipment(connection, owner, row.instanceId())) {
        if (active == null) {
          active = row;
        }
      } else {
        clearPendingInTx(connection, owner, row.instanceId());
        purged.add(row.instanceId());
      }
    }
    return new PendingSelection(active, List.copyOf(purged));
  }

  /**
   * (d) Atomically deletes pending reidentify state (and its revision sidecar row) inside the
   * caller's active transaction. Intended for 0xCA0C, 0xDAFF, trade escrow, and disassembly.
   */
  public static int clearPendingInTx(Connection connection, long owner, long instanceId)
      throws SQLException {
    Objects.requireNonNull(connection, "connection");
    requirePositiveIds(owner, instanceId);
    int deleted = 0;
    if (TradeModels.tableExists(connection, PENDING_TABLE)) {
      deleted = deleteByOwnerAndInstance(connection, PENDING_TABLE, owner, instanceId);
    }
    if (TradeModels.tableExists(connection, REVISION_TABLE)) {
      deleteByOwnerAndInstance(connection, REVISION_TABLE, owner, instanceId);
    }
    return deleted;
  }

  private static void requirePositiveIds(long owner, long instanceId) {
    if (owner <= 0L || instanceId <= 0L) {
      throw new IllegalArgumentException(
          "Invalid owner or instanceId: owner=" + owner + " instanceId=" + instanceId);
    }
  }

  private static String readOwnedGearHeader(Connection connection, long owner, long instanceId)
      throws SQLException {
    String sql =
        "SELECT COALESCE(option_choice,''), COALESCE(grade,''), COALESCE(enhance_level,0) "
            + "FROM character_inventory WHERE character_id=? AND id=?";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setLong(2, instanceId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalArgumentException(
              "Not owned equipment: owner=" + owner + " instanceId=" + instanceId);
        }
        return "owner="
            + owner
            + "|id="
            + instanceId
            + "|choice="
            + rs.getString(1)
            + "|grade="
            + rs.getString(2)
            + "|enh="
            + rs.getInt(3);
      }
    }
  }

  private static String loadRecordedRevision(Connection connection, long owner, long instanceId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, REVISION_TABLE)) {
      return null;
    }
    String sql =
        "SELECT base_option_digest FROM "
            + REVISION_TABLE
            + " WHERE character_id=? AND instance_id=?";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setLong(2, instanceId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static List<SelectedPending> queryPendingCandidates(
      Connection connection, long owner, Long instanceId) throws SQLException {
    String sql =
        instanceId != null
            ? "SELECT instance_id,candidate_options_json,locked_indices_json,"
                + "protector_item_id,evaluation_item_id,catalyst_item_id,created_at_ms "
                + "FROM "
                + PENDING_TABLE
                + " WHERE character_id=? AND instance_id=?"
            : "SELECT instance_id,candidate_options_json,locked_indices_json,"
                + "protector_item_id,evaluation_item_id,catalyst_item_id,created_at_ms "
                + "FROM "
                + PENDING_TABLE
                + " WHERE character_id=? ORDER BY created_at_ms DESC, instance_id DESC";
    List<SelectedPending> out = new ArrayList<>();
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, owner);
      if (instanceId != null) {
        ps.setLong(2, instanceId);
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(
              new SelectedPending(
                  rs.getLong(1),
                  rs.getString(2),
                  rs.getString(3),
                  rs.getString(4),
                  rs.getString(5),
                  rs.getString(6),
                  rs.getLong(7)));
        }
      }
    }
    return out;
  }

  private static boolean isOwnedEquipment(Connection connection, long owner, long instanceId)
      throws SQLException {
    String expireFilter =
        TradeModels.columnExists(connection, "character_inventory", "expire_time")
            ? " AND (COALESCE(v.expire_time,'')='' OR julianday(v.expire_time)>julianday('now'))"
            : "";
    try (PreparedStatement ps =
        connection.prepareStatement(OWNED_GEAR_SQL + expireFilter + " LIMIT 1")) {
      ps.setLong(1, owner);
      ps.setLong(2, instanceId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static int deleteByOwnerAndInstance(
      Connection connection, String table, long owner, long instanceId) throws SQLException {
    String sql = "DELETE FROM " + table + " WHERE character_id=? AND instance_id=?";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setLong(2, instanceId);
      return ps.executeUpdate();
    }
  }

  private static boolean isConstraintViolation(SQLException error) {
    int code = error.getErrorCode();
    if (code == 19) {
      return true;
    }
    String msg = error.getMessage();
    return msg != null && msg.contains("SQLITE_CONSTRAINT");
  }

  private static String sha256Hex(String text) {
    try {
      byte[] digest =
          MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
      char[] out = new char[digest.length * 2];
      for (int i = 0; i < digest.length; i++) {
        int b = digest[i] & 0xFF;
        out[i * 2] = HEX[b >>> 4];
        out[i * 2 + 1] = HEX[b & 0x0F];
      }
      return new String(out);
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("SHA-256 unavailable", impossible);
    }
  }
}

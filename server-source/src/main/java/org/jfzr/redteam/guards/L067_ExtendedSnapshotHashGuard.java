// 【模块职责】为回退交易锁单快照补齐 p3_dye 染色表与 p12_equipment_given_name 装备刻名表的确定性 SHA-256 摘要输入。
// 【上游入口与下游输出】供 TradeEscrowBook.hashExtensionMetadata 解锁期单行接线调用；只读查询当前连接并写入调用方 MessageDigest。
// 【线程模型与不变量】无状态纯只读守卫，线程安全；缺表时经 TradeModels.tableExists 跳过，p12_equipment_given_name 严格按 canonicalUid 查询。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更表列或编码格式后同步核对 EscrowExtendedMetadataSnapshot 并运行 L067_SnapshotHashExtMetaFuzzTest。

package org.jfzr.redteam.guards;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import org.jfzr.economy.TradeModels;

/**
 * Zero-conflict L067 guard capsule closing the snapshot-hash blind spot for {@code p3_dye} and
 * {@code p12_equipment_given_name} in {@code TradeEscrowBook.hashExtensionMetadata}.
 */
public final class L067_ExtendedSnapshotHashGuard {
  private static final String TABLE_DYE = "p3_dye";
  private static final String TABLE_GIVEN_NAME = "p12_equipment_given_name";

  private static final String SELECT_DYE_SQL =
      "SELECT channel, color FROM p3_dye WHERE instance = ? ORDER BY channel, color";
  private static final String SELECT_GIVEN_NAME_SQL =
      "SELECT given_name, updated_at FROM p12_equipment_given_name "
          + "WHERE character_id = ? AND item_serial = ? ORDER BY given_name, updated_at";

  private L067_ExtendedSnapshotHashGuard() {}

  /**
   * Appends deterministic digest bytes for {@code p3_dye} (keyed by {@code rowId}) and {@code
   * p12_equipment_given_name} (keyed by {@code ownerId} and {@code canonicalUid}, matching {@code
   * EscrowExtendedMetadataSnapshot} {@code keyByItemUid=true}). Missing tables are skipped safely.
   */
  public static void appendMissingExtendedMeta(
      MessageDigest md, Connection conn, int ownerId, long rowId, long canonicalUid)
      throws SQLException {
    Objects.requireNonNull(md, "md");
    Objects.requireNonNull(conn, "conn");
    appendDyeMetadata(md, conn, rowId);
    appendGivenNameMetadata(md, conn, ownerId, canonicalUid);
  }

  private static void appendDyeMetadata(MessageDigest md, Connection conn, long rowId)
      throws SQLException {
    if (!TradeModels.tableExists(conn, TABLE_DYE)) {
      return;
    }
    updateString(md, TABLE_DYE);
    try (PreparedStatement stmt = conn.prepareStatement(SELECT_DYE_SQL)) {
      stmt.setLong(1, rowId);
      hashResultRows(md, stmt);
    }
  }

  private static void appendGivenNameMetadata(
      MessageDigest md, Connection conn, int ownerId, long canonicalUid) throws SQLException {
    if (!TradeModels.tableExists(conn, TABLE_GIVEN_NAME)) {
      return;
    }
    updateString(md, TABLE_GIVEN_NAME);
    try (PreparedStatement stmt = conn.prepareStatement(SELECT_GIVEN_NAME_SQL)) {
      stmt.setInt(1, ownerId);
      stmt.setLong(2, canonicalUid);
      hashResultRows(md, stmt);
    }
  }

  private static void hashResultRows(MessageDigest md, PreparedStatement stmt)
      throws SQLException {
    try (ResultSet rs = stmt.executeQuery()) {
      int cols = rs.getMetaData().getColumnCount();
      while (rs.next()) {
        hashSingleRow(md, rs, cols);
      }
    }
  }

  private static void hashSingleRow(MessageDigest md, ResultSet rs, int cols) throws SQLException {
    updateInt(md, cols);
    for (int i = 1; i <= cols; i++) {
      updateString(md, canonicalValue(rs.getObject(i)));
    }
  }

  private static String canonicalValue(Object val) {
    if (val == null) {
      return null;
    }
    if (val instanceof Number num && (val instanceof Double || val instanceof Float)) {
      double d = num.doubleValue();
      double normalized = d == 0.0d ? 0.0d : d;
      return Long.toHexString(Double.doubleToLongBits(normalized));
    }
    return String.valueOf(val);
  }

  private static void updateInt(MessageDigest md, int value) {
    md.update(ByteBuffer.allocate(4).putInt(value).array());
  }

  private static void updateString(MessageDigest md, String value) {
    if (value == null) {
      updateInt(md, -1);
      return;
    }
    byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
    updateInt(md, bytes.length);
    md.update(bytes);
  }
}

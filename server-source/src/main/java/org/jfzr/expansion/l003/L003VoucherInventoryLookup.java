/* 【模块职责】封装转职券在 character_inventory 内的 V1（tab/slot）与 V2（item_serial/id 回退）同事务查询。
 * 【上游入口与下游输出】仅由 L003VoucherCatalog 在写事务内调用，输出原始背包券行或明确拒单异常。
 * 【线程模型与不变量】只读复用调用方 Connection；严格检测重复槽位与跨角色归属冲突，绝不模糊放行。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更查询条件后必须运行 L003VoucherAndLineageTest 与 L003SingleTxOrchestratorTest。
 */

package org.jfzr.expansion.l003;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.economy.TradeModels;

final class L003VoucherInventoryLookup {
  record InventoryVoucherRow(
      long rowId,
      long ownerId,
      int tab,
      int slotIndex,
      String itemId,
      long itemRowId,
      int stackCount,
      int equipped,
      boolean expired) {}

  private L003VoucherInventoryLookup() {}

  static InventoryVoucherRow loadByV1(
      Connection conn, long characterId, int tab, int slotIndex, long expectedRowId)
      throws SQLException {
    String expireExpr = buildExpireExpr(conn);
    if (expectedRowId > 0L) {
      InventoryVoucherRow found = findOptionalByRowId(conn, expectedRowId, expireExpr);
      if (found == null) {
        throw new L003RejectionException(
            L003ErrorCode.INVENTORY_SLOT_NOT_FOUND, "Voucher inventory slot not found");
      }
      return found;
    }
    return loadBySlot(conn, characterId, tab, slotIndex, expireExpr);
  }

  static InventoryVoucherRow loadByItemUidOrFallback(
      Connection conn, long characterId, long itemUid) throws SQLException {
    String expireExpr = buildExpireExpr(conn);
    boolean hasSerial = TradeModels.columnExists(conn, "character_inventory", "item_serial");
    if (hasSerial) {
      InventoryVoucherRow bySerial = loadByOwnerSerial(conn, characterId, itemUid, expireExpr);
      if (bySerial != null) {
        return bySerial;
      }
    }
    InventoryVoucherRow byId = findOptionalByRowId(conn, itemUid, expireExpr);
    if (byId != null) {
      return byId;
    }
    if (hasSerial && existsSerialForOtherOwner(conn, itemUid)) {
      throw new L003RejectionException(
          L003ErrorCode.INVENTORY_OWNERSHIP_MISMATCH, "V2 voucher belongs to another character");
    }
    throw new L003RejectionException(
        L003ErrorCode.INVENTORY_SLOT_NOT_FOUND, "V2 voucher not found for uid " + itemUid);
  }

  private static String buildExpireExpr(Connection conn) throws SQLException {
    boolean hasExpire = TradeModels.columnExists(conn, "character_inventory", "expire_time");
    return hasExpire
        ? "CASE WHEN COALESCE(trim(expire_time), '') = '' THEN 0 "
            + "WHEN julianday(expire_time) > julianday('now') THEN 0 ELSE 1 END"
        : "0";
  }

  private static String serialWhereClause(boolean hasSerialHi) {
    if (hasSerialHi) {
      return "((item_serial = ? AND COALESCE(item_serial_hi, 0) = 0)"
          + " OR ((item_serial & 4294967295) | (COALESCE(item_serial_hi, 0) << 32)) = ?)";
    }
    return "item_serial = ?";
  }

  private static InventoryVoucherRow loadByOwnerSerial(
      Connection conn, long characterId, long itemUid, String expireExpr) throws SQLException {
    boolean hasSerialHi = TradeModels.columnExists(conn, "character_inventory", "item_serial_hi");
    String sql =
        "SELECT id, character_id, tab, slot_index, item_id, item_row_id, stack_count, equipped, "
            + expireExpr
            + " FROM character_inventory WHERE character_id = ? AND "
            + serialWhereClause(hasSerialHi)
            + " LIMIT 2";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setLong(2, itemUid);
      if (hasSerialHi) {
        ps.setLong(3, itemUid);
      }
      return readOptionalSingleRow(ps);
    }
  }

  private static boolean existsSerialForOtherOwner(Connection conn, long itemUid)
      throws SQLException {
    boolean hasSerialHi = TradeModels.columnExists(conn, "character_inventory", "item_serial_hi");
    String sql =
        "SELECT 1 FROM character_inventory WHERE " + serialWhereClause(hasSerialHi) + " LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, itemUid);
      if (hasSerialHi) {
        ps.setLong(2, itemUid);
      }
      try (ResultSet rows = ps.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static InventoryVoucherRow findOptionalByRowId(
      Connection conn, long rowId, String expireExpr) throws SQLException {
    String sql =
        "SELECT id, character_id, tab, slot_index, item_id, item_row_id, stack_count, equipped, "
            + expireExpr
            + " FROM character_inventory WHERE id = ? LIMIT 2";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, rowId);
      return readOptionalSingleRow(ps);
    }
  }

  private static InventoryVoucherRow loadBySlot(
      Connection conn, long characterId, int tab, int slotIndex, String expireExpr)
      throws SQLException {
    String sql =
        "SELECT id, character_id, tab, slot_index, item_id, item_row_id, stack_count, equipped, "
            + expireExpr
            + " FROM character_inventory WHERE character_id = ? AND tab = ? AND slot_index = ? "
            + "LIMIT 2";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setInt(2, tab);
      ps.setInt(3, slotIndex);
      InventoryVoucherRow found = readOptionalSingleRow(ps);
      if (found == null) {
        throw new L003RejectionException(
            L003ErrorCode.INVENTORY_SLOT_NOT_FOUND, "Voucher inventory slot not found");
      }
      return found;
    }
  }

  private static InventoryVoucherRow readOptionalSingleRow(PreparedStatement ps)
      throws SQLException {
    try (ResultSet rows = ps.executeQuery()) {
      if (!rows.next()) {
        return null;
      }
      InventoryVoucherRow found =
          new InventoryVoucherRow(
              rows.getLong(1),
              rows.getLong(2),
              rows.getInt(3),
              rows.getInt(4),
              rows.getString(5),
              rows.getLong(6),
              rows.getInt(7),
              rows.getInt(8),
              rows.getInt(9) != 0);
      if (rows.next()) {
        throw new L003RejectionException(
            L003ErrorCode.INVENTORY_SLOT_AMBIGUOUS, "Ambiguous inventory slot");
      }
      return found;
    }
  }
}

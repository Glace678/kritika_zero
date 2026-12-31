// 【模块职责】提供 L066 回购预览过期过滤条件、只读预览查询与商人回收保险库前置资格守卫。
// 【上游入口与下游输出】供 RebuyWire.publish 过滤 0x1561 预览，供 MerchantRecoveryVault.capture 判定是否回退普通回购。
// 【线程模型与不变量】所有方法纯只读且无建表副作用，需在调用方已有数据库连接或写锁事务内执行；畸形时间 fail-closed。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 L066_ShopBuyBackSellFuzzTest 与 BuyBackExpiryAndLegacyRegression。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.economy.TradeModels;

/**
 * Zero-conflict guard for L066: aligns rebuy preview expiration filtering with BuyBackService and
 * pre-qualifies singleton equipment before MerchantRecoveryVault capture so unsupported valid gear
 * falls back to ordinary 16-slot BuyBackService instead of aborting TownShopSync.sellInventorySlot.
 */
public final class L066_RebuyPreviewAndVaultGuard {
  public static final int VAULT_CAPACITY = 64;

  /**
   * Matches BuyBackService.UNEXPIRED_SALE using table alias {@code s} for track2_merchant_sale:
   * allows NULL/empty expire_time and future timestamps; fails closed on expired or malformed text.
   */
  public static final String UNEXPIRED_SALE_CLAUSE =
      " AND (COALESCE(s.expire_time,'')='' OR julianday(s.expire_time)>julianday('now'))";

  public static final String PREVIEW_QUERY_SQL =
      "SELECT s.id,p.item,s.sold_for FROM track2_merchant_sale s "
          + "JOIN track2_merchant_preview p ON p.sale=s.id "
          + "WHERE s.owner=? AND s.vendor=?"
          + UNEXPIRED_SALE_CLAUSE
          + " ORDER BY s.id";

  private record TableRef(String table, String idColumn) {}

  private static final List<TableRef> UNSUPPORTED_EXTENSION_TABLES =
      List.of(
          new TableRef("p12_item_star_engrave", "item_row_id"),
          new TableRef("p12_item_star_engrave_pieces", "item_row_id"),
          new TableRef("p12_base_status_state", "instance_id"),
          new TableRef("p12_dice_reforge_state", "instance_id"),
          new TableRef("pending_reidentify_options", "instance_id"));

  public record PreviewRow(long ticket, byte[] preview, int price) {
    public PreviewRow {
      preview = preview == null ? new byte[0] : preview.clone();
    }

    @Override
    public byte[] preview() {
      return preview.clone();
    }
  }

  private record SingletonCandidate(long uid, String expireTime) {}

  private L066_RebuyPreviewAndVaultGuard() {}

  /**
   * Queries unexpired merchant rebuy previews for the given character and vendor in ascending sale
   * ticket order, keeping 0x1561 preview output aligned with BuyBackService.list/readSale.
   */
  public static List<PreviewRow> queryActivePreviews(
      Connection connection, long owner, String vendor) throws SQLException {
    if (connection == null || owner <= 0 || vendor == null || vendor.isBlank()) {
      return List.of();
    }
    if (!TradeModels.tableExists(connection, "track2_merchant_sale")
        || !TradeModels.tableExists(connection, "track2_merchant_preview")) {
      return List.of();
    }
    var rows = new ArrayList<PreviewRow>();
    try (PreparedStatement ps = connection.prepareStatement(PREVIEW_QUERY_SQL)) {
      ps.setLong(1, owner);
      ps.setString(2, vendor);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          rows.add(new PreviewRow(rs.getLong(1), rs.getBytes(2), rs.getInt(3)));
        }
      }
    }
    return List.copyOf(rows);
  }

  /**
   * Read-only pre-qualification check before MerchantRecoveryVault.capture calls
   * SalvageRecoveryVault.prepare / SalvageVaultSnapshot.capture. Returns {@code false} when the
   * item is valid for ordinary BuyBackService but unsupported by the 64-slot vault (non-empty
   * expire_time, dye/wear attachments, socketed jewels, unsupported extension tables, or full 64
   * vault slots), allowing the caller to return {@code null} and fall back gracefully.
   */
  public static boolean canCaptureIntoVault(Connection connection, long owner, long instanceId)
      throws SQLException {
    if (connection == null || owner <= 0 || instanceId <= 0) {
      return false;
    }
    SingletonCandidate candidate = loadSingletonCandidate(connection, owner, instanceId);
    if (candidate == null) {
      return false;
    }
    if (candidate.expireTime() != null && !candidate.expireTime().isEmpty()) {
      return false;
    }
    if (!hasVaultCapacity(connection, owner)) {
      return false;
    }
    if (hasActiveEquipmentOrEscrowRef(connection, instanceId, candidate.uid())) {
      return false;
    }
    return !hasUnsupportedSnapshotState(connection, owner, instanceId);
  }

  /**
   * Read-only pre-check for item attachments or extended progression rows that
   * SalvageVaultSnapshot cannot snapshot yet (dye/wear, socketed jewels, or rows in
   * UNSUPPORTED_EXTENSION_TABLES).
   */
  public static boolean hasUnsupportedSnapshotState(
      Connection connection, long owner, long instanceId) throws SQLException {
    if (connection == null || owner <= 0 || instanceId <= 0) {
      return false;
    }
    return hasDyeOrWearAttachment(connection, instanceId)
        || hasUnsupportedJewelAttachment(connection, owner, instanceId)
        || hasUnsupportedExtensionState(connection, instanceId);
  }

  private static SingletonCandidate loadSingletonCandidate(
      Connection connection, long owner, long instanceId) throws SQLException {
    boolean hasExpire = TradeModels.columnExists(connection, "character_inventory", "expire_time");
    String expireExpr = hasExpire ? "v.expire_time" : "''";
    String sql =
        "SELECT ((COALESCE(v.item_serial_hi,0)<<32) | (v.item_serial & 4294967295)),"
            + expireExpr
            + " FROM character_inventory v"
            + " JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id"
            + " WHERE v.id=? AND v.character_id=? AND v.stack_count=1 AND v.equipped=0"
            + "   AND v.slot_index>=0 AND CAST(i.MaxStackCount AS INTEGER)=1";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      ps.setLong(2, owner);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new SingletonCandidate(rs.getLong(1), rs.getString(2));
      }
    }
  }

  private static boolean hasVaultCapacity(Connection connection, long owner) throws SQLException {
    if (!TradeModels.tableExists(connection, "p14_salvage_recovery")) {
      return true;
    }
    long used =
        count(connection, "SELECT count(*) FROM p14_salvage_recovery WHERE character_id=?", owner);
    return used < VAULT_CAPACITY;
  }

  private static boolean hasActiveEquipmentOrEscrowRef(
      Connection connection, long instanceId, long uid) throws SQLException {
    if (TradeModels.tableExists(connection, "character_equipment")
        && count(
                connection,
                "SELECT count(*) FROM character_equipment WHERE instance_id=?",
                instanceId)
            != 0) {
      return true;
    }
    if (!TradeModels.tableExists(connection, "track2_merchant_sale")) {
      return false;
    }
    return count(
            connection,
            "SELECT count(*) FROM track2_merchant_sale "
                + "WHERE was_full=1 AND ((serial_hi<<32) | (serial_lo & 4294967295))=?",
            uid)
        != 0;
  }

  private static boolean hasDyeOrWearAttachment(Connection connection, long instanceId)
      throws SQLException {
    for (String table : List.of("p3_worn", "p3_dye")) {
      if (TradeModels.tableExists(connection, table)
          && count(connection, "SELECT count(*) FROM " + table + " WHERE instance=?", instanceId)
              != 0) {
        return true;
      }
    }
    return false;
  }

  private static boolean hasUnsupportedJewelAttachment(
      Connection connection, long owner, long instanceId) throws SQLException {
    if (!TradeModels.tableExists(connection, "p12_item_jewel_sockets")) {
      return false;
    }
    String sql =
        "SELECT count(*) FROM p12_item_jewel_sockets "
            + "WHERE item_row_id=? AND (character_id<>? "
            + "OR COALESCE(TRIM(primary_jewel_id),'')<>'' "
            + "OR COALESCE(TRIM(secondary_jewel_id),'')<>'')";
    return count(connection, sql, instanceId, owner) != 0;
  }

  private static boolean hasUnsupportedExtensionState(Connection connection, long instanceId)
      throws SQLException {
    for (TableRef ref : UNSUPPORTED_EXTENSION_TABLES) {
      if (TradeModels.tableExists(connection, ref.table())
          && count(
                  connection,
                  "SELECT count(*) FROM " + ref.table() + " WHERE " + ref.idColumn() + "=?",
                  instanceId)
              != 0) {
        return true;
      }
    }
    return false;
  }

  private static long count(Connection connection, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }
}

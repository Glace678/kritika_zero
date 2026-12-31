/* 【模块职责】提供 L066 商店整堆出售托管转移断言守卫，区分彻底销毁与转入商人回购/恢复保险库。
 * 【上游入口与下游输出】供 TownStackSaleJournal、MerchantRecoveryVault 与 P12TownConvenienceService 在出售删包后调用。
 * 【线程模型与不变量】需在调用方已有 SQLite 写锁事务内执行；纯只读校验无建表副作用，非法重复托管或未配对双计一律拒绝。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 L066_StockSaleCustodyRegressionTest 与 L135StockIdentityCustodyTest。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.zenith.StockIdentity;

/**
 * Zero-conflict custody transfer guard for L066 merchant sales.
 *
 * <p>Distinguishes true destruction ({@code remaining == 0 && !escrowCreated}, requiring total
 * active custody == 0) from merchant custody transfer ({@code remaining == 0 && escrowCreated},
 * requiring 0 rows in {@code character_inventory} and either 1 owned merchant custody row or 2
 * active custody rows strictly paired through {@code p14_merchant_recovery.legacy_sale}).
 */
public final class L066_StockSaleCustodyGuard {
  private static final String INVENTORY_SERIAL_EXPR =
      "COALESCE(NULLIF(((COALESCE(item_serial_hi,0)<<32) | (item_serial & 4294967295)),0),id)";
  private static final String COUNT_BAG_BY_UID_SQL =
      "SELECT count(*) FROM character_inventory WHERE " + INVENTORY_SERIAL_EXPR + " = ?";
  private static final String COUNT_MERCHANT_SALE_SQL = """
      SELECT count(*) FROM track2_merchant_sale
      WHERE owner = ? AND was_full = 1 AND item_id = ?
        AND ((COALESCE(serial_hi,0)<<32) | (serial_lo & 4294967295)) = ?
      """;
  private static final String COUNT_VAULT_ONLY_SQL = """
      SELECT count(*)
      FROM p14_merchant_recovery m
      JOIN p14_salvage_recovery v ON v.ticket = m.ticket
      WHERE v.character_id = ? AND v.item_id = ?
        AND ((COALESCE(v.item_serial_hi,0)<<32) | (v.item_serial & 4294967295)) = ?
      """;
  private static final String COUNT_PAIRED_PROJECTION_SQL = """
      SELECT count(*)
      FROM p14_merchant_recovery m
      JOIN p14_salvage_recovery v ON v.ticket = m.ticket
      JOIN track2_merchant_sale s ON s.id = m.legacy_sale
      WHERE v.character_id = ?
        AND s.owner = ?
        AND v.item_id = ?
        AND s.item_id = ?
        AND s.was_full = 1
        AND v.id = s.original_instance
        AND ((COALESCE(v.item_serial_hi,0)<<32) | (v.item_serial & 4294967295)) = ?
        AND ((COALESCE(s.serial_hi,0)<<32) | (s.serial_lo & 4294967295)) = ?
      """;

  private L066_StockSaleCustodyGuard() {}

  /**
   * Verifies post-sale custody invariants for a merchant stack sale.
   *
   * @param connection active transaction connection holding the SQLite write lock
   * @param owner selling character id
   * @param uid canonical 64-bit item UID
   * @param itemId canonical item template id
   * @param remaining remaining stack count in {@code character_inventory} after sale deduction
   * @param escrowCreated whether a full-stack merchant buyback/recovery escrow record was created
   */
  public static void assertTransferredToMerchantCustody(
      Connection connection,
      long owner,
      long uid,
      String itemId,
      int remaining,
      boolean escrowCreated)
      throws SQLException {
    if (connection == null
        || owner <= 0L
        || uid == 0L
        || itemId == null
        || itemId.isBlank()
        || remaining < 0) {
      throw new BusinessRejectionException("Invalid merchant custody transfer arguments");
    }
    if (remaining > 0 || !escrowCreated) {
      StockIdentity.assertStack(connection, owner, uid, itemId, remaining);
      return;
    }
    assertBagRowRemoved(connection, uid);
    long activeCustody = StockIdentity.countActiveCustody(connection, uid);
    if (activeCustody == 1L) {
      assertSingleMerchantCustody(connection, owner, uid, itemId);
      return;
    }
    if (activeCustody == 2L) {
      assertPairedVaultAndSaleProjection(connection, owner, uid, itemId);
      return;
    }
    throw new BusinessRejectionException(
        "Unexpected active custody count after merchant transfer: " + activeCustody);
  }

  private static void assertBagRowRemoved(Connection connection, long uid) throws SQLException {
    if (!StockIdentity.table(connection, "character_inventory")) {
      throw new SQLException("Missing required table: character_inventory");
    }
    if (queryCount(connection, COUNT_BAG_BY_UID_SQL, uid) != 0L) {
      throw new BusinessRejectionException("Sold item still exists in character_inventory");
    }
  }

  private static void assertSingleMerchantCustody(
      Connection connection, long owner, long uid, String itemId) throws SQLException {
    if (countOwnedMerchantSale(connection, owner, uid, itemId) == 1L) {
      return;
    }
    if (countOwnedMerchantVault(connection, owner, uid, itemId) == 1L) {
      return;
    }
    throw new BusinessRejectionException("Active custody does not match owned merchant escrow");
  }

  private static void assertPairedVaultAndSaleProjection(
      Connection connection, long owner, long uid, String itemId) throws SQLException {
    if (!StockIdentity.table(connection, "p14_merchant_recovery")
        || !StockIdentity.table(connection, "p14_salvage_recovery")
        || !StockIdentity.table(connection, "track2_merchant_sale")) {
      throw new BusinessRejectionException("Duplicate active custody without merchant vault pairing");
    }
    long paired =
        queryCount(
            connection,
            COUNT_PAIRED_PROJECTION_SQL,
            owner,
            owner,
            itemId,
            itemId,
            uid,
            uid);
    if (paired != 1L) {
      throw new BusinessRejectionException(
          "Duplicate or unpaired active custody across merchant tables");
    }
  }

  private static long countOwnedMerchantSale(
      Connection connection, long owner, long uid, String itemId) throws SQLException {
    if (!StockIdentity.table(connection, "track2_merchant_sale")) {
      return 0L;
    }
    return queryCount(connection, COUNT_MERCHANT_SALE_SQL, owner, itemId, uid);
  }

  private static long countOwnedMerchantVault(
      Connection connection, long owner, long uid, String itemId) throws SQLException {
    if (!StockIdentity.table(connection, "p14_merchant_recovery")
        || !StockIdentity.table(connection, "p14_salvage_recovery")) {
      return 0L;
    }
    return queryCount(connection, COUNT_VAULT_ONLY_SQL, owner, itemId, uid);
  }

  private static long queryCount(Connection connection, String sql, Object... args)
      throws SQLException {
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

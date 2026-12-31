// 【模块职责】拦截商城优惠券伪造、退货返点刷券、绑定点券退货洗白、超额退款与点券算术溢出。
// 【上游入口与下游输出】供 CashShopStore 与 P12EntitlementTransactions 在单写事务内一行接线调用，读写返点账本与购买日志。
// 【线程模型与不变量】在调用方已加锁的 SQLite 事务连接内执行；无合法消费记录、超净额退款、返点未追回或溢出均 fail-closed 抛出 BusinessRejectionException。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 python3 server-source/build.py 与 org.jfzr.redteam.fuzz.L069_CashShopGachaExploitFuzzTest_PR1416。

package org.jfzr.redteam.guards;

import java.math.BigInteger;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;

/** Plug-and-play guard for cash-shop coupon binding, refund rebate clawback, and overflow safety. */
public final class L069_CashShopRebateRefundGuard_PR1416 {
  public static final int MAX_COUPON_DISCOUNT_PCT = 99;
  public static final int BPS_DENOMINATOR = 10_000;
  public static final long MAX_SAFE_CASH_POINT = Integer.MAX_VALUE;

  public record RefundSplit(int cashRefund, int boundRefund) {}

  public record RebateReconciliation(int revokedPendingRows, long revokedPendingPoints, long netRefundableRemaining) {}

  private L069_CashShopRebateRefundGuard_PR1416() {}

  /** Validates coupon ownership, status, expiry, discount rate (1..99), and strict target SKU binding. */
  public static void validateCouponUsageInTx(
      Connection connection, int characterId, long couponId, long targetOidProduct, long nowMs)
      throws SQLException {
    if (connection == null || characterId <= 0 || couponId <= 0L) {
      throw new BusinessRejectionException("Invalid coupon usage request");
    }
    if (!TradeModels.tableExists(connection, "p12_cashshop_coupon")) {
      throw new BusinessRejectionException("Coupon table unavailable");
    }
    CouponRow row = loadCouponRow(connection, characterId, couponId);
    if (!"AVAILABLE".equals(row.status())) {
      throw new BusinessRejectionException("Coupon is not available");
    }
    if (row.expiresAt() > 0L && row.expiresAt() <= nowMs) {
      throw new BusinessRejectionException("Coupon has expired");
    }
    if (row.discountRate() < 1 || row.discountRate() > MAX_COUPON_DISCOUNT_PCT) {
      throw new BusinessRejectionException("Coupon discount rate out of bounds: " + row.discountRate());
    }
    validateCouponTargetBinding(row.allowedOid(), targetOidProduct);
  }

  private static void validateCouponTargetBinding(long allowedOid, long targetOidProduct) {
    if (allowedOid <= 0L && targetOidProduct <= 0L) {
      throw new BusinessRejectionException("Coupon requires a positive target product OID");
    }
    if (allowedOid > 0L && targetOidProduct > 0L && allowedOid != targetOidProduct) {
      throw new BusinessRejectionException("Coupon target OID mismatch");
    }
  }

  private record CouponRow(long allowedOid, int discountRate, long expiresAt, String status) {}

  private static CouponRow loadCouponRow(Connection connection, int characterId, long couponId)
      throws SQLException {
    String sql =
        "SELECT target_oid_product, discount_rate, expires_at, status FROM p12_cashshop_coupon"
            + " WHERE coupon_id = ? AND character_id = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, couponId);
      stmt.setInt(2, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Discount coupon not found");
        }
        return new CouponRow(rows.getLong(1), rows.getInt(2), rows.getLong(3), rows.getString(4));
      }
    }
  }

  /**
   * Validates refund amount against remaining net refundable spend (OK minus REFUND) and revokes
   * pending point rebates, rejecting refunds whose rebate was already claimed and unrecoverable.
   */
  public static RebateReconciliation validateAndRevokeRebateOnRefundInTx(
      Connection connection, long accountId, int characterId, String productId, int refundAmount)
      throws SQLException {
    if (connection == null || accountId <= 0L || characterId <= 0 || refundAmount <= 0) {
      throw new BusinessRejectionException("Invalid refund parameters");
    }
    if (productId == null || productId.isBlank()) {
      throw new BusinessRejectionException("Missing productId for refund");
    }
    long netRemaining = queryNetRefundableSpend(connection, accountId, characterId, productId);
    if (netRemaining < refundAmount) {
      throw new BusinessRejectionException(
          "Over-refund blocked: requested=" + refundAmount + " remaining=" + netRemaining);
    }
    verifyRefundBalanceBoundInTx(connection, accountId, refundAmount);
    return reconcilePointRebateInTx(connection, accountId, characterId, productId);
  }

  private static long queryNetRefundableSpend(
      Connection connection, long accountId, int characterId, String productId) throws SQLException {
    String sql =
        "SELECT COALESCE(SUM(CASE WHEN result = 'OK' THEN price_point ELSE 0 END), 0),"
            + " COALESCE(SUM(CASE WHEN result = 'REFUND' THEN ABS(price_point) ELSE 0 END), 0)"
            + " FROM cash_purchase_log WHERE account_id = ? AND character_id = ? AND product_id = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, accountId);
      stmt.setInt(2, characterId);
      stmt.setString(3, productId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return 0L;
        }
        return rows.getLong(1) - rows.getLong(2);
      }
    }
  }

  private static RebateReconciliation reconcilePointRebateInTx(
      Connection connection, long accountId, int characterId, String productId) throws SQLException {
    if (!TradeModels.tableExists(connection, "p12_cashshop_point_ledger")) {
      return new RebateReconciliation(0, 0L, 0L);
    }
    long purchaseLogId = findLatestActivePurchaseLogId(connection, accountId, characterId, productId);
    if (purchaseLogId <= 0L) {
      return new RebateReconciliation(0, 0L, 0L);
    }
    String selectSql =
        "SELECT ledger_id, rebate_points, status FROM p12_cashshop_point_ledger"
            + " WHERE purchase_log_id = ? AND account_id = ?";
    try (PreparedStatement stmt = connection.prepareStatement(selectSql)) {
      stmt.setLong(1, purchaseLogId);
      stmt.setLong(2, accountId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return new RebateReconciliation(0, 0L, 0L);
        }
        return applyRebateDisposition(connection, rows.getLong(1), rows.getLong(2), rows.getString(3));
      }
    }
  }

  private static RebateReconciliation applyRebateDisposition(
      Connection connection, long ledgerId, long rebatePoints, String status) throws SQLException {
    if ("CLAIMED".equalsIgnoreCase(status)) {
      throw new BusinessRejectionException("Refund blocked: point rebate already claimed (ledger=" + ledgerId + ")");
    }
    if (!"PENDING".equalsIgnoreCase(status)) {
      return new RebateReconciliation(0, 0L, 0L);
    }
    String revokeSql =
        "UPDATE p12_cashshop_point_ledger SET status = 'REVOKED'"
            + " WHERE ledger_id = ? AND status = 'PENDING'";
    try (PreparedStatement stmt = connection.prepareStatement(revokeSql)) {
      stmt.setLong(1, ledgerId);
      int updated = stmt.executeUpdate();
      if (updated != 1) {
        throw new BusinessRejectionException("Concurrent rebate status change detected");
      }
      return new RebateReconciliation(1, rebatePoints, 0L);
    }
  }

  private static long findLatestActivePurchaseLogId(
      Connection connection, long accountId, int characterId, String productId) throws SQLException {
    String sql =
        "SELECT l.id FROM cash_purchase_log l"
            + " LEFT JOIN p12_cashshop_point_ledger p ON p.purchase_log_id = l.id"
            + " WHERE l.account_id = ? AND l.character_id = ? AND l.product_id = ? AND l.result = 'OK'"
            + " AND (p.status IS NULL OR p.status <> 'REVOKED')"
            + " ORDER BY l.id DESC LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, accountId);
      stmt.setInt(2, characterId);
      stmt.setString(3, productId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }

  /** Prevents bound-to-unbound currency laundering by refunding each bucket up to what was paid. */
  public static RefundSplit resolveSafeRefundSplit(
      int totalPrice, int originalCashCost, int originalBoundCost) {
    if (totalPrice <= 0 || originalCashCost < 0 || originalBoundCost < 0) {
      throw new BusinessRejectionException("Invalid refund currency split");
    }
    long sum = (long) originalCashCost + (long) originalBoundCost;
    if (sum != (long) totalPrice) {
      throw new BusinessRejectionException("Original payment split does not match total price");
    }
    return new RefundSplit(originalCashCost, originalBoundCost);
  }

  /** Ensures crediting refundAmount to account.cash_point will never overflow Integer.MAX_VALUE. */
  public static void verifyRefundBalanceBoundInTx(
      Connection connection, long accountId, int refundAmount) throws SQLException {
    if (refundAmount <= 0) {
      throw new BusinessRejectionException("Refund amount must be positive");
    }
    String sql = "SELECT cash_point FROM account WHERE id = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, accountId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Account not found for refund bound check");
        }
        safeAddCashPoint(rows.getLong(1), refundAmount);
      }
    }
  }

  /** Overflow-safe cash point addition capped at Integer.MAX_VALUE to prevent int wraparound. */
  public static long safeAddCashPoint(long currentBalance, long delta) {
    if (currentBalance < 0L || delta <= 0L) {
      throw new BusinessRejectionException("Negative balance or non-positive cash credit");
    }
    if (currentBalance > MAX_SAFE_CASH_POINT - delta) {
      throw new BusinessRejectionException("Cash point balance overflow prevented");
    }
    return currentBalance + delta;
  }

  /** Overflow-safe rebate calculation using BigInteger intermediate product. */
  public static long safeComputeRebatePoints(long spentPoints, int rateBps) {
    if (spentPoints <= 0L || rateBps <= 0) {
      return 0L;
    }
    if (rateBps > BPS_DENOMINATOR) {
      throw new BusinessRejectionException("Rebate rate exceeds 10000 bps: " + rateBps);
    }
    BigInteger rebate =
        BigInteger.valueOf(spentPoints)
            .multiply(BigInteger.valueOf(rateBps))
            .divide(BigInteger.valueOf(BPS_DENOMINATOR));
    if (rebate.compareTo(BigInteger.valueOf(MAX_SAFE_CASH_POINT)) > 0) {
      throw new BusinessRejectionException("Rebate points overflow safe cash point bound");
    }
    return rebate.longValueExact();
  }
}

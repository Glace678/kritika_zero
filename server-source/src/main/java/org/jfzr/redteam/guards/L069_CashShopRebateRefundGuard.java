// 【模块职责】商城退货与 5% 消费返点的一致性防御胶囊，阻断买-退-领及先领后退循环刷点券。
// 【上游入口与下游输出】在 CashShopStore.cancelPurchaseInTx 与 P12EntitlementTransactions.executeRebateClaimInTx 事务内调用；写 p12_cashshop_point_ledger、account 与 CashPointJournal。
// 【线程模型与不变量】仅在调用方既有 SQLite 写事务内执行；已退订单不得留存可领返点，已领返点退货必扣回或拒退，余额零漂移。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 python3 server-source/build.py 与 L069_CashShopGachaExploitFuzzTest，严禁修改存量原版 5% 正常返点语义。
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.CashPointJournal;

public final class L069_CashShopRebateRefundGuard {
  public static final String STATUS_PENDING = "PENDING";
  public static final String STATUS_CLAIMED = "CLAIMED";
  public static final String STATUS_VOIDED = "VOIDED";
  public static final int OP_CASHSHOP_CANCEL_PURCHASE = 0x5706;
  public static final String CLAWBACK_SINK = "cash_shop_rebate_clawback";

  private record LedgerRow(
      long ledgerId,
      long purchaseLogId,
      long accountId,
      int characterId,
      long spentPoints,
      long rebatePoints,
      String status) {}

  private record PurchaseMeta(String productId, int characterId, String result) {}

  private L069_CashShopRebateRefundGuard() {}

  /**
   * 退货事务内作废未领返点或扣回已领返点；余额不足以扣回时抛出 BusinessRejectionException 回滚退货。
   *
   * @return 实际从账户扣回的已领返点数额（PENDING 作废或无关联返点时返回 0）。
   */
  public static int voidOrClawbackRebateOnRefundInTx(
      Connection connection,
      long accountId,
      int characterId,
      long purchaseLogId,
      int refundAmount)
      throws SQLException {
    validateRefundArgs(connection, accountId, characterId, refundAmount);
    if (!TradeModels.tableExists(connection, "p12_cashshop_point_ledger")) {
      return 0;
    }
    LedgerRow row = locateLedgerForRefund(connection, accountId, characterId, purchaseLogId, refundAmount);
    if (row == null || STATUS_VOIDED.equalsIgnoreCase(row.status())) {
      return 0;
    }
    long now = System.currentTimeMillis();
    if (STATUS_PENDING.equalsIgnoreCase(row.status())) {
      voidLedgerRowInTx(connection, row.ledgerId(), accountId, STATUS_PENDING, now);
      return 0;
    }
    if (STATUS_CLAIMED.equalsIgnoreCase(row.status())) {
      return clawbackClaimedRebateInTx(connection, row, refundAmount, now);
    }
    throw new BusinessRejectionException("Unexpected rebate ledger status on refund: " + row.status());
  }

  /**
   * 返点领取事务内纵深校验：确保目标返点仍为 PENDING 且关联订单未被退货。
   */
  public static void assertNoRefundedOrderForRebateClaimInTx(Connection connection, long ledgerId)
      throws SQLException {
    if (connection == null || ledgerId <= 0L) {
      throw new BusinessRejectionException("Invalid rebate ledger verification arguments");
    }
    if (!TradeModels.tableExists(connection, "p12_cashshop_point_ledger")) {
      throw new BusinessRejectionException("Rebate ledger table unavailable");
    }
    LedgerRow row = loadLedgerById(connection, ledgerId);
    if (row == null) {
      throw new BusinessRejectionException("Rebate ledger entry not found: " + ledgerId);
    }
    if (!STATUS_PENDING.equalsIgnoreCase(row.status())) {
      throw new BusinessRejectionException("Rebate ledger entry not claimable: " + row.status());
    }
    if (!TradeModels.tableExists(connection, "cash_purchase_log")) {
      return;
    }
    verifyOrderNotRefundedInTx(connection, row);
  }

  /**
   * 辅助方法：按角色与商品定位最近一条尚未作废返点的 OK 购买日志 ID，便于退货事务 1 行接线。
   */
  public static long resolveLatestPurchaseLogIdInTx(
      Connection connection, long accountId, int characterId, String productId) throws SQLException {
    if (connection == null || accountId <= 0L || characterId <= 0 || productId == null || productId.isBlank()) {
      return 0L;
    }
    if (!TradeModels.tableExists(connection, "cash_purchase_log")) {
      return 0L;
    }
    if (TradeModels.tableExists(connection, "p12_cashshop_point_ledger")) {
      long joinedId = queryUnvoidedPurchaseLogId(connection, accountId, characterId, productId);
      if (joinedId > 0L) {
        return joinedId;
      }
    }
    return queryLatestOkPurchaseLogId(connection, accountId, characterId, productId);
  }

  private static void validateRefundArgs(
      Connection connection, long accountId, int characterId, int refundAmount) {
    if (connection == null || accountId <= 0L || characterId <= 0 || refundAmount <= 0) {
      throw new BusinessRejectionException("Invalid rebate refund guard arguments");
    }
  }

  private static LedgerRow locateLedgerForRefund(
      Connection connection,
      long accountId,
      int characterId,
      long purchaseLogId,
      int refundAmount)
      throws SQLException {
    if (purchaseLogId > 0L) {
      return loadLedgerByPurchaseLogId(connection, accountId, purchaseLogId);
    }
    return loadLatestActiveLedgerByAmount(connection, accountId, characterId, refundAmount);
  }

  private static LedgerRow loadLedgerById(Connection connection, long ledgerId) throws SQLException {
    String sql =
        "SELECT ledger_id, purchase_log_id, account_id, character_id, spent_points, rebate_points, status"
            + " FROM p12_cashshop_point_ledger WHERE ledger_id = ? LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, ledgerId);
      return readSingleLedgerRow(stmt);
    }
  }

  private static LedgerRow loadLedgerByPurchaseLogId(
      Connection connection, long accountId, long purchaseLogId) throws SQLException {
    String sql =
        "SELECT ledger_id, purchase_log_id, account_id, character_id, spent_points, rebate_points, status"
            + " FROM p12_cashshop_point_ledger WHERE purchase_log_id = ? AND account_id = ? LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, purchaseLogId);
      stmt.setLong(2, accountId);
      return readSingleLedgerRow(stmt);
    }
  }

  private static LedgerRow loadLatestActiveLedgerByAmount(
      Connection connection, long accountId, int characterId, int refundAmount) throws SQLException {
    String sql =
        "SELECT ledger_id, purchase_log_id, account_id, character_id, spent_points, rebate_points, status"
            + " FROM p12_cashshop_point_ledger"
            + " WHERE account_id = ? AND character_id = ? AND spent_points = ? AND status <> 'VOIDED'"
            + " ORDER BY ledger_id DESC LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, accountId);
      stmt.setInt(2, characterId);
      stmt.setLong(3, refundAmount);
      return readSingleLedgerRow(stmt);
    }
  }

  private static LedgerRow readSingleLedgerRow(PreparedStatement stmt) throws SQLException {
    try (ResultSet rows = stmt.executeQuery()) {
      if (!rows.next()) {
        return null;
      }
      return new LedgerRow(
          rows.getLong(1),
          rows.getLong(2),
          rows.getLong(3),
          rows.getInt(4),
          rows.getLong(5),
          rows.getLong(6),
          rows.getString(7));
    }
  }

  private static void voidLedgerRowInTx(
      Connection connection, long ledgerId, long accountId, String expectedStatus, long now)
      throws SQLException {
    String sql =
        "UPDATE p12_cashshop_point_ledger SET status = 'VOIDED', claimed_at = ?"
            + " WHERE ledger_id = ? AND account_id = ? AND status = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, now);
      stmt.setLong(2, ledgerId);
      stmt.setLong(3, accountId);
      stmt.setString(4, expectedStatus);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("Rebate ledger status changed concurrently");
      }
    }
  }

  private static int clawbackClaimedRebateInTx(
      Connection connection, LedgerRow row, int refundAmount, long now) throws SQLException {
    long rebatePoints = row.rebatePoints();
    if (rebatePoints <= 0L || rebatePoints > refundAmount || rebatePoints > Integer.MAX_VALUE) {
      throw new BusinessRejectionException("Invalid claimed rebate amount for clawback");
    }
    long cashAfter = debitAccountCashPointForClawback(connection, row.accountId(), rebatePoints);
    voidLedgerRowInTx(connection, row.ledgerId(), row.accountId(), STATUS_CLAIMED, now);
    String requestKey = "L069:clawback:" + row.ledgerId();
    CashPointJournal.consume(
        connection,
        OP_CASHSHOP_CANCEL_PURCHASE,
        requestKey,
        row.accountId(),
        CLAWBACK_SINK,
        rebatePoints,
        0L,
        cashAfter,
        0L);
    return (int) rebatePoints;
  }

  private static long debitAccountCashPointForClawback(
      Connection connection, long accountId, long rebatePoints) throws SQLException {
    String updateSql =
        "UPDATE account SET cash_point = cash_point - ? WHERE id = ? AND cash_point >= ?";
    try (PreparedStatement stmt = connection.prepareStatement(updateSql)) {
      stmt.setLong(1, rebatePoints);
      stmt.setLong(2, accountId);
      stmt.setLong(3, rebatePoints);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("Insufficient cash balance to claw back claimed rebate");
      }
    }
    return readAccountCashPoint(connection, accountId);
  }

  private static long readAccountCashPoint(Connection connection, long accountId) throws SQLException {
    String sql = "SELECT cash_point FROM account WHERE id = ? LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, accountId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Account not found during rebate clawback");
        }
        return rows.getLong(1);
      }
    }
  }

  private static void verifyOrderNotRefundedInTx(Connection connection, LedgerRow row)
      throws SQLException {
    PurchaseMeta meta = loadPurchaseMeta(connection, row.purchaseLogId(), row.accountId());
    if (meta == null || !"OK".equalsIgnoreCase(meta.result())) {
      throw new BusinessRejectionException("Original purchase log missing or already refunded");
    }
    long[] logCounts = countOkAndRefundLogs(connection, row.accountId(), meta.characterId(), meta.productId());
    long validOrders = logCounts[0] - logCounts[1];
    long activeLedgers = countActiveLedgersForProduct(connection, row.accountId(), meta.characterId(), meta.productId());
    if (validOrders <= 0L || activeLedgers > validOrders) {
      throw new BusinessRejectionException("Associated purchase order has been refunded; rebate claim denied");
    }
  }

  private static PurchaseMeta loadPurchaseMeta(
      Connection connection, long purchaseLogId, long accountId) throws SQLException {
    String sql =
        "SELECT product_id, character_id, result FROM cash_purchase_log"
            + " WHERE id = ? AND account_id = ? LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, purchaseLogId);
      stmt.setLong(2, accountId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return new PurchaseMeta(rows.getString(1), rows.getInt(2), rows.getString(3));
      }
    }
  }

  private static long[] countOkAndRefundLogs(
      Connection connection, long accountId, int characterId, String productId) throws SQLException {
    String sql =
        "SELECT COALESCE(SUM(CASE WHEN result = 'OK' THEN 1 ELSE 0 END), 0),"
            + " COALESCE(SUM(CASE WHEN result = 'REFUND' THEN 1 ELSE 0 END), 0)"
            + " FROM cash_purchase_log WHERE account_id = ? AND character_id = ? AND product_id = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, accountId);
      stmt.setInt(2, characterId);
      stmt.setString(3, productId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? new long[] {rows.getLong(1), rows.getLong(2)} : new long[] {0L, 0L};
      }
    }
  }

  private static long countActiveLedgersForProduct(
      Connection connection, long accountId, int characterId, String productId) throws SQLException {
    String sql =
        "SELECT COUNT(*) FROM p12_cashshop_point_ledger l"
            + " JOIN cash_purchase_log p ON p.id = l.purchase_log_id"
            + " WHERE l.account_id = ? AND p.account_id = ? AND p.character_id = ?"
            + " AND p.product_id = ? AND p.result = 'OK' AND l.status <> 'VOIDED'";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, accountId);
      stmt.setLong(2, accountId);
      stmt.setInt(3, characterId);
      stmt.setString(4, productId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }

  private static long queryUnvoidedPurchaseLogId(
      Connection connection, long accountId, int characterId, String productId) throws SQLException {
    String sql =
        "SELECT p.id FROM cash_purchase_log p"
            + " JOIN p12_cashshop_point_ledger l ON l.purchase_log_id = p.id"
            + " WHERE p.account_id = ? AND p.character_id = ? AND p.product_id = ?"
            + " AND p.result = 'OK' AND l.status <> 'VOIDED'"
            + " ORDER BY p.id DESC LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, accountId);
      stmt.setInt(2, characterId);
      stmt.setString(3, productId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }

  private static long queryLatestOkPurchaseLogId(
      Connection connection, long accountId, int characterId, String productId) throws SQLException {
    String sql =
        "SELECT id FROM cash_purchase_log"
            + " WHERE account_id = ? AND character_id = ? AND product_id = ? AND result = 'OK'"
            + " ORDER BY id DESC LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, accountId);
      stmt.setInt(2, characterId);
      stmt.setString(3, productId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }
}

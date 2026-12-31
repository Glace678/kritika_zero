// 【模块职责】商城取消购买退款时的返利账本原子撤销与已领返利退款阻断守卫胶囊（L066）。
// 【上游入口与下游输出】供 CashShopStore.cancelPurchaseInTx 同事务调用，读写 p12_cashshop_point_ledger。
// 【线程模型与不变量】复用调用方 SQLite 写事务连接；已领取（CLAIMED）必抛 BusinessRejectionException 回滚，待领取（PENDING）原子置为 CANCELLED。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅依赖 JDK 21 与仓内公共 JDBC/异常类型，修改后以 L066_ShopBuyBackSellFuzzTest 验证。
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Locale;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;

/**
 * 商城取消退款返利守卫（L066）：防止玩家通过「购买 -> 取消退款 -> 领取返利」或
 * 「购买 -> 领取返利 -> 取消退款」组合套取 5% 非绑定点券返利。
 */
public final class L066_CashShopRebateGuard {
  private static final String LEDGER_TABLE = "p12_cashshop_point_ledger";
  private static final String PURCHASE_LOG_TABLE = "cash_purchase_log";
  private static final String STATUS_PENDING = "PENDING";
  private static final String STATUS_CLAIMED = "CLAIMED";
  private static final String STATUS_CANCELLED = "CANCELLED";

  private record LedgerState(long ledgerId, String status) {}

  private L066_CashShopRebateGuard() {}

  /**
   * 在取消退款同一 SQLite 事务内校验并作废指定购买日志关联的返利记录。
   *
   * @param connection 当前已开启写事务的 JDBC 连接
   * @param accountId 退款归属账号 ID
   * @param characterId 退款归属角色 ID
   * @param purchaseLogId 对应 {@code cash_purchase_log.id}
   * @return 本次原子作废为 {@code CANCELLED} 的 {@code PENDING} 返利行数（0 或 1）
   * @throws SQLException 底层 SQLite 读写异常
   * @throws BusinessRejectionException 若返利已被领取、入参非法或出现并发状态漂移
   */
  public static int revokeOrBlockRebateOnCancelInTx(
      Connection connection, long accountId, int characterId, long purchaseLogId)
      throws SQLException {
    validateIdentity(connection, accountId, characterId, purchaseLogId);
    if (!TradeModels.tableExists(connection, LEDGER_TABLE)) {
      return 0;
    }
    LedgerState state = loadLedgerState(connection, accountId, characterId, purchaseLogId);
    if (state == null) {
      return 0;
    }
    return applyRevocationState(connection, accountId, characterId, purchaseLogId, state);
  }

  /**
   * 在取消退款同一事务内按商品定位最新一笔尚未撤销返利的成功购买记录并执行守卫拦截/作废。
   * 供 {@code CashShopStore.cancelPurchaseInTx} 次日以单行调用直接挂载。
   *
   * @param connection 当前已开启写事务的 JDBC 连接
   * @param accountId 退款归属账号 ID
   * @param characterId 退款归属角色 ID
   * @param productId 取消退款的商城商品 ID
   * @return 本次原子作废为 {@code CANCELLED} 的 {@code PENDING} 返利行数（0 或 1）
   * @throws SQLException 底层 SQLite 读写异常
   * @throws BusinessRejectionException 若返利已被领取或入参非法
   */
  public static int revokeOrBlockLatestRebateForProductInTx(
      Connection connection, long accountId, int characterId, String productId) throws SQLException {
    if (connection == null || accountId <= 0L || characterId <= 0) {
      throw new BusinessRejectionException("Invalid rebate revocation identity");
    }
    if (productId == null || productId.isBlank()) {
      throw new BusinessRejectionException("Invalid productId for rebate revocation");
    }
    if (!TradeModels.tableExists(connection, LEDGER_TABLE)) {
      return 0;
    }
    long purchaseLogId =
        resolveLatestPurchaseLogIdInTx(connection, accountId, characterId, productId);
    if (purchaseLogId <= 0L) {
      return 0;
    }
    return revokeOrBlockRebateOnCancelInTx(connection, accountId, characterId, purchaseLogId);
  }

  /**
   * 查询指定账号、角色与商品最近一笔尚未被标记为 {@code CANCELLED} 的成功购买日志 ID。
   */
  public static long resolveLatestPurchaseLogIdInTx(
      Connection connection, long accountId, int characterId, String productId) throws SQLException {
    if (connection == null || accountId <= 0L || characterId <= 0) {
      throw new BusinessRejectionException("Invalid purchase log lookup identity");
    }
    if (productId == null || productId.isBlank()) {
      return 0L;
    }
    if (!TradeModels.tableExists(connection, PURCHASE_LOG_TABLE)) {
      return 0L;
    }
    boolean hasLedger = TradeModels.tableExists(connection, LEDGER_TABLE);
    String sql =
        hasLedger
            ? "SELECT c.id FROM cash_purchase_log c"
                + " LEFT JOIN p12_cashshop_point_ledger l"
                + "   ON l.purchase_log_id = c.id"
                + "  AND l.account_id = c.account_id"
                + "  AND l.character_id = c.character_id"
                + " WHERE c.account_id = ? AND c.character_id = ? AND c.product_id = ?"
                + "   AND c.result = 'OK'"
                + "   AND (l.status IS NULL OR UPPER(l.status) <> 'CANCELLED')"
                + " ORDER BY c.id DESC LIMIT 1"
            : "SELECT id FROM cash_purchase_log"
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

  private static void validateIdentity(
      Connection connection, long accountId, int characterId, long purchaseLogId) {
    if (connection == null) {
      throw new BusinessRejectionException("Database connection unavailable for rebate guard");
    }
    if (accountId <= 0L || characterId <= 0 || purchaseLogId <= 0L) {
      throw new BusinessRejectionException("Invalid rebate revocation identity");
    }
  }

  private static LedgerState loadLedgerState(
      Connection connection, long accountId, int characterId, long purchaseLogId)
      throws SQLException {
    String sql =
        "SELECT ledger_id, status FROM p12_cashshop_point_ledger"
            + " WHERE purchase_log_id = ? AND account_id = ? AND character_id = ?"
            + " LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, purchaseLogId);
      stmt.setLong(2, accountId);
      stmt.setInt(3, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        String rawStatus = rows.getString(2);
        String normalized = rawStatus == null ? "" : rawStatus.trim().toUpperCase(Locale.ROOT);
        return new LedgerState(rows.getLong(1), normalized);
      }
    }
  }

  private static int applyRevocationState(
      Connection connection,
      long accountId,
      int characterId,
      long purchaseLogId,
      LedgerState state)
      throws SQLException {
    if (STATUS_CLAIMED.equals(state.status())) {
      throw new BusinessRejectionException(
          "Rebate already claimed; full refund rejected for purchase_log_id=" + purchaseLogId);
    }
    if (STATUS_CANCELLED.equals(state.status())) {
      return 0;
    }
    if (!STATUS_PENDING.equals(state.status())) {
      throw new BusinessRejectionException(
          "Unexpected rebate ledger status '" + state.status() + "' for purchase_log_id="
              + purchaseLogId);
    }
    return cancelPendingLedgerRow(connection, state.ledgerId(), accountId, characterId);
  }

  private static int cancelPendingLedgerRow(
      Connection connection, long ledgerId, long accountId, int characterId) throws SQLException {
    String sql =
        "UPDATE p12_cashshop_point_ledger SET status = 'CANCELLED'"
            + " WHERE ledger_id = ? AND account_id = ? AND character_id = ?"
            + "   AND UPPER(status) = 'PENDING'";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, ledgerId);
      stmt.setLong(2, accountId);
      stmt.setInt(3, characterId);
      int updated = stmt.executeUpdate();
      if (updated != 1) {
        throw new BusinessRejectionException(
            "Rebate ledger state changed concurrently for ledger_id=" + ledgerId);
      }
      return updated;
    }
  }
}

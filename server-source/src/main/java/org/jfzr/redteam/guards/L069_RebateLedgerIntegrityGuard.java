// 【模块职责】商城消费返点入账 32 位点券上溢校验与 REVOKED/CLAWBACK 终态作废口径统一守卫胶囊。
// 【上游入口与下游输出】供 P12EntitlementTransactions（readLedgerSummary/pointLedgerStatusCode/creditAccountCashPointInTx）集成调用，读写 account 与 p12_cashshop_point_ledger。
// 【线程模型与不变量】无状态纯工具类，数据库方法在调用方既有事务内执行；确保 current + delta 不超过 Integer.MAX_VALUE 且终态作废状态统一按 VOIDED 处理。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后执行 JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py 并运行 L069_RebateLedgerIntegrityTest，严禁放宽上溢或作废边界。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;

/**
 * L069 返点账本完整性与 32 位点券上溢守卫胶囊。
 *
 * <p>在并发锁期内以零存量冲突方式封装：
 * 1) {@link #checkCashPointAddNoOverflow(long, long)} 阻断负增量及超过 {@link Integer#MAX_VALUE} 的点券上溢；
 * 2) {@link #isTerminalVoidStatus(String)} 统一识别 {@code VOIDED}、{@code REVOKED}、{@code CLAWBACK}；
 * 3) 提供事务内安全入账与安全账本汇总辅助方法，便于集成窗口 1 行接线。
 */
public final class L069_RebateLedgerIntegrityGuard {
  public static final int STATUS_PENDING = 0;
  public static final int STATUS_CLAIMED = 1;
  public static final int STATUS_CLAIM_PAYOUT = 2;
  public static final int STATUS_VOIDED = 3;

  public static final String STATUS_TEXT_CLAIMED = "CLAIMED";
  public static final String STATUS_TEXT_VOIDED = "VOIDED";
  public static final String STATUS_TEXT_REVOKED = "REVOKED";
  public static final String STATUS_TEXT_CLAWBACK = "CLAWBACK";
  public static final String TERMINAL_VOID_SQL_FILTER =
      "status NOT IN ('VOIDED','REVOKED','CLAWBACK')";

  private L069_RebateLedgerIntegrityGuard() {}

  /**
   * 校验点券累加不会产生负增量或超过 {@link Integer#MAX_VALUE} 上溢。
   *
   * <p>余额恰好等于 {@link Integer#MAX_VALUE} 时允许返回，超出 1 点或参数非法即抛出
   * {@link BusinessRejectionException} 原子拒绝。
   */
  public static long checkCashPointAddNoOverflow(long current, long delta) {
    if (current < 0L || current > Integer.MAX_VALUE) {
      throw new BusinessRejectionException("Invalid current cash_point balance: " + current);
    }
    if (delta < 0L || delta > Integer.MAX_VALUE) {
      throw new BusinessRejectionException("Invalid cash_point rebate delta: " + delta);
    }
    long nextBalance = current + delta;
    if (nextBalance > Integer.MAX_VALUE) {
      throw new BusinessRejectionException(
          "Cash point overflow prevented: current=" + current + ", delta=" + delta);
    }
    return nextBalance;
  }

  /**
   * 统一判定返点账本状态是否属于终态作废（{@code VOIDED}、{@code REVOKED}、{@code CLAWBACK}）。
   */
  public static boolean isTerminalVoidStatus(String status) {
    if (status == null) {
      return false;
    }
    String normalized = status.trim();
    return STATUS_TEXT_VOIDED.equalsIgnoreCase(normalized)
        || STATUS_TEXT_REVOKED.equalsIgnoreCase(normalized)
        || STATUS_TEXT_CLAWBACK.equalsIgnoreCase(normalized);
  }

  /**
   * 将返点账本状态字符串映射为客户端展示状态码，确保 {@code REVOKED}/{@code CLAWBACK} 统一映射为
   * {@link #STATUS_VOIDED}，不回落为 {@link #STATUS_PENDING}。
   */
  public static int mapPointLedgerStatusCode(String status) {
    if (status != null && STATUS_TEXT_CLAIMED.equalsIgnoreCase(status.trim())) {
      return STATUS_CLAIMED;
    }
    if (isTerminalVoidStatus(status)) {
      return STATUS_VOIDED;
    }
    return STATUS_PENDING;
  }

  /**
   * 事务内原子增加账号点券并防止 32 位上溢；若账户不存在、增量为非正数或累加超过 {@link Integer#MAX_VALUE}
   * 则抛出 {@link BusinessRejectionException} 回滚整笔事务。
   */
  public static long creditAccountCashPointSafelyInTx(
      Connection connection, long accountId, long deltaPoints) throws SQLException {
    if (connection == null || accountId <= 0L || deltaPoints <= 0L) {
      throw new BusinessRejectionException("Invalid rebate credit arguments");
    }
    long currentBalance = readAccountCashPoint(connection, accountId);
    checkCashPointAddNoOverflow(currentBalance, deltaPoints);
    long maxAllowedCurrent = (long) Integer.MAX_VALUE - deltaPoints;
    String updateSql =
        "UPDATE account SET cash_point = cash_point + ?"
            + " WHERE id = ? AND cash_point >= 0 AND cash_point <= ?";
    try (PreparedStatement stmt = connection.prepareStatement(updateSql)) {
      stmt.setLong(1, deltaPoints);
      stmt.setLong(2, accountId);
      stmt.setLong(3, maxAllowedCurrent);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException(
            "Rebate credit rejected due to cash_point overflow or missing account");
      }
    }
    return readAccountCashPoint(connection, accountId);
  }

  /**
   * 只读汇总返点账本统计信息，排除 {@code VOIDED}、{@code REVOKED}、{@code CLAWBACK} 三类终态作废记录。
   *
   * @return 长度为 6 的数组：{count, totalSpent, totalRebate, pendingRebate, claimedRebate, latestCreatedAt}
   */
  public static long[] readLedgerSummarySafely(Connection connection, long accountId)
      throws SQLException {
    if (connection == null
        || accountId <= 0L
        || !TradeModels.tableExists(connection, "p12_cashshop_point_ledger")) {
      return new long[] {0L, 0L, 0L, 0L, 0L, 0L};
    }
    String sql =
        "SELECT COUNT(*), COALESCE(SUM(spent_points), 0), COALESCE(SUM(rebate_points), 0),"
            + " COALESCE(SUM(CASE WHEN status = 'PENDING' THEN rebate_points ELSE 0 END), 0),"
            + " COALESCE(SUM(CASE WHEN status = 'CLAIMED' THEN rebate_points ELSE 0 END), 0),"
            + " COALESCE(MAX(created_at), 0)"
            + " FROM p12_cashshop_point_ledger WHERE account_id = ? AND "
            + TERMINAL_VOID_SQL_FILTER;
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, accountId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return new long[] {0L, 0L, 0L, 0L, 0L, 0L};
        }
        return new long[] {
          rows.getLong(1),
          rows.getLong(2),
          rows.getLong(3),
          rows.getLong(4),
          rows.getLong(5),
          rows.getLong(6)
        };
      }
    }
  }

  private static long readAccountCashPoint(Connection connection, long accountId)
      throws SQLException {
    String sql = "SELECT cash_point FROM account WHERE id = ? LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, accountId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Account not found for rebate credit: " + accountId);
        }
        return rows.getLong(1);
      }
    }
  }
}

// 【模块职责】L066 钱包与点券 32 位算术及入账上限守卫，防止 price*qty 乘法和点券入账越界回绕为负。
// 【上游入口与下游输出】供点券退款、返利入账与商店买卖算术路径在既有事务内调用，直接读写 account.cash_point。
// 【线程模型与不变量】无状态纯工具类，沿用调用方数据库连接与事务边界；严格保持 0 <= cash_point <= Integer.MAX_VALUE。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改边界条件后运行 L066_ShopBuyBackSellFuzzTest 验证 32/64 位溢出与负余额拦截。
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;

public final class L066_WalletArithmeticGuard {
  public static final int MAX_CASH_POINT = Integer.MAX_VALUE;

  private static final String BOUNDED_CREDIT_SQL =
      "UPDATE account SET cash_point = cash_point + ?"
          + " WHERE id = ? AND cash_point >= 0 AND cash_point <= 2147483647 - ?";
  private static final String READ_CASH_POINT_SQL =
      "SELECT cash_point FROM account WHERE id = ?";

  private L066_WalletArithmeticGuard() {}

  public static int safeMultiplyPriceQty(long unitPrice, int qty, int maxStack) {
    if (maxStack < 1) {
      throw new IllegalArgumentException("maxStack must be >= 1: " + maxStack);
    }
    if (unitPrice <= 0L) {
      throw new IllegalArgumentException("unitPrice must be > 0: " + unitPrice);
    }
    if (qty < 1 || qty > maxStack) {
      throw new IllegalArgumentException(
          "qty out of allowed range [1, " + maxStack + "]: " + qty);
    }
    long total = Math.multiplyExact(unitPrice, (long) qty);
    if (total > MAX_CASH_POINT) {
      throw new ArithmeticException("price * qty exceeds 32-bit int max: " + total);
    }
    return (int) total;
  }

  public static int creditCashPointBoundedInTx(
      Connection connection, long accountId, int delta) throws SQLException {
    if (connection == null) {
      throw new IllegalArgumentException("connection must not be null");
    }
    if (accountId <= 0L) {
      throw new BusinessRejectionException("Invalid account id for cash point credit: " + accountId);
    }
    if (delta <= 0) {
      throw new BusinessRejectionException("Cash point credit delta must be positive: " + delta);
    }
    try (PreparedStatement stmt = connection.prepareStatement(BOUNDED_CREDIT_SQL)) {
      stmt.setInt(1, delta);
      stmt.setLong(2, accountId);
      stmt.setInt(3, delta);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException(
            "Cash point credit rejected (missing account, negative balance, or 32-bit overflow)");
      }
    }
    return readBoundedCashPointInTx(connection, accountId);
  }

  public static long creditCashPointBoundedInTx(
      Connection connection, long accountId, long delta) throws SQLException {
    if (delta <= 0L || delta > MAX_CASH_POINT) {
      throw new BusinessRejectionException(
          "Cash point credit delta out of 32-bit positive range: " + delta);
    }
    return creditCashPointBoundedInTx(connection, accountId, (int) delta);
  }

  private static int readBoundedCashPointInTx(Connection connection, long accountId)
      throws SQLException {
    try (PreparedStatement read = connection.prepareStatement(READ_CASH_POINT_SQL)) {
      read.setLong(1, accountId);
      try (ResultSet rows = read.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException(
              "Account disappeared after cash point credit: " + accountId);
        }
        long balance = rows.getLong(1);
        if (balance < 0L || balance > MAX_CASH_POINT) {
          throw new BusinessRejectionException(
              "Account cash_point out of 32-bit non-negative bounds: " + balance);
        }
        return (int) balance;
      }
    }
  }
}

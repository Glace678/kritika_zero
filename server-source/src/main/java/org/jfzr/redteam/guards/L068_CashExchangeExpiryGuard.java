// 【模块职责】提供点券交易过期 fail-closed 断言与孤儿托管资金只读反查巡检胶囊（L068）。
// 【上游入口与下游输出】供 P12CashExchange.assertOrderNotExpiredInTx 与 P12MarketAudit.inspectCashExchangeConservation 接线，输出结构化违规清单或抛出 BusinessRejectionException。
// 【线程模型与不变量】纯无状态静态方法；巡检路径严格只读无副作用，严禁修改任何资金或订单表。
// 【安全修改指南】以 python3 server-source/build.py 编译并运行 org.jfzr.redteam.fuzz.L068_CashExchangeGuardTest 验证。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L068_CashExchangeExpiryGuard {
  private static final Logger LOG = LoggerFactory.getLogger(L068_CashExchangeExpiryGuard.class);

  private static final String TABLE_META = "p12_cash_exchange_meta";
  private static final String TABLE_ORDER = "p12_cash_exchange_order";
  private static final String TABLE_ESCROW = "economy_cash_escrow";

  private static final String SQL_QUERY_META =
      "SELECT expires_at, status FROM p12_cash_exchange_meta WHERE order_id = ?";

  private static final String SQL_SCAN_ORPHAN_ESCROW =
      "SELECT e.order_id, e.seller, e.gold, e.dia, o.order_id, o.status"
          + " FROM economy_cash_escrow e"
          + " LEFT JOIN p12_cash_exchange_order o ON o.order_id = e.order_id"
          + " WHERE e.gold > 0 OR e.dia > 0"
          + " ORDER BY e.order_id ASC";

  private static final String SQL_SCAN_ESCROW_WITHOUT_ORDER_TABLE =
      "SELECT order_id, seller, gold, dia"
          + " FROM economy_cash_escrow"
          + " WHERE gold > 0 OR dia > 0"
          + " ORDER BY order_id ASC";

  private L068_CashExchangeExpiryGuard() {}

  public record OrphanEscrowViolation(
      long orderId, int sellerId, String orderStatus, long gold, long dia, String reason) {}

  public record OrphanEscrowPatrolResult(
      boolean passed, int scannedEscrows, List<OrphanEscrowViolation> violations) {}

  public static void assertOrderNotExpiredFailClosed(
      Connection connection, long orderId, long nowMillis) throws SQLException {
    if (connection == null || orderId <= 0L) {
      throw new BusinessRejectionException(
          "Exchange order rejected (fail-closed): invalid connection or orderId=" + orderId);
    }
    if (!TradeModels.tableExists(connection, TABLE_META)) {
      throw new BusinessRejectionException(
          "Exchange order rejected (fail-closed): expiry metadata table missing,"
              + " please run backend expiry cleanup first");
    }
    try (PreparedStatement stmt = connection.prepareStatement(SQL_QUERY_META)) {
      stmt.setLong(1, orderId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException(
              "Exchange order rejected (fail-closed): missing expiry metadata for orderId="
                  + orderId
                  + ", please reclaim via backend expiry cleanup");
        }
        validateMetaRow(orderId, rows.getLong(1), rows.getString(2), nowMillis);
      }
    }
  }

  private static void validateMetaRow(
      long orderId, long expiresAt, String status, long nowMillis) {
    boolean activeStatus = "LISTED".equals(status) || "PARTIAL".equals(status);
    if (!activeStatus) {
      throw new BusinessRejectionException(
          "Exchange order rejected (fail-closed): non-active status="
              + status
              + " for orderId="
              + orderId);
    }
    if (expiresAt <= 0L || nowMillis >= expiresAt) {
      throw new BusinessRejectionException(
          "Exchange order expired (fail-closed): orderId="
              + orderId
              + ", expiresAt="
              + expiresAt
              + ", nowMillis="
              + nowMillis);
    }
  }

  public static OrphanEscrowPatrolResult inspectOrphanEscrows(P12WaveStateDao stateDao) {
    if (stateDao == null || stateDao.database() == null) {
      LOG.warn("[L068-escrow-patrol] Fail-closed: stateDao or database is null");
      OrphanEscrowViolation failClosed =
          new OrphanEscrowViolation(0L, 0, "UNAVAILABLE", 0L, 0L, "STATE_DAO_UNAVAILABLE");
      return new OrphanEscrowPatrolResult(false, 0, List.of(failClosed));
    }
    try {
      return stateDao.runAtomic(false, L068_CashExchangeExpiryGuard::inspectOrphanEscrows);
    } catch (RuntimeException failure) {
      LOG.warn("[L068-escrow-patrol] Patrol failed: {}", failure.getMessage(), failure);
      OrphanEscrowViolation error =
          new OrphanEscrowViolation(0L, 0, "ERROR", 0L, 0L, "PATROL_EXECUTION_ERROR");
      return new OrphanEscrowPatrolResult(false, 0, List.of(error));
    }
  }

  public static OrphanEscrowPatrolResult inspectOrphanEscrows(Connection connection)
      throws SQLException {
    if (connection == null) {
      throw new IllegalArgumentException("connection must not be null");
    }
    if (!TradeModels.tableExists(connection, TABLE_ESCROW)) {
      return new OrphanEscrowPatrolResult(true, 0, List.of());
    }
    if (!TradeModels.tableExists(connection, TABLE_ORDER)) {
      return scanWithoutOrderTable(connection);
    }
    return scanEscrowJoinedOrders(connection);
  }

  public static int countOrphanEscrowViolations(Connection connection) throws SQLException {
    return inspectOrphanEscrows(connection).violations().size();
  }

  private static OrphanEscrowPatrolResult scanEscrowJoinedOrders(Connection connection)
      throws SQLException {
    int scanned = 0;
    List<OrphanEscrowViolation> violations = new ArrayList<>();
    try (PreparedStatement ps = connection.prepareStatement(SQL_SCAN_ORPHAN_ESCROW);
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        scanned++;
        OrphanEscrowViolation violation = evaluateJoinedRow(rs);
        if (violation != null) {
          violations.add(violation);
        }
      }
    }
    return new OrphanEscrowPatrolResult(violations.isEmpty(), scanned, List.copyOf(violations));
  }

  private static OrphanEscrowViolation evaluateJoinedRow(ResultSet rs) throws SQLException {
    long orderId = rs.getLong(1);
    int sellerId = rs.getInt(2);
    long gold = rs.getLong(3);
    long dia = rs.getLong(4);
    Object matchedOrderId = rs.getObject(5);
    String orderStatus = rs.getString(6);

    if (matchedOrderId == null) {
      LOG.warn(
          "[L068-escrow-patrol] Orphan escrow without master order: orderId={} seller={} gold={} dia={}",
          orderId,
          sellerId,
          gold,
          dia);
      return new OrphanEscrowViolation(orderId, sellerId, "MISSING", gold, dia, "ORPHAN_NO_ORDER");
    }
    if (!"LISTED".equals(orderStatus)) {
      String statusLabel = orderStatus == null ? "NULL" : orderStatus;
      LOG.warn(
          "[L068-escrow-patrol] Orphan escrow on non-LISTED order: orderId={} status={} seller={} gold={} dia={}",
          orderId,
          statusLabel,
          sellerId,
          gold,
          dia);
      return new OrphanEscrowViolation(
          orderId, sellerId, statusLabel, gold, dia, "NON_LISTED_ORDER_ESCROW");
    }
    return null;
  }

  private static OrphanEscrowPatrolResult scanWithoutOrderTable(Connection connection)
      throws SQLException {
    int scanned = 0;
    List<OrphanEscrowViolation> violations = new ArrayList<>();
    try (PreparedStatement ps = connection.prepareStatement(SQL_SCAN_ESCROW_WITHOUT_ORDER_TABLE);
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        scanned++;
        long orderId = rs.getLong(1);
        int sellerId = rs.getInt(2);
        long gold = rs.getLong(3);
        long dia = rs.getLong(4);
        violations.add(
            new OrphanEscrowViolation(
                orderId, sellerId, "MISSING", gold, dia, "ORDER_TABLE_MISSING"));
      }
    }
    return new OrphanEscrowPatrolResult(violations.isEmpty(), scanned, List.copyOf(violations));
  }
}

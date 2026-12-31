// 【模块职责】游戏内市场和活动订单的持久化。
// 【上游入口与下游输出】沿用 P12WaveStateDao 的公共方法和同一个事务通道，SQL 按业务集中。
// 【线程模型与不变量】每次调用归同一条连接；创建、更新和读回保留原始业务定义。
// 【安全修改指南】在隔离的真实 SQLite 上复查正常与回滚，不改角色数值及物品来源。
package org.jfzr.data.dao;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;

final class WaveMarketOrders {
  private WaveMarketOrders() {}

  static double[] loadCashExchangeSummary(
      P12WaveStateDao storage,
      int characterId, boolean allCharacters) {
    String selectSql =
        allCharacters
            ? "SELECT COUNT(*), COALESCE(SUM(gold_amount), 0), COALESCE(MIN(exchange_rate), 1.0), "
                + "COALESCE(MAX(exchange_rate), 1.0), COALESCE(AVG(exchange_rate), 1.0) "
                + "FROM p12_cash_exchange_order WHERE status = 'LISTED'"
            : "SELECT COUNT(*), COALESCE(SUM(gold_amount), 0), COALESCE(MIN(exchange_rate), 1.0), "
                + "COALESCE(MAX(exchange_rate), 1.0), COALESCE(AVG(exchange_rate), 1.0) "
                + "FROM p12_cash_exchange_order WHERE character_id = ? AND status = 'LISTED'";
    return storage.runRead(
        connection -> {
          try (PreparedStatement statement = connection.prepareStatement(selectSql)) {
            if (!allCharacters) {
              statement.setInt(1, characterId);
            }
            try (ResultSet rows = statement.executeQuery()) {
              if (rows.next()) {
                return new double[] {
                  rows.getDouble(1),
                  rows.getDouble(2),
                  rows.getDouble(3),
                  rows.getDouble(4),
                  rows.getDouble(5)
                };
              }
            }
          }
          return new double[] {0.0, 0.0, 1.0, 1.0, 1.0};
        });
  }

  static String loadTradeEscrowState(P12WaveStateDao storage, String tradeId) {
    String selectSql = "SELECT state FROM p12_trade_escrow WHERE trade_id = ?";
    return storage.runRead(
        connection -> {
          try (PreparedStatement statement = connection.prepareStatement(selectSql)) {
            statement.setString(1, tradeId);
            try (ResultSet rows = statement.executeQuery()) {
              return rows.next() ? rows.getString(1) : "";
            }
          }
        });
  }

  /**
   * 仅限历史测试兼容；生产业务禁止调用，请改用 {@code P12CashExchange} 以同步维护托管表与元数据。
   */
  @Deprecated
  static long insertCashExchangeOrder(
      P12WaveStateDao storage,
      int characterId, long goldAmount, float rate, String status) {
    if (characterId <= 0) {
      throw new IllegalArgumentException("characterId must be positive");
    }
    if (goldAmount <= 0L) {
      throw new IllegalArgumentException("goldAmount must be positive");
    }
    if (!Float.isFinite(rate) || rate <= 0f) {
      throw new IllegalArgumentException("exchange rate must be finite and positive");
    }
    if (status == null || status.isBlank()) {
      throw new IllegalArgumentException("status must not be blank");
    }
    long nowMillis = System.currentTimeMillis();
    String insertSql =
        "INSERT INTO p12_cash_exchange_order "
            + "(character_id, gold_amount, exchange_rate, status, updated_at) "
            + "VALUES (?, ?, ?, ?, ?)";
    return storage.runWrite(
        true,
        connection -> {
          try (PreparedStatement statement =
              connection.prepareStatement(insertSql, Statement.RETURN_GENERATED_KEYS)) {
            statement.setInt(1, characterId);
            statement.setLong(2, goldAmount);
            statement.setFloat(3, rate);
            statement.setString(4, status);
            statement.setLong(5, nowMillis);
            statement.executeUpdate();
            try (ResultSet keys = statement.getGeneratedKeys()) {
              return keys.next() ? keys.getLong(1) : 0L;
            }
          }
        });
  }

  /**
   * 仅限历史测试兼容；生产业务禁止调用，请改用 {@code P12CashExchange} 以同步维护托管表与元数据。
   */
  @Deprecated
  static boolean updateCashExchangeStatus(
      P12WaveStateDao storage,
      long orderId, int characterId, String newStatus) {
    if (orderId <= 0L || characterId <= 0) {
      throw new IllegalArgumentException("orderId and characterId must be positive");
    }
    if (newStatus == null || newStatus.isBlank()) {
      throw new IllegalArgumentException("newStatus must not be blank");
    }
    if ("LISTED".equals(newStatus)) {
      return false;
    }
    long nowMillis = System.currentTimeMillis();
    String updateSql =
        "UPDATE p12_cash_exchange_order SET status = ?, updated_at = ? "
            + "WHERE order_id = ? AND character_id = ? AND status = 'LISTED'";
    return storage.runWrite(
        true,
        connection -> {
          try (PreparedStatement statement = connection.prepareStatement(updateSql)) {
            statement.setString(1, newStatus);
            statement.setLong(2, nowMillis);
            statement.setLong(3, orderId);
            statement.setInt(4, characterId);
            return statement.executeUpdate() > 0;
          }
        });
  }

  static void upsertTradeEscrow(
      P12WaveStateDao storage,
      String tradeId,
      int initiatorId,
      int partnerId,
      long goldA,
      long goldB,
      long diaA,
      long diaB,
      String itemsA,
      String itemsB,
      String state) {
    validateTradeEscrow(tradeId, state, goldA, goldB, diaA, diaB);
    long nowMillis = System.currentTimeMillis();
    String upsertSql =
        "INSERT INTO p12_trade_escrow "
            + "(trade_id, initiator_id, partner_id, gold_a, gold_b, dia_a, dia_b,"
            + " items_a, items_b, state, updated_at) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
            + "ON CONFLICT(trade_id) DO UPDATE SET "
            + "partner_id = excluded.partner_id, "
            + "gold_a = excluded.gold_a, gold_b = excluded.gold_b, "
            + "dia_a = excluded.dia_a, dia_b = excluded.dia_b, "
            + "items_a = excluded.items_a, items_b = excluded.items_b, "
            + "state = excluded.state, updated_at = excluded.updated_at "
            + "WHERE p12_trade_escrow.state NOT IN ('COMMITTED', 'ROLLED_BACK', 'CONSERVATION_ERROR')";
    int updated =
        storage.runWrite(
            true,
            connection -> {
              try (PreparedStatement statement = connection.prepareStatement(upsertSql)) {
                statement.setString(1, tradeId);
                statement.setInt(2, initiatorId);
                statement.setInt(3, partnerId);
                statement.setLong(4, goldA);
                statement.setLong(5, goldB);
                statement.setLong(6, diaA);
                statement.setLong(7, diaB);
                statement.setString(8, itemsA);
                statement.setString(9, itemsB);
                statement.setString(10, state);
                statement.setLong(11, nowMillis);
                return statement.executeUpdate();
              }
            });
    if (updated != 1) {
      throw new IllegalStateException("Cannot overwrite terminal trade escrow: " + tradeId);
    }
  }

  private static void validateTradeEscrow(
      String tradeId, String state, long goldA, long goldB, long diaA, long diaB) {
    if (tradeId == null || tradeId.isBlank()) {
      throw new IllegalArgumentException("tradeId must not be blank");
    }
    if (state == null || state.isBlank()) {
      throw new IllegalArgumentException("state must not be blank");
    }
    if (goldA < 0L || goldB < 0L || diaA < 0L || diaB < 0L) {
      throw new IllegalArgumentException("trade escrow amounts must be non-negative");
    }
  }
}

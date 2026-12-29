// 【模块职责】游戏内市场和活动订单的持久化。
// 【上游入口与下游输出】沿用 P12WaveStateDao 的公共方法和同一个事务通道，SQL 按业务集中。
// 【线程模型与不变量】每次调用归同一条连接；创建、更新和读回保留原始业务定义。
// 【安全修改指南】在隔离的真实 SQLite 上复查正常与回滚，不改角色数值及物品来源。
package org.jfzr.data.dao;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import org.jfzr.data.dao.P12WaveStateDao.CashExchangeOrderRow;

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

  static long insertCashExchangeOrder(
      P12WaveStateDao storage,
      int characterId, long goldAmount, float rate, String status) {
    long safeGold = Math.max(0L, goldAmount);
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
            statement.setLong(2, safeGold);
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

  static boolean updateCashExchangeStatus(
      P12WaveStateDao storage,
      long orderId, int characterId, String newStatus) {
    long nowMillis = System.currentTimeMillis();
    String updateSql =
        "UPDATE p12_cash_exchange_order SET status = ?, updated_at = ? "
            + "WHERE order_id = ? AND character_id = ?";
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

  static int tryMatchExistingCashExchangeOrder(P12WaveStateDao storage, long orderId) {
    long nowMillis = System.currentTimeMillis();
    String statusSql = "SELECT status FROM p12_cash_exchange_order WHERE order_id = ?";
    String updateSql =
        "UPDATE p12_cash_exchange_order SET status = 'MATCHED', updated_at = ? "
            + "WHERE order_id = ? AND status = 'LISTED'";
    return storage.runAtomic(
        true,
        connection -> {
          String status = null;
          try (PreparedStatement query = connection.prepareStatement(statusSql)) {
            query.setLong(1, orderId);
            try (ResultSet rows = query.executeQuery()) {
              if (rows.next()) {
                status = rows.getString(1);
              }
            }
          }
          if (status == null) {
            return 0;
          }
          if (!"LISTED".equals(status)) {
            return -1;
          }
          try (PreparedStatement update = connection.prepareStatement(updateSql)) {
            update.setLong(1, nowMillis);
            update.setLong(2, orderId);
            return update.executeUpdate() == 1 ? 1 : -1;
          }
        });
  }

  static CashExchangeOrderRow matchCashExchangeOrder(P12WaveStateDao storage, long orderId) {
    long nowMillis = System.currentTimeMillis();
    String selectSql =
        "SELECT order_id, character_id, gold_amount, exchange_rate "
            + "FROM p12_cash_exchange_order WHERE order_id = ? AND status = 'LISTED'";
    String updateSql =
        "UPDATE p12_cash_exchange_order SET status = 'MATCHED', updated_at = ? "
            + "WHERE order_id = ? AND status = 'LISTED'";
    return storage.runAtomic(
        true,
        connection -> {
          CashExchangeOrderRow orderRow = null;
          try (PreparedStatement query = connection.prepareStatement(selectSql)) {
            query.setLong(1, orderId);
            try (ResultSet rows = query.executeQuery()) {
              if (rows.next()) {
                orderRow =
                    new CashExchangeOrderRow(
                        rows.getLong(1), rows.getInt(2), rows.getLong(3), rows.getFloat(4));
              }
            }
          }
          if (orderRow == null) {
            return null;
          }
          try (PreparedStatement update = connection.prepareStatement(updateSql)) {
            update.setLong(1, nowMillis);
            update.setLong(2, orderId);
            return update.executeUpdate() == 1 ? orderRow : null;
          }
        });
  }

  static long insertBettingTicket(
      P12WaveStateDao storage,
      int characterId, int roundId, int optionId, long stake) {
    if (stake <= 0L) {
      throw new IllegalArgumentException("Betting stake must be positive");
    }
    long nowMillis = System.currentTimeMillis();
    String insertSql =
        "INSERT INTO p12_betting_ticket "
            + "(character_id, round_id, option_id, stake, status, updated_at) "
            + "VALUES (?, ?, ?, ?, 'PLACED', ?)";
    return storage.runWrite(
        true,
        connection -> {
          try (PreparedStatement statement =
              connection.prepareStatement(insertSql, Statement.RETURN_GENERATED_KEYS)) {
            statement.setInt(1, characterId);
            statement.setInt(2, roundId);
            statement.setInt(3, optionId);
            statement.setLong(4, stake);
            statement.setLong(5, nowMillis);
            statement.executeUpdate();
            try (ResultSet keys = statement.getGeneratedKeys()) {
              return keys.next() ? keys.getLong(1) : 0L;
            }
          }
        });
  }

  static long insertLuckyNumbers(
      P12WaveStateDao storage,
      int characterId, int roundId, String numbersCsv) {
    long nowMillis = System.currentTimeMillis();
    String insertSql =
        "INSERT INTO p12_lucky_numbers "
            + "(character_id, round_id, numbers_csv, status, updated_at) "
            + "VALUES (?, ?, ?, 'PICKED', ?)";
    return storage.runWrite(
        true,
        connection -> {
          try (PreparedStatement statement =
              connection.prepareStatement(insertSql, Statement.RETURN_GENERATED_KEYS)) {
            statement.setInt(1, characterId);
            statement.setInt(2, roundId);
            statement.setString(3, numbersCsv);
            statement.setLong(4, nowMillis);
            statement.executeUpdate();
            try (ResultSet keys = statement.getGeneratedKeys()) {
              return keys.next() ? keys.getLong(1) : 0L;
            }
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
            + "state = excluded.state, updated_at = excluded.updated_at";
    storage.runWrite(
        true,
        connection -> {
          try (PreparedStatement statement = connection.prepareStatement(upsertSql)) {
            statement.setString(1, tradeId);
            statement.setInt(2, initiatorId);
            statement.setInt(3, partnerId);
            statement.setLong(4, Math.max(0L, goldA));
            statement.setLong(5, Math.max(0L, goldB));
            statement.setLong(6, Math.max(0L, diaA));
            statement.setLong(7, Math.max(0L, diaB));
            statement.setString(8, itemsA);
            statement.setString(9, itemsB);
            statement.setString(10, state);
            statement.setLong(11, nowMillis);
            statement.executeUpdate();
          }
          return null;
        });
  }
}

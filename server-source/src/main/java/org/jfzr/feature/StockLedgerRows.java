/* 【模块职责】读取和条件更新钱包、订单、进度与托管账本的 SQLite 行。
 * 【上下游】P12StockSaveBridge 的现役业务和同包组件共同使用。
 * 【线程模型与不变量】由上层事务控制提交与回滚，保留全部比较后写入、余额范围与幂等检查。
 * 【修改指南】配对运行 ZenithLedgerRegression、库存与经济回归并核对隔离账本。
 */
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;

final class StockLedgerRows {
  static final int MAX_BETTING_TICKETS_PER_ROUND = 10;

  private StockLedgerRows() {}

  static long[] readCharacterWallet(Connection connection, int characterId)
      throws SQLException {
    String sql = """
        SELECT gold,dia FROM game_character WHERE id=? AND typeof(gold)='integer' AND typeof(dia)='integer'
          AND gold BETWEEN 0 AND 2147483647 AND dia BETWEEN 0 AND 2147483647
        """;
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Unknown stock character: " + characterId);
        }
        return new long[] {rows.getLong(1), rows.getLong(2)};
      }
    }
  }

  static long[] adjustCharacterWallet(
      Connection connection, int characterId, long goldDelta, long diaDelta) throws SQLException {
    long[] current = readCharacterWallet(connection, characterId);
    long nextGold;
    long nextDia;
    try {
      nextGold = Math.addExact(current[0], goldDelta);
      nextDia = Math.addExact(current[1], diaDelta);
    } catch (ArithmeticException overflow) {
      throw new BusinessRejectionException("Wallet arithmetic overflow");
    }
    if (nextGold < 0L || nextGold > Integer.MAX_VALUE || nextDia < 0L || nextDia > Integer.MAX_VALUE) {
      throw new BusinessRejectionException("Insufficient funds or wallet ceiling exceeded");
    }
    String updateSql =
        "UPDATE game_character SET gold = ?, dia = ?, updated_at = datetime('now') "
            + "WHERE id = ? AND gold = ? AND dia = ?";
    try (PreparedStatement statement = connection.prepareStatement(updateSql)) {
      statement.setLong(1, nextGold);
      statement.setLong(2, nextDia);
      statement.setInt(3, characterId);
      statement.setLong(4, current[0]);
      statement.setLong(5, current[1]);
      if (statement.executeUpdate() != 1) {
        throw new BusinessRejectionException("Concurrent wallet mutation detected");
      }
    }
    return new long[] {nextGold, nextDia};
  }

  static long insertExchangeOrder(
      Connection connection, int characterId, long goldAmount, float rate, long nowMillis)
      throws SQLException {
    String sql =
        "INSERT INTO p12_cash_exchange_order "
            + "(character_id, gold_amount, exchange_rate, status, updated_at) "
            + "VALUES (?, ?, ?, 'LISTED', ?)";
    try (PreparedStatement statement =
        connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
      statement.setInt(1, characterId);
      statement.setLong(2, goldAmount);
      statement.setFloat(3, rate);
      statement.setLong(4, nowMillis);
      statement.executeUpdate();
      try (ResultSet keys = statement.getGeneratedKeys()) {
        return keys.next() ? keys.getLong(1) : 0L;
      }
    }
  }

  static long cancelListedOrderInTx(
      Connection connection, long orderId, int characterId, long nowMillis) throws SQLException {
    long goldAmount = 0L;
    String selectSql =
        "SELECT gold_amount FROM p12_cash_exchange_order "
            + "WHERE order_id = ? AND character_id = ? AND status = 'LISTED'";
    try (PreparedStatement query = connection.prepareStatement(selectSql)) {
      query.setLong(1, orderId);
      query.setInt(2, characterId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          return 0L;
        }
        goldAmount = rows.getLong(1);
      }
    }
    String updateSql =
        "UPDATE p12_cash_exchange_order SET status = 'CANCELLED', updated_at = ? "
            + "WHERE order_id = ? AND character_id = ? AND status = 'LISTED'";
    try (PreparedStatement update = connection.prepareStatement(updateSql)) {
      update.setLong(1, nowMillis);
      update.setLong(2, orderId);
      update.setInt(3, characterId);
      return update.executeUpdate() == 1 ? goldAmount : 0L;
    }
  }

  static P12WaveStateDao.CashExchangeOrderRow matchListedOrderInTx(
      Connection connection, long orderId, long nowMillis) throws SQLException {
    String selectSql =
        "SELECT order_id, character_id, gold_amount, exchange_rate "
            + "FROM p12_cash_exchange_order WHERE order_id = ? AND status = 'LISTED'";
    P12WaveStateDao.CashExchangeOrderRow row = null;
    try (PreparedStatement query = connection.prepareStatement(selectSql)) {
      query.setLong(1, orderId);
      try (ResultSet rows = query.executeQuery()) {
        if (rows.next()) {
          row =
              new P12WaveStateDao.CashExchangeOrderRow(
                  rows.getLong(1), rows.getInt(2), rows.getLong(3), rows.getFloat(4));
        }
      }
    }
    if (row == null) {
      return null;
    }
    String updateSql =
        "UPDATE p12_cash_exchange_order SET status = 'MATCHED', updated_at = ? "
            + "WHERE order_id = ? AND status = 'LISTED'";
    try (PreparedStatement update = connection.prepareStatement(updateSql)) {
      update.setLong(1, nowMillis);
      update.setLong(2, orderId);
      return update.executeUpdate() == 1 ? row : null;
    }
  }

  static boolean claimIdemInTx(
      Connection connection, int characterId, String idemKey, String operation, long nowMillis)
      throws SQLException {
    String sql =
        "INSERT OR IGNORE INTO p12_idempotency_ledger "
            + "(character_id, idem_key, operation, result_code, created_at) VALUES (?, ?, ?, 0, ?)";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, idemKey);
      statement.setString(3, operation);
      statement.setLong(4, nowMillis);
      return statement.executeUpdate() == 1;
    }
  }

  static int resolveOpenBettingRoundInTx(
      Connection connection, int fallbackRoundId, long nowMillis) throws SQLException {
    int fallback = fallbackRoundId > 0 ? fallbackRoundId : 1;
    if (!TradeModels.tableExists(connection, "p12_betting_round")) {
      return fallback;
    }
    String sql =
        "SELECT round_id, state, close_at FROM p12_betting_round ORDER BY round_id DESC LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql);
        ResultSet rows = query.executeQuery()) {
      if (!rows.next()) {
        return fallback;
      }
      int roundId = rows.getInt(1);
      String state = rows.getString(2);
      long closeAt = rows.getLong(3);
      if (!"OPEN".equals(state) || (closeAt > 0L && nowMillis >= closeAt)) {
        throw new BusinessRejectionException("Betting round is not open: " + roundId);
      }
      return roundId;
    }
  }

  static void assertBettingTicketQuotaInTx(
      Connection connection, int characterId, int roundId) throws SQLException {
    String sql =
        "SELECT COUNT(*) FROM p12_betting_ticket WHERE round_id = ? AND character_id = ?";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setInt(1, roundId);
      query.setInt(2, characterId);
      try (ResultSet rows = query.executeQuery()) {
        int count = rows.next() ? rows.getInt(1) : 0;
        if (count >= MAX_BETTING_TICKETS_PER_ROUND) {
          throw new BusinessRejectionException(
              "Betting ticket quota exceeded for round " + roundId);
        }
      }
    }
  }

  static long insertBettingTicketInTx(
      Connection connection,
      int characterId,
      int roundId,
      int optionId,
      long stake,
      long nowMillis)
      throws SQLException {
    String sql =
        "INSERT INTO p12_betting_ticket "
            + "(character_id, round_id, option_id, stake, status, updated_at) "
            + "VALUES (?, ?, ?, ?, 'PLACED', ?)";
    try (PreparedStatement statement =
        connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
      statement.setInt(1, characterId);
      statement.setInt(2, roundId);
      statement.setInt(3, optionId);
      statement.setLong(4, stake);
      statement.setLong(5, nowMillis);
      if (statement.executeUpdate() != 1) {
        throw new BusinessRejectionException("Betting ticket insert was not applied");
      }
      try (ResultSet keys = statement.getGeneratedKeys()) {
        return keys.next() ? keys.getLong(1) : 0L;
      }
    }
  }

  static long[] claimPlacedTicketInTx(
      Connection connection, int characterId, long nowMillis) throws SQLException {
    String selectSql =
        "SELECT ticket_id, stake, round_id FROM p12_betting_ticket "
            + "WHERE character_id = ? AND status = 'PLACED' ORDER BY ticket_id ASC LIMIT 1";
    long ticketId;
    long stake;
    int roundId;
    try (PreparedStatement query = connection.prepareStatement(selectSql)) {
      query.setInt(1, characterId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        ticketId = rows.getLong(1);
        stake = rows.getLong(2);
        roundId = rows.getInt(3);
      }
    }
    String updateSql =
        "UPDATE p12_betting_ticket SET status = 'CLAIMED', updated_at = ? "
            + "WHERE ticket_id = ? AND status = 'PLACED'";
    try (PreparedStatement update = connection.prepareStatement(updateSql)) {
      update.setLong(1, nowMillis);
      update.setLong(2, ticketId);
      return update.executeUpdate() == 1 ? new long[] {ticketId, stake, roundId} : null;
    }
  }

  static int incrementProgressionInTx(
      Connection connection,
      int characterId,
      String stateKey,
      String stateValue,
      int delta,
      long nowMillis)
      throws SQLException {
    String upsertSql =
        "INSERT INTO p12_progression_state "
            + "(character_id, state_key, state_value, level_value, updated_at) "
            + "VALUES (?, ?, ?, ?, ?) "
            + "ON CONFLICT(character_id, state_key) DO UPDATE SET "
            + "state_value = excluded.state_value, level_value = level_value + excluded.level_value, "
            + "updated_at = excluded.updated_at";
    try (PreparedStatement statement = connection.prepareStatement(upsertSql)) {
      statement.setInt(1, characterId);
      statement.setString(2, stateKey);
      statement.setString(3, stateValue);
      statement.setInt(4, delta);
      statement.setLong(5, nowMillis);
      if (statement.executeUpdate() != 1) {
        throw new BusinessRejectionException("Progression write was not applied: " + stateKey);
      }
    }
    try (PreparedStatement query =
        connection.prepareStatement(
            "SELECT level_value FROM p12_progression_state WHERE character_id = ? AND state_key = ?")) {
      query.setInt(1, characterId);
      query.setString(2, stateKey);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Missing updated progression: " + stateKey);
        }
        return rows.getInt(1);
      }
    }
  }

  static boolean hasColumn(Connection connection, String tableName, String columnName)
      throws SQLException {
    if (!"character_inventory".equals(tableName)) {
      throw new IllegalArgumentException("Unsupported PRAGMA table: " + tableName);
    }
    try (Statement statement = connection.createStatement();
        ResultSet rows = statement.executeQuery("PRAGMA table_info(character_inventory)")) {
      while (rows.next()) {
        if (columnName.equalsIgnoreCase(rows.getString("name"))) {
          return true;
        }
      }
    }
    return false;
  }

  static boolean hasStockCharacter(Connection connection, int characterId)
      throws SQLException {
    String sql = "SELECT 1 FROM game_character WHERE id = ? LIMIT 1";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next();
      }
    }
  }
}

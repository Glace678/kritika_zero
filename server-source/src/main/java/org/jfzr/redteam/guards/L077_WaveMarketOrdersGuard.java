// 【模块职责】L077 市场挂单双态防线与交易托管单调状态机守卫胶囊。
// 【上游入口与下游输出】供红队回归与次日 WaveMarketOrders 委托调用，读写 p12_cash_exchange_order 与 p12_trade_escrow。
// 【线程模型与不变量】经 P12WaveStateDao 公共事务通道执行；LISTED/PARTIAL 均视为活跃态，LOCKED 仅允许单调推进至终态且终态不可逆。
// 【安全修改指南】运行 L077_WaveMarketOrdersRaceTest 与 WaveMarketOrdersGuardRegression，核验双态覆盖与并发防回退。
package org.jfzr.redteam.guards;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Objects;
import org.jfzr.data.dao.P12WaveStateDao;

/**
 * Zero-conflict state-machine guard capsule for {@code WaveMarketOrders} (L077).
 *
 * <p>Fixes two persistence state-machine defects without modifying stock DAO files:
 *
 * <ul>
 *   <li>Covers both {@code LISTED} and {@code PARTIAL} active cash-exchange order states in
 *       summary aggregation and status transitions.
 *   <li>Enforces monotonic {@code p12_trade_escrow} state progression in {@code ON CONFLICT},
 *       blocking {@code LOCKED -> OPEN} regressions and locked-amount tampering while preserving
 *       pre-lock updates ({@code OPEN -> OPEN}, {@code ESCROW -> ESCROW}) and immutable terminal
 *       states ({@code COMMITTED}, {@code ROLLED_BACK}, {@code CONSERVATION_ERROR}).
 * </ul>
 */
public final class L077_WaveMarketOrdersGuard {
  private static final String SUMMARY_ALL_SQL =
      "SELECT COUNT(*), COALESCE(SUM(gold_amount), 0), COALESCE(MIN(exchange_rate), 1.0), "
          + "COALESCE(MAX(exchange_rate), 1.0), COALESCE(AVG(exchange_rate), 1.0) "
          + "FROM p12_cash_exchange_order WHERE status IN ('LISTED', 'PARTIAL')";

  private static final String SUMMARY_BY_CHAR_SQL =
      "SELECT COUNT(*), COALESCE(SUM(gold_amount), 0), COALESCE(MIN(exchange_rate), 1.0), "
          + "COALESCE(MAX(exchange_rate), 1.0), COALESCE(AVG(exchange_rate), 1.0) "
          + "FROM p12_cash_exchange_order WHERE character_id = ? AND status IN ('LISTED', 'PARTIAL')";

  private static final String UPDATE_ACTIVE_STATUS_SQL =
      "UPDATE p12_cash_exchange_order SET status = ?, updated_at = ? "
          + "WHERE order_id = ? AND character_id = ? AND status IN ('LISTED', 'PARTIAL')";

  private static final String UPSERT_ESCROW_MONOTONIC_SQL =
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
          + "WHERE p12_trade_escrow.state NOT IN ('COMMITTED', 'ROLLED_BACK', 'CONSERVATION_ERROR') "
          + "AND ("
          + "  (p12_trade_escrow.state = 'LOCKED' "
          + "    AND excluded.state IN ('COMMITTED', 'ROLLED_BACK', 'CONSERVATION_ERROR')) "
          + "  OR (p12_trade_escrow.state != 'LOCKED' "
          + "    AND ("
          + "      CASE excluded.state "
          + "        WHEN 'PENDING' THEN 0 "
          + "        WHEN 'OPEN' THEN 1 "
          + "        WHEN 'ESCROW' THEN 2 "
          + "        WHEN 'LOCKED' THEN 3 "
          + "        WHEN 'COMMITTED' THEN 4 "
          + "        WHEN 'ROLLED_BACK' THEN 4 "
          + "        WHEN 'CONSERVATION_ERROR' THEN 4 "
          + "        ELSE -1 "
          + "      END"
          + "    ) >= ("
          + "      CASE p12_trade_escrow.state "
          + "        WHEN 'PENDING' THEN 0 "
          + "        WHEN 'OPEN' THEN 1 "
          + "        WHEN 'ESCROW' THEN 2 "
          + "        WHEN 'LOCKED' THEN 3 "
          + "        WHEN 'COMMITTED' THEN 4 "
          + "        WHEN 'ROLLED_BACK' THEN 4 "
          + "        WHEN 'CONSERVATION_ERROR' THEN 4 "
          + "        ELSE 99 "
          + "      END"
          + "    ))"
          + ")";

  private L077_WaveMarketOrdersGuard() {}

  /**
   * Loads active cash-exchange summary covering both {@code LISTED} and {@code PARTIAL} orders.
   */
  public static double[] loadActiveCashExchangeSummary(
      P12WaveStateDao storage, int characterId, boolean allCharacters) {
    requireStorage(storage);
    String selectSql = allCharacters ? SUMMARY_ALL_SQL : SUMMARY_BY_CHAR_SQL;
    return storage.runRead(
        connection -> {
          try (PreparedStatement statement = connection.prepareStatement(selectSql)) {
            if (!allCharacters) {
              statement.setInt(1, characterId);
            }
            return readSummaryRow(statement);
          }
        });
  }

  /**
   * Transitions an active ({@code LISTED} or {@code PARTIAL}) cash-exchange order to a new status.
   * Rejects reverting to {@code LISTED} and ignores already-terminal orders.
   */
  public static boolean updateActiveCashExchangeStatus(
      P12WaveStateDao storage, long orderId, int characterId, String newStatus) {
    requireStorage(storage);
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
    return storage.runAtomic(
        true,
        connection -> {
          try (PreparedStatement statement = connection.prepareStatement(UPDATE_ACTIVE_STATUS_SQL)) {
            statement.setString(1, newStatus);
            statement.setLong(2, nowMillis);
            statement.setLong(3, orderId);
            statement.setInt(4, characterId);
            return statement.executeUpdate() > 0;
          }
        });
  }

  /**
   * Upserts a trade escrow row with monotonic state progression.
   *
   * @return {@code true} if the row was inserted or updated; {@code false} if rejected by the
   *     monotonic or terminal-state guard.
   */
  public static boolean upsertTradeEscrowMonotonic(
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
    requireStorage(storage);
    validateTradeEscrow(tradeId, state, goldA, goldB, diaA, diaB);
    long nowMillis = System.currentTimeMillis();
    String safeItemsA = Objects.requireNonNullElse(itemsA, "");
    String safeItemsB = Objects.requireNonNullElse(itemsB, "");
    return storage.runAtomic(
        true,
        connection -> {
          try (PreparedStatement statement =
              connection.prepareStatement(UPSERT_ESCROW_MONOTONIC_SQL)) {
            statement.setString(1, tradeId);
            statement.setInt(2, initiatorId);
            statement.setInt(3, partnerId);
            statement.setLong(4, goldA);
            statement.setLong(5, goldB);
            statement.setLong(6, diaA);
            statement.setLong(7, diaB);
            statement.setString(8, safeItemsA);
            statement.setString(9, safeItemsB);
            statement.setString(10, state);
            statement.setLong(11, nowMillis);
            return statement.executeUpdate() > 0;
          }
        });
  }

  private static double[] readSummaryRow(PreparedStatement statement)
      throws java.sql.SQLException {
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
    return new double[] {0.0, 0.0, 1.0, 1.0, 1.0};
  }

  private static void requireStorage(P12WaveStateDao storage) {
    if (storage == null) {
      throw new IllegalArgumentException("storage must not be null");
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

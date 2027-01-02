// 【模块职责】L077 交易托管完整性防线胶囊，阻断自交易、非法角色 ID、对手方劫持与终态静默吞错。
// 【上游入口与下游输出】供红队实弹回归与后续 WaveMarketOrders.upsertTradeEscrow 委托调用，原子写入 p12_trade_escrow。
// 【线程模型与不变量】经 P12WaveStateDao.runAtomic 通道执行；参与双方必须为互异正整数，冲突更新限定同 initiator_id 且仅受影响 1 行视为成功。
// 【安全修改指南】运行 L077_WaveEscrowIntegrityTest 与 WaveMarketOrdersGuardRegression，核验异常语义与合法状态推进。
package org.jfzr.redteam.guards;

import java.sql.PreparedStatement;
import java.util.Objects;
import org.jfzr.data.dao.P12WaveStateDao;

/**
 * Zero-conflict integrity guard capsule for {@code WaveMarketOrders.upsertTradeEscrow} (L077).
 *
 * <p>Closes three persistence integrity defects without modifying stock DAO files:
 *
 * <ul>
 *   <li>Rejects non-positive participant IDs and self-trades ({@code initiatorId <= 0 || partnerId
 *       <= 0 || initiatorId == partnerId}).
 *   <li>Restricts {@code ON CONFLICT(trade_id) DO UPDATE} to the original initiator ({@code AND
 *       p12_trade_escrow.initiator_id = excluded.initiator_id}) so foreign callers cannot hijack
 *       {@code partner_id} or escrow amounts.
 *   <li>Asserts {@code executeUpdate() == 1} and throws {@link IllegalStateException} on 0-row
 *       updates so upstream {@code TradeEscrowBook} does not silently refresh in-memory caches
 *       after a rejected terminal-state or cross-initiator write.
 * </ul>
 */
public final class L077_WaveEscrowIntegrityGuard {
  public static final String UPSERT_ESCROW_STRICT_SQL =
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
          + "AND p12_trade_escrow.initiator_id = excluded.initiator_id";

  private L077_WaveEscrowIntegrityGuard() {}

  /**
   * Validates trade escrow participant invariants: both character IDs must be strictly positive
   * and distinct.
   */
  public static void validateParticipants(int initiatorId, int partnerId) {
    if (initiatorId <= 0 || partnerId <= 0) {
      throw new IllegalArgumentException(
          "initiatorId and partnerId must be positive: initiatorId="
              + initiatorId
              + ", partnerId="
              + partnerId);
    }
    if (initiatorId == partnerId) {
      throw new IllegalArgumentException(
          "self-trade is forbidden: initiatorId and partnerId must be distinct ("
              + initiatorId
              + ")");
    }
  }

  /**
   * Strictly upserts a {@code p12_trade_escrow} row with participant validation, initiator
   * ownership enforcement on conflict, and strict affected-row verification.
   *
   * @throws IllegalArgumentException if storage, tradeId, state, participant IDs, or amounts are
   *     invalid.
   * @throws IllegalStateException if the upsert affects 0 rows (e.g. terminal state protection or
   *     initiator ownership mismatch).
   */
  public static void upsertTradeEscrowStrict(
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
    if (storage == null) {
      throw new IllegalArgumentException("storage must not be null");
    }
    validateTradeEscrow(tradeId, initiatorId, partnerId, state, goldA, goldB, diaA, diaB);
    long nowMillis = System.currentTimeMillis();
    String safeItemsA = Objects.requireNonNullElse(itemsA, "");
    String safeItemsB = Objects.requireNonNullElse(itemsB, "");
    int affected =
        storage.runAtomic(
            true,
            connection -> {
              try (PreparedStatement statement =
                  connection.prepareStatement(UPSERT_ESCROW_STRICT_SQL)) {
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
                return statement.executeUpdate();
              }
            });
    if (affected != 1) {
      throw new IllegalStateException(
          "trade escrow upsert rejected (affected="
              + affected
              + "): tradeId="
              + tradeId
              + ", initiatorId="
              + initiatorId
              + ", state="
              + state);
    }
  }

  private static void validateTradeEscrow(
      String tradeId,
      int initiatorId,
      int partnerId,
      String state,
      long goldA,
      long goldB,
      long diaA,
      long diaB) {
    if (tradeId == null || tradeId.isBlank()) {
      throw new IllegalArgumentException("tradeId must not be blank");
    }
    if (state == null || state.isBlank()) {
      throw new IllegalArgumentException("state must not be blank");
    }
    if (goldA < 0L || goldB < 0L || diaA < 0L || diaB < 0L) {
      throw new IllegalArgumentException("trade escrow amounts must be non-negative");
    }
    validateParticipants(initiatorId, partnerId);
  }
}

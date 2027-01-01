// 【模块职责】提供交易托管严格状态机迁移、锁后资产防篡改与点券订单边界守卫胶囊（L068）。
// 【上游入口与下游输出】供 WaveMarketOrders（L60-L185）1 行接线调用，经 P12WaveStateDao.runAtomic 原子读写 p12_trade_escrow 与 p12_cash_exchange_order。
// 【线程模型与不变量】纯无状态静态守卫；单事务内先校验再条件写入，仅允许 OPEN/PENDING/ESCROW -> LOCKED -> 终态单调推进，锁后禁止回退与篡改，0 行更新必抛 IllegalStateException。
// 【安全修改指南】以 python3 server-source/build.py 编译，运行 L068_WaveEscrowStateFuzzTest 与 WaveMarketOrdersGuardRegression 验证。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao;

/**
 * Zero-conflict state-machine and DAO boundary guard capsule for {@code WaveMarketOrders} (L068).
 */
public final class L068_WaveEscrowStateGuard {
  public static final long MAX_CURRENCY_AMOUNT = Integer.MAX_VALUE;

  public static final Set<String> CASH_EXCHANGE_STATUSES =
      Set.of("LISTED", "PARTIAL", "MATCHED", "SETTLED", "CANCELLED", "EXPIRED");

  public static final Set<String> TRADE_ESCROW_STATES =
      Set.of("PENDING", "OPEN", "ESCROW", "LOCKED", "COMMITTED", "ROLLED_BACK", "CONSERVATION_ERROR");

  public static final Set<String> TERMINAL_ESCROW_STATES =
      Set.of("COMMITTED", "ROLLED_BACK", "CONSERVATION_ERROR");

  private static final Set<String> INITIAL_ESCROW_STATES =
      Set.of("PENDING", "OPEN", "ESCROW", "LOCKED");

  private static final Set<String> UNBOUND_PARTNER_ALLOWED_STATES =
      Set.of("PENDING", "OPEN", "ROLLED_BACK", "CONSERVATION_ERROR");

  private static final Map<String, Set<String>> ALLOWED_TRANSITIONS =
      Map.of(
          "PENDING", Set.of("PENDING", "OPEN", "ESCROW", "LOCKED", "ROLLED_BACK", "CONSERVATION_ERROR"),
          "OPEN", Set.of("OPEN", "ESCROW", "LOCKED", "ROLLED_BACK", "CONSERVATION_ERROR"),
          "ESCROW", Set.of("ESCROW", "LOCKED", "ROLLED_BACK", "CONSERVATION_ERROR"),
          "LOCKED", TERMINAL_ESCROW_STATES,
          "COMMITTED", Set.of(),
          "ROLLED_BACK", Set.of(),
          "CONSERVATION_ERROR", Set.of());

  private static final String SELECT_ESCROW_ROW_SQL =
      "SELECT initiator_id, partner_id, gold_a, gold_b, dia_a, dia_b, items_a, items_b, state "
          + "FROM p12_trade_escrow WHERE trade_id = ?";

  private static final String INSERT_CASH_ORDER_SQL =
      "INSERT INTO p12_cash_exchange_order "
          + "(character_id, gold_amount, exchange_rate, status, updated_at) "
          + "VALUES (?, ?, ?, ?, ?)";

  private static final String UPDATE_CASH_STATUS_SQL =
      "UPDATE p12_cash_exchange_order SET status = ?, updated_at = ? "
          + "WHERE order_id = ? AND character_id = ? AND status IN ('LISTED', 'PARTIAL')";

  private static final String UPSERT_ESCROW_GUARDED_SQL =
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
          + "AND p12_trade_escrow.initiator_id = excluded.initiator_id "
          + "AND (p12_trade_escrow.partner_id = 0 OR p12_trade_escrow.partner_id = excluded.partner_id) "
          + "AND ("
          + "  (p12_trade_escrow.state = 'LOCKED' "
          + "    AND excluded.state IN ('COMMITTED', 'ROLLED_BACK', 'CONSERVATION_ERROR')) "
          + "  OR (p12_trade_escrow.state = 'PENDING' "
          + "    AND excluded.state IN ('PENDING', 'OPEN', 'ESCROW', 'LOCKED', 'ROLLED_BACK', 'CONSERVATION_ERROR')) "
          + "  OR (p12_trade_escrow.state = 'OPEN' "
          + "    AND excluded.state IN ('OPEN', 'ESCROW', 'LOCKED', 'ROLLED_BACK', 'CONSERVATION_ERROR')) "
          + "  OR (p12_trade_escrow.state = 'ESCROW' "
          + "    AND excluded.state IN ('ESCROW', 'LOCKED', 'ROLLED_BACK', 'CONSERVATION_ERROR'))"
          + ")";

  private L068_WaveEscrowStateGuard() {}

  private record EscrowSnapshot(
      int initiatorId,
      int partnerId,
      long goldA,
      long goldB,
      long diaA,
      long diaB,
      String itemsA,
      String itemsB,
      String state) {}

  public static boolean isTransitionAllowed(String currentState, String nextState) {
    if (nextState == null || !TRADE_ESCROW_STATES.contains(nextState)) {
      return false;
    }
    if (currentState == null) {
      return INITIAL_ESCROW_STATES.contains(nextState);
    }
    Set<String> targets = ALLOWED_TRANSITIONS.get(currentState);
    return targets != null && targets.contains(nextState);
  }

  public static void validateCashExchangeOrderInsert(
      int characterId, long goldAmount, float rate, String status) {
    if (characterId <= 0) {
      throw new IllegalArgumentException("characterId must be positive: " + characterId);
    }
    requireAmountInRange(goldAmount, 1L, MAX_CURRENCY_AMOUNT, "goldAmount");
    if (!Float.isFinite(rate) || rate <= 0f) {
      throw new IllegalArgumentException("exchange rate must be finite and positive: " + rate);
    }
    validateCashExchangeStatus(status);
  }

  public static void validateCashExchangeStatus(String status) {
    if (status == null || !CASH_EXCHANGE_STATUSES.contains(status)) {
      throw new IllegalArgumentException("Illegal cash exchange status: " + status);
    }
  }

  public static void validateTradeEscrowState(String state) {
    if (state == null || !TRADE_ESCROW_STATES.contains(state)) {
      throw new IllegalArgumentException("Illegal trade escrow state: " + state);
    }
  }

  public static void validateTradeEscrowInput(
      String tradeId,
      int initiatorId,
      int partnerId,
      long goldA,
      long goldB,
      long diaA,
      long diaB,
      String state) {
    if (tradeId == null || tradeId.isBlank()) {
      throw new IllegalArgumentException("tradeId must not be blank");
    }
    validateTradeEscrowState(state);
    validateParticipants(initiatorId, partnerId, state);
    requireAmountInRange(goldA, 0L, MAX_CURRENCY_AMOUNT, "goldA");
    requireAmountInRange(goldB, 0L, MAX_CURRENCY_AMOUNT, "goldB");
    requireAmountInRange(diaA, 0L, MAX_CURRENCY_AMOUNT, "diaA");
    requireAmountInRange(diaB, 0L, MAX_CURRENCY_AMOUNT, "diaB");
  }

  public static void assertRowsUpdated(int affected, String operation) {
    if (affected <= 0) {
      String label = (operation == null || operation.isBlank()) ? "dao_write" : operation;
      throw new IllegalStateException(
          "Zero rows affected for " + label + " (state conflict or terminal row)");
    }
  }

  public static long insertCashExchangeOrderGuarded(
      P12WaveStateDao storage, int characterId, long goldAmount, float rate, String status) {
    requireStorage(storage);
    validateCashExchangeOrderInsert(characterId, goldAmount, rate, status);
    long nowMillis = System.currentTimeMillis();
    return storage.runAtomic(
        true,
        connection -> {
          try (PreparedStatement statement =
              connection.prepareStatement(INSERT_CASH_ORDER_SQL, Statement.RETURN_GENERATED_KEYS)) {
            statement.setInt(1, characterId);
            statement.setLong(2, goldAmount);
            statement.setFloat(3, rate);
            statement.setString(4, status);
            statement.setLong(5, nowMillis);
            assertRowsUpdated(statement.executeUpdate(), "insertCashExchangeOrder");
            try (ResultSet keys = statement.getGeneratedKeys()) {
              return keys.next() ? keys.getLong(1) : 0L;
            }
          }
        });
  }

  public static boolean updateCashExchangeStatusGuarded(
      P12WaveStateDao storage, long orderId, int characterId, String newStatus) {
    requireStorage(storage);
    if (orderId <= 0L || characterId <= 0) {
      throw new IllegalArgumentException("orderId and characterId must be positive");
    }
    validateCashExchangeStatus(newStatus);
    if ("LISTED".equals(newStatus)) {
      return false;
    }
    long nowMillis = System.currentTimeMillis();
    return storage.runAtomic(
        true,
        connection -> {
          try (PreparedStatement statement = connection.prepareStatement(UPDATE_CASH_STATUS_SQL)) {
            statement.setString(1, newStatus);
            statement.setLong(2, nowMillis);
            statement.setLong(3, orderId);
            statement.setInt(4, characterId);
            return statement.executeUpdate() > 0;
          }
        });
  }

  public static void upsertTradeEscrowGuarded(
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
    validateTradeEscrowInput(tradeId, initiatorId, partnerId, goldA, goldB, diaA, diaB, state);
    String safeItemsA = Objects.requireNonNullElse(itemsA, "");
    String safeItemsB = Objects.requireNonNullElse(itemsB, "");
    EscrowSnapshot next =
        new EscrowSnapshot(
            initiatorId, partnerId, goldA, goldB, diaA, diaB, safeItemsA, safeItemsB, state);
    long nowMillis = System.currentTimeMillis();
    storage.runAtomic(
        true,
        connection -> {
          EscrowSnapshot existing = loadExistingEscrow(connection, tradeId);
          enforceStateAndImmutability(tradeId, existing, next);
          executeGuardedUpsert(connection, tradeId, next, nowMillis);
          return null;
        });
  }

  private static void executeGuardedUpsert(
      Connection connection, String tradeId, EscrowSnapshot next, long nowMillis)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(UPSERT_ESCROW_GUARDED_SQL)) {
      statement.setString(1, tradeId);
      statement.setInt(2, next.initiatorId());
      statement.setInt(3, next.partnerId());
      statement.setLong(4, next.goldA());
      statement.setLong(5, next.goldB());
      statement.setLong(6, next.diaA());
      statement.setLong(7, next.diaB());
      statement.setString(8, next.itemsA());
      statement.setString(9, next.itemsB());
      statement.setString(10, next.state());
      statement.setLong(11, nowMillis);
      assertRowsUpdated(statement.executeUpdate(), "upsertTradeEscrow:" + tradeId);
    }
  }

  private static EscrowSnapshot loadExistingEscrow(Connection connection, String tradeId)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(SELECT_ESCROW_ROW_SQL)) {
      statement.setString(1, tradeId);
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return new EscrowSnapshot(
            rows.getInt(1),
            rows.getInt(2),
            rows.getLong(3),
            rows.getLong(4),
            rows.getLong(5),
            rows.getLong(6),
            Objects.requireNonNullElse(rows.getString(7), ""),
            Objects.requireNonNullElse(rows.getString(8), ""),
            rows.getString(9));
      }
    }
  }

  private static void enforceStateAndImmutability(
      String tradeId, EscrowSnapshot existing, EscrowSnapshot next) {
    String currentState = existing == null ? null : existing.state();
    if (!isTransitionAllowed(currentState, next.state())) {
      throw new IllegalStateException(
          "Illegal trade escrow transition for " + tradeId + ": " + currentState + " -> " + next.state());
    }
    if (existing == null) {
      return;
    }
    if (existing.initiatorId() != next.initiatorId()) {
      throw new IllegalStateException(
          "Cannot mutate initiator_id for " + tradeId + ": " + existing.initiatorId() + " -> " + next.initiatorId());
    }
    if (existing.partnerId() > 0 && existing.partnerId() != next.partnerId()) {
      throw new IllegalStateException(
          "Cannot mutate bound partner_id for " + tradeId + ": " + existing.partnerId() + " -> " + next.partnerId());
    }
    if ("LOCKED".equals(existing.state())) {
      enforceLockedAssetsIntegrity(tradeId, existing, next);
    }
  }

  private static void enforceLockedAssetsIntegrity(
      String tradeId, EscrowSnapshot locked, EscrowSnapshot next) {
    boolean identicalAssets = matchesAssets(locked, next, false);
    boolean swappedAssets = matchesAssets(locked, next, true);
    boolean zeroedAssets = isZeroedAssets(next);
    if ("COMMITTED".equals(next.state()) && !identicalAssets && !swappedAssets) {
      throw new IllegalStateException(
          "LOCKED -> COMMITTED asset tamper detected for " + tradeId);
    }
    if (!"COMMITTED".equals(next.state()) && !identicalAssets && !zeroedAssets) {
      throw new IllegalStateException(
          "LOCKED -> " + next.state() + " asset tamper detected for " + tradeId);
    }
  }

  private static boolean matchesAssets(EscrowSnapshot locked, EscrowSnapshot next, boolean swapped) {
    if (swapped) {
      return next.goldA() == locked.goldB()
          && next.goldB() == locked.goldA()
          && next.diaA() == locked.diaB()
          && next.diaB() == locked.diaA()
          && locked.itemsB().equals(next.itemsA())
          && locked.itemsA().equals(next.itemsB());
    }
    return next.goldA() == locked.goldA()
        && next.goldB() == locked.goldB()
        && next.diaA() == locked.diaA()
        && next.diaB() == locked.diaB()
        && locked.itemsA().equals(next.itemsA())
        && locked.itemsB().equals(next.itemsB());
  }

  private static boolean isZeroedAssets(EscrowSnapshot snapshot) {
    return snapshot.goldA() == 0L
        && snapshot.goldB() == 0L
        && snapshot.diaA() == 0L
        && snapshot.diaB() == 0L
        && snapshot.itemsA().isEmpty()
        && snapshot.itemsB().isEmpty();
  }

  private static void validateParticipants(int initiatorId, int partnerId, String state) {
    if (initiatorId <= 0) {
      throw new IllegalArgumentException("initiatorId must be positive: " + initiatorId);
    }
    if (partnerId < 0) {
      throw new IllegalArgumentException("partnerId must be non-negative: " + partnerId);
    }
    if (partnerId == 0 && !UNBOUND_PARTNER_ALLOWED_STATES.contains(state)) {
      throw new IllegalArgumentException(
          "partnerId must be positive for state " + state + ": partnerId=0");
    }
    if (partnerId > 0 && initiatorId == partnerId) {
      throw new IllegalArgumentException(
          "Self-trade is forbidden: initiatorId == partnerId == " + initiatorId);
    }
  }

  private static void requireAmountInRange(long value, long min, long max, String fieldName) {
    if (value < min || value > max) {
      throw new IllegalArgumentException(
          fieldName + " must be in [" + min + ", " + max + "], actual=" + value);
    }
  }

  private static void requireStorage(P12WaveStateDao storage) {
    if (storage == null) {
      throw new IllegalArgumentException("storage must not be null");
    }
  }
}

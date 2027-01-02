/* 【模块职责】提供未接线扩张包 org.jfzr.expansion.l010 的跨表在线时长读取对齐、高金币零增量放行与重置扣费同步/单调时钟守卫。
 * 【上游入口与下游输出】供 L010PeriodEventLedger、L010DailyTodoStore 与 L010DailyTodoResetService 未来接线时单行委派；只读查表并构造标准 P12 同步 overrides。
 * 【线程模型与不变量】无共享可变实例状态，单调高水位委托 P12EventConfigStore.monotonicNowMillis；严禁建表或修改存量文件，当日在线秒数严格钳制在 [0, 86400]。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整表读取、钱包累加或同步键后运行 build.py 与 org.jfzr.redteam.race.L086_L010ExpansionCompatTest。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.TradeModels;
import org.jfzr.expansion.l010.L010DailyTodoResetService.PaymentUsed;
import org.jfzr.expansion.l010.L010DailyTodoResetService.ResetOutcome;
import org.jfzr.expansion.l010.L010OnTimeSessionGuard;
import org.jfzr.feature.P12EventConfigStore;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12StockSaveBridge.InventorySlotSync;

/**
 * Pre-wiring compatibility guard capsule for {@code org.jfzr.expansion.l010}.
 *
 * <p>Resolves three release-blocking defects without modifying existing files:
 * <ol>
 *   <li>Reads daily-sharded on-time seconds from {@code l010_ontime_daily_state} instead of legacy
 *       {@code p12_event_ontime_state}, with monotonic elapsed clamping into {@code [0, 86400]}.
 *   <li>Short-circuits {@code gain == 0} wallet credits so characters above {@link Integer#MAX_VALUE}
 *       gold are not blocked, and uses overflow-safe 64-bit CAS accumulation for {@code gain > 0}.
 *   <li>Builds post-commit gold/inventory sync overrides for daily-todo reset charges with a
 *       monotonic high-water timestamp.
 * </ol>
 */
public final class L086_L010ExpansionCompatGuard {
  public static final String TABLE_DAILY_ONTIME_STATE = L010OnTimeSessionGuard.TABLE_DAILY_STATE;
  public static final long MAX_DAILY_SECONDS = L010OnTimeSessionGuard.MAX_DAILY_SECONDS;
  public static final String MONOTONIC_TS_OVERRIDE_KEY = "_l086L010ResetMonotonicMs";
  public static final String BUSINESS_DAY_OVERRIDE_KEY = "_l086L010ResetBusinessDayCst";
  public static final String PAYMENT_USED_OVERRIDE_KEY = "_l086L010ResetPaymentUsed";

  private static final long NANOS_PER_SECOND = 1_000_000_000L;
  private static final String SQL_SELECT_DAILY_ONTIME =
      "SELECT status, started_mono_ns, accumulated_seconds "
          + "FROM l010_ontime_daily_state "
          + "WHERE character_id = ? AND event_key = ? AND business_day_cst = ?";

  private L086_L010ExpansionCompatGuard() {}

  /**
   * Reads effective daily on-time seconds from {@code l010_ontime_daily_state} for the given
   * character, event key, and 06:00 CST business day, clamping the result into {@code [0, 86400]}.
   *
   * <p>Strictly read-only: returns {@code 0L} when inputs are invalid, the table or row does not
   * exist, or the row status is {@code REMOVED}/unrecognized. Negative monotonic deltas (clock
   * rollback) contribute {@code 0L}.
   */
  public static long readDailyOnTimeSeconds(
      Connection connection,
      int characterId,
      String eventKey,
      String businessDayCst,
      long nowMonoNs)
      throws SQLException {
    if (connection == null
        || characterId <= 0
        || isBlank(eventKey)
        || isBlank(businessDayCst)) {
      return 0L;
    }
    if (!TradeModels.tableExists(connection, TABLE_DAILY_ONTIME_STATE)) {
      return 0L;
    }
    try (PreparedStatement statement = connection.prepareStatement(SQL_SELECT_DAILY_ONTIME)) {
      statement.setInt(1, characterId);
      statement.setString(2, eventKey);
      statement.setString(3, businessDayCst);
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) {
          return 0L;
        }
        return computeClampedSeconds(
            rows.getString(1), rows.getLong(2), rows.getLong(3), nowMonoNs);
      }
    }
  }

  /**
   * Credits character gold inside an active write transaction with {@code gain == 0} short-circuit.
   *
   * <p>When {@code gain == 0}, returns the character's current gold balance without enforcing an
   * {@link Integer#MAX_VALUE} ceiling or issuing an unnecessary {@code UPDATE}. When
   * {@code gain > 0}, performs overflow-safe 64-bit addition and CAS-updates {@code game_character}.
   */
  public static long creditGoldSafeInTx(Connection connection, long owner, int gain)
      throws SQLException {
    Objects.requireNonNull(connection, "connection");
    if (owner <= 0L) {
      throw new IllegalArgumentException("No selected character");
    }
    if (gain < 0) {
      throw new IllegalArgumentException("Gold gain must be non-negative: " + gain);
    }
    boolean hasDeleteAt = TradeModels.columnExists(connection, "game_character", "delete_at");
    long currentGold = readActiveCharacterGold(connection, owner, hasDeleteAt);
    if (currentGold < 0L) {
      throw new IllegalArgumentException("Corrupted negative wallet balance");
    }
    if (gain == 0) {
      return currentGold;
    }
    long nextGold = addGoldExact(currentGold, gain);
    updateGoldCas(connection, owner, currentGold, nextGold, hasDeleteAt);
    return nextGold;
  }

  /**
   * Advances and returns the process-wide monotonic high-water timestamp in milliseconds to block
   * wall-clock rollbacks on L010 reset/claim/progress paths.
   */
  public static long captureMonotonicResetMillis(long rawNowMillis) {
    return P12EventConfigStore.monotonicNowMillis(rawNowMillis);
  }

  /** Captures a monotonic {@link Instant} from {@code clock} using the high-water clock guard. */
  public static Instant captureMonotonicResetInstant(Clock clock) {
    Objects.requireNonNull(clock, "clock");
    return Instant.ofEpochMilli(captureMonotonicResetMillis(clock.millis()));
  }

  /**
   * Converts removed reset-ticket rows from {@link RewardInventory#remove} into immutable
   * {@link InventorySlotSync} descriptors for post-commit client backpack synchronization.
   */
  public static List<InventorySlotSync> toRemovedInventorySlotSyncs(
      List<RewardInventory.Removed> removedItems) {
    if (removedItems == null || removedItems.isEmpty()) {
      return List.of();
    }
    List<InventorySlotSync> slots = new ArrayList<>(removedItems.size());
    for (RewardInventory.Removed entry : removedItems) {
      if (entry != null && entry.before() != null) {
        slots.add(new InventorySlotSync(entry.before().tab(), entry.before().slot(), 0));
      }
    }
    return List.copyOf(slots);
  }

  /**
   * Builds post-commit sync overrides for a daily-todo reset outcome using {@code clock} backed by
   * the monotonic high-water timestamp.
   */
  public static Map<String, Object> buildResetSyncOverrides(
      ResetOutcome outcome, List<InventorySlotSync> ticketSlots, Clock clock) {
    Objects.requireNonNull(clock, "clock");
    return buildResetSyncOverrides(outcome, ticketSlots, clock.millis());
  }

  /**
   * Builds post-commit sync overrides for a daily-todo reset outcome with explicit raw epoch
   * milliseconds clamped through the monotonic high-water guard.
   */
  public static Map<String, Object> buildResetSyncOverrides(
      ResetOutcome outcome, List<InventorySlotSync> ticketSlots, long rawNowMillis) {
    boolean success = outcome != null && outcome.success();
    PaymentUsed paymentUsed = outcome == null ? PaymentUsed.NONE : outcome.paymentUsed();
    return buildResetSyncOverrides(success, paymentUsed, ticketSlots, rawNowMillis);
  }

  /**
   * Builds post-commit sync overrides for a daily-todo reset debit, populating
   * {@link P12StockSaveBridge#STOCK_GOLD_SYNC_KEY} on gold charges,
   * {@link P12StockSaveBridge#STOCK_INVENTORY_SYNC_KEY} on ticket charges, and the monotonic
   * high-water timestamp + CST business day metadata.
   */
  public static Map<String, Object> buildResetSyncOverrides(
      boolean success,
      PaymentUsed paymentUsed,
      List<InventorySlotSync> ticketSlots,
      long rawNowMillis) {
    long monotonicNowMs = captureMonotonicResetMillis(rawNowMillis);
    String businessDayCst = L010OnTimeSessionGuard.businessDayForMillis(monotonicNowMs);
    PaymentUsed effectivePayment = paymentUsed == null ? PaymentUsed.NONE : paymentUsed;

    Map<String, Object> overrides = new LinkedHashMap<>();
    overrides.put(MONOTONIC_TS_OVERRIDE_KEY, monotonicNowMs);
    overrides.put(BUSINESS_DAY_OVERRIDE_KEY, businessDayCst);
    overrides.put(PAYMENT_USED_OVERRIDE_KEY, effectivePayment.name());
    if (!success) {
      return overrides;
    }
    if (effectivePayment == PaymentUsed.GOLD) {
      overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
    }
    List<InventorySlotSync> safeSlots = copyNonNullSlots(ticketSlots);
    if (effectivePayment == PaymentUsed.TICKET || !safeSlots.isEmpty()) {
      overrides.put(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY, safeSlots);
    }
    return overrides;
  }

  private static long computeClampedSeconds(
      String status, long startedMonoNs, long accumulatedSeconds, long nowMonoNs) {
    if (L010OnTimeSessionGuard.STATUS_PAUSED.equals(status)) {
      return L010OnTimeSessionGuard.clampDailySeconds(accumulatedSeconds, 0L);
    }
    if (!L010OnTimeSessionGuard.STATUS_ACTIVE.equals(status)) {
      return 0L;
    }
    long elapsedSeconds = 0L;
    if (startedMonoNs != 0L) {
      long monoDiffNs = nowMonoNs - startedMonoNs;
      if (monoDiffNs > 0L) {
        elapsedSeconds = Math.min(MAX_DAILY_SECONDS, monoDiffNs / NANOS_PER_SECOND);
      }
    }
    return L010OnTimeSessionGuard.clampDailySeconds(accumulatedSeconds, elapsedSeconds);
  }

  private static long readActiveCharacterGold(
      Connection connection, long owner, boolean hasDeleteAt) throws SQLException {
    String sql =
        hasDeleteAt
            ? "SELECT gold FROM game_character WHERE id = ? AND delete_at IS NULL"
            : "SELECT gold FROM game_character WHERE id = ?";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setLong(1, owner);
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("No active character: " + owner);
        }
        return rows.getLong(1);
      }
    }
  }

  private static long addGoldExact(long currentGold, int gain) {
    try {
      return Math.addExact(currentGold, (long) gain);
    } catch (ArithmeticException overflow) {
      throw new IllegalArgumentException("Wallet arithmetic overflow");
    }
  }

  private static void updateGoldCas(
      Connection connection, long owner, long expectedGold, long nextGold, boolean hasDeleteAt)
      throws SQLException {
    String sql =
        hasDeleteAt
            ? "UPDATE game_character SET gold = ? WHERE id = ? AND delete_at IS NULL AND gold = ?"
            : "UPDATE game_character SET gold = ? WHERE id = ? AND gold = ?";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setLong(1, nextGold);
      statement.setLong(2, owner);
      statement.setLong(3, expectedGold);
      if (statement.executeUpdate() != 1) {
        throw new IllegalArgumentException("Concurrent wallet mutation detected");
      }
    }
  }

  private static List<InventorySlotSync> copyNonNullSlots(List<InventorySlotSync> slots) {
    if (slots == null || slots.isEmpty()) {
      return List.of();
    }
    List<InventorySlotSync> filtered = new ArrayList<>(slots.size());
    for (InventorySlotSync slot : slots) {
      if (slot != null) {
        filtered.add(slot);
      }
    }
    return List.copyOf(filtered);
  }

  private static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }
}

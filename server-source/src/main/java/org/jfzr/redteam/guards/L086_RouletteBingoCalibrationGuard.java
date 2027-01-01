/* 【模块职责】提供对齐 c76e293b7 契约的 L086 V2 严格 fail-closed 校准守卫：轮盘主存档表硬断言与多活动进度键隔离、统一 STOCK_INVENTORY_SYNC_KEY、拼图 0xA5C7 配置键归一化与事务内窗口校验、宾果事务内单调读钟。
 * 【上游入口与下游输出】供 P12AttendanceRouletteService、P12PuzzleEventService 与 P12BingoEventService 集中一行接线调用；复用调用方写事务 Connection，拒绝时统一抛 BusinessRejectionException。
 * 【线程模型与不变量】纯静态无状态工具类；零默认放行回退（无 defaultCompatAllowed）；单调时钟经 P12EventConfigStore.monotonicNowMillis 推进；绝不修改既有表结构或奖励数值表。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更校验条件或键规则后运行 JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py 与 org.jfzr.redteam.race.L086_RouletteBingoCalibrationRaceTest。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongSupplier;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.P12AttendanceRouletteService;
import org.jfzr.feature.P12BingoEventService;
import org.jfzr.feature.P12EventConfigStore;
import org.jfzr.feature.P12PuzzleEventService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12StockSaveBridge.InventorySlotSync;

/**
 * Contract-calibrated V2 fail-closed guard capsule for L086 Roulette, Puzzle ({@code 0xA5C7}), and
 * Bingo services on baseline {@code c76e293b7}.
 */
public final class L086_RouletteBingoCalibrationGuard {
  public static final String CONTINUOUS_ATTEND_KEY_PREFIX = "continuous_attend:";

  private static final String UPSERT_EVENT_PROGRESS_SQL =
      "INSERT INTO p12_event_progress(character_id, event_key, progress_value, updated_at) "
          + "VALUES (?, ?, ?, ?) "
          + "ON CONFLICT(character_id, event_key) DO UPDATE SET "
          + "progress_value = excluded.progress_value, updated_at = excluded.updated_at";

  private static final String SELECT_CHARACTER_EXISTS_SQL =
      "SELECT 1 FROM game_character WHERE id = ? LIMIT 1";

  private static final String SELECT_USABLE_ITEM_SQL =
      "SELECT 1 FROM ItemInfo i "
          + "JOIN inventory_tab_map m ON m.code = i.InventoryTab AND m.code <> 'PENDING' "
          + "WHERE i.Id = ? LIMIT 1";

  /** Immutable monotonic clock snapshot captured once inside an active write transaction. */
  public record TxClockSnapshot(long monotonicNowMillis, Instant instant, LocalDate businessDay) {
    public TxClockSnapshot {
      Objects.requireNonNull(instant, "instant");
      Objects.requireNonNull(businessDay, "businessDay");
    }

    /** Returns ISO-8601 business day string ({@code yyyy-MM-dd}) derived from the snapshot. */
    public String businessDayKey() {
      return businessDay.toString();
    }
  }

  private L086_RouletteBingoCalibrationGuard() {}

  /**
   * Advances and returns the process-level monotonic timestamp inside the active write transaction
   * using {@link System#currentTimeMillis()}.
   */
  public static long captureMonotonicMillisInTx() {
    return captureMonotonicMillisInTx(System::currentTimeMillis);
  }

  /**
   * Advances and returns the process-level monotonic timestamp inside the active write transaction
   * from {@code clock}.
   */
  public static long captureMonotonicMillisInTx(LongSupplier clock) {
    long rawMillis = Objects.requireNonNull(clock, "clock").getAsLong();
    return P12EventConfigStore.monotonicNowMillis(rawMillis);
  }

  /**
   * Captures a single monotonic {@link TxClockSnapshot} inside the active write transaction from
   * {@code clock}, deriving {@link Instant} and CST {@link DailyGrants#businessDay(Instant)} from
   * the same monotonic millisecond value.
   */
  public static TxClockSnapshot captureClockSnapshotInTx(Clock clock) {
    Objects.requireNonNull(clock, "clock");
    long monotonicMillis = captureMonotonicMillisInTx(clock::millis);
    Instant instant = Instant.ofEpochMilli(monotonicMillis);
    LocalDate businessDay = DailyGrants.businessDay(instant);
    return new TxClockSnapshot(monotonicMillis, instant, businessDay);
  }

  /**
   * Strictly fail-closed in-transaction event window check with zero default-allow fallback.
   * Returns {@code false} when {@code p12_event_config} is absent, the key is unregistered,
   * disabled, inverted, or outside {@code [start_at, end_at]}.
   */
  public static boolean isEventActiveStrictInTx(
      Connection connection, String configKey, long monotonicNowMillis) throws SQLException {
    if (connection == null || configKey == null || configKey.isBlank()) {
      return false;
    }
    return P12EventConfigStore.isEventActiveInTx(connection, configKey.trim(), monotonicNowMillis);
  }

  /**
   * Strictly fail-closed in-transaction event window assertion. Always throws {@link
   * BusinessRejectionException} when {@code configKey} is not explicitly active at {@code
   * monotonicNowMillis}.
   */
  public static void requireEventActiveStrictInTx(
      Connection connection, String configKey, long monotonicNowMillis, String rejectMessage)
      throws SQLException {
    if (!isEventActiveStrictInTx(connection, configKey, monotonicNowMillis)) {
      String message =
          (rejectMessage != null && !rejectMessage.isBlank())
              ? rejectMessage
              : "inactive or unregistered event: " + configKey;
      throw new BusinessRejectionException(message);
    }
  }

  /**
   * Hard fail-closed assertion for {@link P12AttendanceRouletteService} stock save schema, target
   * character row, and reward item catalog entry inside the write transaction. Throws {@link
   * BusinessRejectionException} instead of silently downgrading to {@code LEDGER_ONLY} or {@code
   * STOCK_WALLET}.
   */
  public static void requireRouletteStockSchemaInTx(
      Connection connection, int characterId, String itemId) throws SQLException {
    if (!P12StockSaveBridge.isEnabled()) {
      throw new BusinessRejectionException("stock save bridge disabled; refusing LEDGER_ONLY");
    }
    if (connection == null || characterId <= 0) {
      throw new BusinessRejectionException("invalid roulette stock character; refusing LEDGER_ONLY");
    }
    if (!hasStockCharacterTable(connection)) {
      throw new BusinessRejectionException(
          "game_character stock table missing; refusing LEDGER_ONLY");
    }
    if (!characterExistsInTx(connection, characterId)) {
      throw new BusinessRejectionException(
          "stock character missing (" + characterId + "); refusing LEDGER_ONLY");
    }
    if (!hasStockInventorySchema(connection)) {
      throw new BusinessRejectionException(
          "stock inventory schema missing; refusing LEDGER_ONLY");
    }
    if (itemId == null || itemId.isBlank() || !isItemUsableInTx(connection, itemId.trim())) {
      throw new BusinessRejectionException(
          "roulette reward item missing in ItemInfo catalog: " + itemId);
    }
  }

  /**
   * Returns an isolated {@code p12_event_progress.event_key} in the form {@code
   * "continuous_attend:<eventId>"}, normalizing blank input to {@link
   * P12AttendanceRouletteService#DEFAULT_EVENT_ID} so concurrent events never overwrite each other.
   */
  public static String continuousAttendProgressKey(String eventId) {
    String normalized =
        (eventId == null || eventId.isBlank())
            ? P12AttendanceRouletteService.DEFAULT_EVENT_ID
            : eventId.trim();
    return CONTINUOUS_ATTEND_KEY_PREFIX + normalized;
  }

  /**
   * Persists continuous attendance progress into {@code p12_event_progress} under the isolated key
   * {@code continuous_attend:<eventId>}. Returns {@code false} if optional mirror table {@code
   * p12_event_progress} does not exist.
   */
  public static boolean syncContinuousAttendProgressInTx(
      Connection connection, int characterId, String eventId, int continuousDays, long nowMillis)
      throws SQLException {
    if (connection == null || characterId <= 0 || continuousDays < 0) {
      throw new BusinessRejectionException("invalid continuous attendance progress parameters");
    }
    if (!TradeModels.tableExists(connection, "p12_event_progress")) {
      return false;
    }
    String progressKey = continuousAttendProgressKey(eventId);
    try (PreparedStatement statement = connection.prepareStatement(UPSERT_EVENT_PROGRESS_SQL)) {
      statement.setInt(1, characterId);
      statement.setString(2, progressKey);
      statement.setInt(3, continuousDays);
      statement.setLong(4, nowMillis);
      return statement.executeUpdate() == 1;
    }
  }

  /**
   * Applies stock inventory and gold sync markers to {@code overrides} using the unified {@code
   * c76e293b7} contract ({@link P12StockSaveBridge#STOCK_INVENTORY_SYNC_KEY} and {@link
   * P12StockSaveBridge#STOCK_GOLD_SYNC_KEY}), never writing legacy {@code STOCK_ITEMS_SYNC_KEY}.
   */
  public static void applyStockSyncOverrides(
      Map<String, Object> overrides, List<InventorySlotSync> syncedSlots, boolean goldUpdated) {
    if (overrides == null) {
      return;
    }
    if (syncedSlots != null && !syncedSlots.isEmpty()) {
      overrides.put(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY, List.copyOf(syncedSlots));
    }
    if (goldUpdated) {
      overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
    }
  }

  /** Converts {@link FeatureDb.InventoryChange} entries into {@link InventorySlotSync} descriptors. */
  public static List<InventorySlotSync> toInventorySlotSyncs(
      List<FeatureDb.InventoryChange> changes) {
    if (changes == null || changes.isEmpty()) {
      return List.of();
    }
    List<InventorySlotSync> slots = new ArrayList<>(changes.size());
    for (FeatureDb.InventoryChange change : changes) {
      if (change != null && change.item() != null) {
        slots.add(new InventorySlotSync(change.item().tab(), change.item().slot(), change.added()));
      }
    }
    return List.copyOf(slots);
  }

  /**
   * Normalizes a puzzle event ID into the canonical {@code c76e293b7} config key ({@link
   * P12PuzzleEventService#EVENT_CONFIG_KEY_PREFIX} = {@code "puzzle:"} via {@link
   * P12PuzzleEventService#eventConfigKey(String)}). Idempotent if already prefixed; fails closed
   * with {@link BusinessRejectionException} on blank input or empty suffix.
   */
  public static String normalizePuzzleConfigKey(String eventId) {
    if (eventId == null || eventId.isBlank()) {
      throw new BusinessRejectionException("invalid puzzle eventId");
    }
    String trimmed = eventId.trim();
    String prefix = P12PuzzleEventService.EVENT_CONFIG_KEY_PREFIX;
    if (trimmed.startsWith(prefix)) {
      String suffix = trimmed.substring(prefix.length()).trim();
      if (suffix.isEmpty()) {
        throw new BusinessRejectionException("empty puzzle eventId suffix");
      }
      return P12PuzzleEventService.eventConfigKey(suffix);
    }
    return P12PuzzleEventService.eventConfigKey(trimmed);
  }

  /**
   * Re-samples the monotonic clock inside the active write transaction and strictly verifies the
   * normalized puzzle config window for {@code 0xA5C7} ({@code RequestActivePuzzleAttendanceEvent})
   * with zero default-allow fallback.
   */
  public static TxClockSnapshot requirePuzzleAttendanceActiveInTx(
      Connection connection, String eventId, Clock clock) throws SQLException {
    String configKey = normalizePuzzleConfigKey(eventId);
    TxClockSnapshot snapshot = captureClockSnapshotInTx(clock);
    requireEventActiveStrictInTx(
        connection,
        configKey,
        snapshot.monotonicNowMillis(),
        "inactive puzzle attendance event: " + eventId);
    return snapshot;
  }

  /**
   * Re-samples the monotonic clock inside the active write transaction and strictly verifies the
   * {@code bingo:<eventId>} event window for {@link P12BingoEventService} write routes, eliminating
   * pre-transaction timestamp TOCTOU across event expiry boundaries.
   */
  public static long requireBingoEventActiveInTx(
      Connection connection, String eventId, LongSupplier clock) throws SQLException {
    if (eventId == null || eventId.isBlank() || !eventId.equals(eventId.strip())) {
      throw new BusinessRejectionException("invalid bingo eventId");
    }
    long txNowMillis = captureMonotonicMillisInTx(clock);
    String configKey = P12BingoEventService.eventConfigKey(eventId);
    requireEventActiveStrictInTx(
        connection,
        configKey,
        txNowMillis,
        "inactive or expired bingo event: " + eventId);
    return txNowMillis;
  }

  private static boolean hasStockCharacterTable(Connection connection) throws SQLException {
    return TradeModels.tableExists(connection, "game_character")
        && TradeModels.columnExists(connection, "game_character", "gold");
  }

  private static boolean hasStockInventorySchema(Connection connection) throws SQLException {
    return TradeModels.tableExists(connection, "character_inventory")
        && TradeModels.tableExists(connection, "character_inventory_expansion")
        && TradeModels.tableExists(connection, "InventoryExtendLevelInfo")
        && TradeModels.tableExists(connection, "ItemInfo")
        && TradeModels.tableExists(connection, "inventory_tab_map");
  }

  private static boolean characterExistsInTx(Connection connection, int characterId)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(SELECT_CHARACTER_EXISTS_SQL)) {
      statement.setInt(1, characterId);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static boolean isItemUsableInTx(Connection connection, String itemId) throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(SELECT_USABLE_ITEM_SQL)) {
      statement.setString(1, itemId);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next();
      }
    }
  }
}

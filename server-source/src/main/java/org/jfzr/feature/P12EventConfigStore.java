/* 【模块职责】管理 p12_event_config 活动时间窗口配置与 p12_lucky_draw_* 幸运抽扣费/奖池配置，并提供只读判定。
 * 【上游入口与下游输出】供 P12EventSessionService 与 P12ConfiguredEventService 只读判定与加载；管理入口通过 runAtomic 写入。
 * 【线程模型与不变量】只读查询严禁建表或写入任何计数器；未配置窗口或无有效正向扣费/奖池配置时一律 fail-closed。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更时间窗口或幸运抽配置后运行 P12ConfiguredEventServiceRegression 与 P12SessionPrefsAndMiscEventRegression。
 */

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeModels;

/** Configurable event window and lucky-draw store backed by {@code p12_event_config} and {@code p12_lucky_draw_*}. */
public final class P12EventConfigStore {
  public static final String EVENT_KEY_FATIGUE = "fatigue_event";
  private static final AtomicLong HIGH_WATER_MILLIS = new AtomicLong(0L);

  public record LuckyDrawPoolEntry(int slotIndex, String itemId, int quantity, long gold, int weight) {}

  public record LuckyDrawConfig(
      String eventKey,
      String costItemId,
      int costItemQty,
      long costGold,
      List<LuckyDrawPoolEntry> pool) {
    public long totalWeight() {
      long total = 0L;
      for (LuckyDrawPoolEntry entry : pool) {
        total = Math.addExact(total, (long) entry.weight());
      }
      return total;
    }

    public LuckyDrawPoolEntry pickWeighted(long roll) {
      long cursor = roll;
      for (LuckyDrawPoolEntry entry : pool) {
        if (cursor < entry.weight()) {
          return entry;
        }
        cursor -= entry.weight();
      }
      return pool.getLast();
    }
  }

  private static final String CREATE_TABLE_SQL =
      "CREATE TABLE IF NOT EXISTS p12_event_config ("
          + "event_key TEXT PRIMARY KEY,"
          + "enabled INTEGER NOT NULL DEFAULT 0,"
          + "start_at INTEGER NOT NULL DEFAULT 0,"
          + "end_at INTEGER NOT NULL DEFAULT 0,"
          + "updated_at INTEGER NOT NULL DEFAULT 0)";

  private static final String CREATE_LUCKY_DRAW_CONFIG_SQL =
      "CREATE TABLE IF NOT EXISTS p12_lucky_draw_config ("
          + "event_key TEXT PRIMARY KEY,"
          + "cost_item_id TEXT NOT NULL DEFAULT '',"
          + "cost_item_qty INTEGER NOT NULL DEFAULT 0 CHECK(cost_item_qty >= 0),"
          + "cost_gold INTEGER NOT NULL DEFAULT 0 CHECK(cost_gold >= 0),"
          + "updated_at INTEGER NOT NULL DEFAULT 0)";

  private static final String CREATE_LUCKY_DRAW_POOL_SQL =
      "CREATE TABLE IF NOT EXISTS p12_lucky_draw_pool ("
          + "event_key TEXT NOT NULL,"
          + "slot_index INTEGER NOT NULL CHECK(slot_index >= 0),"
          + "item_id TEXT NOT NULL,"
          + "quantity INTEGER NOT NULL CHECK(quantity > 0),"
          + "gold INTEGER NOT NULL DEFAULT 0 CHECK(gold >= 0),"
          + "weight INTEGER NOT NULL CHECK(weight > 0),"
          + "PRIMARY KEY(event_key, slot_index)) WITHOUT ROWID";

  private static final String UPSERT_SQL =
      "INSERT INTO p12_event_config (event_key, enabled, start_at, end_at, updated_at) "
          + "VALUES (?, ?, ?, ?, ?) "
          + "ON CONFLICT(event_key) DO UPDATE SET "
          + "enabled = excluded.enabled, start_at = excluded.start_at, "
          + "end_at = excluded.end_at, updated_at = excluded.updated_at";

  private static final String UPSERT_LUCKY_DRAW_CONFIG_SQL =
      "INSERT INTO p12_lucky_draw_config (event_key, cost_item_id, cost_item_qty, cost_gold, updated_at) "
          + "VALUES (?, ?, ?, ?, ?) "
          + "ON CONFLICT(event_key) DO UPDATE SET "
          + "cost_item_id = excluded.cost_item_id, cost_item_qty = excluded.cost_item_qty, "
          + "cost_gold = excluded.cost_gold, updated_at = excluded.updated_at";

  private static final String INSERT_LUCKY_DRAW_POOL_SQL =
      "INSERT INTO p12_lucky_draw_pool (event_key, slot_index, item_id, quantity, gold, weight) "
          + "VALUES (?, ?, ?, ?, ?, ?)";

  private static final String SELECT_SQL =
      "SELECT enabled, start_at, end_at FROM p12_event_config WHERE event_key = ?";

  private static final String SELECT_LUCKY_DRAW_CONFIG_SQL =
      "SELECT cost_item_id, cost_item_qty, cost_gold FROM p12_lucky_draw_config WHERE event_key = ?";

  private static final String SELECT_LUCKY_DRAW_POOL_SQL =
      "SELECT slot_index, item_id, quantity, gold, weight FROM p12_lucky_draw_pool "
          + "WHERE event_key = ? ORDER BY slot_index ASC";

  private P12EventConfigStore() {}

  /** Advances and returns the process-level monotonic high-water timestamp to prevent rollback. */
  public static long monotonicNowMillis(long rawNowMillis) {
    return HIGH_WATER_MILLIS.accumulateAndGet(rawNowMillis, Math::max);
  }

  static void resetHighWaterForTesting() {
    HIGH_WATER_MILLIS.set(0L);
  }

  /** Writes or updates an event window configuration atomically. */
  public static void configureWindow(
      P12WaveStateDao stateDao,
      String eventKey,
      boolean enabled,
      long startAtMillis,
      long endAtMillis) {
    if (stateDao == null || eventKey == null || eventKey.isBlank()) {
      throw new IllegalArgumentException("Event key and DAO are required");
    }
    if (startAtMillis > 0L && endAtMillis > 0L && startAtMillis > endAtMillis) {
      throw new IllegalArgumentException("invalid inverted event window");
    }
    long nowMillis = System.currentTimeMillis();
    stateDao.runAtomic(
        true,
        connection -> {
          ensureTable(connection);
          try (PreparedStatement statement = connection.prepareStatement(UPSERT_SQL)) {
            statement.setString(1, eventKey);
            statement.setInt(2, enabled ? 1 : 0);
            statement.setLong(3, startAtMillis);
            statement.setLong(4, endAtMillis);
            statement.setLong(5, nowMillis);
            statement.executeUpdate();
          }
          return true;
        });
  }

  /** Strictly read-only check for whether the named event is currently active. */
  public static boolean isEventActive(P12WaveStateDao stateDao, String eventKey) {
    return isEventActive(stateDao, eventKey, monotonicNowMillis(System.currentTimeMillis()));
  }

  /** Strictly read-only check for whether the named event is active at {@code nowMillis}. */
  public static boolean isEventActive(P12WaveStateDao stateDao, String eventKey, long nowMillis) {
    if (stateDao == null || stateDao.database() == null || eventKey == null || eventKey.isBlank()) {
      return false;
    }
    try (Connection connection = stateDao.database().open()) {
      return isEventActiveInTx(connection, eventKey, nowMillis);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read p12_event_config for " + eventKey, failure);
    }
  }

  /**
   * Strictly read-only in-transaction check for whether the named event is active at
   * {@code nowMillis}. Never creates {@code p12_event_config}.
   */
  public static boolean isEventActiveInTx(
      Connection connection, String eventKey, long nowMillis) throws SQLException {
    if (connection == null || eventKey == null || eventKey.isBlank()) {
      return false;
    }
    if (!TradeModels.tableExists(connection, "p12_event_config")) {
      return false;
    }
    return readActiveFlag(connection, eventKey, nowMillis);
  }

  /** Atomically writes positive-cost rule and weighted reward pool for a lucky-draw event. */
  public static void configureLuckyDraw(
      P12WaveStateDao stateDao,
      String eventKey,
      String costItemId,
      int costItemQty,
      long costGold,
      List<LuckyDrawPoolEntry> pool) {
    if (stateDao == null || eventKey == null || eventKey.isBlank()) {
      throw new IllegalArgumentException("Event key and DAO are required");
    }
    String normalizedItem = normalizeCostItem(costItemId);
    if (!isValidCostRule(normalizedItem, costItemQty, costGold)) {
      throw new IllegalArgumentException("lucky draw requires positive item or gold cost");
    }
    List<LuckyDrawPoolEntry> validatedPool = validateLuckyDrawPool(pool);
    long nowMillis = System.currentTimeMillis();
    stateDao.runAtomic(
        true,
        connection -> {
          writeLuckyDrawConfigInTx(
              connection, eventKey, normalizedItem, costItemQty, costGold, validatedPool, nowMillis);
          return Boolean.TRUE;
        });
  }

  /** Strictly read-only check for whether a valid lucky-draw cost and pool config exists. */
  public static boolean hasValidLuckyDrawConfig(P12WaveStateDao stateDao, String eventKey) {
    if (stateDao == null || stateDao.database() == null || eventKey == null || eventKey.isBlank()) {
      return false;
    }
    try (Connection connection = stateDao.database().open()) {
      return loadLuckyDrawConfigInTx(connection, eventKey) != null;
    } catch (SQLException failure) {
      throw new IllegalStateException(
          "Failed to read p12_lucky_draw_config for " + eventKey, failure);
    }
  }

  /**
   * Strictly read-only in-transaction loader for lucky-draw cost and pool configuration.
   * Returns {@code null} (fail-closed) when tables, positive cost rule, or valid pool are absent.
   */
  public static LuckyDrawConfig loadLuckyDrawConfigInTx(Connection connection, String eventKey)
      throws SQLException {
    if (connection == null || eventKey == null || eventKey.isBlank()) {
      return null;
    }
    if (!TradeModels.tableExists(connection, "p12_lucky_draw_config")
        || !TradeModels.tableExists(connection, "p12_lucky_draw_pool")) {
      return null;
    }
    LuckyDrawConfig header = readLuckyDrawConfigHeader(connection, eventKey);
    if (header == null) {
      return null;
    }
    List<LuckyDrawPoolEntry> pool = readLuckyDrawPoolRows(connection, eventKey);
    if (pool.isEmpty()) {
      return null;
    }
    return new LuckyDrawConfig(
        header.eventKey(), header.costItemId(), header.costItemQty(), header.costGold(), pool);
  }

  private static void ensureTable(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(CREATE_TABLE_SQL);
    }
  }

  private static void writeLuckyDrawConfigInTx(
      Connection connection,
      String eventKey,
      String costItemId,
      int costItemQty,
      long costGold,
      List<LuckyDrawPoolEntry> pool,
      long nowMillis)
      throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(CREATE_LUCKY_DRAW_CONFIG_SQL);
      statement.execute(CREATE_LUCKY_DRAW_POOL_SQL);
    }
    try (PreparedStatement upsert = connection.prepareStatement(UPSERT_LUCKY_DRAW_CONFIG_SQL)) {
      upsert.setString(1, eventKey);
      upsert.setString(2, costItemId);
      upsert.setInt(3, costItemQty);
      upsert.setLong(4, costGold);
      upsert.setLong(5, nowMillis);
      upsert.executeUpdate();
    }
    try (PreparedStatement delete =
        connection.prepareStatement("DELETE FROM p12_lucky_draw_pool WHERE event_key = ?")) {
      delete.setString(1, eventKey);
      delete.executeUpdate();
    }
    try (PreparedStatement insert = connection.prepareStatement(INSERT_LUCKY_DRAW_POOL_SQL)) {
      for (LuckyDrawPoolEntry entry : pool) {
        insert.setString(1, eventKey);
        insert.setInt(2, entry.slotIndex());
        insert.setString(3, entry.itemId());
        insert.setInt(4, entry.quantity());
        insert.setLong(5, entry.gold());
        insert.setInt(6, entry.weight());
        insert.addBatch();
      }
      insert.executeBatch();
    }
  }

  private static LuckyDrawConfig readLuckyDrawConfigHeader(Connection connection, String eventKey)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(SELECT_LUCKY_DRAW_CONFIG_SQL)) {
      statement.setString(1, eventKey);
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        String costItem = normalizeCostItem(rows.getString(1));
        int costQty = rows.getInt(2);
        long costGold = rows.getLong(3);
        if (!isValidCostRule(costItem, costQty, costGold)) {
          return null;
        }
        return new LuckyDrawConfig(eventKey, costItem, costQty, costGold, List.of());
      }
    }
  }

  private static List<LuckyDrawPoolEntry> readLuckyDrawPoolRows(
      Connection connection, String eventKey) throws SQLException {
    List<LuckyDrawPoolEntry> entries = new ArrayList<>();
    long totalWeight = 0L;
    try (PreparedStatement statement = connection.prepareStatement(SELECT_LUCKY_DRAW_POOL_SQL)) {
      statement.setString(1, eventKey);
      try (ResultSet rows = statement.executeQuery()) {
        while (rows.next()) {
          LuckyDrawPoolEntry entry = parsePoolRow(rows);
          if (entry == null) {
            return List.of();
          }
          totalWeight = safeAddWeight(totalWeight, entry.weight());
          if (totalWeight <= 0L) {
            return List.of();
          }
          entries.add(entry);
        }
      }
    }
    return List.copyOf(entries);
  }

  private static LuckyDrawPoolEntry parsePoolRow(ResultSet rows) throws SQLException {
    int slotIndex = rows.getInt(1);
    String itemId = rows.getString(2);
    int quantity = rows.getInt(3);
    long gold = rows.getLong(4);
    int weight = rows.getInt(5);
    if (slotIndex < 0 || itemId == null || itemId.isBlank() || quantity <= 0 || gold < 0L || weight <= 0) {
      return null;
    }
    return new LuckyDrawPoolEntry(slotIndex, itemId.trim(), quantity, gold, weight);
  }

  private static String normalizeCostItem(String costItemId) {
    return costItemId == null ? "" : costItemId.trim();
  }

  private static boolean isValidCostRule(String costItemId, int costItemQty, long costGold) {
    if (costItemQty < 0 || costGold < 0L) {
      return false;
    }
    boolean hasItem = !costItemId.isEmpty();
    if (hasItem != (costItemQty > 0)) {
      return false;
    }
    return hasItem || costGold > 0L;
  }

  private static List<LuckyDrawPoolEntry> validateLuckyDrawPool(List<LuckyDrawPoolEntry> pool) {
    if (pool == null || pool.isEmpty()) {
      throw new IllegalArgumentException("lucky draw pool must not be empty");
    }
    Set<Integer> seenSlots = new HashSet<>(pool.size());
    List<LuckyDrawPoolEntry> cleaned = new ArrayList<>(pool.size());
    long totalWeight = 0L;
    for (LuckyDrawPoolEntry entry : pool) {
      if (entry == null
          || entry.slotIndex() < 0
          || entry.itemId() == null
          || entry.itemId().isBlank()
          || entry.quantity() <= 0
          || entry.gold() < 0L
          || entry.weight() <= 0) {
        throw new IllegalArgumentException("invalid lucky draw pool entry");
      }
      if (!seenSlots.add(entry.slotIndex())) {
        throw new IllegalArgumentException("duplicate lucky draw slot_index: " + entry.slotIndex());
      }
      totalWeight = Math.addExact(totalWeight, (long) entry.weight());
      cleaned.add(
          new LuckyDrawPoolEntry(
              entry.slotIndex(),
              entry.itemId().trim(),
              entry.quantity(),
              entry.gold(),
              entry.weight()));
    }
    return List.copyOf(cleaned);
  }

  private static long safeAddWeight(long current, int weight) {
    try {
      return Math.addExact(current, (long) weight);
    } catch (ArithmeticException overflow) {
      return -1L;
    }
  }

  private static boolean readActiveFlag(Connection connection, String eventKey, long nowMillis)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(SELECT_SQL)) {
      statement.setString(1, eventKey);
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) {
          return false;
        }
        boolean enabled = rows.getInt(1) != 0;
        long startAt = rows.getLong(2);
        long endAt = rows.getLong(3);
        return enabled && withinWindow(startAt, endAt, nowMillis);
      }
    }
  }

  private static boolean withinWindow(long startAt, long endAt, long nowMillis) {
    if (startAt > 0L && endAt > 0L && startAt > endAt) {
      return false;
    }
    boolean afterStart = startAt <= 0L || nowMillis >= startAt;
    boolean beforeEnd = endAt <= 0L || nowMillis <= endAt;
    return afterStart && beforeEnd;
  }
}

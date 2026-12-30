/* 【模块职责】管理 p12_event_config 活动时间窗口配置，并为 0x0F7C 等查询提供只读开关判定。
 * 【上游入口与下游输出】供 P12EventSessionService 只读判定疲劳活动开关；管理入口通过 runAtomic 写入窗口。
 * 【线程模型与不变量】isEventActive 严禁建表或写入任何计数器；未配置活动时默认返回 false。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更时间窗口边界或默认状态后运行 P12SessionPrefsAndMiscEventRegression。
 */

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeModels;

/** Configurable event window store backed by {@code p12_event_config}. */
public final class P12EventConfigStore {
  public static final String EVENT_KEY_FATIGUE = "fatigue_event";
  private static final AtomicLong HIGH_WATER_MILLIS = new AtomicLong(0L);

  private static final String CREATE_TABLE_SQL =
      "CREATE TABLE IF NOT EXISTS p12_event_config ("
          + "event_key TEXT PRIMARY KEY,"
          + "enabled INTEGER NOT NULL DEFAULT 0,"
          + "start_at INTEGER NOT NULL DEFAULT 0,"
          + "end_at INTEGER NOT NULL DEFAULT 0,"
          + "updated_at INTEGER NOT NULL DEFAULT 0)";

  private static final String UPSERT_SQL =
      "INSERT INTO p12_event_config (event_key, enabled, start_at, end_at, updated_at) "
          + "VALUES (?, ?, ?, ?, ?) "
          + "ON CONFLICT(event_key) DO UPDATE SET "
          + "enabled = excluded.enabled, start_at = excluded.start_at, "
          + "end_at = excluded.end_at, updated_at = excluded.updated_at";

  private static final String SELECT_SQL =
      "SELECT enabled, start_at, end_at FROM p12_event_config WHERE event_key = ?";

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

  private static void ensureTable(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(CREATE_TABLE_SQL);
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

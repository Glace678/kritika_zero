/* 【模块职责】提供签到进度键按 eventId 隔离的防线胶囊，并封装先校验活动有效再建表的安全调用契约。
 * 【上游入口与下游输出】供 P12AttendanceRouletteService 接线调用，输出 p12_event_progress 隔离键与幂等建表前置门禁。
 * 【线程模型与不变量】纯函数与只读配置校验无内部可变状态；DEFAULT 保持 continuous_attend 兼容，活动未开启严禁执行 DDL。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更键规则或建表门禁后运行 org.jfzr.redteam.race.L083_AttendanceProgressKeyTest。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Objects;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12AttendanceRouletteService;
import org.jfzr.feature.P12EventConfigStore;

/**
 * L083 zero-conflict guard capsule isolating {@code p12_event_progress} keys per attendance
 * {@code eventId} and enforcing active-window validation before schema DDL.
 */
public final class L083_AttendanceProgressKeyGuard {
  public static final String BASE_PROGRESS_KEY = "continuous_attend";
  public static final String PROGRESS_KEY_PREFIX = BASE_PROGRESS_KEY + ":";

  private static final String TABLE_EVENT_PROGRESS = "p12_event_progress";
  private static final String UPSERT_PROGRESS_SQL =
      "INSERT INTO p12_event_progress(character_id,event_key,progress_value,updated_at) "
          + "VALUES(?,?,?,?) "
          + "ON CONFLICT(character_id,event_key) DO UPDATE SET "
          + "progress_value=excluded.progress_value,updated_at=excluded.updated_at";

  private L083_AttendanceProgressKeyGuard() {}

  /** Normalizes null or blank {@code eventId} to {@link P12AttendanceRouletteService#DEFAULT_EVENT_ID}. */
  public static String normalizeEventId(String eventId) {
    if (eventId == null || eventId.isBlank()) {
      return P12AttendanceRouletteService.DEFAULT_EVENT_ID;
    }
    return eventId.trim();
  }

  /**
   * Maps an attendance {@code eventId} to its isolated {@code p12_event_progress.event_key}.
   *
   * <p>The default roulette event ({@code DEFAULT}, null, or blank) retains the legacy
   * {@code 'continuous_attend'} key for 100% backward compatibility. Non-default events such as
   * {@code REGULAR_ATTENDANCE} are isolated under {@code 'continuous_attend:<normalizedEventId>'}.
   */
  public static String progressKeyForEvent(String eventId) {
    String normalized = normalizeEventId(eventId);
    if (P12AttendanceRouletteService.DEFAULT_EVENT_ID.equals(normalized)) {
      return BASE_PROGRESS_KEY;
    }
    return PROGRESS_KEY_PREFIX + normalized;
  }

  /**
   * Enforces the "validate active event window before DDL" contract using current wall-clock time.
   * Rejects with {@link BusinessRejectionException} and executes zero DDL when the event is inactive.
   */
  public static void ensureSchemaOnlyWhenActive(P12WaveStateDao dao, String eventId) {
    ensureSchemaOnlyWhenActive(dao, eventId, System.currentTimeMillis());
  }

  /**
   * Enforces the "validate active event window before DDL" contract at {@code nowMillis}.
   * Rejects with {@link BusinessRejectionException} and executes zero DDL when the event is inactive.
   */
  public static void ensureSchemaOnlyWhenActive(
      P12WaveStateDao dao, String eventId, long nowMillis) {
    Objects.requireNonNull(dao, "stateDao");
    String normalized = normalizeEventId(eventId);
    String eventKey = P12AttendanceRouletteService.eventKey(normalized);
    if (!P12EventConfigStore.isEventActive(dao, eventKey, nowMillis)) {
      throw new BusinessRejectionException("attendance roulette event is not active");
    }
    P12AttendanceRouletteService.ensureSchema(dao);
  }

  /**
   * Synchronizes {@code p12_event_progress} inside an active transaction using the event-isolated
   * progress key. Returns {@code false} if {@code p12_event_progress} does not exist.
   */
  public static boolean syncEventProgressInTx(
      Connection connection,
      int characterId,
      String eventId,
      int continuousDays,
      long nowMillis)
      throws SQLException {
    Objects.requireNonNull(connection, "connection");
    if (!TradeModels.tableExists(connection, TABLE_EVENT_PROGRESS)) {
      return false;
    }
    String progressKey = progressKeyForEvent(eventId);
    try (PreparedStatement sync = connection.prepareStatement(UPSERT_PROGRESS_SQL)) {
      sync.setInt(1, characterId);
      sync.setString(2, progressKey);
      sync.setInt(3, continuousDays);
      sync.setLong(4, nowMillis);
      sync.executeUpdate();
    }
    return true;
  }
}

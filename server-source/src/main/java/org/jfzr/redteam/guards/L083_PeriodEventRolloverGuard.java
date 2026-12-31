/* 【模块职责】提供周期/在线活动写事务内窗口复核与 06:00 CST 跨日在线时长归零防线胶囊。
 * 【上游入口与下游输出】供 P12OnTimeAndPeriodEventService 写事务调用；复用 P12EventConfigStore 与 DailyGrants 读写 p12_event_ontime_state。
 * 【线程模型与不变量】完全无状态静态方法，须在 BEGIN IMMEDIATE / runAtomic 写事务内调用；跨日必清零，关窗必抛 BusinessRejectionException。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 build.py、L083_PeriodEventRolloverTest 与 P12LoopC11EventRegression。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.P12EventConfigStore;

/**
 * Zero-conflict stateless guard capsule for {@code P12OnTimeAndPeriodEventService}.
 *
 * <p>Provides two in-transaction guards:
 *
 * <ol>
 *   <li>Re-verifies the event window inside the active write transaction via {@link
 *       P12EventConfigStore#isEventActiveInTx} to eliminate TOCTOU window-close bypasses.
 *   <li>Maintains and resolves 06:00 CST business-day-scoped online seconds on {@code
 *       p12_event_ontime_state}, resetting stale prior-day accumulation and smoothly migrating
 *       legacy tables that predate the {@code business_day_cst} column.
 * </ol>
 */
public final class L083_PeriodEventRolloverGuard {
  private static final String TABLE_ONTIME = "p12_event_ontime_state";
  private static final String COL_BUSINESS_DAY = "business_day_cst";
  private static final String ADD_COLUMN_SQL =
      "ALTER TABLE p12_event_ontime_state ADD COLUMN business_day_cst TEXT NOT NULL DEFAULT ''";
  private static final String SELECT_STATE_SQL =
      "SELECT status, started_at_ms, accumulated_seconds, updated_at, business_day_cst "
          + "FROM p12_event_ontime_state WHERE character_id = ? AND event_key = ?";
  private static final String RESET_ROLLOVER_SQL =
      "UPDATE p12_event_ontime_state "
          + "SET status = ?, started_at_ms = 0, accumulated_seconds = 0, "
          + "business_day_cst = ?, updated_at = ? "
          + "WHERE character_id = ? AND event_key = ?";
  private static final String BACKFILL_DAY_SQL =
      "UPDATE p12_event_ontime_state SET business_day_cst = ? "
          + "WHERE character_id = ? AND event_key = ?";

  private record StateSnapshot(
      String status,
      long startedAtMs,
      long accumulatedSeconds,
      long updatedAt,
      String businessDayCst) {}

  private L083_PeriodEventRolloverGuard() {}

  /**
   * Re-verifies that {@code eventKey} is active at {@code nowMillis} inside the caller's write
   * transaction. Throws {@link BusinessRejectionException} to roll back the transaction if closed.
   */
  public static void requireEventActiveInTx(Connection conn, String eventKey, long nowMillis)
      throws SQLException {
    if (!P12EventConfigStore.isEventActiveInTx(conn, eventKey, nowMillis)) {
      throw new BusinessRejectionException("event window closed in tx: " + eventKey);
    }
  }

  /**
   * Resolves effective online seconds for {@code (characterId, eventKey)} scoped to the 06:00 CST
   * business day of {@code nowMillis}. Smoothly migrates legacy {@code p12_event_ontime_state}
   * tables lacking {@code business_day_cst}, and zeroes stale prior-day state on rollover.
   */
  public static long resolveDailyOnlineSecondsInTx(
      Connection conn, int characterId, String eventKey, long nowMillis) throws SQLException {
    if (conn == null || characterId <= 0 || eventKey == null || eventKey.isBlank()) {
      return 0L;
    }
    if (!TradeModels.tableExists(conn, TABLE_ONTIME)) {
      return 0L;
    }
    ensureBusinessDayColumn(conn);
    StateSnapshot row = selectSnapshot(conn, characterId, eventKey);
    if (row == null) {
      return 0L;
    }
    String currentDay = DailyGrants.businessDay(Instant.ofEpochMilli(nowMillis)).toString();
    String storedDay = resolveStoredBusinessDay(row);
    if (!currentDay.equals(storedDay)) {
      resetRolledOverRow(conn, characterId, eventKey, row.status(), currentDay, nowMillis);
      return 0L;
    }
    if (row.businessDayCst() == null || row.businessDayCst().isBlank()) {
      backfillBusinessDay(conn, characterId, eventKey, currentDay);
    }
    return computeSameDaySeconds(row, nowMillis);
  }

  private static void ensureBusinessDayColumn(Connection conn) throws SQLException {
    if (TradeModels.columnExists(conn, TABLE_ONTIME, COL_BUSINESS_DAY)) {
      return;
    }
    try (Statement stmt = conn.createStatement()) {
      stmt.execute(ADD_COLUMN_SQL);
    }
  }

  private static StateSnapshot selectSnapshot(Connection conn, int characterId, String eventKey)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(SELECT_STATE_SQL)) {
      ps.setInt(1, characterId);
      ps.setString(2, eventKey);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new StateSnapshot(
            rs.getString(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getString(5));
      }
    }
  }

  private static String resolveStoredBusinessDay(StateSnapshot row) {
    if (row.businessDayCst() != null && !row.businessDayCst().isBlank()) {
      return row.businessDayCst();
    }
    long referenceMs = row.updatedAt() > 0L ? row.updatedAt() : row.startedAtMs();
    if (referenceMs <= 0L) {
      return "";
    }
    return DailyGrants.businessDay(Instant.ofEpochMilli(referenceMs)).toString();
  }

  private static void resetRolledOverRow(
      Connection conn,
      int characterId,
      String eventKey,
      String previousStatus,
      String currentDay,
      long nowMillis)
      throws SQLException {
    String nextStatus = "REMOVED".equals(previousStatus) ? "REMOVED" : "PAUSED";
    try (PreparedStatement ps = conn.prepareStatement(RESET_ROLLOVER_SQL)) {
      ps.setString(1, nextStatus);
      ps.setString(2, currentDay);
      ps.setLong(3, nowMillis);
      ps.setInt(4, characterId);
      ps.setString(5, eventKey);
      ps.executeUpdate();
    }
  }

  private static void backfillBusinessDay(
      Connection conn, int characterId, String eventKey, String currentDay) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(BACKFILL_DAY_SQL)) {
      ps.setString(1, currentDay);
      ps.setInt(2, characterId);
      ps.setString(3, eventKey);
      ps.executeUpdate();
    }
  }

  private static long computeSameDaySeconds(StateSnapshot row, long nowMillis) {
    long elapsed = 0L;
    if ("ACTIVE".equals(row.status()) && row.startedAtMs() > 0L) {
      elapsed = Math.max(0L, (nowMillis - row.startedAtMs()) / 1000L);
    }
    return Math.addExact(row.accumulatedSeconds(), elapsed);
  }
}

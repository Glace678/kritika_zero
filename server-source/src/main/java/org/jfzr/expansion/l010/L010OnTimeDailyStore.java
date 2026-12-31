/* 【模块职责】封装 l010_ontime_daily_state 表的 SQLite 读写与原子状态更新语句。
 * 【上游入口与下游输出】仅由同包 L010OnTimeSessionGuard 调用，在调用方事务连接上执行查询与更新。
 * 【线程模型与不变量】无状态 SQL 辅助类；所有写入均依赖上层 runAtomic(true) 事务，累计秒数钳制在 [0, 86400]。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更列或过滤条件后运行 L010OnTimeLifecycleTest 与 build.py。
 */

package org.jfzr.expansion.l010;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.expansion.l010.L010OnTimeSessionGuard.DailyOnTimeState;

/** Package-private SQLite persistence helper for {@code l010_ontime_daily_state}. */
final class L010OnTimeDailyStore {
  private L010OnTimeDailyStore() {}

  static List<String> readActiveKeysToday(
      P12WaveStateDao dao, int characterId, String today, String filterKey) {
    List<String> candidates = new ArrayList<>();
    String sql =
        "SELECT event_key FROM l010_ontime_daily_state "
            + "WHERE character_id = ? AND business_day_cst = ? AND status = 'ACTIVE' "
            + "ORDER BY event_key";
    try (Connection conn = dao.database().open()) {
      if (!TradeModels.tableExists(conn, L010OnTimeSessionGuard.TABLE_DAILY_STATE)) {
        return List.of();
      }
      collectActiveKeys(conn, sql, characterId, today, filterKey, candidates);
      return candidates;
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query active L010 on-time events", failure);
    }
  }

  private static void collectActiveKeys(
      Connection conn,
      String sql,
      int characterId,
      String today,
      String filterKey,
      List<String> out) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, today);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String key = rs.getString(1);
          if (filterKey == null || filterKey.equals(key)) {
            out.add(key);
          }
        }
      }
    }
  }

  static int resumeTodayPausedRowsInTx(
      Connection conn,
      int characterId,
      String today,
      String sessionToken,
      long nowMs,
      long nowMono) throws SQLException {
    String sql =
        "UPDATE l010_ontime_daily_state "
            + "SET status = 'ACTIVE', session_token = ?, started_mono_ns = ?, updated_at = ? "
            + "WHERE character_id = ? AND business_day_cst = ? AND status = 'PAUSED'";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, sessionToken);
      ps.setLong(2, nowMono);
      ps.setLong(3, nowMs);
      ps.setInt(4, characterId);
      ps.setString(5, today);
      return ps.executeUpdate();
    }
  }

  static int pauseOrphanActiveRowsInTx(
      Connection conn, int characterId, String newSessionToken, long nowMs) throws SQLException {
    String sql =
        "UPDATE l010_ontime_daily_state "
            + "SET status = 'PAUSED', session_token = '', started_mono_ns = 0, updated_at = ? "
            + "WHERE character_id = ? AND status = 'ACTIVE' AND session_token <> ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, nowMs);
      ps.setInt(2, characterId);
      ps.setString(3, newSessionToken);
      return ps.executeUpdate();
    }
  }

  static void pauseStaleActiveForEventInTx(
      Connection conn,
      int characterId,
      String eventKey,
      String today,
      String sessionToken,
      long nowMs) throws SQLException {
    String sql =
        "UPDATE l010_ontime_daily_state "
            + "SET status = 'PAUSED', session_token = '', started_mono_ns = 0, updated_at = ? "
            + "WHERE character_id = ? AND event_key = ? AND status = 'ACTIVE' "
            + "AND (business_day_cst <> ? OR session_token <> ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, nowMs);
      ps.setInt(2, characterId);
      ps.setString(3, eventKey);
      ps.setString(4, today);
      ps.setString(5, sessionToken);
      ps.executeUpdate();
    }
  }

  static List<DailyOnTimeState> selectActiveBySession(
      Connection conn, int characterId, String sessionToken) throws SQLException {
    String sql =
        "SELECT event_key, business_day_cst, status, session_token, started_mono_ns, "
            + "accumulated_seconds, updated_at FROM l010_ontime_daily_state "
            + "WHERE character_id = ? AND status = 'ACTIVE' AND session_token = ?";
    List<DailyOnTimeState> rows = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, sessionToken);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          rows.add(new DailyOnTimeState(
              characterId, rs.getString(1), rs.getString(2), rs.getString(3),
              rs.getString(4), rs.getLong(5), rs.getLong(6), rs.getLong(7)));
        }
      }
    }
    return rows;
  }

  static DailyOnTimeState selectState(
      Connection conn, int characterId, String eventKey, String businessDayCst) throws SQLException {
    String sql =
        "SELECT status, session_token, started_mono_ns, accumulated_seconds, updated_at "
            + "FROM l010_ontime_daily_state "
            + "WHERE character_id = ? AND event_key = ? AND business_day_cst = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, eventKey);
      ps.setString(3, businessDayCst);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new DailyOnTimeState(
            characterId, eventKey, businessDayCst, rs.getString(1),
            rs.getString(2), rs.getLong(3), rs.getLong(4), rs.getLong(5));
      }
    }
  }

  static void updatePausedRow(
      Connection conn,
      int characterId,
      String eventKey,
      String businessDayCst,
      long accumulatedSeconds,
      long updatedAt) throws SQLException {
    String sql =
        "UPDATE l010_ontime_daily_state "
            + "SET status = 'PAUSED', session_token = '', started_mono_ns = 0, "
            + "accumulated_seconds = ?, updated_at = ? "
            + "WHERE character_id = ? AND event_key = ? AND business_day_cst = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, L010OnTimeSessionGuard.clampDailySeconds(accumulatedSeconds, 0L));
      ps.setLong(2, updatedAt);
      ps.setInt(3, characterId);
      ps.setString(4, eventKey);
      ps.setString(5, businessDayCst);
      ps.executeUpdate();
    }
  }

  static void upsertState(
      Connection conn,
      int characterId,
      String eventKey,
      String businessDayCst,
      String status,
      String sessionToken,
      long startedMonoNs,
      long accumulatedSeconds,
      long updatedAt) throws SQLException {
    String sql =
        "INSERT INTO l010_ontime_daily_state "
            + "(character_id, event_key, business_day_cst, status, session_token, "
            + "started_mono_ns, accumulated_seconds, updated_at) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?) "
            + "ON CONFLICT(character_id, event_key, business_day_cst) DO UPDATE SET "
            + "status=excluded.status, session_token=excluded.session_token, "
            + "started_mono_ns=excluded.started_mono_ns, "
            + "accumulated_seconds=excluded.accumulated_seconds, updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, eventKey);
      ps.setString(3, businessDayCst);
      ps.setString(4, status);
      ps.setString(5, sessionToken);
      ps.setLong(6, startedMonoNs);
      ps.setLong(7, L010OnTimeSessionGuard.clampDailySeconds(accumulatedSeconds, 0L));
      ps.setLong(8, updatedAt);
      ps.executeUpdate();
    }
  }
}

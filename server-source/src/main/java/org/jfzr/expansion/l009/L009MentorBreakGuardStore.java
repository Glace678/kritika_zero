/* 【模块职责】自举 l009 师徒和平解约拒绝冷却表与师徒对级里程碑去重表，并提供原子读写原语。
 * 【上游入口与下游输出】L009MentorPeacefulBreakGuard 与后续里程碑结算在 WAL 事务内调用；读写 l009_* 及 p12_mentor_cooldown。
 * 【线程模型与不变量】所有方法均在调用方的 SQLite 事务连接上执行；建表幂等且不修改存量表列结构。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改表结构或冷却判定后运行 L009MentorBreakGuardTest 核验边界。
 */

package org.jfzr.expansion.l009;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;

/**
 * Isolated persistence primitives for L009 mentor peaceful-break deny cooldowns and pair-scoped
 * milestone deduplication.
 */
public final class L009MentorBreakGuardStore {
  public static final long SECONDS_PER_DAY = 86_400L;

  public record DenyCooldownState(int denyCount, long cooldownUntil, long updatedAt) {
    public boolean isSameUtcDay(long nowEpochSecond) {
      return updatedAt > 0L && (updatedAt / SECONDS_PER_DAY) == (nowEpochSecond / SECONDS_PER_DAY);
    }
  }

  private L009MentorBreakGuardStore() {}

  record ActiveBreakTarget(
      long bindingId, long mentorId, long apprenticeId, long breakRequesterId, long breakExpiresAt) {}

  private static final String ACTIVE_BINDING =
      "SELECT id, mentor_id, apprentice_id, break_requester_id, break_expires_at "
          + "FROM p12_mentor_binding WHERE status='ACTIVE' AND ";

  static ActiveBreakTarget findActiveBreakTarget(Connection conn, long actorId, long targetId)
      throws SQLException {
    // Both protocol versions give an owned active binding ID priority over a character ID.
    ActiveBreakTarget binding = findActiveBindingById(conn, actorId, targetId);
    if (binding != null) {
      return binding;
    }
    String sql = ACTIVE_BINDING
        + "((mentor_id=?1 AND apprentice_id=?2) OR (apprentice_id=?1 AND mentor_id=?2)) "
        + "ORDER BY id DESC LIMIT 1";
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setLong(1, actorId);
      query.setLong(2, targetId);
      return readBinding(query);
    }
  }

  static ActiveBreakTarget findActiveBindingById(Connection conn, long actorId, long bindingId)
      throws SQLException {
    String sql = ACTIVE_BINDING + "id=?1 AND (mentor_id=?2 OR apprentice_id=?2)";
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setLong(1, bindingId);
      query.setLong(2, actorId);
      return readBinding(query);
    }
  }

  private static ActiveBreakTarget readBinding(PreparedStatement query) throws SQLException {
    try (ResultSet row = query.executeQuery()) {
      if (!row.next()) {
        return null;
      }
      return new ActiveBreakTarget(
          row.getLong(1), row.getLong(2), row.getLong(3), row.getLong(4), row.getLong(5));
    }
  }

  static int exec(Connection connection, String sql, Object... args) throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      for (int position = 0; position < args.length; position++) {
        statement.setObject(position + 1, args[position]);
      }
      return statement.executeUpdate();
    }
  }

  public static void ensureSchema(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS l009_mentor_break_deny_cooldown (
            binding_id INTEGER NOT NULL,
            requester_id INTEGER NOT NULL,
            deny_count INTEGER NOT NULL DEFAULT 0,
            cooldown_until INTEGER NOT NULL DEFAULT 0,
            updated_at INTEGER NOT NULL,
            PRIMARY KEY (binding_id, requester_id)
          )
          """);
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS l009_mentor_pair_milestone_guard (
            mentor_id INTEGER NOT NULL,
            apprentice_id INTEGER NOT NULL,
            clear_key TEXT NOT NULL,
            claimed_at INTEGER NOT NULL,
            PRIMARY KEY (mentor_id, apprentice_id, clear_key)
          )
          """);
    }
  }

  public static DenyCooldownState queryDenyCooldown(
      Connection conn, long bindingId, long requesterId) throws SQLException {
    String sql =
        "SELECT deny_count, cooldown_until, updated_at FROM l009_mentor_break_deny_cooldown "
            + "WHERE binding_id=? AND requester_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, bindingId);
      ps.setLong(2, requesterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return new DenyCooldownState(0, 0L, 0L);
        }
        return new DenyCooldownState(rs.getInt(1), rs.getLong(2), rs.getLong(3));
      }
    }
  }

  public static void requireNotInDenyCooldown(
      Connection conn, long bindingId, long requesterId, long now, int dailyDenyLimit)
      throws SQLException {
    DenyCooldownState state = queryDenyCooldown(conn, bindingId, requesterId);
    if (state.cooldownUntil() > now) {
      throw new BusinessRejectionException("break_request_deny_cooldown");
    }
    if (dailyDenyLimit > 0 && state.isSameUtcDay(now) && state.denyCount() >= dailyDenyLimit) {
      throw new BusinessRejectionException("break_request_deny_cooldown");
    }
  }

  public static void recordBreakDeny(
      Connection conn, long bindingId, long requesterId, long now, long cooldownSeconds)
      throws SQLException {
    long safeCooldown = Math.max(0L, cooldownSeconds);
    long cooldownUntil = now + safeCooldown;
    String sql =
        "INSERT INTO l009_mentor_break_deny_cooldown("
            + "binding_id, requester_id, deny_count, cooldown_until, updated_at) "
            + "VALUES(?, ?, 1, ?, ?) "
            + "ON CONFLICT(binding_id, requester_id) DO UPDATE SET "
            + "deny_count = CASE "
            + "  WHEN (updated_at / 86400) = (excluded.updated_at / 86400) THEN deny_count + 1 "
            + "  ELSE 1 "
            + "END, "
            + "cooldown_until = MAX(cooldown_until, excluded.cooldown_until), "
            + "updated_at = excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, bindingId);
      ps.setLong(2, requesterId);
      ps.setLong(3, cooldownUntil);
      ps.setLong(4, now);
      ps.executeUpdate();
    }
  }

  public static void recordUnbindCooldown(Connection conn, long characterId, long cooldownUntil)
      throws SQLException {
    String sql =
        "INSERT INTO p12_mentor_cooldown(character_id, cooldown_until) VALUES(?, ?) "
            + "ON CONFLICT(character_id) DO UPDATE SET "
            + "cooldown_until = MAX(cooldown_until, excluded.cooldown_until)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setLong(2, cooldownUntil);
      ps.executeUpdate();
    }
  }

  public static boolean isOnUnbindCooldown(
      Connection conn, long mentorId, long apprenticeId, long now) throws SQLException {
    String sql =
        "SELECT COUNT(*) FROM p12_mentor_cooldown "
            + "WHERE character_id IN (?, ?) AND cooldown_until > ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, mentorId);
      ps.setLong(2, apprenticeId);
      ps.setLong(3, now);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getLong(1) > 0L;
      }
    }
  }

  public static boolean tryClaimPairMilestone(
      Connection conn, long mentorId, long apprenticeId, String clearKey, long now)
      throws SQLException {
    if (conn == null || mentorId <= 0L || apprenticeId <= 0L) {
      return false;
    }
    if (clearKey == null || clearKey.isBlank()) {
      return false;
    }
    ensureSchema(conn);
    String sql =
        "INSERT OR IGNORE INTO l009_mentor_pair_milestone_guard("
            + "mentor_id, apprentice_id, clear_key, claimed_at) VALUES(?, ?, ?, ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, mentorId);
      ps.setLong(2, apprenticeId);
      ps.setString(3, clearKey.trim());
      ps.setLong(4, now);
      return ps.executeUpdate() == 1;
    }
  }
}

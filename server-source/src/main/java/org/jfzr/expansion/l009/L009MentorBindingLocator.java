/* 【模块职责】统一提供师徒解约活跃绑定定位服务，隔离 0x1A76 对手角色优先消歧与 0xA7D6/0x394F 严格主键查询。
 * 【上游入口与下游输出】L009MentorBreakRouter 与 L009MentorPeacefulBreakGuard 共用，纯只读查询 p12_mentor_binding。
 * 【线程模型与不变量】无状态纯只读 SQL 查询；0x1A76 命中对手角色 ID 且与另一绑定主键碰撞时优先按对手角色 ID 并打印告警；0xA7D6/0x394F 严禁回退按角色 ID 匹配。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整定位优先级或告警日志后运行 L009MentorBreakGuardTest 与 L009MentorBreakProtocolTest。
 */

package org.jfzr.expansion.l009;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L009MentorBindingLocator {
  private static final Logger log = LoggerFactory.getLogger(L009MentorBindingLocator.class);

  public record ActiveBreakTarget(
      long bindingId,
      long mentorId,
      long apprenticeId,
      long breakRequesterId,
      long breakExpiresAt) {}

  private L009MentorBindingLocator() {}

  public static ActiveBreakTarget findActiveBreakTarget(
      Connection conn, long actorId, long targetId) throws SQLException {
    if (actorId <= 0L || targetId <= 0L) {
      return null;
    }
    ActiveBreakTarget byOpponent = findActiveBindingByOpponent(conn, actorId, targetId);
    ActiveBreakTarget byBindingId = findActiveBindingById(conn, actorId, targetId);
    if (byOpponent != null) {
      if (byBindingId != null && byBindingId.bindingId() != byOpponent.bindingId()) {
        log.warn(
            "[L009] BreakMentor 定位发生对手角色ID与绑定主键碰撞，优先按对手角色ID消歧: "
                + "actorId={} targetId={} selectedBindingId={} collidedBindingId={}",
            actorId,
            targetId,
            byOpponent.bindingId(),
            byBindingId.bindingId());
      }
      return byOpponent;
    }
    return byBindingId;
  }

  public static ActiveBreakTarget findActiveBindingById(
      Connection conn, long actorId, long bindingId) throws SQLException {
    if (actorId <= 0L || bindingId <= 0L) {
      return null;
    }
    String sql =
        "SELECT id, mentor_id, apprentice_id, break_requester_id, break_expires_at "
            + "FROM p12_mentor_binding "
            + "WHERE id=? AND status='ACTIVE' AND (mentor_id=? OR apprentice_id=?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, bindingId);
      ps.setLong(2, actorId);
      ps.setLong(3, actorId);
      try (ResultSet rs = ps.executeQuery()) {
        return readTarget(rs);
      }
    }
  }

  private static ActiveBreakTarget findActiveBindingByOpponent(
      Connection conn, long actorId, long opponentId) throws SQLException {
    String sql =
        "SELECT id, mentor_id, apprentice_id, break_requester_id, break_expires_at "
            + "FROM p12_mentor_binding "
            + "WHERE status='ACTIVE' "
            + "AND ((mentor_id=? AND apprentice_id=?) OR (apprentice_id=? AND mentor_id=?)) "
            + "ORDER BY id DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, actorId);
      ps.setLong(2, opponentId);
      ps.setLong(3, actorId);
      ps.setLong(4, opponentId);
      try (ResultSet rs = ps.executeQuery()) {
        return readTarget(rs);
      }
    }
  }

  private static ActiveBreakTarget readTarget(ResultSet rs) throws SQLException {
    if (!rs.next()) {
      return null;
    }
    return new ActiveBreakTarget(
        rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5));
  }
}

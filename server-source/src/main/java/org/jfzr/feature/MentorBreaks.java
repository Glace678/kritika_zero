// 【模块职责】处理解除关系、登记撤销以及已有冷却。
// 【上游入口与下游输出】师徒请求提供角色和关系编号；本类在同一事务读取并更新双方状态。
// 【线程模型与不变量】保留协商期限与原惩罚值，不允许错误的写入被当成成功。
// 【安全修改指南】核对双方主动解除与登记存在但没有关系的情况。
package org.jfzr.feature;

import static org.jfzr.feature.MentorRequests.emitPush;
import static org.jfzr.feature.MentorRequests.readNonNegativeLong;
import static org.jfzr.feature.MentorSchema.ensureMentorSchema;
import static org.jfzr.feature.P12FriendMentorService.BREAK_NEGOTIATE_WINDOW_SECONDS;
import static org.jfzr.feature.P12FriendMentorService.BREAK_REQUEST_FORCE;
import static org.jfzr.feature.P12FriendMentorService.BREAK_REQUEST_NEGOTIATE;
import static org.jfzr.feature.P12FriendMentorService.FORCE_BREAK_PENALTY_SECONDS;
import static org.jfzr.feature.P12FriendMentorService.S2C_OPPONENT_MENTORING_BREAK_DENIED;
import static org.jfzr.feature.P12FriendMentorService.UNBIND_COOLDOWN_SECONDS;
import static org.jfzr.feature.P12FriendMentorService.exec;
import static org.jfzr.feature.P12FriendMentorService.nowEpochSecond;
import static org.jfzr.feature.P12FriendMentorService.toAppleMicros;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.protocol.Packet;
import org.jfzr.social.community.SocialBody;

final class MentorBreaks {
  private MentorBreaks() {}

  private record BreakTarget(long mentorId, long apprenticeId, String status) {}

  static void handleMentorDelete(
      P12WaveStateDao stateDao, long oid, Packet packet, Map<String, Object> overrides) {
    SocialBody body = new SocialBody(packet);
    long oidRegist = readNonNegativeLong(body, "invalid_delete_regist_id");
    long oidApply = readNonNegativeLong(body, "invalid_delete_apply_id");
    body.done();
    SocialBody.require(oidRegist > 0 || oidApply > 0, "mentor_delete_missing_target");

    DeleteOutcome outcome =
        stateDao.runAtomic(
            true,
            conn -> {
              ensureMentorSchema(conn);
              long now = nowEpochSecond();
              long deletedRegist = 0L;
              long deletedApply = 0L;
              if (oidRegist > 0) {
                int n =
                    exec(
                        conn,
                        "UPDATE p12_mentor_registration SET active=0,updated_at=? "
                            + "WHERE id=? AND character_id=? AND active=1",
                        now,
                        oidRegist,
                        oid);
                SocialBody.require(n == 1, "mentor_regist_not_found");
                deletedRegist = oidRegist;
              }
              if (oidApply > 0) {
                int n =
                    exec(
                        conn,
                        "UPDATE p12_mentor_binding SET status='BROKEN',updated_at=? "
                            + "WHERE id=? AND apprentice_id=? AND status='PENDING'",
                        now,
                        oidApply,
                        oid);
                SocialBody.require(n == 1, "mentor_apply_not_found");
                deletedApply = oidApply;
              }
              return new DeleteOutcome(deletedRegist, deletedApply);
            });
    overrides.put("OidApply", outcome.oidApply());
    overrides.put("OidRegist", outcome.oidRegist());
  }

  static void handleMentorBreak(
      P12WaveStateDao stateDao, long oid, Packet packet, Map<String, Object> overrides) {
    SocialBody body = new SocialBody(packet);
    int requestType = body.number();
    long targetId = body.oid();
    body.done();
    SocialBody.require(
        requestType == BREAK_REQUEST_NEGOTIATE || requestType == BREAK_REQUEST_FORCE,
        "invalid_break_request_type");

    long penaltyMicros = stateDao.runAtomic(true,
        conn -> requestBreak(conn, oid, targetId, requestType));
    overrides.put("RequestType", requestType);
    overrides.put("PenaltyExpireTime", penaltyMicros);
  }

  private static long requestBreak(Connection conn, long oid, long targetId, int requestType)
      throws SQLException {
    ensureMentorSchema(conn);
    long now = nowEpochSecond();
    ActiveBreakTarget target = findActiveBreakTarget(conn, oid, targetId);
    SocialBody.require(target != null, "active_binding_not_found");
    if (requestType == BREAK_REQUEST_NEGOTIATE) {
      requestNegotiatedBreak(conn, oid, target, now);
      return 0L;
    }
    return forceBreak(conn, oid, target, now);
  }

  private static void requestNegotiatedBreak(Connection conn, long oid, ActiveBreakTarget target, long now)
      throws SQLException {
    SocialBody.require(
        target.breakRequesterId() == 0 || target.breakExpiresAt() <= now,
        "break_request_already_pending");
    long expiresAt = now + BREAK_NEGOTIATE_WINDOW_SECONDS;
    int updated =
        exec(
            conn,
            "UPDATE p12_mentor_binding SET break_requester_id=?,break_requested_at=?,"
                + "break_expires_at=?,updated_at=? WHERE id=? AND status='ACTIVE'",
            oid,
            now,
            expiresAt,
            now,
            target.bindingId());
    SocialBody.require(updated == 1, "active_binding_not_found");
  }

  private static long forceBreak(Connection conn, long oid, ActiveBreakTarget target, long now)
      throws SQLException {
    int updated =
        exec(
            conn,
            "UPDATE p12_mentor_binding SET status='BROKEN',break_requester_id=0,"
                + "break_requested_at=0,break_expires_at=0,updated_at=? "
                + "WHERE id=? AND status='ACTIVE'",
            now,
            target.bindingId());
    SocialBody.require(updated == 1, "active_binding_not_found");
    long penaltyExpireAt = now + FORCE_BREAK_PENALTY_SECONDS;
    exec(
        conn,
        "INSERT INTO p12_mentor_penalty(character_id,penalty_expire_at,reason,updated_at) "
            + "VALUES(?,?,?,?) "
            + "ON CONFLICT(character_id) DO UPDATE SET "
            + "penalty_expire_at=excluded.penalty_expire_at,"
            + "reason=excluded.reason,updated_at=excluded.updated_at",
        oid,
        penaltyExpireAt,
        "FORCE_BREAK",
        now);
    long cooldownUntil = now + UNBIND_COOLDOWN_SECONDS;
    recordUnbindCooldown(conn, target.mentorId(), cooldownUntil);
    recordUnbindCooldown(conn, target.apprenticeId(), cooldownUntil);
    return toAppleMicros(penaltyExpireAt);
  }

  static void handleMentorBreakAgree(
      P12WaveStateDao stateDao, long oid, Packet packet, Map<String, Object> overrides) {
    SocialBody body = new SocialBody(packet);
    long bindingId = body.oid();
    boolean agree = body.bit();
    body.done();

    long deniedRequesterId =
        stateDao.runAtomic(
            true,
            conn -> {
              ensureMentorSchema(conn);
              long now = nowEpochSecond();
              ActiveBreakTarget target = findActiveBindingById(conn, oid, bindingId);
              SocialBody.require(target != null, "active_binding_not_found");
              SocialBody.require(
                  target.breakRequesterId() != 0
                      && target.breakRequesterId() != oid
                      && target.breakExpiresAt() > now,
                  "break_request_not_pending");
              if (agree) {
                int updated =
                    exec(
                        conn,
                        "UPDATE p12_mentor_binding SET status='BROKEN',break_requester_id=0,"
                            + "break_requested_at=0,break_expires_at=0,updated_at=? "
                            + "WHERE id=? AND status='ACTIVE'",
                        now,
                        bindingId);
                SocialBody.require(updated == 1, "active_binding_not_found");
                return 0L;
              }
              int updated =
                  exec(
                      conn,
                      "UPDATE p12_mentor_binding SET break_requester_id=0,"
                          + "break_requested_at=0,break_expires_at=0,updated_at=? "
                          + "WHERE id=? AND status='ACTIVE'",
                      now,
                      bindingId);
              SocialBody.require(updated == 1, "active_binding_not_found");
              return target.breakRequesterId();
            });
    if (!agree && deniedRequesterId > 0) {
      emitPush(deniedRequesterId, S2C_OPPONENT_MENTORING_BREAK_DENIED, Map.of());
    }
  }

  private record DeleteOutcome(long oidRegist, long oidApply) {}

  private record ActiveBreakTarget(
      long bindingId, long mentorId, long apprenticeId, long breakRequesterId, long breakExpiresAt) {}

  private static ActiveBreakTarget findActiveBreakTarget(
      Connection conn, long actorId, long targetId) throws SQLException {
    ActiveBreakTarget byBindingId = findActiveBindingById(conn, actorId, targetId);
    if (byBindingId != null) {
      return byBindingId;
    }
    String sql =
        "SELECT id, mentor_id, apprentice_id, break_requester_id, break_expires_at FROM p12_mentor_binding "
            + "WHERE status='ACTIVE' AND ((mentor_id=? AND apprentice_id=?) OR (apprentice_id=? AND mentor_id=?)) "
            + "ORDER BY id DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, actorId);
      ps.setLong(2, targetId);
      ps.setLong(3, actorId);
      ps.setLong(4, targetId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next()
            ? new ActiveBreakTarget(
                rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5))
            : null;
      }
    }
  }

  private static ActiveBreakTarget findActiveBindingById(
      Connection conn, long actorId, long bindingId) throws SQLException {
    String sql =
        "SELECT id, mentor_id, apprentice_id, break_requester_id, break_expires_at FROM p12_mentor_binding "
            + "WHERE id=? AND status='ACTIVE' AND (mentor_id=? OR apprentice_id=?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, bindingId);
      ps.setLong(2, actorId);
      ps.setLong(3, actorId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next()
            ? new ActiveBreakTarget(
                rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5))
            : null;
      }
    }
  }

  private static void recordUnbindCooldown(Connection conn, long characterId, long cooldownUntil)
      throws SQLException {
    exec(
        conn,
        "INSERT INTO p12_mentor_cooldown(character_id,cooldown_until) VALUES(?,?) "
            + "ON CONFLICT(character_id) DO UPDATE SET cooldown_until=MAX(cooldown_until,excluded.cooldown_until)",
        characterId,
        cooldownUntil);
  }

  static void deleteMentorRegistration(P12WaveStateDao stateDao, long mentorId) {
    SocialBody.require(mentorId > 0, "invalid_mentor_actor");
    stateDao.runAtomic(
        true,
        conn -> {
          ensureMentorSchema(conn);
          exec(
              conn,
              "UPDATE p12_mentor_registration SET active=0,updated_at=? WHERE character_id=?",
              nowEpochSecond(),
              mentorId);
          return null;
        });
  }

  static void breakMentorBinding(P12WaveStateDao stateDao, long actorId, long bindingId) {
    SocialBody.require(actorId > 0 && bindingId > 0, "invalid_mentor_break_target");
    stateDao.runAtomic(
        true,
        conn -> {
          ensureMentorSchema(conn);
          BreakTarget target = findBreakTarget(conn, actorId, bindingId);
          long now = nowEpochSecond();
          int updated =
              exec(
                  conn,
                  "UPDATE p12_mentor_binding SET status='BROKEN',updated_at=? "
                      + "WHERE id=? AND (mentor_id=? OR apprentice_id=?) AND status IN ('PENDING','ACTIVE')",
                  now,
                  bindingId,
                  actorId,
                  actorId);
          SocialBody.require(updated == 1, "mentor_binding_not_found");
          if ("ACTIVE".equals(target.status())) {
            long cooldownUntil = now + UNBIND_COOLDOWN_SECONDS;
            recordUnbindCooldown(conn, target.mentorId(), cooldownUntil);
            recordUnbindCooldown(conn, target.apprenticeId(), cooldownUntil);
          }
          return null;
        });
  }

  private static BreakTarget findBreakTarget(Connection conn, long actorId, long bindingId)
      throws SQLException {
    String sql =
        "SELECT mentor_id, apprentice_id, status FROM p12_mentor_binding "
            + "WHERE id=? AND (mentor_id=? OR apprentice_id=?) AND status IN ('PENDING','ACTIVE')";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, bindingId);
      ps.setLong(2, actorId);
      ps.setLong(3, actorId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("mentor_binding_not_found");
        }
        return new BreakTarget(rs.getLong(1), rs.getLong(2), rs.getString(3));
      }
    }
  }

  static void breakOrDeleteMentor(P12WaveStateDao stateDao, long actorId, boolean deleteRegist) {
    if (deleteRegist) {
      deleteMentorRegistration(stateDao, actorId);
      return;
    }
    SocialBody.require(actorId > 0, "invalid_mentor_break_target");
    long singleBindingId =
        stateDao.runAtomic(
            false,
            conn -> {
              ensureMentorSchema(conn);
              String sql =
                  "SELECT id FROM p12_mentor_binding "
                      + "WHERE (mentor_id=? OR apprentice_id=?) AND status IN ('PENDING','ACTIVE') LIMIT 2";
              try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setLong(1, actorId);
                ps.setLong(2, actorId);
                try (ResultSet rs = ps.executeQuery()) {
                  if (!rs.next()) {
                    throw new BusinessRejectionException("mentor_binding_not_found");
                  }
                  long id = rs.getLong(1);
                  if (rs.next()) {
                    throw new BusinessRejectionException("ambiguous_mentor_break_target");
                  }
                  return id;
                }
              }
            });
    breakMentorBinding(stateDao, actorId, singleBindingId);
  }
}

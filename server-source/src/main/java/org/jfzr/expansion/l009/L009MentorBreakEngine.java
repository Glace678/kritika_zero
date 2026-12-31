/* 【模块职责】统一师徒解约 0x1A76/0x394F/0xA7D6 单事务状态机、冷却防刷与提交后三推送调度。
 * 【上游入口与下游输出】供 L009MentorBreakRouter 与 L009MentorPeacefulBreakGuard 共用；读写师徒表并驱动 L009MentorPushBootstrap。
 * 【线程模型与不变量】所有变更在 P12WaveStateDao.runAtomic 单事务提交；校验 owner/过期/自同意/越权，失败回滚零推送。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整状态机、冷却参数或快照字段后运行 L009MentorBreakGuardTest 与 L009MentorBreakProtocolTest。
 */

package org.jfzr.expansion.l009;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12FriendMentorService;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.social.community.CommunityIdentity;
import org.jfzr.social.community.SocialBody;

/**
 * Unified transactional state machine for mentor break negotiation, force-break, deny cooldown,
 * peaceful mutual unbind cooldown, and post-commit {@code 0xDEE7}/{@code 0xBCA0}/{@code 0xEBEA}
 * push dispatch.
 */
public final class L009MentorBreakEngine {
  public static final String PROP_ENABLED = "jfzr.l009.enabled";
  public static final String PROP_DENY_COOLDOWN_SECONDS = "jfzr.l009.mentorDenyCooldownSeconds";
  public static final String PROP_PEACEFUL_COOLDOWN_SECONDS =
      "jfzr.l009.mentorPeacefulCooldownSeconds";
  public static final String PROP_DENY_DAILY_LIMIT = "jfzr.l009.mentorDenyDailyLimit";

  public static final long DEFAULT_PEACEFUL_DENY_COOLDOWN_SECONDS = 600L;
  public static final long DEFAULT_PEACEFUL_UNBIND_COOLDOWN_SECONDS =
      P12FriendMentorService.UNBIND_COOLDOWN_SECONDS;
  public static final int DEFAULT_DENY_DAILY_LIMIT = 5;

  private static volatile Clock clock = Clock.systemUTC();

  public record BreakRequestInput(int requestType, long targetId) {}

  public record BreakAgreeInput(long bindingId, boolean agree) {}

  public record BreakRequestCommit(
      long bindingId,
      long mentorId,
      long apprenticeId,
      int requestType,
      long penaltyMicros,
      Map<String, Object> mentorSnapshot,
      Map<String, Object> apprenticeSnapshot) {}

  public record BreakAgreeCommit(
      long bindingId,
      long mentorId,
      long apprenticeId,
      long requesterId,
      boolean agree,
      Map<String, Object> mentorSnapshot,
      Map<String, Object> apprenticeSnapshot) {}

  private record ActiveBreakTarget(
      long bindingId,
      long mentorId,
      long apprenticeId,
      long breakRequesterId,
      long breakExpiresAt) {}

  private L009MentorBreakEngine() {}

  public static boolean isEnabled() {
    String raw = System.getProperty(PROP_ENABLED);
    return raw == null || Boolean.parseBoolean(raw.trim());
  }

  public static long peacefulDenyCooldownSeconds() {
    return readNonNegativeLongProperty(
        PROP_DENY_COOLDOWN_SECONDS, DEFAULT_PEACEFUL_DENY_COOLDOWN_SECONDS);
  }

  public static long peacefulUnbindCooldownSeconds() {
    return readNonNegativeLongProperty(
        PROP_PEACEFUL_COOLDOWN_SECONDS, DEFAULT_PEACEFUL_UNBIND_COOLDOWN_SECONDS);
  }

  public static int dailyDenyLimit() {
    return (int) readNonNegativeLongProperty(PROP_DENY_DAILY_LIMIT, DEFAULT_DENY_DAILY_LIMIT);
  }

  public static void setClock(Clock newClock) {
    clock = newClock == null ? Clock.systemUTC() : newClock;
  }

  public static void resetClock() {
    clock = Clock.systemUTC();
  }

  public static long nowEpochSecond() {
    return clock.instant().getEpochSecond();
  }

  public static BreakRequestInput parseBreakRequest(Session session, Packet packet) {
    Packet business = SocialBody.businessPacket(session, packet);
    SocialBody body = new SocialBody(business);
    int requestType = body.number();
    long targetId = body.oid();
    body.done();
    SocialBody.require(
        requestType == P12FriendMentorService.BREAK_REQUEST_NEGOTIATE
            || requestType == P12FriendMentorService.BREAK_REQUEST_FORCE,
        "invalid_break_request_type");
    return new BreakRequestInput(requestType, targetId);
  }

  public static BreakAgreeInput parseBreakAgree(Session session, Packet packet) {
    Packet business = SocialBody.businessPacket(session, packet);
    SocialBody body = new SocialBody(business);
    long bindingId = body.oid();
    boolean agree = body.bit();
    body.done();
    return new BreakAgreeInput(bindingId, agree);
  }

  public static BreakRequestCommit executeBreakRequest(
      P12WaveStateDao dao,
      Session session,
      Integer expectedCharacterId,
      int requestType,
      long targetId) {
    return dao.runAtomic(
        true,
        conn -> {
          long actorId = verifyActor(conn, session, expectedCharacterId);
          P12FriendMentorService.ensureMentorSchema(conn);
          L009MentorBreakGuardStore.ensureSchema(conn);
          long now = nowEpochSecond();
          ActiveBreakTarget target = findActiveBreakTarget(conn, actorId, targetId);
          SocialBody.require(target != null, "active_binding_not_found");
          long penaltyMicros = applyBreakRequest(conn, target, actorId, requestType, now);
          Map<String, Object> mentorSnap =
              snapshotFields(conn, target.mentorId(), target.apprenticeId(), now);
          Map<String, Object> apprenticeSnap =
              snapshotFields(conn, target.apprenticeId(), target.mentorId(), now);
          return new BreakRequestCommit(
              target.bindingId(),
              target.mentorId(),
              target.apprenticeId(),
              requestType,
              penaltyMicros,
              mentorSnap,
              apprenticeSnap);
        });
  }

  public static BreakAgreeCommit executeBreakAgree(
      P12WaveStateDao dao,
      Session session,
      Integer expectedCharacterId,
      long bindingId,
      boolean agree) {
    return dao.runAtomic(
        true,
        conn -> {
          long actorId = verifyActor(conn, session, expectedCharacterId);
          P12FriendMentorService.ensureMentorSchema(conn);
          L009MentorBreakGuardStore.ensureSchema(conn);
          long now = nowEpochSecond();
          ActiveBreakTarget target = findActiveBindingById(conn, actorId, bindingId);
          SocialBody.require(target != null, "active_binding_not_found");
          SocialBody.require(
              target.breakRequesterId() != 0L
                  && target.breakRequesterId() != actorId
                  && target.breakExpiresAt() > now,
              "break_request_not_pending");
          applyBreakAgree(conn, target, agree, now);
          Map<String, Object> mentorSnap =
              snapshotFields(conn, target.mentorId(), target.apprenticeId(), now);
          Map<String, Object> apprenticeSnap =
              snapshotFields(conn, target.apprenticeId(), target.mentorId(), now);
          return new BreakAgreeCommit(
              bindingId,
              target.mentorId(),
              target.apprenticeId(),
              target.breakRequesterId(),
              agree,
              mentorSnap,
              apprenticeSnap);
        });
  }

  public static void emitBreakRequestPushes(BreakRequestCommit committed) {
    boolean negotiate =
        committed.requestType() == P12FriendMentorService.BREAK_REQUEST_NEGOTIATE;
    int changeType =
        negotiate
            ? L009MentorSnapshotEncoder.CHANGE_TYPE_BREAK_REQUESTED
            : L009MentorSnapshotEncoder.CHANGE_TYPE_BREAK_FORCED;
    String value = (negotiate ? "NEGOTIATE:" : "FORCE_BREAK:") + committed.bindingId();
    L009MentorPushBootstrap.pushBreakStateSync(
        committed.mentorId(),
        committed.mentorSnapshot(),
        committed.apprenticeId(),
        committed.apprenticeSnapshot(),
        changeType,
        value);
  }

  public static void emitBreakAgreePushes(BreakAgreeCommit committed) {
    if (committed.agree()) {
      L009MentorPushBootstrap.pushBreakStateSync(
          committed.mentorId(),
          committed.mentorSnapshot(),
          committed.apprenticeId(),
          committed.apprenticeSnapshot(),
          L009MentorSnapshotEncoder.CHANGE_TYPE_BREAK_AGREED,
          "BROKEN:" + committed.bindingId());
      return;
    }
    L009MentorPushBootstrap.pushBreakDenied(
        committed.mentorId(),
        committed.mentorSnapshot(),
        committed.apprenticeId(),
        committed.apprenticeSnapshot(),
        committed.requesterId());
  }

  private static long verifyActor(
      Connection conn, Session session, Integer expectedCharacterId) throws SQLException {
    CommunityIdentity actor = CommunityIdentity.owner(conn, session);
    if (expectedCharacterId != null) {
      SocialBody.require(
          expectedCharacterId.intValue() == actor.characterId(),
          "character changed during operation");
    }
    return actor.characterId();
  }

  private static long applyBreakRequest(
      Connection conn, ActiveBreakTarget target, long actorId, int requestType, long now)
      throws SQLException {
    if (requestType == P12FriendMentorService.BREAK_REQUEST_NEGOTIATE) {
      return applyNegotiateBreak(conn, target, actorId, now);
    }
    return applyForceBreak(conn, target, actorId, now);
  }

  private static long applyNegotiateBreak(
      Connection conn, ActiveBreakTarget target, long actorId, long now) throws SQLException {
    L009MentorBreakGuardStore.requireNotInDenyCooldown(
        conn, target.bindingId(), actorId, now, dailyDenyLimit());
    SocialBody.require(
        target.breakRequesterId() == 0L || target.breakExpiresAt() <= now,
        "break_request_already_pending");
    long expiresAt = now + P12FriendMentorService.BREAK_NEGOTIATE_WINDOW_SECONDS;
    int updated =
        exec(
            conn,
            "UPDATE p12_mentor_binding SET break_requester_id=?, break_requested_at=?, "
                + "break_expires_at=?, updated_at=? WHERE id=? AND status='ACTIVE'",
            actorId,
            now,
            expiresAt,
            now,
            target.bindingId());
    SocialBody.require(updated == 1, "active_binding_not_found");
    return 0L;
  }

  private static long applyForceBreak(
      Connection conn, ActiveBreakTarget target, long actorId, long now) throws SQLException {
    int updated =
        exec(
            conn,
            "UPDATE p12_mentor_binding SET status='BROKEN', break_requester_id=0, "
                + "break_requested_at=0, break_expires_at=0, updated_at=? "
                + "WHERE id=? AND status='ACTIVE'",
            now,
            target.bindingId());
    SocialBody.require(updated == 1, "active_binding_not_found");
    long penaltyExpireAt = now + P12FriendMentorService.FORCE_BREAK_PENALTY_SECONDS;
    exec(
        conn,
        "INSERT INTO p12_mentor_penalty(character_id, penalty_expire_at, reason, updated_at) "
            + "VALUES(?, ?, ?, ?) "
            + "ON CONFLICT(character_id) DO UPDATE SET "
            + "penalty_expire_at=excluded.penalty_expire_at, "
            + "reason=excluded.reason, updated_at=excluded.updated_at",
        actorId,
        penaltyExpireAt,
        "FORCE_BREAK",
        now);
    long cooldownUntil = now + P12FriendMentorService.UNBIND_COOLDOWN_SECONDS;
    L009MentorBreakGuardStore.recordUnbindCooldown(conn, target.mentorId(), cooldownUntil);
    L009MentorBreakGuardStore.recordUnbindCooldown(conn, target.apprenticeId(), cooldownUntil);
    return L009MentorSnapshotEncoder.toAppleMicros(penaltyExpireAt);
  }

  private static void applyBreakAgree(
      Connection conn, ActiveBreakTarget target, boolean agree, long now) throws SQLException {
    if (agree) {
      int updated =
          exec(
              conn,
              "UPDATE p12_mentor_binding SET status='BROKEN', break_requester_id=0, "
                  + "break_requested_at=0, break_expires_at=0, updated_at=? "
                  + "WHERE id=? AND status='ACTIVE'",
              now,
              target.bindingId());
      SocialBody.require(updated == 1, "active_binding_not_found");
      long cooldownUntil = now + peacefulUnbindCooldownSeconds();
      L009MentorBreakGuardStore.recordUnbindCooldown(conn, target.mentorId(), cooldownUntil);
      L009MentorBreakGuardStore.recordUnbindCooldown(conn, target.apprenticeId(), cooldownUntil);
      return;
    }
    int updated =
        exec(
            conn,
            "UPDATE p12_mentor_binding SET break_requester_id=0, "
                + "break_requested_at=0, break_expires_at=0, updated_at=? "
                + "WHERE id=? AND status='ACTIVE'",
            now,
            target.bindingId());
    SocialBody.require(updated == 1, "active_binding_not_found");
    L009MentorBreakGuardStore.recordBreakDeny(
        conn, target.bindingId(), target.breakRequesterId(), now, peacefulDenyCooldownSeconds());
  }

  private static Map<String, Object> snapshotFields(
      Connection conn, long characterId, long opponentId, long now) throws SQLException {
    boolean opponentOnline = L009MentorPushBootstrap.isCharacterOnline(opponentId);
    var snapshot = L009MentorSnapshotEncoder.querySnapshot(conn, characterId, now, opponentOnline);
    return L009MentorSnapshotEncoder.buildTotalMentoringFields(snapshot);
  }

  private static ActiveBreakTarget findActiveBreakTarget(
      Connection conn, long actorId, long targetId) throws SQLException {
    ActiveBreakTarget byBindingId = findActiveBindingById(conn, actorId, targetId);
    if (byBindingId != null) {
      return byBindingId;
    }
    String sql =
        "SELECT id, mentor_id, apprentice_id, break_requester_id, break_expires_at "
            + "FROM p12_mentor_binding WHERE status='ACTIVE' "
            + "AND ((mentor_id=? AND apprentice_id=?) OR (apprentice_id=? AND mentor_id=?)) "
            + "ORDER BY id DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, actorId);
      ps.setLong(2, targetId);
      ps.setLong(3, actorId);
      ps.setLong(4, targetId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new ActiveBreakTarget(
            rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5));
      }
    }
  }

  private static ActiveBreakTarget findActiveBindingById(
      Connection conn, long actorId, long bindingId) throws SQLException {
    String sql =
        "SELECT id, mentor_id, apprentice_id, break_requester_id, break_expires_at "
            + "FROM p12_mentor_binding "
            + "WHERE id=? AND status='ACTIVE' AND (mentor_id=? OR apprentice_id=?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, bindingId);
      ps.setLong(2, actorId);
      ps.setLong(3, actorId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new ActiveBreakTarget(
            rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5));
      }
    }
  }

  private static long readNonNegativeLongProperty(String key, long fallback) {
    String raw = System.getProperty(key);
    if (raw == null || raw.isBlank()) {
      return fallback;
    }
    try {
      long parsed = Long.parseLong(raw.trim());
      return parsed >= 0L ? parsed : fallback;
    } catch (NumberFormatException ignored) {
      return fallback;
    }
  }

  private static int exec(Connection conn, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      return ps.executeUpdate();
    }
  }
}

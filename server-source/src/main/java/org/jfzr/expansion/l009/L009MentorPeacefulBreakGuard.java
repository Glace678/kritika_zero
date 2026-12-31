/* 【模块职责】封装师徒和平解约发起、拒绝冷却与和平解绑重绑冷却闸门，保留既有强解与越权校验。
 * 【上游入口与下游输出】供 P12FriendMentorService 挂载调用；单事务更新 p12_mentor_binding 与冷却表并触发 S2C 推送。
 * 【线程模型与不变量】全流程运行于 P12WaveStateDao.runAtomic 单事务；和平同意不写违约惩罚，拒绝与过期边界严格生效。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改状态机、冷却参数或推送时序后运行 L009MentorBreakGuardTest。
 */

package org.jfzr.expansion.l009;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12FriendMentorService;
import org.jfzr.feature.P12FriendMentorService.MentorPushHook;
import org.jfzr.protocol.LoginProtocolCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.social.community.CommunityIdentity;
import org.jfzr.social.community.SocialBody;

/**
 * Peaceful-break guard for mentor bindings: enforces deny cooldowns on {@code 0x1A76}, writes
 * mutual re-bind cooldowns (without penalty) on peaceful agreement ({@code 0xA7D6}/{@code 0x394F}),
 * and preserves force-break and expiry/ownership invariants.
 */
public final class L009MentorPeacefulBreakGuard {
  public static final int OP_BREAK_MENTOR = P12FriendMentorService.OP_BREAK_MENTOR;
  public static final int OP_BREAK_MENTOR_AGREE = P12FriendMentorService.OP_BREAK_MENTOR_AGREE;
  public static final int OP_BREAK_MENTOR_AGREE_ALT = 0x394F;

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
  private static volatile MentorPushHook pushHook;

  private record ActiveBreakTarget(
      long bindingId,
      long mentorId,
      long apprenticeId,
      long breakRequesterId,
      long breakExpiresAt) {}

  private record AgreeOutcome(long mentorId, long apprenticeId, long deniedRequesterId) {}

  private L009MentorPeacefulBreakGuard() {}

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

  public static void setPushHook(MentorPushHook hook) {
    pushHook = hook;
  }

  public static boolean handleBreakOpcode(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    if (!isEnabled() || packet == null) {
      return false;
    }
    int opcode = packet.opcode();
    if (opcode == OP_BREAK_MENTOR) {
      handleMentorBreak(stateDao, characterId, clientSession, packet, overrides);
      return true;
    }
    if (opcode == OP_BREAK_MENTOR_AGREE || opcode == OP_BREAK_MENTOR_AGREE_ALT) {
      handleMentorBreakAgree(stateDao, characterId, clientSession, packet, overrides);
      return true;
    }
    return false;
  }

  public static void handleMentorBreak(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    Packet decoded = SocialBody.businessPacket(clientSession, packet);
    SocialBody body = new SocialBody(decoded);
    int requestType = body.number();
    long targetId = body.oid();
    body.done();
    SocialBody.require(
        requestType == P12FriendMentorService.BREAK_REQUEST_NEGOTIATE
            || requestType == P12FriendMentorService.BREAK_REQUEST_FORCE,
        "invalid_break_request_type");

    long penaltyMicros =
        stateDao.runAtomic(
            true,
            conn -> executeBreakInTxn(conn, characterId, clientSession, requestType, targetId));
    overrides.put("RequestType", requestType);
    overrides.put("PenaltyExpireTime", penaltyMicros);
  }

  public static void handleMentorBreakAgree(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    Packet decoded = SocialBody.businessPacket(clientSession, packet);
    SocialBody body = new SocialBody(decoded);
    long bindingId = body.oid();
    boolean agree = body.bit();
    body.done();

    AgreeOutcome outcome =
        stateDao.runAtomic(
            true,
            conn -> executeBreakAgreeInTxn(conn, characterId, clientSession, bindingId, agree));
    emitPostAgreePushes(outcome, agree);
  }

  private static long executeBreakInTxn(
      Connection conn, int characterId, Session clientSession, int requestType, long targetId)
      throws SQLException {
    long oid = verifyActor(conn, characterId, clientSession);
    P12FriendMentorService.ensureMentorSchema(conn);
    L009MentorBreakGuardStore.ensureSchema(conn);
    long now = nowEpochSecond();
    ActiveBreakTarget target = findActiveBreakTarget(conn, oid, targetId);
    SocialBody.require(target != null, "active_binding_not_found");
    if (requestType == P12FriendMentorService.BREAK_REQUEST_NEGOTIATE) {
      return applyNegotiateBreak(conn, oid, target, now);
    }
    return applyForceBreak(conn, oid, target, now);
  }

  private static long applyNegotiateBreak(
      Connection conn, long oid, ActiveBreakTarget target, long now) throws SQLException {
    L009MentorBreakGuardStore.requireNotInDenyCooldown(
        conn, target.bindingId(), oid, now, dailyDenyLimit());
    SocialBody.require(
        target.breakRequesterId() == 0L || target.breakExpiresAt() <= now,
        "break_request_already_pending");
    long expiresAt = now + P12FriendMentorService.BREAK_NEGOTIATE_WINDOW_SECONDS;
    int updated =
        exec(
            conn,
            "UPDATE p12_mentor_binding SET break_requester_id=?, break_requested_at=?, "
                + "break_expires_at=?, updated_at=? WHERE id=? AND status='ACTIVE'",
            oid,
            now,
            expiresAt,
            now,
            target.bindingId());
    SocialBody.require(updated == 1, "active_binding_not_found");
    return 0L;
  }

  private static long applyForceBreak(
      Connection conn, long oid, ActiveBreakTarget target, long now) throws SQLException {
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
        oid,
        penaltyExpireAt,
        "FORCE_BREAK",
        now);
    long cooldownUntil = now + P12FriendMentorService.UNBIND_COOLDOWN_SECONDS;
    L009MentorBreakGuardStore.recordUnbindCooldown(conn, target.mentorId(), cooldownUntil);
    L009MentorBreakGuardStore.recordUnbindCooldown(conn, target.apprenticeId(), cooldownUntil);
    return toAppleMicros(penaltyExpireAt);
  }

  private static AgreeOutcome executeBreakAgreeInTxn(
      Connection conn, int characterId, Session clientSession, long bindingId, boolean agree)
      throws SQLException {
    long oid = verifyActor(conn, characterId, clientSession);
    P12FriendMentorService.ensureMentorSchema(conn);
    L009MentorBreakGuardStore.ensureSchema(conn);
    long now = nowEpochSecond();
    ActiveBreakTarget target = findActiveBindingById(conn, oid, bindingId);
    SocialBody.require(target != null, "active_binding_not_found");
    SocialBody.require(
        target.breakRequesterId() != 0L
            && target.breakRequesterId() != oid
            && target.breakExpiresAt() > now,
        "break_request_not_pending");
    if (agree) {
      return applyPeacefulAgree(conn, target, now);
    }
    return applyPeacefulDeny(conn, target, now);
  }

  private static AgreeOutcome applyPeacefulAgree(
      Connection conn, ActiveBreakTarget target, long now) throws SQLException {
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
    return new AgreeOutcome(target.mentorId(), target.apprenticeId(), 0L);
  }

  private static AgreeOutcome applyPeacefulDeny(
      Connection conn, ActiveBreakTarget target, long now) throws SQLException {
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
    return new AgreeOutcome(target.mentorId(), target.apprenticeId(), target.breakRequesterId());
  }

  private static void emitPostAgreePushes(AgreeOutcome outcome, boolean agree) {
    if (!agree && outcome.deniedRequesterId() > 0L) {
      emitPush(
          outcome.deniedRequesterId(),
          P12FriendMentorService.S2C_OPPONENT_MENTORING_BREAK_DENIED,
          Map.of());
    }
    emitPush(
        outcome.mentorId(),
        P12FriendMentorService.S2C_TOTAL_MENTORING_INFO_CHANGE,
        Map.of("OidPlayer", outcome.apprenticeId()));
    emitPush(
        outcome.apprenticeId(),
        P12FriendMentorService.S2C_TOTAL_MENTORING_INFO_CHANGE,
        Map.of("OidPlayer", outcome.mentorId()));
  }

  private static long verifyActor(Connection conn, int characterId, Session clientSession)
      throws SQLException {
    CommunityIdentity actor = CommunityIdentity.owner(conn, clientSession);
    SocialBody.require(characterId == actor.characterId(), "character changed during operation");
    return actor.characterId();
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

  private static void emitPush(
      long targetCharacterId, int s2cOpcode, Map<String, Object> fields) {
    MentorPushHook hook = pushHook;
    if (hook != null && targetCharacterId > 0L) {
      hook.push(targetCharacterId, s2cOpcode, fields == null ? Map.of() : fields);
    }
  }

  private static long nowEpochSecond() {
    return clock.instant().getEpochSecond();
  }

  private static long toAppleMicros(long epochSeconds) {
    if (epochSeconds <= 0L) {
      return 0L;
    }
    LocalDateTime utc =
        LocalDateTime.ofInstant(Instant.ofEpochSecond(epochSeconds), ZoneOffset.UTC);
    return LoginProtocolCodec.appleMicroseconds(utc);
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

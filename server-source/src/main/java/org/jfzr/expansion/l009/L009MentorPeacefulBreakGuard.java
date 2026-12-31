/* 【模块职责】统一承载 L009 师徒解约单一原子事务状态机，覆盖发起(0x1A76)、同意/拒绝(0x394F/0xA7D6)、防刷冷却与三推送闭环。
 * 【上游入口与下游输出】供 L009MentorBreakRouter 与 P12FriendMentorService 共同委托调用；单事务更新师徒表与冷却表并触发 0xDEE7/0xBCA0/0xEBEA。
 * 【线程模型与不变量】全流程运行于 P12WaveStateDao.runAtomic 单事务；建表幂等在事务外预提交，失败回滚零推送，和平同意零违约惩罚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改状态机、冷却参数或推送时序后运行 L009MentorBreakGuardTest 与 L009ExtensionAssemblyTest。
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
import org.jfzr.feature.P12FriendMentorService.MentorPushHook;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.social.community.CommunityIdentity;
import org.jfzr.social.community.SocialBody;

/**
 * Single authoritative transactional state machine for L009 mentor break operations: enforces deny
 * cooldowns and daily deny cap on {@code 0x1A76}, writes mutual 24h re-bind cooldowns (without
 * penalty) on peaceful agreement ({@code 0xA7D6}/{@code 0x394F}), preserves force-break and
 * expiry/ownership invariants, and emits post-commit {@code 0xDEE7}/{@code 0xBCA0}/{@code 0xEBEA}
 * pushes.
 */
public final class L009MentorPeacefulBreakGuard {
  public static final int OP_BREAK_MENTOR = P12FriendMentorService.OP_BREAK_MENTOR;
  public static final int OP_BREAK_MENTOR_AGREE = P12FriendMentorService.OP_BREAK_MENTOR_AGREE;
  public static final int OP_BREAK_MENTOR_AGREE_ALT = 0x394F;

  public static final String PROP_ENABLED = L009ExtensionRegistrar.PROP_ENABLED;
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

  record BreakRequestOutcome(
      long bindingId,
      long mentorId,
      long apprenticeId,
      int requestType,
      long penaltyMicros,
      Map<String, Object> mentorSnapshot,
      Map<String, Object> apprenticeSnapshot) {}

  record BreakAgreeOutcome(
      long bindingId,
      long mentorId,
      long apprenticeId,
      long requesterId,
      boolean agree,
      Map<String, Object> mentorSnapshot,
      Map<String, Object> apprenticeSnapshot) {}

  private L009MentorPeacefulBreakGuard() {}

  public static boolean isEnabled() {
    return L009ExtensionRegistrar.isEnabled();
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

    BreakRequestOutcome outcome =
        executeBreakRequest(stateDao, Integer.valueOf(characterId), clientSession, requestType, targetId);
    overrides.put("RequestType", outcome.requestType());
    overrides.put("PenaltyExpireTime", outcome.penaltyMicros());
    emitPostRequestPushes(outcome);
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

    BreakAgreeOutcome outcome =
        executeBreakAgree(stateDao, Integer.valueOf(characterId), clientSession, bindingId, agree);
    emitPostAgreePushes(outcome);
  }

  static BreakRequestOutcome executeBreakRequest(
      P12WaveStateDao stateDao,
      Integer expectedCharacterId,
      Session clientSession,
      int requestType,
      long targetId) {
    ensureSchemasCommitted(stateDao);
    return stateDao.runAtomic(
        true,
        conn ->
            executeBreakInTxn(conn, expectedCharacterId, clientSession, requestType, targetId));
  }

  static BreakAgreeOutcome executeBreakAgree(
      P12WaveStateDao stateDao,
      Integer expectedCharacterId,
      Session clientSession,
      long bindingId,
      boolean agree) {
    ensureSchemasCommitted(stateDao);
    return stateDao.runAtomic(
        true,
        conn -> executeBreakAgreeInTxn(conn, expectedCharacterId, clientSession, bindingId, agree));
  }

  static void emitPostRequestPushes(BreakRequestOutcome outcome) {
    boolean negotiate =
        outcome.requestType() == P12FriendMentorService.BREAK_REQUEST_NEGOTIATE;
    int changeType =
        negotiate
            ? L009MentorSnapshotEncoder.CHANGE_TYPE_BREAK_REQUESTED
            : L009MentorSnapshotEncoder.CHANGE_TYPE_BREAK_FORCED;
    String value = (negotiate ? "NEGOTIATE:" : "FORCE_BREAK:") + outcome.bindingId();
    Map<String, Object> changeFields =
        L009MentorSnapshotEncoder.buildMentoringInfoChangeFields(changeType, value);
    emitPairSync(outcome.mentorId(), outcome.mentorSnapshot(), changeFields);
    if (outcome.apprenticeId() != outcome.mentorId()) {
      emitPairSync(outcome.apprenticeId(), outcome.apprenticeSnapshot(), changeFields);
    }
  }

  static void emitPostAgreePushes(BreakAgreeOutcome outcome) {
    if (outcome.agree()) {
      Map<String, Object> changeFields =
          L009MentorSnapshotEncoder.buildMentoringInfoChangeFields(
              L009MentorSnapshotEncoder.CHANGE_TYPE_BREAK_AGREED,
              "BROKEN:" + outcome.bindingId());
      emitPairSync(outcome.mentorId(), outcome.mentorSnapshot(), changeFields);
      if (outcome.apprenticeId() != outcome.mentorId()) {
        emitPairSync(outcome.apprenticeId(), outcome.apprenticeSnapshot(), changeFields);
      }
      return;
    }
    if (outcome.requesterId() > 0L) {
      emitPush(
          outcome.requesterId(),
          L009MentorSnapshotEncoder.OP_S2C_OPPONENT_MENTORING_BREAK_DENIED,
          Map.of());
    }
    emitPush(
        outcome.mentorId(),
        L009MentorSnapshotEncoder.OP_S2C_TOTAL_MENTORING_INFO_CHANGE,
        outcome.mentorSnapshot());
    if (outcome.apprenticeId() != outcome.mentorId()) {
      emitPush(
          outcome.apprenticeId(),
          L009MentorSnapshotEncoder.OP_S2C_TOTAL_MENTORING_INFO_CHANGE,
          outcome.apprenticeSnapshot());
    }
  }

  private static void ensureSchemasCommitted(P12WaveStateDao stateDao) {
    stateDao.runAtomic(
        true,
        conn -> {
          P12FriendMentorService.ensureMentorSchema(conn);
          L009MentorBreakGuardStore.ensureSchema(conn);
          return null;
        });
  }

  private static BreakRequestOutcome executeBreakInTxn(
      Connection conn,
      Integer expectedCharacterId,
      Session clientSession,
      int requestType,
      long targetId)
      throws SQLException {
    long oid = verifyActor(conn, expectedCharacterId, clientSession);
    long now = nowEpochSecond();
    ActiveBreakTarget target = findActiveBreakTarget(conn, oid, targetId);
    SocialBody.require(target != null, "active_binding_not_found");
    long penaltyMicros =
        requestType == P12FriendMentorService.BREAK_REQUEST_NEGOTIATE
            ? applyNegotiateBreak(conn, oid, target, now)
            : applyForceBreak(conn, oid, target, now);
    Map<String, Object> mentorSnap = snapshotFields(conn, target.mentorId(), now);
    Map<String, Object> apprenticeSnap = snapshotFields(conn, target.apprenticeId(), now);
    return new BreakRequestOutcome(
        target.bindingId(),
        target.mentorId(),
        target.apprenticeId(),
        requestType,
        penaltyMicros,
        mentorSnap,
        apprenticeSnap);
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
    return L009MentorSnapshotEncoder.toAppleMicros(penaltyExpireAt);
  }

  private static BreakAgreeOutcome executeBreakAgreeInTxn(
      Connection conn,
      Integer expectedCharacterId,
      Session clientSession,
      long bindingId,
      boolean agree)
      throws SQLException {
    long oid = verifyActor(conn, expectedCharacterId, clientSession);
    long now = nowEpochSecond();
    ActiveBreakTarget target = findActiveBindingById(conn, oid, bindingId);
    SocialBody.require(target != null, "active_binding_not_found");
    SocialBody.require(
        target.breakRequesterId() != 0L
            && target.breakRequesterId() != oid
            && target.breakExpiresAt() > now,
        "break_request_not_pending");
    if (agree) {
      applyPeacefulAgree(conn, target, now);
    } else {
      applyPeacefulDeny(conn, target, now);
    }
    Map<String, Object> mentorSnap = snapshotFields(conn, target.mentorId(), now);
    Map<String, Object> apprenticeSnap = snapshotFields(conn, target.apprenticeId(), now);
    return new BreakAgreeOutcome(
        bindingId,
        target.mentorId(),
        target.apprenticeId(),
        target.breakRequesterId(),
        agree,
        mentorSnap,
        apprenticeSnap);
  }

  private static void applyPeacefulAgree(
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
  }

  private static void applyPeacefulDeny(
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
  }

  private static Map<String, Object> snapshotFields(Connection conn, long characterId, long now)
      throws SQLException {
    boolean online = L009MentorPushBootstrap.isCharacterOnline(characterId);
    var snapshot = L009MentorSnapshotEncoder.querySnapshot(conn, characterId, now, online);
    return L009MentorSnapshotEncoder.buildTotalMentoringFields(snapshot);
  }

  private static void emitPairSync(
      long characterId, Map<String, Object> totalFields, Map<String, Object> changeFields) {
    if (characterId <= 0L) {
      return;
    }
    if (totalFields != null) {
      emitPush(
          characterId,
          L009MentorSnapshotEncoder.OP_S2C_TOTAL_MENTORING_INFO_CHANGE,
          totalFields);
    }
    emitPush(characterId, L009MentorSnapshotEncoder.OP_S2C_MENTORING_INFO_CHANGE, changeFields);
  }

  private static void emitPush(
      long targetCharacterId, int s2cOpcode, Map<String, Object> fields) {
    if (targetCharacterId <= 0L) {
      return;
    }
    Map<String, Object> payload = fields == null ? Map.of() : fields;
    MentorPushHook custom = pushHook;
    if (custom != null) {
      custom.push(targetCharacterId, s2cOpcode, payload);
      return;
    }
    L009MentorPushBootstrap.emitPush(targetCharacterId, s2cOpcode, payload);
  }

  private static long verifyActor(
      Connection conn, Integer expectedCharacterId, Session clientSession) throws SQLException {
    CommunityIdentity actor = CommunityIdentity.owner(conn, clientSession);
    if (expectedCharacterId != null) {
      SocialBody.require(
          expectedCharacterId.intValue() == actor.characterId(),
          "character changed during operation");
    }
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

  private static long nowEpochSecond() {
    return clock.instant().getEpochSecond();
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

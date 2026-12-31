/* 【模块职责】独立处理师徒解约协议 0x394F/0xA7D6/0x1A76、S2C 回包碰撞保护与后提交三推送。
 * 【上游入口与下游输出】L009ExtensionRegistrar 路由进入；通过 P12WaveStateDao 事务提交并驱动 L009MentorPushBootstrap。
 * 【线程模型与不变量】无会话可变状态；强制校验 CommunityIdentity.owner，失败回滚零推送，0x3DD6 启用时告警防碰撞。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整回包开关或校验逻辑后运行 L009MentorBreakProtocolTest。
 */

package org.jfzr.expansion.l009;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12FriendMentorService;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.social.community.CommunityIdentity;
import org.jfzr.social.community.SocialBody;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L009MentorBreakRouter {
  private static final Logger log = LoggerFactory.getLogger(L009MentorBreakRouter.class);

  public static final int OP_C2S_BREAK_MENTOR = P12FriendMentorService.OP_BREAK_MENTOR; // 0x1A76
  public static final int OP_C2S_BREAK_MENTOR_AGREE_IG5 = 0x394F; // 14671
  public static final int OP_C2S_BREAK_MENTOR_AGREE_LEGACY =
      P12FriendMentorService.OP_BREAK_MENTOR_AGREE; // 0xA7D6 (42966)

  public static final int OP_S2C_BREAK_AGREE_DEFAULT = 0xF2DE; // 62174
  public static final int OP_S2C_BREAK_AGREE_IG5_COLLISION = 0x3DD6; // 15830 (PartySystem::SetLeader)

  public static final String PROP_ENABLED = "jfzr.l009.enabled";
  public static final String PROP_BREAK_AGREE_REPLY_OPCODE = "jfzr.l009.breakAgreeReplyOpcode";

  private static final AtomicBoolean COLLISION_WARNED = new AtomicBoolean(false);
  private static volatile Clock clock = Clock.systemUTC();

  private L009MentorBreakRouter() {}

  private record ActiveBreakTarget(
      long bindingId,
      long mentorId,
      long apprenticeId,
      long breakRequesterId,
      long breakExpiresAt) {}

  private record BreakAgreeCommit(
      long bindingId,
      long mentorId,
      long apprenticeId,
      long requesterId,
      boolean agree,
      Map<String, Object> mentorSnapshot,
      Map<String, Object> apprenticeSnapshot) {}

  private record BreakRequestCommit(
      long bindingId,
      long mentorId,
      long apprenticeId,
      int requestType,
      long penaltyMicros,
      Map<String, Object> mentorSnapshot,
      Map<String, Object> apprenticeSnapshot) {}

  public static boolean isEnabled() {
    return Boolean.parseBoolean(System.getProperty(PROP_ENABLED, "true"));
  }

  public static void setClockForTest(Clock testClock) {
    clock = testClock == null ? Clock.systemUTC() : testClock;
  }

  public static int resolveBreakAgreeReplyOpcode() {
    String raw = System.getProperty(PROP_BREAK_AGREE_REPLY_OPCODE, "").trim();
    if (raw.isEmpty()) {
      return OP_S2C_BREAK_AGREE_DEFAULT;
    }
    int parsed = parseOpcode(raw);
    if (parsed == OP_S2C_BREAK_AGREE_IG5_COLLISION) {
      if (COLLISION_WARNED.compareAndSet(false, true)) {
        log.warn(
            "[L009] BreakMentorAgreeRequest 回包已切换至 0x3DD6 (15830)，"
                + "与 PartySystem::SetLeader (p12_s2c_catalog.tsv:L580, NewLeader|wstring) 存在 16-bit 哈希碰撞；"
                + "已启用显式 Result|i32 编码保护，请抓包核实客户端解包无误");
      }
      return OP_S2C_BREAK_AGREE_IG5_COLLISION;
    }
    if (parsed == OP_S2C_BREAK_AGREE_DEFAULT) {
      return OP_S2C_BREAK_AGREE_DEFAULT;
    }
    log.warn(
        "[L009] 未识别的 {}={}，回退至默认 0xF2DE",
        PROP_BREAK_AGREE_REPLY_OPCODE,
        raw);
    return OP_S2C_BREAK_AGREE_DEFAULT;
  }

  public static Packet encodeBreakAgreeReply(int resultCode) {
    int replyOpcode = resolveBreakAgreeReplyOpcode();
    if (replyOpcode == OP_S2C_BREAK_AGREE_IG5_COLLISION) {
      // 显式按 Result|i32 编码 4 字节，避免误用 15830 的 PartySystem::SetLeader (NewLeader|wstring) 布局。
      byte[] body = new PacketWriter().u32(resultCode).toByteArray();
      return new Packet(replyOpcode, body);
    }
    return P12BinaryWireCodec.encodeS2c(replyOpcode, Map.of("Result", resultCode));
  }

  public static boolean supports(int opcode) {
    return opcode == OP_C2S_BREAK_MENTOR_AGREE_IG5
        || opcode == OP_C2S_BREAK_MENTOR_AGREE_LEGACY
        || opcode == OP_C2S_BREAK_MENTOR;
  }

  public static boolean handlePacket(
      P12WaveStateDao dao, Session session, Packet packet, Consumer<Packet> replySender) {
    if (!isEnabled() || dao == null || session == null || packet == null || replySender == null) {
      return false;
    }
    int opcode = packet.opcode();
    if (opcode == OP_C2S_BREAK_MENTOR_AGREE_IG5 || opcode == OP_C2S_BREAK_MENTOR_AGREE_LEGACY) {
      handleBreakAgree(dao, session, packet, replySender);
      return true;
    }
    if (opcode == OP_C2S_BREAK_MENTOR) {
      handleBreakRequest(dao, session, packet, replySender);
      return true;
    }
    return false;
  }

  public static void handleBreakAgree(
      P12WaveStateDao dao, Session session, Packet packet, Consumer<Packet> replySender) {
    try {
      Packet business = SocialBody.businessPacket(session, packet);
      SocialBody body = new SocialBody(business);
      long bindingId = body.oid();
      boolean agree = body.bit();
      body.done();

      ensureMentorSchemaCommitted(dao);
      BreakAgreeCommit committed = executeBreakAgreeTxn(dao, session, bindingId, agree);
      replySender.accept(encodeBreakAgreeReply(0));
      emitBreakAgreePushes(committed);
    } catch (BusinessRejectionException rejected) {
      log.debug("[L009] BreakMentorAgreeRequest 拒绝: {}", rejected.getMessage());
      replySender.accept(encodeBreakAgreeReply(1));
    }
  }

  public static void handleBreakRequest(
      P12WaveStateDao dao, Session session, Packet packet, Consumer<Packet> replySender) {
    var schema = P12BinaryWireCodec.route(OP_C2S_BREAK_MENTOR);
    try {
      Packet business = SocialBody.businessPacket(session, packet);
      SocialBody body = new SocialBody(business);
      int requestType = body.number();
      long targetId = body.oid();
      body.done();
      SocialBody.require(
          requestType == P12FriendMentorService.BREAK_REQUEST_NEGOTIATE
              || requestType == P12FriendMentorService.BREAK_REQUEST_FORCE,
          "invalid_break_request_type");

      ensureMentorSchemaCommitted(dao);
      BreakRequestCommit committed = executeBreakRequestTxn(dao, session, requestType, targetId);
      Map<String, Object> replyFields = new LinkedHashMap<>();
      replyFields.put("Result", 0);
      replyFields.put("RequestType", committed.requestType());
      replyFields.put("PenaltyExpireTime", committed.penaltyMicros());
      replySender.accept(P12BinaryWireCodec.encodeReply(schema, replyFields));
      emitBreakRequestPushes(committed);
    } catch (BusinessRejectionException rejected) {
      log.debug("[L009] BreakMentor 拒绝: {}", rejected.getMessage());
      Map<String, Object> errFields = new LinkedHashMap<>();
      errFields.put("Result", 1);
      errFields.put("RequestType", 0);
      errFields.put("PenaltyExpireTime", 0L);
      replySender.accept(P12BinaryWireCodec.encodeReply(schema, errFields));
    }
  }

  private static BreakAgreeCommit executeBreakAgreeTxn(
      P12WaveStateDao dao, Session session, long bindingId, boolean agree) {
    return dao.runAtomic(
        true,
        conn -> {
          CommunityIdentity actor = CommunityIdentity.owner(conn, session);
          long actorId = actor.characterId();
          long now = nowEpochSecond();
          ActiveBreakTarget target = findActiveBindingById(conn, actorId, bindingId);
          SocialBody.require(target != null, "active_binding_not_found");
          SocialBody.require(
              target.breakRequesterId() != 0L
                  && target.breakRequesterId() != actorId
                  && target.breakExpiresAt() > now,
              "break_request_not_pending");
          updateBreakAgreeRow(conn, bindingId, agree, now);
          Map<String, Object> mentorSnap = snapshotFields(conn, target.mentorId(), now);
          Map<String, Object> apprenticeSnap = snapshotFields(conn, target.apprenticeId(), now);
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

  private static BreakRequestCommit executeBreakRequestTxn(
      P12WaveStateDao dao, Session session, int requestType, long targetId) {
    return dao.runAtomic(
        true,
        conn -> {
          CommunityIdentity actor = CommunityIdentity.owner(conn, session);
          long actorId = actor.characterId();
          long now = nowEpochSecond();
          ActiveBreakTarget target = findActiveBreakTarget(conn, actorId, targetId);
          SocialBody.require(target != null, "active_binding_not_found");
          long penaltyMicros =
              applyBreakRequestMutation(conn, target, actorId, requestType, now);
          Map<String, Object> mentorSnap = snapshotFields(conn, target.mentorId(), now);
          Map<String, Object> apprenticeSnap = snapshotFields(conn, target.apprenticeId(), now);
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

  private static void updateBreakAgreeRow(
      Connection conn, long bindingId, boolean agree, long now) throws SQLException {
    String sql =
        agree
            ? "UPDATE p12_mentor_binding SET status='BROKEN',break_requester_id=0,"
                + "break_requested_at=0,break_expires_at=0,updated_at=? "
                + "WHERE id=? AND status='ACTIVE'"
            : "UPDATE p12_mentor_binding SET break_requester_id=0,"
                + "break_requested_at=0,break_expires_at=0,updated_at=? "
                + "WHERE id=? AND status='ACTIVE'";
    int updated = exec(conn, sql, now, bindingId);
    SocialBody.require(updated == 1, "active_binding_not_found");
  }

  private static long applyBreakRequestMutation(
      Connection conn, ActiveBreakTarget target, long actorId, int requestType, long now)
      throws SQLException {
    if (requestType == P12FriendMentorService.BREAK_REQUEST_NEGOTIATE) {
      SocialBody.require(
          target.breakRequesterId() == 0L || target.breakExpiresAt() <= now,
          "break_request_already_pending");
      long expiresAt = now + P12FriendMentorService.BREAK_NEGOTIATE_WINDOW_SECONDS;
      int updated =
          exec(
              conn,
              "UPDATE p12_mentor_binding SET break_requester_id=?,break_requested_at=?,"
                  + "break_expires_at=?,updated_at=? WHERE id=? AND status='ACTIVE'",
              actorId,
              now,
              expiresAt,
              now,
              target.bindingId());
      SocialBody.require(updated == 1, "active_binding_not_found");
      return 0L;
    }
    int updated =
        exec(
            conn,
            "UPDATE p12_mentor_binding SET status='BROKEN',break_requester_id=0,"
                + "break_requested_at=0,break_expires_at=0,updated_at=? "
                + "WHERE id=? AND status='ACTIVE'",
            now,
            target.bindingId());
    SocialBody.require(updated == 1, "active_binding_not_found");
    long penaltyExpireAt = now + P12FriendMentorService.FORCE_BREAK_PENALTY_SECONDS;
    exec(
        conn,
        "INSERT INTO p12_mentor_penalty(character_id,penalty_expire_at,reason,updated_at) "
            + "VALUES(?,?,?,?) "
            + "ON CONFLICT(character_id) DO UPDATE SET "
            + "penalty_expire_at=excluded.penalty_expire_at,"
            + "reason=excluded.reason,updated_at=excluded.updated_at",
        actorId,
        penaltyExpireAt,
        "FORCE_BREAK",
        now);
    long cooldownUntil = now + P12FriendMentorService.UNBIND_COOLDOWN_SECONDS;
    recordCooldown(conn, target.mentorId(), cooldownUntil);
    recordCooldown(conn, target.apprenticeId(), cooldownUntil);
    return L009MentorSnapshotEncoder.toAppleMicros(penaltyExpireAt);
  }

  private static void emitBreakAgreePushes(BreakAgreeCommit committed) {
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
    Map<String, Object> requesterSnap =
        committed.requesterId() == committed.mentorId()
            ? committed.mentorSnapshot()
            : committed.apprenticeSnapshot();
    L009MentorPushBootstrap.pushBreakDenied(committed.requesterId(), requesterSnap);
  }

  private static void emitBreakRequestPushes(BreakRequestCommit committed) {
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

  private static Map<String, Object> snapshotFields(Connection conn, long characterId, long now)
      throws SQLException {
    boolean online = L009MentorPushBootstrap.isCharacterOnline(characterId);
    var snapshot = L009MentorSnapshotEncoder.querySnapshot(conn, characterId, now, online);
    return L009MentorSnapshotEncoder.buildTotalMentoringFields(snapshot);
  }

  private static void ensureMentorSchemaCommitted(P12WaveStateDao dao) {
    dao.runAtomic(
        true,
        conn -> {
          P12FriendMentorService.ensureMentorSchema(conn);
          return null;
        });
  }

  private static ActiveBreakTarget findActiveBreakTarget(
      Connection conn, long actorId, long targetId) throws SQLException {
    ActiveBreakTarget byId = findActiveBindingById(conn, actorId, targetId);
    if (byId != null) {
      return byId;
    }
    String sql =
        "SELECT id, mentor_id, apprentice_id, break_requester_id, break_expires_at "
            + "FROM p12_mentor_binding "
            + "WHERE status='ACTIVE' AND ((mentor_id=? AND apprentice_id=?) "
            + "OR (apprentice_id=? AND mentor_id=?)) ORDER BY id DESC LIMIT 1";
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

  private static void recordCooldown(Connection conn, long characterId, long cooldownUntil)
      throws SQLException {
    exec(
        conn,
        "INSERT INTO p12_mentor_cooldown(character_id, cooldown_until) VALUES(?,?) "
            + "ON CONFLICT(character_id) DO UPDATE SET cooldown_until=excluded.cooldown_until",
        characterId,
        cooldownUntil);
  }

  private static int exec(Connection conn, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      return ps.executeUpdate();
    }
  }

  private static int parseOpcode(String raw) {
    try {
      if (raw.startsWith("0x") || raw.startsWith("0X")) {
        return Integer.parseInt(raw.substring(2), 16);
      }
      return Integer.parseInt(raw);
    } catch (NumberFormatException ignored) {
      return -1;
    }
  }

  private static long nowEpochSecond() {
    return clock.instant().getEpochSecond();
  }
}

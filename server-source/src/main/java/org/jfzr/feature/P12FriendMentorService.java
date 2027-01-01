/* 【模块职责】区分角色好友与帐号挚友，保留师徒入口和既有跨模块字节读取方法。
 * 【上游入口与下游输出】P12SocialService 调用，0xD2A3 等转交 FriendRequests，0xE9B6 等走师徒流程。
 * 【线程模型与不变量】会话身份不用于猜测对方身份；好友写入走 DAO 的 WAL 事务。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改好友协议请同步核对 FriendRequests，运行 ZenithSocialRegression。
 */

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.MentorReadModel.CharacterMentorProfile;
import org.jfzr.protocol.LoginProtocolCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.social.community.CommunityIdentity;
import org.jfzr.social.community.FriendLedger;
import org.jfzr.social.community.FriendPushBridge;
import org.jfzr.social.community.FriendRequests;
import org.jfzr.social.community.SocialBody;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Wave 3 FriendSystem domain logic covering Friend, Blocking, BestFriend, Present, and Mentor
 * lifecycles (all 31 P12 FriendSystem routes).
 */
public final class P12FriendMentorService {
  private static final Logger log = LoggerFactory.getLogger(P12FriendMentorService.class);

  public static final int OP_ADD_FRIEND = 0x0E4C;
  public static final int OP_DELETE_FRIEND = 0xD891;
  public static final int OP_CANCEL_ADD_FRIEND = 0xE61C;
  public static final int OP_ADD_BLOCKING = 0xF391;
  public static final int OP_CHANGE_BLOCKING = 0xD862;
  public static final int OP_DELETE_BLOCKING = 0x2A79;
  public static final int OP_CHANGE_MEMO = 0xE95A;
  public static final int OP_RESPONSE_ADD_FRIEND = 0xED55;
  public static final int OP_UPDATE_FRIEND_OPTION = 0x72DA;
  public static final int OP_SEND_PRESENT = 0xEDB6;
  public static final int OP_RECEIVE_PRESENT = 0xD10F;
  public static final int OP_REQ_FRIEND_APPLY_INFOS = 6147;
  public static final int OP_REQ_BLOCKING_LIST = 9255;
  public static final int OP_REQ_FRIEND_INFOS = 42678;

  public static final int OP_ADD_BEST_FRIEND = 0xD2A3;
  public static final int OP_RESP_ADD_BEST_FRIEND = 0xA682;
  public static final int OP_CANCEL_BEST_FRIEND = 0x65EF;
  public static final int OP_UPDATE_BEST_MEMO = 0xC172;
  public static final int OP_SEND_BEST_PRESENT = 0x5CC9;
  public static final int OP_RECV_BEST_PRESENT = 0x4FB4;
  public static final int OP_BEST_STACK_INFO = 0x9BEC;
  public static final int OP_BEST_STACK_COMPLETE = 0x8344;
  public static final int OP_SEARCH_ACCOUNT = 0xD41F;

  public static final int OP_REGIST_MENTOR = 0xE9B6;
  public static final int OP_DELETE_MENTOR = 0x1190;
  public static final int OP_APPLY_MENTOR = 0x7663;
  public static final int OP_REPLY_MENTOR = 0xBF03;
  public static final int OP_BREAK_MENTOR = 0x1A76;
  public static final int OP_BREAK_MENTOR_AGREE = 0xA7D6;
  public static final int OP_MENTOR_BOARD_POST = 0x2D4D;
  public static final int OP_MENTOR_BOARD_REPLY = 0x97BE;
  public static final int OP_MENTOR_REGIST_LIST = 0xA2BE;
  public static final int OP_MENTOR_APPLY_LIST = 0xB2C2;
  public static final int OP_MENTOR_BOARD_LIST = 0xBF3E;

  public record MentorBinding(
      long bindingId,
      long mentorId,
      long apprenticeId,
      String status,
      int milestonePoints,
      boolean graduated,
      long updatedAt) {}

  public record MentorRankEntry(
      int rank,
      long mentorId,
      String mentorName,
      long totalMilestonePoints,
      int graduatedCount,
      int activeApprenticeCount) {}

  public record PageResult<T>(List<T> items, int page, int pageSize, int totalCount, int totalPages) {}

  @FunctionalInterface
  public interface MentorPushHook {
    void push(long targetCharacterId, int s2cOpcode, Map<String, Object> fields);
  }

  public static final int GRADUATION_POINTS = 100;
  public static final long GRADUATION_GOLD = 10_000L;
  public static final int GRADUATION_ESSENCE = 5;
  public static final int MAX_ACTIVE_APPRENTICES_PER_MENTOR = 3;
  public static final int MAX_ACTIVE_MENTORS_PER_APPRENTICE = 1;
  public static final int MAX_PENDING_MENTOR_APPLICATIONS = 10;
  public static final long UNBIND_COOLDOWN_SECONDS = 86_400L;

  static volatile Clock clock = Clock.systemUTC();

  private record ActiveCharacter(long accountId, int level) {}

  private record BreakTarget(long mentorId, long apprenticeId, String status) {}

  public static final int BREAK_REQUEST_NEGOTIATE = 1;
  public static final int BREAK_REQUEST_FORCE = 2;
  public static final int S2C_PLAYER_INFO_CHANGE = 9317;
  public static final int S2C_TOTAL_MENTORING_INFO_CHANGE = 48288;
  public static final int S2C_OPPONENT_MENTORING_BREAK_DENIED = 57063;
  public static final int MAX_MENTOR_TITLE_LENGTH = 100;
  public static final int MAX_MENTOR_MESSAGE_LENGTH = 500;
  public static final int MAX_BOARD_CONTENT_LENGTH = 1000;
  // Named default durations (pending stock XML override; centralized here without altering graduation/cap constants)
  public static final long MENTOR_REGIST_EXPIRE_SECONDS = 7L * 24L * 3600L;
  public static final long MENTOR_APPLY_EXPIRE_SECONDS = 7L * 24L * 3600L;
  public static final long BREAK_NEGOTIATE_WINDOW_SECONDS = 24L * 3600L;
  public static final long FORCE_BREAK_PENALTY_SECONDS = 24L * 3600L;

  private static volatile MentorPushHook pushHook;

  public static void setPushHook(MentorPushHook hook) {
    pushHook = hook;
  }

  private static void emitPush(
      long targetCharacterId, int s2cOpcode, Map<String, Object> fields) {
    MentorPushHook hook = pushHook;
    if (hook != null && targetCharacterId > 0) {
      hook.push(targetCharacterId, s2cOpcode, fields == null ? Map.of() : fields);
    }
  }

  private P12FriendMentorService() {}

  static long nowEpochSecond() {
    return clock.instant().getEpochSecond();
  }

  public static void ensureMentorSchema(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS p12_mentor_registration (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            character_id INTEGER NOT NULL,
            actor_name TEXT NOT NULL,
            time_type INTEGER NOT NULL DEFAULT 0,
            title TEXT NOT NULL DEFAULT '',
            message TEXT NOT NULL DEFAULT '',
            active INTEGER NOT NULL DEFAULT 1,
            updated_at INTEGER NOT NULL
          )
          """);
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS p12_mentor_binding (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            regist_id INTEGER NOT NULL DEFAULT 0,
            mentor_id INTEGER NOT NULL,
            apprentice_id INTEGER NOT NULL,
            status TEXT NOT NULL DEFAULT 'PENDING' CHECK(status IN ('PENDING','ACTIVE','BROKEN','GRADUATED')),
            milestone_points INTEGER NOT NULL DEFAULT 0,
            graduation_claimed INTEGER NOT NULL DEFAULT 0,
            break_requester_id INTEGER NOT NULL DEFAULT 0,
            break_requested_at INTEGER NOT NULL DEFAULT 0,
            break_expires_at INTEGER NOT NULL DEFAULT 0,
            title TEXT NOT NULL DEFAULT '',
            message TEXT NOT NULL DEFAULT '',
            time_type INTEGER NOT NULL DEFAULT 0,
            updated_at INTEGER NOT NULL
          )
          """);
      st.execute(
          """
          CREATE UNIQUE INDEX IF NOT EXISTS idx_p12_mentor_pair_unique
          ON p12_mentor_binding(mentor_id, apprentice_id)
          WHERE status IN ('PENDING','ACTIVE','GRADUATED')
          """);
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS p12_mentor_board (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            author_id INTEGER NOT NULL,
            parent_id INTEGER NOT NULL DEFAULT 0,
            title TEXT NOT NULL DEFAULT '',
            content TEXT NOT NULL DEFAULT '',
            created_at INTEGER NOT NULL
          )
          """);
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS p12_mentor_milestone_log (
            binding_id INTEGER NOT NULL,
            clear_key TEXT NOT NULL,
            points_delta INTEGER NOT NULL,
            created_at INTEGER NOT NULL,
            PRIMARY KEY (binding_id, clear_key)
          )
          """);
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS p12_mentor_penalty (
            character_id INTEGER PRIMARY KEY,
            penalty_expire_at INTEGER NOT NULL DEFAULT 0,
            reason TEXT NOT NULL DEFAULT '',
            updated_at INTEGER NOT NULL
          )
          """);
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS p12_mentor_cooldown (
            character_id INTEGER PRIMARY KEY,
            cooldown_until INTEGER NOT NULL
          )
          """);
    }
    ensureBindingColumns(conn);
    ensurePenaltyColumns(conn);
  }

  private static void ensureBindingColumns(Connection conn) throws SQLException {
    Set<String> cols = tableColumns(conn, "p12_mentor_binding");
    try (Statement st = conn.createStatement()) {
      if (!cols.contains("break_requester_id")) {
        st.execute(
            "ALTER TABLE p12_mentor_binding ADD COLUMN break_requester_id INTEGER NOT NULL DEFAULT 0");
      }
      if (!cols.contains("break_requested_at")) {
        st.execute(
            "ALTER TABLE p12_mentor_binding ADD COLUMN break_requested_at INTEGER NOT NULL DEFAULT 0");
      }
      if (!cols.contains("break_expires_at")) {
        st.execute(
            "ALTER TABLE p12_mentor_binding ADD COLUMN break_expires_at INTEGER NOT NULL DEFAULT 0");
      }
      if (!cols.contains("title")) {
        st.execute("ALTER TABLE p12_mentor_binding ADD COLUMN title TEXT NOT NULL DEFAULT ''");
      }
      if (!cols.contains("message")) {
        st.execute("ALTER TABLE p12_mentor_binding ADD COLUMN message TEXT NOT NULL DEFAULT ''");
      }
      if (!cols.contains("time_type")) {
        st.execute(
            "ALTER TABLE p12_mentor_binding ADD COLUMN time_type INTEGER NOT NULL DEFAULT 0");
      }
    }
  }

  private static void ensurePenaltyColumns(Connection conn) throws SQLException {
    Set<String> cols = tableColumns(conn, "p12_mentor_penalty");
    if (!cols.contains("reason")) {
      try (Statement st = conn.createStatement()) {
        st.execute("ALTER TABLE p12_mentor_penalty ADD COLUMN reason TEXT NOT NULL DEFAULT ''");
      }
    }
  }

  private static Set<String> tableColumns(Connection conn, String tableName) throws SQLException {
    Set<String> columns = new HashSet<>();
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("PRAGMA table_info(" + tableName + ")")) {
      while (rs.next()) {
        columns.add(rs.getString("name"));
      }
    }
    return columns;
  }

  public static void handleFriendSystem(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    try {
      Packet decoded = SocialBody.businessPacket(clientSession, packet);
      if (FriendPushBridge.handleReadList(
          stateDao, characterId, clientSession, decoded, overrides)) {
        return;
      }
      if (!handleMentor(stateDao, characterId, clientSession, decoded, overrides)) {
        FriendRequests.apply(stateDao, characterId, clientSession, decoded, overrides);
      }
    } catch (BusinessRejectionException rejected) {
      SocialBody.reject(packet, overrides);
    }
  }

  private static boolean isMentorOpcode(int opcode) {
    return switch (opcode) {
      case OP_REGIST_MENTOR, OP_DELETE_MENTOR, OP_APPLY_MENTOR, OP_REPLY_MENTOR,
          OP_BREAK_MENTOR, OP_BREAK_MENTOR_AGREE, OP_MENTOR_BOARD_POST, OP_MENTOR_BOARD_REPLY,
          OP_MENTOR_REGIST_LIST, OP_MENTOR_APPLY_LIST, OP_MENTOR_BOARD_LIST -> true;
      default -> false;
    };
  }

  private static CommunityIdentity resolveMentorActor(
      P12WaveStateDao stateDao, int characterId, Session clientSession) {
    return stateDao.runAtomic(true, conn -> {
      CommunityIdentity actor = CommunityIdentity.owner(conn, clientSession);
      SocialBody.require(characterId == actor.characterId(), "character changed during operation");
      return actor;
    });
  }

  private static boolean handleMentor(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    int opcode = packet.opcode();
    if (!isMentorOpcode(opcode)) {
      return false;
    }
    CommunityIdentity actor = resolveMentorActor(stateDao, characterId, clientSession);
    long oid = actor.characterId();
    tryLazyAutoGraduation(stateDao, actor, overrides);
    String actorName = actor.name();
    byte[] body = packet.body() == null ? new byte[0] : packet.body();
    if (opcode == OP_REGIST_MENTOR) {
      handleMentorRegist(stateDao, oid, actorName, packet, overrides);
      return true;
    }
    if (opcode == OP_APPLY_MENTOR) {
      handleMentorApply(stateDao, oid, actorName, packet, overrides);
      return true;
    }
    if (opcode == OP_REPLY_MENTOR) {
      handleMentorReply(stateDao, oid, packet, overrides);
      return true;
    }
    if (opcode == OP_DELETE_MENTOR) {
      handleMentorDelete(stateDao, oid, packet, overrides);
      return true;
    }
    if (opcode == OP_BREAK_MENTOR) {
      handleMentorBreak(stateDao, oid, packet, overrides);
      return true;
    }
    if (opcode == OP_BREAK_MENTOR_AGREE) {
      handleMentorBreakAgree(stateDao, oid, packet, overrides);
      return true;
    }
    if (opcode == OP_MENTOR_BOARD_POST) {
      handleMentorBoardPost(stateDao, oid, packet, overrides);
      return true;
    }
    if (opcode == OP_MENTOR_BOARD_REPLY) {
      handleMentorBoardReply(stateDao, oid, packet, overrides);
      return true;
    }
    return handleMentorList(stateDao, oid, opcode, body, overrides);
  }

  private static void handleMentorRegist(
      P12WaveStateDao stateDao,
      long oid,
      String actorName,
      Packet packet,
      Map<String, Object> overrides) {
    SocialBody body = new SocialBody(packet);
    int timeType = body.u16();
    String title = validateText(body.text(), MAX_MENTOR_TITLE_LENGTH, false, "invalid_mentor_title");
    String message =
        validateText(body.text(), MAX_MENTOR_MESSAGE_LENGTH, false, "invalid_mentor_message");
    body.done();

    long now = nowEpochSecond();
    long registId = registerMentor(stateDao, oid, actorName, timeType, title, message);
    CharacterMentorProfile profile =
        stateDao.runAtomic(false, conn -> MentorReadModel.queryCharacterProfile(conn, oid));
    overrides.put("OidRegist", registId);
    overrides.put("OidPlayer", oid);
    overrides.put("ClassType", profile.classType());
    overrides.put("CharacterName", actorName);
    overrides.put("Title", title);
    overrides.put("Message", message);
    overrides.put("Level", profile.level());
    overrides.put("TimeType", timeType);
    overrides.put("VillageDps", profile.villageDps());
    overrides.put("IsOverCome", profile.isOvercome());
    overrides.put("ExpiredTime", toAppleMicros(now + MENTOR_REGIST_EXPIRE_SECONDS));
  }

  private static void handleMentorApply(
      P12WaveStateDao stateDao,
      long oid,
      String actorName,
      Packet packet,
      Map<String, Object> overrides) {
    byte[] raw = packet.body() == null ? new byte[0] : packet.body();
    SocialBody.require(raw.length >= 16, "mentor_apply_short_body");
    SocialBody body = new SocialBody(packet);
    long targetRegist = readNonNegativeLong(body, "invalid_mentor_regist_id");
    long targetMentor = body.oid();
    int timeType = 0;
    String title = "";
    String message = "";
    if (raw.length > 16) {
      timeType = body.u16();
      title = validateText(body.text(), MAX_MENTOR_TITLE_LENGTH, false, "invalid_mentor_title");
      message =
          validateText(body.text(), MAX_MENTOR_MESSAGE_LENGTH, false, "invalid_mentor_message");
    }
    body.done();
    SocialBody.require(
        targetRegist >= 0 && targetMentor > 0 && targetMentor != oid, "invalid_mentor_target");

    CharacterMentorProfile profile =
        stateDao.runAtomic(false, conn -> MentorReadModel.queryCharacterProfile(conn, oid));
    SocialBody.require(
        profile.level() < MentorGraduation.GRADUATION_LEVEL, "apprentice_already_graduated_level");

    long now = nowEpochSecond();
    ApplyOutcome outcome =
        applyMentorWithDetails(stateDao, targetRegist, targetMentor, oid, timeType, title, message);
    overrides.put("OidApply", outcome.applyId());
    overrides.put("OidRegist", outcome.registId());
    overrides.put("OidPlayer", oid);
    overrides.put("ClassType", profile.classType());
    overrides.put("CharacterName", actorName);
    overrides.put("Title", title);
    overrides.put("Message", message);
    overrides.put("Level", profile.level());
    overrides.put("TimeType", timeType);
    overrides.put("VillageDps", profile.villageDps());
    overrides.put("IsOverCome", profile.isOvercome());
    overrides.put("ExpiredTime", toAppleMicros(now + MENTOR_APPLY_EXPIRE_SECONDS));
  }

  private static void handleMentorReply(
      P12WaveStateDao stateDao, long oid, Packet packet, Map<String, Object> overrides) {
    SocialBody body = new SocialBody(packet);
    long applyId = body.oid();
    boolean accept = body.bit();
    body.done();
    if (!replyMentor(stateDao, oid, applyId, accept)) {
      throw new BusinessRejectionException("mentor_reply_unmatched");
    }
  }

  private static void handleMentorDelete(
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

  private static void handleMentorBreak(
      P12WaveStateDao stateDao, long oid, Packet packet, Map<String, Object> overrides) {
    SocialBody body = new SocialBody(packet);
    int requestType = body.number();
    long targetId = body.oid();
    body.done();
    SocialBody.require(
        requestType == BREAK_REQUEST_NEGOTIATE || requestType == BREAK_REQUEST_FORCE,
        "invalid_break_request_type");

    BreakOutcome outcome =
        stateDao.runAtomic(
            true,
            conn -> {
              ensureMentorSchema(conn);
              long now = nowEpochSecond();
              ActiveBreakTarget target = findActiveBreakTarget(conn, oid, targetId);
              SocialBody.require(target != null, "active_binding_not_found");
              long peerId = target.mentorId() == oid ? target.apprenticeId() : target.mentorId();
              boolean peerIsMentor = peerId == target.mentorId();
              if (requestType == BREAK_REQUEST_NEGOTIATE) {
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
                return new BreakOutcome(peerId, target.bindingId(), expiresAt, 0L, peerIsMentor);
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
              return new BreakOutcome(
                  peerId, target.bindingId(), 0L, toAppleMicros(penaltyExpireAt), peerIsMentor);
            });
    overrides.put("RequestType", requestType);
    overrides.put("PenaltyExpireTime", outcome.penaltyMicros());
    if (requestType == BREAK_REQUEST_NEGOTIATE) {
      emitPush(
          outcome.peerId(),
          S2C_TOTAL_MENTORING_INFO_CHANGE,
          buildNegotiateBreakFields(
              outcome.peerIsMentor(), oid, outcome.bindingId(), outcome.breakExpiresAt()));
    } else {
      emitPush(outcome.peerId(), S2C_TOTAL_MENTORING_INFO_CHANGE, buildBrokenMentoringFields());
    }
  }

  private static void handleMentorBreakAgree(
      P12WaveStateDao stateDao, long oid, Packet packet, Map<String, Object> overrides) {
    SocialBody body = new SocialBody(packet);
    long bindingId = body.oid();
    boolean agree = body.bit();
    body.done();

    long requesterId =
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
                long cooldownUntil = now + UNBIND_COOLDOWN_SECONDS;
                recordUnbindCooldown(conn, target.mentorId(), cooldownUntil);
                recordUnbindCooldown(conn, target.apprenticeId(), cooldownUntil);
                return target.breakRequesterId();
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
    if (requesterId > 0) {
      if (agree) {
        emitPush(requesterId, S2C_TOTAL_MENTORING_INFO_CHANGE, buildBrokenMentoringFields());
      } else {
        emitPush(requesterId, S2C_OPPONENT_MENTORING_BREAK_DENIED, Map.of());
      }
    }
  }

  private static void handleMentorBoardPost(
      P12WaveStateDao stateDao, long oid, Packet packet, Map<String, Object> overrides) {
    SocialBody body = new SocialBody(packet);
    String title =
        validateText(body.text(), MAX_MENTOR_TITLE_LENGTH, true, "invalid_mentor_board_title");
    String content =
        validateText(body.text(), MAX_BOARD_CONTENT_LENGTH, true, "invalid_mentor_board_content");
    body.done();
    postBoard(stateDao, oid, 0L, title, content);
    overrides.put("BlockReason", "");
    overrides.put("BlockExpiration", 0L);
  }

  private static void handleMentorBoardReply(
      P12WaveStateDao stateDao, long oid, Packet packet, Map<String, Object> overrides) {
    SocialBody body = new SocialBody(packet);
    long parentId = body.oid();
    String content =
        validateText(body.text(), MAX_BOARD_CONTENT_LENGTH, true, "invalid_mentor_board_content");
    body.done();
    postBoard(stateDao, oid, parentId, "", content);
  }

  private static boolean handleMentorList(
      P12WaveStateDao stateDao, long oid, int opcode, byte[] body, Map<String, Object> overrides) {
    int page = body.length >= 2 ? Math.max(1, (body[0] & 0xFF) | ((body[1] & 0xFF) << 8)) : 1;
    int pageSize =
        body.length >= 4 ? Math.max(1, Math.min(50, (body[2] & 0xFF) | ((body[3] & 0xFF) << 8))) : 10;
    if (opcode == OP_MENTOR_REGIST_LIST) {
      var res = MentorReadModel.listRegistrationsPage(stateDao, page, pageSize);
      fillListOverrides(overrides, res, "RegistLists", MentorReadModel.encodeRegistList(res.items()));
      return true;
    }
    if (opcode == OP_MENTOR_APPLY_LIST) {
      var res = MentorReadModel.listAppliesPage(stateDao, oid, page, pageSize);
      fillListOverrides(overrides, res, "ApplyInfos", MentorReadModel.encodeApplyList(res.items()));
      return true;
    }
    if (opcode == OP_MENTOR_BOARD_LIST) {
      var res = MentorReadModel.listBoardPage(stateDao, page, pageSize);
      fillListOverrides(overrides, res, "BoardList", MentorReadModel.encodeBoardList(res.items()));
      return true;
    }
    return false;
  }

  private record ApplyOutcome(long applyId, long registId) {}

  private record DeleteOutcome(long oidRegist, long oidApply) {}

  private record ActiveBreakTarget(
      long bindingId, long mentorId, long apprenticeId, long breakRequesterId, long breakExpiresAt) {}

  private record BreakOutcome(
      long peerId, long bindingId, long breakExpiresAt, long penaltyMicros, boolean peerIsMentor) {}

  record PartyStageClearOutcome(
      int advanced, List<MentorGraduation.GraduatedPair> graduatedPairs) {}

  private record CharacterWalletView(String name, long gold) {}

  private record GraduationPushSnapshot(
      CharacterWalletView mentor,
      CharacterWalletView apprentice,
      int mentorGraduatedCount,
      boolean mentorHasActiveApprentice,
      long graduatedAt) {}

  private static Map<String, Object> buildNegotiateBreakFields(
      boolean peerIsMentor, long requesterId, long bindingId, long breakExpiresAt) {
    return Map.of(
        "Type_1", peerIsMentor ? "MENTOR" : "MENTEE",
        "OidPlayer_11", requesterId,
        "OidRequest_34", bindingId,
        "OidPlayer_35", requesterId,
        "ExpireDate_36", toAppleMicros(breakExpiresAt));
  }

  private static Map<String, Object> buildBrokenMentoringFields() {
    return Map.of(
        "Type_1", "NONE",
        "OidPlayer_11", 0L,
        "OidRequest_34", 0L,
        "OidPlayer_35", 0L,
        "ExpireDate_36", 0L);
  }

  private static long readNonNegativeLong(SocialBody body, String reason) {
    long lo = Integer.toUnsignedLong(body.number());
    long hi = Integer.toUnsignedLong(body.number());
    long value = lo | (hi << 32);
    SocialBody.require(value >= 0L, reason);
    return value;
  }

  private static String validateText(
      String raw, int maxLen, boolean requireNonBlank, String reason) {
    SocialBody.require(raw != null && raw.length() <= maxLen, reason);
    SocialBody.require(raw.chars().noneMatch(Character::isISOControl), reason);
    if (requireNonBlank) {
      SocialBody.require(!raw.isBlank(), reason);
    }
    return raw;
  }

  static long toAppleMicros(long epochSeconds) {
    if (epochSeconds <= 0L) {
      return 0L;
    }
    LocalDateTime utc = LocalDateTime.ofInstant(Instant.ofEpochSecond(epochSeconds), ZoneOffset.UTC);
    return LoginProtocolCodec.appleMicroseconds(utc);
  }

  private static void requireNotInPenalty(Connection conn, long characterId, long now)
      throws SQLException {
    if (MentorReadModel.queryPenaltyExpireAt(conn, characterId) > now) {
      throw new BusinessRejectionException("mentor_penalty_active");
    }
  }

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

  public static long registerMentor(
      P12WaveStateDao stateDao, long mentorId, String actorName, int timeType, String title, String message) {
    return stateDao.runAtomic(
        true,
        conn -> {
          ensureMentorSchema(conn);
          long now = nowEpochSecond();
          requireNotInPenalty(conn, mentorId, now);
          CommunityIdentity.requireDirectory(conn);
          ActiveCharacter mentor = activeCharacter(conn, mentorId);
          SocialBody.require(mentor.level() >= MentorGraduation.GRADUATION_LEVEL, "mentor_level_too_low");
          exec(conn, "UPDATE p12_mentor_registration SET active=0 WHERE character_id=?", mentorId);
          exec(
              conn,
              "INSERT INTO p12_mentor_registration(character_id,actor_name,time_type,title,message,active,updated_at) "
                  + "VALUES(?,?,?,?,?,1,?)",
              mentorId,
              actorName == null ? "" : actorName,
              timeType,
              title == null ? "" : title,
              message == null ? "" : message,
              now);
          return scalar(conn, "SELECT last_insert_rowid()");
        });
  }

  public static long applyMentor(
      P12WaveStateDao stateDao, long registId, long mentorId, long apprenticeId) {
    return applyMentorWithDetails(stateDao, registId, mentorId, apprenticeId, 0, "", "").applyId();
  }

  private static ApplyOutcome applyMentorWithDetails(
      P12WaveStateDao stateDao,
      long registId,
      long mentorId,
      long apprenticeId,
      int timeType,
      String title,
      String message) {
    if (registId < 0 || mentorId <= 0 || apprenticeId <= 0 || mentorId == apprenticeId) {
      throw new BusinessRejectionException("invalid_mentor_pair");
    }
    return stateDao.runAtomic(
        true,
        conn -> {
          ensureMentorSchema(conn);
          long now = nowEpochSecond();
          CommunityIdentity.requireDirectory(conn);
          ActiveCharacter mentor = activeCharacter(conn, mentorId);
          ActiveCharacter apprentice = activeCharacter(conn, apprenticeId);
          SocialBody.require(mentor.accountId() != apprentice.accountId(), "same_account_mentor_apply");
          requireApprenticeNotGraduated(conn, apprenticeId);
          requireMentorAndApprenticeLevels(mentor.level(), apprentice.level());
          requireActiveMentorRegistration(conn, registId, mentorId);
          long effectiveRegistId =
              registId > 0 ? registId : MentorReadModel.queryActiveRegistrationId(conn, mentorId);
          requireNotBlockedByMentor(conn, mentor.accountId(), apprentice.accountId());
          validateMentorApplication(conn, mentorId, apprenticeId);
          requireNotInPenalty(conn, apprenticeId, now);
          requireNotInPenalty(conn, mentorId, now);
          exec(
              conn,
              "INSERT INTO p12_mentor_binding(regist_id,mentor_id,apprentice_id,status,milestone_points,"
                  + "graduation_claimed,title,message,time_type,updated_at) "
                  + "VALUES(?,?,?,'PENDING',0,0,?,?,?,?)",
              effectiveRegistId,
              mentorId,
              apprenticeId,
              title == null ? "" : title,
              message == null ? "" : message,
              timeType,
              now);
          long applyId = scalar(conn, "SELECT last_insert_rowid()");
          return new ApplyOutcome(applyId, effectiveRegistId);
        });
  }

  private static ActiveCharacter activeCharacter(Connection conn, long characterId)
      throws SQLException {
    String sql = "SELECT ch.account_id, ch.level FROM game_character ch JOIN account a ON a.id=ch.account_id "
        + "WHERE ch.id=? AND ch.delete_at IS NULL AND a.banned=0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        SocialBody.require(rs.next(), "mentor_character_unavailable");
        long accountId = rs.getLong(1);
        int level = rs.getInt(2);
        SocialBody.require(accountId > 0, "mentor_character_unavailable");
        return new ActiveCharacter(accountId, level);
      }
    }
  }

  private static void requireMentorAndApprenticeLevels(int mentorLevel, int apprenticeLevel) {
    SocialBody.require(mentorLevel >= MentorGraduation.GRADUATION_LEVEL, "mentor_level_too_low");
    SocialBody.require(apprenticeLevel < MentorGraduation.GRADUATION_LEVEL, "apprentice_level_too_high");
  }

  private static void requireApprenticeNotGraduated(Connection conn, long apprenticeId)
      throws SQLException {
    long graduatedBinding =
        scalar(
            conn,
            "SELECT COUNT(*) FROM p12_mentor_binding WHERE apprentice_id=? AND status='GRADUATED'",
            apprenticeId);
    if (graduatedBinding > 0) {
      throw new BusinessRejectionException("apprentice_already_graduated");
    }
    MentorGraduation.ensureClaimSchema(conn);
    long graduatedClaim =
        scalar(
            conn,
            "SELECT COUNT(*) FROM p12_mentor_reward_claim WHERE apprentice_id=? AND UPPER(milestone_id)=?",
            apprenticeId,
            MentorGraduation.GRADUATION_MILESTONE_ID);
    if (graduatedClaim > 0) {
      throw new BusinessRejectionException("apprentice_already_graduated");
    }
  }

  private static void requireNotOnUnbindCooldown(
      Connection conn, long mentorId, long apprenticeId, long now) throws SQLException {
    long activeCooldowns =
        scalar(
            conn,
            "SELECT COUNT(*) FROM p12_mentor_cooldown WHERE character_id IN (?,?) AND cooldown_until>?",
            mentorId,
            apprenticeId,
            now);
    if (activeCooldowns > 0) {
      throw new BusinessRejectionException("mentor_unbind_cooldown_active");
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

  private static void requireActiveMentorRegistration(
      Connection conn, long registId, long mentorId) throws SQLException {
    long matched = registId > 0
        ? scalar(conn, "SELECT COUNT(*) FROM p12_mentor_registration WHERE id=? AND character_id=? AND active=1", registId, mentorId)
        : scalar(conn, "SELECT COUNT(*) FROM p12_mentor_registration WHERE character_id=? AND active=1", mentorId);
    SocialBody.require(matched > 0, "inactive_mentor_registration");
  }


  private static void requireNotBlockedByMentor(
      Connection conn, long mentorAccountId, long apprenticeAccountId) throws SQLException {
    if (FriendLedger.isBlockedBetweenAccounts(conn, mentorAccountId, apprenticeAccountId)) {
      throw new BusinessRejectionException("blocked_by_mentor");
    }
  }

  public static boolean replyMentor(
      P12WaveStateDao stateDao, long mentorId, long applyId, boolean accept) {
    String next = accept ? "ACTIVE" : "BROKEN";
    long acceptedApprenticeId =
        stateDao.runAtomic(
            true,
            conn -> {
              ensureMentorSchema(conn);
              long now = nowEpochSecond();
              long apprenticeId = 0L;
              if (accept) {
                apprenticeId = findPendingApprenticeId(conn, applyId, mentorId);
                if (apprenticeId <= 0 || !hasActiveMentorRoom(conn, mentorId, apprenticeId)) {
                  return -1L;
                }
                CommunityIdentity.requireDirectory(conn);
                ActiveCharacter mentor = activeCharacter(conn, mentorId);
                ActiveCharacter apprentice = activeCharacter(conn, apprenticeId);
                SocialBody.require(
                    mentor.accountId() != apprentice.accountId(), "same_account_mentor_apply");
                requireApprenticeNotGraduated(conn, apprenticeId);
                requireMentorAndApprenticeLevels(mentor.level(), apprentice.level());
                if (FriendLedger.isBlockedBetweenAccounts(
                    conn, mentor.accountId(), apprentice.accountId())) {
                  return -1L;
                }
                requireNotOnUnbindCooldown(conn, mentorId, apprenticeId, now);
                if (MentorReadModel.queryPenaltyExpireAt(conn, mentorId) > now
                    || MentorReadModel.queryPenaltyExpireAt(conn, apprenticeId) > now) {
                  return -1L;
                }
              }
              int n =
                  exec(
                      conn,
                      "UPDATE p12_mentor_binding SET status=?,updated_at=? WHERE id=? AND mentor_id=? AND status='PENDING'",
                      next,
                      now,
                      applyId,
                      mentorId);
              return n == 1 ? apprenticeId : -1L;
            });
    if (acceptedApprenticeId < 0L) {
      return false;
    }
    if (accept && acceptedApprenticeId > 0L) {
      Map<String, Object> changeFields = Map.of("OidPlayer", acceptedApprenticeId);
      emitPush(mentorId, S2C_TOTAL_MENTORING_INFO_CHANGE, changeFields);
      emitPush(acceptedApprenticeId, S2C_TOTAL_MENTORING_INFO_CHANGE, Map.of("OidPlayer", mentorId));
    }
    return true;
  }

  private static void validateMentorApplication(Connection conn, long mentorId, long apprenticeId)
      throws SQLException {
    ActiveCharacter mentor = activeCharacter(conn, mentorId);
    ActiveCharacter apprentice = activeCharacter(conn, apprenticeId);
    if (mentor.accountId() == apprentice.accountId()) {
      throw new BusinessRejectionException("same_account_mentor_forbidden");
    }
    requireApprenticeNotGraduated(conn, apprenticeId);
    requireMentorAndApprenticeLevels(mentor.level(), apprentice.level());
    requireNotOnUnbindCooldown(conn, mentorId, apprenticeId, nowEpochSecond());
    long existingPair =
        scalar(
            conn,
            "SELECT COUNT(*) FROM p12_mentor_binding WHERE status IN ('PENDING','ACTIVE','GRADUATED') "
                + "AND ((mentor_id=? AND apprentice_id=?) OR (mentor_id=? AND apprentice_id=?))",
            mentorId,
            apprenticeId,
            apprenticeId,
            mentorId);
    if (existingPair > 0) {
      throw new BusinessRejectionException("mentor_pair_already_bound");
    }
    if (scalar(conn, "SELECT COUNT(*) FROM p12_mentor_binding WHERE apprentice_id=? AND status='PENDING'", apprenticeId)
        >= MAX_PENDING_MENTOR_APPLICATIONS) {
      throw new BusinessRejectionException("mentor_pending_limit_reached");
    }
    if (!hasActiveMentorRoom(conn, mentorId, apprenticeId)) {
      throw new BusinessRejectionException("mentor_active_limit_reached");
    }
  }

  private static long findPendingApprenticeId(Connection conn, long applyId, long mentorId)
      throws SQLException {
    String sql = "SELECT apprentice_id FROM p12_mentor_binding WHERE id=? AND mentor_id=? AND status='PENDING'";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, applyId);
      ps.setLong(2, mentorId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static boolean hasActiveMentorRoom(Connection conn, long mentorId, long apprenticeId)
      throws SQLException {
    long mentorActive =
        scalar(conn, "SELECT COUNT(*) FROM p12_mentor_binding WHERE mentor_id=? AND status='ACTIVE'", mentorId);
    long apprenticeActive =
        scalar(conn, "SELECT COUNT(*) FROM p12_mentor_binding WHERE apprentice_id=? AND status='ACTIVE'", apprenticeId);
    return mentorActive < MAX_ACTIVE_APPRENTICES_PER_MENTOR
        && apprenticeActive < MAX_ACTIVE_MENTORS_PER_APPRENTICE;
  }

  public static void deleteMentorRegistration(P12WaveStateDao stateDao, long mentorId) {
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

  public static void breakMentorBinding(P12WaveStateDao stateDao, long actorId, long bindingId) {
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

  public static void breakOrDeleteMentor(P12WaveStateDao stateDao, long actorId, boolean deleteRegist) {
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

  public static MentorBinding recordMilestone(
      P12WaveStateDao stateDao, long bindingId, int pointsDelta) {
    if (bindingId <= 0 || pointsDelta <= 0) {
      throw new BusinessRejectionException("invalid_milestone_delta");
    }
    return stateDao.runAtomic(
        true,
        conn -> {
          ensureMentorSchema(conn);
          int updated =
              exec(
                  conn,
                  "UPDATE p12_mentor_binding SET milestone_points=milestone_points+?,updated_at=? "
                      + "WHERE id=? AND status='ACTIVE'",
                  pointsDelta,
                  nowEpochSecond(),
                  bindingId);
          if (updated != 1) {
            throw new BusinessRejectionException("binding_not_active");
          }
          return MentorReadModel.queryBinding(conn, bindingId);
        });
  }

  public static boolean claimGraduation(P12WaveStateDao stateDao, long bindingId) {
    return MentorGraduation.claim(stateDao, bindingId);
  }

  public static boolean onApprenticeLevelUp(
      P12WaveStateDao stateDao, long apprenticeId, int currentLevel) {
    return P12SocialService.onApprenticeLevelUp(stateDao, apprenticeId, currentLevel);
  }

  static MentorGraduation.GraduatedPair onApprenticeLevelUpGraduated(
      P12WaveStateDao stateDao, long apprenticeId, int currentLevel) {
    if (stateDao == null || apprenticeId <= 0 || currentLevel < MentorGraduation.GRADUATION_LEVEL) {
      return null;
    }
    try {
      return MentorGraduation.autoGraduateOnLevelUpWithPair(stateDao, apprenticeId, currentLevel);
    } catch (BusinessRejectionException rejected) {
      log.warn(
          "[mentor] auto-graduation deferred on level up apprentice={} level={} reason={}",
          apprenticeId,
          currentLevel,
          rejected.getMessage());
      return null;
    }
  }

  public static int onPartyStageCleared(
      P12WaveStateDao stateDao,
      Collection<Long> memberCharacterIds,
      int pointsDelta,
      String clearKey) {
    return P12SocialService.onPartyStageCleared(
        stateDao, memberCharacterIds, pointsDelta, clearKey);
  }

  static PartyStageClearOutcome onPartyStageClearedWithGraduations(
      P12WaveStateDao stateDao,
      Collection<Long> memberCharacterIds,
      int pointsDelta,
      String clearKey) {
    if (stateDao == null || memberCharacterIds == null || pointsDelta <= 0
        || clearKey == null || clearKey.isBlank()) {
      return new PartyStageClearOutcome(0, List.of());
    }
    List<Long> members = collectValidMembers(memberCharacterIds);
    if (members.size() < 2) {
      return new PartyStageClearOutcome(0, List.of());
    }
    String normalizedKey = clearKey.trim();
    return stateDao.runAtomic(
        true, conn -> advancePartyMilestones(conn, members, pointsDelta, normalizedKey));
  }

  static void emitGraduationPushes(
      P12WaveStateDao stateDao, List<MentorGraduation.GraduatedPair> graduatedPairs) {
    if (pushHook == null || stateDao == null || graduatedPairs == null || graduatedPairs.isEmpty()) {
      return;
    }
    for (MentorGraduation.GraduatedPair pair : graduatedPairs) {
      pushGraduatedPair(stateDao, pair);
    }
  }

  private static void pushGraduatedPair(
      P12WaveStateDao stateDao, MentorGraduation.GraduatedPair pair) {
    try {
      GraduationPushSnapshot snap =
          stateDao.runAtomic(false, conn -> queryGraduationPushSnapshot(conn, pair));
      long gradMicros = toAppleMicros(snap.graduatedAt());
      if (snap.mentor() != null) {
        emitGoldSync(pair.mentorId(), snap.mentor());
        emitPush(
            pair.mentorId(),
            S2C_TOTAL_MENTORING_INFO_CHANGE,
            Map.of(
                "Type_1", snap.mentorHasActiveApprentice() ? "MENTOR" : "NONE",
                "GraduateCount_6", snap.mentorGraduatedCount(),
                "IsGraduated_7", false,
                "OidPlayer_11", 0L,
                "OidRequest_34", 0L,
                "OidPlayer_35", 0L,
                "ExpireDate_36", 0L,
                "GraduateDateTime_37", gradMicros));
      }
      if (snap.apprentice() != null) {
        String mentorName = snap.mentor() == null ? "" : snap.mentor().name();
        emitGoldSync(pair.apprenticeId(), snap.apprentice());
        emitPush(
            pair.apprenticeId(),
            S2C_TOTAL_MENTORING_INFO_CHANGE,
            Map.of(
                "Type_1", "NONE",
                "IsGraduated_7", true,
                "GraduateMentorName_8", mentorName,
                "OidPlayer_11", 0L,
                "OidRequest_34", 0L,
                "OidPlayer_35", 0L,
                "ExpireDate_36", 0L,
                "GraduateDateTime_37", gradMicros));
      }
    } catch (RuntimeException failure) {
      log.warn(
          "[mentor] post-graduation push failed binding={} mentor={} apprentice={}: {}",
          pair.bindingId(),
          pair.mentorId(),
          pair.apprenticeId(),
          failure.getMessage());
    }
  }

  private static void emitGoldSync(long characterId, CharacterWalletView wallet) {
    String goldText = Long.toString(Math.max(0L, wallet.gold()));
    String oldGoldText = FeatureConfig.GOLD_MODE == 3 ? goldText : "";
    emitPush(
        characterId,
        S2C_PLAYER_INFO_CHANGE,
        Map.of(
            "PlayerId", wallet.name(),
            "Type", FeatureConfig.GOLD_TYPE,
            "Value", goldText,
            "OldValue", oldGoldText,
            "CauseEnum", 12));
  }

  private static GraduationPushSnapshot queryGraduationPushSnapshot(
      Connection conn, MentorGraduation.GraduatedPair pair) throws SQLException {
    CharacterWalletView mentor = queryCharacterWallet(conn, pair.mentorId());
    CharacterWalletView apprentice = queryCharacterWallet(conn, pair.apprenticeId());
    int graduatedCount =
        (int)
            scalar(
                conn,
                "SELECT COUNT(*) FROM p12_mentor_binding WHERE mentor_id=? AND status='GRADUATED'",
                pair.mentorId());
    boolean hasActive =
        scalar(
                conn,
                "SELECT COUNT(*) FROM p12_mentor_binding WHERE mentor_id=? AND status='ACTIVE'",
                pair.mentorId())
            > 0L;
    return new GraduationPushSnapshot(mentor, apprentice, graduatedCount, hasActive, pair.graduatedAt());
  }

  private static CharacterWalletView queryCharacterWallet(Connection conn, long characterId)
      throws SQLException {
    String sql = "SELECT name, gold FROM game_character WHERE id=? AND delete_at IS NULL";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        String name = rs.getString(1);
        return new CharacterWalletView(name == null ? "" : name, rs.getLong(2));
      }
    }
  }

  private static void tryLazyAutoGraduation(
      P12WaveStateDao stateDao, CommunityIdentity actor, Map<String, Object> overrides) {
    if (actor.level() < MentorGraduation.GRADUATION_LEVEL) {
      return;
    }
    try {
      if (MentorGraduation.checkAutoGraduation(stateDao, actor.characterId())) {
        overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
      }
    } catch (BusinessRejectionException rejected) {
      log.warn(
          "[mentor] lazy auto-graduation deferred char={} level={} reason={}",
          actor.characterId(),
          actor.level(),
          rejected.getMessage());
    }
  }

  private static List<Long> collectValidMembers(Collection<Long> memberCharacterIds) {
    LinkedHashSet<Long> unique = new LinkedHashSet<>();
    for (Long id : memberCharacterIds) {
      if (id != null && id > 0) {
        unique.add(id);
      }
    }
    return new ArrayList<>(unique);
  }

  private static PartyStageClearOutcome advancePartyMilestones(
      Connection conn, List<Long> members, int pointsDelta, String clearKey) throws SQLException {
    ensureMentorSchema(conn);
    MentorGraduation.ensureClaimSchema(conn);
    List<MentorBinding> bindings = queryActivePartyBindings(conn, members);
    if (bindings.isEmpty()) {
      return new PartyStageClearOutcome(0, List.of());
    }
    long now = Instant.now().getEpochSecond();
    int advanced = 0;
    List<MentorGraduation.GraduatedPair> graduatedPairs = new ArrayList<>();
    for (MentorBinding binding : bindings) {
      int logged =
          exec(
              conn,
              "INSERT OR IGNORE INTO p12_mentor_milestone_log("
                  + "binding_id,clear_key,points_delta,created_at) VALUES(?,?,?,?)",
              binding.bindingId(),
              clearKey,
              pointsDelta,
              now);
      if (logged != 1) {
        continue;
      }
      int updated =
          exec(
              conn,
              "UPDATE p12_mentor_binding SET milestone_points=milestone_points+?,updated_at=? "
                  + "WHERE id=? AND status='ACTIVE'",
              pointsDelta,
              now,
              binding.bindingId());
      if (updated != 1) {
        continue;
      }
      advanced++;
      if ((long) binding.milestonePoints() + pointsDelta >= GRADUATION_POINTS) {
        MentorGraduation.GraduatedPair graduated =
            tryGraduateWithSavepoint(conn, binding.bindingId(), clearKey);
        if (graduated != null) {
          graduatedPairs.add(graduated);
        }
      }
    }
    return new PartyStageClearOutcome(advanced, List.copyOf(graduatedPairs));
  }

  private static List<MentorBinding> queryActivePartyBindings(Connection conn, List<Long> members)
      throws SQLException {
    String placeholders = members.stream().map(id -> "?").collect(Collectors.joining(","));
    String sql =
        "SELECT id,mentor_id,apprentice_id,status,milestone_points,graduation_claimed,updated_at "
            + "FROM p12_mentor_binding WHERE status='ACTIVE' "
            + "AND mentor_id IN (" + placeholders + ") "
            + "AND apprentice_id IN (" + placeholders + ") ORDER BY id ASC";
    List<MentorBinding> out = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      int idx = 1;
      for (Long id : members) {
        ps.setLong(idx++, id);
      }
      for (Long id : members) {
        ps.setLong(idx++, id);
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(
              new MentorBinding(
                  rs.getLong(1),
                  rs.getLong(2),
                  rs.getLong(3),
                  rs.getString(4),
                  rs.getInt(5),
                  rs.getInt(6) == 1,
                  rs.getLong(7)));
        }
      }
    }
    return out;
  }

  private static MentorGraduation.GraduatedPair tryGraduateWithSavepoint(
      Connection conn, long bindingId, String clearKey) throws SQLException {
    String savepoint = "mentor_grad_" + bindingId;
    try (Statement st = conn.createStatement()) {
      st.execute("SAVEPOINT " + savepoint);
    }
    try {
      MentorGraduation.GraduatedPair graduated =
          MentorGraduation.graduateInTransactionWithPair(conn, bindingId);
      try (Statement st = conn.createStatement()) {
        st.execute("RELEASE SAVEPOINT " + savepoint);
      }
      return graduated;
    } catch (BusinessRejectionException rejected) {
      try (Statement st = conn.createStatement()) {
        st.execute("ROLLBACK TO SAVEPOINT " + savepoint);
        st.execute("RELEASE SAVEPOINT " + savepoint);
      }
      log.warn(
          "[mentor] graduation deferred after stage clear binding={} clearKey={} reason={}",
          bindingId,
          clearKey,
          rejected.getMessage());
      return null;
    }
  }

  public static long postBoard(
      P12WaveStateDao stateDao, long authorId, long parentId, String title, String content) {
    if (parentId < 0) {
      throw new BusinessRejectionException("invalid_mentor_board_parent");
    }
    return stateDao.runAtomic(
        true,
        conn -> {
          ensureMentorSchema(conn);
          if (parentId > 0) {
            long parentExists =
                scalar(
                    conn,
                    "SELECT COUNT(*) FROM p12_mentor_board WHERE id=? AND parent_id=0",
                    parentId);
            SocialBody.require(parentExists == 1, "mentor_board_parent_not_found");
          }
          exec(
              conn,
              "INSERT INTO p12_mentor_board(author_id,parent_id,title,content,created_at) VALUES(?,?,?,?,?)",
              authorId,
              parentId,
              title == null ? "" : title,
              content == null ? "" : content,
              nowEpochSecond());
          return scalar(conn, "SELECT last_insert_rowid()");
        });
  }

  public static PageResult<Long> listIds(
      P12WaveStateDao stateDao, String selectSql, int page, int pageSize) {
    return MentorReadModel.listIdsWithArgs(stateDao, selectSql, page, pageSize);
  }

  public static PageResult<Long> listIdsForActor(
      P12WaveStateDao stateDao, String selectSql, long actorId, int page, int pageSize) {
    return MentorReadModel.listIdsWithArgs(stateDao, selectSql, page, pageSize, actorId, actorId);
  }

  public static List<MentorBinding> listBindings(P12WaveStateDao stateDao, long actorId) {
    return MentorReadModel.listBindings(stateDao, actorId);
  }

  public static List<MentorRankEntry> topMentorRanks(P12WaveStateDao stateDao, int limit) {
    return MentorReadModel.topMentorRanks(stateDao, limit);
  }

  public static MentorRankEntry findMentorRank(P12WaveStateDao stateDao, long mentorId) {
    return MentorReadModel.findMentorRank(stateDao, mentorId);
  }

  private static void fillListOverrides(
      Map<String, Object> overrides,
      PageResult<?> page,
      String listField,
      ContainerPayload payload) {
    overrides.put("Page", page.page());
    overrides.put("PageSize", page.pageSize());
    overrides.put("TotalPageCount", page.totalPages());
    overrides.put(listField, payload);
  }

  private static void fillPageOverrides(Map<String, Object> overrides, PageResult<Long> page) {
    overrides.put("Page", page.page());
    overrides.put("PageSize", page.pageSize());
    overrides.put("TotalPageCount", page.totalPages());
    overrides.put("TotalCount", page.totalCount());
    overrides.put("ResultIds", page.items());
  }

  static int exec(Connection conn, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      return ps.executeUpdate();
    }
  }

  static long scalar(Connection conn, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new SQLException("Expected scalar row");
        }
        return rs.getLong(1);
      }
    }
  }

  static long readLongAt(byte[] body, int offset) {
    long lo = Integer.toUnsignedLong(P12WireDecoders.readIntAt(body, offset));
    long hi = Integer.toUnsignedLong(P12WireDecoders.readIntAt(body, offset + 4));
    return lo | (hi << 32);
  }
}

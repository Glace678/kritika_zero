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
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.social.community.CommunityIdentity;
import org.jfzr.social.community.FriendLedger;
import org.jfzr.social.community.FriendRequests;
import org.jfzr.social.community.SocialBody;

/**
 * Wave 3 FriendSystem domain logic covering Friend, Blocking, BestFriend, Present, and Mentor
 * lifecycles (all 31 P12 FriendSystem routes).
 */
public final class P12FriendMentorService {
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

  public record PageResult<T>(List<T> items, int page, int pageSize, int totalCount, int totalPages) {}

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
          CREATE TABLE IF NOT EXISTS p12_mentor_cooldown (
            character_id INTEGER PRIMARY KEY,
            cooldown_until INTEGER NOT NULL
          )
          """);
    }
  }

  public static void handleFriendSystem(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    try {
      Packet decoded = SocialBody.businessPacket(clientSession, packet);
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
    String actorName = actor.name();
    byte[] body = packet.body() == null ? new byte[0] : packet.body();
    if (opcode == OP_REGIST_MENTOR) {
      long registId = registerMentor(stateDao, oid, actorName, 0, "Mentor", actorName);
      overrides.put("OidRegist", registId);
      overrides.put("OidPlayer", oid);
      overrides.put("ClassType", 1);
      overrides.put("CharacterName", actorName);
      return true;
    }
    if (opcode == OP_APPLY_MENTOR) {
      handleMentorApply(stateDao, oid, actorName, body, overrides);
      return true;
    }
    if (opcode == OP_REPLY_MENTOR) {
      handleMentorReply(stateDao, oid, body, overrides);
      return true;
    }
    if (opcode == OP_DELETE_MENTOR) {
      deleteMentorRegistration(stateDao, oid);
      overrides.put("OidApply", oid);
      overrides.put("OidRegist", oid);
      overrides.put("RequestType", 1);
      return true;
    }
    if (opcode == OP_BREAK_MENTOR || opcode == OP_BREAK_MENTOR_AGREE) {
      handleMentorBreak(stateDao, oid, body, overrides);
      return true;
    }
    return handleMentorListOrBoard(stateDao, oid, opcode, body, overrides);
  }

  private static void handleMentorApply(
      P12WaveStateDao stateDao, long oid, String actorName, byte[] body, Map<String, Object> overrides) {
    SocialBody.require(body.length >= 16, "mentor_apply_short_body");
    long targetRegist = readLongAt(body, 0);
    long targetMentor = readLongAt(body, 8);
    SocialBody.require(targetRegist >= 0 && targetMentor > 0 && targetMentor != oid, "invalid_mentor_target");
    long applyId = applyMentor(stateDao, targetRegist, targetMentor, oid);
    overrides.put("OidRegist", targetRegist == 0 ? oid : targetRegist);
    overrides.put("OidApply", applyId);
    overrides.put("OidPlayer", oid);
    overrides.put("ClassType", 1);
    overrides.put("CharacterName", actorName);
  }

  private static void handleMentorReply(
      P12WaveStateDao stateDao, long oid, byte[] body, Map<String, Object> overrides) {
    SocialBody.require(body.length >= 8, "mentor_reply_short_body");
    long applyId = readLongAt(body, 0);
    SocialBody.require(applyId > 0, "invalid_mentor_apply_id");
    boolean accept = body.length < 17 || body[16] != 0;
    if (!replyMentor(stateDao, oid, applyId, accept)) {
      throw new BusinessRejectionException("mentor_reply_unmatched");
    }
    overrides.put("OidApply", applyId);
    overrides.put("OidRegist", oid);
    overrides.put("RequestType", accept ? 1 : 0);
  }

  private static void handleMentorBreak(
      P12WaveStateDao stateDao, long oid, byte[] body, Map<String, Object> overrides) {
    SocialBody.require(body.length >= 8, "mentor_break_short_body");
    long bindingId = readLongAt(body, 0);
    SocialBody.require(bindingId > 0, "invalid_mentor_break_target");
    breakMentorBinding(stateDao, oid, bindingId);
    overrides.put("OidApply", bindingId);
    overrides.put("OidRegist", oid);
    overrides.put("RequestType", 1);
  }

  private static boolean handleMentorListOrBoard(
      P12WaveStateDao stateDao, long oid, int opcode, byte[] body, Map<String, Object> overrides) {
    int page = body.length >= 2 ? Math.max(1, (body[0] & 0xFF) | ((body[1] & 0xFF) << 8)) : 1;
    int pageSize =
        body.length >= 4 ? Math.max(1, Math.min(50, (body[2] & 0xFF) | ((body[3] & 0xFF) << 8))) : 10;
    if (opcode == OP_MENTOR_REGIST_LIST) {
      PageResult<Long> res = listIds(stateDao, "SELECT id FROM p12_mentor_registration WHERE active=1 ORDER BY id DESC", page, pageSize);
      fillPageOverrides(overrides, res);
      return true;
    }
    if (opcode == OP_MENTOR_APPLY_LIST) {
      PageResult<Long> res = listIdsForActor(stateDao, "SELECT id FROM p12_mentor_binding WHERE mentor_id=? OR apprentice_id=? ORDER BY id DESC", oid, page, pageSize);
      fillPageOverrides(overrides, res);
      return true;
    }
    if (opcode == OP_MENTOR_BOARD_LIST) {
      PageResult<Long> res = listIds(stateDao, "SELECT id FROM p12_mentor_board WHERE parent_id=0 ORDER BY id DESC", page, pageSize);
      fillPageOverrides(overrides, res);
      return true;
    }
    if (opcode == OP_MENTOR_BOARD_POST || opcode == OP_MENTOR_BOARD_REPLY) {
      long parent = opcode == OP_MENTOR_BOARD_REPLY && body.length >= 8 ? Math.max(0L, readLongAt(body, 0)) : 0L;
      postBoard(stateDao, oid, parent, parent == 0 ? "MentorPost" : "", "Entry");
      PageResult<Long> res = listIds(stateDao, "SELECT id FROM p12_mentor_board WHERE parent_id=0 ORDER BY id DESC", 1, 10);
      fillPageOverrides(overrides, res);
      return true;
    }
    return false;
  }

  public static long registerMentor(
      P12WaveStateDao stateDao, long mentorId, String actorName, int timeType, String title, String message) {
    return stateDao.runAtomic(
        true,
        conn -> {
          ensureMentorSchema(conn);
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
              nowEpochSecond());
          return scalar(conn, "SELECT last_insert_rowid()");
        });
  }

  public static long applyMentor(
      P12WaveStateDao stateDao, long registId, long mentorId, long apprenticeId) {
    if (registId < 0 || mentorId <= 0 || apprenticeId <= 0 || mentorId == apprenticeId) {
      throw new BusinessRejectionException("invalid_mentor_pair");
    }
    return stateDao.runAtomic(
        true,
        conn -> {
          ensureMentorSchema(conn);
          CommunityIdentity.requireDirectory(conn);
          ActiveCharacter mentor = activeCharacter(conn, mentorId);
          ActiveCharacter apprentice = activeCharacter(conn, apprenticeId);
          SocialBody.require(mentor.accountId() != apprentice.accountId(), "same_account_mentor_apply");
          requireMentorAndApprenticeLevels(mentor.level(), apprentice.level());
          requireActiveMentorRegistration(conn, registId, mentorId);
          requireNotBlockedByMentor(conn, mentor.accountId(), apprentice.accountId());
          validateMentorApplication(conn, mentorId, apprenticeId);
          exec(
              conn,
              "INSERT INTO p12_mentor_binding(regist_id,mentor_id,apprentice_id,status,milestone_points,graduation_claimed,updated_at) "
                  + "VALUES(?,?,?,'PENDING',0,0,?)",
              registId,
              mentorId,
              apprenticeId,
              nowEpochSecond());
          return scalar(conn, "SELECT last_insert_rowid()");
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
    return stateDao.runAtomic(
        true,
        conn -> {
          ensureMentorSchema(conn);
          long now = nowEpochSecond();
          if (accept) {
            long apprenticeId = findPendingApprenticeId(conn, applyId, mentorId);
            if (apprenticeId <= 0 || !hasActiveMentorRoom(conn, mentorId, apprenticeId)) {
              return false;
            }
            CommunityIdentity.requireDirectory(conn);
            ActiveCharacter mentor = activeCharacter(conn, mentorId);
            ActiveCharacter apprentice = activeCharacter(conn, apprenticeId);
            SocialBody.require(mentor.accountId() != apprentice.accountId(), "same_account_mentor_apply");
            requireMentorAndApprenticeLevels(mentor.level(), apprentice.level());
            if (FriendLedger.isBlockedBetweenAccounts(conn, mentor.accountId(), apprentice.accountId())) {
              return false;
            }
            requireApprenticeNotGraduated(conn, apprenticeId);
            requireNotOnUnbindCooldown(conn, mentorId, apprenticeId, now);
          }
          int n =
              exec(
                  conn,
                  "UPDATE p12_mentor_binding SET status=?,updated_at=? WHERE id=? AND mentor_id=? AND status='PENDING'",
                  next,
                  now,
                  applyId,
                  mentorId);
          return n == 1;
        });
  }

  private static void validateMentorApplication(Connection conn, long mentorId, long apprenticeId)
      throws SQLException {
    ActiveCharacter mentor = activeCharacter(conn, mentorId);
    ActiveCharacter apprentice = activeCharacter(conn, apprenticeId);
    if (mentor.accountId() == apprentice.accountId()) {
      throw new BusinessRejectionException("same_account_mentor_forbidden");
    }
    requireMentorAndApprenticeLevels(mentor.level(), apprentice.level());
    requireApprenticeNotGraduated(conn, apprenticeId);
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

  public static long postBoard(
      P12WaveStateDao stateDao, long authorId, long parentId, String title, String content) {
    return stateDao.runAtomic(
        true,
        conn -> {
          ensureMentorSchema(conn);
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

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
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.social.community.CommunityIdentity;
import org.jfzr.social.community.FriendLedger;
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

  public static final int GRADUATION_POINTS = 100;
  public static final long GRADUATION_GOLD = 10_000L;
  public static final int GRADUATION_ESSENCE = 5;
  public static final int MAX_ACTIVE_APPRENTICES_PER_MENTOR = 3;
  public static final int MAX_ACTIVE_MENTORS_PER_APPRENTICE = 1;
  public static final int MAX_PENDING_MENTOR_APPLICATIONS = 10;

  private P12FriendMentorService() {}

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
          CREATE TABLE IF NOT EXISTS p12_mentor_milestone_log (
            binding_id INTEGER NOT NULL,
            clear_key TEXT NOT NULL,
            points_delta INTEGER NOT NULL,
            created_at INTEGER NOT NULL,
            PRIMARY KEY (binding_id, clear_key)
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
    tryLazyAutoGraduation(stateDao, actor, overrides);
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
    if (opcode == OP_DELETE_MENTOR || opcode == OP_BREAK_MENTOR || opcode == OP_BREAK_MENTOR_AGREE) {
      breakOrDeleteMentor(stateDao, oid, opcode == OP_DELETE_MENTOR);
      overrides.put("OidApply", oid);
      overrides.put("OidRegist", oid);
      overrides.put("RequestType", 1);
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

  private static boolean handleMentorListOrBoard(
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
              Instant.now().getEpochSecond());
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
          long mentorAccountId = activeCharacterAccount(conn, mentorId);
          long apprenticeAccountId = activeCharacterAccount(conn, apprenticeId);
          SocialBody.require(mentorAccountId != apprenticeAccountId, "same_account_mentor_apply");
          requireActiveMentorRegistration(conn, registId, mentorId);

          requireNotBlockedByMentor(conn, mentorAccountId, apprenticeAccountId);

          validateMentorApplication(conn, mentorId, apprenticeId);
          exec(
              conn,
              "INSERT INTO p12_mentor_binding(regist_id,mentor_id,apprentice_id,status,milestone_points,graduation_claimed,updated_at) "
                  + "VALUES(?,?,?,'PENDING',0,0,?)",
              registId,
              mentorId,
              apprenticeId,
              Instant.now().getEpochSecond());
          return scalar(conn, "SELECT last_insert_rowid()");
        });
  }

  private static long activeCharacterAccount(Connection conn, long characterId) throws SQLException {
    String sql = "SELECT ch.account_id FROM game_character ch JOIN account a ON a.id=ch.account_id "
        + "WHERE ch.id=? AND ch.delete_at IS NULL AND a.banned=0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        SocialBody.require(rs.next(), "mentor_character_unavailable");
        long accountId = rs.getLong(1);
        SocialBody.require(accountId > 0, "mentor_character_unavailable");
        return accountId;
      }
    }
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
          if (accept) {
            long apprenticeId = findPendingApprenticeId(conn, applyId, mentorId);
            if (apprenticeId <= 0 || !hasActiveMentorRoom(conn, mentorId, apprenticeId)) {
              return false;
            }
            CommunityIdentity.requireDirectory(conn);
            long mentorAccountId = activeCharacterAccount(conn, mentorId);
            long apprenticeAccountId = activeCharacterAccount(conn, apprenticeId);
            if (FriendLedger.isBlockedBetweenAccounts(conn, mentorAccountId, apprenticeAccountId)) {
              return false;
            }
          }
          int n =
              exec(
                  conn,
                  "UPDATE p12_mentor_binding SET status=?,updated_at=? WHERE id=? AND mentor_id=? AND status='PENDING'",
                  next,
                  Instant.now().getEpochSecond(),
                  applyId,
                  mentorId);
          return n == 1;
        });
  }

  private static void validateMentorApplication(Connection conn, long mentorId, long apprenticeId)
      throws SQLException {
    if (loadActiveAccountId(conn, mentorId) == loadActiveAccountId(conn, apprenticeId)) {
      throw new BusinessRejectionException("same_account_mentor_forbidden");
    }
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

  private static long loadActiveAccountId(Connection conn, long characterId) throws SQLException {
    String sql = "SELECT account_id FROM game_character WHERE id=? AND delete_at IS NULL";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("mentor_character_not_found");
        }
        return rs.getLong(1);
      }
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

  public static void breakOrDeleteMentor(P12WaveStateDao stateDao, long actorId, boolean deleteRegist) {
    stateDao.runAtomic(
        true,
        conn -> {
          ensureMentorSchema(conn);
          if (deleteRegist) {
            exec(conn, "UPDATE p12_mentor_registration SET active=0,updated_at=? WHERE character_id=?",
                Instant.now().getEpochSecond(), actorId);
          }
          exec(
              conn,
              "UPDATE p12_mentor_binding SET status='BROKEN',updated_at=? "
                  + "WHERE (mentor_id=? OR apprentice_id=?) AND status IN ('PENDING','ACTIVE')",
              Instant.now().getEpochSecond(),
              actorId,
              actorId);
          return null;
        });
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
                  Instant.now().getEpochSecond(),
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
    if (stateDao == null || apprenticeId <= 0 || currentLevel < MentorGraduation.GRADUATION_LEVEL) {
      return false;
    }
    try {
      return MentorGraduation.autoGraduateOnLevelUp(stateDao, apprenticeId, currentLevel);
    } catch (BusinessRejectionException rejected) {
      log.warn(
          "[mentor] auto-graduation deferred on level up apprentice={} level={} reason={}",
          apprenticeId,
          currentLevel,
          rejected.getMessage());
      return false;
    }
  }

  public static int onPartyStageCleared(
      P12WaveStateDao stateDao,
      Collection<Long> memberCharacterIds,
      int pointsDelta,
      String clearKey) {
    if (stateDao == null || memberCharacterIds == null || pointsDelta <= 0
        || clearKey == null || clearKey.isBlank()) {
      return 0;
    }
    List<Long> members = collectValidMembers(memberCharacterIds);
    if (members.size() < 2) {
      return 0;
    }
    String normalizedKey = clearKey.trim();
    return stateDao.runAtomic(
        true, conn -> advancePartyMilestones(conn, members, pointsDelta, normalizedKey));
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

  private static int advancePartyMilestones(
      Connection conn, List<Long> members, int pointsDelta, String clearKey) throws SQLException {
    ensureMentorSchema(conn);
    MentorGraduation.ensureClaimSchema(conn);
    List<MentorBinding> bindings = queryActivePartyBindings(conn, members);
    if (bindings.isEmpty()) {
      return 0;
    }
    long now = Instant.now().getEpochSecond();
    int advanced = 0;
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
        tryGraduateWithSavepoint(conn, binding.bindingId(), clearKey);
      }
    }
    return advanced;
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

  private static void tryGraduateWithSavepoint(Connection conn, long bindingId, String clearKey)
      throws SQLException {
    String savepoint = "mentor_grad_" + bindingId;
    try (Statement st = conn.createStatement()) {
      st.execute("SAVEPOINT " + savepoint);
    }
    try {
      MentorGraduation.graduateInTransaction(conn, bindingId);
      try (Statement st = conn.createStatement()) {
        st.execute("RELEASE SAVEPOINT " + savepoint);
      }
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
    }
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
              Instant.now().getEpochSecond());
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

/* 【模块职责】区分角色好友与帐号挚友，保留师徒入口和既有跨模块字节读取方法。
 * 【上游入口与下游输出】P12SocialService 调用，0xD2A3 等转交 FriendRequests，0xE9B6 等走师徒流程。
 * 【线程模型与不变量】会话身份不用于猜测对方身份；好友写入走 DAO 的 WAL 事务。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改好友协议请同步核对 FriendRequests，运行 ZenithSocialRegression。
 */
package org.jfzr.feature;

import static org.jfzr.feature.MentorApplications.applyMentorWithDetails;
import static org.jfzr.feature.MentorRequests.handleMentor;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.protocol.LoginProtocolCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.social.community.FriendPushBridge;
import org.jfzr.social.community.FriendRequests;
import org.jfzr.social.community.SocialBody;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class P12FriendMentorService {
  static final Logger log = LoggerFactory.getLogger(P12FriendMentorService.class);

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

  public static final int BREAK_REQUEST_NEGOTIATE = 1;

  public static final int BREAK_REQUEST_FORCE = 2;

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

  public static void setPushHook(MentorPushHook hook) {
    MentorRequests.pushHook = hook;
  }

  private P12FriendMentorService() {}

  static long nowEpochSecond() {
    return clock.instant().getEpochSecond();
  }

  /** The party-clear writer needs both the base relationship and graduation receipt tables. */
  public static void ensureMentorProgressSchema(Connection conn) throws SQLException {
    MentorSchema.ensureMentorSchema(conn);
    MentorGraduation.ensureClaimSchema(conn);
  }

  public static void ensureMentorSchema(Connection conn) throws SQLException {
    MentorSchema.ensureMentorSchema(conn);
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

  static long toAppleMicros(long epochSeconds) {
    if (epochSeconds <= 0L) {
      return 0L;
    }
    LocalDateTime utc = LocalDateTime.ofInstant(Instant.ofEpochSecond(epochSeconds), ZoneOffset.UTC);
    return LoginProtocolCodec.appleMicroseconds(utc);
  }

  public static long registerMentor(
      P12WaveStateDao stateDao, long mentorId, String actorName, int timeType, String title, String message) {
    return MentorApplications.registerMentor(stateDao, mentorId, actorName, timeType, title, message);
  }

  public static long applyMentor(
      P12WaveStateDao stateDao, long registId, long mentorId, long apprenticeId) {
    return applyMentorWithDetails(stateDao, registId, mentorId, apprenticeId, 0, "", "").applyId();
  }

  public static boolean replyMentor(
      P12WaveStateDao stateDao, long mentorId, long applyId, boolean accept) {
    return MentorApplications.replyMentor(stateDao, mentorId, applyId, accept);
  }

  public static void deleteMentorRegistration(P12WaveStateDao stateDao, long mentorId) {
    MentorBreaks.deleteMentorRegistration(stateDao, mentorId);
  }

  public static void breakMentorBinding(P12WaveStateDao stateDao, long actorId, long bindingId) {
    MentorBreaks.breakMentorBinding(stateDao, actorId, bindingId);
  }

  public static void breakOrDeleteMentor(P12WaveStateDao stateDao, long actorId, boolean deleteRegist) {
    MentorBreaks.breakOrDeleteMentor(stateDao, actorId, deleteRegist);
  }

  public static MentorBinding recordMilestone(
      P12WaveStateDao stateDao, long bindingId, int pointsDelta) {
    return MentorPartyProgress.recordMilestone(stateDao, bindingId, pointsDelta);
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
    return MentorPartyProgress.onPartyStageCleared(stateDao, memberCharacterIds, pointsDelta, clearKey);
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

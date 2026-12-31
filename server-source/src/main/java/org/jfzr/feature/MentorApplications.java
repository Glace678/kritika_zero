// 【模块职责】登记导师、申请及回复；保存关系所需的双方等级、名额和状态。
// 【上游入口与下游输出】师徒服务及请求处理器调用；读取角色资料并原子更新登记/关系。
// 【线程模型与不变量】同一关系必须只按既有状态转移；金钱、等级与名额阈值不变。
// 【安全修改指南】修改申请流程后验证拒绝和成功申请、关系建立及榜单。
package org.jfzr.feature;

import static org.jfzr.feature.MentorRequests.emitPush;
import static org.jfzr.feature.MentorSchema.ensureMentorSchema;
import static org.jfzr.feature.P12FriendMentorService.MAX_ACTIVE_APPRENTICES_PER_MENTOR;
import static org.jfzr.feature.P12FriendMentorService.MAX_ACTIVE_MENTORS_PER_APPRENTICE;
import static org.jfzr.feature.P12FriendMentorService.MAX_PENDING_MENTOR_APPLICATIONS;
import static org.jfzr.feature.P12FriendMentorService.S2C_TOTAL_MENTORING_INFO_CHANGE;
import static org.jfzr.feature.P12FriendMentorService.exec;
import static org.jfzr.feature.P12FriendMentorService.nowEpochSecond;
import static org.jfzr.feature.P12FriendMentorService.scalar;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.social.community.CommunityIdentity;
import org.jfzr.social.community.FriendLedger;
import org.jfzr.social.community.SocialBody;

final class MentorApplications {
  private MentorApplications() {}

  private record ActiveCharacter(long accountId, int level) {}

  record ApplyOutcome(long applyId, long registId) {}

  private static void requireNotInPenalty(Connection conn, long characterId, long now)
      throws SQLException {
    if (MentorReadModel.queryPenaltyExpireAt(conn, characterId) > now) {
      throw new BusinessRejectionException("mentor_penalty_active");
    }
  }

  static long registerMentor(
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

  static ApplyOutcome applyMentorWithDetails(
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

  static boolean replyMentor(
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
}

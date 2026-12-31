// 【模块职责】将毕业标记和双方金币、精华奖励放在同一事务内。
// 【上游入口与下游输出】P12FriendMentorService.claimGraduation 调用；未达条件时不领取。
// 【线程模型与不变量】任一角色无法收取完整金币时抛业务拒绝，所有奖励和毕业标记一起回滚。
// 【安全修改指南（供人类与轻量 AI 阅读）】测试正常发放、钱包上限、解除上限后的领取和普通重放，保持奖励数值不变。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12FriendMentorService.MentorBinding;
import static org.jfzr.feature.P12FriendMentorService.GRADUATION_ESSENCE;
import static org.jfzr.feature.P12FriendMentorService.GRADUATION_GOLD;
import static org.jfzr.feature.P12FriendMentorService.GRADUATION_POINTS;
import static org.jfzr.feature.P12FriendMentorService.ensureMentorSchema;
import static org.jfzr.feature.P12FriendMentorService.exec;
import static org.jfzr.feature.P12FriendMentorService.nowEpochSecond;
import static org.jfzr.feature.P12FriendMentorService.scalar;

final class MentorGraduation {
  static final int GRADUATION_LEVEL = 60;
  static final int MIN_GRADUATION_MILESTONE_POINTS = GRADUATION_POINTS;
  static final int MAX_MENTOR_GRADUATIONS_PER_WINDOW = 3;
  static final long MENTOR_GRADUATION_WINDOW_SECONDS = 86_400L;
  static final String GRADUATION_MILESTONE_ID = "GRADUATION";

  private MentorGraduation() {}

  static void ensureClaimSchema(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS p12_mentor_reward_claim (
            mentor_id INTEGER NOT NULL,
            apprentice_id INTEGER NOT NULL,
            milestone_id TEXT NOT NULL,
            binding_id INTEGER NOT NULL,
            claimed_at INTEGER NOT NULL,
            mentor_account_id BIGINT,
            PRIMARY KEY (mentor_id, apprentice_id, milestone_id)
          )
          """);
      st.execute(
          "CREATE UNIQUE INDEX IF NOT EXISTS idx_p12_mentor_apprentice_milestone "
              + "ON p12_mentor_reward_claim(apprentice_id, milestone_id)");
    }
    ensureClaimAccountColumnAndIndex(conn);
  }

  private static void ensureClaimAccountColumnAndIndex(Connection conn) throws SQLException {
    Set<String> cols = new HashSet<>();
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("PRAGMA table_info(p12_mentor_reward_claim)")) {
      while (rs.next()) {
        cols.add(rs.getString("name"));
      }
    }
    try (Statement st = conn.createStatement()) {
      if (!cols.contains("mentor_account_id")) {
        st.execute("ALTER TABLE p12_mentor_reward_claim ADD COLUMN mentor_account_id BIGINT");
      }
      st.execute(
          "CREATE INDEX IF NOT EXISTS idx_p12_mentor_claim_account_time "
              + "ON p12_mentor_reward_claim(mentor_account_id, claimed_at)");
    }
  }

  static boolean claim(P12WaveStateDao stateDao, long bindingId) {
    if (stateDao == null || bindingId <= 0) {
      return false;
    }
    return stateDao.runAtomic(true, conn -> graduateInTransaction(conn, bindingId));
  }

  static boolean graduateInTransaction(Connection conn, long bindingId) throws SQLException {
    ensureMentorSchema(conn);
    ensureClaimSchema(conn);
    MentorBinding b = MentorReadModel.queryBinding(conn, bindingId);
    int apprenticeLevel = queryCharacterLevel(conn, b.apprenticeId());
    return graduateBinding(conn, b, apprenticeLevel);
  }

  static boolean autoGraduateOnLevelUp(
      P12WaveStateDao stateDao, long apprenticeId, int currentLevel) {
    if (stateDao == null || apprenticeId <= 0 || currentLevel < GRADUATION_LEVEL) {
      return false;
    }
    return stateDao.runAtomic(
        true,
        conn -> {
          ensureMentorSchema(conn);
          ensureClaimSchema(conn);
          int dbLevel = queryCharacterLevel(conn, apprenticeId);
          if (dbLevel < GRADUATION_LEVEL) {
            return false;
          }
          Long activeBindingId = findActiveBindingIdForApprentice(conn, apprenticeId);
          if (activeBindingId == null) {
            return false;
          }
          MentorBinding b = MentorReadModel.queryBinding(conn, activeBindingId);
          return graduateBinding(conn, b, dbLevel);
        });
  }

  static boolean checkAutoGraduation(P12WaveStateDao stateDao, long apprenticeId) {
    if (stateDao == null || apprenticeId <= 0) {
      return false;
    }
    return stateDao.runAtomic(
        true,
        conn -> {
          ensureMentorSchema(conn);
          ensureClaimSchema(conn);
          int level = queryCharacterLevel(conn, apprenticeId);
          if (level < GRADUATION_LEVEL) {
            return false;
          }
          Long activeBindingId = findActiveBindingIdForApprentice(conn, apprenticeId);
          if (activeBindingId == null) {
            return false;
          }
          MentorBinding b = MentorReadModel.queryBinding(conn, activeBindingId);
          return graduateBinding(conn, b, level);
        });
  }

  static boolean claimMilestoneReward(
      P12WaveStateDao stateDao,
      long bindingId,
      String milestoneId,
      int requiredPoints,
      long goldReward,
      int essenceReward) {
    if (stateDao == null
        || bindingId <= 0
        || milestoneId == null
        || milestoneId.isBlank()
        || requiredPoints <= 0
        || goldReward < 0
        || essenceReward < 0
        || (goldReward == 0 && essenceReward == 0)) {
      throw new BusinessRejectionException("invalid_milestone_claim");
    }
    String normalizedId = milestoneId.trim().toUpperCase(Locale.ROOT);
    if (GRADUATION_MILESTONE_ID.equals(normalizedId)) {
      throw new BusinessRejectionException("reserved_milestone_id");
    }
    return stateDao.runAtomic(
        true,
        conn -> {
          ensureMentorSchema(conn);
          ensureClaimSchema(conn);
          MentorBinding b = MentorReadModel.queryBinding(conn, bindingId);
          validateMentorPair(b);
          if (!"ACTIVE".equals(b.status()) || b.milestonePoints() < requiredPoints) {
            return false;
          }
          if (!recordUniqueClaim(conn, b, normalizedId)) {
            return false;
          }
          grantReward(conn, b.mentorId(), goldReward, essenceReward);
          grantReward(conn, b.apprenticeId(), goldReward, essenceReward);
          return true;
        });
  }

  private static boolean graduateBinding(
      Connection conn, MentorBinding b, int apprenticeLevel) throws SQLException {
    validateMentorPair(b);
    int mentorLevel = queryCharacterLevel(conn, b.mentorId());
    boolean eligible =
        mentorLevel >= GRADUATION_LEVEL
            && apprenticeLevel >= GRADUATION_LEVEL
            && b.milestonePoints() >= MIN_GRADUATION_MILESTONE_POINTS;
    if (!"ACTIVE".equals(b.status()) || b.graduated() || !eligible) {
      return false;
    }
    if (!recordUniqueClaim(conn, b, GRADUATION_MILESTONE_ID)) {
      return false;
    }
    int n =
        exec(
            conn,
            "UPDATE p12_mentor_binding SET status='GRADUATED',graduation_claimed=1,updated_at=? "
                + "WHERE id=? AND graduation_claimed=0 AND status='ACTIVE'",
            nowEpochSecond(),
            b.bindingId());
    if (n != 1) {
      throw new BusinessRejectionException("graduation_state_conflict");
    }
    grantReward(conn, b.mentorId(), GRADUATION_GOLD, GRADUATION_ESSENCE);
    grantReward(conn, b.apprenticeId(), GRADUATION_GOLD, GRADUATION_ESSENCE);
    return true;
  }

  private static boolean recordUniqueClaim(
      Connection conn, MentorBinding b, String milestoneId) throws SQLException {
    String checkSql =
        "SELECT 1 FROM p12_mentor_reward_claim "
            + "WHERE apprentice_id=? AND UPPER(milestone_id)=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(checkSql)) {
      ps.setLong(1, b.apprenticeId());
      ps.setString(2, milestoneId);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          return false;
        }
      }
    }
    long now = nowEpochSecond();
    long mentorAccountId = queryCharacterAccountId(conn, b.mentorId());
    if (GRADUATION_MILESTONE_ID.equals(milestoneId)) {
      long windowStart = now - MENTOR_GRADUATION_WINDOW_SECONDS;
      long recentClaims = countRecentGraduations(conn, mentorAccountId, b.mentorId(), windowStart);
      if (recentClaims >= MAX_MENTOR_GRADUATIONS_PER_WINDOW) {
        throw new BusinessRejectionException("mentor_graduation_rate_limit_reached");
      }
    }
    int inserted =
        exec(
            conn,
            "INSERT OR IGNORE INTO p12_mentor_reward_claim("
                + "mentor_id,apprentice_id,milestone_id,binding_id,claimed_at,mentor_account_id) "
                + "VALUES(?,?,?,?,?,?)",
            b.mentorId(),
            b.apprenticeId(),
            milestoneId,
            b.bindingId(),
            now,
            mentorAccountId > 0 ? mentorAccountId : null);
    return inserted == 1;
  }

  private static long countRecentGraduations(
      Connection conn, long mentorAccountId, long mentorId, long windowStart) throws SQLException {
    if (mentorAccountId > 0) {
      return scalar(
          conn,
          "SELECT COUNT(*) FROM p12_mentor_reward_claim c "
              + "LEFT JOIN game_character ch ON ch.id=c.mentor_id "
              + "WHERE COALESCE(c.mentor_account_id, ch.account_id)=? "
              + "AND UPPER(c.milestone_id)=? AND c.claimed_at>?",
          mentorAccountId,
          GRADUATION_MILESTONE_ID,
          windowStart);
    }
    return scalar(
        conn,
        "SELECT COUNT(*) FROM p12_mentor_reward_claim "
            + "WHERE mentor_id=? AND UPPER(milestone_id)=? AND claimed_at>?",
        mentorId,
        GRADUATION_MILESTONE_ID,
        windowStart);
  }

  private static long queryCharacterAccountId(Connection conn, long characterId)
      throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT account_id FROM game_character WHERE id=?")) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void validateMentorPair(MentorBinding b) {
    if (b.mentorId() <= 0 || b.apprenticeId() <= 0 || b.mentorId() == b.apprenticeId()) {
      throw new BusinessRejectionException("invalid_mentor_pair");
    }
  }

  private static int queryCharacterLevel(Connection conn, long characterId) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT level FROM game_character WHERE id=? AND delete_at IS NULL")) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void requireActiveCharacter(Connection conn, long characterId)
      throws SQLException {
    String sql = "SELECT 1 FROM game_character WHERE id=? AND delete_at IS NULL";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("mentor_character_not_found");
        }
      }
    }
  }

  private static Long findActiveBindingIdForApprentice(Connection conn, long apprenticeId)
      throws SQLException {
    String sql =
        "SELECT id FROM p12_mentor_binding WHERE apprentice_id=? AND status='ACTIVE' "
            + "ORDER BY id DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, apprenticeId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : null;
      }
    }
  }

  private static void grantReward(
      Connection conn, long characterId, long goldReward, int essenceReward) throws SQLException {
    if (goldReward > 0) {
      int credited =
          exec(
              conn,
              "UPDATE game_character SET gold=gold+? WHERE id=? AND delete_at IS NULL AND gold+?<=2147483647",
              goldReward,
              characterId,
              goldReward);
      if (credited != 1) {
        throw new BusinessRejectionException("graduation_gold_unavailable");
      }
    } else if (essenceReward > 0) {
      requireActiveCharacter(conn, characterId);
    }
    if (essenceReward > 0) {
      exec(
          conn,
          "CREATE TABLE IF NOT EXISTS p9_goods(owner INTEGER,item TEXT,n INTEGER CHECK(n>=0),PRIMARY KEY(owner,item))");
      exec(
          conn,
          "INSERT INTO p9_goods VALUES(?,'P9_Essence',?) ON CONFLICT(owner,item) DO UPDATE SET n=n+excluded.n",
          characterId,
          essenceReward);
    }
  }
}

/* 【模块职责】提供师徒解约前只读鉴权、按 Database 实例一次性惰性建表与单调冷却/惩罚写入原语。
 * 【上游入口与下游输出】L009MentorBreakRouter 与 L009MentorPeacefulBreakGuard 调用；读写 p12_mentor_penalty 与 p12_mentor_cooldown。
 * 【线程模型与不变量】以 WeakHashMap 按 Database 引用跟踪建表完成态，仅在 COMMIT 后发布；鉴权失败零写事务、零 DDL。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改鉴权或单调冷却 SQL 后运行 L009MentorBreakProtocolTest 与 L009MentorBreakGuardTest。
 */

package org.jfzr.expansion.l009;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12FriendMentorService;
import org.jfzr.session.Session;
import org.jfzr.social.community.CommunityIdentity;
import org.jfzr.social.community.SocialBody;

final class L009MentorSchemaGuard {
  private static final WeakHashMap<Database, L009MentorSchemaGuard> DATABASES = new WeakHashMap<>();

  private volatile boolean mentorSchemaReady;
  private volatile boolean guardSchemaReady;

  private L009MentorSchemaGuard() {}

  private static synchronized L009MentorSchemaGuard forDatabase(Database database) {
    return DATABASES.computeIfAbsent(database, ignored -> new L009MentorSchemaGuard());
  }

  static CommunityIdentity verifySessionOwnerReadOnly(
      P12WaveStateDao dao, Session session, int expectedCharacterId) {
    SocialBody.require(
        session != null
            && !session.isRevoked()
            && session.characterId() > 0
            && session.account() != null
            && !session.account().isBlank(),
        "missing selected identity");
    if (expectedCharacterId > 0) {
      SocialBody.require(
          session.characterId() == expectedCharacterId, "character changed during operation");
    }
    Database db = dao == null ? null : dao.database();
    SocialBody.require(db != null, "identity directory unavailable");
    try (Connection conn = db.open()) {
      return CommunityIdentity.owner(conn, session);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to verify mentor session owner", failure);
    }
  }

  static void ensureMentorSchemaOnce(P12WaveStateDao dao) {
    Database db = dao == null ? null : dao.database();
    if (db == null) {
      return;
    }
    L009MentorSchemaGuard state = forDatabase(db);
    if (state.mentorSchemaReady) {
      return;
    }
    state.initMentorSchema(dao);
  }

  static void ensureAllSchemasOnce(P12WaveStateDao dao) {
    Database db = dao == null ? null : dao.database();
    if (db == null) {
      return;
    }
    L009MentorSchemaGuard state = forDatabase(db);
    if (state.mentorSchemaReady && state.guardSchemaReady) {
      return;
    }
    state.initAllSchemas(dao);
  }

  static long recordMonotonicPenalty(
      Connection conn, long characterId, long penaltyExpireAt, String reason, long now)
      throws SQLException {
    String sql =
        "INSERT INTO p12_mentor_penalty(character_id, penalty_expire_at, reason, updated_at) "
            + "VALUES(?, ?, ?, ?) "
            + "ON CONFLICT(character_id) DO UPDATE SET "
            + "penalty_expire_at = MAX(p12_mentor_penalty.penalty_expire_at, excluded.penalty_expire_at), "
            + "reason = CASE "
            + "  WHEN excluded.penalty_expire_at >= p12_mentor_penalty.penalty_expire_at "
            + "  THEN excluded.reason "
            + "  ELSE p12_mentor_penalty.reason "
            + "END, "
            + "updated_at = excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setLong(2, penaltyExpireAt);
      ps.setString(3, reason == null ? "" : reason);
      ps.setLong(4, now);
      ps.executeUpdate();
    }
    return queryPenaltyExpireAt(conn, characterId, penaltyExpireAt);
  }

  static void recordMonotonicCooldown(Connection conn, long characterId, long cooldownUntil)
      throws SQLException {
    L009MentorBreakGuardStore.recordUnbindCooldown(conn, characterId, cooldownUntil);
  }

  static synchronized void resetForTest() {
    DATABASES.clear();
  }

  private synchronized void initMentorSchema(P12WaveStateDao dao) {
    if (mentorSchemaReady) {
      return;
    }
    dao.runAtomic(
        true,
        conn -> {
          P12FriendMentorService.ensureMentorSchema(conn);
          return null;
        });
    mentorSchemaReady = true;
  }

  private synchronized void initAllSchemas(P12WaveStateDao dao) {
    if (mentorSchemaReady && guardSchemaReady) {
      return;
    }
    dao.runAtomic(
        true,
        conn -> {
          if (!mentorSchemaReady) {
            P12FriendMentorService.ensureMentorSchema(conn);
          }
          if (!guardSchemaReady) {
            L009MentorBreakGuardStore.ensureSchema(conn);
          }
          return null;
        });
    mentorSchemaReady = true;
    guardSchemaReady = true;
  }

  private static long queryPenaltyExpireAt(Connection conn, long characterId, long fallback)
      throws SQLException {
    String sql = "SELECT penalty_expire_at FROM p12_mentor_penalty WHERE character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : fallback;
      }
    }
  }
}

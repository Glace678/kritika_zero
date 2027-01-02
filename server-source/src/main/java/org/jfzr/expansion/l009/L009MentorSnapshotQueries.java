/* 【模块职责】只读查询师徒绑定、招募卡、待审申请、出师记录、惩罚与冷却快照数据。
 * 【上游入口与下游输出】L009MentorSnapshotEncoder.querySnapshot 委派调用；输出不可变视图记录，绝不执行写操作。
 * 【线程模型与不变量】无状态纯只读 JDBC 查询；每张表查询前校验存在性，不触发任何 DDL 或写事务。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整表列或查询语义后运行 L009MentorBreakProtocolTest 核验。
 */

package org.jfzr.expansion.l009;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.jfzr.expansion.l009.L009MentorSnapshotEncoder.ActiveBindingView;
import org.jfzr.expansion.l009.L009MentorSnapshotEncoder.ApplyRequestView;
import org.jfzr.expansion.l009.L009MentorSnapshotEncoder.EnrollmentView;
import org.jfzr.expansion.l009.L009MentorSnapshotEncoder.GraduationView;
import org.jfzr.feature.P12FriendMentorService;
import org.jfzr.social.community.CommunityIdentity;

final class L009MentorSnapshotQueries {
  private record CharacterMeta(String name, String classType, int level) {}

  private L009MentorSnapshotQueries() {}

  static Optional<CommunityIdentity> resolveOpponent(
      Connection conn, ActiveBindingView active, long characterId) throws SQLException {
    if (active == null) {
      return Optional.empty();
    }
    long oppId = active.mentorId() == characterId ? active.apprenticeId() : active.mentorId();
    if (oppId <= 0L || oppId > Integer.MAX_VALUE) {
      return Optional.empty();
    }
    return CommunityIdentity.findByCharacterId(conn, (int) oppId);
  }

  static ActiveBindingView queryActiveBinding(Connection conn, long characterId)
      throws SQLException {
    String sql =
        "SELECT id, mentor_id, apprentice_id, milestone_points, "
            + "break_requester_id, break_expires_at "
            + "FROM p12_mentor_binding "
            + "WHERE status='ACTIVE' AND (mentor_id=? OR apprentice_id=?) "
            + "ORDER BY id DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setLong(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new ActiveBindingView(
            rs.getLong(1),
            rs.getLong(2),
            rs.getLong(3),
            rs.getInt(4),
            rs.getLong(5),
            rs.getLong(6));
      }
    }
  }

  static int queryGraduateCount(Connection conn, long characterId) throws SQLException {
    String sql =
        "SELECT COUNT(*) FROM p12_mentor_binding WHERE mentor_id=? AND status='GRADUATED'";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  static GraduationView queryGraduation(
      Connection conn, long characterId, boolean hasRegist) throws SQLException {
    String sql =
        "SELECT mentor_id, updated_at FROM p12_mentor_binding "
            + "WHERE apprentice_id=? AND status='GRADUATED' ORDER BY id DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        long mentorId = rs.getLong(1);
        long graduatedAt = rs.getLong(2);
        String mentorName = resolveCharacterName(conn, mentorId, hasRegist);
        return new GraduationView(mentorName, graduatedAt);
      }
    }
  }

  static EnrollmentView queryEnrollment(Connection conn, long characterId) throws SQLException {
    String sql =
        "SELECT id, character_id, actor_name, time_type, title, message, updated_at "
            + "FROM p12_mentor_registration "
            + "WHERE character_id=? AND active=1 ORDER BY id DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        long registId = rs.getLong(1);
        long playerId = rs.getLong(2);
        CharacterMeta meta = queryCharacterMeta(conn, playerId, safeText(rs.getString(3)));
        long updatedAt = rs.getLong(7);
        long expireAt =
            updatedAt > 0L ? updatedAt + P12FriendMentorService.MENTOR_REGIST_EXPIRE_SECONDS : 0L;
        return new EnrollmentView(
            registId,
            playerId,
            meta.classType(),
            meta.name(),
            safeText(rs.getString(5)),
            safeText(rs.getString(6)),
            meta.level(),
            rs.getInt(4),
            0L,
            meta.level() >= 70,
            expireAt);
      }
    }
  }

  static List<ApplyRequestView> queryApplyRequests(
      Connection conn, long characterId, boolean hasRegist) throws SQLException {
    String sql = buildApplyQuerySql(hasRegist);
    List<ApplyRequestView> out = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setLong(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(readApplyRow(conn, rs));
        }
      }
    }
    return List.copyOf(out);
  }

  static long queryPenaltyExpireAt(Connection conn, long characterId) throws SQLException {
    String sql = "SELECT penalty_expire_at FROM p12_mentor_penalty WHERE character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  static long queryCooldownUntil(Connection conn, long characterId) throws SQLException {
    String sql = "SELECT cooldown_until FROM p12_mentor_cooldown WHERE character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static String buildApplyQuerySql(boolean hasRegist) {
    String titleExpr =
        hasRegist ? "CASE WHEN b.title<>'' THEN b.title ELSE COALESCE(r.title,'') END" : "b.title";
    String msgExpr =
        hasRegist
            ? "CASE WHEN b.message<>'' THEN b.message ELSE COALESCE(r.message,'') END"
            : "b.message";
    String timeExpr =
        hasRegist
            ? "CASE WHEN b.time_type<>0 OR b.title<>'' OR b.message<>'' "
                + "THEN b.time_type ELSE COALESCE(r.time_type,0) END"
            : "b.time_type";
    String joinRegist = hasRegist ? "LEFT JOIN p12_mentor_registration r ON r.id=b.regist_id " : "";
    return "SELECT b.id, b.regist_id, b.apprentice_id, "
        + titleExpr + ", " + msgExpr + ", " + timeExpr + ", b.updated_at "
        + "FROM p12_mentor_binding b "
        + joinRegist
        + "WHERE b.status='PENDING' AND (b.mentor_id=? OR b.apprentice_id=?) "
        + "ORDER BY b.id DESC";
  }

  private static ApplyRequestView readApplyRow(Connection conn, ResultSet rs) throws SQLException {
    long applyId = rs.getLong(1);
    long registId = rs.getLong(2);
    long applicantId = rs.getLong(3);
    CharacterMeta meta = queryCharacterMeta(conn, applicantId, "");
    long updatedAt = rs.getLong(7);
    long expireAt =
        updatedAt > 0L ? updatedAt + P12FriendMentorService.MENTOR_APPLY_EXPIRE_SECONDS : 0L;
    return new ApplyRequestView(
        applyId,
        registId,
        applicantId,
        meta.classType(),
        meta.name(),
        safeText(rs.getString(4)),
        safeText(rs.getString(5)),
        meta.level(),
        rs.getInt(6),
        0L,
        meta.level() >= 70,
        expireAt);
  }

  private static CharacterMeta queryCharacterMeta(
      Connection conn, long characterId, String fallbackName) throws SQLException {
    if (characterId <= 0L || characterId > Integer.MAX_VALUE) {
      return new CharacterMeta(safeText(fallbackName), "", 1);
    }
    Optional<CommunityIdentity> identity =
        CommunityIdentity.findByCharacterId(conn, (int) characterId);
    if (identity.isPresent()) {
      CommunityIdentity id = identity.get();
      String classType = id.className();
      if (classType.isBlank()) {
        classType = fallbackClassTypeByCharId(conn, characterId);
      }
      return new CharacterMeta(id.name(), classType, id.level());
    }
    return new CharacterMeta(safeText(fallbackName), fallbackClassTypeByCharId(conn, characterId), 1);
  }

  private static String resolveCharacterName(Connection conn, long characterId, boolean hasRegist)
      throws SQLException {
    if (characterId > 0L && characterId <= Integer.MAX_VALUE) {
      Optional<CommunityIdentity> identity =
          CommunityIdentity.findByCharacterId(conn, (int) characterId);
      if (identity.isPresent()) {
        return identity.get().name();
      }
    }
    if (!hasRegist) {
      return "";
    }
    String sql =
        "SELECT actor_name FROM p12_mentor_registration WHERE character_id=? "
            + "AND actor_name<>'' ORDER BY active DESC, id DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? safeText(rs.getString(1)) : "";
      }
    }
  }

  private static String fallbackClassTypeByCharId(Connection conn, long characterId)
      throws SQLException {
    if (!L009MentorSnapshotEncoder.tableExists(conn, "game_character")) {
      return "";
    }
    String sql = "SELECT class_id FROM game_character WHERE id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return "";
        }
        return switch (rs.getInt(1)) {
          case 1 -> "WARRIOR";
          case 2 -> "ROGUE";
          case 3 -> "MAGE";
          case 4 -> "SCYTHER";
          case 5 -> "ECLAIR";
          case 6 -> "NOBLIA";
          case 7 -> "LINA";
          case 8 -> "MONK";
          default -> "";
        };
      }
    }
  }

  private static String safeText(String text) {
    return text == null ? "" : text;
  }
}

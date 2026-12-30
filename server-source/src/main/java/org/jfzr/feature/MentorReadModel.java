// 【模块职责】查询师徒登记分页、绑定列表及单条绑定。
// 【上游入口与下游输出】原 P12FriendMentorService 接受业务请求并保留公开 API。
// 【线程模型与不变量】一次读取沿用现有 DAO 连接，计数、分页、排序和绑定一致。
// 【安全修改指南（供人类与轻量 AI 阅读）】验证空页、边缘页及双方的绑定列表；不更改毕业或奖励条件。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12FriendMentorService.MentorBinding;
import org.jfzr.feature.P12FriendMentorService.PageResult;
import static org.jfzr.feature.P12FriendMentorService.ensureMentorSchema;
import static org.jfzr.feature.P12FriendMentorService.scalar;

final class MentorReadModel {
  static final int MAX_ACTIVE_APPRENTICES_PER_MENTOR = P12FriendMentorService.MAX_ACTIVE_APPRENTICES_PER_MENTOR;
  static final int MAX_ACTIVE_MENTORS_PER_APPRENTICE = 1;

  private MentorReadModel() {}

  static PageResult<Long> listIdsWithArgs(
      P12WaveStateDao stateDao, String selectSql, int page, int pageSize, Object... args) {
    if (stateDao == null || selectSql == null || selectSql.isBlank()) {
      throw new BusinessRejectionException("invalid_mentor_query");
    }
    final Object[] boundArgs;
    if (args == null) {
      boundArgs = new Object[0];
    } else {
      boundArgs = args;
    }
    int safePage = Math.max(1, page);
    int safeSize = Math.max(1, Math.min(50, pageSize));
    return stateDao.runAtomic(
        false,
        conn -> {
          ensureMentorSchema(conn);
          String countSql = "SELECT COUNT(*) FROM (" + selectSql + ")";
          int total = (int) scalar(conn, countSql, boundArgs);
          int totalPages = Math.max(1, (total + safeSize - 1) / safeSize);
          int effectivePage = Math.min(safePage, totalPages);
          List<Long> items =
              safePage > totalPages
                  ? List.of()
                  : readPage(conn, selectSql, boundArgs, safeSize, (effectivePage - 1) * safeSize);
          return new PageResult<>(List.copyOf(items), safePage, safeSize, total, totalPages);
        });
  }

  static PageResult<MentorBinding> listBindingsPage(
      P12WaveStateDao stateDao, long actorId, int page, int pageSize) {
    if (stateDao == null || actorId <= 0) {
      throw new BusinessRejectionException("invalid_mentor_actor");
    }
    int safePage = Math.max(1, page);
    int safeSize = Math.max(1, Math.min(50, pageSize));
    return stateDao.runAtomic(
        false,
        conn -> {
          ensureMentorSchema(conn);
          String countSql =
              "SELECT COUNT(*) FROM p12_mentor_binding WHERE mentor_id=? OR apprentice_id=?";
          int total = (int) scalar(conn, countSql, actorId, actorId);
          int totalPages = Math.max(1, (total + safeSize - 1) / safeSize);
          if (safePage > totalPages || total == 0) {
            return new PageResult<>(List.of(), safePage, safeSize, total, totalPages);
          }
          int offset = (safePage - 1) * safeSize;
          List<MentorBinding> items = readBindingsPage(conn, actorId, safeSize, offset);
          return new PageResult<>(List.copyOf(items), safePage, safeSize, total, totalPages);
        });
  }

  static int countActiveApprentices(P12WaveStateDao stateDao, long mentorId) {
    if (stateDao == null || mentorId <= 0) {
      return 0;
    }
    return stateDao.runAtomic(
        false,
        conn -> {
          ensureMentorSchema(conn);
          return countActiveApprentices(conn, mentorId);
        });
  }

  static int countActiveMentors(P12WaveStateDao stateDao, long apprenticeId) {
    if (stateDao == null || apprenticeId <= 0) {
      return 0;
    }
    return stateDao.runAtomic(
        false,
        conn -> {
          ensureMentorSchema(conn);
          return countActiveMentors(conn, apprenticeId);
        });
  }

  static boolean canBind(P12WaveStateDao stateDao, long mentorId, long apprenticeId) {
    if (stateDao == null || mentorId <= 0 || apprenticeId <= 0 || mentorId == apprenticeId) {
      return false;
    }
    return stateDao.runAtomic(
        false,
        conn -> {
          ensureMentorSchema(conn);
          return hasBindingCapacity(conn, mentorId, apprenticeId);
        });
  }

  static void validateCapacity(P12WaveStateDao stateDao, long mentorId, long apprenticeId) {
    if (stateDao == null || mentorId <= 0 || apprenticeId <= 0 || mentorId == apprenticeId) {
      throw new BusinessRejectionException("invalid_mentor_pair");
    }
    stateDao.runAtomic(
        false,
        conn -> {
          ensureMentorSchema(conn);
          if (hasExistingPairBinding(conn, mentorId, apprenticeId)) {
            throw new BusinessRejectionException("mentor_pair_already_bound");
          }
          if (countActiveApprentices(conn, mentorId) >= MAX_ACTIVE_APPRENTICES_PER_MENTOR) {
            throw new BusinessRejectionException("mentor_apprentice_limit_reached");
          }
          if (countActiveMentors(conn, apprenticeId) >= MAX_ACTIVE_MENTORS_PER_APPRENTICE) {
            throw new BusinessRejectionException("apprentice_mentor_limit_reached");
          }
          return null;
        });
  }

  static int countActiveApprentices(Connection conn, long mentorId) throws SQLException {
    return (int)
        scalar(
            conn,
            "SELECT COUNT(*) FROM p12_mentor_binding WHERE mentor_id=? AND status='ACTIVE'",
            mentorId);
  }

  static int countActiveMentors(Connection conn, long apprenticeId) throws SQLException {
    return (int)
        scalar(
            conn,
            "SELECT COUNT(*) FROM p12_mentor_binding WHERE apprentice_id=? AND status='ACTIVE'",
            apprenticeId);
  }

  private static boolean hasExistingPairBinding(
      Connection conn, long mentorId, long apprenticeId) throws SQLException {
    long existingPair =
        scalar(
            conn,
            "SELECT COUNT(*) FROM p12_mentor_binding WHERE status IN ('PENDING','ACTIVE','GRADUATED') "
                + "AND ((mentor_id=? AND apprentice_id=?) OR (mentor_id=? AND apprentice_id=?))",
            mentorId,
            apprenticeId,
            apprenticeId,
            mentorId);
    return existingPair > 0;
  }

  private static boolean hasBindingCapacity(
      Connection conn, long mentorId, long apprenticeId) throws SQLException {
    return !hasExistingPairBinding(conn, mentorId, apprenticeId)
        && countActiveApprentices(conn, mentorId) < MAX_ACTIVE_APPRENTICES_PER_MENTOR
        && countActiveMentors(conn, apprenticeId) < MAX_ACTIVE_MENTORS_PER_APPRENTICE;
  }

  private static List<MentorBinding> readBindingsPage(
      Connection conn, long actorId, int pageSize, int offset) throws SQLException {
    List<MentorBinding> out = new ArrayList<>();
    String sql =
        "SELECT id,mentor_id,apprentice_id,status,milestone_points,graduation_claimed,updated_at "
            + "FROM p12_mentor_binding WHERE mentor_id=? OR apprentice_id=? "
            + "ORDER BY id DESC LIMIT ? OFFSET ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, actorId);
      ps.setLong(2, actorId);
      ps.setInt(3, pageSize);
      ps.setInt(4, offset);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(readBinding(rs));
        }
      }
    }
    return out;
  }

  private static List<Long> readPage(
      Connection conn, String selectSql, Object[] args, int pageSize, int offset) throws SQLException {
    List<Long> items = new ArrayList<>();
    try (PreparedStatement page = conn.prepareStatement(selectSql + " LIMIT ? OFFSET ?")) {
      int column = 1;
      for (Object value : args) {
        page.setObject(column++, value);
      }
      page.setInt(column++, pageSize);
      page.setInt(column, offset);
      try (ResultSet rows = page.executeQuery()) {
        while (rows.next()) {
          items.add(rows.getLong(1));
        }
      }
    }
    return items;
  }

  static List<MentorBinding> listBindings(P12WaveStateDao stateDao, long actorId) {
    if (stateDao == null || actorId <= 0) {
      throw new BusinessRejectionException("invalid_mentor_actor");
    }
    return stateDao.runAtomic(
        false,
        conn -> {
          ensureMentorSchema(conn);
          List<MentorBinding> out = new ArrayList<>();
          String sql =
              "SELECT id,mentor_id,apprentice_id,status,milestone_points,graduation_claimed,updated_at "
                  + "FROM p12_mentor_binding WHERE mentor_id=? OR apprentice_id=? ORDER BY id DESC";
          try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, actorId);
            ps.setLong(2, actorId);
            try (ResultSet rs = ps.executeQuery()) {
              while (rs.next()) {
                out.add(readBinding(rs));
              }
            }
          }
          return List.copyOf(out);
        });
  }

  static MentorBinding queryBinding(Connection conn, long id) throws SQLException {
    String sql =
        "SELECT id,mentor_id,apprentice_id,status,milestone_points,graduation_claimed,updated_at "
            + "FROM p12_mentor_binding WHERE id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, id);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("binding_not_found");
        }
        return readBinding(rs);
      }
    }
  }

  record CharacterMentorProfile(String classType, int level, long villageDps, boolean isOvercome) {}

  static CharacterMentorProfile queryCharacterProfile(Connection conn, long characterId)
      throws SQLException {
    int classId = 0;
    int level = 1;
    try (PreparedStatement ps =
        conn.prepareStatement(
            "SELECT class_id, level FROM game_character WHERE id=? AND delete_at IS NULL")) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("mentor_character_not_found");
        }
        classId = rs.getInt(1);
        level = rs.getInt(2);
      }
    }
    String classType = resolveClassType(conn, classId);
    boolean isOvercome = level >= 70;
    return new CharacterMentorProfile(classType, level, 0L, isOvercome);
  }

  static String resolveClassType(Connection conn, int classId) throws SQLException {
    if (tableExists(conn, "ClassInfo")) {
      try (PreparedStatement ps =
          conn.prepareStatement(
              "SELECT Id FROM ClassInfo WHERE CAST(ClassType AS INTEGER)=? ORDER BY rowid LIMIT 1")) {
        ps.setInt(1, classId);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) {
            String id = rs.getString(1);
            if (id != null && !id.isBlank()) {
              return id;
            }
          }
        }
      }
    }
    if (tableExists(conn, "p12_content_class_growth")) {
      try (PreparedStatement ps =
          conn.prepareStatement(
              "SELECT class_id FROM p12_content_class_growth WHERE class_type=? LIMIT 1")) {
        ps.setInt(1, classId);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) {
            String id = rs.getString(1);
            if (id != null && !id.isBlank()) {
              return id;
            }
          }
        }
      }
    }
    return switch (classId) {
      case 0 -> "UNKNOWN";
      case 1 -> "WARRIOR";
      case 2 -> "ROGUE";
      case 3 -> "MAGE";
      case 4 -> "SCYTHER";
      case 5 -> "ECLAIR";
      case 6 -> "NOBLIA";
      case 7 -> "LINA";
      case 8 -> "MONK";
      default -> "CLASS_" + classId;
    };
  }

  static long queryPenaltyExpireAt(Connection conn, long characterId) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement(
            "SELECT penalty_expire_at FROM p12_mentor_penalty WHERE character_id=?")) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  static long queryActiveRegistrationId(Connection conn, long characterId) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement(
            "SELECT id FROM p12_mentor_registration WHERE character_id=? AND active=1 "
                + "ORDER BY id DESC LIMIT 1")) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static MentorBinding readBinding(ResultSet rs) throws SQLException {
    return new MentorBinding(
        rs.getLong(1),
        rs.getLong(2),
        rs.getLong(3),
        rs.getString(4),
        rs.getInt(5),
        rs.getInt(6) == 1,
        rs.getLong(7));
  }
}

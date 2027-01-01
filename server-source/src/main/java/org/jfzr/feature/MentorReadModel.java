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
import org.jfzr.feature.P12FriendMentorService.MentorRankEntry;
import org.jfzr.feature.P12FriendMentorService.PageResult;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import static org.jfzr.feature.P12FriendMentorService.ensureMentorSchema;
import static org.jfzr.feature.P12FriendMentorService.scalar;

final class MentorReadModel {
  static final int MAX_ACTIVE_APPRENTICES_PER_MENTOR = P12FriendMentorService.MAX_ACTIVE_APPRENTICES_PER_MENTOR;
  static final int MAX_ACTIVE_MENTORS_PER_APPRENTICE = 1;
  static final int ENROLLMENT_INFO_TYPE16 = 9249;
  static final int EXPIRED_TIME_TAG16 = 60949;
  // 客户端 0x01b9f7f0 暂未在无客户端二进制的沙箱内反编译确认，集中定义常量以便后续单点对齐。
  static final int MENTOR_BOARD_ENTRY_TYPE16 = OpcodeHash.hash16("Apple::MentorBoardInfo");
  static final int BOARD_CREATED_TIME_TAG16 = OpcodeHash.hash16("CreateTime");

  record MentorEnrollmentRow(
      long registId,
      long playerId,
      String classType,
      String characterName,
      String title,
      String message,
      int level,
      int timeType,
      long villageDps,
      boolean overCome,
      long expiredTime) {}

  record MentorApplyRow(
      long applyId,
      long registId,
      long playerId,
      String classType,
      String characterName,
      String title,
      String message,
      int level,
      int timeType,
      long villageDps,
      boolean overCome,
      long expiredTime) {}

  record MentorBoardRow(
      long postId,
      long parentId,
      long authorId,
      String authorName,
      String title,
      String content,
      long createdAt) {}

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
    return runPagedQuery(
        stateDao,
        page,
        pageSize,
        "SELECT COUNT(*) FROM p12_mentor_binding WHERE mentor_id=? OR apprentice_id=?",
        new Object[] {actorId, actorId},
        (conn, limit, offset) -> readBindingsPage(conn, actorId, limit, offset));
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

  static List<MentorRankEntry> topMentorRanks(P12WaveStateDao stateDao, int limit) {
    if (stateDao == null || limit <= 0) {
      return List.of();
    }
    int safeLimit = Math.min(100, limit);
    try (Connection conn = stateDao.database().open()) {
      if (!hasTable(conn, "p12_mentor_binding")) {
        return List.of();
      }
      String nameExpr = buildMentorNameExpr(conn);
      String sql =
          "SELECT b.mentor_id, " + nameExpr + " AS mentor_name, "
              + "COALESCE(SUM(b.milestone_points), 0) AS total_points, "
              + "COALESCE(SUM(b.graduation_claimed), 0) AS graduated_cnt, "
              + "COALESCE(SUM(CASE WHEN b.status='ACTIVE' THEN 1 ELSE 0 END), 0) AS active_cnt "
              + "FROM p12_mentor_binding b "
              + "WHERE b.status IN ('ACTIVE','GRADUATED') "
              + "GROUP BY b.mentor_id "
              + "ORDER BY total_points DESC, graduated_cnt DESC, b.mentor_id ASC LIMIT ?";
      List<MentorRankEntry> out = new ArrayList<>();
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, safeLimit);
        try (ResultSet rs = ps.executeQuery()) {
          int rank = 1;
          while (rs.next()) {
            out.add(readMentorRankEntry(rs, rank++));
          }
        }
      }
      return List.copyOf(out);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query mentor leaderboard", failure);
    }
  }

  static MentorRankEntry findMentorRank(P12WaveStateDao stateDao, long mentorId) {
    if (stateDao == null || mentorId <= 0L) {
      return null;
    }
    try (Connection conn = stateDao.database().open()) {
      if (!hasTable(conn, "p12_mentor_binding")) {
        return null;
      }
      String nameExpr = buildMentorNameExpr(conn);
      String sql =
          "SELECT rank_num, mentor_id, mentor_name, total_points, graduated_cnt, active_cnt FROM ("
              + "SELECT ROW_NUMBER() OVER (ORDER BY total_points DESC, graduated_cnt DESC, mentor_id ASC) AS rank_num, "
              + "mentor_id, mentor_name, total_points, graduated_cnt, active_cnt FROM ("
              + "SELECT b.mentor_id, " + nameExpr + " AS mentor_name, "
              + "COALESCE(SUM(b.milestone_points), 0) AS total_points, "
              + "COALESCE(SUM(b.graduation_claimed), 0) AS graduated_cnt, "
              + "COALESCE(SUM(CASE WHEN b.status='ACTIVE' THEN 1 ELSE 0 END), 0) AS active_cnt "
              + "FROM p12_mentor_binding b "
              + "WHERE b.status IN ('ACTIVE','GRADUATED') GROUP BY b.mentor_id)) "
              + "WHERE mentor_id = ?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, mentorId);
        try (ResultSet rs = ps.executeQuery()) {
          if (!rs.next()) {
            return null;
          }
          String name = rs.getString(3);
          return new MentorRankEntry(
              rs.getInt(1),
              rs.getLong(2),
              name == null ? "" : name,
              rs.getLong(4),
              rs.getInt(5),
              rs.getInt(6));
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query self mentor rank", failure);
    }
  }

  private static MentorRankEntry readMentorRankEntry(ResultSet rs, int rank) throws SQLException {
    String name = rs.getString(2);
    return new MentorRankEntry(
        rank,
        rs.getLong(1),
        name == null ? "" : name,
        rs.getLong(3),
        rs.getInt(4),
        rs.getInt(5));
  }

  private static String buildMentorNameExpr(Connection conn) throws SQLException {
    boolean hasRegist = hasTable(conn, "p12_mentor_registration");
    boolean hasChar = hasTable(conn, "game_character") && hasColumn(conn, "game_character", "name");
    String regSub =
        "(SELECT r.actor_name FROM p12_mentor_registration r "
            + "WHERE r.character_id=b.mentor_id AND r.actor_name<>'' "
            + "ORDER BY r.active DESC, r.id DESC LIMIT 1)";
    String charSub =
        "(SELECT c.name FROM game_character c WHERE c.id=b.mentor_id LIMIT 1)";
    if (hasRegist && hasChar) {
      return "COALESCE(" + regSub + ", " + charSub + ", '')";
    }
    if (hasRegist) {
      return "COALESCE(" + regSub + ", '')";
    }
    if (hasChar) {
      return "COALESCE(" + charSub + ", '')";
    }
    return "''";
  }

  private static boolean hasTable(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getInt(1) > 0;
      }
    }
  }

  private static boolean hasColumn(Connection conn, String tableName, String columnName)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement("PRAGMA table_info(" + tableName + ")");
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        if (columnName.equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
      return false;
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
    long villageDps = queryCharacterVillageDps(conn, characterId);
    boolean isOvercome = level >= 70;
    return new CharacterMentorProfile(classType, level, villageDps, isOvercome);
  }

  private static long queryCharacterVillageDps(Connection conn, long characterId)
      throws SQLException {
    if (characterId <= 0L) {
      return 0L;
    }
    if (tableExists(conn, "rank_combat_power")) {
      try (PreparedStatement ps =
          conn.prepareStatement(
              "SELECT combat_power FROM rank_combat_power WHERE character_id=? LIMIT 1")) {
        ps.setLong(1, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) {
            long cp = rs.getLong(1);
            if (cp > 0L) {
              return cp;
            }
          }
        }
      }
    }
    if (tableExists(conn, "rank_dps_record")) {
      try (PreparedStatement ps =
          conn.prepareStatement(
              "SELECT COALESCE(MAX(dps), 0) FROM rank_dps_record WHERE character_id=?")) {
        ps.setLong(1, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) {
            return Math.max(0L, rs.getLong(1));
          }
        }
      }
    }
    return 0L;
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
    return hasTable(conn, tableName);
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

  @FunctionalInterface
  private interface PageReader<T> {
    List<T> read(Connection conn, int pageSize, int offset) throws SQLException;
  }

  static PageResult<MentorEnrollmentRow> listRegistrationsPage(
      P12WaveStateDao stateDao, int page, int pageSize) {
    return listRegistrationsPage(stateDao, page, pageSize, 0, "");
  }

  static PageResult<MentorEnrollmentRow> listRegistrationsPage(
      P12WaveStateDao stateDao, int page, int pageSize, int timeType, String keyword) {
    String cleanKeyword = normalizeKeyword(keyword);
    List<Object> args = new ArrayList<>();
    String where = buildRegistFilterWhere(timeType, cleanKeyword, args);
    String countSql =
        "SELECT COUNT(*) FROM p12_mentor_registration r "
            + "LEFT JOIN game_character ch ON ch.id=r.character_id AND ch.delete_at IS NULL "
            + "WHERE " + where;
    return runPagedQuery(
        stateDao,
        page,
        pageSize,
        countSql,
        args.toArray(),
        (conn, limit, offset) -> readRegistrationsPage(conn, timeType, cleanKeyword, limit, offset));
  }

  static PageResult<MentorApplyRow> listAppliesPage(
      P12WaveStateDao stateDao, long actorId, int page, int pageSize) {
    return listAppliesPage(stateDao, actorId, page, pageSize, 0, "");
  }

  static PageResult<MentorApplyRow> listAppliesPage(
      P12WaveStateDao stateDao, long actorId, int page, int pageSize, int timeType, String keyword) {
    if (stateDao == null || actorId <= 0) {
      throw new BusinessRejectionException("invalid_mentor_actor");
    }
    String cleanKeyword = normalizeKeyword(keyword);
    List<Object> args = new ArrayList<>();
    String where = buildApplyFilterWhere(actorId, timeType, cleanKeyword, args);
    String countSql =
        "SELECT COUNT(*) FROM p12_mentor_binding b "
            + "LEFT JOIN p12_mentor_registration r ON r.id=b.regist_id "
            + "LEFT JOIN game_character ch ON ch.id=b.apprentice_id AND ch.delete_at IS NULL "
            + "WHERE " + where;
    return runPagedQuery(
        stateDao,
        page,
        pageSize,
        countSql,
        args.toArray(),
        (conn, limit, offset) -> readAppliesPage(conn, actorId, timeType, cleanKeyword, limit, offset));
  }

  static PageResult<MentorBoardRow> listBoardPage(
      P12WaveStateDao stateDao, int page, int pageSize) {
    return listBoardPage(stateDao, page, pageSize, "");
  }

  static PageResult<MentorBoardRow> listBoardPage(
      P12WaveStateDao stateDao, int page, int pageSize, String keyword) {
    String cleanKeyword = normalizeKeyword(keyword);
    List<Object> args = new ArrayList<>();
    String where = buildBoardFilterWhere(cleanKeyword, args);
    String countSql =
        "SELECT COUNT(*) FROM p12_mentor_board b "
            + "LEFT JOIN game_character ch ON ch.id=b.author_id AND ch.delete_at IS NULL"
            + where;
    return runPagedQuery(
        stateDao,
        page,
        pageSize,
        countSql,
        args.toArray(),
        (conn, limit, offset) -> readBoardPage(conn, cleanKeyword, limit, offset));
  }

  private static <T> PageResult<T> runPagedQuery(
      P12WaveStateDao stateDao,
      int page,
      int pageSize,
      String countSql,
      Object[] countArgs,
      PageReader<T> reader) {
    if (stateDao == null) {
      throw new BusinessRejectionException("invalid_mentor_query");
    }
    int safePage = Math.max(1, page);
    int safeSize = Math.max(1, Math.min(50, pageSize));
    return stateDao.runAtomic(
        false,
        conn -> {
          ensureMentorSchema(conn);
          int total = (int) scalar(conn, countSql, countArgs);
          int totalPages = Math.max(1, (total + safeSize - 1) / safeSize);
          if (safePage > totalPages || total == 0) {
            return new PageResult<>(List.of(), safePage, safeSize, total, totalPages);
          }
          List<T> items = reader.read(conn, safeSize, (safePage - 1) * safeSize);
          return new PageResult<>(List.copyOf(items), safePage, safeSize, total, totalPages);
        });
  }

  static ContainerPayload encodeRegistList(List<MentorEnrollmentRow> rows) {
    return encodeEnrollmentList(rows);
  }

  static ContainerPayload encodeApplyList(List<MentorApplyRow> rows) {
    if (rows == null || rows.isEmpty()) {
      return ContainerPayload.arrayOf(List.of(), ENROLLMENT_INFO_TYPE16);
    }
    List<byte[]> items = new ArrayList<>(rows.size());
    for (MentorApplyRow row : rows) {
      items.add(
          encodeEnrollmentEntry(
              row.applyId(),
              row.playerId(),
              row.classType(),
              row.characterName(),
              row.title(),
              row.message(),
              row.level(),
              row.timeType(),
              row.villageDps(),
              row.overCome(),
              row.expiredTime()));
    }
    return ContainerPayload.arrayOf(items, ENROLLMENT_INFO_TYPE16);
  }

  static ContainerPayload encodeBoardList(List<MentorBoardRow> rows) {
    if (rows == null || rows.isEmpty()) {
      return ContainerPayload.arrayOf(List.of(), MENTOR_BOARD_ENTRY_TYPE16);
    }
    List<byte[]> items = new ArrayList<>(rows.size());
    for (MentorBoardRow row : rows) {
      items.add(
          new PacketWriter()
              .u64(row.postId())
              .u64(row.authorId())
              .bytes(RoleListBuilder.wstr(safeText(row.authorName())))
              .bytes(RoleListBuilder.wstr(safeText(row.title())))
              .bytes(RoleListBuilder.wstr(safeText(row.content())))
              .u16(BOARD_CREATED_TIME_TAG16)
              .u16(P12BinaryWireCodec.DATETIME_TYPE_TAG)
              .u64(P12FriendMentorService.toAppleMicros(row.createdAt()))
              .toByteArray());
    }
    return ContainerPayload.arrayOf(items, MENTOR_BOARD_ENTRY_TYPE16);
  }

  private static ContainerPayload encodeEnrollmentList(List<MentorEnrollmentRow> rows) {
    if (rows == null || rows.isEmpty()) {
      return ContainerPayload.arrayOf(List.of(), ENROLLMENT_INFO_TYPE16);
    }
    List<byte[]> items = new ArrayList<>(rows.size());
    for (MentorEnrollmentRow row : rows) {
      items.add(
          encodeEnrollmentEntry(
              row.registId(),
              row.playerId(),
              row.classType(),
              row.characterName(),
              row.title(),
              row.message(),
              row.level(),
              row.timeType(),
              row.villageDps(),
              row.overCome(),
              row.expiredTime()));
    }
    return ContainerPayload.arrayOf(items, ENROLLMENT_INFO_TYPE16);
  }

  private static byte[] encodeEnrollmentEntry(
      long primaryId,
      long playerId,
      String classType,
      String characterName,
      String title,
      String message,
      int level,
      int timeType,
      long villageDps,
      boolean overCome,
      long expiredTime) {
    return new PacketWriter()
        .u64(primaryId)
        .u64(playerId)
        .bytes(RoleListBuilder.wstr(safeText(classType)))
        .bytes(RoleListBuilder.wstr(safeText(characterName)))
        .bytes(RoleListBuilder.wstr(safeText(title)))
        .bytes(RoleListBuilder.wstr(safeText(message)))
        .u32(level)
        .u16(timeType)
        .u64(villageDps)
        .u8(overCome ? 1 : 0)
        .u16(EXPIRED_TIME_TAG16)
        .u16(P12BinaryWireCodec.DATETIME_TYPE_TAG)
        .u64(expiredTime)
        .toByteArray();
  }

  private static List<MentorEnrollmentRow> readRegistrationsPage(
      Connection conn, int timeType, String keyword, int pageSize, int offset) throws SQLException {
    boolean hasClassInfo = hasClassInfoTable(conn);
    boolean hasCombatPower = tableExists(conn, "rank_combat_power");
    boolean hasDpsRecord = tableExists(conn, "rank_dps_record");
    String classCol = hasClassInfo ? "COALESCE(ci.Id,'')" : "''";
    String classJoin =
        hasClassInfo ? "LEFT JOIN ClassInfo ci ON CAST(ci.ClassType AS INTEGER)=ch.class_id " : "";
    String powerJoin = buildPowerJoins(hasCombatPower, hasDpsRecord);
    String powerCol = buildPowerColumn(hasCombatPower, hasDpsRecord);
    String groupBy = hasClassInfo ? "GROUP BY r.id " : "";
    List<Object> args = new ArrayList<>();
    String where = buildRegistFilterWhere(timeType, keyword, args);
    args.add(pageSize);
    args.add(offset);
    String sql =
        "SELECT r.id,r.character_id," + classCol + ",COALESCE(ch.name,r.actor_name,''),"
            + "r.title,r.message,COALESCE(ch.level,1),r.time_type," + powerCol + ",r.updated_at "
            + "FROM p12_mentor_registration r "
            + "LEFT JOIN game_character ch ON ch.id=r.character_id AND ch.delete_at IS NULL "
            + classJoin + powerJoin + "WHERE " + where + " " + groupBy
            + "ORDER BY r.id DESC LIMIT ? OFFSET ?";
    return queryEnrollments(conn, sql, args.toArray());
  }

  private static List<MentorApplyRow> readAppliesPage(
      Connection conn, long actorId, int timeType, String keyword, int pageSize, int offset)
      throws SQLException {
    boolean hasClassInfo = hasClassInfoTable(conn);
    boolean hasCombatPower = tableExists(conn, "rank_combat_power");
    boolean hasDpsRecord = tableExists(conn, "rank_dps_record");
    String classCol = hasClassInfo ? "COALESCE(ci.Id,'')" : "''";
    String classJoin =
        hasClassInfo ? "LEFT JOIN ClassInfo ci ON CAST(ci.ClassType AS INTEGER)=ch.class_id " : "";
    String powerJoin = buildPowerJoins(hasCombatPower, hasDpsRecord);
    String powerCol = buildPowerColumn(hasCombatPower, hasDpsRecord);
    String groupBy = hasClassInfo ? "GROUP BY b.id " : "";
    List<Object> args = new ArrayList<>();
    String where = buildApplyFilterWhere(actorId, timeType, keyword, args);
    args.add(pageSize);
    args.add(offset);
    String sql =
        "SELECT b.id,b.regist_id,b.apprentice_id," + classCol + ",COALESCE(ch.name,''),"
            + "CASE WHEN b.title<>'' THEN b.title ELSE COALESCE(r.title,'') END,"
            + "CASE WHEN b.message<>'' THEN b.message ELSE COALESCE(r.message,'') END,"
            + "COALESCE(ch.level,1),"
            + "CASE WHEN b.time_type<>0 OR b.title<>'' OR b.message<>'' "
            + "THEN b.time_type ELSE COALESCE(r.time_type,0) END," + powerCol + ",b.updated_at "
            + "FROM p12_mentor_binding b "
            + "LEFT JOIN p12_mentor_registration r ON r.id=b.regist_id "
            + "LEFT JOIN game_character ch ON ch.id=b.apprentice_id AND ch.delete_at IS NULL "
            + classJoin + powerJoin + "WHERE " + where + " "
            + groupBy + "ORDER BY b.id DESC LIMIT ? OFFSET ?";
    List<MentorApplyRow> out = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.size(); i++) {
        ps.setObject(i + 1, args.get(i));
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(readApplyRow(rs));
        }
      }
    }
    return out;
  }

  private static List<MentorEnrollmentRow> queryEnrollments(
      Connection conn, String sql, Object... args) throws SQLException {
    List<MentorEnrollmentRow> out = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(readEnrollmentRow(rs));
        }
      }
    }
    return out;
  }

  private static List<MentorBoardRow> readBoardPage(
      Connection conn, String keyword, int pageSize, int offset) throws SQLException {
    List<Object> args = new ArrayList<>();
    String where = buildBoardFilterWhere(keyword, args);
    args.add(pageSize);
    args.add(offset);
    String sql =
        "SELECT b.id,b.parent_id,b.author_id,COALESCE(ch.name,''),b.title,b.content,b.created_at "
            + "FROM p12_mentor_board b "
            + "LEFT JOIN game_character ch ON ch.id=b.author_id AND ch.delete_at IS NULL"
            + where
            + " ORDER BY CASE WHEN b.parent_id=0 THEN b.id ELSE b.parent_id END DESC, "
            + "CASE WHEN b.parent_id=0 THEN 0 ELSE 1 END ASC, b.id ASC LIMIT ? OFFSET ?";
    List<MentorBoardRow> out = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.size(); i++) {
        ps.setObject(i + 1, args.get(i));
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(
              new MentorBoardRow(
                  rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getString(4),
                  rs.getString(5), rs.getString(6), rs.getLong(7)));
        }
      }
    }
    return out;
  }

  private static MentorEnrollmentRow readEnrollmentRow(ResultSet rs) throws SQLException {
    int level = rs.getInt(7);
    return new MentorEnrollmentRow(
        rs.getLong(1),
        rs.getLong(2),
        rs.getString(3),
        rs.getString(4),
        rs.getString(5),
        rs.getString(6),
        level,
        rs.getInt(8),
        Math.max(0L, rs.getLong(9)),
        level >= 70,
        toExpireAppleMicros(rs.getLong(10), P12FriendMentorService.MENTOR_REGIST_EXPIRE_SECONDS));
  }

  private static MentorApplyRow readApplyRow(ResultSet rs) throws SQLException {
    int level = rs.getInt(8);
    return new MentorApplyRow(
        rs.getLong(1),
        rs.getLong(2),
        rs.getLong(3),
        rs.getString(4),
        rs.getString(5),
        rs.getString(6),
        rs.getString(7),
        level,
        rs.getInt(9),
        Math.max(0L, rs.getLong(10)),
        level >= 70,
        toExpireAppleMicros(rs.getLong(11), P12FriendMentorService.MENTOR_APPLY_EXPIRE_SECONDS));
  }

  private static String buildPowerJoins(boolean hasCombatPower, boolean hasDpsRecord) {
    StringBuilder sb = new StringBuilder();
    if (hasCombatPower) {
      sb.append("LEFT JOIN rank_combat_power rcp ON rcp.character_id=ch.id ");
    }
    if (hasDpsRecord) {
      sb.append("LEFT JOIN (SELECT character_id, MAX(dps) AS max_dps "
          + "FROM rank_dps_record GROUP BY character_id) rdp ON rdp.character_id=ch.id ");
    }
    return sb.toString();
  }

  private static String buildPowerColumn(boolean hasCombatPower, boolean hasDpsRecord) {
    if (hasCombatPower && hasDpsRecord) {
      return "CASE WHEN COALESCE(rcp.combat_power,0)>0 THEN rcp.combat_power ELSE COALESCE(rdp.max_dps,0) END";
    }
    if (hasCombatPower) {
      return "COALESCE(rcp.combat_power,0)";
    }
    if (hasDpsRecord) {
      return "COALESCE(rdp.max_dps,0)";
    }
    return "0";
  }

  private static String buildRegistFilterWhere(int timeType, String keyword, List<Object> args) {
    StringBuilder where = new StringBuilder("r.active=1");
    if (timeType > 0) {
      where.append(" AND r.time_type=?");
      args.add(timeType);
    }
    if (!keyword.isEmpty()) {
      String pattern = toLikePattern(keyword);
      where.append(" AND (LOWER(r.title) LIKE ? ESCAPE '\\' "
          + "OR LOWER(r.message) LIKE ? ESCAPE '\\' "
          + "OR LOWER(COALESCE(ch.name,r.actor_name,'')) LIKE ? ESCAPE '\\')");
      args.add(pattern);
      args.add(pattern);
      args.add(pattern);
    }
    return where.toString();
  }

  private static String buildApplyFilterWhere(
      long actorId, int timeType, String keyword, List<Object> args) {
    StringBuilder where =
        new StringBuilder("b.status='PENDING' AND (b.mentor_id=? OR b.apprentice_id=?)");
    args.add(actorId);
    args.add(actorId);
    if (timeType > 0) {
      where.append(" AND (CASE WHEN b.time_type<>0 OR b.title<>'' OR b.message<>'' "
          + "THEN b.time_type ELSE COALESCE(r.time_type,0) END)=?");
      args.add(timeType);
    }
    if (!keyword.isEmpty()) {
      String pattern = toLikePattern(keyword);
      where.append(" AND (LOWER(CASE WHEN b.title<>'' THEN b.title ELSE COALESCE(r.title,'') END) LIKE ? ESCAPE '\\' "
          + "OR LOWER(CASE WHEN b.message<>'' THEN b.message ELSE COALESCE(r.message,'') END) LIKE ? ESCAPE '\\' "
          + "OR LOWER(COALESCE(ch.name,'')) LIKE ? ESCAPE '\\')");
      args.add(pattern);
      args.add(pattern);
      args.add(pattern);
    }
    return where.toString();
  }

  private static String buildBoardFilterWhere(String keyword, List<Object> args) {
    if (keyword.isEmpty()) {
      return "";
    }
    String pattern = toLikePattern(keyword);
    args.add(pattern);
    args.add(pattern);
    args.add(pattern);
    return " WHERE (LOWER(b.title) LIKE ? ESCAPE '\\' "
        + "OR LOWER(b.content) LIKE ? ESCAPE '\\' "
        + "OR LOWER(COALESCE(ch.name,'')) LIKE ? ESCAPE '\\')";
  }

  private static String normalizeKeyword(String keyword) {
    return keyword == null ? "" : keyword.strip().toLowerCase(java.util.Locale.ROOT);
  }

  private static String toLikePattern(String normalizedKeyword) {
    return "%"
        + normalizedKeyword.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
        + "%";
  }

  private static long toExpireAppleMicros(long updatedAtEpochSeconds, long durationSeconds) {
    if (updatedAtEpochSeconds <= 0L) {
      return 0L;
    }
    return P12FriendMentorService.toAppleMicros(updatedAtEpochSeconds + durationSeconds);
  }

  private static boolean hasClassInfoTable(Connection conn) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_schema WHERE type='table' AND name='ClassInfo' LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next();
    }
  }

  private static String safeText(String value) {
    return value == null ? "" : value;
  }
}

// 【模块职责】为 0x1E48 师徒榜提供只读联表查询，过滤解除关系、封禁账号与软删除角色，并按达成时间与 mentor_id 稳定排序。
// 【上游入口与下游输出】由 L004RankRouter 委派调用，只读联查 p12_mentor_binding（或兼容别名 p12_mentor_bond）、game_character 与 account。
// 【线程模型与不变量】全程只读不建表；强制 b.status IN ('ACTIVE','GRADUATED') AND c.delete_at IS NULL AND a.banned = 0。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更师徒榜过滤或排序后运行 L004GuildMentorIsolationTest 核验过滤与同分名次稳定性。
package org.jfzr.expansion.l004;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l004.L004PageGuard.L004PageRequest;
import org.jfzr.expansion.l004.L004PageGuard.PageWindow;

public final class L004MentorRankQueryService {
  private static final int MAX_LIMIT = 100;
  private static final String TABLE_MENTOR_BINDING = "p12_mentor_binding";
  private static final String TABLE_MENTOR_BOND = "p12_mentor_bond";

  private L004MentorRankQueryService() {}

  public record MentorRankRow(
      int rank,
      long mentorId,
      String mentorName,
      long totalPoints,
      int graduatedCount,
      int activeCount,
      long achievedAt) {}

  public record MentorRankPageResult(
      List<MentorRankRow> entries,
      MentorRankRow selfRank,
      PageWindow window,
      long totalCount,
      long totalPages) {
    public MentorRankPageResult {
      entries = entries == null ? List.of() : List.copyOf(entries);
    }

    public static MentorRankPageResult empty(int pageSize) {
      return new MentorRankPageResult(
          List.of(), null, L004PageGuard.clampWindow(1, pageSize, 0L), 0L, 0L);
    }
  }

  /** 0x1E48：带 L004PageGuard 防 DoS 分页下推的师徒榜只读查询，保留封禁/删角过滤与达成时间排序。 */
  public static MentorRankPageResult queryMentorRankPage(
      P12WaveStateDao dao, long characterId, L004PageRequest request) {
    int safeSize = request == null
        ? L004PageGuard.DEFAULT_PAGE_SIZE
        : L004PageGuard.clampPageSize(request.requestedPageSize());
    if (dao == null) {
      return MentorRankPageResult.empty(safeSize);
    }
    try (Connection conn = dao.database().open()) {
      String mentorTable = resolveMentorTable(conn);
      if (mentorTable == null || !hasIdentityTables(conn)) {
        return MentorRankPageResult.empty(safeSize);
      }
      long totalCount = countEligibleMentors(conn, mentorTable);
      if (totalCount <= 0L) {
        return MentorRankPageResult.empty(safeSize);
      }
      PageWindow window = L004PageGuard.resolve(request, totalCount);
      long totalPages = L004PageGuard.computeTotalPages(totalCount, window.pageSize());
      boolean hasPoints = L004GuildScoreAttributionStore.hasColumn(conn, mentorTable, "milestone_points");
      String sql = buildMentorAggregateSql(mentorTable, hasPoints)
          + " ORDER BY graduated_count DESC, active_count DESC, achieved_at ASC, b.mentor_id ASC"
          + " LIMIT ? OFFSET ?";
      List<MentorRankRow> entries = executePageQuery(conn, sql, window);
      MentorRankRow selfRank = characterId > 0L
          ? executeSelfQuery(conn, buildSelfRankSql(mentorTable, hasPoints), characterId)
          : null;
      return new MentorRankPageResult(entries, selfRank, window, totalCount, totalPages);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query L004 mentor rank page", failure);
    }
  }

  /** 0x1E48：解析分页请求体并填充线协议 overrides。 */
  public static void fillMentorRankOverrides(
      P12WaveStateDao dao, int characterId, byte[] body, Map<String, Object> overrides) {
    if (overrides == null) {
      return;
    }
    L004PageRequest req = L004PageRequest.fromPacketBody(body, 0, 4);
    MentorRankPageResult page = queryMentorRankPage(dao, characterId, req);
    overrides.put("Result", 0);
    overrides.put("Rank", L004RankPayloadEncoder.encodeMentorRanks(page.entries()));
    overrides.put("RankListCount", (long) page.entries().size());
    overrides.put("PageIndex", page.totalCount() <= 0L ? 0L : (long) page.window().pageIndex());
    overrides.put("PageCount", page.totalPages());
    overrides.put("TotalCount", page.totalCount());
    MentorRankRow mine = page.selfRank();
    overrides.put("MyRank", mine == null ? 0L : (long) mine.rank());
    overrides.put("MyPoints", mine == null ? 0L : mine.totalPoints());
    overrides.put("MyGraduatedCount", mine == null ? 0L : (long) mine.graduatedCount());
    overrides.put("MyActiveApprenticeCount", mine == null ? 0L : (long) mine.activeCount());
  }

  /** 0x1E48：查询前 N 名有效导师，按 graduated_count DESC, active_count DESC, MIN(b.updated_at) ASC, b.mentor_id ASC 排序。 */
  public static List<MentorRankRow> topMentorRanks(P12WaveStateDao dao, int limit) {
    if (dao == null || limit <= 0) {
      return List.of();
    }
    int safeLimit = Math.min(MAX_LIMIT, limit);
    try (Connection conn = dao.database().open()) {
      String mentorTable = resolveMentorTable(conn);
      if (mentorTable == null || !hasIdentityTables(conn)) {
        return List.of();
      }
      boolean hasPoints = L004GuildScoreAttributionStore.hasColumn(conn, mentorTable, "milestone_points");
      String sql = buildMentorAggregateSql(mentorTable, hasPoints)
          + " ORDER BY graduated_count DESC, active_count DESC, achieved_at ASC, b.mentor_id ASC LIMIT ?";
      return executeTopQuery(conn, sql, safeLimit);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query L004 mentor leaderboard", failure);
    }
  }

  /** 查询指定导师在 0x1E48 榜单中的确定性排名；封禁、删角或仅含 BROKEN/PENDING 关系时返回 null。 */
  public static MentorRankRow findMentorRank(P12WaveStateDao dao, long mentorId) {
    if (dao == null || mentorId <= 0L) {
      return null;
    }
    try (Connection conn = dao.database().open()) {
      String mentorTable = resolveMentorTable(conn);
      if (mentorTable == null || !hasIdentityTables(conn)) {
        return null;
      }
      boolean hasPoints = L004GuildScoreAttributionStore.hasColumn(conn, mentorTable, "milestone_points");
      return executeSelfQuery(conn, buildSelfRankSql(mentorTable, hasPoints), mentorId);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query L004 self mentor rank", failure);
    }
  }

  private static String resolveMentorTable(Connection conn) throws SQLException {
    if (L004GuildScoreAttributionStore.hasTable(conn, TABLE_MENTOR_BINDING)) {
      return TABLE_MENTOR_BINDING;
    }
    if (L004GuildScoreAttributionStore.hasTable(conn, TABLE_MENTOR_BOND)) {
      return TABLE_MENTOR_BOND;
    }
    return null;
  }

  private static boolean hasIdentityTables(Connection conn) throws SQLException {
    return L004GuildScoreAttributionStore.hasTable(conn, "game_character")
        && L004GuildScoreAttributionStore.hasTable(conn, "account");
  }

  private static String buildMentorAggregateSql(String mentorTable, boolean hasPoints) {
    String pointsExpr = hasPoints ? "COALESCE(SUM(b.milestone_points), 0)" : "0";
    return "SELECT b.mentor_id, COALESCE(c.name, '') AS mentor_name, "
        + pointsExpr + " AS total_points, "
        + "COALESCE(SUM(CASE WHEN b.status = 'GRADUATED' THEN 1 ELSE 0 END), 0) AS graduated_count, "
        + "COALESCE(SUM(CASE WHEN b.status = 'ACTIVE' THEN 1 ELSE 0 END), 0) AS active_count, "
        + "MIN(b.updated_at) AS achieved_at "
        + "FROM " + mentorTable + " b "
        + "INNER JOIN game_character c ON c.id = b.mentor_id "
        + "INNER JOIN account a ON a.id = c.account_id "
        + "WHERE b.status IN ('ACTIVE', 'GRADUATED') "
        + "AND c.delete_at IS NULL "
        + "AND a.banned = 0 "
        + "GROUP BY b.mentor_id, c.name";
  }

  private static String buildSelfRankSql(String mentorTable, boolean hasPoints) {
    String innerSql = buildMentorAggregateSql(mentorTable, hasPoints);
    return "SELECT rank_num, mentor_id, mentor_name, total_points, graduated_count, active_count, achieved_at "
        + "FROM ("
        + "SELECT ROW_NUMBER() OVER ("
        + "ORDER BY graduated_count DESC, active_count DESC, achieved_at ASC, mentor_id ASC) AS rank_num, "
        + "mentor_id, mentor_name, total_points, graduated_count, active_count, achieved_at "
        + "FROM (" + innerSql + ")) WHERE mentor_id = ?";
  }

  private static long countEligibleMentors(Connection conn, String mentorTable) throws SQLException {
    String sql = "SELECT COUNT(DISTINCT b.mentor_id) "
        + "FROM " + mentorTable + " b "
        + "INNER JOIN game_character c ON c.id = b.mentor_id "
        + "INNER JOIN account a ON a.id = c.account_id "
        + "WHERE b.status IN ('ACTIVE', 'GRADUATED') "
        + "AND c.delete_at IS NULL "
        + "AND a.banned = 0";
    try (PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static List<MentorRankRow> executePageQuery(
      Connection conn, String sql, PageWindow window) throws SQLException {
    List<MentorRankRow> rows = new ArrayList<>(window.pageSize());
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, window.pageSize());
      ps.setLong(2, window.offset());
      try (ResultSet rs = ps.executeQuery()) {
        int rank = window.rankStart();
        while (rs.next()) {
          rows.add(new MentorRankRow(
              rank++,
              rs.getLong(1),
              nonNull(rs.getString(2)),
              rs.getLong(3),
              rs.getInt(4),
              rs.getInt(5),
              rs.getLong(6)));
        }
      }
    }
    return List.copyOf(rows);
  }

  private static List<MentorRankRow> executeTopQuery(Connection conn, String sql, int limit)
      throws SQLException {
    List<MentorRankRow> rows = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, limit);
      try (ResultSet rs = ps.executeQuery()) {
        int rank = 1;
        while (rs.next()) {
          rows.add(new MentorRankRow(
              rank++,
              rs.getLong(1),
              nonNull(rs.getString(2)),
              rs.getLong(3),
              rs.getInt(4),
              rs.getInt(5),
              rs.getLong(6)));
        }
      }
    }
    return List.copyOf(rows);
  }

  private static MentorRankRow executeSelfQuery(Connection conn, String sql, long mentorId)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, mentorId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new MentorRankRow(
            rs.getInt(1),
            rs.getLong(2),
            nonNull(rs.getString(3)),
            rs.getLong(4),
            rs.getInt(5),
            rs.getInt(6),
            rs.getLong(7));
      }
    }
  }

  private static String nonNull(String value) {
    return value == null ? "" : value;
  }
}

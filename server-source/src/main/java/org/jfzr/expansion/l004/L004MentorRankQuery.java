// 【模块职责】实现师徒榜(0x1E48)完整分页体解析、SQL LIMIT/OFFSET 下推分页列表与本人排名只读查询。
// 【上游入口与下游输出】供 L004RankingRouter 或榜单服务调用；读取 p12_mentor_binding/p12_mentor_registration/game_character，输出分页列表与本人名次。
// 【线程模型与不变量】所有查询严格只读并检查表存在性；单次分页返回行数<=MAX_PAGE_SIZE，不再退化为仅返回本人单行。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更师徒积分排序规则后运行 L004PaginationDosDefenseTest 核验翻页与本人名次一致性。
package org.jfzr.expansion.l004;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.expansion.l004.L004PageGuard.L004PageRequest;
import org.jfzr.expansion.l004.L004PageGuard.PageWindow;
import org.jfzr.feature.P12FriendMentorService.MentorRankEntry;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.pvp.RankingPersistenceService;

public final class L004MentorRankQuery {
  private L004MentorRankQuery() {}

  public record MentorRankPageResult(
      List<MentorRankEntry> entries,
      MentorRankEntry selfRank,
      PageWindow window,
      long totalCount,
      long totalPages) {
    public MentorRankPageResult {
      entries = List.copyOf(entries);
    }

    public static MentorRankPageResult empty(int pageSize) {
      return new MentorRankPageResult(
          List.of(), null, L004PageGuard.clampWindow(1, pageSize, 0L), 0L, 0L);
    }
  }

  public static MentorRankPageResult queryMentorRankPage(
      P12WaveStateDao dao, long characterId, L004PageRequest request) {
    int safeSize = request == null
        ? L004PageGuard.DEFAULT_PAGE_SIZE
        : L004PageGuard.clampPageSize(request.requestedPageSize());
    if (dao == null) {
      return MentorRankPageResult.empty(safeSize);
    }
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "p12_mentor_binding")) {
        return MentorRankPageResult.empty(safeSize);
      }
      long totalCount = countRankedMentors(conn);
      if (totalCount <= 0L) {
        return MentorRankPageResult.empty(safeSize);
      }
      PageWindow window = L004PageGuard.resolve(request, totalCount);
      long totalPages = L004PageGuard.computeTotalPages(totalCount, window.pageSize());
      String nameExpr = buildMentorNameExpr(conn);
      List<MentorRankEntry> entries = fetchMentorPage(conn, nameExpr, window);
      MentorRankEntry selfRank = characterId > 0L
          ? querySelfMentorRank(conn, nameExpr, characterId)
          : null;
      return new MentorRankPageResult(entries, selfRank, window, totalCount, totalPages);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query L004 mentor rank page", failure);
    }
  }

  public static void fillMentorRankOverrides(
      P12WaveStateDao dao, int characterId, byte[] body, Map<String, Object> overrides) {
    L004PageRequest req = L004PageRequest.fromPacketBody(body, 0, 4);
    MentorRankPageResult page = queryMentorRankPage(dao, characterId, req);
    overrides.put("Result", 0);
    overrides.put("Rank", encodeMentorRanks(page.entries()));
    overrides.put("PageIndex", page.totalCount() <= 0L ? 0L : (long) page.window().pageIndex());
    overrides.put("PageCount", page.totalPages());
    overrides.put("TotalCount", page.totalCount());
    MentorRankEntry mine = page.selfRank();
    overrides.put("MyRank", mine == null ? 0L : (long) mine.rank());
    overrides.put("MyPoints", mine == null ? 0L : mine.totalMilestonePoints());
    overrides.put("MyGraduatedCount", mine == null ? 0L : (long) mine.graduatedCount());
    overrides.put("MyActiveApprenticeCount", mine == null ? 0L : (long) mine.activeApprenticeCount());
  }

  private static long countRankedMentors(Connection conn) throws SQLException {
    String sql = "SELECT COUNT(DISTINCT mentor_id) FROM p12_mentor_binding "
        + "WHERE status IN ('ACTIVE','GRADUATED')";
    try (PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static List<MentorRankEntry> fetchMentorPage(
      Connection conn, String nameExpr, PageWindow window) throws SQLException {
    String sql = "SELECT b.mentor_id, " + nameExpr + " AS mentor_name, "
        + "COALESCE(SUM(b.milestone_points), 0) AS total_points, "
        + "COALESCE(SUM(b.graduation_claimed), 0) AS graduated_cnt, "
        + "COALESCE(SUM(CASE WHEN b.status='ACTIVE' THEN 1 ELSE 0 END), 0) AS active_cnt "
        + "FROM p12_mentor_binding b "
        + "WHERE b.status IN ('ACTIVE','GRADUATED') "
        + "GROUP BY b.mentor_id "
        + "ORDER BY total_points DESC, graduated_cnt DESC, b.mentor_id ASC LIMIT ? OFFSET ?";
    List<MentorRankEntry> out = new ArrayList<>(window.pageSize());
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, window.pageSize());
      ps.setLong(2, window.offset());
      try (ResultSet rs = ps.executeQuery()) {
        int rank = window.rankStart();
        while (rs.next()) {
          String name = rs.getString(2);
          out.add(new MentorRankEntry(
              rank++, rs.getLong(1), name == null ? "" : name,
              rs.getLong(3), rs.getInt(4), rs.getInt(5)));
        }
      }
    }
    return List.copyOf(out);
  }

  private static MentorRankEntry querySelfMentorRank(
      Connection conn, String nameExpr, long mentorId) throws SQLException {
    String sql = "SELECT rank_num, mentor_id, mentor_name, total_points, graduated_cnt, active_cnt "
        + "FROM (SELECT ROW_NUMBER() OVER ("
        + "ORDER BY total_points DESC, graduated_cnt DESC, mentor_id ASC) AS rank_num, "
        + "mentor_id, mentor_name, total_points, graduated_cnt, active_cnt FROM ("
        + "SELECT b.mentor_id, " + nameExpr + " AS mentor_name, "
        + "COALESCE(SUM(b.milestone_points), 0) AS total_points, "
        + "COALESCE(SUM(b.graduation_claimed), 0) AS graduated_cnt, "
        + "COALESCE(SUM(CASE WHEN b.status='ACTIVE' THEN 1 ELSE 0 END), 0) AS active_cnt "
        + "FROM p12_mentor_binding b WHERE b.status IN ('ACTIVE','GRADUATED') "
        + "GROUP BY b.mentor_id)) WHERE mentor_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, mentorId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        String name = rs.getString(3);
        return new MentorRankEntry(
            rs.getInt(1), rs.getLong(2), name == null ? "" : name,
            rs.getLong(4), rs.getInt(5), rs.getInt(6));
      }
    }
  }

  private static String buildMentorNameExpr(Connection conn) throws SQLException {
    boolean hasRegist = PvpMatchService.hasTable(conn, "p12_mentor_registration");
    boolean hasChar = PvpMatchService.hasTable(conn, "game_character")
        && TradeModels.columnExists(conn, "game_character", "name");
    String regSub = "(SELECT r.actor_name FROM p12_mentor_registration r "
        + "WHERE r.character_id=b.mentor_id AND r.actor_name<>'' "
        + "ORDER BY r.active DESC, r.id DESC LIMIT 1)";
    String charSub = "(SELECT ch.name FROM game_character ch WHERE ch.id=b.mentor_id LIMIT 1)";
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

  public static ContainerPayload encodeMentorRanks(List<MentorRankEntry> rows) {
    if (rows == null || rows.isEmpty()) {
      return ContainerPayload.arrayOf(List.of(), 0);
    }
    List<byte[]> items = new ArrayList<>(rows.size());
    for (MentorRankEntry row : rows) {
      items.add(new PacketWriter()
          .u32(row.rank())
          .u64(row.mentorId())
          .bytes(RoleListBuilder.wstr(row.mentorName()))
          .u32(row.totalMilestonePoints())
          .u32(row.graduatedCount())
          .u32(row.activeApprenticeCount())
          .toByteArray());
    }
    return ContainerPayload.arrayOf(items, RankingPersistenceService.MENTOR_RANK_ELEM_TYPE16);
  }
}

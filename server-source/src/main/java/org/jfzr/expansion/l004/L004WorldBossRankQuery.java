// 【模块职责】实现世界 Boss 个人榜(0x1018)与贡献/公会榜(0x385F)的只读 SQL LIMIT/OFFSET 下推分页查询。
// 【上游入口与下游输出】供 L004RankingRouter 或榜单服务调用；读取 wb_instances/wb_damage_log/guild_member/game_guild，输出有界页数据与线协议覆写。
// 【线程模型与不变量】所有查询严格只读并检查表存在性；单次查询返回行数<=MAX_PAGE_SIZE，零全表堆加载与整数溢出。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更排序或列投影后运行 L004PaginationDosDefenseTest 核验翻页与边界钳制。
package org.jfzr.expansion.l004;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l004.L004PageGuard.L004PageRequest;
import org.jfzr.expansion.l004.L004PageGuard.PageWindow;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.pvp.RankingPersistenceService;

public final class L004WorldBossRankQuery {
  private L004WorldBossRankQuery() {}

  public record WbIndivRankRow(
      int rank, long characterId, String playerName, long guildId, int classType, long totalDamage) {}

  public record WbGuildRankRow(
      int rank, long guildId, String guildName, int guildLevel, long totalDamage, int memberCount) {}

  public record WbIndivPageResult(
      List<WbIndivRankRow> entries, PageWindow window, long totalCount, long totalPages) {
    public WbIndivPageResult {
      entries = List.copyOf(entries);
    }

    public static WbIndivPageResult empty(int pageSize) {
      return new WbIndivPageResult(List.of(), L004PageGuard.clampWindow(1, pageSize, 0L), 0L, 0L);
    }
  }

  public record WbGuildPageResult(
      List<WbGuildRankRow> entries, PageWindow window, long totalCount, long totalPages) {
    public WbGuildPageResult {
      entries = List.copyOf(entries);
    }

    public static WbGuildPageResult empty(int pageSize) {
      return new WbGuildPageResult(List.of(), L004PageGuard.clampWindow(1, pageSize, 0L), 0L, 0L);
    }
  }

  public record WbContributionPageResult(
      int type, WbIndivPageResult playerPage, WbGuildPageResult guildPage) {}

  public static WbIndivPageResult queryIndividualPage(
      P12WaveStateDao dao, int characterId, boolean selfPage, L004PageRequest request, Instant now) {
    int safeSize = request == null
        ? L004PageGuard.DEFAULT_PAGE_SIZE
        : L004PageGuard.clampPageSize(request.requestedPageSize());
    if (dao == null) {
      return WbIndivPageResult.empty(safeSize);
    }
    Instant clock = now == null ? Instant.now() : now;
    try (Connection conn = dao.database().open()) {
      Long instanceId = queryLatestInstanceId(conn, clock);
      if (instanceId == null) {
        return WbIndivPageResult.empty(safeSize);
      }
      return queryIndividualPageOnConn(conn, instanceId, characterId, selfPage, request);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query L004 world boss individual rank", failure);
    }
  }

  public static WbGuildPageResult queryGuildPage(
      P12WaveStateDao dao, L004PageRequest request, Instant now) {
    int safeSize = request == null
        ? L004PageGuard.DEFAULT_PAGE_SIZE
        : L004PageGuard.clampPageSize(request.requestedPageSize());
    if (dao == null) {
      return WbGuildPageResult.empty(safeSize);
    }
    Instant clock = now == null ? Instant.now() : now;
    try (Connection conn = dao.database().open()) {
      Long instanceId = queryLatestInstanceId(conn, clock);
      if (instanceId == null || !PvpMatchService.hasTable(conn, "game_guild")) {
        return WbGuildPageResult.empty(safeSize);
      }
      return queryGuildPageOnConn(conn, instanceId, request);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query L004 world boss guild rank", failure);
    }
  }

  public static WbContributionPageResult queryContribution(
      P12WaveStateDao dao, int type, L004PageRequest request, Instant now) {
    int safeSize = request == null
        ? L004PageGuard.DEFAULT_PAGE_SIZE
        : L004PageGuard.clampPageSize(request.requestedPageSize());
    if (dao == null) {
      return new WbContributionPageResult(
          type, WbIndivPageResult.empty(safeSize), WbGuildPageResult.empty(safeSize));
    }
    Instant clock = now == null ? Instant.now() : now;
    try (Connection conn = dao.database().open()) {
      Long instanceId = queryLatestInstanceId(conn, clock);
      if (instanceId == null) {
        return new WbContributionPageResult(
            type, WbIndivPageResult.empty(safeSize), WbGuildPageResult.empty(safeSize));
      }
      WbIndivPageResult players = type == 2
          ? WbIndivPageResult.empty(safeSize)
          : queryIndividualPageOnConn(conn, instanceId, 0, false, request);
      WbGuildPageResult guilds = (type == 1 || !PvpMatchService.hasTable(conn, "game_guild"))
          ? WbGuildPageResult.empty(safeSize)
          : queryGuildPageOnConn(conn, instanceId, request);
      return new WbContributionPageResult(type, players, guilds);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query L004 world boss contribution", failure);
    }
  }

  public static void fillIndividualOverrides(
      P12WaveStateDao dao, int characterId, boolean selfPage, byte[] body,
      Map<String, Object> overrides) {
    L004PageRequest req = L004PageRequest.fromPacketBody(body, 0, 4);
    WbIndivPageResult page = queryIndividualPage(dao, characterId, selfPage, req, Instant.now());
    overrides.put("Result", 0);
    if (page.totalCount() <= 0L) {
      overrides.put("PageIndex", 0L);
      overrides.put("PageCount", 0L);
      overrides.put("TotalCount", 0L);
      overrides.put("Ranks", ContainerPayload.arrayOf(List.of(), 0));
      return;
    }
    overrides.put("PageIndex", (long) page.window().pageIndex());
    overrides.put("PageCount", page.totalPages());
    overrides.put("TotalCount", page.totalCount());
    overrides.put("Ranks", encodeIndividualRanks(page.entries()));
  }

  public static void fillContributionOverrides(
      P12WaveStateDao dao, byte[] body, Map<String, Object> overrides) {
    int type = L004PageGuard.readOptionalInt(body, 0, 0);
    L004PageRequest req = L004PageRequest.fromPacketBody(body, 4, 8);
    WbContributionPageResult result = queryContribution(dao, type, req, Instant.now());
    overrides.put("Result", 0);
    overrides.put("Type", result.type());
    overrides.put("PlayerRank", encodeIndividualRanks(result.playerPage().entries()));
    overrides.put("GuildRank", encodeGuildRanks(result.guildPage().entries()));
    overrides.put("PlayerTotalCount", result.playerPage().totalCount());
    overrides.put("GuildTotalCount", result.guildPage().totalCount());
    overrides.put("PageIndex", (long) result.guildPage().window().pageIndex());
    overrides.put("PageCount", result.guildPage().totalPages());
  }

  private static WbIndivPageResult queryIndividualPageOnConn(
      Connection conn, long instanceId, int characterId, boolean selfPage, L004PageRequest request)
      throws SQLException {
    int pageSize = request == null
        ? L004PageGuard.DEFAULT_PAGE_SIZE
        : L004PageGuard.clampPageSize(request.requestedPageSize());
    long total = countContributors(conn, instanceId);
    if (total <= 0L) {
      return WbIndivPageResult.empty(pageSize);
    }
    long totalPages = L004PageGuard.computeTotalPages(total, pageSize);
    int desiredPage = request == null ? 1 : request.requestedPageIndex();
    if (selfPage) {
      int myRank = queryIndividualRank(conn, instanceId, characterId);
      if (myRank <= 0) {
        return new WbIndivPageResult(
            List.of(), L004PageGuard.clampWindow(1, pageSize, total), total, totalPages);
      }
      desiredPage = (int) Math.min(L004PageGuard.MAX_ALLOWED_PAGE, ((myRank - 1L) / pageSize) + 1L);
    }
    PageWindow window = L004PageGuard.clampWindow(desiredPage, pageSize, total);
    List<WbIndivRankRow> rows = fetchIndividualPage(conn, instanceId, window);
    return new WbIndivPageResult(rows, window, total, totalPages);
  }

  private static WbGuildPageResult queryGuildPageOnConn(
      Connection conn, long instanceId, L004PageRequest request) throws SQLException {
    int pageSize = request == null
        ? L004PageGuard.DEFAULT_PAGE_SIZE
        : L004PageGuard.clampPageSize(request.requestedPageSize());
    boolean hasMembers = PvpMatchService.hasTable(conn, "guild_member");
    boolean hasGuilds = PvpMatchService.hasTable(conn, "game_guild");
    long total = countGuildContributors(conn, instanceId, hasMembers);
    if (total <= 0L) {
      return WbGuildPageResult.empty(pageSize);
    }
    long totalPages = L004PageGuard.computeTotalPages(total, pageSize);
    PageWindow window = L004PageGuard.resolve(request, total);
    List<WbGuildRankRow> rows = fetchGuildPage(conn, instanceId, hasMembers, hasGuilds, window);
    return new WbGuildPageResult(rows, window, total, totalPages);
  }

  private static Long queryLatestInstanceId(Connection conn, Instant now) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "wb_instances")
        || !PvpMatchService.hasTable(conn, "wb_damage_log")) {
      return null;
    }
    long nowSec = now.getEpochSecond();
    String sql = "SELECT instance_id FROM wb_instances ORDER BY CASE "
        + "WHEN status='ACTIVE' AND window_start <= ? AND window_end > ? THEN 0 "
        + "WHEN status='ACTIVE' AND window_end > ? THEN 1 ELSE 2 END, "
        + "instance_id DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, nowSec);
      ps.setLong(2, nowSec);
      ps.setLong(3, nowSec);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : null;
      }
    }
  }

  private static long countContributors(Connection conn, long instanceId) throws SQLException {
    String sql = "SELECT COUNT(*) FROM wb_damage_log WHERE instance_id=? AND total_damage>0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static int queryIndividualRank(Connection conn, long instanceId, int characterId)
      throws SQLException {
    if (characterId <= 0) {
      return 0;
    }
    String sql = "SELECT 1 + (SELECT COUNT(*) FROM wb_damage_log b "
        + "WHERE b.instance_id=m.instance_id AND b.total_damage>0 AND ("
        + "b.total_damage>m.total_damage OR (b.total_damage=m.total_damage AND ("
        + "b.updated_at<m.updated_at OR (b.updated_at=m.updated_at AND b.character_id<m.character_id))))) "
        + "FROM wb_damage_log m WHERE m.instance_id=? AND m.character_id=? AND m.total_damage>0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      ps.setLong(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static List<WbIndivRankRow> fetchIndividualPage(
      Connection conn, long instanceId, PageWindow window) throws SQLException {
    String sql = "SELECT character_id, player_name, guild_id, class_type, total_damage "
        + "FROM wb_damage_log WHERE instance_id=? AND total_damage>0 "
        + "ORDER BY total_damage DESC, updated_at ASC, character_id ASC LIMIT ? OFFSET ?";
    List<WbIndivRankRow> out = new ArrayList<>(window.pageSize());
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      ps.setInt(2, window.pageSize());
      ps.setLong(3, window.offset());
      try (ResultSet rs = ps.executeQuery()) {
        int rank = window.rankStart();
        while (rs.next()) {
          String name = rs.getString(2);
          out.add(new WbIndivRankRow(rank++, rs.getLong(1), name == null ? "" : name,
              rs.getLong(3), rs.getInt(4), rs.getLong(5)));
        }
      }
    }
    return List.copyOf(out);
  }

  private static long countGuildContributors(
      Connection conn, long instanceId, boolean hasMembers) throws SQLException {
    String guildExpr = hasMembers ? "COALESCE(gm.guild_id, d.guild_id)" : "d.guild_id";
    String join = hasMembers ? "LEFT JOIN guild_member gm ON gm.character_id=d.character_id " : "";
    String sql = "SELECT COUNT(DISTINCT " + guildExpr + ") FROM wb_damage_log d " + join
        + "WHERE d.instance_id=? AND d.total_damage>0 AND " + guildExpr + ">0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static List<WbGuildRankRow> fetchGuildPage(
      Connection conn, long instanceId, boolean hasMembers, boolean hasGuilds, PageWindow window)
      throws SQLException {
    String guildExpr = hasMembers ? "COALESCE(gm.guild_id, d.guild_id)" : "d.guild_id";
    String joinClause = (hasMembers ? "LEFT JOIN guild_member gm ON gm.character_id=d.character_id " : "")
        + (hasGuilds ? "LEFT JOIN game_guild g ON g.id=" + guildExpr : "");
    String nameExpr = hasGuilds ? "COALESCE(g.guild_id, '')" : "''";
    String levelExpr = hasGuilds ? "COALESCE(g.level, 0)" : "0";
    String sql = "SELECT " + guildExpr + " AS gid, " + nameExpr + ", " + levelExpr + ", "
        + "SUM(d.total_damage) AS total_damage, COUNT(DISTINCT d.character_id) AS member_cnt "
        + "FROM wb_damage_log d " + joinClause + " "
        + "WHERE d.instance_id=? AND d.total_damage>0 AND " + guildExpr + ">0 "
        + "GROUP BY gid, " + nameExpr + ", " + levelExpr + " "
        + "ORDER BY total_damage DESC, " + levelExpr + " DESC, gid ASC LIMIT ? OFFSET ?";
    List<WbGuildRankRow> out = new ArrayList<>(window.pageSize());
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      ps.setInt(2, window.pageSize());
      ps.setLong(3, window.offset());
      try (ResultSet rs = ps.executeQuery()) {
        int rank = window.rankStart();
        while (rs.next()) {
          String name = rs.getString(2);
          out.add(new WbGuildRankRow(rank++, rs.getLong(1), name == null ? "" : name,
              rs.getInt(3), rs.getLong(4), rs.getInt(5)));
        }
      }
    }
    return List.copyOf(out);
  }

  public static ContainerPayload encodeIndividualRanks(List<WbIndivRankRow> rows) {
    if (rows == null || rows.isEmpty()) {
      return ContainerPayload.arrayOf(List.of(), 0);
    }
    List<byte[]> items = new ArrayList<>(rows.size());
    for (WbIndivRankRow row : rows) {
      items.add(new PacketWriter()
          .u32(row.rank())
          .u64(row.characterId())
          .bytes(RoleListBuilder.wstr(row.playerName()))
          .u32(row.classType())
          .u64(row.totalDamage())
          .u64(row.guildId())
          .toByteArray());
    }
    return ContainerPayload.arrayOf(items, RankingPersistenceService.WB_INDIV_RANK_ELEM_TYPE16);
  }

  public static ContainerPayload encodeGuildRanks(List<WbGuildRankRow> rows) {
    if (rows == null || rows.isEmpty()) {
      return ContainerPayload.arrayOf(List.of(), 0);
    }
    List<byte[]> items = new ArrayList<>(rows.size());
    for (WbGuildRankRow row : rows) {
      items.add(new PacketWriter()
          .u32(row.rank())
          .u64(row.guildId())
          .bytes(RoleListBuilder.wstr(row.guildName()))
          .u32(row.guildLevel())
          .u64(row.totalDamage())
          .u32(row.memberCount())
          .toByteArray());
    }
    return ContainerPayload.arrayOf(items, RankingPersistenceService.WB_GUILD_RANK_ELEM_TYPE16);
  }
}

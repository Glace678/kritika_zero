// 【模块职责】实现公会 Boss 榜(0x6CDA)与公会争霸榜(0x73E9)的只读 SQL LIMIT/OFFSET 下推与当前页公会战积分批量补齐。
// 【上游入口与下游输出】供 L004RankingRouter 或榜单服务调用；读取 game_guild/guild_member/p12_guild_competition，输出有界页数据与线协议覆写。
// 【线程模型与不变量】所有查询严格只读；公会列表受 LIMIT ? OFFSET ? 约束，战积分查询仅限 WHERE gm.guild_id IN (?,...) 最多 51 个 ID。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更公会排序或战积分聚合条件后运行 L004PaginationDosDefenseTest 核验堆边界与准确性。
package org.jfzr.expansion.l004;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.expansion.l004.L004PageGuard.L004PageRequest;
import org.jfzr.expansion.l004.L004PageGuard.PageWindow;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.pvp.RankingPersistenceService;
import org.jfzr.pvp.RankingPersistenceService.GuildBossMemberEntry;
import org.jfzr.pvp.RankingPersistenceService.GuildRankEntry;

public final class L004GuildRankQuery {
  private static final int MAX_WAR_POINT_BATCH = L004PageGuard.MAX_PAGE_SIZE + 1;

  private L004GuildRankQuery() {}

  public record GuildCompetitionPageResult(
      List<GuildRankEntry> entries,
      GuildRankEntry selfGuild,
      Map<Integer, Long> warPoints,
      PageWindow window,
      long totalCount,
      long totalPages) {
    public GuildCompetitionPageResult {
      entries = List.copyOf(entries);
      warPoints = Map.copyOf(warPoints);
    }

    public static GuildCompetitionPageResult empty(int pageSize) {
      return new GuildCompetitionPageResult(
          List.of(), null, Map.of(), L004PageGuard.clampWindow(1, pageSize, 0L), 0L, 0L);
    }
  }

  public record GuildBossPageResult(
      List<GuildRankEntry> guildEntries,
      GuildRankEntry selfGuild,
      List<GuildBossMemberEntry> memberEntries,
      PageWindow window,
      long totalCount,
      long totalPages) {
    public GuildBossPageResult {
      guildEntries = List.copyOf(guildEntries);
      memberEntries = List.copyOf(memberEntries);
    }

    public static GuildBossPageResult empty(int pageSize) {
      return new GuildBossPageResult(
          List.of(), null, List.of(), L004PageGuard.clampWindow(1, pageSize, 0L), 0L, 0L);
    }
  }

  public static GuildCompetitionPageResult queryGuildCompetitionPage(
      P12WaveStateDao dao, int characterId, L004PageRequest request) {
    int safeSize = request == null
        ? L004PageGuard.DEFAULT_PAGE_SIZE
        : L004PageGuard.clampPageSize(request.requestedPageSize());
    if (dao == null) {
      return GuildCompetitionPageResult.empty(safeSize);
    }
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "game_guild")) {
        return GuildCompetitionPageResult.empty(safeSize);
      }
      long totalCount = queryGuildTotal(conn);
      if (totalCount <= 0L) {
        return GuildCompetitionPageResult.empty(safeSize);
      }
      PageWindow window = L004PageGuard.resolve(request, totalCount);
      long totalPages = L004PageGuard.computeTotalPages(totalCount, window.pageSize());
      List<GuildRankEntry> pageGuilds = queryGuildPage(
          conn, RankingPersistenceService.MODE_GUILD_COMPETITION,
          RankingPersistenceService.DEFAULT_SEASON_KEY, window);
      GuildRankEntry selfGuild = querySelfGuildRank(
          conn, characterId, RankingPersistenceService.MODE_GUILD_COMPETITION,
          RankingPersistenceService.DEFAULT_SEASON_KEY);
      Set<Integer> scopedIds = collectScopedGuildIds(pageGuilds, selfGuild);
      Map<Integer, Long> warPoints = queryScopedGuildWarPoints(
          conn, RankingPersistenceService.DEFAULT_SEASON_KEY, scopedIds);
      return new GuildCompetitionPageResult(
          pageGuilds, selfGuild, warPoints, window, totalCount, totalPages);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query L004 guild competition page", failure);
    }
  }

  public static GuildBossPageResult queryGuildBossPage(
      P12WaveStateDao dao, int characterId, L004PageRequest request) {
    int safeSize = request == null
        ? L004PageGuard.DEFAULT_PAGE_SIZE
        : L004PageGuard.clampPageSize(request.requestedPageSize());
    if (dao == null) {
      return GuildBossPageResult.empty(safeSize);
    }
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "game_guild")) {
        return GuildBossPageResult.empty(safeSize);
      }
      long totalCount = queryGuildTotal(conn);
      if (totalCount <= 0L) {
        return GuildBossPageResult.empty(safeSize);
      }
      PageWindow window = L004PageGuard.resolve(request, totalCount);
      long totalPages = L004PageGuard.computeTotalPages(totalCount, window.pageSize());
      List<GuildRankEntry> pageGuilds = queryGuildPage(
          conn, RankingPersistenceService.MODE_GUILD_BOSS,
          RankingPersistenceService.DEFAULT_SEASON_KEY, window);
      GuildRankEntry selfGuild = querySelfGuildRank(
          conn, characterId, RankingPersistenceService.MODE_GUILD_BOSS,
          RankingPersistenceService.DEFAULT_SEASON_KEY);
      List<GuildBossMemberEntry> members = selfGuild == null
          ? List.of()
          : queryGuildBossMemberRanks(
              conn, selfGuild.guildId(), RankingPersistenceService.DEFAULT_SEASON_KEY,
              L004PageGuard.MAX_PAGE_SIZE);
      return new GuildBossPageResult(
          pageGuilds, selfGuild, members, window, totalCount, totalPages);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query L004 guild boss page", failure);
    }
  }

  public static void fillGuildCompetitionOverrides(
      P12WaveStateDao dao, int characterId, byte[] body, Map<String, Object> overrides) {
    L004PageRequest req = L004PageRequest.fromPacketBody(body, 0, 4);
    GuildCompetitionPageResult page = queryGuildCompetitionPage(dao, characterId, req);
    List<byte[]> infoItems = new ArrayList<>(page.entries().size());
    for (GuildRankEntry entry : page.entries()) {
      long warPoint = page.warPoints().getOrDefault(entry.guildId(), 0L);
      infoItems.add(encodeGuildCompetitionEntry(entry, warPoint));
    }
    GuildRankEntry self = page.selfGuild();
    long selfWarPoint = self == null ? 0L : page.warPoints().getOrDefault(self.guildId(), 0L);
    overrides.put("Result", 0);
    overrides.put("Infos", ContainerPayload.arrayOf(
        infoItems, RankingPersistenceService.GUILD_COMP_RANK_ELEM_TYPE16));
    overrides.put("RankListCount", (long) infoItems.size());
    overrides.put("TotalCount", page.totalCount());
    overrides.put("PageIndex", page.totalCount() <= 0L ? 0L : (long) page.window().pageIndex());
    overrides.put("PageCount", page.totalPages());
    overrides.put("Rank", self == null ? 0L : (long) self.rank());
    overrides.put("GuildLevel", self == null ? 0L : (long) self.guildLevel());
    overrides.put("GuildName", self == null ? "" : self.guildName());
    overrides.put("GuildMasterName", self == null ? "" : self.masterName());
    overrides.put("RatingPoint", self == null ? 0L : self.totalScore());
    overrides.put("WarPoint", selfWarPoint);
  }

  public static void fillGuildBossOverrides(
      P12WaveStateDao dao, int characterId, byte[] body, Map<String, Object> overrides) {
    L004PageRequest req = L004PageRequest.fromPacketBody(body, 0, 4);
    GuildBossPageResult page = queryGuildBossPage(dao, characterId, req);
    List<byte[]> guildItems = new ArrayList<>(page.guildEntries().size());
    for (GuildRankEntry entry : page.guildEntries()) {
      guildItems.add(encodeGuildBossGuildEntry(entry));
    }
    List<byte[]> memberItems = new ArrayList<>(page.memberEntries().size());
    for (GuildBossMemberEntry entry : page.memberEntries()) {
      memberItems.add(encodeGuildBossMemberEntry(entry));
    }
    GuildRankEntry self = page.selfGuild();
    overrides.put("Result", 0);
    overrides.put("GuildRanks", ContainerPayload.arrayOf(
        guildItems, RankingPersistenceService.GUILD_BOSS_GUILD_RANK_ELEM_TYPE16));
    overrides.put("MemberRanks", ContainerPayload.arrayOf(
        memberItems, RankingPersistenceService.GUILD_BOSS_MEMBER_RANK_ELEM_TYPE16));
    overrides.put("TotalCount", page.totalCount());
    overrides.put("PageIndex", page.totalCount() <= 0L ? 0L : (long) page.window().pageIndex());
    overrides.put("PageCount", page.totalPages());
    overrides.put("Rank", self == null ? 0L : (long) self.rank());
    overrides.put("RatingPoint", self == null ? 0L : self.totalScore());
  }

  static Map<Integer, Long> queryScopedGuildWarPoints(
      Connection conn, String seasonKey, Collection<Integer> guildIds) throws SQLException {
    if (guildIds == null || guildIds.isEmpty()
        || !PvpMatchService.hasTable(conn, "p12_guild_competition")
        || !PvpMatchService.hasTable(conn, "guild_member")) {
      return Map.of();
    }
    List<Integer> boundedIds = normalizeGuildIds(guildIds);
    if (boundedIds.isEmpty()) {
      return Map.of();
    }
    boolean hasSeason = TradeModels.columnExists(conn, "p12_guild_competition", "season_key");
    String seasonClause = hasSeason ? " AND c.season_key=?" : "";
    String placeholders = repeatPlaceholders(boundedIds.size());
    String sql = "SELECT gm.guild_id, COALESCE(SUM(c.score), 0) "
        + "FROM guild_member gm JOIN p12_guild_competition c ON c.character_id=gm.character_id "
        + "WHERE c.mode=?" + seasonClause + " AND gm.guild_id IN (" + placeholders + ") "
        + "GROUP BY gm.guild_id";
    Map<Integer, Long> points = new HashMap<>(boundedIds.size() * 2);
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      int idx = 1;
      ps.setString(idx++, RankingPersistenceService.MODE_GUILD_WAR_POINT);
      if (hasSeason) {
        ps.setString(idx++, seasonKey);
      }
      for (int guildId : boundedIds) {
        ps.setInt(idx++, guildId);
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          points.put(rs.getInt(1), rs.getLong(2));
        }
      }
    }
    return points;
  }

  private static Set<Integer> collectScopedGuildIds(
      List<GuildRankEntry> pageGuilds, GuildRankEntry selfGuild) {
    Set<Integer> ids = new LinkedHashSet<>(pageGuilds.size() + 1);
    for (GuildRankEntry entry : pageGuilds) {
      if (entry.guildId() > 0 && ids.size() < L004PageGuard.MAX_PAGE_SIZE) {
        ids.add(entry.guildId());
      }
    }
    if (selfGuild != null && selfGuild.guildId() > 0) {
      ids.add(selfGuild.guildId());
    }
    return ids;
  }

  private static List<Integer> normalizeGuildIds(Collection<Integer> guildIds) {
    List<Integer> out = new ArrayList<>(Math.min(guildIds.size(), MAX_WAR_POINT_BATCH));
    Set<Integer> seen = new LinkedHashSet<>();
    for (Integer id : guildIds) {
      if (id != null && id > 0 && seen.add(id)) {
        out.add(id);
        if (out.size() >= MAX_WAR_POINT_BATCH) {
          break;
        }
      }
    }
    return out;
  }

  private static String repeatPlaceholders(int count) {
    StringBuilder sb = new StringBuilder(count * 2);
    for (int i = 0; i < count; i++) {
      if (i > 0) {
        sb.append(',');
      }
      sb.append('?');
    }
    return sb.toString();
  }

  private static long queryGuildTotal(Connection conn) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM game_guild");
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static List<GuildRankEntry> queryGuildPage(
      Connection conn, String mode, String seasonKey, PageWindow window) throws SQLException {
    boolean hasComp = PvpMatchService.hasTable(conn, "p12_guild_competition");
    boolean hasMembers = PvpMatchService.hasTable(conn, "guild_member");
    boolean hasSeason = hasComp
        && TradeModels.columnExists(conn, "p12_guild_competition", "season_key");
    String sql = buildGuildRankBaseSql(hasComp, hasMembers, hasSeason)
        + " ORDER BY total_score DESC, g.level DESC, g.id ASC LIMIT ? OFFSET ?";
    List<GuildRankEntry> out = new ArrayList<>(window.pageSize());
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      int idx = bindGuildScoreParams(ps, hasComp, hasMembers, hasSeason, mode, seasonKey);
      ps.setInt(idx++, window.pageSize());
      ps.setLong(idx, window.offset());
      try (ResultSet rs = ps.executeQuery()) {
        int rank = window.rankStart();
        while (rs.next()) {
          out.add(new GuildRankEntry(rank++, rs.getInt(1), rs.getString(2),
              rs.getInt(3), rs.getString(4), rs.getLong(5), rs.getInt(6)));
        }
      }
    }
    return List.copyOf(out);
  }

  private static GuildRankEntry querySelfGuildRank(
      Connection conn, int characterId, String mode, String seasonKey) throws SQLException {
    if (characterId <= 0 || !PvpMatchService.hasTable(conn, "guild_member")) {
      return null;
    }
    Integer guildId = loadCharacterGuildId(conn, characterId);
    if (guildId == null) {
      return null;
    }
    boolean hasComp = PvpMatchService.hasTable(conn, "p12_guild_competition");
    boolean hasSeason = hasComp
        && TradeModels.columnExists(conn, "p12_guild_competition", "season_key");
    String baseSql = buildGuildRankBaseSql(hasComp, true, hasSeason);
    String sql = "SELECT rank_num, id, guild_id, level, notice_writer, total_score, member_cnt FROM ("
        + "SELECT ROW_NUMBER() OVER (ORDER BY total_score DESC, level DESC, id ASC) AS rank_num, "
        + "id, guild_id, level, notice_writer, total_score, member_cnt FROM (" + baseSql + ")"
        + ") WHERE id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      int idx = bindGuildScoreParams(ps, hasComp, true, hasSeason, mode, seasonKey);
      ps.setInt(idx, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new GuildRankEntry(rs.getInt(1), rs.getInt(2), rs.getString(3),
            rs.getInt(4), rs.getString(5), rs.getLong(6), rs.getInt(7));
      }
    }
  }

  private static Integer loadCharacterGuildId(Connection conn, int characterId) throws SQLException {
    String sql = "SELECT guild_id FROM guild_member WHERE character_id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : null;
      }
    }
  }

  private static List<GuildBossMemberEntry> queryGuildBossMemberRanks(
      Connection conn, int guildId, String seasonKey, int limit) throws SQLException {
    if (guildId <= 0 || !PvpMatchService.hasTable(conn, "guild_member")) {
      return List.of();
    }
    boolean hasComp = PvpMatchService.hasTable(conn, "p12_guild_competition");
    boolean hasSeason = hasComp
        && TradeModels.columnExists(conn, "p12_guild_competition", "season_key");
    boolean hasChars = PvpMatchService.hasTable(conn, "game_character")
        && TradeModels.columnExists(conn, "game_character", "name");
    String nameCol = hasChars ? "COALESCE(ch.name, '')" : "''";
    String charJoin = hasChars ? " LEFT JOIN game_character ch ON ch.id=gm.character_id" : "";
    String scoreCol = hasComp ? "COALESCE(c.score, 0)" : "0";
    String stageCol = hasComp ? "COALESCE(c.stage_cleared, 0)" : "0";
    String seasonClause = hasSeason ? " AND c.season_key=?" : "";
    String compJoin = hasComp
        ? " LEFT JOIN p12_guild_competition c ON c.character_id=gm.character_id AND c.mode=?"
            + seasonClause
        : "";
    int boundedLimit = L004PageGuard.clampPageSize(limit);
    String sql = "SELECT gm.character_id, " + nameCol + ", " + scoreCol + " AS score, "
        + stageCol + " AS stage_cleared FROM guild_member gm" + charJoin + compJoin
        + " WHERE gm.guild_id=? ORDER BY score DESC, stage_cleared DESC, gm.character_id ASC LIMIT ?";
    List<GuildBossMemberEntry> out = new ArrayList<>(boundedLimit);
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      int idx = 1;
      if (hasComp) {
        ps.setString(idx++, RankingPersistenceService.MODE_GUILD_BOSS);
        if (hasSeason) {
          ps.setString(idx++, seasonKey);
        }
      }
      ps.setInt(idx++, guildId);
      ps.setInt(idx, boundedLimit);
      try (ResultSet rs = ps.executeQuery()) {
        int rank = 1;
        while (rs.next()) {
          out.add(new GuildBossMemberEntry(
              rank++, rs.getInt(1), rs.getString(2), rs.getLong(3), rs.getInt(4)));
        }
      }
    }
    return List.copyOf(out);
  }

  private static String buildGuildRankBaseSql(
      boolean hasComp, boolean hasMembers, boolean hasSeason) {
    String scoreJoin = "";
    String scoreCol = "0";
    if (hasComp && hasMembers) {
      String seasonClause = hasSeason ? " AND c.season_key=?" : "";
      scoreJoin = " LEFT JOIN (SELECT gm.guild_id, SUM(c.score) AS total_score "
          + "FROM guild_member gm JOIN p12_guild_competition c ON c.character_id=gm.character_id "
          + "WHERE c.mode=?" + seasonClause + " GROUP BY gm.guild_id) s ON s.guild_id=g.id";
      scoreCol = "COALESCE(s.total_score, 0)";
    }
    String countJoin = hasMembers
        ? " LEFT JOIN (SELECT guild_id, COUNT(*) AS member_cnt FROM guild_member GROUP BY guild_id) m "
            + "ON m.guild_id=g.id"
        : "";
    String countCol = hasMembers ? "COALESCE(m.member_cnt, 0)" : "0";
    return "SELECT g.id, g.guild_id, g.level, COALESCE(g.notice_writer, '') AS notice_writer, "
        + scoreCol + " AS total_score, " + countCol + " AS member_cnt "
        + "FROM game_guild g" + scoreJoin + countJoin;
  }

  private static int bindGuildScoreParams(
      PreparedStatement ps, boolean hasComp, boolean hasMembers, boolean hasSeason,
      String mode, String seasonKey) throws SQLException {
    int idx = 1;
    if (hasComp && hasMembers) {
      ps.setString(idx++, mode);
      if (hasSeason) {
        ps.setString(idx++, seasonKey);
      }
    }
    return idx;
  }

  private static byte[] encodeGuildCompetitionEntry(GuildRankEntry entry, long warPoint) {
    return new PacketWriter()
        .u32(entry.rank())
        .u32(entry.guildLevel())
        .bytes(RoleListBuilder.wstr(entry.guildName()))
        .bytes(RoleListBuilder.wstr(entry.masterName()))
        .u32(entry.totalScore())
        .u32(warPoint)
        .toByteArray();
  }

  private static byte[] encodeGuildBossGuildEntry(GuildRankEntry entry) {
    return new PacketWriter()
        .u32(entry.rank())
        .u32(entry.guildLevel())
        .bytes(RoleListBuilder.wstr(entry.guildName()))
        .bytes(RoleListBuilder.wstr(entry.masterName()))
        .u64(entry.totalScore())
        .u32(entry.memberCount())
        .toByteArray();
  }

  private static byte[] encodeGuildBossMemberEntry(GuildBossMemberEntry entry) {
    return new PacketWriter()
        .u32(entry.rank())
        .u64(entry.characterId())
        .bytes(RoleListBuilder.wstr(entry.playerName()))
        .u64(entry.score())
        .u32(entry.stageCleared())
        .toByteArray();
  }
}

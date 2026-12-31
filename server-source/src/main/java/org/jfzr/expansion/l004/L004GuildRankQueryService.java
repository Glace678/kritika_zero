// 【模块职责】为 0x6CDA 公会 Boss 榜与 0x73E9 公会争霸榜提供按账本固化 guild_id 聚合与达成时间确定性排序的只读查询。
// 【上游入口与下游输出】由 L004RankRouter 委派调用，消费 L004GuildScoreAttributionStore 只读得分源与 game_guild/guild_member/account 表。
// 【线程模型与不变量】全程只读不建表；强制过滤已封禁账号与已删除角色；排序固定为 total_score DESC, first_achieved_at ASC, guild_id ASC。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更聚合或次级排序后运行 L004GuildMentorIsolationTest 核验退会 0 迁移与同分稳定名次。
package org.jfzr.expansion.l004;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l004.L004GuildScoreAttributionStore.ScoreSourcePlan;
import org.jfzr.expansion.l004.L004PageGuard.L004PageRequest;
import org.jfzr.expansion.l004.L004PageGuard.PageWindow;

public final class L004GuildRankQueryService {
  private static final int MAX_LIMIT = 100;

  private L004GuildRankQueryService() {}

  public record GuildRankRow(
      int rank,
      int guildId,
      String guildName,
      int guildLevel,
      String masterName,
      long totalScore,
      long firstAchievedAt,
      int memberCount) {}

  public record GuildMemberRankRow(
      int rank,
      int characterId,
      String characterName,
      long score,
      int stageCleared,
      long achievedAt) {}

  public record GuildBossPageResult(
      List<GuildRankRow> guildEntries,
      GuildRankRow selfGuild,
      List<GuildMemberRankRow> memberEntries,
      PageWindow window,
      long totalCount,
      long totalPages) {
    public GuildBossPageResult {
      guildEntries = guildEntries == null ? List.of() : List.copyOf(guildEntries);
      memberEntries = memberEntries == null ? List.of() : List.copyOf(memberEntries);
    }

    public static GuildBossPageResult empty(int pageSize) {
      return new GuildBossPageResult(
          List.of(), null, List.of(), L004PageGuard.clampWindow(1, pageSize, 0L), 0L, 0L);
    }
  }

  public record GuildCompetitionPageResult(
      List<GuildRankRow> entries,
      GuildRankRow selfGuild,
      Map<Integer, Long> warPoints,
      PageWindow window,
      long totalCount,
      long totalPages) {
    public GuildCompetitionPageResult {
      entries = entries == null ? List.of() : List.copyOf(entries);
      warPoints = warPoints == null ? Map.of() : Map.copyOf(warPoints);
    }

    public static GuildCompetitionPageResult empty(int pageSize) {
      return new GuildCompetitionPageResult(
          List.of(), null, Map.of(), L004PageGuard.clampWindow(1, pageSize, 0L), 0L, 0L);
    }
  }

  /** 0x6CDA：带 L004PageGuard 分页下推的公会 Boss 榜只读查询。 */
  public static GuildBossPageResult queryGuildBossPage(
      P12WaveStateDao dao, int characterId, L004PageRequest request) {
    return queryGuildBossPage(
        dao, characterId, L004GuildScoreAttributionStore.DEFAULT_SEASON_KEY, request);
  }

  public static GuildBossPageResult queryGuildBossPage(
      P12WaveStateDao dao, int characterId, String seasonKey, L004PageRequest request) {
    int safeSize = safePageSize(request);
    if (dao == null) {
      return GuildBossPageResult.empty(safeSize);
    }
    String safeSeason = L004GuildScoreAttributionStore.normalizeSeason(seasonKey);
    try (Connection conn = dao.database().open()) {
      if (!L004GuildScoreAttributionStore.hasTable(conn, "game_guild")) {
        return GuildBossPageResult.empty(safeSize);
      }
      long totalCount = queryGuildTotal(conn);
      if (totalCount <= 0L) {
        return GuildBossPageResult.empty(safeSize);
      }
      PageWindow window = L004PageGuard.resolve(request, totalCount);
      long totalPages = L004PageGuard.computeTotalPages(totalCount, window.pageSize());
      List<GuildRankRow> guilds = executeGuildLeaderboardPage(
          conn, L004GuildScoreAttributionStore.MODE_GUILD_BOSS, safeSeason, window);
      GuildRankRow selfGuild = querySelfGuildOnConn(
          conn, characterId, L004GuildScoreAttributionStore.MODE_GUILD_BOSS, safeSeason);
      List<GuildMemberRankRow> members = querySelfGuildBossMembers(conn, selfGuild, safeSeason);
      return new GuildBossPageResult(guilds, selfGuild, members, window, totalCount, totalPages);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query L004 guild boss page", failure);
    }
  }

  /** 0x73E9：带 L004PageGuard 分页下推与当前页战积分批量补齐的公会争霸榜只读查询。 */
  public static GuildCompetitionPageResult queryGuildCompetitionPage(
      P12WaveStateDao dao, int characterId, L004PageRequest request) {
    return queryGuildCompetitionPage(
        dao, characterId, L004GuildScoreAttributionStore.DEFAULT_SEASON_KEY, request);
  }

  public static GuildCompetitionPageResult queryGuildCompetitionPage(
      P12WaveStateDao dao, int characterId, String seasonKey, L004PageRequest request) {
    int safeSize = safePageSize(request);
    if (dao == null) {
      return GuildCompetitionPageResult.empty(safeSize);
    }
    String safeSeason = L004GuildScoreAttributionStore.normalizeSeason(seasonKey);
    try (Connection conn = dao.database().open()) {
      if (!L004GuildScoreAttributionStore.hasTable(conn, "game_guild")) {
        return GuildCompetitionPageResult.empty(safeSize);
      }
      long totalCount = queryGuildTotal(conn);
      if (totalCount <= 0L) {
        return GuildCompetitionPageResult.empty(safeSize);
      }
      PageWindow window = L004PageGuard.resolve(request, totalCount);
      long totalPages = L004PageGuard.computeTotalPages(totalCount, window.pageSize());
      List<GuildRankRow> guilds = executeGuildLeaderboardPage(
          conn, L004GuildScoreAttributionStore.MODE_GUILD_COMPETITION, safeSeason, window);
      GuildRankRow selfGuild = querySelfGuildOnConn(
          conn, characterId, L004GuildScoreAttributionStore.MODE_GUILD_COMPETITION, safeSeason);
      Map<Integer, Long> warPoints = L004GuildRankSqlHelper.queryScopedGuildWarPoints(
          conn, safeSeason, L004GuildRankSqlHelper.collectScopedGuildIds(guilds, selfGuild));
      return new GuildCompetitionPageResult(
          guilds, selfGuild, warPoints, window, totalCount, totalPages);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query L004 guild competition page", failure);
    }
  }

  /** 0x6CDA：解析分页体并填充线协议 overrides。 */
  public static void fillGuildBossOverrides(
      P12WaveStateDao dao, int characterId, byte[] body, Map<String, Object> overrides) {
    if (overrides == null) {
      return;
    }
    L004PageRequest req = L004PageRequest.fromPacketBody(body, 0, 4);
    GuildBossPageResult page = queryGuildBossPage(dao, characterId, req);
    GuildRankRow self = page.selfGuild();
    overrides.put("Result", 0);
    overrides.put("GuildRanks", L004RankPayloadEncoder.encodeGuildBossGuilds(page.guildEntries()));
    overrides.put("MemberRanks", L004RankPayloadEncoder.encodeGuildBossMembers(page.memberEntries()));
    overrides.put("RankListCount", (long) page.guildEntries().size());
    overrides.put("TotalCount", page.totalCount());
    overrides.put("PageIndex", page.totalCount() <= 0L ? 0L : (long) page.window().pageIndex());
    overrides.put("PageCount", page.totalPages());
    overrides.put("Rank", self == null ? 0L : (long) self.rank());
    overrides.put("RatingPoint", self == null ? 0L : self.totalScore());
  }

  /** 0x73E9：解析分页体并填充线协议 overrides。 */
  public static void fillGuildCompetitionOverrides(
      P12WaveStateDao dao, int characterId, byte[] body, Map<String, Object> overrides) {
    if (overrides == null) {
      return;
    }
    L004PageRequest req = L004PageRequest.fromPacketBody(body, 0, 4);
    GuildCompetitionPageResult page = queryGuildCompetitionPage(dao, characterId, req);
    GuildRankRow self = page.selfGuild();
    long selfWarPoint = self == null ? 0L : page.warPoints().getOrDefault(self.guildId(), 0L);
    overrides.put("Result", 0);
    overrides.put("Infos", L004RankPayloadEncoder.encodeGuildCompetitionInfos(
        page.entries(), page.warPoints()));
    overrides.put("RankListCount", (long) page.entries().size());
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

  /** 0x6CDA：公会 Boss 总榜只读查询。 */
  public static List<GuildRankRow> queryGuildBossLeaderboard(
      P12WaveStateDao dao, String seasonKey, int limit) {
    return queryGuildLeaderboard(dao, L004GuildScoreAttributionStore.MODE_GUILD_BOSS, seasonKey, limit);
  }

  /** 0x73E9：公会争霸总榜只读查询。 */
  public static List<GuildRankRow> queryGuildCompetitionLeaderboard(
      P12WaveStateDao dao, String seasonKey, int limit) {
    return queryGuildLeaderboard(
        dao, L004GuildScoreAttributionStore.MODE_GUILD_COMPETITION, seasonKey, limit);
  }

  /** 通用公会榜只读查询：按账本固化的 guild_id 汇总，排序为 total_score DESC, first_achieved_at ASC, guild_id ASC。 */
  public static List<GuildRankRow> queryGuildLeaderboard(
      P12WaveStateDao dao, String mode, String seasonKey, int limit) {
    if (dao == null || limit <= 0) {
      return List.of();
    }
    String safeMode = L004GuildScoreAttributionStore.normalizeMode(mode);
    String safeSeason = L004GuildScoreAttributionStore.normalizeSeason(seasonKey);
    int safeLimit = Math.min(MAX_LIMIT, limit);
    try (Connection conn = dao.database().open()) {
      if (!L004GuildScoreAttributionStore.hasTable(conn, "game_guild")) {
        return List.of();
      }
      return executeGuildLeaderboard(conn, safeMode, safeSeason, safeLimit);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query L004 guild leaderboard", failure);
    }
  }

  /** 查询角色当前所属公会的确定性排名。 */
  public static GuildRankRow querySelfGuildRank(
      P12WaveStateDao dao, int characterId, String mode, String seasonKey) {
    if (dao == null || characterId <= 0) {
      return null;
    }
    String safeMode = L004GuildScoreAttributionStore.normalizeMode(mode);
    String safeSeason = L004GuildScoreAttributionStore.normalizeSeason(seasonKey);
    try (Connection conn = dao.database().open()) {
      if (!L004GuildScoreAttributionStore.hasTable(conn, "game_guild")
          || !L004GuildScoreAttributionStore.hasTable(conn, "guild_member")) {
        return null;
      }
      int guildId = findCharacterGuildId(conn, characterId);
      if (guildId <= 0) {
        return null;
      }
      return executeSelfGuildRank(conn, guildId, safeMode, safeSeason);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query L004 self guild rank", failure);
    }
  }

  /** 0x6CDA 成员细榜：按账本中归属该 guild_id 的得分排序（score DESC, achieved_at ASC, character_id ASC）。 */
  public static List<GuildMemberRankRow> queryGuildBossMemberRanks(
      P12WaveStateDao dao, int guildId, String seasonKey, int limit) {
    if (dao == null || guildId <= 0 || limit <= 0) {
      return List.of();
    }
    String safeSeason = L004GuildScoreAttributionStore.normalizeSeason(seasonKey);
    int safeLimit = Math.min(MAX_LIMIT, limit);
    try (Connection conn = dao.database().open()) {
      ScoreSourcePlan plan = L004GuildScoreAttributionStore.buildReadOnlyScoreSource(conn);
      if (!plan.hasAnySource()) {
        return List.of();
      }
      return executeMemberRanks(conn, plan, guildId, safeSeason, safeLimit);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query L004 guild boss member ranks", failure);
    }
  }

  private static int safePageSize(L004PageRequest request) {
    return request == null
        ? L004PageGuard.DEFAULT_PAGE_SIZE
        : L004PageGuard.clampPageSize(request.requestedPageSize());
  }

  private static long queryGuildTotal(Connection conn) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM game_guild");
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static GuildRankRow querySelfGuildOnConn(
      Connection conn, int characterId, String mode, String seasonKey) throws SQLException {
    if (characterId <= 0 || !L004GuildScoreAttributionStore.hasTable(conn, "guild_member")) {
      return null;
    }
    int guildId = findCharacterGuildId(conn, characterId);
    return guildId <= 0 ? null : executeSelfGuildRank(conn, guildId, mode, seasonKey);
  }

  private static List<GuildMemberRankRow> querySelfGuildBossMembers(
      Connection conn, GuildRankRow selfGuild, String seasonKey) throws SQLException {
    if (selfGuild == null) {
      return List.of();
    }
    ScoreSourcePlan plan = L004GuildScoreAttributionStore.buildReadOnlyScoreSource(conn);
    if (!plan.hasAnySource()) {
      return List.of();
    }
    return executeMemberRanks(
        conn, plan, selfGuild.guildId(), seasonKey, L004PageGuard.MAX_PAGE_SIZE);
  }

  private static List<GuildRankRow> executeGuildLeaderboardPage(
      Connection conn, String mode, String seasonKey, PageWindow window) throws SQLException {
    ScoreSourcePlan plan = L004GuildScoreAttributionStore.buildReadOnlyScoreSource(conn);
    String sql = L004GuildRankSqlHelper.buildGuildBaseSql(conn, plan)
        + " ORDER BY total_score DESC, first_achieved_at ASC, g.id ASC LIMIT ? OFFSET ?";
    List<GuildRankRow> rows = new ArrayList<>(window.pageSize());
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      int idx = plan.hasAnySource()
          ? L004GuildScoreAttributionStore.bindScoreSourceParams(ps, 1, plan, mode, seasonKey)
          : 1;
      ps.setInt(idx++, window.pageSize());
      ps.setLong(idx, window.offset());
      try (ResultSet rs = ps.executeQuery()) {
        int rank = window.rankStart();
        while (rs.next()) {
          rows.add(readGuildRankRow(rs, rank++));
        }
      }
    }
    return List.copyOf(rows);
  }

  private static List<GuildRankRow> executeGuildLeaderboard(
      Connection conn, String mode, String seasonKey, int limit) throws SQLException {
    ScoreSourcePlan plan = L004GuildScoreAttributionStore.buildReadOnlyScoreSource(conn);
    String baseSql = L004GuildRankSqlHelper.buildGuildBaseSql(conn, plan);
    String sql = baseSql + " ORDER BY total_score DESC, first_achieved_at ASC, g.id ASC LIMIT ?";
    List<GuildRankRow> rows = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      int idx = 1;
      if (plan.hasAnySource()) {
        idx = L004GuildScoreAttributionStore.bindScoreSourceParams(ps, idx, plan, mode, seasonKey);
      }
      ps.setInt(idx, limit);
      try (ResultSet rs = ps.executeQuery()) {
        int rank = 1;
        while (rs.next()) {
          rows.add(readGuildRankRow(rs, rank++));
        }
      }
    }
    return List.copyOf(rows);
  }

  private static GuildRankRow executeSelfGuildRank(
      Connection conn, int guildId, String mode, String seasonKey) throws SQLException {
    ScoreSourcePlan plan = L004GuildScoreAttributionStore.buildReadOnlyScoreSource(conn);
    String baseSql = L004GuildRankSqlHelper.buildGuildBaseSql(conn, plan);
    String sql =
        "SELECT rank_num, id, guild_id, level, notice_writer, total_score, first_achieved_at, member_cnt "
            + "FROM ("
            + "SELECT ROW_NUMBER() OVER ("
            + "ORDER BY total_score DESC, first_achieved_at ASC, id ASC) AS rank_num, "
            + "id, guild_id, level, notice_writer, total_score, first_achieved_at, member_cnt "
            + "FROM (" + baseSql + ")) WHERE id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      int idx = 1;
      if (plan.hasAnySource()) {
        idx = L004GuildScoreAttributionStore.bindScoreSourceParams(ps, idx, plan, mode, seasonKey);
      }
      ps.setInt(idx, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new GuildRankRow(
            rs.getInt(1),
            rs.getInt(2),
            nonNull(rs.getString(3)),
            rs.getInt(4),
            nonNull(rs.getString(5)),
            rs.getLong(6),
            rs.getLong(7),
            rs.getInt(8));
      }
    }
  }

  private static List<GuildMemberRankRow> executeMemberRanks(
      Connection conn, ScoreSourcePlan plan, int guildId, String seasonKey, int limit)
      throws SQLException {
    boolean hasChars = L004GuildScoreAttributionStore.hasTable(conn, "game_character");
    boolean hasAccounts = L004GuildScoreAttributionStore.hasTable(conn, "account");
    String activeJoin =
        L004GuildRankSqlHelper.buildActiveCharacterFilterJoin("src", hasChars, hasAccounts);
    String nameExpr = hasChars ? "COALESCE(ch.name, '')" : "''";
    String sql =
        "SELECT src.character_id, " + nameExpr + " AS character_name, "
            + "SUM(src.score) AS score, MAX(src.stage_cleared) AS stage_cleared, "
            + "MAX(src.achieved_at) AS achieved_at "
            + "FROM (" + plan.sql() + ") src"
            + activeJoin
            + " WHERE src.guild_id = ?"
            + L004GuildRankSqlHelper.buildActiveCharacterWhereClause(hasChars, hasAccounts)
            + " GROUP BY src.character_id, character_name "
            + "ORDER BY score DESC, achieved_at ASC, src.character_id ASC LIMIT ?";
    List<GuildMemberRankRow> rows = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      int idx = L004GuildScoreAttributionStore.bindScoreSourceParams(
          ps, 1, plan, L004GuildScoreAttributionStore.MODE_GUILD_BOSS, seasonKey);
      ps.setInt(idx++, guildId);
      ps.setInt(idx, limit);
      try (ResultSet rs = ps.executeQuery()) {
        int rank = 1;
        while (rs.next()) {
          rows.add(new GuildMemberRankRow(
              rank++,
              rs.getInt(1),
              nonNull(rs.getString(2)),
              rs.getLong(3),
              rs.getInt(4),
              rs.getLong(5)));
        }
      }
    }
    return List.copyOf(rows);
  }

  private static int findCharacterGuildId(Connection conn, int characterId) throws SQLException {
    String sql = "SELECT guild_id FROM guild_member WHERE character_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static GuildRankRow readGuildRankRow(ResultSet rs, int rank) throws SQLException {
    return new GuildRankRow(
        rank,
        rs.getInt(1),
        nonNull(rs.getString(2)),
        rs.getInt(3),
        nonNull(rs.getString(4)),
        rs.getLong(5),
        rs.getLong(6),
        rs.getInt(7));
  }

  private static String nonNull(String value) {
    return value == null ? "" : value;
  }
}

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

  /** 分页公会榜只读查询：结合账本固化归属与 L004PageGuard SQL LIMIT/OFFSET 防 DoS 下推。 */
  public static List<GuildRankRow> queryGuildLeaderboardPage(
      P12WaveStateDao dao, String mode, String seasonKey, L004PageRequest request) {
    if (dao == null) {
      return List.of();
    }
    String safeMode = L004GuildScoreAttributionStore.normalizeMode(mode);
    String safeSeason = L004GuildScoreAttributionStore.normalizeSeason(seasonKey);
    try (Connection conn = dao.database().open()) {
      if (!L004GuildScoreAttributionStore.hasTable(conn, "game_guild")) {
        return List.of();
      }
      long totalCount = countGuilds(conn);
      if (totalCount <= 0L) {
        return List.of();
      }
      PageWindow window = L004PageGuard.resolve(request, totalCount);
      return executeGuildLeaderboardPage(conn, safeMode, safeSeason, window);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query paginated L004 guild leaderboard", failure);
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

  private static List<GuildRankRow> executeGuildLeaderboard(
      Connection conn, String mode, String seasonKey, int limit) throws SQLException {
    ScoreSourcePlan plan = L004GuildScoreAttributionStore.buildReadOnlyScoreSource(conn);
    String baseSql = buildGuildBaseSql(conn, plan);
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

  private static List<GuildRankRow> executeGuildLeaderboardPage(
      Connection conn, String mode, String seasonKey, PageWindow window) throws SQLException {
    ScoreSourcePlan plan = L004GuildScoreAttributionStore.buildReadOnlyScoreSource(conn);
    String baseSql = buildGuildBaseSql(conn, plan);
    String sql = baseSql + " ORDER BY total_score DESC, first_achieved_at ASC, g.id ASC LIMIT ? OFFSET ?";
    List<GuildRankRow> rows = new ArrayList<>(window.pageSize());
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      int idx = 1;
      if (plan.hasAnySource()) {
        idx = L004GuildScoreAttributionStore.bindScoreSourceParams(ps, idx, plan, mode, seasonKey);
      }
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

  private static long countGuilds(Connection conn) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM game_guild");
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static GuildRankRow executeSelfGuildRank(
      Connection conn, int guildId, String mode, String seasonKey) throws SQLException {
    ScoreSourcePlan plan = L004GuildScoreAttributionStore.buildReadOnlyScoreSource(conn);
    String baseSql = buildGuildBaseSql(conn, plan);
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
    boolean hasChars = L004GuildScoreAttributionStore.hasTable(conn, "game_character")
        && L004GuildScoreAttributionStore.hasColumn(conn, "game_character", "delete_at");
    boolean hasAccounts = hasChars
        && L004GuildScoreAttributionStore.hasTable(conn, "account")
        && L004GuildScoreAttributionStore.hasColumn(conn, "account", "banned");
    boolean hasCharTable = L004GuildScoreAttributionStore.hasTable(conn, "game_character");
    String activeJoin = buildActiveCharacterFilterJoin("src", hasChars, hasAccounts);
    String nameExpr = resolveMemberNameExpr(hasChars, hasCharTable);
    String sql =
        "SELECT src.character_id, " + nameExpr + " AS character_name, "
            + "SUM(src.score) AS score, MAX(src.stage_cleared) AS stage_cleared, "
            + "MAX(src.achieved_at) AS achieved_at "
            + "FROM (" + plan.sql() + ") src"
            + activeJoin
            + " WHERE src.guild_id = ?"
            + buildActiveCharacterWhereClause(hasChars, hasAccounts)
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

  private static String buildGuildBaseSql(Connection conn, ScoreSourcePlan plan) throws SQLException {
    boolean hasMembers = L004GuildScoreAttributionStore.hasTable(conn, "guild_member");
    boolean hasChars = L004GuildScoreAttributionStore.hasTable(conn, "game_character")
        && L004GuildScoreAttributionStore.hasColumn(conn, "game_character", "delete_at");
    boolean hasAccounts = hasChars
        && L004GuildScoreAttributionStore.hasTable(conn, "account")
        && L004GuildScoreAttributionStore.hasColumn(conn, "account", "banned");
    String scoreJoin = "";
    String scoreCol = "0";
    String achievedCol = "0";
    if (plan.hasAnySource()) {
      String activeJoin = buildActiveCharacterFilterJoin("src", hasChars, hasAccounts);
      String activeWhere = buildActiveCharacterWhereClause(hasChars, hasAccounts);
      String wherePart = activeWhere.isEmpty() ? "" : " WHERE 1=1" + activeWhere;
      scoreJoin =
          " LEFT JOIN ("
              + "SELECT src.guild_id, SUM(src.score) AS total_score, "
              + "MAX(src.achieved_at) AS first_achieved_at "
              + "FROM (" + plan.sql() + ") src"
              + activeJoin
              + wherePart
              + " GROUP BY src.guild_id"
              + ") s ON s.guild_id = g.id";
      scoreCol = "COALESCE(s.total_score, 0)";
      achievedCol = "COALESCE(s.first_achieved_at, 0)";
    }
    String countJoin = hasMembers
        ? " LEFT JOIN (SELECT guild_id, COUNT(*) AS member_cnt FROM guild_member GROUP BY guild_id) m "
            + "ON m.guild_id = g.id"
        : "";
    String countCol = hasMembers ? "COALESCE(m.member_cnt, 0)" : "0";
    return "SELECT g.id, g.guild_id, g.level, COALESCE(g.notice_writer, '') AS notice_writer, "
        + scoreCol + " AS total_score, "
        + achievedCol + " AS first_achieved_at, "
        + countCol + " AS member_cnt "
        + "FROM game_guild g" + scoreJoin + countJoin;
  }

  private static String buildActiveCharacterFilterJoin(
      String sourceAlias, boolean hasChars, boolean hasAccounts) {
    if (!hasChars) {
      return "";
    }
    StringBuilder join = new StringBuilder(
        " INNER JOIN game_character ch ON ch.id = " + sourceAlias + ".character_id");
    if (hasAccounts) {
      join.append(" INNER JOIN account acc ON acc.id = ch.account_id");
    }
    return join.toString();
  }

  private static String buildActiveCharacterWhereClause(boolean hasChars, boolean hasAccounts) {
    if (!hasChars) {
      return "";
    }
    if (hasAccounts) {
      return " AND ch.delete_at IS NULL AND acc.banned = 0";
    }
    return " AND ch.delete_at IS NULL";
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

  private static String resolveMemberNameExpr(boolean hasChars, boolean hasCharTable) {
    if (hasChars) {
      return "COALESCE(ch.name, '')";
    }
    if (hasCharTable) {
      return "(SELECT COALESCE(ch2.name, '') FROM game_character ch2"
          + " WHERE ch2.id = src.character_id LIMIT 1)";
    }
    return "''";
  }

  private static String nonNull(String value) {
    return value == null ? "" : value;
  }
}

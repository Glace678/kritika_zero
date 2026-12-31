// 【模块职责】为 L004GuildRankQueryService 提供归属账本只读 SQL 片段拼接与当前页公会战积分批量查询。
// 【上游入口与下游输出】仅由 L004GuildRankQueryService 调用，消费 L004GuildScoreAttributionStore 只读计划并强制封禁/删角过滤。
// 【线程模型与不变量】无状态只读工具类；战积分 IN 列表严格受 MAX_PAGE_SIZE+1(51) 上界约束，杜绝全服堆加载。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更封禁过滤或战积分查询后运行 L004PaginationAndIsolationTest 核验边界与隔离性。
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
import org.jfzr.expansion.l004.L004GuildRankQueryService.GuildRankRow;
import org.jfzr.expansion.l004.L004GuildScoreAttributionStore.ScoreSourcePlan;

final class L004GuildRankSqlHelper {
  private static final int MAX_WAR_POINT_BATCH = L004PageGuard.MAX_PAGE_SIZE + 1;

  private L004GuildRankSqlHelper() {}

  static String buildGuildBaseSql(Connection conn, ScoreSourcePlan plan) throws SQLException {
    boolean hasMembers = L004GuildScoreAttributionStore.hasTable(conn, "guild_member");
    boolean hasChars = L004GuildScoreAttributionStore.hasTable(conn, "game_character");
    boolean hasAccounts = L004GuildScoreAttributionStore.hasTable(conn, "account");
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

  static String buildActiveCharacterFilterJoin(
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

  static String buildActiveCharacterWhereClause(boolean hasChars, boolean hasAccounts) {
    if (!hasChars) {
      return "";
    }
    if (hasAccounts) {
      return " AND ch.delete_at IS NULL AND acc.banned = 0";
    }
    return " AND ch.delete_at IS NULL";
  }

  static Map<Integer, Long> queryScopedGuildWarPoints(
      Connection conn, String seasonKey, Collection<Integer> guildIds) throws SQLException {
    List<Integer> boundedIds = normalizeGuildIds(guildIds);
    if (boundedIds.isEmpty()) {
      return Map.of();
    }
    ScoreSourcePlan plan = L004GuildScoreAttributionStore.buildReadOnlyScoreSource(conn);
    if (!plan.hasAnySource()) {
      return Map.of();
    }
    boolean hasChars = L004GuildScoreAttributionStore.hasTable(conn, "game_character");
    boolean hasAccounts = L004GuildScoreAttributionStore.hasTable(conn, "account");
    String sql = "SELECT src.guild_id, COALESCE(SUM(src.score), 0) "
        + "FROM (" + plan.sql() + ") src"
        + buildActiveCharacterFilterJoin("src", hasChars, hasAccounts)
        + " WHERE src.guild_id IN (" + repeatPlaceholders(boundedIds.size()) + ")"
        + buildActiveCharacterWhereClause(hasChars, hasAccounts)
        + " GROUP BY src.guild_id";
    Map<Integer, Long> points = new HashMap<>(boundedIds.size() * 2);
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      int idx = L004GuildScoreAttributionStore.bindScoreSourceParams(
          ps, 1, plan, L004GuildScoreAttributionStore.MODE_GUILD_WAR_POINT, seasonKey);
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

  static Set<Integer> collectScopedGuildIds(
      List<GuildRankRow> pageGuilds, GuildRankRow selfGuild) {
    Set<Integer> ids = new LinkedHashSet<>(pageGuilds.size() + 1);
    for (GuildRankRow entry : pageGuilds) {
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
    if (guildIds == null || guildIds.isEmpty()) {
      return List.of();
    }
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
}

// 【模块职责】构建 L005 远征有界排行榜、百名外单公会统计与名次计数的只读 SQL 语句。
// 【上游入口与下游输出】供 L005BoundedExpeditionRankQuery 调用，输出带 week_key、state='CLEARED'、novice=0 与完整 GROUP BY 的 SQL。
// 【线程模型与不变量】纯无状态字符串构建器；严格只读零 DDL，所有聚合与排序规则在 Top 100 与百名外查询间保持完全一致。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整排序或过滤条件时同步保持三个 SQL 构造一致，并运行 L005ExpeditionAntiFarmTest。
package org.jfzr.expansion.l005;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.expansion.l005.L005BoundedExpeditionRankQuery.GuildRankRow;

final class L005ExpeditionRankSql {
  private L005ExpeditionRankSql() {}

  static String buildBoundedRankSql(
      boolean hasCharName, boolean filterStage, boolean hasNovice, boolean hasLevel) {
    String levelExpr = hasLevel ? "COALESCE(g.level, 0)" : "0";
    String groupByLevel = hasLevel ? ", g.level" : "";
    String masterNameExpr = hasCharName ? "COALESCE(ch.name, '')" : "''";
    String joinChar = hasCharName
        ? "LEFT JOIN game_character ch ON ch.id = g.master_character_id " : "";
    String groupByChar = hasCharName ? ", ch.name" : "";
    String noviceClause = hasNovice ? "AND g.novice = 0 " : "";
    String stageClauseM = filterStage ? "AND r2.stage_hash = ? " : "";
    String stageClauseR = filterStage ? "AND r.stage_hash = ? " : "";
    return "SELECT "
        + "g.id AS guild_id, "
        + "g.guild_id AS guild_name, "
        + levelExpr + " AS guild_level, "
        + "COALESCE(g.master_character_id, 0) AS master_oid, "
        + masterNameExpr + " AS master_name, "
        + "COALESCE(m.join_members, 0) AS join_members, "
        + "COALESCE(m.total_points, 0) AS total_points, "
        + "COALESCE(SUM(r.clear_time_sec), 0) AS total_clear_sec, "
        + "MAX(CASE WHEN r.completed_at > 0 THEN r.completed_at ELSE r.started_at END) AS latest_ts "
        + "FROM guild_expedition_run r "
        + "INNER JOIN game_guild g ON g.id = r.guild_id "
        + "LEFT JOIN ("
        + "  SELECT r2.guild_id, "
        + "    COUNT(DISTINCT CASE WHEN c2.clear_points > 0 THEN c2.character_id END) AS join_members, "
        + "    COALESCE(SUM(c2.clear_points), 0) AS total_points "
        + "  FROM guild_expedition_run r2 "
        + "  INNER JOIN guild_expedition_contrib c2 ON c2.run_id = r2.run_id "
        + "  WHERE r2.settled = 1 AND r2.week_key = ? AND r2.state = 'CLEARED' " + stageClauseM
        + "  GROUP BY r2.guild_id"
        + ") m ON m.guild_id = r.guild_id "
        + joinChar
        + "WHERE r.settled = 1 AND r.week_key = ? AND r.state = 'CLEARED' "
        + noviceClause + stageClauseR
        + "GROUP BY g.id, g.guild_id" + groupByLevel + ", g.master_character_id"
        + groupByChar + ", m.join_members, m.total_points "
        + "HAVING COALESCE(m.total_points, 0) > 0 "
        + "ORDER BY total_points DESC, "
        + "CASE WHEN total_clear_sec > 0 THEN total_clear_sec ELSE 2147483647 END ASC, "
        + "g.id ASC "
        + "LIMIT ?";
  }

  static String buildSingleGuildRankSql(
      boolean hasCharName, boolean hasNovice, boolean hasLevel) {
    String levelExpr = hasLevel ? "COALESCE(g.level, 0)" : "0";
    String groupByLevel = hasLevel ? ", g.level" : "";
    String masterNameExpr = hasCharName ? "COALESCE(ch.name, '')" : "''";
    String joinChar = hasCharName
        ? "LEFT JOIN game_character ch ON ch.id = g.master_character_id " : "";
    String groupByChar = hasCharName ? ", ch.name" : "";
    String noviceClause = hasNovice ? "AND g.novice = 0 " : "";
    return "SELECT "
        + "g.id AS guild_id, "
        + "g.guild_id AS guild_name, "
        + levelExpr + " AS guild_level, "
        + "COALESCE(g.master_character_id, 0) AS master_oid, "
        + masterNameExpr + " AS master_name, "
        + "COALESCE(m.join_members, 0) AS join_members, "
        + "COALESCE(m.total_points, 0) AS total_points, "
        + "COALESCE(SUM(r.clear_time_sec), 0) AS total_clear_sec, "
        + "MAX(CASE WHEN r.completed_at > 0 THEN r.completed_at ELSE r.started_at END) AS latest_ts "
        + "FROM guild_expedition_run r "
        + "INNER JOIN game_guild g ON g.id = r.guild_id "
        + "LEFT JOIN ("
        + "  SELECT r2.guild_id, "
        + "    COUNT(DISTINCT CASE WHEN c2.clear_points > 0 THEN c2.character_id END) AS join_members, "
        + "    COALESCE(SUM(c2.clear_points), 0) AS total_points "
        + "  FROM guild_expedition_run r2 "
        + "  INNER JOIN guild_expedition_contrib c2 ON c2.run_id = r2.run_id "
        + "  WHERE r2.guild_id = ? AND r2.settled = 1 AND r2.week_key = ? AND r2.state = 'CLEARED' "
        + "  GROUP BY r2.guild_id"
        + ") m ON m.guild_id = r.guild_id "
        + joinChar
        + "WHERE r.guild_id = ? AND r.settled = 1 AND r.week_key = ? AND r.state = 'CLEARED' "
        + noviceClause
        + "GROUP BY g.id, g.guild_id" + groupByLevel + ", g.master_character_id"
        + groupByChar + ", m.join_members, m.total_points "
        + "HAVING COALESCE(m.total_points, 0) > 0 "
        + "LIMIT 1";
  }

  static String buildAheadGuildCountSql(boolean hasNovice) {
    String noviceClause = hasNovice ? "AND g.novice = 0 " : "";
    String effSecExpr =
        "CASE WHEN COALESCE(SUM(r.clear_time_sec), 0) > 0 "
            + "THEN COALESCE(SUM(r.clear_time_sec), 0) ELSE 2147483647 END";
    return "SELECT COUNT(*) FROM ("
        + "  SELECT g.id "
        + "  FROM guild_expedition_run r "
        + "  INNER JOIN game_guild g ON g.id = r.guild_id "
        + "  LEFT JOIN ("
        + "    SELECT r2.guild_id, COALESCE(SUM(c2.clear_points), 0) AS total_points "
        + "    FROM guild_expedition_run r2 "
        + "    INNER JOIN guild_expedition_contrib c2 ON c2.run_id = r2.run_id "
        + "    WHERE r2.settled = 1 AND r2.week_key = ? AND r2.state = 'CLEARED' "
        + "    GROUP BY r2.guild_id"
        + "  ) m ON m.guild_id = r.guild_id "
        + "  WHERE r.settled = 1 AND r.week_key = ? AND r.state = 'CLEARED' " + noviceClause
        + "  GROUP BY g.id, m.total_points "
        + "  HAVING COALESCE(m.total_points, 0) > ? "
        + "    OR (COALESCE(m.total_points, 0) = ? AND ("
        + "      (" + effSecExpr + ") < ? "
        + "      OR ((" + effSecExpr + ") = ? AND g.id < ?)"
        + "    ))"
        + ") ahead";
  }

  static String buildTopRankSql(
      boolean hasWeekKey, boolean hasGuild, boolean hasLevel, boolean hasNovice,
      boolean hasMaster, boolean hasCharName, boolean hasCharDeleteAt) {
    String guildNameExpr = hasGuild ? "COALESCE(g.guild_id, agg.guild_name)" : "agg.guild_name";
    String guildLevelExpr = hasLevel ? "COALESCE(g.level, 0)" : "0";
    String masterOidExpr = hasMaster ? "COALESCE(g.master_character_id, 0)" : "0";
    String masterNameExpr = hasCharName ? "COALESCE(ch.name, '')" : "''";
    // INNER JOIN game_guild 自动排除已解散公会的历史远征残留行。
    String joinGuild = hasGuild ? "INNER JOIN game_guild g ON g.id = agg.guild_id " : "";
    String charDeleteCond = hasCharDeleteAt
        ? " AND (ch.delete_at IS NULL OR trim(ch.delete_at) = '')" : "";
    String joinChar = hasCharName
        ? "LEFT JOIN game_character ch ON ch.id = g.master_character_id" + charDeleteCond + " "
        : "";
    String whereActive = hasNovice ? "WHERE g.novice = 0 " : "";
    String andWeekM = hasWeekKey ? "AND r2.week_key = ? " : "";
    String andWeekR = hasWeekKey ? "AND r.week_key = ? " : "";
    return "SELECT agg.guild_id, " + guildNameExpr + ", " + guildLevelExpr + ", "
        + masterOidExpr + ", " + masterNameExpr + ", "
        + "agg.join_members, agg.total_points, agg.total_clear_sec, agg.latest_ts "
        + "FROM ("
        + "  SELECT r.guild_id, MAX(r.guild_name) AS guild_name, "
        + "    COALESCE(m.join_members, 0) AS join_members, "
        + "    COALESCE(m.total_points, 0) AS total_points, "
        + "    COALESCE(SUM(r.clear_time_sec), 0) AS total_clear_sec, "
        + "    MAX(CASE WHEN r.completed_at > 0 THEN r.completed_at ELSE r.started_at END) AS latest_ts "
        + "  FROM guild_expedition_run r "
        + "  LEFT JOIN ("
        + "    SELECT r2.guild_id, "
        + "      COUNT(DISTINCT c2.character_id) AS join_members, "
        + "      COALESCE(SUM(c2.clear_points), 0) AS total_points "
        + "    FROM guild_expedition_run r2 "
        + "    INNER JOIN guild_expedition_contrib c2 ON c2.run_id = r2.run_id "
        + "    WHERE r2.settled = 1 AND r2.state = 'CLEARED' " + andWeekM
        + "    GROUP BY r2.guild_id"
        + "  ) m ON m.guild_id = r.guild_id "
        + "  WHERE r.settled = 1 AND r.state = 'CLEARED' " + andWeekR
        + "  GROUP BY r.guild_id, m.join_members, m.total_points"
        + ") agg "
        + joinGuild + joinChar + whereActive
        + "ORDER BY agg.total_points DESC, "
        + "CASE WHEN agg.total_clear_sec > 0 THEN agg.total_clear_sec ELSE 2147483647 END ASC, "
        + "agg.guild_id ASC "
        + "LIMIT ?";
  }

  static GuildRankRow querySingleGuildRank(
      Connection conn, int guildId, String safeWeek) throws SQLException {
    boolean hasCharName = L005BoundedExpeditionRankQuery.hasTable(conn, "game_character")
        && L005BoundedExpeditionRankQuery.hasColumn(conn, "game_character", "name");
    boolean hasNovice = L005BoundedExpeditionRankQuery.hasColumn(conn, "game_guild", "novice");
    boolean hasLevel = L005BoundedExpeditionRankQuery.hasColumn(conn, "game_guild", "level");
    String statsSql = buildSingleGuildRankSql(hasCharName, hasNovice, hasLevel);
    GuildRankRow unranked = null;
    try (PreparedStatement ps = conn.prepareStatement(statsSql)) {
      ps.setInt(1, guildId);
      ps.setString(2, safeWeek);
      ps.setInt(3, guildId);
      ps.setString(4, safeWeek);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          unranked = L005BoundedExpeditionRankQuery.mapRankRow(0L, rs);
        }
      }
    }
    if (unranked == null) {
      return null;
    }
    long ahead = countGuildsAhead(conn, safeWeek, hasNovice, unranked);
    return new GuildRankRow(
        ahead + 1L,
        unranked.oidGuild(),
        unranked.guildId(),
        unranked.guildLevel(),
        unranked.masterOid(),
        unranked.masterPlayerId(),
        unranked.joinMemberCount(),
        unranked.clearPoint(),
        unranked.clearTimeSec(),
        unranked.updatedAtMs());
  }

  private static long countGuildsAhead(
      Connection conn, String safeWeek, boolean hasNovice, GuildRankRow target)
      throws SQLException {
    long effSec = target.clearTimeSec() > 0L ? target.clearTimeSec() : 2147483647L;
    String sql = buildAheadGuildCountSql(hasNovice);
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, safeWeek);
      ps.setString(2, safeWeek);
      ps.setLong(3, target.clearPoint());
      ps.setLong(4, target.clearPoint());
      ps.setLong(5, effSec);
      ps.setLong(6, effSec);
      ps.setLong(7, target.oidGuild());
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }
}

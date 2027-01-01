// 【模块职责】查询当前世界 Boss 场次及玩家、公会贡献。
// 【上游入口与下游输出】世界 Boss 普通排行榜使用同一连接生成行。
// 【线程模型与不变量】保持有效窗口、同分排序及空记录条件。
// 【安全修改指南（供人类与轻量 AI 阅读）】核对活跃、已结束场次及零贡献者。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.expansion.l004.L004WorldBossRankQuery.WbGuildRankRow;
import org.jfzr.expansion.l004.L004WorldBossRankQuery.WbIndivRankRow;

final class BossRankStore {
  private BossRankStore() {}

  record WbInstanceRow(
      long instanceId, int bossIndex, int bossLevel, long maxHp, long currentHp, String status,
      long windowEndEpoch, String finishPlayerName, int finishClassType, long killedAtEpoch) {
    boolean claimableAt(Instant now) {
      if ("KILLED".equals(status) || "EXPIRED".equals(status)) {
        return true;
      }
      return "ACTIVE".equals(status) && now.getEpochSecond() >= windowEndEpoch;
    }
  }

  static WbInstanceRow queryLatestWbInstance(Connection conn, Instant now)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "wb_instances")
        || !PvpMatchService.hasTable(conn, "wb_damage_log")) {
      return null;
    }
    long nowSec = now.getEpochSecond();
    String sql = "SELECT instance_id, boss_index, boss_level, max_hp, current_hp, status, "
        + "window_end, finish_player_name, finish_class_type, killed_at FROM wb_instances "
        + "ORDER BY CASE "
        + "WHEN status='ACTIVE' AND window_start <= ? AND window_end > ? THEN 0 "
        + "WHEN status='ACTIVE' AND window_end > ? THEN 1 ELSE 2 END, "
        + "instance_id DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, nowSec);
      ps.setLong(2, nowSec);
      ps.setLong(3, nowSec);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        String finisher = rs.getString(8);
        return new WbInstanceRow(
            rs.getLong(1), rs.getInt(2), rs.getInt(3), rs.getLong(4), rs.getLong(5),
            rs.getString(6), rs.getLong(7), finisher == null ? "" : finisher,
            rs.getInt(9), rs.getLong(10));
      }
    }
  }

  static List<WbIndivRankRow> queryWbIndividualPage(
      Connection conn, long instanceId, int limit, long offset) throws SQLException {
    if (limit <= 0 || offset < 0L) {
      return List.of();
    }
    String sql = "SELECT character_id, player_name, guild_id, class_type, total_damage "
        + "FROM wb_damage_log WHERE instance_id=? AND total_damage>0 "
        + "ORDER BY total_damage DESC, updated_at ASC, character_id ASC LIMIT ? OFFSET ?";
    List<WbIndivRankRow> out = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      ps.setInt(2, limit);
      ps.setLong(3, offset);
      try (ResultSet rs = ps.executeQuery()) {
        int rank = (int) offset + 1;
        while (rs.next()) {
          String name = rs.getString(2);
          out.add(new WbIndivRankRow(rank++, rs.getLong(1), name == null ? "" : name,
              rs.getLong(3), rs.getInt(4), rs.getLong(5)));
        }
      }
    }
    return List.copyOf(out);
  }

  static List<WbGuildRankRow> queryWbGuildRanks(Connection conn, long instanceId)
      throws SQLException {
    boolean hasMembers = PvpMatchService.hasTable(conn, "guild_member");
    boolean hasGuilds = PvpMatchService.hasTable(conn, "game_guild");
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
        + "ORDER BY total_damage DESC, MIN(d.updated_at) ASC, gid ASC";
    List<WbGuildRankRow> out = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      try (ResultSet rs = ps.executeQuery()) {
        int rank = 1;
        while (rs.next()) {
          String name = rs.getString(2);
          out.add(new WbGuildRankRow(rank++, rs.getLong(1), name == null ? "" : name,
              rs.getInt(3), rs.getLong(4), rs.getInt(5)));
        }
      }
    }
    return List.copyOf(out);
  }
}

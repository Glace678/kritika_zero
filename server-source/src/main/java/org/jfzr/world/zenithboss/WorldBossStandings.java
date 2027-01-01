// 【职责】按同一 SQLite 数据源计算玩家与公会排行及已领取状态。
// 【上下游】公开查询从 WorldBossService 进入，结算和查询共享同一行排序。
// 【不变量】只读查询不建表、不写入，平手继续沿用时间及角色次序。
// 【修改指南】改总数、份额或分页先对照真实协议及隔离库持久化回归。
package org.jfzr.world.zenithboss;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import org.jfzr.world.zenithboss.WorldBossService.DamageEntry;
import org.jfzr.world.zenithboss.WorldBossService.GuildDamageEntry;
import org.jfzr.world.zenithboss.WorldBossService.PageResult;

final class WorldBossStandings {
  private WorldBossStandings() {}

  static List<DamageEntry> leaderboard(Connection conn, long instanceId, int limit)
      throws SQLException {
    if (!WorldBossService.hasSchema(conn) || limit <= 0) {
      return List.of();
    }
    // The displayed rows and all contributors must be from the same SQLite snapshot.
    String sql =
        "SELECT character_id,player_name,guild_id,class_type,total_damage,hit_count,"
            + " SUM(total_damage) OVER () AS all_damage FROM wb_damage_log WHERE instance_id=?"
            + " ORDER BY total_damage DESC, updated_at ASC, character_id ASC LIMIT ?";
    List<DamageEntry> out = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      ps.setInt(2, limit);
      try (ResultSet rs = ps.executeQuery()) {
        int rank = 1;
        while (rs.next()) {
          long dmg = rs.getLong(5);
          long total = rs.getLong("all_damage");
          double pct = total > 0L ? (dmg * 100.0) / total : 0.0;
          out.add(new DamageEntry(rank++, rs.getLong(1), rs.getString(2), rs.getLong(3),
              rs.getInt(4), dmg, rs.getInt(6), pct));
        }
      }
    }
    return List.copyOf(out);
  }

  static PageResult<DamageEntry> leaderboardPage(
      Connection conn, long instanceId, int pageIndex, int pageSize) throws SQLException {
    int safePage = Math.max(1, pageIndex);
    int safeSize = Math.max(1, Math.min(100, pageSize));
    if (!WorldBossService.hasSchema(conn)) {
      return new PageResult<>(List.of(), safePage, safeSize, 0, 0L);
    }
    long offset = (safePage - 1L) * safeSize;
    String sql =
        "WITH base AS ("
            + " SELECT character_id,player_name,guild_id,class_type,total_damage,hit_count,"
            + " ROW_NUMBER() OVER (ORDER BY total_damage DESC, updated_at ASC, character_id ASC) AS rn"
            + " FROM wb_damage_log WHERE instance_id=?"
            + "), summary AS ("
            + " SELECT COUNT(*) AS total_rows, COALESCE(SUM(total_damage), 0) AS all_damage FROM base"
            + ") SELECT s.total_rows, s.all_damage, b.rn,"
            + " b.character_id, b.player_name, b.guild_id, b.class_type, b.total_damage, b.hit_count"
            + " FROM summary s LEFT JOIN base b ON b.rn > ? AND b.rn <= ? ORDER BY b.rn ASC";
    List<DamageEntry> out = new ArrayList<>();
    long totalCount = 0L;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      ps.setLong(2, offset);
      ps.setLong(3, offset + safeSize);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          totalCount = rs.getLong(1);
          if (rs.getObject(3) == null) {
            continue;
          }
          long allDamage = rs.getLong(2);
          long dmg = rs.getLong(8);
          double pct = allDamage > 0L ? (dmg * 100.0) / allDamage : 0.0;
          int rank = (int) Math.min(Integer.MAX_VALUE, offset + out.size() + 1L);
          out.add(new DamageEntry(rank, rs.getLong(4), rs.getString(5), rs.getLong(6),
              rs.getInt(7), dmg, rs.getInt(9), pct));
        }
      }
    }
    return new PageResult<>(out, safePage, safeSize, computePageCount(totalCount, safeSize), totalCount);
  }

  static PageResult<GuildDamageEntry> guildLeaderboardPage(
      Connection conn, long instanceId, int pageIndex, int pageSize) throws SQLException {
    int safePage = Math.max(1, pageIndex);
    int safeSize = Math.max(1, Math.min(100, pageSize));
    if (!WorldBossService.hasSchema(conn)) {
      return new PageResult<>(List.of(), safePage, safeSize, 0, 0L);
    }
    long offset = (safePage - 1L) * safeSize;
    String sql =
        "WITH agg AS ("
            + " SELECT guild_id, SUM(total_damage) AS guild_damage, COUNT(*) AS member_count,"
            + " MAX(updated_at) AS last_updated_at FROM wb_damage_log"
            + " WHERE instance_id=? AND guild_id IS NOT NULL AND guild_id != '' AND guild_id > 0"
            + " AND total_damage > 0 GROUP BY guild_id"
            + "), ranked AS ("
            + " SELECT guild_id, guild_damage, member_count,"
            + " ROW_NUMBER() OVER (ORDER BY guild_damage DESC, last_updated_at ASC, guild_id ASC) AS rn"
            + " FROM agg"
            + "), summary AS ("
            + " SELECT COUNT(*) AS total_rows, COALESCE(SUM(guild_damage), 0) AS all_damage FROM agg"
            + ") SELECT s.total_rows, s.all_damage, r.rn, r.guild_id, r.guild_damage, r.member_count"
            + " FROM summary s LEFT JOIN ranked r ON r.rn > ? AND r.rn <= ? ORDER BY r.rn ASC";
    List<GuildDamageEntry> out = new ArrayList<>();
    long totalCount = 0L;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      ps.setLong(2, offset);
      ps.setLong(3, offset + safeSize);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          totalCount = rs.getLong(1);
          if (rs.getObject(3) == null) {
            continue;
          }
          long allDamage = rs.getLong(2);
          long dmg = rs.getLong(5);
          double pct = allDamage > 0L ? (dmg * 100.0) / allDamage : 0.0;
          int rank = (int) Math.min(Integer.MAX_VALUE, offset + out.size() + 1L);
          out.add(new GuildDamageEntry(rank, rs.getLong(4), dmg, rs.getInt(6), pct));
        }
      }
    }
    return new PageResult<>(out, safePage, safeSize, computePageCount(totalCount, safeSize), totalCount);
  }

  private static int computePageCount(long totalCount, int pageSize) {
    if (totalCount <= 0L) {
      return 0;
    }
    long pages = (totalCount + pageSize - 1L) / pageSize;
    return pages > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) pages;
  }

  static long totalDamage(Connection conn, long instanceId) throws SQLException {
    String sql = "SELECT coalesce(sum(total_damage),0) FROM wb_damage_log WHERE instance_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  static long playerDamage(Connection conn, long instanceId, long characterId) throws SQLException {
    if (!WorldBossService.hasSchema(conn) || characterId <= 0L) {
      return 0L;
    }
    String sql = "SELECT total_damage FROM wb_damage_log WHERE instance_id=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      ps.setLong(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  static long playerGuildId(Connection conn, long instanceId, long characterId)
      throws SQLException {
    if (!WorldBossService.hasSchema(conn) || characterId <= 0L) {
      return 0L;
    }
    String sql = "SELECT guild_id FROM wb_damage_log WHERE instance_id=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      ps.setLong(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  static boolean hasClaimed(Connection conn, long instanceId, long characterId) throws SQLException {
    if (!WorldBossService.hasSchema(conn) || characterId <= 0L) {
      return false;
    }
    String sql = "SELECT count(*) FROM wb_reward_claims WHERE instance_id=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      ps.setLong(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getInt(1) == 1;
      }
    }
  }

  static long contributorCount(Connection conn, long instanceId) throws SQLException {
    if (!WorldBossService.hasSchema(conn)) {
      return 0L;
    }
    String sql = "SELECT count(*) FROM wb_damage_log WHERE instance_id=? AND total_damage>0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  static long guildCount(Connection conn, long instanceId) throws SQLException {
    if (!WorldBossService.hasSchema(conn)) {
      return 0L;
    }
    String sql =
        "SELECT count(DISTINCT guild_id) FROM wb_damage_log"
            + " WHERE instance_id=? AND guild_id IS NOT NULL AND guild_id != ''"
            + " AND guild_id>0 AND total_damage>0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  static List<GuildDamageEntry> guildLeaderboard(Connection conn, long instanceId, int limit)
      throws SQLException {
    if (!WorldBossService.hasSchema(conn) || limit <= 0) {
      return List.of();
    }
    String sql =
        "SELECT guild_id, SUM(total_damage) AS guild_dmg, COUNT(*) AS members"
            + " FROM wb_damage_log WHERE instance_id=? AND guild_id IS NOT NULL AND guild_id != ''"
            + " AND guild_id>0 AND total_damage>0"
            + " GROUP BY guild_id ORDER BY guild_dmg DESC, MAX(updated_at) ASC, guild_id ASC LIMIT ?";
    List<GuildDamageEntry> out = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      ps.setInt(2, limit);
      try (ResultSet rs = ps.executeQuery()) {
        int rank = 1;
        while (rs.next()) {
          out.add(new GuildDamageEntry(rank++, rs.getLong(1), rs.getLong(2), rs.getInt(3)));
        }
      }
    }
    return List.copyOf(out);
  }

  static GuildDamageEntry guildRankFor(Connection conn, long instanceId, long guildId)
      throws SQLException {
    if (!WorldBossService.hasSchema(conn) || guildId <= 0L) {
      return null;
    }
    for (GuildDamageEntry entry : guildLeaderboard(conn, instanceId, Integer.MAX_VALUE)) {
      if (entry.guildId() == guildId) {
        return entry;
      }
    }
    return null;
  }
}

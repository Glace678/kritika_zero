/* 【模块职责】提供 L017 世界 Boss 排行与刷新所需的只读 SQLite 查询辅助，严格保证空库零建表。
 * 【上游入口与下游输出】仅由 L017WorldBossProtocolRouter 调用；读取 wb_instances/wb_damage_log/game_guild 并输出排行条目。
 * 【线程模型与不变量】无状态纯只读查询；每次查询先检表存在性，绝不触发 CREATE TABLE 或写入。
 * 【安全修改指南（供人类与轻量 AI 阅读）】排序规则须与 WorldBossRewards.contributionRank 保持一致；改动后跑 L017ProtocolRoutingTest。
 */

package org.jfzr.expansion.l017;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jfzr.data.Database;
import org.jfzr.expansion.l017.L017WorldBossRankCodec.GuildRankEntry;
import org.jfzr.expansion.l017.L017WorldBossRankCodec.IndividualRankEntry;
import org.jfzr.world.zenithboss.WorldBossService;

final class L017WorldBossRankStore {
  private record GuildMeta(String name, int level) {}

  private L017WorldBossRankStore() {}

  static Optional<WorldBossService.BossInstance> findLatestReadOnly(Database db, Instant now)
      throws SQLException {
    try (Connection conn = db.open()) {
      return WorldBossService.latestInstance(conn, now);
    }
  }

  static boolean hasOverdueActiveReadOnly(Database db, long epochSec) throws SQLException {
    try (Connection conn = db.open()) {
      if (!hasTable(conn, "wb_instances")) {
        return false;
      }
      String sql = "SELECT 1 FROM wb_instances WHERE status='ACTIVE' AND window_end<=? LIMIT 1";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, epochSec);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next();
        }
      }
    }
  }

  static int queryIndividualRankReadOnly(Database db, long instanceId, long characterId)
      throws SQLException {
    if (characterId <= 0L) {
      return 0;
    }
    try (Connection conn = db.open()) {
      if (!hasTable(conn, "wb_damage_log")) {
        return 0;
      }
      String sql = "SELECT 1 + (SELECT COUNT(*) FROM wb_damage_log better"
          + " WHERE better.instance_id=mine.instance_id AND ("
          + "better.total_damage>mine.total_damage OR (better.total_damage=mine.total_damage"
          + " AND (better.updated_at<mine.updated_at OR (better.updated_at=mine.updated_at"
          + " AND better.character_id<mine.character_id)))))"
          + " FROM wb_damage_log mine WHERE mine.instance_id=? AND mine.character_id=?"
          + " AND mine.total_damage>0";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, instanceId);
        ps.setLong(2, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          if (!rs.next()) {
            return 0;
          }
          long rank = rs.getLong(1);
          return rank > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) rank;
        }
      }
    }
  }

  static List<IndividualRankEntry> toIndividualEntries(List<WorldBossService.DamageEntry> rows) {
    List<IndividualRankEntry> out = new ArrayList<>(rows.size());
    for (WorldBossService.DamageEntry row : rows) {
      out.add(new IndividualRankEntry(
          row.rank(), row.characterId(), row.playerName(),
          row.classType(), row.totalDamage(), row.guildId()));
    }
    return out;
  }

  static List<GuildRankEntry> toGuildEntries(
      Database db, List<WorldBossService.GuildDamageEntry> rows) throws SQLException {
    Map<Long, GuildMeta> metas = loadGuildMetasReadOnly(db, rows);
    List<GuildRankEntry> out = new ArrayList<>(rows.size());
    for (WorldBossService.GuildDamageEntry row : rows) {
      GuildMeta meta = metas.get(row.guildId());
      String name = meta == null ? "" : meta.name();
      int level = meta == null ? 0 : meta.level();
      out.add(new GuildRankEntry(
          row.rank(), row.guildId(), name, level, row.totalDamage(), row.memberCount()));
    }
    return out;
  }

  private static Map<Long, GuildMeta> loadGuildMetasReadOnly(
      Database db, List<WorldBossService.GuildDamageEntry> items) throws SQLException {
    Map<Long, GuildMeta> metas = new HashMap<>();
    if (items.isEmpty()) {
      return metas;
    }
    try (Connection conn = db.open()) {
      if (!hasTable(conn, "game_guild")) {
        return metas;
      }
      String sql = "SELECT COALESCE(guild_id, ''), COALESCE(level, 0) FROM game_guild WHERE id=?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        for (WorldBossService.GuildDamageEntry item : items) {
          ps.setLong(1, item.guildId());
          try (ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
              metas.put(item.guildId(), new GuildMeta(rs.getString(1), rs.getInt(2)));
            }
          }
        }
      }
    }
    return metas;
  }

  private static boolean hasTable(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }
}

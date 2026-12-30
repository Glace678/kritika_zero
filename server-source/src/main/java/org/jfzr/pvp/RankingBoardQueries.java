// 【模块职责】只读查询 VIP、世界领主、师徒、混沌塔、历史赛季与公会 Boss 成员排行数据。
// 【上游入口与下游输出】RankingPersistenceService 调用；仅查权威 SQLite 表，缺表返回空列表。
// 【线程模型与不变量】所有方法均只读并检查 sqlite_master；零写入、零假数据、不改外部模块表结构。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增榜单表查询后运行 RankAndPvpWireContainerRegression 核验。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.pvp.RankingPersistenceService.DpsRankEntry;

final class RankingBoardQueries {
  private static final int MAX_LIMIT = 100;

  record VipRankRow(int rank, int characterId, String playerName, long useCashAmount) {}

  record WorldBossIndivRow(int rank, int characterId, String playerName, int classType, long damage) {}

  record WorldBossGuildRow(int rank, int guildId, String guildName, long damage) {}

  record MentorRankRow(int rank, int characterId, String playerName, long points) {}

  private RankingBoardQueries() {}

  static List<DpsRankEntry> pastDpsLeaderboard(
      P12WaveStateDao dao, String stageGroupId, int limit) {
    if (dao == null || limit <= 0) {
      return List.of();
    }
    String stage = stageGroupId == null || stageGroupId.isBlank() ? "GLOBAL" : stageGroupId;
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "rank_dps_record")) {
        return List.of();
      }
      List<DpsRankEntry> past = queryDpsRows(conn, stage, false, Math.min(MAX_LIMIT, limit));
      if (!past.isEmpty()) {
        return past;
      }
      return queryDpsRows(conn, stage, true, Math.min(MAX_LIMIT, limit));
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query past DPS leaderboard", failure);
    }
  }

  static List<DpsRankEntry> stageOrGlobalDps(
      P12WaveStateDao dao, String preferredStage, int limit) {
    List<DpsRankEntry> specific = RankingPersistenceService.dpsLeaderboard(dao, preferredStage, limit);
    if (!specific.isEmpty() || "GLOBAL".equals(preferredStage)) {
      return specific;
    }
    return RankingPersistenceService.dpsLeaderboard(dao, "GLOBAL", limit);
  }

  private static List<DpsRankEntry> queryDpsRows(
      Connection conn, String stage, boolean currentSeason, int limit) throws SQLException {
    String seasonFilter = currentSeason ? "season_key='CURRENT'" : "season_key<>'CURRENT'";
    String sql = "SELECT character_id,player_name,class_type,level,stage_group_id,guild_name,"
        + "dps,clear_time_ms,is_overcome FROM rank_dps_record "
        + "WHERE stage_group_id=? AND " + seasonFilter + " "
        + "ORDER BY dps DESC, CASE WHEN clear_time_ms>0 THEN clear_time_ms ELSE 999999999 END ASC, "
        + "character_id ASC LIMIT ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, stage);
      ps.setInt(2, limit);
      return OrderedResults.read(ps, (row, rank) -> new DpsRankEntry(rank,
          row.getInt(1), row.getString(2), row.getInt(3), row.getInt(4), row.getString(5),
          row.getString(6), row.getLong(7), row.getLong(8), row.getInt(9) != 0));
    }
  }

  static List<VipRankRow> vipLeaderboard(P12WaveStateDao dao, int limit) {
    if (dao == null || limit <= 0) {
      return List.of();
    }
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "character_vip")) {
        return List.of();
      }
      boolean hasChar = PvpMatchService.hasTable(conn, "game_character")
          && TradeModels.columnExists(conn, "game_character", "name");
      String nameExpr = hasChar ? "COALESCE(c.name, '')" : "''";
      String joinClause = hasChar ? " LEFT JOIN game_character c ON c.id = v.character_id" : "";
      String sql = "SELECT v.character_id, " + nameExpr + ", v.vip_point "
          + "FROM character_vip v" + joinClause + " WHERE v.vip_point > 0 "
          + "ORDER BY v.vip_point DESC, v.character_id ASC LIMIT ?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, Math.min(MAX_LIMIT, limit));
        return OrderedResults.read(ps, (row, rank) -> new VipRankRow(
            rank, row.getInt(1), row.getString(2), row.getLong(3)));
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query VIP leaderboard", failure);
    }
  }

  static List<WorldBossIndivRow> worldBossIndivLeaderboard(P12WaveStateDao dao, int limit) {
    if (dao == null || limit <= 0) {
      return List.of();
    }
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "wb_damage_log")) {
        return List.of();
      }
      String sql = "SELECT character_id, MAX(player_name), MAX(class_type), SUM(total_damage) AS dmg "
          + "FROM wb_damage_log WHERE total_damage > 0 "
          + "GROUP BY character_id ORDER BY dmg DESC, character_id ASC LIMIT ?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, Math.min(MAX_LIMIT, limit));
        return OrderedResults.read(ps, (row, rank) -> new WorldBossIndivRow(
            rank, row.getInt(1), row.getString(2), row.getInt(3), row.getLong(4)));
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query WorldBoss individual leaderboard", failure);
    }
  }

  static List<WorldBossGuildRow> worldBossGuildLeaderboard(P12WaveStateDao dao, int limit) {
    if (dao == null || limit <= 0) {
      return List.of();
    }
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "wb_damage_log")) {
        return List.of();
      }
      boolean hasGuild = PvpMatchService.hasTable(conn, "game_guild");
      String nameExpr = hasGuild ? "COALESCE(g.guild_id, '')" : "''";
      String joinClause = hasGuild ? " LEFT JOIN game_guild g ON g.id = d.guild_id" : "";
      String sql = "SELECT d.guild_id, " + nameExpr + ", SUM(d.total_damage) AS dmg "
          + "FROM wb_damage_log d" + joinClause + " WHERE d.guild_id > 0 AND d.total_damage > 0 "
          + "GROUP BY d.guild_id ORDER BY dmg DESC, d.guild_id ASC LIMIT ?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, Math.min(MAX_LIMIT, limit));
        return OrderedResults.read(ps, (row, rank) -> new WorldBossGuildRow(
            rank, row.getInt(1), row.getString(2), row.getLong(3)));
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query WorldBoss guild leaderboard", failure);
    }
  }

  static List<MentorRankRow> mentorLeaderboard(P12WaveStateDao dao, int limit) {
    if (dao == null || limit <= 0) {
      return List.of();
    }
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "p12_mentor_binding")) {
        return List.of();
      }
      boolean hasReg = PvpMatchService.hasTable(conn, "p12_mentor_registration");
      String nameExpr = hasReg ? "COALESCE(MAX(r.actor_name), '')" : "''";
      String joinClause = hasReg
          ? " LEFT JOIN p12_mentor_registration r ON r.character_id = b.mentor_id"
          : "";
      String sql = "SELECT b.mentor_id, " + nameExpr + ", SUM(b.milestone_points) AS pts "
          + "FROM p12_mentor_binding b" + joinClause
          + " GROUP BY b.mentor_id ORDER BY pts DESC, b.mentor_id ASC LIMIT ?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, Math.min(MAX_LIMIT, limit));
        return OrderedResults.read(ps, (row, rank) -> new MentorRankRow(
            rank, row.getInt(1), row.getString(2), row.getLong(3)));
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query mentor leaderboard", failure);
    }
  }

  static List<DpsRankEntry> guildBossMemberLeaderboard(
      P12WaveStateDao dao, String seasonKey, int limit) {
    if (dao == null || limit <= 0) {
      return List.of();
    }
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "p12_guild_competition")) {
        return List.of();
      }
      boolean hasSeason = TradeModels.columnExists(conn, "p12_guild_competition", "season_key");
      String seasonClause = hasSeason ? " AND c.season_key=?" : "";
      String sql = "SELECT c.character_id, c.score FROM p12_guild_competition c "
          + "WHERE c.mode=? AND c.score > 0" + seasonClause
          + " ORDER BY c.score DESC, c.character_id ASC LIMIT ?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        int idx = 1;
        ps.setString(idx++, RankingPersistenceService.MODE_GUILD_BOSS);
        if (hasSeason) {
          ps.setString(idx++, seasonKey);
        }
        ps.setInt(idx, Math.min(MAX_LIMIT, limit));
        return OrderedResults.read(ps, (row, rank) -> new DpsRankEntry(
            rank, row.getInt(1), "", 0, 1, RankingPersistenceService.MODE_GUILD_BOSS,
            "", row.getLong(2), 0L, false));
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query guild boss member leaderboard", failure);
    }
  }
}

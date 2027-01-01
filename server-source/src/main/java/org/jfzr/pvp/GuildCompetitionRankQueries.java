// 【模块职责】读取当季争霸与公会 Boss 的个人、公会及成员名次。
// 【上游入口与下游输出】响应层通过同一快照读取积分、成员和赛季。
// 【线程模型与不变量】不改变赛季回退、分数及同分名次。
// 【安全修改指南（供人类与轻量 AI 阅读）】核对旧服表、现役表和空榜。
package org.jfzr.pvp;

import static org.jfzr.pvp.RankingPersistenceService.DEFAULT_SEASON_KEY;
import static org.jfzr.pvp.RankingPersistenceService.MODE_GUILD_BOSS;
import static org.jfzr.pvp.RankingPersistenceService.MODE_GUILD_COMPETITION;
import static org.jfzr.pvp.RankingPersistenceService.MODE_GUILD_WAR_POINT;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.expansion.l004.L004GuildRankQuery;
import org.jfzr.pvp.RankingPersistenceService.GuildBossMemberEntry;
import org.jfzr.pvp.RankingPersistenceService.GuildRankEntry;

final class GuildCompetitionRankQueries {
  private GuildCompetitionRankQueries() {}

  record GuildCompRankRow(GuildRankEntry entry, long warPoint) {}

  static List<GuildRankEntry> guildLeaderboard(P12WaveStateDao dao, int limit) {
    return guildLeaderboard(dao, MODE_GUILD_COMPETITION, DEFAULT_SEASON_KEY, limit);
  }

  static List<GuildRankEntry> guildLeaderboard(
      P12WaveStateDao dao, String mode, String seasonKey, int limit) {
    if (dao == null || limit <= 0) {
      return List.of();
    }
    String safeMode = normalizeMode(mode);
    String safeSeason = normalizeSeason(seasonKey);
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "game_guild")) {
        return List.of();
      }
      return queryGuildLeaderboard(conn, safeMode, safeSeason, Math.min(100, limit));
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query guild leaderboard", failure);
    }
  }

  private static List<GuildRankEntry> queryGuildLeaderboard(
      Connection conn, String mode, String seasonKey, int limit) throws SQLException {
    if (MODE_GUILD_COMPETITION.equals(mode)) {
      String prodSeason = resolveProdCompSeason(conn, seasonKey);
      if (prodSeason != null) {
        List<GuildCompRankRow> rows = queryProdGuildCompLeaderboard(conn, prodSeason, limit);
        List<GuildRankEntry> result = new ArrayList<>(rows.size());
        for (GuildCompRankRow row : rows) {
          result.add(row.entry());
        }
        return result;
      }
    } else if (MODE_GUILD_BOSS.equals(mode) && hasGuildBossProgressRows(conn)) {
      return queryProdGuildBossLeaderboard(conn, limit);
    }
    return queryLegacyGuildLeaderboard(conn, mode, seasonKey, limit);
  }

  static List<GuildRankEntry> queryLegacyGuildLeaderboard(
      Connection conn, String mode, String seasonKey, int limit) throws SQLException {
    boolean hasComp = PvpMatchService.hasTable(conn, "p12_guild_competition");
    boolean hasMembers = PvpMatchService.hasTable(conn, "guild_member");
    boolean hasSeason = hasComp && TradeModels.columnExists(conn, "p12_guild_competition", "season_key");
    String sql = L004GuildRankQuery.buildGuildRankBaseSql(hasComp, hasMembers, hasSeason)
        + " ORDER BY total_score DESC, g.level DESC, g.id ASC LIMIT ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      int idx = bindGuildScoreParams(ps, hasComp, hasMembers, hasSeason, mode, seasonKey);
      ps.setInt(idx, limit);
      return OrderedResults.read(ps, (row, rank) -> new GuildRankEntry(rank,
          row.getInt(1), row.getString(2), row.getInt(3), row.getString(4), row.getLong(5), row.getInt(6)));
    }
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

  static String resolveActiveGuildCompSeason(Connection conn) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "guild_comp_entry")) {
      return null;
    }
    String sql = "SELECT season_key FROM guild_comp_entry "
        + "GROUP BY season_key ORDER BY MAX(updated_at) DESC, season_key DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getString(1) : null;
    }
  }

  private static String resolveProdCompSeason(Connection conn, String requestedSeason)
      throws SQLException {
    if (DEFAULT_SEASON_KEY.equals(requestedSeason)) {
      return resolveActiveGuildCompSeason(conn);
    }
    if (!PvpMatchService.hasTable(conn, "guild_comp_entry")) {
      return null;
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT 1 FROM guild_comp_entry WHERE season_key=? LIMIT 1")) {
      ps.setString(1, requestedSeason);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? requestedSeason : null;
      }
    }
  }

  static boolean hasGuildBossProgressRows(Connection conn) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "guild_boss_member_progress")) {
      return false;
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT 1 FROM guild_boss_member_progress LIMIT 1");
        ResultSet rs = ps.executeQuery()) {
      return rs.next();
    }
  }

  private static String buildProdGuildCompBaseSql(boolean hasMembers) {
    String countJoin = hasMembers
        ? " LEFT JOIN (SELECT guild_id, COUNT(*) AS member_cnt FROM guild_member GROUP BY guild_id) m "
            + "ON m.guild_id=g.id"
        : "";
    String countCol = hasMembers ? "COALESCE(m.member_cnt, 0)" : "0";
    return "SELECT g.id, g.guild_id, g.level, COALESCE(g.notice_writer, '') AS notice_writer, "
        + "COALESCE(c.rating_point, 0) AS rating_point, COALESCE(c.war_point, 0) AS war_point, "
        + countCol + " AS member_cnt "
        + "FROM game_guild g "
        + "LEFT JOIN guild_comp_entry c ON c.guild_id=g.id AND c.season_key=?"
        + countJoin;
  }

  static List<GuildCompRankRow> queryProdGuildCompLeaderboard(
      Connection conn, String seasonKey, int limit) throws SQLException {
    boolean hasMembers = PvpMatchService.hasTable(conn, "guild_member");
    String sql = buildProdGuildCompBaseSql(hasMembers)
        + " ORDER BY rating_point DESC, war_point DESC, g.id ASC LIMIT ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, seasonKey);
      ps.setInt(2, limit);
      return OrderedResults.read(ps, (row, rank) -> new GuildCompRankRow(
          new GuildRankEntry(rank, row.getInt(1), row.getString(2), row.getInt(3),
              row.getString(4), row.getLong(5), row.getInt(7)),
          row.getLong(6)));
    }
  }

  static GuildCompRankRow queryProdSelfGuildCompRank(
      Connection conn, int characterId, String seasonKey) throws SQLException {
    if (characterId <= 0 || !PvpMatchService.hasTable(conn, "guild_member")) {
      return null;
    }
    Integer guildId = loadCharacterGuildId(conn, characterId);
    if (guildId == null) {
      return null;
    }
    String baseSql = buildProdGuildCompBaseSql(true);
    String sql = "SELECT rank_num, id, guild_id, level, notice_writer, rating_point, war_point, member_cnt FROM ("
        + "SELECT ROW_NUMBER() OVER (ORDER BY rating_point DESC, war_point DESC, id ASC) AS rank_num, "
        + "id, guild_id, level, notice_writer, rating_point, war_point, member_cnt FROM (" + baseSql + ")"
        + ") WHERE id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, seasonKey);
      ps.setInt(2, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        GuildRankEntry entry = new GuildRankEntry(rs.getInt(1), rs.getInt(2), rs.getString(3),
            rs.getInt(4), rs.getString(5), rs.getLong(6), rs.getInt(8));
        return new GuildCompRankRow(entry, rs.getLong(7));
      }
    }
  }

  private static String buildProdGuildBossBaseSql(boolean hasMembers, boolean hasSpawn) {
    String spawnJoin = hasSpawn ? " LEFT JOIN guild_boss_spawn bs ON bs.guild_id=g.id" : "";
    String spawnCol = hasSpawn ? "COALESCE(bs.stage_level, 0)" : "0";
    String countJoin = hasMembers
        ? " LEFT JOIN (SELECT guild_id, COUNT(*) AS member_cnt FROM guild_member GROUP BY guild_id) m "
            + "ON m.guild_id=g.id"
        : "";
    String countCol = hasMembers ? "COALESCE(m.member_cnt, 0)" : "0";
    return "SELECT g.id, g.guild_id, g.level, COALESCE(g.notice_writer, '') AS notice_writer, "
        + "COALESCE(bp.total_score, 0) AS total_score, COALESCE(bp.max_stage, 0) AS max_stage, "
        + spawnCol + " AS spawn_stage, " + countCol + " AS member_cnt "
        + "FROM game_guild g "
        + "LEFT JOIN (SELECT guild_id, COALESCE(SUM(boss_point), 0) AS total_score, "
        + "COALESCE(MAX(highest_cleared_stage_level), 0) AS max_stage "
        + "FROM guild_boss_member_progress GROUP BY guild_id) bp ON bp.guild_id=g.id"
        + spawnJoin + countJoin;
  }

  static List<GuildRankEntry> queryProdGuildBossLeaderboard(
      Connection conn, int limit) throws SQLException {
    boolean hasMembers = PvpMatchService.hasTable(conn, "guild_member");
    boolean hasSpawn = PvpMatchService.hasTable(conn, "guild_boss_spawn");
    String sql = buildProdGuildBossBaseSql(hasMembers, hasSpawn)
        + " ORDER BY total_score DESC, max_stage DESC, spawn_stage DESC, g.level DESC, g.id ASC LIMIT ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, limit);
      return OrderedResults.read(ps, (row, rank) -> new GuildRankEntry(rank,
          row.getInt(1), row.getString(2), row.getInt(3), row.getString(4), row.getLong(5), row.getInt(8)));
    }
  }

  static GuildRankEntry queryProdSelfGuildBossRank(
      Connection conn, int characterId) throws SQLException {
    if (characterId <= 0 || !PvpMatchService.hasTable(conn, "guild_member")) {
      return null;
    }
    Integer guildId = loadCharacterGuildId(conn, characterId);
    if (guildId == null) {
      return null;
    }
    boolean hasSpawn = PvpMatchService.hasTable(conn, "guild_boss_spawn");
    String baseSql = buildProdGuildBossBaseSql(true, hasSpawn);
    String sql = "SELECT rank_num, id, guild_id, level, notice_writer, total_score, member_cnt FROM ("
        + "SELECT ROW_NUMBER() OVER (ORDER BY total_score DESC, max_stage DESC, spawn_stage DESC, level DESC, id ASC) AS rank_num, "
        + "id, guild_id, level, notice_writer, total_score, member_cnt FROM (" + baseSql + ")"
        + ") WHERE id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new GuildRankEntry(rs.getInt(1), rs.getInt(2), rs.getString(3),
            rs.getInt(4), rs.getString(5), rs.getLong(6), rs.getInt(7));
      }
    }
  }

  static Map<Integer, Long> queryGuildWarPoints(Connection conn, String seasonKey)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "p12_guild_competition")
        || !PvpMatchService.hasTable(conn, "guild_member")) {
      return Map.of();
    }
    boolean hasSeason = TradeModels.columnExists(conn, "p12_guild_competition", "season_key");
    String seasonClause = hasSeason ? " AND c.season_key=?" : "";
    String sql = "SELECT gm.guild_id, COALESCE(SUM(c.score), 0) "
        + "FROM guild_member gm JOIN p12_guild_competition c ON c.character_id=gm.character_id "
        + "WHERE c.mode=?" + seasonClause + " GROUP BY gm.guild_id";
    Map<Integer, Long> points = new HashMap<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, MODE_GUILD_WAR_POINT);
      if (hasSeason) {
        ps.setString(2, seasonKey);
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          points.put(rs.getInt(1), rs.getLong(2));
        }
      }
    }
    return points;
  }

  static List<GuildBossMemberEntry> queryProdGuildBossMemberRanks(
      Connection conn, int guildId, int limit) throws SQLException {
    if (guildId <= 0 || !PvpMatchService.hasTable(conn, "guild_member")) {
      return List.of();
    }
    boolean hasChars = PvpMatchService.hasTable(conn, "game_character")
        && TradeModels.columnExists(conn, "game_character", "name");
    String nameCol = hasChars ? "COALESCE(ch.name, '')" : "''";
    String charJoin = hasChars ? " LEFT JOIN game_character ch ON ch.id=gm.character_id" : "";
    String sql = "SELECT gm.character_id, " + nameCol + ", COALESCE(bp.boss_point, 0) AS score, "
        + "COALESCE(bp.highest_cleared_stage_level, 0) AS stage_cleared "
        + "FROM guild_member gm" + charJoin
        + " LEFT JOIN guild_boss_member_progress bp "
        + "ON bp.guild_id=gm.guild_id AND bp.character_id=gm.character_id "
        + "WHERE gm.guild_id=? ORDER BY score DESC, stage_cleared DESC, gm.character_id ASC LIMIT ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      ps.setInt(2, Math.min(100, limit));
      return OrderedResults.read(ps, (row, rank) -> new GuildBossMemberEntry(
          rank, row.getInt(1), row.getString(2), row.getLong(3), row.getInt(4)));
    }
  }

  static List<GuildBossMemberEntry> queryGuildBossMemberRanks(
      Connection conn, int guildId, String seasonKey, int limit) throws SQLException {
    if (guildId <= 0 || !PvpMatchService.hasTable(conn, "guild_member")) {
      return List.of();
    }
    boolean hasComp = PvpMatchService.hasTable(conn, "p12_guild_competition");
    boolean hasSeason = hasComp && TradeModels.columnExists(conn, "p12_guild_competition", "season_key");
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
    String sql = "SELECT gm.character_id, " + nameCol + ", " + scoreCol + " AS score, "
        + stageCol + " AS stage_cleared FROM guild_member gm" + charJoin + compJoin
        + " WHERE gm.guild_id=? ORDER BY score DESC, stage_cleared DESC, gm.character_id ASC LIMIT ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      int idx = 1;
      if (hasComp) {
        ps.setString(idx++, MODE_GUILD_BOSS);
        if (hasSeason) {
          ps.setString(idx++, seasonKey);
        }
      }
      ps.setInt(idx++, guildId);
      ps.setInt(idx, Math.min(100, limit));
      return OrderedResults.read(ps, (row, rank) -> new GuildBossMemberEntry(
          rank, row.getInt(1), row.getString(2), row.getLong(3), row.getInt(4)));
    }
  }

  static long queryGuildTotal(Connection conn) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM game_guild");
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  static GuildRankEntry querySelfGuildRank(
      Connection conn, int characterId, String mode, String seasonKey) throws SQLException {
    if (characterId <= 0 || !PvpMatchService.hasTable(conn, "guild_member")) {
      return null;
    }
    Integer guildId = loadCharacterGuildId(conn, characterId);
    if (guildId == null) {
      return null;
    }
    boolean hasComp = PvpMatchService.hasTable(conn, "p12_guild_competition");
    boolean hasSeason = hasComp && TradeModels.columnExists(conn, "p12_guild_competition", "season_key");
    String baseSql = L004GuildRankQuery.buildGuildRankBaseSql(hasComp, true, hasSeason);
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

  private static String normalizeMode(String mode) {
    return mode == null || mode.isBlank() ? MODE_GUILD_COMPETITION : mode.trim();
  }

  private static String normalizeSeason(String seasonKey) {
    return seasonKey == null || seasonKey.isBlank() ? DEFAULT_SEASON_KEY : seasonKey.trim();
  }
}

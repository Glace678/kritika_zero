// 【模块职责】读取周榜、远征与锦标赛前二，并管理已归档赛季。
// 【上游入口与下游输出】公开排行与历史榜单按季查询。
// 【线程模型与不变量】同分排序、归档名称和查询分页不变。
// 【安全修改指南（供人类与轻量 AI 阅读）】用空榜、跨季和双人决赛复核。
package org.jfzr.pvp;

import static org.jfzr.pvp.RankScoreWrites.MAX_STAGE_GROUP_LEN;
import static org.jfzr.pvp.RankScoreWrites.STAGE_GROUP_PATTERN;
import static org.jfzr.pvp.RankingPersistenceService.DEFAULT_EXPEDITION_TOP_LIMIT;
import static org.jfzr.pvp.RankingPersistenceService.DEFAULT_SEASON_KEY;
import static org.jfzr.pvp.RankingPersistenceService.MAX_PAGE_SIZE;
import static org.jfzr.pvp.RankingPersistenceService.STAGE_GROUP_KIRENOS;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.protocol.PacketReader;
import org.jfzr.pvp.DpsRankResponses.PastQueryParams;
import org.jfzr.pvp.RankingPersistenceService.GuildExpeditionTopRankEntry;
import org.jfzr.pvp.RankingPersistenceService.TopRankerPair;

final class RankSeasons {
  private RankSeasons() {}

  static TopRankerPair queryWeeklyDpsTopRankerPair(Database db) {
    if (db == null) {
      return new TopRankerPair("", "");
    }
    try (Connection conn = db.open()) {
      if (!PvpMatchService.hasTable(conn, "rank_dps_record")) {
        return new TopRankerPair("", "");
      }
      String sql = "SELECT player_name FROM rank_dps_record "
          + "WHERE stage_group_id='GLOBAL' AND season_key='CURRENT' "
          + "ORDER BY dps DESC, CASE WHEN clear_time_ms>0 THEN clear_time_ms ELSE 999999999 END ASC, "
          + "character_id ASC LIMIT 2";
      try (PreparedStatement ps = conn.prepareStatement(sql);
          ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return new TopRankerPair("", "");
        }
        String rawFirst = rs.getString(1);
        String first = rawFirst == null ? "" : rawFirst;
        String second = "";
        if (rs.next()) {
          String rawSecond = rs.getString(1);
          second = rawSecond == null ? "" : rawSecond;
        }
        return new TopRankerPair(first, second);
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query weekly DPS top rankers", failure);
    }
  }

  static List<GuildExpeditionTopRankEntry> queryGuildExpeditionTopRankList(Database db) {
    return queryGuildExpeditionTopRankList(db, DEFAULT_EXPEDITION_TOP_LIMIT);
  }

  static List<GuildExpeditionTopRankEntry> queryGuildExpeditionTopRankList(
      Database db, int limit) {
    if (db == null || limit <= 0) {
      return List.of();
    }
    int safeLimit = Math.min(MAX_PAGE_SIZE, limit);
    try (Connection conn = db.open()) {
      if (!PvpMatchService.hasTable(conn, "guild_expedition_run")
          || !PvpMatchService.hasTable(conn, "guild_expedition_contrib")) {
        return List.of();
      }
      boolean hasGuild = PvpMatchService.hasTable(conn, "game_guild")
          && TradeModels.columnExists(conn, "game_guild", "master_character_id");
      boolean hasCharName = hasGuild && PvpMatchService.hasTable(conn, "game_character")
          && TradeModels.columnExists(conn, "game_character", "name");
      String sql = buildExpeditionTopRankSql(hasGuild, hasCharName);
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, safeLimit);
        return OrderedResults.read(ps, (row, rank) -> readExpeditionTopRankRow(row, rank));
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query guild expedition top rank list", failure);
    }
  }

  private static String buildExpeditionTopRankSql(boolean hasGuild, boolean hasCharName) {
    String guildNameExpr = hasGuild ? "COALESCE(g.guild_id, agg.guild_name)" : "agg.guild_name";
    String guildLevelExpr = hasGuild ? "COALESCE(g.level, 0)" : "0";
    String masterOidExpr = hasGuild ? "COALESCE(g.master_character_id, 0)" : "0";
    String masterNameExpr = hasCharName ? "COALESCE(ch.name, '')" : "''";
    String joinGuild = hasGuild ? "LEFT JOIN game_guild g ON g.id = agg.guild_id " : "";
    String joinChar = hasCharName
        ? "LEFT JOIN game_character ch ON ch.id = g.master_character_id " : "";
    return "SELECT agg.guild_id, " + guildNameExpr + ", " + guildLevelExpr + ", "
        + masterOidExpr + ", " + masterNameExpr + ", "
        + "agg.join_members, agg.total_points, agg.total_clear_sec, agg.latest_ts "
        + "FROM ("
        + "  SELECT r.guild_id, MAX(r.guild_name) AS guild_name, "
        + "    (SELECT COUNT(DISTINCT c2.character_id) FROM guild_expedition_run r2 "
        + "      JOIN guild_expedition_contrib c2 ON c2.run_id = r2.run_id "
        + "      WHERE r2.guild_id = r.guild_id) AS join_members, "
        + "    COALESCE(SUM(c.run_points), 0) AS total_points, "
        + "    COALESCE(SUM(r.clear_time_sec), 0) AS total_clear_sec, "
        + "    MAX(CASE WHEN r.completed_at > 0 THEN r.completed_at ELSE r.started_at END) AS latest_ts "
        + "  FROM guild_expedition_run r "
        + "  LEFT JOIN (SELECT run_id, COALESCE(SUM(clear_points), 0) AS run_points "
        + "    FROM guild_expedition_contrib GROUP BY run_id) c ON c.run_id = r.run_id "
        + "  GROUP BY r.guild_id"
        + ") agg "
        + joinGuild + joinChar
        + "ORDER BY agg.total_points DESC, "
        + "CASE WHEN agg.total_clear_sec > 0 THEN agg.total_clear_sec ELSE 2147483647 END ASC, "
        + "agg.guild_id ASC LIMIT ?";
  }

  private static GuildExpeditionTopRankEntry readExpeditionTopRankRow(ResultSet row, int rank)
      throws SQLException {
    String rawGuildName = row.getString(2);
    String guildName = rawGuildName == null ? "" : rawGuildName;
    String rawMasterName = row.getString(5);
    String masterName = rawMasterName == null ? "" : rawMasterName;
    return new GuildExpeditionTopRankEntry(
        rank,
        row.getLong(1),
        guildName,
        row.getInt(3),
        row.getLong(4),
        masterName,
        row.getInt(6),
        row.getLong(7),
        row.getLong(8),
        row.getLong(9));
  }

  static TopRankerPair queryPvpTournamentFinalPlayerPair(Database db) {
    return queryPvpTournamentFinalPlayerPairInternal(db, 0);
  }

  static TopRankerPair queryPvpTournamentFinalPlayerPair(Database db, int seasonId) {
    if (seasonId <= 0) {
      return new TopRankerPair("", "");
    }
    return queryPvpTournamentFinalPlayerPairInternal(db, seasonId);
  }

  private static TopRankerPair queryPvpTournamentFinalPlayerPairInternal(
      Database db, int seasonId) {
    if (db == null) {
      return new TopRankerPair("", "");
    }
    try (Connection conn = db.open()) {
      if (!PvpMatchService.hasTable(conn, "pvp_tournament_match")) {
        return new TopRankerPair("", "");
      }
      String sql = seasonId > 0
          ? "SELECT red_player_name, blue_player_name FROM pvp_tournament_match "
              + "WHERE season_id=? ORDER BY round_number DESC, match_id DESC LIMIT 1"
          : "SELECT red_player_name, blue_player_name FROM pvp_tournament_match "
              + "ORDER BY season_id DESC, round_number DESC, match_id DESC LIMIT 1";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        if (seasonId > 0) {
          ps.setInt(1, seasonId);
        }
        return readTopRankerPairRow(ps);
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query PvP tournament finalist pair", failure);
    }
  }

  private static TopRankerPair readTopRankerPairRow(PreparedStatement ps) throws SQLException {
    try (ResultSet rs = ps.executeQuery()) {
      if (!rs.next()) {
        return new TopRankerPair("", "");
      }
      String rawFirst = rs.getString(1);
      String rawSecond = rs.getString(2);
      String first = rawFirst == null ? "" : rawFirst;
      String second = rawSecond == null ? "" : rawSecond;
      return new TopRankerPair(first, second);
    }
  }

  static int archiveCurrentSeason(P12WaveStateDao dao, String archiveSeasonKey) {
    if (dao == null || !RankScoreWrites.isValidArchiveSeasonKey(archiveSeasonKey)) {
      return 0;
    }
    String targetSeason = archiveSeasonKey.trim();
    return dao.runAtomic(true, conn -> {
      RankingPersistenceService.ensureSchema(conn);
      String sql = "INSERT OR IGNORE INTO rank_dps_record("
          + "character_id,player_name,class_type,level,stage_group_id,guild_name,"
          + "dps,clear_time_ms,is_overcome,season_key,updated_at) "
          + "SELECT character_id,player_name,class_type,level,stage_group_id,guild_name,"
          + "dps,clear_time_ms,is_overcome,?,updated_at "
          + "FROM rank_dps_record WHERE season_key='CURRENT'";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setString(1, targetSeason);
        return ps.executeUpdate();
      }
    });
  }

  static List<String> listArchivedSeasons(P12WaveStateDao dao) {
    if (dao == null) {
      return List.of();
    }
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "rank_dps_record")) {
        return List.of();
      }
      return queryArchivedSeasons(conn, null);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to list archived DPS seasons", failure);
    }
  }

  static String resolveArchivedSeasonKey(
      P12WaveStateDao dao, String stageGroupId, PastQueryParams params) {
    if (!params.explicitSeasonKey().isEmpty()) {
      return RankScoreWrites.isValidArchiveSeasonKey(params.explicitSeasonKey())
          ? params.explicitSeasonKey()
          : "";
    }
    if (dao == null || params.seasonOffset() < 0) {
      return "";
    }
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "rank_dps_record")) {
        return "";
      }
      List<String> seasons = queryArchivedSeasons(conn, stageGroupId);
      if (params.seasonOffset() >= seasons.size()) {
        return "";
      }
      return seasons.get(params.seasonOffset());
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to resolve archived DPS season", failure);
    }
  }

  private static List<String> queryArchivedSeasons(Connection conn, String stageGroupId)
      throws SQLException {
    String sql = stageGroupId == null
        ? "SELECT season_key FROM rank_dps_record WHERE season_key<>'CURRENT' "
            + "GROUP BY season_key ORDER BY MAX(updated_at) DESC, season_key DESC"
        : "SELECT season_key FROM rank_dps_record WHERE stage_group_id=? AND season_key<>'CURRENT' "
            + "GROUP BY season_key ORDER BY MAX(updated_at) DESC, season_key DESC";
    List<String> seasons = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      if (stageGroupId != null) {
        ps.setString(1, stageGroupId);
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          seasons.add(rs.getString(1));
        }
      }
    }
    return seasons;
  }

  static String queryLatestArchivedSeason(Connection conn) throws SQLException {
    String sql = "SELECT season_key FROM rank_dps_record "
        + "WHERE stage_group_id=? AND season_key <> 'CURRENT' AND season_key <> '' AND dps > 0 "
        + "GROUP BY season_key ORDER BY MAX(updated_at) DESC, season_key DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, STAGE_GROUP_KIRENOS);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  static int queryArchivedKirenosRank(
      Connection conn, String seasonKey, int characterId) throws SQLException {
    String sql = "SELECT 1 + (SELECT COUNT(*) FROM rank_dps_record o "
        + "WHERE o.season_key=r.season_key AND o.stage_group_id=r.stage_group_id AND o.dps>0 "
        + "AND (o.dps>r.dps "
        + "OR (o.dps=r.dps AND (CASE WHEN o.clear_time_ms>0 THEN o.clear_time_ms ELSE 999999999 END)"
        + "<(CASE WHEN r.clear_time_ms>0 THEN r.clear_time_ms ELSE 999999999 END)) "
        + "OR (o.dps=r.dps AND (CASE WHEN o.clear_time_ms>0 THEN o.clear_time_ms ELSE 999999999 END)"
        + "=(CASE WHEN r.clear_time_ms>0 THEN r.clear_time_ms ELSE 999999999 END) "
        + "AND o.character_id<r.character_id))) "
        + "FROM rank_dps_record r "
        + "WHERE r.stage_group_id=? AND r.season_key=? AND r.character_id=? AND r.dps>0 "
        + "LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, STAGE_GROUP_KIRENOS);
      ps.setString(2, seasonKey);
      ps.setInt(3, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  static String parseOptionalSeasonKey(byte[] body) {
    if (body == null || body.length < 2) {
      return null;
    }
    PacketReader reader = new PacketReader(body);
    int units = reader.u16();
    if (units < 1 || units * 2 > reader.remaining()) {
      return null;
    }
    byte[] raw = reader.bytes(units * 2);
    int byteLen = raw.length >= 2 && raw[raw.length - 1] == 0 && raw[raw.length - 2] == 0
        ? raw.length - 2
        : raw.length;
    String text = new String(raw, 0, byteLen, StandardCharsets.UTF_16LE).trim();
    return text.isEmpty() ? null : text;
  }

  static boolean isValidArchivedSeasonKey(String seasonKey) {
    if (seasonKey == null || seasonKey.isBlank() || seasonKey.length() > MAX_STAGE_GROUP_LEN) {
      return false;
    }
    if (DEFAULT_SEASON_KEY.equalsIgnoreCase(seasonKey)) {
      return false;
    }
    return STAGE_GROUP_PATTERN.matcher(seasonKey).matches();
  }
}

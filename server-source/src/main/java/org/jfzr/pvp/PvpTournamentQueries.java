// 按当季读取竞技赛事报名、晋级和对阵；排名顺序在 SQL 中明确。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import org.jfzr.pvp.PvpMatchStore.TournamentEntry;
import org.jfzr.pvp.PvpMatchStore.TournamentMatch;
import org.jfzr.pvp.PvpMatchStore.TournamentSchedule;

final class PvpTournamentQueries {
  private PvpTournamentQueries() {}

  static List<TournamentEntry> loadRankedEntries(Connection conn, int seasonId, int limit)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "pvp_tournament_entry")) {
      return List.of();
    }
    boolean hasFinalsCols = PvpSchemaStore.hasColumn(conn, "pvp_tournament_entry", "finals_round");
    String sql = hasFinalsCols
        ? "SELECT season_id,character_id,player_name,state,prelim_wins,prelim_losses,"
            + "reward_claimed,finals_round,finals_rank,room_serial,updated_at "
            + "FROM pvp_tournament_entry WHERE season_id=? AND state<>'CANCELLED' "
            + "ORDER BY prelim_wins DESC, prelim_losses ASC, updated_at ASC, character_id ASC LIMIT ?"
        : "SELECT season_id,character_id,player_name,state,prelim_wins,prelim_losses,"
            + "reward_claimed,0,0,0,updated_at "
            + "FROM pvp_tournament_entry WHERE season_id=? AND state<>'CANCELLED' "
            + "ORDER BY prelim_wins DESC, prelim_losses ASC, updated_at ASC, character_id ASC LIMIT ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      ps.setInt(2, limit);
      return OrderedResults.read(ps, (row, pos) -> PvpTournamentStore.readTournamentEntry(row));
    }
  }

  static TournamentEntry loadEntryReadOnly(Connection conn, int seasonId, int characterId)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "pvp_tournament_entry")) {
      return null;
    }
    boolean hasFinalsCols = PvpSchemaStore.hasColumn(conn, "pvp_tournament_entry", "finals_round");
    String sql = hasFinalsCols
        ? "SELECT season_id,character_id,player_name,state,prelim_wins,prelim_losses,"
            + "reward_claimed,finals_round,finals_rank,room_serial,updated_at "
            + "FROM pvp_tournament_entry WHERE season_id=? AND character_id=?"
        : "SELECT season_id,character_id,player_name,state,prelim_wins,prelim_losses,"
            + "reward_claimed,0,0,0,updated_at "
            + "FROM pvp_tournament_entry WHERE season_id=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? PvpTournamentStore.readTournamentEntry(rs) : null;
      }
    }
  }

  static List<TournamentEntry> loadFinalistEntries(Connection conn, int seasonId)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "pvp_tournament_entry")
        || !PvpSchemaStore.hasColumn(conn, "pvp_tournament_entry", "finals_round")) {
      return List.of();
    }
    String sql = "SELECT season_id,character_id,player_name,state,prelim_wins,prelim_losses,"
        + "reward_claimed,finals_round,finals_rank,room_serial,updated_at "
        + "FROM pvp_tournament_entry WHERE season_id=? "
        + "AND state IN ('QUALIFIED_FINALS','ELIMINATED','WINNER') "
        + "ORDER BY CASE WHEN finals_rank>0 THEN finals_rank ELSE 999 END ASC, "
        + "finals_round DESC, prelim_wins DESC, character_id ASC";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      return OrderedResults.read(ps, (row, pos) -> PvpTournamentStore.readTournamentEntry(row));
    }
  }

  static int loadCurrentFinalsRound(Connection conn, int seasonId) throws SQLException {
    int round = 0;
    if (PvpMatchService.hasTable(conn, "pvp_tournament_match")) {
      try (PreparedStatement ps = conn.prepareStatement(
          "SELECT COALESCE(MAX(round_number), 0) FROM pvp_tournament_match WHERE season_id=?")) {
        ps.setInt(1, seasonId);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) {
            round = rs.getInt(1);
          }
        }
      }
    }
    if (round == 0) {
      TournamentSchedule schedule = PvpTournamentStore.loadTournamentSchedule(conn, seasonId);
      if (schedule != null) {
        round = schedule.currentRound();
      }
    }
    return round;
  }

  static List<TournamentMatch> loadSeasonMatches(Connection conn, int seasonId)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "pvp_tournament_match")) {
      return List.of();
    }
    String sql = "SELECT match_id,season_id,round_number,slot_index,red_character_id,red_player_name,"
        + "blue_character_id,blue_player_name,winner_character_id,winner_player_name,"
        + "red_wins,blue_wins,room_serial,state,started_at,updated_at "
        + "FROM pvp_tournament_match WHERE season_id=? ORDER BY round_number ASC, slot_index ASC";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      return OrderedResults.read(ps, (row, pos) -> PvpTournamentStore.readTournamentMatch(row));
    }
  }

  static TournamentMatch loadLatestMatchForPlayerOrSeason(
      Connection conn, int seasonId, int characterId) throws SQLException {
    if (characterId > 0) {
      String playerSql = "SELECT match_id,season_id,round_number,slot_index,red_character_id,"
          + "red_player_name,blue_character_id,blue_player_name,winner_character_id,"
          + "winner_player_name,red_wins,blue_wins,room_serial,state,started_at,updated_at "
          + "FROM pvp_tournament_match WHERE season_id=? "
          + "AND (red_character_id=? OR blue_character_id=?) "
          + "ORDER BY round_number DESC, match_id DESC LIMIT 1";
      try (PreparedStatement ps = conn.prepareStatement(playerSql)) {
        ps.setInt(1, seasonId);
        ps.setInt(2, characterId);
        ps.setInt(3, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) {
            return PvpTournamentStore.readTournamentMatch(rs);
          }
        }
      }
    }
    String seasonSql = "SELECT match_id,season_id,round_number,slot_index,red_character_id,"
        + "red_player_name,blue_character_id,blue_player_name,winner_character_id,"
        + "winner_player_name,red_wins,blue_wins,room_serial,state,started_at,updated_at "
        + "FROM pvp_tournament_match WHERE season_id=? ORDER BY round_number DESC, match_id DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(seasonSql)) {
      ps.setInt(1, seasonId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? PvpTournamentStore.readTournamentMatch(rs) : null;
      }
    }
  }
}

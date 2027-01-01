// 【职责】锦标赛赛程、报名、预赛对手与决赛对局。
// 【上下游】对战业务通过当前事务更新轮次、晋级与对手。
// 【不变量】平局、配对、轮次和胜者信息的规则不变。
// 【修改指引】重放赛季切换和完整锦标赛晋级流程。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import org.jfzr.pvp.PvpMatchStore.TournamentEntry;
import org.jfzr.pvp.PvpMatchStore.TournamentMatch;
import org.jfzr.pvp.PvpMatchStore.TournamentSchedule;

final class PvpTournamentStore {
  private PvpTournamentStore() {}

  static TournamentSchedule loadTournamentSchedule(Connection conn, int seasonId) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "pvp_tournament_schedule")) {
      return null;
    }
    String sql = "SELECT season_id,phase,reg_start_at,reg_end_at,prelim_start_at,prelim_end_at,"
        + "finals_start_at,finals_end_at,qualify_win_threshold,current_round,"
        + "winner_character_id,winner_player_name,updated_at "
        + "FROM pvp_tournament_schedule WHERE season_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new TournamentSchedule(
            rs.getInt(1), rs.getString(2), rs.getLong(3), rs.getLong(4),
            rs.getLong(5), rs.getLong(6), rs.getLong(7), rs.getLong(8),
            rs.getInt(9), rs.getInt(10), rs.getInt(11), rs.getString(12), rs.getLong(13));
      }
    }
  }

  static void upsertTournamentSchedule(
      Connection conn, int seasonId, String phase, long regStart, long regEnd,
      int qualifyWins, long now) throws SQLException {
    String sql = "INSERT INTO pvp_tournament_schedule("
        + "season_id,phase,reg_start_at,reg_end_at,qualify_win_threshold,updated_at) "
        + "VALUES(?,?,?,?,?,?) ON CONFLICT(season_id) DO UPDATE SET "
        + "phase=excluded.phase, reg_start_at=excluded.reg_start_at, reg_end_at=excluded.reg_end_at, "
        + "qualify_win_threshold=excluded.qualify_win_threshold, updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      ps.setString(2, phase);
      ps.setLong(3, regStart);
      ps.setLong(4, regEnd);
      ps.setInt(5, Math.max(1, qualifyWins));
      ps.setLong(6, now);
      ps.executeUpdate();
    }
  }

  static void recordScheduleRoundAndWinner(
      Connection conn, int seasonId, int round, int winnerId, String winnerName, long now)
      throws SQLException {
    String sql = "INSERT INTO pvp_tournament_schedule("
        + "season_id,phase,current_round,winner_character_id,winner_player_name,updated_at) "
        + "VALUES(?,?,?,?,?,?) ON CONFLICT(season_id) DO UPDATE SET "
        + "current_round=MAX(current_round, excluded.current_round), "
        + "winner_character_id=CASE WHEN excluded.winner_character_id>0 THEN excluded.winner_character_id ELSE winner_character_id END, "
        + "winner_player_name=CASE WHEN excluded.winner_character_id>0 THEN excluded.winner_player_name ELSE winner_player_name END, "
        + "phase=CASE WHEN excluded.winner_character_id>0 THEN 'ENDED' ELSE phase END, "
        + "updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      ps.setString(2, winnerId > 0 ? "ENDED" : "FINALS");
      ps.setInt(3, round);
      ps.setInt(4, winnerId);
      ps.setString(5, winnerName == null ? "" : winnerName);
      ps.setLong(6, now);
      ps.executeUpdate();
    }
  }

  static TournamentEntry loadTournamentEntry(Connection conn, int seasonId, int characterId)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "pvp_tournament_entry")) {
      return null;
    }
    String sql = "SELECT season_id,character_id,player_name,state,prelim_wins,prelim_losses,"
        + "reward_claimed,finals_round,finals_rank,room_serial,updated_at "
        + "FROM pvp_tournament_entry WHERE season_id=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? readTournamentEntry(rs) : null;
      }
    }
  }

  static TournamentEntry readTournamentEntry(ResultSet rs) throws SQLException {
    return new TournamentEntry(
        rs.getInt(1), rs.getInt(2), rs.getString(3), rs.getString(4),
        rs.getInt(5), rs.getInt(6), rs.getInt(7) != 0,
        rs.getInt(8), rs.getInt(9), rs.getInt(10), rs.getLong(11));
  }

  static void upsertTournamentEntry(
      Connection conn, int seasonId, int characterId, String name, String state, long now)
      throws SQLException {
    String sql = "INSERT INTO pvp_tournament_entry("
        + "season_id,character_id,player_name,state,updated_at) VALUES(?,?,?,?,?) "
        + "ON CONFLICT(season_id,character_id) DO UPDATE SET "
        + "player_name=CASE WHEN excluded.player_name<>'' THEN excluded.player_name ELSE player_name END, "
        + "state=excluded.state, updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      ps.setInt(2, characterId);
      ps.setString(3, name == null ? "" : name);
      ps.setString(4, state);
      ps.setLong(5, now);
      ps.executeUpdate();
    }
  }

  static boolean updateTournamentState(
      Connection conn, int seasonId, int characterId, String expectedState, String nextState,
      int roomSerial, long now) throws SQLException {
    String sql = "UPDATE pvp_tournament_entry SET state=?, room_serial=?, updated_at=? "
        + "WHERE season_id=? AND character_id=? AND state=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, nextState);
      ps.setInt(2, roomSerial);
      ps.setLong(3, now);
      ps.setInt(4, seasonId);
      ps.setInt(5, characterId);
      ps.setString(6, expectedState);
      return ps.executeUpdate() > 0;
    }
  }

  static TournamentEntry findPrelimOpponent(
      Connection conn, int seasonId, int characterId, long accountId) throws SQLException {
    boolean filterAccount = accountId > 0L;
    String sql = filterAccount
        ? "SELECT season_id,character_id,player_name,state,prelim_wins,prelim_losses,"
            + "reward_claimed,finals_round,finals_rank,room_serial,updated_at "
            + "FROM pvp_tournament_entry WHERE season_id=? AND state='PRELIM_MATCHING' "
            + "AND room_serial=0 AND character_id<>? "
            + "AND NOT EXISTS (SELECT 1 FROM game_character gc "
            + "WHERE gc.id=pvp_tournament_entry.character_id AND gc.account_id=?) "
            + "ORDER BY updated_at ASC, character_id ASC LIMIT 1"
        : "SELECT season_id,character_id,player_name,state,prelim_wins,prelim_losses,"
            + "reward_claimed,finals_round,finals_rank,room_serial,updated_at "
            + "FROM pvp_tournament_entry WHERE season_id=? AND state='PRELIM_MATCHING' "
            + "AND room_serial=0 AND character_id<>? "
            + "ORDER BY updated_at ASC, character_id ASC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      ps.setInt(2, characterId);
      if (filterAccount) {
        ps.setLong(3, accountId);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? readTournamentEntry(rs) : null;
      }
    }
  }

  static void setTournamentRoomSerial(
      Connection conn, int seasonId, int characterId, int roomSerial, long now) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE pvp_tournament_entry SET room_serial=?, updated_at=? "
            + "WHERE season_id=? AND character_id=?")) {
      ps.setInt(1, roomSerial);
      ps.setLong(2, now);
      ps.setInt(3, seasonId);
      ps.setInt(4, characterId);
      ps.executeUpdate();
    }
  }

  static List<TournamentEntry> findUnpairedFinalists(Connection conn, int seasonId, int round)
      throws SQLException {
    String sql = "SELECT e.season_id,e.character_id,e.player_name,e.state,e.prelim_wins,"
        + "e.prelim_losses,e.reward_claimed,e.finals_round,e.finals_rank,e.room_serial,e.updated_at "
        + "FROM pvp_tournament_entry e WHERE e.season_id=? AND e.state='QUALIFIED_FINALS' "
        + "AND e.finals_round=? AND NOT EXISTS ("
        + "SELECT 1 FROM pvp_tournament_match m WHERE m.season_id=e.season_id AND m.round_number=? "
        + "AND (m.red_character_id=e.character_id OR m.blue_character_id=e.character_id)) "
        + "ORDER BY e.prelim_wins DESC, e.prelim_losses ASC, e.updated_at ASC, e.character_id ASC";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      ps.setInt(2, round);
      ps.setInt(3, round);
      return OrderedResults.read(ps, (row, pos) -> readTournamentEntry(row));
    }
  }

  static int nextTournamentSlotIndex(Connection conn, int seasonId, int round) throws SQLException {
    String sql = "SELECT COALESCE(MAX(slot_index), -1) + 1 FROM pvp_tournament_match "
        + "WHERE season_id=? AND round_number=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      ps.setInt(2, round);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  static long insertTournamentMatch(
      Connection conn, int seasonId, int round, int slot, int redId, String redName,
      int blueId, String blueName, long now) throws SQLException {
    String sql = "INSERT INTO pvp_tournament_match("
        + "season_id,round_number,slot_index,red_character_id,red_player_name,"
        + "blue_character_id,blue_player_name,state,updated_at) "
        + "VALUES(?,?,?,?,?,?,?,'SCHEDULED',?)";
    try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
      ps.setInt(1, seasonId);
      ps.setInt(2, round);
      ps.setInt(3, slot);
      ps.setInt(4, redId);
      ps.setString(5, redName == null ? "" : redName);
      ps.setInt(6, blueId);
      ps.setString(7, blueName == null ? "" : blueName);
      ps.setLong(8, now);
      ps.executeUpdate();
      try (ResultSet keys = ps.getGeneratedKeys()) {
        return keys.next() ? keys.getLong(1) : 0L;
      }
    }
  }

  static TournamentMatch findActiveFinalsMatchForPlayer(
      Connection conn, int seasonId, int characterId) throws SQLException {
    String sql = "SELECT match_id,season_id,round_number,slot_index,red_character_id,red_player_name,"
        + "blue_character_id,blue_player_name,winner_character_id,winner_player_name,"
        + "red_wins,blue_wins,room_serial,state,started_at,updated_at "
        + "FROM pvp_tournament_match WHERE season_id=? AND state IN ('SCHEDULED','PENDING','IN_ROOM') "
        + "AND (red_character_id=? OR blue_character_id=?) "
        + "ORDER BY round_number DESC, match_id DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      ps.setInt(2, characterId);
      ps.setInt(3, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? readTournamentMatch(rs) : null;
      }
    }
  }

  static TournamentMatch findFinalsMatchByRoom(Connection conn, int roomSerial) throws SQLException {
    String sql = "SELECT match_id,season_id,round_number,slot_index,red_character_id,red_player_name,"
        + "blue_character_id,blue_player_name,winner_character_id,winner_player_name,"
        + "red_wins,blue_wins,room_serial,state,started_at,updated_at "
        + "FROM pvp_tournament_match WHERE room_serial=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? readTournamentMatch(rs) : null;
      }
    }
  }

  static TournamentMatch readTournamentMatch(ResultSet rs) throws SQLException {
    return new TournamentMatch(
        rs.getLong(1), rs.getInt(2), rs.getInt(3), rs.getInt(4),
        rs.getInt(5), rs.getString(6), rs.getInt(7), rs.getString(8),
        rs.getInt(9), rs.getString(10), rs.getInt(11), rs.getInt(12),
        rs.getInt(13), rs.getString(14), rs.getLong(15), rs.getLong(16));
  }
}

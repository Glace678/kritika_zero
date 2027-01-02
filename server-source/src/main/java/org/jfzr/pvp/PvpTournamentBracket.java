// 【职责】初赛积分晋级、决赛配对与冠军落盘。
// 【上游】对战结算在同一 SQLite 事务内调用；不重新开连接。
// 【不变量】同一轮次与次序、平局重赛、唯一冠军与原奖励保持不变。
// 【验证】用普通多角色 SQLite 锦标赛跑晋级、平局、终局、领奖与重启。
package org.jfzr.pvp;

import static org.jfzr.pvp.PvpMatchService.DEFAULT_QUALIFY_WIN_THRESHOLD;
import static org.jfzr.pvp.PvpMatchService.TOURN_QUALIFIED_FINALS;
import static org.jfzr.pvp.PvpMatchService.TOURN_REGISTERED;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;

final class PvpTournamentBracket {
  private PvpTournamentBracket() {}

  static void applyPrelimSettlement(
      Connection conn, int seasonId, int winnerId, int loserId, boolean draw, long now)
      throws SQLException {
    PvpMatchStore.TournamentSchedule schedule = PvpTournamentStore.loadTournamentSchedule(conn, seasonId);
    int threshold = schedule != null && schedule.qualifyWinThreshold() > 0
        ? schedule.qualifyWinThreshold() : DEFAULT_QUALIFY_WIN_THRESHOLD;
    updatePrelimParticipant(conn, seasonId, winnerId, draw ? 0 : 1, 0, threshold, now);
    updatePrelimParticipant(conn, seasonId, loserId, 0, draw ? 0 : 1, threshold, now);
    pairUnpairedFinalists(conn, seasonId, 1, now);
  }

  private static void updatePrelimParticipant(
      Connection conn, int seasonId, int characterId, int winDelta, int lossDelta,
      int threshold, long now) throws SQLException {
    PvpMatchStore.TournamentEntry entry = PvpTournamentStore.loadTournamentEntry(conn, seasonId, characterId);
    if (entry == null) {
      return;
    }
    int nextWins = entry.prelimWins() + winDelta;
    int nextLosses = entry.prelimLosses() + lossDelta;
    boolean qualified = nextWins >= threshold;
    String nextState = qualified ? TOURN_QUALIFIED_FINALS : TOURN_REGISTERED;
    int nextRound = qualified ? Math.max(1, entry.finalsRound()) : entry.finalsRound();
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE pvp_tournament_entry SET prelim_wins=?, prelim_losses=?, state=?, "
            + "finals_round=?, room_serial=0, updated_at=? WHERE season_id=? AND character_id=?")) {
      ps.setInt(1, nextWins);
      ps.setInt(2, nextLosses);
      ps.setString(3, nextState);
      ps.setInt(4, nextRound);
      ps.setLong(5, now);
      ps.setInt(6, seasonId);
      ps.setInt(7, characterId);
      ps.executeUpdate();
    }
  }

  private static void pairUnpairedFinalists(Connection conn, int seasonId, int round, long now)
      throws SQLException {
    List<PvpMatchStore.TournamentEntry> unpaired =
        PvpTournamentStore.findUnpairedFinalists(conn, seasonId, round);
    int slot = PvpTournamentStore.nextTournamentSlotIndex(conn, seasonId, round);
    for (int i = 0; i + 1 < unpaired.size(); i += 2) {
      PvpMatchStore.TournamentEntry red = unpaired.get(i);
      PvpMatchStore.TournamentEntry blue = unpaired.get(i + 1);
      PvpTournamentStore.insertTournamentMatch(
          conn, seasonId, round, slot++, red.characterId(), red.playerName(),
          blue.characterId(), blue.playerName(), now);
    }
    if (unpaired.size() >= 2) {
      PvpTournamentStore.recordScheduleRoundAndWinner(conn, seasonId, round, 0, "", now);
    }
  }

  static void applyFinalsSettlement(
      Connection conn, int roomSerial, int winnerId, int loserId, boolean draw, long now)
      throws SQLException {
    PvpMatchStore.TournamentMatch match = PvpTournamentStore.findFinalsMatchByRoom(conn, roomSerial);
    if (match == null) {
      return;
    }
    if (draw) {
      try (PreparedStatement ps = conn.prepareStatement(
          "UPDATE pvp_tournament_match SET room_serial=0, state='PENDING', updated_at=? "
              + "WHERE match_id=?")) {
        ps.setLong(1, now);
        ps.setLong(2, match.matchId());
        ps.executeUpdate();
      }
      PvpTournamentStore.setTournamentRoomSerial(conn, match.seasonId(), match.redCharacterId(), 0, now);
      PvpTournamentStore.setTournamentRoomSerial(conn, match.seasonId(), match.blueCharacterId(), 0, now);
      return;
    }
    boolean redWon = match.redCharacterId() == winnerId;
    String winnerName = redWon ? match.redPlayerName() : match.bluePlayerName();
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE pvp_tournament_match SET winner_character_id=?, winner_player_name=?, "
            + "red_wins=red_wins+?, blue_wins=blue_wins+?, state='SETTLED', updated_at=? "
            + "WHERE match_id=?")) {
      ps.setInt(1, winnerId);
      ps.setString(2, winnerName);
      ps.setInt(3, redWon ? 1 : 0);
      ps.setInt(4, redWon ? 0 : 1);
      ps.setLong(5, now);
      ps.setLong(6, match.matchId());
      ps.executeUpdate();
    }
    int activeContenders = countQualifiedFinalists(conn, match.seasonId());
    int loserRank = Math.max(2, activeContenders);
    markEliminated(conn, match.seasonId(), loserId, loserRank, now);
    advanceOrCrownWinner(conn, match.seasonId(), match.roundNumber(), winnerId, winnerName, now);
  }

  private static int countQualifiedFinalists(Connection conn, int seasonId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT COUNT(*) FROM pvp_tournament_entry WHERE season_id=? AND state='QUALIFIED_FINALS'")) {
      ps.setInt(1, seasonId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void markEliminated(
      Connection conn, int seasonId, int loserId, int finalsRank, long now) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE pvp_tournament_entry SET state='ELIMINATED', finals_rank=?, room_serial=0, "
            + "updated_at=? WHERE season_id=? AND character_id=?")) {
      ps.setInt(1, finalsRank);
      ps.setLong(2, now);
      ps.setInt(3, seasonId);
      ps.setInt(4, loserId);
      ps.executeUpdate();
    }
  }

  private static void advanceOrCrownWinner(
      Connection conn, int seasonId, int round, int winnerId, String winnerName, long now)
      throws SQLException {
    int remaining = countQualifiedFinalists(conn, seasonId);
    if (remaining <= 1) {
      try (PreparedStatement ps = conn.prepareStatement(
          "UPDATE pvp_tournament_entry SET state='WINNER', finals_rank=1, room_serial=0, "
              + "updated_at=? WHERE season_id=? AND character_id=?")) {
        ps.setLong(1, now);
        ps.setInt(2, seasonId);
        ps.setInt(3, winnerId);
        ps.executeUpdate();
      }
      PvpTournamentStore.recordScheduleRoundAndWinner(conn, seasonId, round, winnerId, winnerName, now);
      return;
    }
    int nextRound = round + 1;
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE pvp_tournament_entry SET finals_round=?, room_serial=0, updated_at=? "
            + "WHERE season_id=? AND character_id=?")) {
      ps.setInt(1, nextRound);
      ps.setLong(2, now);
      ps.setInt(3, seasonId);
      ps.setInt(4, winnerId);
      ps.executeUpdate();
    }
    pairUnpairedFinalists(conn, seasonId, nextRound, now);
  }
}

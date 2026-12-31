// 【模块职责】只读查询 PVP 实时积分板、本局贡献度 MVP 评选与赛后 MVP 快照。
// 【上游入口与下游输出】PvpPacketHandler、PvpMatchService 与 PvpMatchStore 调用；只读查询且不创建任何数据库行。
// 【线程模型与不变量】无状态只读 SQL；缺表或无对局记录时返回空态，绝不构造占位玩家。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更积分板或 MVP 规则后运行 PvpScoringLedgerRegression 与 P12AllWavesRegression。
package org.jfzr.pvp.arena;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.pvp.arena.PvpCombatLedger.MemberTeam;
import org.jfzr.pvp.arena.PvpCombatLedger.RoomState;

public final class PvpScoreBoardQueries {
  public record ScoreBoardEntry(
      int characterId, String playerName, int team, int slotIndex, int kills, int deaths,
      int assists, int currentStreak, int maxStreak, long damageDealt, int roundWins,
      int score, int reviveCount, boolean dead) {}

  public record MvpSnapshot(
      boolean found, int mvpCharacterId, String mvpId, int classId, int winningStreak,
      int winCount, long deltaPoint, boolean rankedGame) {
    public static MvpSnapshot empty() {
      return new MvpSnapshot(false, 0, "", 0, 0, 0, 0L, false);
    }
  }

  private PvpScoreBoardQueries() {}

  public static int resolveMvpCandidate(
      Connection conn, int roomSerial, int winnerId, boolean draw) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "pvp_room_member")) {
      return winnerId;
    }
    List<ScoreBoardEntry> entries = queryRoomBoard(conn, roomSerial);
    if (entries.isEmpty()) {
      return winnerId;
    }
    int winningTeam = findTeamOf(entries, winnerId);
    ScoreBoardEntry best = null;
    long bestScore = Long.MIN_VALUE;
    for (ScoreBoardEntry entry : entries) {
      if (!draw && winningTeam > 0 && entry.team() != winningTeam) {
        continue;
      }
      long contrib = contributionScore(entry);
      if (best == null || isBetterMvp(entry, contrib, best, bestScore, winnerId)) {
        best = entry;
        bestScore = contrib;
      }
    }
    return best != null ? best.characterId() : winnerId;
  }

  public static List<ScoreBoardEntry> loadScoreBoard(Connection conn, int characterId)
      throws SQLException {
    if (characterId <= 0 || !PvpMatchService.hasTable(conn, "pvp_room")
        || !PvpMatchService.hasTable(conn, "pvp_room_member")) {
      return List.of();
    }
    int roomSerial = findLatestRoomForMember(conn, characterId);
    if (roomSerial <= 0) {
      return List.of();
    }
    return queryRoomBoard(conn, roomSerial);
  }

  public static MvpSnapshot loadMvpSnapshot(Connection conn, int characterId) throws SQLException {
    if (characterId <= 0 || !PvpMatchService.hasTable(conn, "pvp_room")
        || !PvpMatchService.hasTable(conn, "pvp_room_member")) {
      return MvpSnapshot.empty();
    }
    int roomSerial = findLatestRoomForMember(conn, characterId);
    if (roomSerial <= 0) {
      return MvpSnapshot.empty();
    }
    MvpSnapshot settled = loadSettledMvp(conn, roomSerial);
    if (settled != null) {
      return settled;
    }
    return loadLiveRoomMvp(conn, roomSerial);
  }

  private static MvpSnapshot loadSettledMvp(Connection conn, int roomSerial) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "pvp_match_history")) {
      return null;
    }
    String sql = "SELECT h.mvp_id, h.winner_id, h.loser_id, h.winner_rating_before, "
        + "h.winner_rating_after, h.loser_rating_before, h.loser_rating_after, r.is_ranked, "
        + "h.season_id "
        + "FROM pvp_match_history h JOIN pvp_room r ON r.room_serial=h.room_serial "
        + "WHERE h.room_serial=? AND r.state='SETTLED' ORDER BY h.match_id DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        int winnerId = rs.getInt(2);
        int loserId = rs.getInt(3);
        int mvpId = rs.getInt(1) > 0 ? rs.getInt(1) : winnerId;
        boolean ranked = rs.getInt(8) != 0;
        int historySeasonId = rs.getInt(9);
        int seasonId = historySeasonId > 0 ? historySeasonId : PvpMatchService.activeSeasonId(conn);
        long delta = mvpId == loserId
            ? Math.max(0L, (long) (rs.getInt(7) - rs.getInt(6)))
            : Math.max(0L, (long) (rs.getInt(5) - rs.getInt(4)));
        return assembleMvpSnapshot(conn, roomSerial, seasonId, mvpId, delta, ranked);
      }
    }
  }

  private static MvpSnapshot loadLiveRoomMvp(Connection conn, int roomSerial) throws SQLException {
    RoomState room = PvpCombatLedger.loadRoomState(conn, roomSerial);
    if (room == null) {
      return MvpSnapshot.empty();
    }
    int mvpId = resolveMvpCandidate(conn, roomSerial, 0, true);
    if (mvpId <= 0) {
      return MvpSnapshot.empty();
    }
    int seasonId = PvpMatchService.activeSeasonId(conn);
    return assembleMvpSnapshot(conn, roomSerial, seasonId, mvpId, 0L, room.ranked());
  }

  private static MvpSnapshot assembleMvpSnapshot(
      Connection conn, int roomSerial, int seasonId, int mvpId, long deltaPoint, boolean ranked)
      throws SQLException {
    MemberTeam member = PvpCombatLedger.loadMember(conn, roomSerial, mvpId);
    String name = member != null ? member.playerName() : "";
    int[] ratingStats = loadPlayerRatingStats(conn, seasonId, mvpId);
    int winningStreak = ratingStats[0];
    int winCount = ratingStats[1];
    if (!ranked && winningStreak == 0) {
      winningStreak = loadMemberMaxStreak(conn, roomSerial, mvpId);
    }
    int classId = loadCharacterClassId(conn, mvpId);
    return new MvpSnapshot(true, mvpId, name, classId, winningStreak, winCount, deltaPoint, ranked);
  }

  private static List<ScoreBoardEntry> queryRoomBoard(Connection conn, int roomSerial)
      throws SQLException {
    boolean hasStats = PvpMatchService.hasTable(conn, "pvp_match_member_stats");
    String sql = hasStats
        ? "SELECT m.character_id, m.player_name, m.team, m.slot_index, "
            + "COALESCE(s.kills, m.kills, 0), COALESCE(s.deaths, m.deaths, 0), "
            + "COALESCE(s.assists, 0), COALESCE(s.current_streak, 0), COALESCE(s.max_streak, 0), "
            + "COALESCE(s.damage_dealt, 0), COALESCE(s.round_wins, 0), m.score, "
            + "COALESCE(s.revive_count, 0), COALESCE(s.last_death_ms, 0) "
            + "FROM pvp_room_member m LEFT JOIN pvp_match_member_stats s "
            + "ON s.room_serial=m.room_serial AND s.character_id=m.character_id "
            + "WHERE m.room_serial=? ORDER BY m.team ASC, m.score DESC, "
            + "COALESCE(s.kills, m.kills, 0) DESC, COALESCE(s.damage_dealt, 0) DESC, "
            + "m.slot_index ASC, m.character_id ASC"
        : "SELECT character_id, player_name, team, slot_index, kills, deaths, "
            + "0, 0, 0, 0, 0, score, 0, 0 FROM pvp_room_member "
            + "WHERE room_serial=? ORDER BY team ASC, score DESC, kills DESC, slot_index ASC, character_id ASC";
    List<ScoreBoardEntry> rows = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          rows.add(new ScoreBoardEntry(
              rs.getInt(1), rs.getString(2), rs.getInt(3), rs.getInt(4),
              rs.getInt(5), rs.getInt(6), rs.getInt(7), rs.getInt(8), rs.getInt(9),
              rs.getLong(10), rs.getInt(11), rs.getInt(12), rs.getInt(13), rs.getLong(14) > 0L));
        }
      }
    }
    return List.copyOf(rows);
  }

  private static int findLatestRoomForMember(Connection conn, int characterId) throws SQLException {
    String sql = "SELECT r.room_serial FROM pvp_room r "
        + "JOIN pvp_room_member m ON m.room_serial=r.room_serial "
        + "WHERE m.character_id=? ORDER BY CASE WHEN r.state='PLAYING' THEN 0 "
        + "WHEN r.state='SETTLED' THEN 1 ELSE 2 END, r.room_serial DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int[] loadPlayerRatingStats(Connection conn, int seasonId, int characterId)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "pvp_player_rating")) {
      return new int[] {0, 0};
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT streak, wins FROM pvp_player_rating WHERE season_id=? AND character_id=?")) {
      ps.setInt(1, seasonId);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? new int[] {Math.max(0, rs.getInt(1)), Math.max(0, rs.getInt(2))}
            : new int[] {0, 0};
      }
    }
  }

  private static int loadMemberMaxStreak(Connection conn, int roomSerial, int characterId)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "pvp_match_member_stats")) {
      return 0;
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT max_streak FROM pvp_match_member_stats WHERE room_serial=? AND character_id=?")) {
      ps.setInt(1, roomSerial);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Math.max(0, rs.getInt(1)) : 0;
      }
    }
  }

  private static int loadCharacterClassId(Connection conn, int characterId) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "game_character")) {
      return 0;
    }
    String column = resolveClassColumn(conn);
    if (column == null) {
      return 0;
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT " + column + " FROM game_character WHERE id=?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static String resolveClassColumn(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("PRAGMA table_info(game_character)")) {
      while (rs.next()) {
        String name = rs.getString("name");
        if ("class_type".equalsIgnoreCase(name) || "class_id".equalsIgnoreCase(name)) {
          return name;
        }
      }
      return null;
    }
  }

  private static int findTeamOf(List<ScoreBoardEntry> entries, int characterId) {
    for (ScoreBoardEntry entry : entries) {
      if (entry.characterId() == characterId) {
        return entry.team();
      }
    }
    return 0;
  }

  private static long contributionScore(ScoreBoardEntry e) {
    return e.kills() * 1000L + e.roundWins() * 1000L + e.assists() * 300L
        + e.maxStreak() * 100L + (e.damageDealt() / 100L) - e.deaths() * 100L;
  }

  private static boolean isBetterMvp(
      ScoreBoardEntry candidate, long candScore, ScoreBoardEntry best, long bestScore,
      int winnerId) {
    if (candScore != bestScore) {
      return candScore > bestScore;
    }
    if (candidate.kills() != best.kills()) {
      return candidate.kills() > best.kills();
    }
    if (candidate.damageDealt() != best.damageDealt()) {
      return candidate.damageDealt() > best.damageDealt();
    }
    boolean candIsWinner = candidate.characterId() == winnerId;
    boolean bestIsWinner = best.characterId() == winnerId;
    if (candIsWinner != bestIsWinner) {
      return candIsWinner;
    }
    return candidate.characterId() < best.characterId();
  }
}

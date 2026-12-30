// 【模块职责】从竞技数据库读取排行榜、本人积分和对局历史，不创建玩家记录。
// 【上游入口与下游输出】大厅和服务查询共用实际评分；个人积分独立于榜单页长。
// 【线程模型与不变量】读取不加写锁；榜单页数与个人摘要来自同一 SQLite 语句。
// 【安全修改指南】榜单展示顺序与既有积分规则保持不变，未参与玩家的积分及段位为零。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.PvpMatchService.MatchHistoryRow;
import org.jfzr.pvp.PvpMatchService.PvpRankRow;

final class PvpMatchViews {
  private static final int PACKET_PAGE_SIZE = 100;
  private static final int TOURN_RANK_STRUCT_TYPE16 = 4822;
  private static final int TOURN_WIN_POINT_PER_WIN = 100;

  record Summary(int shown, int rating, int grade) {}

  record TournamentRankEntry(
      int rank, int characterId, String playerName, String state,
      int prelimWins, int prelimLosses, int prelimKills, int prelimDeaths,
      int finalsRound, int finalsRank, int roomSerial) {}

  private PvpMatchViews() {}

  static Summary summary(P12WaveStateDao dao, int player) {
    String sql = "SELECT (SELECT count(*) FROM (SELECT 1 FROM pvp_player_rating LIMIT ?)), "
        + "(SELECT rating FROM pvp_player_rating WHERE character_id=?)";
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "pvp_player_rating")) {
        return new Summary(0, 0, 0);
      }
      try (PreparedStatement query = conn.prepareStatement(sql)) {
        query.setInt(1, PACKET_PAGE_SIZE);
        query.setInt(2, player);
        return readSummary(query);
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read PvP lobby ranking", failure);
    }
  }

  private static Summary readSummary(PreparedStatement query) throws SQLException {
    try (ResultSet row = query.executeQuery()) {
      row.next();
      int rawRating = row.getInt(2);
      if (row.wasNull()) {
        return new Summary(row.getInt(1), 0, 0);
      }
      int rating = Math.max(0, rawRating);
      return new Summary(row.getInt(1), rating, PvpMatchService.gradeForRating(rating));
    }
  }

  static List<PvpRankRow> leaderboard(P12WaveStateDao dao, int limit) {
    if (dao == null || limit <= 0) {
      return List.of();
    }
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "pvp_player_rating")) {
        return List.of();
      }
      String sql = "SELECT character_id, player_name, rating, wins, losses, draws, streak, tier "
          + "FROM pvp_player_rating ORDER BY rating DESC, wins DESC, character_id ASC LIMIT ?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, Math.min(200, limit));
        return OrderedResults.read(ps, (row, rank) -> {
          int rating = Math.max(0, row.getInt(3));
          return new PvpRankRow(rank, row.getInt(1), row.getString(2), rating,
              row.getInt(4), row.getInt(5), row.getInt(6), row.getInt(7),
              row.getString(8), PvpMatchService.gradeForRating(rating));
        });
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load PvP leaderboard", failure);
    }
  }

  static List<MatchHistoryRow> history(P12WaveStateDao dao, int characterId, int limit) {
    if (dao == null || limit <= 0) {
      return List.of();
    }
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "pvp_match_history")) {
        return List.of();
      }
      String sql = "SELECT match_id,room_serial,season_id,mode,winner_id,loser_id,is_draw,"
          + "winner_rating_before,winner_rating_after,loser_rating_before,loser_rating_after,settled_at "
          + "FROM pvp_match_history WHERE winner_id=? OR loser_id=? ORDER BY match_id DESC LIMIT ?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, characterId);
        ps.setInt(2, characterId);
        ps.setInt(3, Math.min(100, limit));
        return OrderedResults.read(ps, (row, ordinal) -> new MatchHistoryRow(
            row.getLong(1), row.getInt(2), row.getInt(3), row.getString(4),
            row.getInt(5), row.getInt(6), row.getInt(7) != 0, row.getInt(8), row.getInt(9),
            row.getInt(10), row.getInt(11), row.getLong(12)));
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load PvP match history", failure);
    }
  }

  static void fillTournamentParticipation(
      P12WaveStateDao dao, int seasonId, int characterId, Map<String, Object> overrides) {
    long prelimRank = 0L;
    long finalsRank = 0L;
    boolean prelimActive = false;
    boolean eliminatedFinals = false;
    boolean cancelled = false;
    try (Connection conn = dao.database().open()) {
      boolean schedCancelled = isScheduleCancelled(conn, seasonId);
      if (PvpMatchService.hasTable(conn, "pvp_tournament_entry")) {
        List<TournamentRankEntry> entries = loadTournamentRankings(conn, seasonId, false);
        for (TournamentRankEntry row : entries) {
          if (row.characterId() == characterId) {
            prelimRank = row.rank();
            finalsRank = Math.max(0, row.finalsRank());
            prelimActive = PvpMatchService.TOURN_PRELIM_MATCHING.equals(row.state());
            eliminatedFinals = PvpMatchService.TOURN_ELIMINATED.equals(row.state());
            break;
          }
        }
        PvpMatchStore.TournamentEntry self =
            PvpMatchStore.loadTournamentEntry(conn, seasonId, characterId);
        cancelled = schedCancelled
            || (self != null && PvpMatchService.TOURN_CANCELLED.equals(self.state()));
      } else {
        cancelled = schedCancelled;
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load tournament participation info", failure);
    }
    overrides.put("PreliminaryRank", prelimRank);
    overrides.put("FinalsRank", finalsRank);
    overrides.put("IsPreliminaryActive", prelimActive);
    overrides.put("IsEliminatedFinals", eliminatedFinals);
    overrides.put("IsTournamentCancel", cancelled);
    overrides.put("Result", 0);
  }

  static void fillTournamentRankingInfo(
      P12WaveStateDao dao, int seasonId, int characterId, Map<String, Object> overrides) {
    List<TournamentRankEntry> entries = queryTournamentRankings(dao, seasonId, false);
    List<byte[]> topItems = new ArrayList<>(Math.min(entries.size(), PACKET_PAGE_SIZE));
    TournamentRankEntry self = null;
    for (TournamentRankEntry entry : entries) {
      if (topItems.size() < PACKET_PAGE_SIZE) {
        topItems.add(encodeTournamentRankEntry(entry));
      }
      if (entry.characterId() == characterId) {
        self = entry;
      }
    }
    overrides.put("TournamentTopRankList",
        ContainerPayload.arrayOf(topItems, TOURN_RANK_STRUCT_TYPE16));
    overrides.put("RankNumber", self == null ? 0L : (long) self.rank());
    overrides.put("OidPlayer", self == null ? 0L : (long) self.characterId());
    overrides.put("PlayerId", self == null ? "" : self.playerName());
    overrides.put("Class", 0);
    overrides.put("IsOverCome", false);
    overrides.put("WinPoint", self == null ? 0L : (long) self.prelimWins() * TOURN_WIN_POINT_PER_WIN);
    overrides.put("WinCount", self == null ? 0L : (long) self.prelimWins());
    overrides.put("LoseCount", self == null ? 0L : (long) self.prelimLosses());
    overrides.put("KillCount", self == null ? 0L : (long) self.prelimKills());
    overrides.put("DeathCount", self == null ? 0L : (long) self.prelimDeaths());
    overrides.put("IsHack", false);
    overrides.put("TotalCount", (long) entries.size());
    overrides.put("Result", 0);
  }

  static void fillTournamentRankingList(
      P12WaveStateDao dao, int seasonId, int listType, Map<String, Object> overrides) {
    List<TournamentRankEntry> entries = queryTournamentRankings(dao, seasonId, false);
    List<TournamentRankEntry> finalists = queryTournamentRankings(dao, seasonId, true);
    List<Map.Entry<byte[], byte[]>> finalMap = new ArrayList<>(finalists.size());
    for (int i = 0; i < finalists.size(); i++) {
      TournamentRankEntry row = finalists.get(i);
      long key = row.finalsRank() > 0 ? row.finalsRank() : (i + 1L);
      finalMap.add(Map.entry(
          new PacketWriter().u32(key).toByteArray(),
          RoleListBuilder.wstr(row.playerName())));
    }
    List<byte[]> prevItems = new ArrayList<>(entries.size());
    for (TournamentRankEntry entry : entries) {
      prevItems.add(encodeTournamentRankEntry(entry));
    }
    overrides.put("FinalPlayerList", ContainerPayload.mapOf(finalMap));
    overrides.put("PrevRankList", ContainerPayload.arrayOf(prevItems, TOURN_RANK_STRUCT_TYPE16));
    overrides.put("TotalCount", (long) entries.size());
    overrides.put("RankingListType", listType);
    overrides.put("Result", 0);
  }

  static void fillTournamentFinalsInfo(
      P12WaveStateDao dao, int seasonId, Map<String, Object> overrides) {
    List<TournamentRankEntry> finalists = queryTournamentRankings(dao, seasonId, true);
    List<byte[]> playerInfos = new ArrayList<>(finalists.size());
    for (TournamentRankEntry entry : finalists) {
      playerInfos.add(encodeTournamentRankEntry(entry));
    }
    long round = queryCurrentFinalsRound(dao, seasonId);
    overrides.put("PlayerInfos", ContainerPayload.arrayOf(playerInfos, TOURN_RANK_STRUCT_TYPE16));
    overrides.put("Round", round);
    overrides.put("TotalCount", (long) finalists.size());
    overrides.put("Result", 0);
  }

  static void fillTournamentMatchList(
      P12WaveStateDao dao, int seasonId, Map<String, Object> overrides) {
    List<PvpMatchStore.TournamentMatch> matches = queryTournamentMatches(dao, seasonId);
    List<Map.Entry<byte[], byte[]>> entries = new ArrayList<>(matches.size());
    for (PvpMatchStore.TournamentMatch match : matches) {
      long key = (long) match.roundNum() * 100L + match.slotIndex();
      entries.add(Map.entry(
          new PacketWriter().u32(key).toByteArray(),
          encodeTournamentMatch(match)));
    }
    boolean prev = isScheduleEnded(dao, seasonId) && !matches.isEmpty();
    overrides.put("FinalsTournamentInfo", ContainerPayload.mapOf(entries));
    overrides.put("IsPrevMatchList", prev);
    overrides.put("TotalCount", (long) matches.size());
    overrides.put("Result", 0);
  }

  static void fillTournamentFinalsRoomInfo(
      P12WaveStateDao dao, int seasonId, int characterId, Map<String, Object> overrides) {
    PvpMatchStore.TournamentMatch match = queryFinalsRoomMatch(dao, seasonId, characterId);
    List<Map.Entry<byte[], byte[]>> winCounts = new ArrayList<>();
    long startTime = 0L;
    long roomNumber = 0L;
    long round = 0L;
    if (match != null) {
      winCounts.add(Map.entry(
          RoleListBuilder.wstr(match.redPlayerName()),
          new PacketWriter().u32(match.redWins()).toByteArray()));
      winCounts.add(Map.entry(
          RoleListBuilder.wstr(match.bluePlayerName()),
          new PacketWriter().u32(match.blueWins()).toByteArray()));
      startTime = match.startTime();
      roomNumber = match.roomSerial();
      round = match.roundNum();
    }
    overrides.put("PlayerWinCountList", ContainerPayload.mapOf(winCounts));
    overrides.put("StartTime", startTime);
    overrides.put("RoomNumber", roomNumber);
    overrides.put("Round", round);
    overrides.put("TotalCount", (long) winCounts.size());
    overrides.put("Result", 0);
  }

  static void fillTournamentFinalPlayerIds(
      P12WaveStateDao dao, int seasonId, Map<String, Object> overrides) {
    List<TournamentRankEntry> finalists = queryTournamentRankings(dao, seasonId, true);
    String first = finalists.isEmpty() ? "" : finalists.get(0).playerName();
    String second = finalists.size() < 2 ? "" : finalists.get(1).playerName();
    overrides.put("key", first);
    overrides.put("value", second);
    overrides.put("TotalCount", (long) finalists.size());
    overrides.put("Result", 0);
  }

  static void fillTournamentWinner(
      P12WaveStateDao dao, int seasonId, Map<String, Object> overrides) {
    String winnerName = "";
    try (Connection conn = dao.database().open()) {
      if (PvpMatchService.hasTable(conn, "pvp_tournament_entry")) {
        try (PreparedStatement ps = conn.prepareStatement(
            "SELECT player_name FROM pvp_tournament_entry "
                + "WHERE season_id=? AND state='WINNER' ORDER BY updated_at DESC LIMIT 1")) {
          ps.setInt(1, seasonId);
          try (ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
              winnerName = rs.getString(1);
            }
          }
        }
      }
      if (winnerName.isEmpty() && PvpMatchService.hasTable(conn, "pvp_tournament_schedule")) {
        PvpMatchStore.TournamentSchedule sched = PvpMatchStore.loadTournamentSchedule(conn, seasonId);
        if (sched.winnerId() > 0 && sched.winnerName() != null) {
          winnerName = sched.winnerName();
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load tournament winner", failure);
    }
    overrides.put("WinnerPlayerId", winnerName);
    overrides.put("TotalCount", winnerName.isEmpty() ? 0L : 1L);
    overrides.put("Result", 0);
  }

  static ContainerPayload encodeRoomMembers(List<PvpMatchStore.RoomMemberRow> members) {
    if (members == null || members.isEmpty()) {
      return ContainerPayload.arrayOf(List.of(), 0);
    }
    List<byte[]> items = new ArrayList<>(members.size());
    for (PvpMatchStore.RoomMemberRow m : members) {
      PacketWriter w = new PacketWriter()
          .u64(m.characterId())
          .bytes(RoleListBuilder.wstr(m.playerName()))
          .u32(m.team())
          .u32(m.slotIndex())
          .u8(m.ready() ? 1 : 0);
      items.add(w.toByteArray());
    }
    return ContainerPayload.arrayOf(items, 0);
  }

  private static byte[] encodeTournamentRankEntry(TournamentRankEntry entry) {
    long winPoint = (long) entry.prelimWins() * TOURN_WIN_POINT_PER_WIN;
    return new PacketWriter()
        .u32(entry.rank())
        .u64(entry.characterId())
        .bytes(RoleListBuilder.wstr(entry.playerName()))
        .u32(0L)
        .u8(0)
        .u32(winPoint)
        .u32(entry.prelimWins())
        .u32(entry.prelimLosses())
        .u32(entry.prelimKills())
        .u32(entry.prelimDeaths())
        .u8(0)
        .toByteArray();
  }

  private static byte[] encodeTournamentMatch(PvpMatchStore.TournamentMatch match) {
    return new PacketWriter()
        .u32(match.roundNum())
        .u32(match.slotIndex())
        .u64(match.redCharacterId())
        .bytes(RoleListBuilder.wstr(match.redPlayerName()))
        .u64(match.blueCharacterId())
        .bytes(RoleListBuilder.wstr(match.bluePlayerName()))
        .u32(match.redWins())
        .u32(match.blueWins())
        .u64(match.winnerId())
        .u32(match.roomSerial())
        .toByteArray();
  }

  private static List<TournamentRankEntry> queryTournamentRankings(
      P12WaveStateDao dao, int seasonId, boolean finalsOnly) {
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "pvp_tournament_entry")) {
        return List.of();
      }
      return loadTournamentRankings(conn, seasonId, finalsOnly);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load tournament rankings", failure);
    }
  }

  private static List<TournamentRankEntry> loadTournamentRankings(
      Connection conn, int seasonId, boolean finalsOnly) throws SQLException {
    String sql = finalsOnly
        ? "SELECT character_id,player_name,state,prelim_wins,prelim_losses,prelim_kills,"
            + "prelim_deaths,finals_round,finals_rank,room_serial FROM pvp_tournament_entry "
            + "WHERE season_id=? AND state IN ('QUALIFIED_FINALS','ELIMINATED','WINNER') "
            + "ORDER BY CASE WHEN finals_rank>0 THEN finals_rank ELSE 999 END ASC, "
            + "finals_round DESC, prelim_wins DESC, character_id ASC LIMIT ?"
        : "SELECT character_id,player_name,state,prelim_wins,prelim_losses,prelim_kills,"
            + "prelim_deaths,finals_round,finals_rank,room_serial FROM pvp_tournament_entry "
            + "WHERE season_id=? AND state<>'CANCELLED' "
            + "ORDER BY prelim_wins DESC, prelim_losses ASC, prelim_kills DESC, character_id ASC LIMIT ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      ps.setInt(2, PACKET_PAGE_SIZE);
      return OrderedResults.read(ps, (row, rank) -> new TournamentRankEntry(
          rank, row.getInt(1), row.getString(2), row.getString(3),
          row.getInt(4), row.getInt(5), row.getInt(6), row.getInt(7),
          row.getInt(8), row.getInt(9), row.getInt(10)));
    }
  }

  private static long queryCurrentFinalsRound(P12WaveStateDao dao, int seasonId) {
    try (Connection conn = dao.database().open()) {
      long round = 0L;
      if (PvpMatchService.hasTable(conn, "pvp_tournament_match")) {
        try (PreparedStatement ps = conn.prepareStatement(
            "SELECT COALESCE(MAX(round_num), 0) FROM pvp_tournament_match WHERE season_id=?")) {
          ps.setInt(1, seasonId);
          try (ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
              round = rs.getLong(1);
            }
          }
        }
      }
      if (round == 0L && PvpMatchService.hasTable(conn, "pvp_tournament_schedule")) {
        round = PvpMatchStore.loadTournamentSchedule(conn, seasonId).currentRound();
      }
      return round;
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load tournament finals round", failure);
    }
  }

  private static List<PvpMatchStore.TournamentMatch> queryTournamentMatches(
      P12WaveStateDao dao, int seasonId) {
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "pvp_tournament_match")) {
        return List.of();
      }
      String sql = "SELECT match_id,season_id,round_num,slot_index,red_character_id,red_player_name,"
          + "blue_character_id,blue_player_name,red_wins,blue_wins,winner_id,room_serial,start_time "
          + "FROM pvp_tournament_match WHERE season_id=? ORDER BY round_num ASC, slot_index ASC LIMIT ?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, seasonId);
        ps.setInt(2, PACKET_PAGE_SIZE);
        return OrderedResults.read(ps, (row, idx) -> PvpMatchStore.readTournamentMatch(row));
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load tournament match list", failure);
    }
  }

  private static PvpMatchStore.TournamentMatch queryFinalsRoomMatch(
      P12WaveStateDao dao, int seasonId, int characterId) {
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "pvp_tournament_match")) {
        return null;
      }
      PvpMatchStore.TournamentMatch own =
          PvpMatchStore.findActiveTournamentMatch(conn, seasonId, characterId);
      if (own != null) {
        return own;
      }
      String sql = "SELECT match_id,season_id,round_num,slot_index,red_character_id,red_player_name,"
          + "blue_character_id,blue_player_name,red_wins,blue_wins,winner_id,room_serial,start_time "
          + "FROM pvp_tournament_match WHERE season_id=? ORDER BY winner_id ASC, round_num DESC, match_id DESC LIMIT 1";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, seasonId);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? PvpMatchStore.readTournamentMatch(rs) : null;
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load tournament finals room info", failure);
    }
  }

  private static boolean isScheduleCancelled(Connection conn, int seasonId) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "pvp_tournament_schedule")) {
      return false;
    }
    PvpMatchStore.TournamentSchedule sched = PvpMatchStore.loadTournamentSchedule(conn, seasonId);
    return sched.cancelled() || "CANCELLED".equals(sched.phase());
  }

  private static boolean isScheduleEnded(P12WaveStateDao dao, int seasonId) {
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "pvp_tournament_schedule")) {
        return false;
      }
      return "ENDED".equals(PvpMatchStore.loadTournamentSchedule(conn, seasonId).phase());
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load tournament schedule state", failure);
    }
  }
}

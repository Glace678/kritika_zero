// 将当季资格、排名与决赛投影为已有竞技场响应，不修改赛事状态。
package org.jfzr.pvp;

import static org.jfzr.pvp.PvpMatchViews.PACKET_PAGE_SIZE;
import static org.jfzr.pvp.PvpMatchViews.PLAYER_INFO_TYPE16;
import static org.jfzr.pvp.PvpMatchViews.TOURN_RANK_ELEM_TYPE16;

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
import org.jfzr.pvp.PvpMatchService.FinalsRoomJoinResult;
import org.jfzr.pvp.PvpMatchStore.TournamentEntry;
import org.jfzr.pvp.PvpMatchStore.TournamentMatch;
import org.jfzr.pvp.PvpMatchStore.TournamentSchedule;
import org.jfzr.pvp.PvpMatchViews.RoomSnapshot;

final class PvpTournamentViews {
  private PvpTournamentViews() {}

  static void populateFinalsRoomJoinOverrides(
      FinalsRoomJoinResult result, String fallbackName, Map<String, Object> overrides) {
    if (result == null || !result.success() || result.room() == null || result.match() == null) {
      overrides.put("Result", result == null ? 1 : result.resultCode());
      overrides.put("RoomSerial", 0);
      overrides.put("RoomNumber", 0L);
      overrides.put("RoomName", "");
      overrides.put("PlayerList", ContainerPayload.arrayOf(List.of(), PLAYER_INFO_TYPE16));
      overrides.put("StaticEntryList", ContainerPayload.mapOf(List.of()));
      overrides.put("IsCreate", false);
      return;
    }
    RoomSnapshot room = result.room();
    TournamentMatch match = result.match();
    String realMap = room.realMapId() == null || room.realMapId().isBlank()
        ? room.mapId() : room.realMapId();
    overrides.put("Result", 0);
    overrides.put("RoomSerial", room.roomSerial());
    overrides.put("RoomNumber", (long) room.roomSerial());
    overrides.put("RoomName", room.roomName());
    overrides.put("IsSecret", room.isSecret());
    overrides.put("IsPlaying", room.isPlaying());
    overrides.put("RequestEntry", false);
    overrides.put("RedTeamScore", (long) room.redScore());
    overrides.put("BlueTeamScore", (long) room.blueScore());
    overrides.put("BattleType", room.battleType());
    overrides.put("FightEndScore", (long) room.fightEndScore());
    overrides.put("RoomMaxPlayerCount", (long) room.maxPlayers());
    overrides.put("RoomMaxTeamPlayerCount", (long) Math.max(1, room.maxPlayers() / 2));
    overrides.put("JoinPlayerCount", (long) room.members().size());
    overrides.put("TotalPlayerCount", (long) room.members().size());
    overrides.put("IsRankGame", room.isRanked());
    overrides.put("MapId", room.mapId());
    overrides.put("RealMapId", realMap);
    overrides.put("PlayerList", PvpRoomWire.encodePlayerList(room));
    overrides.put("PlayerId", fallbackName == null ? "" : fallbackName);
    overrides.put("WinCount", (long) Math.max(0, result.playerWinCount()));
    overrides.put("Type", 0);
    overrides.put("StaticEntryList", ContainerPayload.mapOf(List.of()));
    overrides.put("RedTeamTournamentWinCount", (long) match.redWins());
    overrides.put("BlueTeamTournamentWinCount", (long) match.blueWins());
    overrides.put("IsCreate", result.created());
  }

  static void populateTournamentParticipationInfo(
      P12WaveStateDao dao, int seasonId, int characterId, Map<String, Object> overrides) {
    long prelimRank = 0L;
    long finalsRank = 0L;
    boolean prelimActive = false;
    boolean eliminatedFinals = false;
    boolean tournCancel = false;
    try (Connection conn = dao.database().open()) {
      TournamentSchedule schedule = PvpTournamentStore.loadTournamentSchedule(conn, seasonId);
      if (schedule != null && "CANCELLED".equals(schedule.phase())) {
        tournCancel = true;
      }
      List<TournamentEntry> ranked = PvpTournamentQueries.loadRankedEntries(conn, seasonId, PACKET_PAGE_SIZE);
      TournamentEntry self = PvpTournamentQueries.loadEntryReadOnly(conn, seasonId, characterId);
      if (self != null) {
        prelimRank = findRankInList(ranked, characterId);
        if (self.finalsRank() > 0) {
          finalsRank = self.finalsRank();
        } else if (PvpMatchService.TOURN_WINNER.equals(self.state())) {
          finalsRank = 1L;
        }
        prelimActive = PvpMatchService.TOURN_REGISTERED.equals(self.state())
            || PvpMatchService.TOURN_PRELIM_MATCHING.equals(self.state());
        eliminatedFinals = PvpMatchService.TOURN_ELIMINATED.equals(self.state());
        tournCancel = tournCancel || PvpMatchService.TOURN_CANCELLED.equals(self.state());
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load tournament participation info", failure);
    }
    overrides.put("PreliminaryRank", prelimRank);
    overrides.put("FinalsRank", finalsRank);
    overrides.put("IsPreliminaryActive", prelimActive);
    overrides.put("IsEliminatedFinals", eliminatedFinals);
    overrides.put("IsTournamentCancel", tournCancel);
    overrides.put("Result", 0);
  }

  static void populateTournamentRankingInfo(
      P12WaveStateDao dao, int seasonId, int characterId, Map<String, Object> overrides) {
    List<TournamentEntry> ranked;
    try (Connection conn = dao.database().open()) {
      ranked = PvpTournamentQueries.loadRankedEntries(conn, seasonId, PACKET_PAGE_SIZE);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load tournament ranking info", failure);
    }
    List<byte[]> items = encodeRankItems(ranked);
    overrides.put("TournamentTopRankList", ContainerPayload.arrayOf(items, TOURN_RANK_ELEM_TYPE16));
    overrides.put("TotalCount", (long) ranked.size());
    int myRank = findRankInList(ranked, characterId);
    TournamentEntry mine = myRank > 0 ? ranked.get(myRank - 1) : null;
    overrides.put("RankNumber", (long) myRank);
    overrides.put("OidPlayer", mine == null ? 0L : (long) mine.characterId());
    overrides.put("PlayerId", mine == null ? "" : mine.playerName());
    overrides.put("Class", 0);
    overrides.put("IsOverCome", false);
    overrides.put("WinPoint", mine == null ? 0L : mine.prelimWins() * 100L);
    overrides.put("WinCount", mine == null ? 0L : (long) mine.prelimWins());
    overrides.put("LoseCount", mine == null ? 0L : (long) mine.prelimLosses());
    overrides.put("KillCount", mine == null ? 0L : (long) mine.prelimWins());
    overrides.put("DeathCount", mine == null ? 0L : (long) mine.prelimLosses());
    overrides.put("IsHack", false);
    overrides.put("Result", 0);
  }

  static void populateTournamentRankingList(
      P12WaveStateDao dao, int seasonId, Map<String, Object> overrides) {
    List<TournamentEntry> ranked;
    List<TournamentEntry> finalists;
    try (Connection conn = dao.database().open()) {
      ranked = PvpTournamentQueries.loadRankedEntries(conn, seasonId, PACKET_PAGE_SIZE);
      finalists = PvpTournamentQueries.loadFinalistEntries(conn, seasonId);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load tournament ranking list", failure);
    }
    List<Map.Entry<byte[], byte[]>> finalMap = new ArrayList<>(finalists.size());
    for (int i = 0; i < finalists.size(); i++) {
      TournamentEntry e = finalists.get(i);
      int key = e.finalsRank() > 0 ? e.finalsRank() : (i + 1);
      finalMap.add(Map.entry(
          new PacketWriter().u32(key).toByteArray(),
          RoleListBuilder.wstr(e.playerName())));
    }
    overrides.put("FinalPlayerList", ContainerPayload.mapOf(finalMap));
    overrides.put("PrevRankList", ContainerPayload.arrayOf(encodeRankItems(ranked), TOURN_RANK_ELEM_TYPE16));
    overrides.put("TotalCount", (long) ranked.size());
    overrides.put("RankingListType", 0);
    overrides.put("Result", 0);
  }

  static void populateTournamentFinalsInfo(
      P12WaveStateDao dao, int seasonId, Map<String, Object> overrides) {
    List<TournamentEntry> finalists;
    int round = 0;
    try (Connection conn = dao.database().open()) {
      finalists = PvpTournamentQueries.loadFinalistEntries(conn, seasonId);
      round = PvpTournamentQueries.loadCurrentFinalsRound(conn, seasonId);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load tournament finals info", failure);
    }
    overrides.put("PlayerInfos", ContainerPayload.arrayOf(encodeRankItems(finalists), TOURN_RANK_ELEM_TYPE16));
    overrides.put("Round", (long) round);
    overrides.put("TotalCount", (long) finalists.size());
    overrides.put("Result", 0);
  }

  static void populateTournamentMatchList(
      P12WaveStateDao dao, int seasonId, Map<String, Object> overrides) {
    List<TournamentMatch> matches;
    boolean isPrev = false;
    try (Connection conn = dao.database().open()) {
      matches = PvpTournamentQueries.loadSeasonMatches(conn, seasonId);
      TournamentSchedule schedule = PvpTournamentStore.loadTournamentSchedule(conn, seasonId);
      if (schedule != null && "ENDED".equals(schedule.phase())) {
        isPrev = true;
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load tournament match list", failure);
    }
    List<Map.Entry<byte[], byte[]>> entries = new ArrayList<>(matches.size());
    for (TournamentMatch m : matches) {
      byte[] key = new PacketWriter().u32(m.matchId()).toByteArray();
      byte[] val = new PacketWriter()
          .u32(m.roundNumber())
          .u32(m.slotIndex())
          .u64(m.redCharacterId())
          .bytes(RoleListBuilder.wstr(m.redPlayerName()))
          .u64(m.blueCharacterId())
          .bytes(RoleListBuilder.wstr(m.bluePlayerName()))
          .u64(m.winnerCharacterId())
          .u32(m.redWins())
          .u32(m.blueWins())
          .u32(m.roomSerial())
          .bytes(RoleListBuilder.wstr(m.state()))
          .toByteArray();
      entries.add(Map.entry(key, val));
    }
    overrides.put("FinalsTournamentInfo", ContainerPayload.mapOf(entries));
    overrides.put("IsPrevMatchList", isPrev);
    overrides.put("TotalCount", (long) entries.size());
    overrides.put("Result", 0);
  }

  static void populateTournamentFinalsRoomInfo(
      P12WaveStateDao dao, int seasonId, int characterId, Map<String, Object> overrides) {
    TournamentMatch match = null;
    try (Connection conn = dao.database().open()) {
      if (PvpMatchService.hasTable(conn, "pvp_tournament_match")) {
        match = PvpTournamentQueries.loadLatestMatchForPlayerOrSeason(conn, seasonId, characterId);
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load tournament finals room info", failure);
    }
    List<Map.Entry<byte[], byte[]>> winList = new ArrayList<>(2);
    if (match != null) {
      winList.add(Map.entry(
          RoleListBuilder.wstr(match.redPlayerName()),
          new PacketWriter().u32(match.redWins()).toByteArray()));
      winList.add(Map.entry(
          RoleListBuilder.wstr(match.bluePlayerName()),
          new PacketWriter().u32(match.blueWins()).toByteArray()));
    }
    long startTime = 0L;
    if (match != null) {
      startTime = match.startedAt() > 0L ? match.startedAt() : match.updatedAt();
    }
    overrides.put("PlayerWinCountList", ContainerPayload.mapOf(winList));
    overrides.put("StartTime", startTime);
    overrides.put("RoomNumber", match == null ? 0L : (long) match.roomSerial());
    overrides.put("Round", match == null ? 0L : (long) match.roundNumber());
    overrides.put("TotalCount", (long) winList.size());
    overrides.put("Result", 0);
  }

  static void populateTournamentFinalPlayerIds(
      P12WaveStateDao dao, int seasonId, Map<String, Object> overrides) {
    String redName = "";
    String blueName = "";
    long count = 0L;
    try (Connection conn = dao.database().open()) {
      if (PvpMatchService.hasTable(conn, "pvp_tournament_match")) {
        TournamentMatch latest = PvpTournamentQueries.loadLatestMatchForPlayerOrSeason(conn, seasonId, 0);
        if (latest != null) {
          redName = latest.redPlayerName();
          blueName = latest.bluePlayerName();
          count = 2L;
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load tournament final player IDs", failure);
    }
    overrides.put("key", redName);
    overrides.put("value", blueName);
    overrides.put("TotalCount", count);
    overrides.put("Result", 0);
  }

  static void populateTournamentWinner(
      P12WaveStateDao dao, int seasonId, Map<String, Object> overrides) {
    String winnerName = "";
    try (Connection conn = dao.database().open()) {
      if (PvpMatchService.hasTable(conn, "pvp_tournament_entry")) {
        String sql = "SELECT player_name FROM pvp_tournament_entry "
            + "WHERE season_id=? AND state='WINNER' ORDER BY updated_at DESC LIMIT 1";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
          ps.setInt(1, seasonId);
          try (ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
              winnerName = rs.getString(1);
            }
          }
        }
      }
      if (winnerName.isEmpty()) {
        TournamentSchedule schedule = PvpTournamentStore.loadTournamentSchedule(conn, seasonId);
        if (schedule != null && schedule.winnerCharacterId() > 0) {
          winnerName = schedule.winnerPlayerName();
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load tournament winner", failure);
    }
    overrides.put("WinnerPlayerId", winnerName);
    overrides.put("TotalCount", winnerName.isEmpty() ? 0L : 1L);
    overrides.put("Result", 0);
  }

  private static List<byte[]> encodeRankItems(List<TournamentEntry> entries) {
    List<byte[]> items = new ArrayList<>(entries.size());
    for (int i = 0; i < entries.size(); i++) {
      TournamentEntry e = entries.get(i);
      items.add(new PacketWriter()
          .u32(i + 1)
          .u64(e.characterId())
          .bytes(RoleListBuilder.wstr(e.playerName()))
          .u32(0)
          .u8(0)
          .u32(e.prelimWins() * 100L)
          .u32(e.prelimWins())
          .u32(e.prelimLosses())
          .u32(e.prelimWins())
          .u32(e.prelimLosses())
          .u8(0)
          .toByteArray());
    }
    return items;
  }

  private static int findRankInList(List<TournamentEntry> ranked, int characterId) {
    for (int i = 0; i < ranked.size(); i++) {
      if (ranked.get(i).characterId() == characterId) {
        return i + 1;
      }
    }
    return 0;
  }
}

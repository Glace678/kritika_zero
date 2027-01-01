// 【职责】公开给同包业务的对战行记录、每日奖励与结算后归房。
// 【上下游】对战服务、战榜和协议使用这些稳定的类型和操作。
// 【不变量】保留每日奖励与钱包入口、归房规则及记录类型的既有名称。
// 【修改指引】联测每日奖励、房间结算、重新入房和队长状态。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;

final class PvpMatchStore {
  record RoomMeta(int hostId, String state, boolean ranked, String mapId, String mode, boolean trial) {}

  record ChannelSwitchState(String prevChannelId, String channelId, int channelNumber) {}

  record RoundState(int roundNumber, int stageHash, int startedAtSec, boolean countdownCompleted) {}

  record CountdownTally(int roundNumber, int completedCount, int activeCount, boolean allCompleted) {}

  record TournamentEntry(
      int seasonId, int characterId, String playerName, String state,
      int prelimWins, int prelimLosses, boolean rewardClaimed,
      int finalsRound, int finalsRank, int roomSerial, long updatedAt) {}

  record TournamentSchedule(
      int seasonId, String phase, long regStartAt, long regEndAt,
      long prelimStartAt, long prelimEndAt, long finalsStartAt, long finalsEndAt,
      int qualifyWinThreshold, int currentRound, int winnerCharacterId,
      String winnerPlayerName, long updatedAt) {}

  record TournamentMatch(
      long matchId, int seasonId, int roundNumber, int slotIndex,
      int redCharacterId, String redPlayerName, int blueCharacterId, String bluePlayerName,
      int winnerCharacterId, String winnerPlayerName, int redWins, int blueWins,
      int roomSerial, String state, long startedAt, long updatedAt) {}

  record RoomMemberRow(int characterId, String playerName, int team, int slotIndex, boolean ready) {}

  record RoomSnapshot(
      int roomSerial, String roomName, int hostId, String mode, String battleType,
      String mapId, int maxPlayers, int fightEndScore, boolean ranked, boolean playing,
      int redScore, int blueScore, String state, List<RoomMemberRow> members) {}

  record JoinOutcome(boolean joined, String resultCode, boolean watchPlayingRoom) {}

  record ListTypeOutcome(boolean ok, int listType, int team, int slotIndex) {}

  private PvpMatchStore() {}

  static PvpMatchService.DailyPvpRewardResult claimDailyPvpReward(
      Connection conn, String dayKey, int characterId, long nowMs) throws SQLException {
    String sql = "SELECT matches_played, wins, participation_claimed, first_win_claimed, "
        + "reward_gold, reward_points FROM pvp_daily_reward_progress "
        + "WHERE day_key=? AND character_id=?";
    int matches;
    int wins;
    int partClaimed;
    int winClaimed;
    long totalGold;
    int totalPoints;
    try (PreparedStatement sel = conn.prepareStatement(sql)) {
      sel.setString(1, dayKey);
      sel.setInt(2, characterId);
      try (ResultSet rs = sel.executeQuery()) {
        if (!rs.next()) {
          return new PvpMatchService.DailyPvpRewardResult(
              false, dayKey, 0, 0, false, false, 0L, 0, 0L, 0);
        }
        matches = rs.getInt(1);
        wins = rs.getInt(2);
        partClaimed = rs.getInt(3);
        winClaimed = rs.getInt(4);
        totalGold = rs.getLong(5);
        totalPoints = rs.getInt(6);
      }
    }
    boolean grantPart = matches > 0 && partClaimed == 0;
    boolean grantWin = wins > 0 && winClaimed == 0;
    if (!grantPart && !grantWin) {
      return new PvpMatchService.DailyPvpRewardResult(
          false, dayKey, matches, wins, partClaimed != 0, winClaimed != 0,
          0L, 0, totalGold, totalPoints);
    }
    long addGold = (grantPart ? PvpMatchService.DAILY_PARTICIPATION_GOLD : 0L)
        + (grantWin ? PvpMatchService.DAILY_FIRST_WIN_GOLD : 0L);
    int addPoints = (grantPart ? PvpMatchService.DAILY_PARTICIPATION_POINTS : 0)
        + (grantWin ? PvpMatchService.DAILY_FIRST_WIN_POINTS : 0);
    long nextTotalGold = Math.addExact(totalGold, addGold);
    int nextTotalPoints = Math.addExact(totalPoints, addPoints);
    int nextPart = grantPart ? 1 : partClaimed;
    int nextWin = grantWin ? 1 : winClaimed;
    try (PreparedStatement up = conn.prepareStatement(
        "UPDATE pvp_daily_reward_progress SET participation_claimed=?, first_win_claimed=?, "
            + "reward_gold=reward_gold+?, reward_points=reward_points+?, updated_at=? "
            + "WHERE day_key=? AND character_id=? AND participation_claimed=? AND first_win_claimed=?")) {
      up.setInt(1, nextPart);
      up.setInt(2, nextWin);
      up.setLong(3, addGold);
      up.setInt(4, addPoints);
      up.setLong(5, nowMs);
      up.setString(6, dayKey);
      up.setInt(7, characterId);
      up.setInt(8, partClaimed);
      up.setInt(9, winClaimed);
      if (up.executeUpdate() == 0) {
        return new PvpMatchService.DailyPvpRewardResult(
            false, dayKey, matches, wins, true, true, 0L, 0, totalGold, totalPoints);
      }
    }
    creditWalletIfPresent(conn, characterId, addGold, 0L);
    return new PvpMatchService.DailyPvpRewardResult(
        true, dayKey, matches, wins, nextPart != 0, nextWin != 0,
        addGold, addPoints, nextTotalGold, nextTotalPoints);
  }

  static void creditWalletIfPresent(Connection conn, int characterId, long gold, long dia)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "game_character")) {
      return;
    }
    long safeGold = Math.max(0L, gold);
    long safeDia = Math.max(0L, dia);
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE game_character SET gold=gold+?, dia=dia+? "
            + "WHERE id=? AND gold+?<=2147483647 AND dia+?<=2147483647")) {
      ps.setLong(1, safeGold);
      ps.setLong(2, safeDia);
      ps.setInt(3, characterId);
      ps.setLong(4, safeGold);
      ps.setLong(5, safeDia);
      ps.executeUpdate();
    }
  }

  record ActiveRoomInfo(int roomSerial, String state, int hostId, boolean ranked, String mode) {}

  record QueuedOpponent(int characterId, String playerName) {}
  record SiegeJoinOutcome(boolean ok, int roomSerial, int step, float elapsedSeconds) {}
  record SiegeKickOutcome(boolean ok, long guildId, String playerId) {}
  record EntrySelectOutcome(boolean ok, String playerId, int entryNumber, int team) {}

  static RoomSnapshot loadRoomSnapshot(Connection conn, int roomSerial) throws SQLException {
    String sql = "SELECT room_serial,room_name,host_id,mode,battle_type,map_id,max_players,"
        + "fight_end_score,is_ranked,is_playing,red_score,blue_score,state "
        + "FROM pvp_room WHERE room_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        List<RoomMemberRow> members = loadRoomMembers(conn, roomSerial);
        return new RoomSnapshot(
            rs.getInt(1), rs.getString(2), rs.getInt(3), rs.getString(4), rs.getString(5),
            rs.getString(6), rs.getInt(7), rs.getInt(8), rs.getInt(9) != 0, rs.getInt(10) != 0,
            rs.getInt(11), rs.getInt(12), rs.getString(13), members);
      }
    }
  }

  static List<RoomMemberRow> loadRoomMembers(Connection conn, int roomSerial) throws SQLException {
    String sql = "SELECT character_id,player_name,team,slot_index,is_ready "
        + "FROM pvp_room_member WHERE room_serial=? ORDER BY team ASC, slot_index ASC, character_id ASC";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      return OrderedResults.read(ps, (row, pos) -> new RoomMemberRow(
          row.getInt(1), row.getString(2), row.getInt(3), row.getInt(4), row.getInt(5) != 0));
    }
  }

  static boolean hasCompletedTournamentMatch(Connection conn, int seasonId, int characterId)
      throws SQLException {
    String sql = "SELECT 1 FROM pvp_tournament_entry WHERE season_id=? AND character_id=? "
        + "AND state<>'CANCELLED' AND (prelim_wins + prelim_losses) > 0 "
        + "UNION ALL SELECT 1 FROM pvp_tournament_match WHERE season_id=? AND state='SETTLED' "
        + "AND (red_character_id=? OR blue_character_id=?) LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      ps.setInt(2, characterId);
      ps.setInt(3, seasonId);
      ps.setInt(4, characterId);
      ps.setInt(5, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  static boolean hasMatchHistoryForRoom(Connection conn, int roomSerial) throws SQLException {
    if (roomSerial <= 0 || !PvpMatchService.hasTable(conn, "pvp_match_history")) {
      return false;
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT 1 FROM pvp_match_history WHERE room_serial=? LIMIT 1")) {
      ps.setInt(1, roomSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean isManagedReturnBlockedMode(String mode) {
    return PvpMatchService.MODE_TOURN_PRELIM.equals(mode)
        || PvpMatchService.MODE_TOURN_FINALS.equals(mode)
        || "GUILD_SIEGE".equals(mode);
  }

  private static int[] findReturnableSettledRoom(Connection conn, int characterId)
      throws SQLException {
    String findSql = "SELECT r.room_serial, r.host_id FROM pvp_room r "
        + "JOIN pvp_room_member m ON m.room_serial=r.room_serial "
        + "WHERE m.character_id=? AND r.state='SETTLED' AND r.is_ranked=0 "
        + "AND r.mode NOT IN ('TOURNAMENT_PRELIM','TOURNAMENT_FINALS','GUILD_SIEGE') "
        + "ORDER BY r.room_serial DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(findSql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          return new int[] {rs.getInt(1), rs.getInt(2)};
        }
      }
    }
    return null;
  }

  private static boolean pruneBusyHistoricalMembers(
      Connection conn, int roomSerial, int actorId, int hostId) throws SQLException {
    List<Integer> others;
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT character_id FROM pvp_room_member WHERE room_serial=? AND character_id<>?")) {
      ps.setInt(1, roomSerial);
      ps.setInt(2, actorId);
      others = OrderedResults.read(ps, (rs, pos) -> rs.getInt(1));
    }
    boolean hostRemoved = false;
    for (int memberId : others) {
      if (PvpRoomJoinStore.hasActiveRoomOtherThan(conn, memberId, roomSerial) || PvpRoomJoinStore.isQueued(conn, memberId)) {
        PvpRoomJoinStore.removeRoomMember(conn, roomSerial, memberId);
        if (memberId == hostId) {
          hostRemoved = true;
        }
      }
    }
    return hostRemoved;
  }

  private static void clearSettledRoomResidue(Connection conn, int roomSerial) throws SQLException {
    deleteRoomResidueTable(conn, roomSerial, "pvp_match_member_stats");
    deleteRoomResidueTable(conn, roomSerial, "pvp_room_round_state");
    deleteRoomResidueTable(conn, roomSerial, "pvp_room_countdown");
  }

  private static void deleteRoomResidueTable(
      Connection conn, int roomSerial, String tableName) throws SQLException {
    if (!PvpMatchService.hasTable(conn, tableName)) {
      return;
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "DELETE FROM " + tableName + " WHERE room_serial=?")) {
      ps.setInt(1, roomSerial);
      ps.executeUpdate();
    }
  }

  static int returnSettledRoom(Connection conn, int characterId, long now) throws SQLException {
    if (PvpRoomJoinStore.isQueued(conn, characterId)) {
      return 0;
    }
    int active = PvpRoomJoinStore.findActiveRoom(conn, characterId);
    if (active > 0) {
      RoomMeta meta = PvpRoundStore.loadRoomMeta(conn, active);
      if (meta != null && "WAITING".equals(meta.state())
          && !meta.ranked() && !isManagedReturnBlockedMode(meta.mode()) && !isReturnBlockedRoom(conn, active, meta)) {
        return active;
      }
      return 0;
    }
    int[] settled = findReturnableSettledRoom(conn, characterId);
    if (settled == null || settled[0] <= 0) {
      return 0;
    }
    int settledRoom = settled[0];
    int hostId = settled[1];
    RoomMeta settledMeta = PvpRoundStore.loadRoomMeta(conn, settledRoom);
    if (settledMeta == null || isReturnBlockedRoom(conn, settledRoom, settledMeta)) {
      return 0;
    }
    boolean hostRemoved = pruneBusyHistoricalMembers(conn, settledRoom, characterId, hostId);
    int nextHostId = hostRemoved ? characterId : hostId;
    try (PreparedStatement upRoom = conn.prepareStatement(
        "UPDATE pvp_room SET state='WAITING', is_playing=0, red_score=0, blue_score=0, "
            + "host_id=?, updated_at=? WHERE room_serial=? AND state='SETTLED' "
            + "AND is_ranked=0 AND mode NOT IN ('TOURNAMENT_PRELIM','TOURNAMENT_FINALS','GUILD_SIEGE')")) {
      upRoom.setInt(1, nextHostId);
      upRoom.setLong(2, now);
      upRoom.setInt(3, settledRoom);
      if (upRoom.executeUpdate() <= 0) {
        return 0;
      }
    }
    clearSettledRoomResidue(conn, settledRoom);
    try (PreparedStatement upMembers = conn.prepareStatement(
        "UPDATE pvp_room_member SET is_ready=0, score=0, kills=0, deaths=0 WHERE room_serial=?")) {
      upMembers.setInt(1, settledRoom);
      upMembers.executeUpdate();
    }
    clearTransientRoomMatchState(conn, settledRoom);
    return settledRoom;
  }

  private static boolean isReturnBlockedRoom(Connection conn, int roomSerial, RoomMeta meta)
      throws SQLException {
    if (meta.ranked()
        || PvpMatchService.MODE_TOURN_PRELIM.equalsIgnoreCase(meta.mode())
        || PvpMatchService.MODE_TOURN_FINALS.equalsIgnoreCase(meta.mode())) {
      return true;
    }
    if (PvpMatchService.hasTable(conn, "pvp_tournament_match")
        && hasRoomRow(conn, "pvp_tournament_match", roomSerial)) {
      return true;
    }
    return PvpMatchService.hasTable(conn, "pvp_tournament_entry")
        && PvpSchemaStore.hasColumn(conn, "pvp_tournament_entry", "room_serial")
        && hasRoomRow(conn, "pvp_tournament_entry", roomSerial);
  }

  private static boolean hasRoomRow(Connection conn, String table, int roomSerial)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT 1 FROM " + table + " WHERE room_serial=? LIMIT 1")) {
      ps.setInt(1, roomSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void clearTransientRoomMatchState(Connection conn, int roomSerial)
      throws SQLException {
    deleteRoomRows(conn, "pvp_match_member_stats", roomSerial);
    deleteRoomRows(conn, "pvp_room_round_state", roomSerial);
    deleteRoomRows(conn, "pvp_room_countdown", roomSerial);
  }

  private static void deleteRoomRows(Connection conn, String table, int roomSerial)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, table)) {
      return;
    }
    try (PreparedStatement ps = conn.prepareStatement("DELETE FROM " + table + " WHERE room_serial=?")) {
      ps.setInt(1, roomSerial);
      ps.executeUpdate();
    }
  }
}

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
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.P12BinaryWireCodec.FieldSpec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.PvpMatchService.DailyPvpRewardResult;
import org.jfzr.pvp.PvpMatchService.FinalsRoomJoinResult;
import org.jfzr.pvp.PvpMatchService.MatchHistoryRow;
import org.jfzr.pvp.PvpMatchService.PvpRankRow;
import org.jfzr.pvp.PvpMatchService.SeasonRatingSnapshot;
import org.jfzr.pvp.PvpMatchStore.RoomMemberRow;
import org.jfzr.pvp.PvpMatchStore.TournamentEntry;
import org.jfzr.pvp.PvpMatchStore.TournamentMatch;
import org.jfzr.pvp.PvpMatchStore.TournamentSchedule;
import org.jfzr.pvp.arena.PvpWirePayloads.PvpModeRecord;
import org.jfzr.session.Session;

final class PvpMatchViews {
  private static final int PACKET_PAGE_SIZE = 100;
  static final int TOURN_RANK_ELEM_TYPE16 = 4822;
  private static final int DEFAULT_CHANNEL_MAX_PLAYERS = 200;
  static final int PLAYER_INFO_TYPE16 = OpcodeHash.hash16("Apple::Pvp::RoomPlayerInfo");
  static final int INVITE_PLAYER_TYPE16 = OpcodeHash.hash16("Apple::Pvp::InvitePlayerInfo");
  static final int ROOM_LIST_ENTRY_TYPE16 = OpcodeHash.hash16("Apple::Pvp::RoomListEntry");
  static final int CHANNEL_INFO_TYPE16 = OpcodeHash.hash16("Apple::Pvp::ChannelInfo");

  record Summary(int shown, int rating, int grade) {}

  record RankListSnapshot(
      int shown, int rating, int grade, List<PvpRankRow> topRanks,
      List<PvpRankRow> myRanks, List<PvpModeRecord> recordInfos, long updateTimeMs) {
    static RankListSnapshot empty() {
      return new RankListSnapshot(0, 0, 0, List.of(), List.of(), List.of(), 0L);
    }
  }

  record RoomMemberView(
      int characterId, String playerName, int team, int slotIndex, int listType,
      boolean ready, int score, int kills, int deaths) {}

  record RoomSnapshot(
      int roomSerial, String roomName, int hostId, String mode, String battleType,
      String mapId, String realMapId, int maxPlayers, int fightEndScore,
      boolean isRanked, boolean isPlaying, int redScore, int blueScore, String state,
      boolean isSecret, int closedSlotsMask, String channelId, int rankLimitLow, int rankLimitHigh,
      List<RoomMemberView> members) {
    int openCapacity() {
      int closed = Integer.bitCount(closedSlotsMask & ((1 << Math.min(30, maxPlayers)) - 1));
      return Math.max(0, maxPlayers - closed);
    }

    int participantCount() {
      int count = 0;
      for (RoomMemberView m : members) {
        if (m.listType() == 0) {
          count++;
        }
      }
      return count;
    }

    String hostName() {
      for (RoomMemberView m : members) {
        if (m.characterId() == hostId) {
          return m.playerName();
        }
      }
      return "";
    }
  }

  record RoomListEntry(
      int roomSerial, String roomName, boolean isSecret, boolean isPlaying,
      String battleType, String mapId, int fightEndScore, int joinPlayerCount,
      int totalPlayerCount, int maxPlayers, boolean isRanked) {}

  record ChannelView(
      String channelId, int channelNumber, int activePlayers, int activeRooms, int maxPlayers) {}

  record InviteCandidate(int characterId, String playerName, int rating, int grade) {}

  private PvpMatchViews() {}

  static int activeSeasonId(P12WaveStateDao dao) {
    if (dao == null) {
      return PvpMatchService.DEFAULT_SEASON_ID;
    }
    try (Connection conn = dao.database().open()) {
      return PvpMatchStore.readActiveSeasonIdReadOnly(conn);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read active PvP season", failure);
    }
  }

  static RankListSnapshot rankListSnapshot(P12WaveStateDao dao, int characterId) {
    if (dao == null) {
      return RankListSnapshot.empty();
    }
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "pvp_player_rating")) {
        return RankListSnapshot.empty();
      }
      int seasonId = PvpMatchStore.readActiveSeasonIdReadOnly(conn);
      List<PvpRankRow> topRanks = queryTopRanks(conn, seasonId, PACKET_PAGE_SIZE);
      long updateTimeMs = queryLatestUpdateMs(conn, seasonId);
      PvpRankRow myRow = characterId > 0 ? queryPersonalRank(conn, seasonId, characterId) : null;
      if (myRow == null) {
        return new RankListSnapshot(
            topRanks.size(), 0, 0, topRanks, List.of(), List.of(), updateTimeMs);
      }
      List<PvpModeRecord> records = queryPersonalRecords(conn, seasonId, characterId, myRow);
      return new RankListSnapshot(topRanks.size(), myRow.rating(), myRow.gradeNumber(),
          topRanks, List.of(myRow), records, updateTimeMs);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read PvP rank list snapshot", failure);
    }
  }

  private static List<PvpRankRow> queryTopRanks(Connection conn, int seasonId, int limit)
      throws SQLException {
    String sql = "SELECT character_id, player_name, rating, wins, losses, draws, streak, tier "
        + "FROM pvp_player_rating WHERE season_id=? "
        + "ORDER BY rating DESC, wins DESC, character_id ASC LIMIT ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      ps.setInt(2, Math.min(200, limit));
      return OrderedResults.read(ps, (row, rank) -> {
        int rating = Math.max(0, row.getInt(3));
        return new PvpRankRow(rank, row.getInt(1), row.getString(2), rating,
            row.getInt(4), row.getInt(5), row.getInt(6), row.getInt(7),
            row.getString(8), PvpMatchService.gradeForRating(rating));
      });
    }
  }

  private static PvpRankRow queryPersonalRank(Connection conn, int seasonId, int characterId)
      throws SQLException {
    String sql = "SELECT player_name, rating, wins, losses, draws, streak, tier "
        + "FROM pvp_player_rating WHERE character_id=? AND season_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setInt(2, seasonId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        String name = rs.getString(1);
        int rawRating = rs.getInt(2);
        int wins = rs.getInt(3);
        int losses = rs.getInt(4);
        int draws = rs.getInt(5);
        int streak = rs.getInt(6);
        String tier = rs.getString(7);
        int rank = queryGlobalRankPosition(conn, seasonId, rawRating, wins, characterId);
        int rating = Math.max(0, rawRating);
        return new PvpRankRow(rank, characterId, name == null ? "" : name, rating,
            wins, losses, draws, streak, tier, PvpMatchService.gradeForRating(rating));
      }
    }
  }

  private static int queryGlobalRankPosition(
      Connection conn, int seasonId, int rawRating, int wins, int characterId)
      throws SQLException {
    String sql = "SELECT 1 + COUNT(*) FROM pvp_player_rating WHERE season_id=? AND ("
        + "rating > ? OR (rating = ? AND wins > ?) OR (rating = ? AND wins = ? AND character_id < ?))";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      ps.setInt(2, rawRating);
      ps.setInt(3, rawRating);
      ps.setInt(4, wins);
      ps.setInt(5, rawRating);
      ps.setInt(6, wins);
      ps.setInt(7, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Math.max(1, rs.getInt(1)) : 1;
      }
    }
  }

  private static List<PvpModeRecord> queryPersonalRecords(
      Connection conn, int seasonId, int characterId, PvpRankRow myRow) throws SQLException {
    int maxStreak = queryMaxStreak(conn, seasonId, characterId);
    List<PvpModeRecord> records = new ArrayList<>();
    records.add(new PvpModeRecord(
        "RANKED", myRow.wins(), myRow.losses(), myRow.draws(), myRow.rating(), maxStreak));
    if (!PvpMatchService.hasTable(conn, "pvp_match_history")) {
      return List.copyOf(records);
    }
    String sql = "SELECT mode, "
        + "SUM(CASE WHEN is_draw=0 AND winner_id=? THEN 1 ELSE 0 END), "
        + "SUM(CASE WHEN is_draw=0 AND loser_id=? THEN 1 ELSE 0 END), "
        + "SUM(CASE WHEN is_draw=1 THEN 1 ELSE 0 END) "
        + "FROM pvp_match_history WHERE season_id=? AND (winner_id=? OR loser_id=?) "
        + "GROUP BY mode ORDER BY mode ASC";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setInt(2, characterId);
      ps.setInt(3, seasonId);
      ps.setInt(4, characterId);
      ps.setInt(5, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String mode = rs.getString(1);
          if (mode != null && !mode.isBlank() && !"RANKED".equals(mode)) {
            records.add(new PvpModeRecord(
                mode, rs.getInt(2), rs.getInt(3), rs.getInt(4), myRow.rating(), maxStreak));
          }
        }
      }
    }
    return List.copyOf(records);
  }

  private static int queryMaxStreak(Connection conn, int seasonId, int characterId)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT max_streak FROM pvp_player_rating WHERE character_id=? AND season_id=?")) {
      ps.setInt(1, characterId);
      ps.setInt(2, seasonId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Math.max(0, rs.getInt(1)) : 0;
      }
    }
  }

  private static long queryLatestUpdateMs(Connection conn, int seasonId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT COALESCE(MAX(updated_at), 0) FROM pvp_player_rating WHERE season_id=?")) {
      ps.setInt(1, seasonId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Math.max(0L, rs.getLong(1)) : 0L;
      }
    }
  }

  static Summary summary(P12WaveStateDao dao, int player) {
    String sql = "SELECT (SELECT count(*) FROM (SELECT 1 FROM pvp_player_rating WHERE season_id=? LIMIT ?)), "
        + "(SELECT rating FROM pvp_player_rating WHERE season_id=? AND character_id=?)";
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "pvp_player_rating")) {
        return new Summary(0, 0, 0);
      }
      int seasonId = PvpMatchStore.readActiveSeasonIdReadOnly(conn);
      try (PreparedStatement query = conn.prepareStatement(sql)) {
        query.setInt(1, seasonId);
        query.setInt(2, PACKET_PAGE_SIZE);
        query.setInt(3, seasonId);
        query.setInt(4, player);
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
      int seasonId = PvpMatchStore.readActiveSeasonIdReadOnly(conn);
      return queryLeaderboard(conn, seasonId, limit);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load PvP leaderboard", failure);
    }
  }

  static List<PvpRankRow> leaderboard(P12WaveStateDao dao, int seasonId, int limit) {
    if (dao == null || seasonId <= 0 || limit <= 0) {
      return List.of();
    }
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "pvp_player_rating")) {
        return List.of();
      }
      return queryLeaderboard(conn, seasonId, limit);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load PvP season leaderboard", failure);
    }
  }

  private static List<PvpRankRow> queryLeaderboard(Connection conn, int seasonId, int limit)
      throws SQLException {
    String sql = "SELECT character_id, player_name, rating, wins, losses, draws, streak, tier "
        + "FROM pvp_player_rating WHERE season_id=? "
        + "ORDER BY rating DESC, wins DESC, character_id ASC LIMIT ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      ps.setInt(2, Math.min(200, limit));
      return OrderedResults.read(ps, (row, rank) -> {
        int rating = Math.max(0, row.getInt(3));
        return new PvpRankRow(rank, row.getInt(1), row.getString(2), rating,
            row.getInt(4), row.getInt(5), row.getInt(6), row.getInt(7),
            row.getString(8), PvpMatchService.gradeForRating(rating));
      });
    }
  }

  static SeasonRatingSnapshot playerSeasonRating(
      P12WaveStateDao dao, int characterId, int seasonId) {
    if (dao == null || characterId <= 0 || seasonId <= 0) {
      return null;
    }
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "pvp_player_rating")) {
        return null;
      }
      boolean hasPeak = PvpMatchStore.hasColumn(conn, "pvp_player_rating", "peak_rating");
      String peakCol = hasPeak ? "peak_rating" : "rating";
      String sql = "SELECT season_id, character_id, player_name, rating, " + peakCol
          + ", deviation, volatility, wins, losses, draws, streak, max_streak, "
          + "tier, season_reward_claimed, updated_at "
          + "FROM pvp_player_rating WHERE season_id=? AND character_id=?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, seasonId);
        ps.setInt(2, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          if (!rs.next()) {
            return null;
          }
          int rating = Math.max(0, rs.getInt(4));
          int peak = Math.max(rating, Math.max(0, rs.getInt(5)));
          return new SeasonRatingSnapshot(
              rs.getInt(1), rs.getInt(2), rs.getString(3), rating, peak,
              rs.getDouble(6), rs.getDouble(7), rs.getInt(8), rs.getInt(9), rs.getInt(10),
              rs.getInt(11), rs.getInt(12), rs.getString(13), rs.getInt(14) != 0, rs.getLong(15));
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load PvP season rating snapshot", failure);
    }
  }

  static DailyPvpRewardResult dailyPvpProgress(
      P12WaveStateDao dao, int characterId, String dayKey) {
    if (dao == null || characterId <= 0 || dayKey == null || dayKey.isBlank()) {
      return new DailyPvpRewardResult(false, dayKey == null ? "" : dayKey,
          0, 0, false, false, 0L, 0, 0L, 0);
    }
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "pvp_daily_reward_progress")) {
        return new DailyPvpRewardResult(false, dayKey, 0, 0, false, false, 0L, 0, 0L, 0);
      }
      String sql = "SELECT matches_played, wins, participation_claimed, first_win_claimed, "
          + "reward_gold, reward_points FROM pvp_daily_reward_progress "
          + "WHERE day_key=? AND character_id=?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setString(1, dayKey);
        ps.setInt(2, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          if (!rs.next()) {
            return new DailyPvpRewardResult(false, dayKey, 0, 0, false, false, 0L, 0, 0L, 0);
          }
          return new DailyPvpRewardResult(
              false, dayKey, rs.getInt(1), rs.getInt(2),
              rs.getInt(3) != 0, rs.getInt(4) != 0, 0L, 0, rs.getLong(5), rs.getInt(6));
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load daily PvP reward progress", failure);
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

  record SiegeResultRow(int zoneIndex, long guildId, int score, boolean winner, String state) {}

  record WatchRoomSnapshot(
      boolean ok, int roomSerial, String redActivePlayer, String blueActivePlayer,
      int redScore, int blueScore, long sectorTime) {
    static WatchRoomSnapshot failed() {
      return new WatchRoomSnapshot(false, 0, "", "", 0, 0, 0L);
    }
  }

  static List<SiegeResultRow> siegeBattleResults(P12WaveStateDao dao, int zoneIndexOrNegative) {
    if (dao == null) {
      return List.of();
    }
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "pvp_guild_siege_result")) {
        return List.of();
      }
      String sql = zoneIndexOrNegative >= 0
          ? "SELECT zone_index, guild_id, score, is_winner, state FROM pvp_guild_siege_result "
              + "WHERE zone_index=? ORDER BY score DESC, guild_id ASC"
          : "SELECT zone_index, guild_id, score, is_winner, state FROM pvp_guild_siege_result "
              + "ORDER BY zone_index ASC, score DESC, guild_id ASC";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        if (zoneIndexOrNegative >= 0) {
          ps.setInt(1, zoneIndexOrNegative);
        }
        return OrderedResults.read(ps, (row, ordinal) -> new SiegeResultRow(
            row.getInt(1), row.getLong(2), row.getInt(3), row.getInt(4) != 0, row.getString(5)));
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load guild siege battle results", failure);
    }
  }

  static boolean hasActiveRoomMembership(P12WaveStateDao dao, int characterId) {
    if (dao == null || characterId <= 0) {
      return false;
    }
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "pvp_room")
          || !PvpMatchService.hasTable(conn, "pvp_room_member")) {
        return false;
      }
      return PvpMatchStore.findActiveRoom(conn, characterId) > 0;
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to check active PvP room membership", failure);
    }
  }

  static WatchRoomSnapshot watchRoomInfo(
      P12WaveStateDao dao, int characterId, int requestedRoomSerial) {
    if (dao == null || characterId <= 0) {
      return WatchRoomSnapshot.failed();
    }
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "pvp_room")) {
        return WatchRoomSnapshot.failed();
      }
      int roomSerial = resolveWatchRoomSerial(conn, characterId, requestedRoomSerial);
      if (roomSerial <= 0 || !isRoomMemberOrWatcher(conn, roomSerial, characterId)) {
        return WatchRoomSnapshot.failed();
      }
      return loadWatchSnapshot(conn, roomSerial);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load watch room info", failure);
    }
  }

  private static int resolveWatchRoomSerial(
      Connection conn, int characterId, int requestedRoomSerial) throws SQLException {
    if (requestedRoomSerial > 0) {
      return requestedRoomSerial;
    }
    if (PvpMatchService.hasTable(conn, "pvp_room_watcher")) {
      String sql = "SELECT room_serial FROM pvp_room_watcher WHERE character_id=? "
          + "ORDER BY joined_at DESC LIMIT 1";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) {
            return rs.getInt(1);
          }
        }
      }
    }
    if (PvpMatchService.hasTable(conn, "pvp_room_member")) {
      return PvpMatchStore.findActiveRoom(conn, characterId);
    }
    return 0;
  }

  private static boolean isRoomMemberOrWatcher(
      Connection conn, int roomSerial, int characterId) throws SQLException {
    if (PvpMatchService.hasTable(conn, "pvp_room_watcher")) {
      try (PreparedStatement ps = conn.prepareStatement(
          "SELECT 1 FROM pvp_room_watcher WHERE room_serial=? AND character_id=? LIMIT 1")) {
        ps.setInt(1, roomSerial);
        ps.setInt(2, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) {
            return true;
          }
        }
      }
    }
    if (!PvpMatchService.hasTable(conn, "pvp_room_member")) {
      return false;
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT 1 FROM pvp_room_member WHERE room_serial=? AND character_id=? LIMIT 1")) {
      ps.setInt(1, roomSerial);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private record TeamWatchSummary(String redActive, String blueActive, int redSum, int blueSum) {}

  private static WatchRoomSnapshot loadWatchSnapshot(Connection conn, int roomSerial)
      throws SQLException {
    String roomSql = "SELECT state, red_score, blue_score, updated_at FROM pvp_room WHERE room_serial=?";
    String state;
    int redScore;
    int blueScore;
    long updatedAt;
    try (PreparedStatement ps = conn.prepareStatement(roomSql)) {
      ps.setInt(1, roomSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return WatchRoomSnapshot.failed();
        }
        state = rs.getString(1);
        redScore = Math.max(0, rs.getInt(2));
        blueScore = Math.max(0, rs.getInt(3));
        updatedAt = rs.getLong(4);
      }
    }
    if ("SETTLED".equals(state) || "DISBANDED".equals(state)) {
      return WatchRoomSnapshot.failed();
    }
    TeamWatchSummary teams = loadRoomTeamSummary(conn, roomSerial);
    long sectorTime = "PLAYING".equals(state) && updatedAt > 0L
        ? Math.max(0L, (System.currentTimeMillis() - updatedAt) / 1000L)
        : 0L;
    return new WatchRoomSnapshot(true, roomSerial, teams.redActive(), teams.blueActive(),
        Math.max(redScore, teams.redSum()), Math.max(blueScore, teams.blueSum()), sectorTime);
  }

  private static TeamWatchSummary loadRoomTeamSummary(Connection conn, int roomSerial)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "pvp_room_member")) {
      return new TeamWatchSummary("", "", 0, 0);
    }
    boolean hasEntryOrder = PvpMatchStore.hasColumn(conn, "pvp_room_member", "entry_order");
    String orderClause = hasEntryOrder
        ? "ORDER BY team ASC, CASE WHEN entry_order > 0 THEN 0 ELSE 1 END ASC, "
            + "entry_order ASC, slot_index ASC, character_id ASC"
        : "ORDER BY team ASC, slot_index ASC, character_id ASC";
    String memberSql = "SELECT team, player_name, score FROM pvp_room_member "
        + "WHERE room_serial=? " + orderClause;
    String redActive = "";
    String blueActive = "";
    int redSum = 0;
    int blueSum = 0;
    try (PreparedStatement ps = conn.prepareStatement(memberSql)) {
      ps.setInt(1, roomSerial);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          int team = rs.getInt(1);
          String playerName = rs.getString(2) == null ? "" : rs.getString(2);
          int score = Math.max(0, rs.getInt(3));
          if (team == 1) {
            redSum += score;
            redActive = redActive.isEmpty() ? playerName : redActive;
          } else if (team == 2) {
            blueSum += score;
            blueActive = blueActive.isEmpty() ? playerName : blueActive;
          }
        }
      }
    }
    return new TeamWatchSummary(redActive, blueActive, redSum, blueSum);
  }

  static void populateFinalsRoomJoinOverrides(
      FinalsRoomJoinResult result, String fallbackName, Map<String, Object> overrides) {
    if (result == null || !result.success() || result.room() == null || result.match() == null) {
      overrides.put("Result", result == null ? 1 : result.resultCode());
      overrides.put("RoomSerial", 0);
      overrides.put("RoomNumber", 0L);
      overrides.put("RoomName", "");
      overrides.put("PlayerList", ContainerPayload.arrayOf(List.of(), 0));
      overrides.put("StaticEntryList", ContainerPayload.mapOf(List.of()));
      overrides.put("IsCreate", false);
      return;
    }
    PvpMatchStore.RoomSnapshot room = result.room();
    TournamentMatch match = result.match();
    List<byte[]> memberBytes = new ArrayList<>(room.members().size());
    for (RoomMemberRow m : room.members()) {
      memberBytes.add(new PacketWriter()
          .u64(m.characterId())
          .bytes(RoleListBuilder.wstr(m.playerName()))
          .u32(m.team())
          .u32(m.slotIndex())
          .u8(m.ready() ? 1 : 0)
          .toByteArray());
    }
    overrides.put("Result", 0);
    overrides.put("RoomSerial", room.roomSerial());
    overrides.put("RoomNumber", (long) room.roomSerial());
    overrides.put("RoomName", room.roomName());
    overrides.put("IsSecret", false);
    overrides.put("IsPlaying", room.playing());
    overrides.put("RequestEntry", false);
    overrides.put("RedTeamScore", (long) room.redScore());
    overrides.put("BlueTeamScore", (long) room.blueScore());
    overrides.put("BattleType", room.battleType());
    overrides.put("FightEndScore", (long) room.fightEndScore());
    overrides.put("RoomMaxPlayerCount", (long) room.maxPlayers());
    overrides.put("RoomMaxTeamPlayerCount", (long) Math.max(1, room.maxPlayers() / 2));
    overrides.put("JoinPlayerCount", (long) room.members().size());
    overrides.put("TotalPlayerCount", (long) room.members().size());
    overrides.put("IsRankGame", room.ranked());
    overrides.put("MapId", room.mapId());
    overrides.put("RealMapId", room.mapId());
    overrides.put("PlayerList", ContainerPayload.arrayOf(memberBytes, 0));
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
      TournamentSchedule schedule = PvpMatchStore.loadTournamentSchedule(conn, seasonId);
      if (schedule != null && "CANCELLED".equals(schedule.phase())) {
        tournCancel = true;
      }
      List<TournamentEntry> ranked = loadRankedEntries(conn, seasonId, PACKET_PAGE_SIZE);
      TournamentEntry self = loadEntryReadOnly(conn, seasonId, characterId);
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
      ranked = loadRankedEntries(conn, seasonId, PACKET_PAGE_SIZE);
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
      ranked = loadRankedEntries(conn, seasonId, PACKET_PAGE_SIZE);
      finalists = loadFinalistEntries(conn, seasonId);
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
      finalists = loadFinalistEntries(conn, seasonId);
      round = loadCurrentFinalsRound(conn, seasonId);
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
      matches = loadSeasonMatches(conn, seasonId);
      TournamentSchedule schedule = PvpMatchStore.loadTournamentSchedule(conn, seasonId);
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
        match = loadLatestMatchForPlayerOrSeason(conn, seasonId, characterId);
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
        TournamentMatch latest = loadLatestMatchForPlayerOrSeason(conn, seasonId, 0);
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
        TournamentSchedule schedule = PvpMatchStore.loadTournamentSchedule(conn, seasonId);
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

  private static List<TournamentEntry> loadRankedEntries(Connection conn, int seasonId, int limit)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "pvp_tournament_entry")) {
      return List.of();
    }
    boolean hasFinalsCols = PvpMatchStore.hasColumn(conn, "pvp_tournament_entry", "finals_round");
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
      return OrderedResults.read(ps, (row, pos) -> PvpMatchStore.readTournamentEntry(row));
    }
  }

  private static TournamentEntry loadEntryReadOnly(Connection conn, int seasonId, int characterId)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "pvp_tournament_entry")) {
      return null;
    }
    boolean hasFinalsCols = PvpMatchStore.hasColumn(conn, "pvp_tournament_entry", "finals_round");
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
        return rs.next() ? PvpMatchStore.readTournamentEntry(rs) : null;
      }
    }
  }

  private static List<TournamentEntry> loadFinalistEntries(Connection conn, int seasonId)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "pvp_tournament_entry")
        || !PvpMatchStore.hasColumn(conn, "pvp_tournament_entry", "finals_round")) {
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
      return OrderedResults.read(ps, (row, pos) -> PvpMatchStore.readTournamentEntry(row));
    }
  }

  private static int loadCurrentFinalsRound(Connection conn, int seasonId) throws SQLException {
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
      TournamentSchedule schedule = PvpMatchStore.loadTournamentSchedule(conn, seasonId);
      if (schedule != null) {
        round = schedule.currentRound();
      }
    }
    return round;
  }

  private static List<TournamentMatch> loadSeasonMatches(Connection conn, int seasonId)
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
      return OrderedResults.read(ps, (row, pos) -> PvpMatchStore.readTournamentMatch(row));
    }
  }

  private static TournamentMatch loadLatestMatchForPlayerOrSeason(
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
            return PvpMatchStore.readTournamentMatch(rs);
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
        return rs.next() ? PvpMatchStore.readTournamentMatch(rs) : null;
      }
    }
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

  static RoomSnapshot loadRoomSnapshot(Connection conn, int roomSerial) throws SQLException {
    String sql = "SELECT room_serial, room_name, host_id, mode, battle_type, map_id, real_map_id, "
        + "max_players, fight_end_score, is_ranked, is_playing, red_score, blue_score, state, "
        + "is_secret, closed_slots_mask, channel_id, rank_limit_low, rank_limit_high "
        + "FROM pvp_room WHERE room_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        List<RoomMemberView> members = loadRoomMembers(conn, roomSerial);
        return new RoomSnapshot(
            rs.getInt(1), rs.getString(2), rs.getInt(3), rs.getString(4), rs.getString(5),
            rs.getString(6), rs.getString(7), rs.getInt(8), rs.getInt(9),
            rs.getInt(10) != 0, rs.getInt(11) != 0, rs.getInt(12), rs.getInt(13), rs.getString(14),
            rs.getInt(15) != 0, rs.getInt(16), rs.getString(17), rs.getInt(18), rs.getInt(19),
            members);
      }
    }
  }

  private static List<RoomMemberView> loadRoomMembers(Connection conn, int roomSerial)
      throws SQLException {
    String sql = "SELECT character_id, player_name, team, slot_index, list_type, is_ready, "
        + "score, kills, deaths FROM pvp_room_member WHERE room_serial=? "
        + "ORDER BY list_type ASC, slot_index ASC, character_id ASC";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      return OrderedResults.read(ps, (rs, pos) -> new RoomMemberView(
          rs.getInt(1), rs.getString(2), rs.getInt(3), rs.getInt(4), rs.getInt(5),
          rs.getInt(6) != 0, rs.getInt(7), rs.getInt(8), rs.getInt(9)));
    }
  }

  static List<RoomListEntry> listRooms(
      P12WaveStateDao dao, int page, int pageSize, boolean waitingOnly, String battleTypeFilter) {
    if (dao == null) {
      return List.of();
    }
    int safePage = Math.max(0, page);
    int safeSize = Math.max(1, Math.min(50, pageSize));
    String filter = battleTypeFilter == null ? "" : battleTypeFilter.trim();
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "pvp_room")
          || !PvpMatchService.hasTable(conn, "pvp_room_member")) {
        return List.of();
      }
      Set<String> cols = PvpMatchStore.existingColumns(conn, "pvp_room");
      String secretExpr = cols.contains("is_secret") ? "r.is_secret" : "0";
      String maskExpr = cols.contains("closed_slots_mask") ? "r.closed_slots_mask" : "0";
      String stateClause = waitingOnly ? "r.state='WAITING'" : "r.state IN ('WAITING','PLAYING')";
      String typeClause = filter.isEmpty() ? "" : " AND r.battle_type=?";
      String sql = "SELECT r.room_serial, r.room_name, " + secretExpr + ", r.is_playing, "
          + "r.battle_type, r.map_id, r.fight_end_score, r.max_players, r.is_ranked, "
          + maskExpr + ", (SELECT COUNT(*) FROM pvp_room_member m WHERE m.room_serial=r.room_serial) "
          + "FROM pvp_room r WHERE " + stateClause + typeClause
          + " ORDER BY r.room_serial DESC LIMIT ? OFFSET ?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        int idx = 1;
        if (!filter.isEmpty()) {
          ps.setString(idx++, filter);
        }
        ps.setInt(idx++, safeSize);
        ps.setInt(idx, safePage * safeSize);
        return OrderedResults.read(ps, (rs, pos) -> {
          int maxPlayers = rs.getInt(8);
          int closedMask = rs.getInt(10);
          int closed = Integer.bitCount(closedMask & ((1 << Math.min(30, maxPlayers)) - 1));
          int joinCount = rs.getInt(11);
          int totalOpen = Math.max(joinCount, maxPlayers - closed);
          return new RoomListEntry(rs.getInt(1), rs.getString(2), rs.getInt(3) != 0,
              rs.getInt(4) != 0, rs.getString(5), rs.getString(6), rs.getInt(7),
              joinCount, totalOpen, maxPlayers, rs.getInt(9) != 0);
        });
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to list PvP rooms", failure);
    }
  }

  static String playerChannel(P12WaveStateDao dao, int characterId) {
    if (dao == null || characterId <= 0) {
      return "PVP_CH_1";
    }
    try (Connection conn = dao.database().open()) {
      return PvpMatchStore.readPlayerChannelId(conn, characterId);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read PvP player channel", failure);
    }
  }

  static List<ChannelView> listChannels(P12WaveStateDao dao) {
    if (dao == null) {
      return List.of(new ChannelView("PVP_CH_1", 1, 0, 0, DEFAULT_CHANNEL_MAX_PLAYERS));
    }
    try (Connection conn = dao.database().open()) {
      boolean hasRooms = PvpMatchService.hasTable(conn, "pvp_room")
          && PvpMatchService.hasTable(conn, "pvp_room_member");
      boolean hasChannels = PvpMatchService.hasTable(conn, "pvp_player_channel");
      if (!hasRooms && !hasChannels) {
        return List.of(new ChannelView("PVP_CH_1", 1, 0, 0, DEFAULT_CHANNEL_MAX_PLAYERS));
      }
      var channelNumbers = new java.util.LinkedHashMap<String, Integer>();
      var channelPlayers = new java.util.LinkedHashMap<String, Set<Integer>>();
      var channelRooms = new java.util.LinkedHashMap<String, Integer>();
      if (hasChannels) {
        collectChannelPlayers(conn, channelNumbers, channelPlayers);
      }
      if (hasRooms) {
        collectRoomChannels(conn, channelNumbers, channelPlayers, channelRooms);
      }
      if (channelNumbers.isEmpty()) {
        return List.of(new ChannelView("PVP_CH_1", 1, 0, 0, DEFAULT_CHANNEL_MAX_PLAYERS));
      }
      List<ChannelView> result = new ArrayList<>(channelNumbers.size());
      for (Map.Entry<String, Integer> entry : channelNumbers.entrySet()) {
        String chId = entry.getKey();
        int players = channelPlayers.getOrDefault(chId, Set.of()).size();
        int rooms = channelRooms.getOrDefault(chId, 0);
        result.add(new ChannelView(chId, entry.getValue(), players, rooms, DEFAULT_CHANNEL_MAX_PLAYERS));
      }
      result.sort((a, b) -> {
        int cmp = Integer.compare(a.channelNumber(), b.channelNumber());
        return cmp != 0 ? cmp : a.channelId().compareTo(b.channelId());
      });
      return List.copyOf(result);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to list PvP channels", failure);
    }
  }

  private static void collectChannelPlayers(
      Connection conn, Map<String, Integer> channelNumbers, Map<String, Set<Integer>> channelPlayers)
      throws SQLException {
    String sql = "SELECT channel_id, channel_number, character_id FROM pvp_player_channel";
    try (PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        String chId = rs.getString(1);
        String safeId = chId == null || chId.isBlank() ? "PVP_CH_1" : chId;
        int chNum = Math.max(1, rs.getInt(2));
        channelNumbers.putIfAbsent(safeId, chNum);
        channelPlayers.computeIfAbsent(safeId, k -> new HashSet<>()).add(rs.getInt(3));
      }
    }
  }

  private static void collectRoomChannels(
      Connection conn, Map<String, Integer> channelNumbers,
      Map<String, Set<Integer>> channelPlayers, Map<String, Integer> channelRooms)
      throws SQLException {
    Set<String> cols = PvpMatchStore.existingColumns(conn, "pvp_room");
    String channelExpr = cols.contains("channel_id") ? "r.channel_id" : "'PVP_CH_1'";
    String sql = "SELECT " + channelExpr + " AS ch_id, r.room_serial, m.character_id "
        + "FROM pvp_room r LEFT JOIN pvp_room_member m ON m.room_serial=r.room_serial "
        + "WHERE r.state IN ('WAITING','PLAYING')";
    var seenRooms = new java.util.LinkedHashMap<String, Set<Integer>>();
    try (PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        String chId = rs.getString(1);
        String safeId = chId == null || chId.isBlank() ? "PVP_CH_1" : chId;
        channelNumbers.putIfAbsent(safeId, parseChannelNumberFromId(safeId));
        seenRooms.computeIfAbsent(safeId, k -> new HashSet<>()).add(rs.getInt(2));
        int charId = rs.getInt(3);
        if (!rs.wasNull() && charId > 0) {
          channelPlayers.computeIfAbsent(safeId, k -> new HashSet<>()).add(charId);
        }
      }
    }
    for (Map.Entry<String, Set<Integer>> e : seenRooms.entrySet()) {
      channelRooms.put(e.getKey(), e.getValue().size());
    }
  }

  private static int parseChannelNumberFromId(String channelId) {
    int end = channelId.length();
    int start = end;
    while (start > 0 && Character.isDigit(channelId.charAt(start - 1))) {
      start--;
    }
    if (start == end) {
      return 1;
    }
    try {
      int parsed = Integer.parseInt(channelId.substring(start, end));
      return parsed > 0 ? parsed : 1;
    } catch (NumberFormatException ignored) {
      return 1;
    }
  }

  static List<InviteCandidate> listInvitablePlayers(
      P12WaveStateDao dao, int requesterId, Collection<Session> onlineSessions) {
    if (dao == null || onlineSessions == null || onlineSessions.isEmpty()) {
      return List.of();
    }
    try (Connection conn = dao.database().open()) {
      Set<Integer> busyChars = loadBusyRoomCharacters(conn);
      boolean hasRatings = PvpMatchService.hasTable(conn, "pvp_player_rating");
      int seasonId = hasRatings
          ? PvpMatchStore.readActiveSeasonIdReadOnly(conn)
          : PvpMatchService.DEFAULT_SEASON_ID;
      List<InviteCandidate> candidates = new ArrayList<>();
      Set<Integer> seen = new HashSet<>();
      for (Session s : onlineSessions) {
        if (s == null || s.isRevoked()) {
          continue;
        }
        int cid = s.characterId();
        String account = s.account();
        if (cid <= 0 || cid == requesterId || account == null || account.isBlank()
            || busyChars.contains(cid) || !seen.add(cid)) {
          continue;
        }
        int rating = hasRatings ? readOptionalRating(conn, seasonId, cid) : 0;
        int grade = rating > 0 ? PvpMatchService.gradeForRating(rating) : 0;
        candidates.add(new InviteCandidate(cid, account, rating, grade));
      }
      return List.copyOf(candidates);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to list invitable PvP players", failure);
    }
  }

  private static Set<Integer> loadBusyRoomCharacters(Connection conn) throws SQLException {
    Set<Integer> busy = new HashSet<>();
    if (!PvpMatchService.hasTable(conn, "pvp_room")
        || !PvpMatchService.hasTable(conn, "pvp_room_member")) {
      return busy;
    }
    String sql = "SELECT DISTINCT m.character_id FROM pvp_room_member m "
        + "JOIN pvp_room r ON r.room_serial=m.room_serial WHERE r.state<>'SETTLED'";
    try (PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        busy.add(rs.getInt(1));
      }
    }
    return busy;
  }

  private static int readOptionalRating(Connection conn, int seasonId, int characterId)
      throws SQLException {
    String sql = "SELECT rating FROM pvp_player_rating WHERE season_id=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Math.max(0, rs.getInt(1)) : 0;
      }
    }
  }

  static void populateRoomInfo(RoomSnapshot room, Map<String, Object> overrides) {
    if (room == null) {
      return;
    }
    int joinCount = room.members().size();
    int totalCount = Math.max(joinCount, room.openCapacity());
    String realMap = room.realMapId() == null || room.realMapId().isBlank()
        ? room.mapId() : room.realMapId();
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
    overrides.put("JoinPlayerCount", (long) joinCount);
    overrides.put("TotalPlayerCount", (long) totalCount);
    overrides.put("IsRankGame", room.isRanked());
    overrides.put("RankLimitLow", (long) room.rankLimitLow());
    overrides.put("RankLimitHigh", (long) room.rankLimitHigh());
    overrides.put("MapId", room.mapId());
    overrides.put("RealMapId", realMap);
    overrides.put("PlayerList", encodePlayerList(room));
    overrides.put("PlayerId", room.hostName());
  }

  static ContainerPayload encodePlayerList(RoomSnapshot room) {
    List<byte[]> items = new ArrayList<>(room.members().size());
    for (RoomMemberView m : room.members()) {
      PacketWriter w = new PacketWriter();
      w.u32(m.characterId());
      w.bytes(RoleListBuilder.wstr(m.playerName()));
      w.u32(m.team());
      w.u32(Math.max(0, m.slotIndex()));
      w.u32(m.listType());
      w.u8(m.ready() ? 1 : 0);
      w.u8(m.characterId() == room.hostId() ? 1 : 0);
      w.u32(m.score());
      w.u32(m.kills());
      w.u32(m.deaths());
      items.add(w.toByteArray());
    }
    return ContainerPayload.arrayOf(items, PLAYER_INFO_TYPE16);
  }

  static Packet encodeRoomListAppending(List<RoomListEntry> rooms, boolean isFirstPacket) {
    List<byte[]> items = new ArrayList<>(rooms.size());
    for (RoomListEntry r : rooms) {
      PacketWriter w = new PacketWriter();
      w.u32(r.roomSerial());
      w.u32(r.roomSerial());
      w.bytes(RoleListBuilder.wstr(r.roomName()));
      w.u8(r.isSecret() ? 1 : 0);
      w.u8(r.isPlaying() ? 1 : 0);
      w.bytes(RoleListBuilder.wstr(r.battleType()));
      w.bytes(RoleListBuilder.wstr(r.mapId()));
      w.u32(r.fightEndScore());
      w.u32(r.joinPlayerCount());
      w.u32(r.totalPlayerCount());
      w.u32(r.maxPlayers());
      w.u8(r.isRanked() ? 1 : 0);
      items.add(w.toByteArray());
    }
    return P12BinaryWireCodec.encodeS2c(
        PvpMatchService.OP_S2C_ROOM_LIST_APPENDING,
        Map.of(
            "IsFirstPacket", isFirstPacket,
            "RoomList", ContainerPayload.arrayOf(items, ROOM_LIST_ENTRY_TYPE16)));
  }

  static ContainerPayload encodeChannelList(List<ChannelView> channels) {
    List<byte[]> items = new ArrayList<>(channels.size());
    for (ChannelView ch : channels) {
      PacketWriter w = new PacketWriter();
      w.bytes(RoleListBuilder.wstr(ch.channelId()));
      w.u32(ch.channelNumber());
      w.u32(ch.activePlayers());
      w.u32(ch.activeRooms());
      w.u32(ch.maxPlayers());
      items.add(w.toByteArray());
    }
    return ContainerPayload.arrayOf(items, CHANNEL_INFO_TYPE16);
  }

  static ContainerPayload encodeInvitePlayerList(List<InviteCandidate> candidates) {
    List<byte[]> items = new ArrayList<>(candidates.size());
    for (InviteCandidate c : candidates) {
      PacketWriter w = new PacketWriter();
      w.u32(c.characterId());
      w.bytes(RoleListBuilder.wstr(c.playerName()));
      w.u32(c.rating());
      w.u32(c.grade());
      items.add(w.toByteArray());
    }
    return ContainerPayload.arrayOf(items, INVITE_PLAYER_TYPE16);
  }

  static Map<String, Object> decodeTypedFields(List<FieldSpec> fields, byte[] body) {
    PacketReader reader = new PacketReader(body);
    var out = new java.util.LinkedHashMap<String, Object>(fields.size() * 2);
    for (FieldSpec field : fields) {
      Object value = readTypedField(reader, field);
      String key = out.containsKey(field.name()) ? field.indexedKey() : field.name();
      out.put(key, value);
    }
    if (reader.remaining() != 0) {
      throw new IllegalArgumentException("Unread PVP wire bytes remaining=" + reader.remaining());
    }
    return java.util.Collections.unmodifiableMap(out);
  }

  private static Object readTypedField(PacketReader reader, FieldSpec field) {
    return switch (field.type()) {
      case "bool" -> reader.u8() != 0;
      case "u8", "i8" -> reader.u8();
      case "u16", "i16" -> reader.u16();
      case "u32", "i32" -> reader.u32();
      case "u64", "i64" -> reader.u64();
      case "f32" -> Float.intBitsToFloat((int) reader.u32());
      case "f64" -> Double.longBitsToDouble(reader.u64());
      case "wstring" -> readWstr(reader);
      case "string" -> readNarrowString(reader);
      case "vec2f" -> readVec(reader, 2);
      case "vec3f" -> readVec(reader, 3);
      case "vec4f" -> readVec(reader, 4);
      case "date_time" -> {
        if (reader.u16() != field.tag16() || reader.u16() != P12BinaryWireCodec.DATETIME_TYPE_TAG) {
          throw new IllegalArgumentException("DateTime header mismatch: " + field.name());
        }
        yield reader.u64();
      }
      case "struct_hdr" -> {
        int tag = reader.u16();
        int type = reader.u16();
        if (tag != field.tag16() || type != field.type16()) {
          throw new IllegalArgumentException("Struct header mismatch: " + field.name());
        }
        yield tag + ":" + type;
      }
      case "map" -> {
        if (reader.u16() != field.tag16() || reader.u16() != P12BinaryWireCodec.MAP_TYPE_TAG) {
          throw new IllegalArgumentException("Map header mismatch: " + field.name());
        }
        long count = reader.u32();
        if (count > 0L) {
          throw new IllegalArgumentException("Unexpected non-empty map in PVP reply: " + field.name());
        }
        yield count;
      }
      case "array" -> readTypedArray(reader, field);
      default -> throw new IllegalArgumentException("Unsupported PVP field type: " + field.type());
    };
  }

  private static List<Map<String, Object>> readTypedArray(PacketReader reader, FieldSpec field) {
    if (reader.u16() != field.tag16() || reader.u16() != P12BinaryWireCodec.ARRAY_TYPE_TAG) {
      throw new IllegalArgumentException("Array header mismatch: " + field.name());
    }
    int count = (int) reader.u32();
    List<Map<String, Object>> list = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      if (reader.u16() != P12BinaryWireCodec.itemTag16(i)) {
        throw new IllegalArgumentException("Array item tag mismatch at " + i);
      }
      int elemType = reader.u16();
      list.add(readTypedElement(reader, field.name(), elemType));
    }
    return List.copyOf(list);
  }

  private static Map<String, Object> readTypedElement(
      PacketReader reader, String fieldName, int elemType) {
    if (elemType == CHANNEL_INFO_TYPE16) {
      return Map.of(
          "ChannelId", readWstr(reader),
          "ChannelNumber", reader.u32(),
          "ActivePlayers", reader.u32(),
          "ActiveRooms", reader.u32(),
          "MaxPlayers", reader.u32());
    }
    if (elemType == ROOM_LIST_ENTRY_TYPE16) {
      var m = new java.util.LinkedHashMap<String, Object>();
      m.put("RoomSerial", reader.u32());
      m.put("RoomNumber", reader.u32());
      m.put("RoomName", readWstr(reader));
      m.put("IsSecret", reader.u8() != 0);
      m.put("IsPlaying", reader.u8() != 0);
      m.put("BattleType", readWstr(reader));
      m.put("MapId", readWstr(reader));
      m.put("FightEndScore", reader.u32());
      m.put("JoinPlayerCount", reader.u32());
      m.put("TotalPlayerCount", reader.u32());
      m.put("RoomMaxPlayerCount", reader.u32());
      m.put("IsRankGame", reader.u8() != 0);
      return m;
    }
    if (elemType == PLAYER_INFO_TYPE16) {
      var m = new java.util.LinkedHashMap<String, Object>();
      m.put("CharacterId", reader.u32());
      m.put("PlayerName", readWstr(reader));
      m.put("Team", reader.u32());
      m.put("SlotIndex", reader.u32());
      m.put("ListType", reader.u32());
      m.put("IsReady", reader.u8() != 0);
      m.put("IsHost", reader.u8() != 0);
      m.put("Score", reader.u32());
      m.put("Kills", reader.u32());
      m.put("Deaths", reader.u32());
      return m;
    }
    if (elemType == INVITE_PLAYER_TYPE16) {
      return Map.of(
          "CharacterId", reader.u32(),
          "PlayerName", readWstr(reader),
          "Rating", reader.u32(),
          "Grade", reader.u32());
    }
    throw new IllegalArgumentException("Unknown PVP array element type: " + elemType);
  }

  private static String readWstr(PacketReader reader) {
    int units = reader.u16();
    if (units < 1 || units * 2 > reader.remaining()) {
      throw new IllegalArgumentException("Invalid wstring length: " + units);
    }
    byte[] raw = reader.bytes(units * 2);
    return new String(raw, 0, raw.length - 2, java.nio.charset.StandardCharsets.UTF_16LE);
  }

  private static String readNarrowString(PacketReader reader) {
    int count = reader.u16();
    if (count < 1 || count > reader.remaining()) {
      throw new IllegalArgumentException("Invalid narrow string length: " + count);
    }
    byte[] raw = reader.bytes(count);
    return new String(raw, 0, raw.length - 1, java.nio.charset.StandardCharsets.ISO_8859_1);
  }

  private static List<Float> readVec(PacketReader reader, int dims) {
    List<Float> vals = new ArrayList<>(dims);
    for (int i = 0; i < dims; i++) {
      vals.add(Float.intBitsToFloat((int) reader.u32()));
    }
    return List.copyOf(vals);
  }
}

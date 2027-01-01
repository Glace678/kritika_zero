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
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.pvp.PvpMatchService.DailyPvpRewardResult;
import org.jfzr.pvp.PvpMatchService.MatchHistoryRow;
import org.jfzr.pvp.PvpMatchService.PvpRankRow;
import org.jfzr.pvp.PvpMatchService.SeasonRatingSnapshot;
import org.jfzr.pvp.arena.PvpWirePayloads.PvpModeRecord;

final class PvpMatchViews {
  static final int PACKET_PAGE_SIZE = 100;
  static final int TOURN_RANK_ELEM_TYPE16 = 4822;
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
      return PvpSeasonStore.readActiveSeasonIdReadOnly(conn);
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
      int seasonId = PvpSeasonStore.readActiveSeasonIdReadOnly(conn);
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
      int seasonId = PvpSeasonStore.readActiveSeasonIdReadOnly(conn);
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
      int seasonId = PvpSeasonStore.readActiveSeasonIdReadOnly(conn);
      return queryTopRanks(conn, seasonId, limit);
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
      return queryTopRanks(conn, seasonId, limit);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load PvP season leaderboard", failure);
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
      boolean hasPeak = PvpSchemaStore.hasColumn(conn, "pvp_player_rating", "peak_rating");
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
}

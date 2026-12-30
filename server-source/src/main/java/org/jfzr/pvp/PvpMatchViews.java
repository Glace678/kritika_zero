// 【模块职责】从竞技数据库读取排行榜、本人积分和对局历史，不创建玩家记录。
// 【上游入口与下游输出】大厅和服务查询共用实际评分；个人积分独立于榜单页长。
// 【线程模型与不变量】读取不加写锁；榜单页数与个人摘要来自同一 SQLite 语句。
// 【安全修改指南】榜单展示顺序与既有积分规则保持不变，未参与玩家的积分及段位为零。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.pvp.PvpMatchService.DailyPvpRewardResult;
import org.jfzr.pvp.PvpMatchService.MatchHistoryRow;
import org.jfzr.pvp.PvpMatchService.PvpRankRow;
import org.jfzr.pvp.PvpMatchService.SeasonRatingSnapshot;

final class PvpMatchViews {
  private static final int PACKET_PAGE_SIZE = 100;

  record Summary(int shown, int rating, int grade) {}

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

}

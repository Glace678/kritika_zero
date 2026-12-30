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
import org.jfzr.pvp.PvpMatchService.DailyPvpRewardResult;
import org.jfzr.pvp.PvpMatchService.FinalsRoomJoinResult;
import org.jfzr.pvp.PvpMatchService.MatchHistoryRow;
import org.jfzr.pvp.PvpMatchService.PvpRankRow;
import org.jfzr.pvp.PvpMatchService.SeasonRatingSnapshot;
import org.jfzr.pvp.PvpMatchStore.RoomMemberRow;
import org.jfzr.pvp.PvpMatchStore.RoomSnapshot;
import org.jfzr.pvp.PvpMatchStore.TournamentEntry;
import org.jfzr.pvp.PvpMatchStore.TournamentMatch;
import org.jfzr.pvp.PvpMatchStore.TournamentSchedule;
import org.jfzr.pvp.arena.PvpWirePayloads.PvpModeRecord;

final class PvpMatchViews {
  private static final int PACKET_PAGE_SIZE = 100;
  static final int TOURN_RANK_ELEM_TYPE16 = 4822;

  record Summary(int shown, int rating, int grade) {}

  record RankListSnapshot(
      int shown, int rating, int grade, List<PvpRankRow> topRanks,
      List<PvpRankRow> myRanks, List<PvpModeRecord> recordInfos, long updateTimeMs) {
    static RankListSnapshot empty() {
      return new RankListSnapshot(0, 0, 0, List.of(), List.of(), List.of(), 0L);
    }
  }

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
      List<PvpRankRow> topRanks = queryTopRanks(conn, PACKET_PAGE_SIZE);
      long updateTimeMs = queryLatestUpdateMs(conn);
      PvpRankRow myRow = characterId > 0 ? queryPersonalRank(conn, characterId) : null;
      if (myRow == null) {
        return new RankListSnapshot(
            topRanks.size(), 0, 0, topRanks, List.of(), List.of(), updateTimeMs);
      }
      List<PvpModeRecord> records = queryPersonalRecords(conn, characterId, myRow);
      return new RankListSnapshot(topRanks.size(), myRow.rating(), myRow.gradeNumber(),
          topRanks, List.of(myRow), records, updateTimeMs);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read PvP rank list snapshot", failure);
    }
  }

  private static List<PvpRankRow> queryTopRanks(Connection conn, int limit) throws SQLException {
    String sql = "SELECT character_id, player_name, rating, wins, losses, draws, streak, tier "
        + "FROM pvp_player_rating WHERE season_id=? "
        + "ORDER BY rating DESC, wins DESC, character_id ASC LIMIT ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, PvpMatchService.DEFAULT_SEASON_ID);
      ps.setInt(2, Math.min(200, limit));
      return OrderedResults.read(ps, (row, rank) -> {
        int rating = Math.max(0, row.getInt(3));
        return new PvpRankRow(rank, row.getInt(1), row.getString(2), rating,
            row.getInt(4), row.getInt(5), row.getInt(6), row.getInt(7),
            row.getString(8), PvpMatchService.gradeForRating(rating));
      });
    }
  }

  private static PvpRankRow queryPersonalRank(Connection conn, int characterId) throws SQLException {
    String sql = "SELECT player_name, rating, wins, losses, draws, streak, tier "
        + "FROM pvp_player_rating WHERE character_id=? AND season_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setInt(2, PvpMatchService.DEFAULT_SEASON_ID);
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
        int rank = queryGlobalRankPosition(conn, rawRating, wins, characterId);
        int rating = Math.max(0, rawRating);
        return new PvpRankRow(rank, characterId, name == null ? "" : name, rating,
            wins, losses, draws, streak, tier, PvpMatchService.gradeForRating(rating));
      }
    }
  }

  private static int queryGlobalRankPosition(
      Connection conn, int rawRating, int wins, int characterId) throws SQLException {
    String sql = "SELECT 1 + COUNT(*) FROM pvp_player_rating WHERE season_id=? AND ("
        + "rating > ? OR (rating = ? AND wins > ?) OR (rating = ? AND wins = ? AND character_id < ?))";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, PvpMatchService.DEFAULT_SEASON_ID);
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
      Connection conn, int characterId, PvpRankRow myRow) throws SQLException {
    int maxStreak = queryMaxStreak(conn, characterId);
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
      ps.setInt(3, PvpMatchService.DEFAULT_SEASON_ID);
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

  private static int queryMaxStreak(Connection conn, int characterId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT max_streak FROM pvp_player_rating WHERE character_id=? AND season_id=?")) {
      ps.setInt(1, characterId);
      ps.setInt(2, PvpMatchService.DEFAULT_SEASON_ID);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Math.max(0, rs.getInt(1)) : 0;
      }
    }
  }

  private static long queryLatestUpdateMs(Connection conn) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT COALESCE(MAX(updated_at), 0) FROM pvp_player_rating WHERE season_id=?")) {
      ps.setInt(1, PvpMatchService.DEFAULT_SEASON_ID);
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
    RoomSnapshot room = result.room();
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
}

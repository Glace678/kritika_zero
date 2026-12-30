// 【模块职责】从竞技数据库读取排行榜、本人积分和对局历史，不创建玩家记录。
// 【上游入口与下游输出】大厅和服务查询共用实际评分；个人积分独立于榜单页长。
// 【线程模型与不变量】读取不加写锁；榜单页数与个人摘要来自同一 SQLite 语句。
// 【安全修改指南】榜单展示顺序与既有积分规则保持不变，未参与玩家的积分及段位为零。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.pvp.PvpMatchService.MatchHistoryRow;
import org.jfzr.pvp.PvpMatchService.PvpRankRow;

final class PvpMatchViews {
  static final int PACKET_PAGE_SIZE = 100;

  record Summary(int shown, int rating, int grade) {}

  record RankListView(
      List<PvpRankRow> topRankList,
      List<PvpRankRow> myRankList,
      int listCount,
      int rating,
      int grade,
      int wins,
      int losses,
      long updatedAt) {}

  record ScoreBoardEntry(
      int characterId, String playerName, int team, int slotIndex, int kills, int deaths, int score) {}

  record MvpView(
      boolean found,
      String mvpName,
      int classId,
      int winningStreak,
      int winCount,
      int deltaPoint,
      boolean ranked) {}

  record ReviveView(boolean allowed, String playerName, int positionIndex) {}

  private record RatingSnapshot(
      String playerName, int rawRating, int rating, int wins, int losses, int draws,
      int streak, String tier, int grade) {}

  private record LatestHistory(
      int roomSerial, int winnerId, int loserId, int mvpId,
      int winnerBefore, int winnerAfter, int loserBefore, int loserAfter) {}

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
    return leaderboardPage(dao, 1, Math.min(200, limit));
  }

  static List<PvpRankRow> leaderboardPage(P12WaveStateDao dao, int page, int pageSize) {
    if (dao == null || pageSize <= 0) {
      return List.of();
    }
    int safePage = Math.max(1, page);
    int safeSize = Math.min(200, pageSize);
    long offset = (long) (safePage - 1) * safeSize;
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "pvp_player_rating")) {
        return List.of();
      }
      return readRankPage(conn, safeSize, offset);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load PvP leaderboard", failure);
    }
  }

  static RankListView rankList(P12WaveStateDao dao, int characterId, int page, int pageSize) {
    if (dao == null) {
      return new RankListView(List.of(), List.of(), 0, 0, 0, 0, 0, 0L);
    }
    int safePage = Math.max(1, page);
    int safeSize = pageSize <= 0 ? PACKET_PAGE_SIZE : Math.min(PACKET_PAGE_SIZE, pageSize);
    long offset = (long) (safePage - 1) * safeSize;
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "pvp_player_rating")) {
        return readUnrankedRecordOnly(conn, characterId);
      }
      List<PvpRankRow> topRows = readRankPage(conn, safeSize, offset);
      long updatedAt = readMaxRatingUpdatedAt(conn);
      RatingSnapshot self = readRatingSnapshot(conn, characterId);
      if (self == null) {
        int[] histRecord = readHistoryWinLoss(conn, characterId);
        return new RankListView(
            topRows, List.of(), topRows.size(), 0, 0, histRecord[0], histRecord[1], updatedAt);
      }
      int selfRank = readPlayerRank(conn, characterId, self.rawRating(), self.wins());
      PvpRankRow myRow = new PvpRankRow(
          selfRank, characterId, self.playerName(), self.rating(), self.wins(),
          self.losses(), self.draws(), self.streak(), self.tier(), self.grade());
      return new RankListView(
          topRows, List.of(myRow), topRows.size(), self.rating(), self.grade(),
          self.wins(), self.losses(), updatedAt);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load PvP rank list view", failure);
    }
  }

  static List<ScoreBoardEntry> scoreBoard(P12WaveStateDao dao, int characterId) {
    if (dao == null || characterId <= 0) {
      return List.of();
    }
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "pvp_room")
          || !PvpMatchService.hasTable(conn, "pvp_room_member")) {
        return List.of();
      }
      int roomSerial = findScoreBoardRoom(conn, characterId);
      if (roomSerial <= 0) {
        return List.of();
      }
      String sql = "SELECT character_id, player_name, team, slot_index, kills, deaths, score "
          + "FROM pvp_room_member WHERE room_serial=? "
          + "ORDER BY team ASC, slot_index ASC, character_id ASC";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, roomSerial);
        return OrderedResults.read(ps, (row, ordinal) -> new ScoreBoardEntry(
            row.getInt(1), safeString(row.getString(2)), row.getInt(3), row.getInt(4),
            Math.max(0, row.getInt(5)), Math.max(0, row.getInt(6)), Math.max(0, row.getInt(7))));
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load PvP scoreboard", failure);
    }
  }

  static MvpView latestMvp(P12WaveStateDao dao, int characterId, String fallbackName) {
    if (dao == null || characterId <= 0) {
      return new MvpView(false, "", 0, 0, 0, 0, false);
    }
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "pvp_match_history")) {
        return new MvpView(false, "", 0, 0, 0, 0, false);
      }
      LatestHistory latest = readLatestHistory(conn, characterId);
      if (latest == null) {
        return new MvpView(false, "", 0, 0, 0, 0, false);
      }
      int mvpId = latest.mvpId() > 0 ? latest.mvpId() : latest.winnerId();
      boolean ranked = resolveRoomRanked(conn, latest);
      RatingSnapshot mvpRating = PvpMatchService.hasTable(conn, "pvp_player_rating")
          ? readRatingSnapshot(conn, mvpId) : null;
      String mvpName = resolveMvpName(conn, latest.roomSerial(), mvpId, mvpRating, characterId, fallbackName);
      int classId = readCharacterClassId(conn, mvpId);
      int streak = mvpRating == null ? 0 : mvpRating.streak();
      int winCount = mvpRating == null ? 0 : Math.max(0, mvpRating.wins());
      int deltaPoint = Math.max(0, latest.winnerAfter() - latest.winnerBefore());
      return new MvpView(true, mvpName, classId, streak, winCount, deltaPoint, ranked);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load PvP MVP view", failure);
    }
  }

  static ReviveView reviveState(P12WaveStateDao dao, int characterId, String fallbackName) {
    if (dao == null || characterId <= 0) {
      return new ReviveView(false, "", 0);
    }
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "pvp_room")
          || !PvpMatchService.hasTable(conn, "pvp_room_member")) {
        return new ReviveView(false, "", 0);
      }
      String sql = "SELECT m.player_name, m.slot_index FROM pvp_room r "
          + "JOIN pvp_room_member m ON m.room_serial=r.room_serial "
          + "WHERE m.character_id=? AND r.state='PLAYING' "
          + "ORDER BY r.room_serial DESC LIMIT 1";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          if (!rs.next()) {
            return new ReviveView(false, "", 0);
          }
          String memberName = safeString(rs.getString(1));
          String resolved = memberName.isBlank() ? safeString(fallbackName) : memberName;
          return new ReviveView(true, resolved, Math.max(0, rs.getInt(2)));
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load PvP revive state", failure);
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

  private static RankListView readUnrankedRecordOnly(Connection conn, int characterId) throws SQLException {
    int[] histRecord = readHistoryWinLoss(conn, characterId);
    return new RankListView(List.of(), List.of(), 0, 0, 0, histRecord[0], histRecord[1], 0L);
  }

  private static List<PvpRankRow> readRankPage(Connection conn, int limit, long offset)
      throws SQLException {
    String sql = "SELECT character_id, player_name, rating, wins, losses, draws, streak, tier "
        + "FROM pvp_player_rating ORDER BY rating DESC, wins DESC, character_id ASC LIMIT ? OFFSET ?";
    int baseRank = (int) Math.min(Integer.MAX_VALUE - limit, offset);
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, limit);
      ps.setLong(2, offset);
      return OrderedResults.read(ps, (row, ordinal) -> {
        int rating = Math.max(0, row.getInt(3));
        return new PvpRankRow(baseRank + ordinal, row.getInt(1), safeString(row.getString(2)),
            rating, Math.max(0, row.getInt(4)), Math.max(0, row.getInt(5)),
            Math.max(0, row.getInt(6)), row.getInt(7), safeString(row.getString(8)),
            PvpMatchService.gradeForRating(rating));
      });
    }
  }

  private static RatingSnapshot readRatingSnapshot(Connection conn, int characterId)
      throws SQLException {
    String sql = "SELECT player_name, rating, wins, losses, draws, streak, tier "
        + "FROM pvp_player_rating WHERE character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        int rawRating = rs.getInt(2);
        int clamped = Math.max(0, rawRating);
        return new RatingSnapshot(
            safeString(rs.getString(1)), rawRating, clamped,
            Math.max(0, rs.getInt(3)), Math.max(0, rs.getInt(4)), Math.max(0, rs.getInt(5)),
            rs.getInt(6), safeString(rs.getString(7)), PvpMatchService.gradeForRating(clamped));
      }
    }
  }

  private static int readPlayerRank(Connection conn, int characterId, int rawRating, int wins)
      throws SQLException {
    String sql = "SELECT 1 + COUNT(*) FROM pvp_player_rating "
        + "WHERE rating>? OR (rating=? AND wins>?) OR (rating=? AND wins=? AND character_id<?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, rawRating);
      ps.setInt(2, rawRating);
      ps.setInt(3, wins);
      ps.setInt(4, rawRating);
      ps.setInt(5, wins);
      ps.setInt(6, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 1;
      }
    }
  }

  private static long readMaxRatingUpdatedAt(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("SELECT COALESCE(MAX(updated_at), 0) FROM pvp_player_rating")) {
      return rs.next() ? Math.max(0L, rs.getLong(1)) : 0L;
    }
  }

  private static int[] readHistoryWinLoss(Connection conn, int characterId) throws SQLException {
    if (characterId <= 0 || !PvpMatchService.hasTable(conn, "pvp_match_history")) {
      return new int[] {0, 0};
    }
    String sql = "SELECT "
        + "COALESCE(SUM(CASE WHEN winner_id=? AND is_draw=0 THEN 1 ELSE 0 END), 0), "
        + "COALESCE(SUM(CASE WHEN loser_id=? AND is_draw=0 THEN 1 ELSE 0 END), 0) "
        + "FROM pvp_match_history WHERE winner_id=? OR loser_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setInt(2, characterId);
      ps.setInt(3, characterId);
      ps.setInt(4, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? new int[] {rs.getInt(1), rs.getInt(2)} : new int[] {0, 0};
      }
    }
  }

  private static int findScoreBoardRoom(Connection conn, int characterId) throws SQLException {
    String sql = "SELECT r.room_serial FROM pvp_room r "
        + "JOIN pvp_room_member m ON m.room_serial=r.room_serial "
        + "WHERE m.character_id=? "
        + "ORDER BY CASE WHEN r.state<>'SETTLED' THEN 0 ELSE 1 END, r.room_serial DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static LatestHistory readLatestHistory(Connection conn, int characterId)
      throws SQLException {
    String sql = "SELECT room_serial, winner_id, loser_id, mvp_id, "
        + "winner_rating_before, winner_rating_after, loser_rating_before, loser_rating_after "
        + "FROM pvp_match_history WHERE winner_id=? OR loser_id=? ORDER BY match_id DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new LatestHistory(
            rs.getInt(1), rs.getInt(2), rs.getInt(3), rs.getInt(4),
            rs.getInt(5), rs.getInt(6), rs.getInt(7), rs.getInt(8));
      }
    }
  }

  private static boolean resolveRoomRanked(Connection conn, LatestHistory latest)
      throws SQLException {
    if (PvpMatchService.hasTable(conn, "pvp_room")) {
      String sql = "SELECT is_ranked FROM pvp_room WHERE room_serial=?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, latest.roomSerial());
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) {
            return rs.getInt(1) != 0;
          }
        }
      }
    }
    return latest.winnerAfter() != latest.winnerBefore()
        || latest.loserAfter() != latest.loserBefore();
  }

  private static String resolveMvpName(
      Connection conn, int roomSerial, int mvpId, RatingSnapshot mvpRating,
      int characterId, String fallbackName) throws SQLException {
    if (PvpMatchService.hasTable(conn, "pvp_room_member")) {
      String sql = "SELECT player_name FROM pvp_room_member WHERE room_serial=? AND character_id=?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, roomSerial);
        ps.setInt(2, mvpId);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) {
            String fromMember = safeString(rs.getString(1));
            if (!fromMember.isBlank()) {
              return fromMember;
            }
          }
        }
      }
    }
    if (mvpRating != null && !mvpRating.playerName().isBlank()) {
      return mvpRating.playerName();
    }
    if (mvpId == characterId) {
      return safeString(fallbackName);
    }
    return "";
  }

  private static int readCharacterClassId(Connection conn, int characterId) throws SQLException {
    if (characterId <= 0 || !hasColumn(conn, "game_character", "class_id")) {
      return 0;
    }
    try (PreparedStatement ps = conn.prepareStatement("SELECT class_id FROM game_character WHERE id=?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static boolean hasColumn(Connection conn, String tableName, String columnName)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, tableName)) {
      return false;
    }
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("PRAGMA table_info(" + tableName + ")")) {
      while (rs.next()) {
        if (columnName.equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }

  private static String safeString(String value) {
    return value == null ? "" : value;
  }
}

// 【职责】赛季轮换、积分、战绩及每日对局进度。
// 【上下游】在结算事务内读取赛季、更新评分和落地对局。
// 【不变量】不改软重置、积分、奖励公式或 SQL 的执行顺序。
// 【修改指引】检查跨赛季排名、每日对局数与队伍胜负结算。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.jfzr.pvp.arena.PracticeRating;
import org.jfzr.pvp.arena.PvpScoreBoardQueries;

final class PvpSeasonStore {
  private PvpSeasonStore() {}

  static int activeSeasonId(Connection conn) throws SQLException {
    return readActiveSeasonIdReadOnly(conn);
  }

  static int readActiveSeasonIdReadOnly(Connection conn) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "pvp_season_state")) {
      return PvpMatchService.DEFAULT_SEASON_ID;
    }
    boolean hasActive = PvpSchemaStore.hasColumn(conn, "pvp_season_state", "is_active");
    String sql = hasActive
        ? "SELECT COALESCE((SELECT season_id FROM pvp_season_state WHERE is_active=1 ORDER BY season_id DESC LIMIT 1), "
            + "(SELECT MAX(season_id) FROM pvp_season_state), ?)"
        : "SELECT COALESCE((SELECT MAX(season_id) FROM pvp_season_state), ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, PvpMatchService.DEFAULT_SEASON_ID);
      try (ResultSet rs = ps.executeQuery()) {
        int id = rs.next() ? rs.getInt(1) : PvpMatchService.DEFAULT_SEASON_ID;
        return id > 0 ? id : PvpMatchService.DEFAULT_SEASON_ID;
      }
    }
  }

  static PvpMatchService.SeasonRotationResult rotateSeason(Connection conn, long nowMs)
      throws SQLException {
    int prevSeason = activeSeasonId(conn);
    int nextSeason = prevSeason + 1;
    try (PreparedStatement closePrev = conn.prepareStatement(
        "INSERT INTO pvp_season_state(season_id,is_ended,ended_at,is_active,started_at) "
            + "VALUES(?,1,?,0,0) ON CONFLICT(season_id) DO UPDATE SET "
            + "is_ended=1, ended_at=CASE WHEN ended_at=0 THEN excluded.ended_at ELSE ended_at END, "
            + "is_active=0")) {
      closePrev.setInt(1, prevSeason);
      closePrev.setLong(2, nowMs);
      closePrev.executeUpdate();
    }
    try (PreparedStatement openNext = conn.prepareStatement(
        "INSERT INTO pvp_season_state(season_id,is_ended,ended_at,is_active,started_at) "
            + "VALUES(?,0,0,1,?) ON CONFLICT(season_id) DO UPDATE SET "
            + "is_ended=0, ended_at=0, is_active=1, started_at=excluded.started_at")) {
      openNext.setInt(1, nextSeason);
      openNext.setLong(2, nowMs);
      openNext.executeUpdate();
    }
    int carried = carryOverRatingsWithSoftReset(conn, prevSeason, nextSeason, nowMs);
    return new PvpMatchService.SeasonRotationResult(true, prevSeason, nextSeason, carried);
  }

  private static int carryOverRatingsWithSoftReset(
      Connection conn, int prevSeason, int nextSeason, long nowMs) throws SQLException {
    String selectSql = "SELECT character_id, player_name, rating, deviation "
        + "FROM pvp_player_rating WHERE season_id=? ORDER BY character_id ASC";
    String insertSql = "INSERT OR IGNORE INTO pvp_player_rating("
        + "season_id,character_id,player_name,rating,peak_rating,deviation,volatility,"
        + "wins,losses,draws,streak,max_streak,tier,season_reward_claimed,updated_at) "
        + "VALUES(?,?,?,?,?,?,?,0,0,0,0,0,?,0,?)";
    int carried = 0;
    try (PreparedStatement sel = conn.prepareStatement(selectSql);
        PreparedStatement ins = conn.prepareStatement(insertSql)) {
      sel.setInt(1, prevSeason);
      try (ResultSet rs = sel.executeQuery()) {
        while (rs.next()) {
          int charId = rs.getInt(1);
          String name = rs.getString(2);
          int resetRating = PvpMatchService.softResetRating(rs.getInt(3));
          double resetDev = Math.min(350.0, Math.max(rs.getDouble(4), 250.0));
          ins.setInt(1, nextSeason);
          ins.setInt(2, charId);
          ins.setString(3, name == null ? "" : name);
          ins.setInt(4, resetRating);
          ins.setInt(5, resetRating);
          ins.setDouble(6, resetDev);
          ins.setDouble(7, PracticeRating.initial().volatility());
          ins.setString(8, PvpMatchService.tierForRating(resetRating));
          ins.setLong(9, nowMs);
          carried += ins.executeUpdate();
        }
      }
    }
    return carried;
  }

  static int[] ensurePlayerRating(Connection conn, int characterId, String name, long now)
      throws SQLException {
    return ensurePlayerRating(conn, activeSeasonId(conn), characterId, name, now);
  }

  static int[] ensurePlayerRating(
      Connection conn, int seasonId, int characterId, String name, long now) throws SQLException {
    String safeName = name == null ? "" : name;
    String upsert = "INSERT OR IGNORE INTO pvp_player_rating("
        + "season_id,character_id,player_name,rating,peak_rating,deviation,volatility,"
        + "wins,losses,draws,streak,max_streak,tier,season_reward_claimed,updated_at) "
        + "VALUES(?,?,?,1500,1500,350.0,0.06,0,0,0,0,0,'SILVER',0,?)";
    try (PreparedStatement ps = conn.prepareStatement(upsert)) {
      ps.setInt(1, seasonId);
      ps.setInt(2, characterId);
      ps.setString(3, safeName);
      ps.setLong(4, now);
      ps.executeUpdate();
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT rating, wins, losses FROM pvp_player_rating WHERE season_id=? AND character_id=?")) {
      ps.setInt(1, seasonId);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? new int[] {rs.getInt(1), rs.getInt(2), rs.getInt(3)}
            : new int[] {PracticeRating.START, 0, 0};
      }
    }
  }

  static PracticeRating loadPracticeRating(Connection conn, int seasonId, int characterId, long now)
      throws SQLException {
    ensurePlayerRating(conn, seasonId, characterId, "", now);
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT rating, deviation, volatility FROM pvp_player_rating "
            + "WHERE season_id=? AND character_id=?")) {
      ps.setInt(1, seasonId);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return PracticeRating.initial();
        }
        return new PracticeRating(rs.getDouble(1), rs.getDouble(2), rs.getDouble(3));
      }
    }
  }

  static void applyRatingUpdate(
      Connection conn, int seasonId, int characterId, PracticeRating next, int rounded,
      int winDelta, int lossDelta, int drawDelta, long now) throws SQLException {
    int clamped = Math.max(0, rounded);
    String sql = "UPDATE pvp_player_rating SET rating=?, peak_rating=MAX(peak_rating, ?), "
        + "deviation=?, volatility=?, wins=wins+?, losses=losses+?, draws=draws+?, "
        + "streak=CASE WHEN ?>0 THEN streak+1 WHEN ?>0 THEN 0 ELSE streak END, "
        + "max_streak=MAX(max_streak, CASE WHEN ?>0 THEN streak+1 ELSE max_streak END), "
        + "tier=?, updated_at=? WHERE season_id=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, clamped);
      ps.setInt(2, clamped);
      ps.setDouble(3, next.deviation());
      ps.setDouble(4, next.volatility());
      ps.setInt(5, winDelta);
      ps.setInt(6, lossDelta);
      ps.setInt(7, drawDelta);
      ps.setInt(8, winDelta);
      ps.setInt(9, lossDelta);
      ps.setInt(10, winDelta);
      ps.setString(11, PvpMatchService.tierForRating(clamped));
      ps.setLong(12, now);
      ps.setInt(13, seasonId);
      ps.setInt(14, characterId);
      ps.executeUpdate();
    }
  }

  static int readRatingPoints(Connection conn, int seasonId, int characterId) throws SQLException {
    String sql = "SELECT rating FROM pvp_player_rating WHERE season_id=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : PracticeRating.START;
      }
    }
  }

  static boolean isSeasonEnded(Connection conn, int seasonId) throws SQLException {
    String sql = "SELECT is_ended FROM pvp_season_state WHERE season_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getInt(1) == 1;
      }
    }
  }

  static long insertMatchHistory(
      Connection conn, int roomSerial, int seasonId, int winnerId, int loserId, boolean draw,
      int wBefore, int wAfter, int lBefore, int lAfter, long now) throws SQLException {
    String mode = "ARENA";
    int winnerScore = 0;
    int loserScore = 0;
    try (PreparedStatement info = conn.prepareStatement(
        "SELECT r.mode, r.red_score, r.blue_score, "
            + "(SELECT team FROM pvp_room_member WHERE room_serial=r.room_serial AND character_id=?) "
            + "FROM pvp_room r WHERE r.room_serial=?")) {
      info.setInt(1, winnerId);
      info.setInt(2, roomSerial);
      try (ResultSet rs = info.executeQuery()) {
        if (rs.next()) {
          String rawMode = rs.getString(1);
          mode = rawMode == null || rawMode.isBlank() ? "ARENA" : rawMode;
          int red = rs.getInt(2);
          int blue = rs.getInt(3);
          int winnerTeam = rs.getInt(4);
          winnerScore = winnerTeam == 2 ? blue : red;
          loserScore = winnerTeam == 2 ? red : blue;
        }
      }
    }
    int mvpId = PvpScoreBoardQueries.resolveMvpCandidate(conn, roomSerial, winnerId, draw);
    if (mvpId <= 0) {
      mvpId = winnerId;
    }
    String sql = "INSERT INTO pvp_match_history(room_serial,season_id,mode,winner_id,loser_id,"
        + "is_draw,winner_rating_before,winner_rating_after,loser_rating_before,loser_rating_after,"
        + "winner_score,loser_score,mvp_id,settled_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
      ps.setInt(1, roomSerial);
      ps.setInt(2, seasonId);
      ps.setString(3, mode);
      ps.setInt(4, winnerId);
      ps.setInt(5, loserId);
      ps.setInt(6, draw ? 1 : 0);
      ps.setInt(7, wBefore);
      ps.setInt(8, wAfter);
      ps.setInt(9, lBefore);
      ps.setInt(10, lAfter);
      ps.setInt(11, winnerScore);
      ps.setInt(12, loserScore);
      ps.setInt(13, mvpId);
      ps.setLong(14, now);
      ps.executeUpdate();
      try (ResultSet keys = ps.getGeneratedKeys()) {
        return keys.next() ? keys.getLong(1) : 0L;
      }
    }
  }

  static void recordDailyMatchProgress(
      Connection conn, String dayKey, int characterId, boolean won, long nowMs)
      throws SQLException {
    String sql = "INSERT INTO pvp_daily_reward_progress("
        + "day_key,character_id,matches_played,wins,participation_claimed,first_win_claimed,"
        + "reward_gold,reward_points,updated_at) VALUES(?,?,1,?,0,0,0,0,?) "
        + "ON CONFLICT(day_key,character_id) DO UPDATE SET "
        + "matches_played=matches_played+1, wins=wins+excluded.wins, updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, dayKey);
      ps.setInt(2, characterId);
      ps.setInt(3, won ? 1 : 0);
      ps.setLong(4, nowMs);
      ps.executeUpdate();
    }
  }

  static void markRoomSettled(Connection conn, int roomSerial, long now) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE pvp_room SET is_playing=0, state='SETTLED', updated_at=? WHERE room_serial=?")) {
      ps.setLong(1, now);
      ps.setInt(2, roomSerial);
      ps.executeUpdate();
    }
  }
}

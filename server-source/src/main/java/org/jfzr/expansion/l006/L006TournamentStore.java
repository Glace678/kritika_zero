// 【模块职责】封装 L006 原子赛程守卫层的 SQLite 锁表与锦标赛读写语句。
// 【上游入口与下游输出】仅由 L006TournamentGuardService 在 runAtomic 事务内调用，读写 pvp_tournament_* 与 l006_tourn_crown_lock。
// 【线程模型与不变量】所有方法无状态且要求调用方已持有 SQLite 写事务（BEGIN IMMEDIATE），严禁吞掉 SQLException。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更锁表字段或淘汰推进 SQL 后必须运行 L006TournamentAntiCheatTest。
package org.jfzr.expansion.l006;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.expansion.l006.L006TournamentGuardService.CrownLockRow;

final class L006TournamentStore {
  static final String CROWN_LOCK_DDL =
      "CREATE TABLE IF NOT EXISTS l006_tourn_crown_lock ("
          + "season_id INTEGER PRIMARY KEY, "
          + "winner_oid INTEGER NOT NULL CHECK(winner_oid > 0), "
          + "winner_name TEXT NOT NULL CHECK(length(winner_name) > 0), "
          + "crowned_at INTEGER NOT NULL)";

  record EntryRow(
      int seasonId, int characterId, String playerName, String state, int roomSerial, int finalsRound) {}

  record RoomRow(int roomSerial, String mode, String state) {}

  record MatchRow(
      long matchId, int seasonId, int roundNumber,
      int redCharacterId, String redPlayerName,
      int blueCharacterId, String bluePlayerName,
      int roomSerial, String state) {}

  private L006TournamentStore() {}

  static void ensureCrownLockTable(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(CROWN_LOCK_DDL);
    }
  }

  static boolean hasTable(Connection conn, String tableName) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  static String loadSchedulePhase(Connection conn, int seasonId) throws SQLException {
    if (!hasTable(conn, "pvp_tournament_schedule")) {
      return null;
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT phase FROM pvp_tournament_schedule WHERE season_id=?")) {
      ps.setInt(1, seasonId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  static EntryRow loadEntry(Connection conn, int seasonId, int characterId) throws SQLException {
    if (!hasTable(conn, "pvp_tournament_entry")) {
      return null;
    }
    String sql = "SELECT season_id, character_id, player_name, state, room_serial, finals_round "
        + "FROM pvp_tournament_entry WHERE season_id=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? readEntryRow(rs) : null;
      }
    }
  }

  private static EntryRow readEntryRow(ResultSet rs) throws SQLException {
    return new EntryRow(
        rs.getInt(1), rs.getInt(2), rs.getString(3), rs.getString(4), rs.getInt(5), rs.getInt(6));
  }

  static boolean hasActiveTournamentMatch(Connection conn, int seasonId, int characterId)
      throws SQLException {
    String sql = "SELECT 1 FROM pvp_tournament_match WHERE season_id=? AND state<>'SETTLED' "
        + "AND (red_character_id=? OR blue_character_id=?) LIMIT 1";
    return queryExists(conn, "pvp_tournament_match", sql, seasonId, characterId, characterId);
  }

  static boolean hasActiveTournamentRoom(Connection conn, int characterId) throws SQLException {
    if (!hasTable(conn, "pvp_room")) {
      return false;
    }
    String sql = "SELECT 1 FROM pvp_room_member m "
        + "JOIN pvp_room r ON r.room_serial = m.room_serial "
        + "WHERE m.character_id=? AND r.state IN ('WAITING','PLAYING') "
        + "AND r.mode IN ('TOURNAMENT_PRELIM','TOURNAMENT_FINALS') LIMIT 1";
    return queryExists(conn, "pvp_room_member", sql, characterId);
  }

  private static boolean queryExists(Connection conn, String table, String sql, int... params)
      throws SQLException {
    if (!hasTable(conn, table)) {
      return false;
    }
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        ps.setInt(i + 1, params[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  static boolean cancelRegisteredEntry(
      Connection conn, int seasonId, int characterId, long nowMs) throws SQLException {
    String sql = "UPDATE pvp_tournament_entry SET state='CANCELLED', room_serial=0, updated_at=? "
        + "WHERE season_id=? AND character_id=? AND state='REGISTERED' AND room_serial=0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, nowMs);
      ps.setInt(2, seasonId);
      ps.setInt(3, characterId);
      return ps.executeUpdate() > 0;
    }
  }

  static RoomRow loadRoom(Connection conn, int roomSerial) throws SQLException {
    if (!hasTable(conn, "pvp_room")) {
      return null;
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT room_serial, mode, state FROM pvp_room WHERE room_serial=?")) {
      ps.setInt(1, roomSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? new RoomRow(rs.getInt(1), rs.getString(2), rs.getString(3)) : null;
      }
    }
  }

  static MatchRow loadFinalsMatchByRoom(Connection conn, int roomSerial) throws SQLException {
    if (!hasTable(conn, "pvp_tournament_match")) {
      return null;
    }
    String sql = "SELECT match_id, season_id, round_number, red_character_id, red_player_name, "
        + "blue_character_id, blue_player_name, room_serial, state "
        + "FROM pvp_tournament_match WHERE room_serial=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new MatchRow(
            rs.getLong(1), rs.getInt(2), rs.getInt(3),
            rs.getInt(4), rs.getString(5), rs.getInt(6), rs.getString(7),
            rs.getInt(8), rs.getString(9));
      }
    }
  }

  static boolean isRoomMember(Connection conn, int roomSerial, int characterId) throws SQLException {
    return queryExists(
        conn,
        "pvp_room_member",
        "SELECT 1 FROM pvp_room_member WHERE room_serial=? AND character_id=? LIMIT 1",
        roomSerial,
        characterId);
  }

  static boolean removeRoomMember(Connection conn, int roomSerial, int characterId)
      throws SQLException {
    if (!hasTable(conn, "pvp_room_member")) {
      return false;
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "DELETE FROM pvp_room_member WHERE room_serial=? AND character_id=?")) {
      ps.setInt(1, roomSerial);
      ps.setInt(2, characterId);
      return ps.executeUpdate() > 0;
    }
  }

  static boolean markRoomSettled(Connection conn, int roomSerial, long nowMs) throws SQLException {
    String sql = "UPDATE pvp_room SET is_playing=0, state='SETTLED', updated_at=? "
        + "WHERE room_serial=? AND state IN ('WAITING','PLAYING')";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, nowMs);
      ps.setInt(2, roomSerial);
      return ps.executeUpdate() > 0;
    }
  }

  static boolean settleFinalsMatch(
      Connection conn, long matchId, int winnerId, String winnerName, boolean redWon, long nowMs)
      throws SQLException {
    String sql = "UPDATE pvp_tournament_match SET winner_character_id=?, winner_player_name=?, "
        + "red_wins=red_wins+?, blue_wins=blue_wins+?, state='SETTLED', updated_at=? "
        + "WHERE match_id=? AND state<>'SETTLED'";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, winnerId);
      ps.setString(2, winnerName);
      ps.setInt(3, redWon ? 1 : 0);
      ps.setInt(4, redWon ? 0 : 1);
      ps.setLong(5, nowMs);
      ps.setLong(6, matchId);
      return ps.executeUpdate() > 0;
    }
  }

  static int countQualifiedFinalists(Connection conn, int seasonId) throws SQLException {
    return queryCount(conn, "pvp_tournament_entry",
        "SELECT COUNT(*) FROM pvp_tournament_entry WHERE season_id=? AND state='QUALIFIED_FINALS'",
        seasonId);
  }

  static int countActivePrelimOrRegistered(Connection conn, int seasonId) throws SQLException {
    return queryCount(conn, "pvp_tournament_entry",
        "SELECT COUNT(*) FROM pvp_tournament_entry WHERE season_id=? "
            + "AND state IN ('REGISTERED','PRELIM_MATCHING')",
        seasonId);
  }

  static int countUnsettledMatches(Connection conn, int seasonId) throws SQLException {
    return queryCount(conn, "pvp_tournament_match",
        "SELECT COUNT(*) FROM pvp_tournament_match WHERE season_id=? AND state<>'SETTLED'",
        seasonId);
  }

  private static int queryCount(Connection conn, String table, String sql, int seasonId)
      throws SQLException {
    if (!hasTable(conn, table)) {
      return 0;
    }
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  static boolean markEliminated(
      Connection conn, int seasonId, int loserId, int finalsRank, long nowMs) throws SQLException {
    String sql = "UPDATE pvp_tournament_entry SET state='ELIMINATED', finals_rank=?, room_serial=0, "
        + "updated_at=? WHERE season_id=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, finalsRank);
      ps.setLong(2, nowMs);
      ps.setInt(3, seasonId);
      ps.setInt(4, loserId);
      return ps.executeUpdate() > 0;
    }
  }

  static boolean clearEntryRoomSerial(
      Connection conn, int seasonId, int characterId, long nowMs) throws SQLException {
    String sql = "UPDATE pvp_tournament_entry SET room_serial=0, updated_at=? "
        + "WHERE season_id=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, nowMs);
      ps.setInt(2, seasonId);
      ps.setInt(3, characterId);
      return ps.executeUpdate() > 0;
    }
  }

  static void advanceWinnerRound(
      Connection conn, int seasonId, int winnerId, int nextRound, long nowMs) throws SQLException {
    String sql = "UPDATE pvp_tournament_entry SET finals_round=?, room_serial=0, updated_at=? "
        + "WHERE season_id=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, nextRound);
      ps.setLong(2, nowMs);
      ps.setInt(3, seasonId);
      ps.setInt(4, winnerId);
      ps.executeUpdate();
    }
  }

  static void pairNextRoundFinalists(Connection conn, int seasonId, int round, long nowMs)
      throws SQLException {
    int targetRound = round;
    List<EntryRow> unpaired = findUnpairedFinalists(conn, seasonId, round);
    if (unpaired.size() < 2) {
      List<EntryRow> idle = findIdleQualifiedFinalists(conn, seasonId);
      if (idle.size() < 2) {
        return;
      }
      for (EntryRow row : idle) {
        targetRound = Math.max(targetRound, row.finalsRound());
      }
      for (EntryRow row : idle) {
        if (row.finalsRound() < targetRound) {
          alignFinalistRound(conn, seasonId, row.characterId(), targetRound, nowMs);
        }
      }
      unpaired = idle;
    }
    int slot = nextSlotIndex(conn, seasonId, targetRound);
    for (int i = 0; i + 1 < unpaired.size(); i += 2) {
      insertScheduledMatch(
          conn, seasonId, targetRound, slot++, unpaired.get(i), unpaired.get(i + 1), nowMs);
    }
    recordScheduleRound(conn, seasonId, targetRound, nowMs);
  }

  private static List<EntryRow> findUnpairedFinalists(Connection conn, int seasonId, int round)
      throws SQLException {
    String sql = "SELECT e.season_id, e.character_id, e.player_name, e.state, e.room_serial, "
        + "e.finals_round FROM pvp_tournament_entry e "
        + "WHERE e.season_id=? AND e.state='QUALIFIED_FINALS' "
        + "AND e.finals_round=? AND NOT EXISTS ("
        + "SELECT 1 FROM pvp_tournament_match m WHERE m.season_id=e.season_id AND m.round_number=? "
        + "AND (m.red_character_id=e.character_id OR m.blue_character_id=e.character_id)) "
        + "ORDER BY e.prelim_wins DESC, e.prelim_losses ASC, e.updated_at ASC, e.character_id ASC";
    return queryEntryRows(conn, sql, seasonId, round, round);
  }

  private static List<EntryRow> findIdleQualifiedFinalists(Connection conn, int seasonId)
      throws SQLException {
    String sql = "SELECT e.season_id, e.character_id, e.player_name, e.state, e.room_serial, "
        + "e.finals_round FROM pvp_tournament_entry e "
        + "WHERE e.season_id=? AND e.state='QUALIFIED_FINALS' AND NOT EXISTS ("
        + "SELECT 1 FROM pvp_tournament_match m WHERE m.season_id=e.season_id AND m.state<>'SETTLED' "
        + "AND (m.red_character_id=e.character_id OR m.blue_character_id=e.character_id)) "
        + "ORDER BY e.finals_round ASC, e.character_id ASC";
    return queryEntryRows(conn, sql, seasonId);
  }

  private static List<EntryRow> queryEntryRows(Connection conn, String sql, int... params)
      throws SQLException {
    List<EntryRow> rows = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        ps.setInt(i + 1, params[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          rows.add(readEntryRow(rs));
        }
      }
    }
    return rows;
  }

  private static void alignFinalistRound(
      Connection conn, int seasonId, int characterId, int targetRound, long nowMs)
      throws SQLException {
    String sql = "UPDATE pvp_tournament_entry SET finals_round=?, updated_at=? "
        + "WHERE season_id=? AND character_id=? AND finals_round<?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, targetRound);
      ps.setLong(2, nowMs);
      ps.setInt(3, seasonId);
      ps.setInt(4, characterId);
      ps.setInt(5, targetRound);
      ps.executeUpdate();
    }
  }

  private static int nextSlotIndex(Connection conn, int seasonId, int round) throws SQLException {
    String sql = "SELECT COALESCE(MAX(slot_index), -1) + 1 FROM pvp_tournament_match "
        + "WHERE season_id=? AND round_number=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      ps.setInt(2, round);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void insertScheduledMatch(
      Connection conn, int seasonId, int round, int slot,
      EntryRow red, EntryRow blue, long nowMs) throws SQLException {
    String sql = "INSERT INTO pvp_tournament_match("
        + "season_id, round_number, slot_index, red_character_id, red_player_name, "
        + "blue_character_id, blue_player_name, state, updated_at) "
        + "VALUES(?,?,?,?,?,?,?,'SCHEDULED',?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      ps.setInt(2, round);
      ps.setInt(3, slot);
      ps.setInt(4, red.characterId());
      ps.setString(5, red.playerName() == null ? "" : red.playerName());
      ps.setInt(6, blue.characterId());
      ps.setString(7, blue.playerName() == null ? "" : blue.playerName());
      ps.setLong(8, nowMs);
      ps.executeUpdate();
    }
  }

  private static void recordScheduleRound(Connection conn, int seasonId, int round, long nowMs)
      throws SQLException {
    if (!hasTable(conn, "pvp_tournament_schedule")) {
      return;
    }
    String sql = "INSERT INTO pvp_tournament_schedule("
        + "season_id, phase, current_round, winner_character_id, winner_player_name, updated_at) "
        + "VALUES(?,'FINALS',?,0,'',?) ON CONFLICT(season_id) DO UPDATE SET "
        + "current_round=MAX(current_round, excluded.current_round), "
        + "updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      ps.setInt(2, round);
      ps.setLong(3, nowMs);
      ps.executeUpdate();
    }
  }

  static CrownLockRow loadCrownLock(Connection conn, int seasonId) throws SQLException {
    if (!hasTable(conn, "l006_tourn_crown_lock")) {
      return null;
    }
    String sql = "SELECT season_id, winner_oid, winner_name, crowned_at "
        + "FROM l006_tourn_crown_lock WHERE season_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new CrownLockRow(rs.getInt(1), rs.getInt(2), rs.getString(3), rs.getLong(4));
      }
    }
  }

  static boolean tryInsertCrownLock(
      Connection conn, int seasonId, int winnerOid, String winnerName, long nowMs)
      throws SQLException {
    String sql = "INSERT OR IGNORE INTO l006_tourn_crown_lock("
        + "season_id, winner_oid, winner_name, crowned_at) VALUES(?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      ps.setInt(2, winnerOid);
      ps.setString(3, winnerName);
      ps.setLong(4, nowMs);
      return ps.executeUpdate() > 0;
    }
  }

  static void markEntryWinner(
      Connection conn, int seasonId, int winnerId, long nowMs) throws SQLException {
    if (!hasTable(conn, "pvp_tournament_entry")) {
      return;
    }
    String sql = "UPDATE pvp_tournament_entry SET state='WINNER', finals_rank=1, room_serial=0, "
        + "updated_at=? WHERE season_id=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, nowMs);
      ps.setInt(2, seasonId);
      ps.setInt(3, winnerId);
      ps.executeUpdate();
    }
  }

  static void recordScheduleWinnerEnded(
      Connection conn, int seasonId, int round, int winnerId, String winnerName, long nowMs)
      throws SQLException {
    if (!hasTable(conn, "pvp_tournament_schedule")) {
      return;
    }
    String sql = "INSERT INTO pvp_tournament_schedule("
        + "season_id, phase, current_round, winner_character_id, winner_player_name, updated_at) "
        + "VALUES(?,'ENDED',?,?,?,?) ON CONFLICT(season_id) DO UPDATE SET "
        + "phase='ENDED', current_round=MAX(current_round, excluded.current_round), "
        + "winner_character_id=excluded.winner_character_id, "
        + "winner_player_name=excluded.winner_player_name, "
        + "updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      ps.setInt(2, Math.max(1, round));
      ps.setInt(3, winnerId);
      ps.setString(4, winnerName);
      ps.setLong(5, nowMs);
      ps.executeUpdate();
    }
  }
}

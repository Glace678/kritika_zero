// 【模块职责】封装 L006 锦标赛备战态独立表的 SQLite 读写与只读参赛资格核验查询。
// 【上游入口与下游输出】仅由 L006PvpAwaitingService 调用，读写 l006_pvp_awaiting_state 并只读核验 pvp_tournament_* 表。
// 【线程模型与不变量】所有方法无状态；只读查询绝不建表或写入，写操作必须在调用方已开启的事务内执行。
// 【安全修改指南（供人类与轻量 AI 阅读）】变动表结构或核验口径后运行 L006PvpAwaitingTest。
package org.jfzr.expansion.l006;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.jfzr.pvp.PvpMatchService;

final class L006PvpAwaitingStore {
  static final String TABLE_AWAITING = "l006_pvp_awaiting_state";

  private static final String DDL_AWAITING =
      "CREATE TABLE IF NOT EXISTS l006_pvp_awaiting_state ("
          + "character_id INTEGER PRIMARY KEY, "
          + "season_id INTEGER NOT NULL, "
          + "awaiting INTEGER NOT NULL DEFAULT 0, "
          + "locked_at INTEGER NOT NULL DEFAULT 0, "
          + "last_toggle_at INTEGER NOT NULL DEFAULT 0, "
          + "toggle_window_start INTEGER NOT NULL DEFAULT 0, "
          + "toggle_count INTEGER NOT NULL DEFAULT 0)";

  record AwaitingRow(
      int characterId,
      int seasonId,
      boolean awaiting,
      long lockedAt,
      long lastToggleAt,
      long toggleWindowStart,
      int toggleCount) {}

  record TournamentEntrySnapshot(int seasonId, int characterId, String state) {}

  private L006PvpAwaitingStore() {}

  static void ensureSchema(Connection conn) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      stmt.execute(DDL_AWAITING);
    }
  }

  static boolean hasTable(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  static int readActiveSeasonId(Connection conn) throws SQLException {
    if (!hasTable(conn, "pvp_season_state")) {
      return PvpMatchService.DEFAULT_SEASON_ID;
    }
    boolean hasActive = hasColumn(conn, "pvp_season_state", "is_active");
    String sql = hasActive
        ? "SELECT COALESCE((SELECT season_id FROM pvp_season_state WHERE is_active=1 "
            + "ORDER BY season_id DESC LIMIT 1), (SELECT MAX(season_id) FROM pvp_season_state), ?)"
        : "SELECT COALESCE((SELECT MAX(season_id) FROM pvp_season_state), ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, PvpMatchService.DEFAULT_SEASON_ID);
      try (ResultSet rs = ps.executeQuery()) {
        int id = rs.next() ? rs.getInt(1) : PvpMatchService.DEFAULT_SEASON_ID;
        return id > 0 ? id : PvpMatchService.DEFAULT_SEASON_ID;
      }
    }
  }

  static TournamentEntrySnapshot loadTournamentEntry(
      Connection conn, int seasonId, int characterId) throws SQLException {
    if (!hasTable(conn, "pvp_tournament_entry")) {
      return null;
    }
    String sql =
        "SELECT season_id, character_id, state FROM pvp_tournament_entry "
            + "WHERE season_id=? AND character_id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new TournamentEntrySnapshot(rs.getInt(1), rs.getInt(2), rs.getString(3));
      }
    }
  }

  static String loadTournamentSchedulePhase(Connection conn, int seasonId) throws SQLException {
    if (!hasTable(conn, "pvp_tournament_schedule")) {
      return null;
    }
    String sql = "SELECT phase FROM pvp_tournament_schedule WHERE season_id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  static boolean isActiveMatchParticipant(
      Connection conn, int seasonId, long matchId, int characterId) throws SQLException {
    if (!hasTable(conn, "pvp_tournament_match")) {
      return false;
    }
    String sql =
        "SELECT state FROM pvp_tournament_match "
            + "WHERE season_id=? AND match_id=? AND (red_character_id=? OR blue_character_id=?) "
            + "LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      ps.setLong(2, matchId);
      ps.setInt(3, characterId);
      ps.setInt(4, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return false;
        }
        String state = rs.getString(1);
        return !"SETTLED".equals(state) && !"ENDED".equals(state) && !"CANCELLED".equals(state);
      }
    }
  }

  static AwaitingRow loadAwaitingRow(Connection conn, int characterId) throws SQLException {
    if (!hasTable(conn, TABLE_AWAITING)) {
      return null;
    }
    String sql =
        "SELECT character_id, season_id, awaiting, locked_at, last_toggle_at, "
            + "toggle_window_start, toggle_count "
            + "FROM l006_pvp_awaiting_state WHERE character_id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new AwaitingRow(
            rs.getInt(1),
            rs.getInt(2),
            rs.getInt(3) != 0,
            rs.getLong(4),
            rs.getLong(5),
            rs.getLong(6),
            rs.getInt(7));
      }
    }
  }

  static void upsertAwaitingRow(Connection conn, AwaitingRow row) throws SQLException {
    String sql =
        "INSERT INTO l006_pvp_awaiting_state ("
            + "character_id, season_id, awaiting, locked_at, last_toggle_at, "
            + "toggle_window_start, toggle_count) VALUES (?,?,?,?,?,?,?) "
            + "ON CONFLICT(character_id) DO UPDATE SET "
            + "season_id=excluded.season_id, awaiting=excluded.awaiting, "
            + "locked_at=excluded.locked_at, last_toggle_at=excluded.last_toggle_at, "
            + "toggle_window_start=excluded.toggle_window_start, "
            + "toggle_count=excluded.toggle_count";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, row.characterId());
      ps.setInt(2, row.seasonId());
      ps.setInt(3, row.awaiting() ? 1 : 0);
      ps.setLong(4, row.lockedAt());
      ps.setLong(5, row.lastToggleAt());
      ps.setLong(6, row.toggleWindowStart());
      ps.setInt(7, row.toggleCount());
      ps.executeUpdate();
    }
  }

  static boolean releaseAwaitingRow(Connection conn, int characterId) throws SQLException {
    if (!hasTable(conn, TABLE_AWAITING)) {
      return false;
    }
    String sql =
        "UPDATE l006_pvp_awaiting_state SET awaiting=0, locked_at=0 "
            + "WHERE character_id=? AND awaiting=1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      return ps.executeUpdate() > 0;
    }
  }

  static int releaseSeasonAwaitingRows(Connection conn, int seasonId) throws SQLException {
    if (seasonId <= 0 || !hasTable(conn, TABLE_AWAITING)) {
      return 0;
    }
    String sql =
        "UPDATE l006_pvp_awaiting_state SET awaiting=0, locked_at=0 "
            + "WHERE season_id=? AND awaiting=1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      return ps.executeUpdate();
    }
  }

  static boolean isInAutoBattleSeat(Connection conn, int characterId) throws SQLException {
    if (characterId <= 0 || !hasTable(conn, "p14_auto_seat")) {
      return false;
    }
    String sql = "SELECT 1 FROM p14_auto_seat WHERE character_id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  static boolean isInActivePvpRoom(Connection conn, int characterId) throws SQLException {
    if (characterId <= 0 || !hasTable(conn, "pvp_room_member")) {
      return false;
    }
    String sql =
        hasTable(conn, "pvp_room")
            ? "SELECT 1 FROM pvp_room_member m "
                + "JOIN pvp_room r ON r.room_serial = m.room_serial "
                + "WHERE m.character_id=? AND r.state NOT IN ('SETTLED','DISBANDED') LIMIT 1"
            : "SELECT 1 FROM pvp_room_member WHERE character_id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean hasColumn(Connection conn, String tableName, String columnName)
      throws SQLException {
    try (Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("PRAGMA table_info(" + tableName + ")")) {
      while (rs.next()) {
        if (columnName.equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }
}

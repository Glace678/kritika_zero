// 【模块职责】封装 L006 锦标赛快照表与冠军殿堂表的 SQLite DDL、只读表探测与结果集映射。
// 【上游入口与下游输出】仅由 L006TournamentArchiveService 调用；操作 l006_tourn_final_snapshot 与 l006_tourn_hall_of_fame。
// 【线程模型与不变量】无状态包级辅助类，不吞 SQLException；写入使用 INSERT OR IGNORE 保障历史记录不可变。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更表结构或 SQL 语句后必须运行 L006TournamentArchiveTest。
package org.jfzr.expansion.l006;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.jfzr.expansion.l006.L006TournamentWireCodec.FinalistSnapshot;
import org.jfzr.expansion.l006.L006TournamentWireCodec.HallOfFameEntry;

final class L006TournamentArchiveStore {
  static final String TABLE_FINAL_SNAPSHOT = "l006_tourn_final_snapshot";
  static final String TABLE_HALL_OF_FAME = "l006_tourn_hall_of_fame";

  private static final String SNAPSHOT_SELECT =
      "SELECT season_id, round_number, slot_index, red_oid, red_name_frozen, "
          + "blue_oid, blue_name_frozen, red_wins, blue_wins, frozen_at "
          + "FROM l006_tourn_final_snapshot ";
  private static final String HOF_SELECT =
      "SELECT season_id, winner_oid, winner_name_frozen, finals_wins, finals_losses, "
          + "crowned_at, display_until FROM l006_tourn_hall_of_fame ";

  private static final String[] SCHEMA_DDL = {
    "CREATE TABLE IF NOT EXISTS l006_tourn_final_snapshot ("
        + "season_id INTEGER NOT NULL, "
        + "round_number INTEGER NOT NULL, "
        + "slot_index INTEGER NOT NULL, "
        + "red_oid INTEGER NOT NULL, "
        + "red_name_frozen TEXT NOT NULL, "
        + "blue_oid INTEGER NOT NULL, "
        + "blue_name_frozen TEXT NOT NULL, "
        + "red_wins INTEGER NOT NULL, "
        + "blue_wins INTEGER NOT NULL, "
        + "frozen_at INTEGER NOT NULL, "
        + "PRIMARY KEY (season_id, round_number, slot_index))",
    "CREATE INDEX IF NOT EXISTS idx_l006_tourn_snap_red_oid "
        + "ON l006_tourn_final_snapshot (red_oid)",
    "CREATE INDEX IF NOT EXISTS idx_l006_tourn_snap_blue_oid "
        + "ON l006_tourn_final_snapshot (blue_oid)",
    "CREATE TABLE IF NOT EXISTS l006_tourn_hall_of_fame ("
        + "season_id INTEGER PRIMARY KEY, "
        + "winner_oid INTEGER NOT NULL, "
        + "winner_name_frozen TEXT NOT NULL, "
        + "finals_wins INTEGER NOT NULL, "
        + "finals_losses INTEGER NOT NULL, "
        + "crowned_at INTEGER NOT NULL, "
        + "display_until INTEGER NOT NULL)"
  };

  private L006TournamentArchiveStore() {}

  static void ensureSchema(Connection conn) throws SQLException {
    Objects.requireNonNull(conn, "conn");
    try (Statement st = conn.createStatement()) {
      for (String ddl : SCHEMA_DDL) {
        st.execute(ddl);
      }
    }
  }

  static boolean hasTable(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  static boolean insertSnapshotIfAbsent(
      Connection conn,
      int seasonId, int roundNumber, int slotIndex,
      long redOid, String redNameFrozen, long blueOid, String blueNameFrozen,
      int redWins, int blueWins, long frozenAtMs) throws SQLException {
    String sql = "INSERT OR IGNORE INTO l006_tourn_final_snapshot ("
        + "season_id, round_number, slot_index, red_oid, red_name_frozen, "
        + "blue_oid, blue_name_frozen, red_wins, blue_wins, frozen_at) "
        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
    ensureSchema(conn);
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      ps.setInt(2, roundNumber);
      ps.setInt(3, slotIndex);
      ps.setLong(4, redOid);
      ps.setString(5, redNameFrozen);
      ps.setLong(6, blueOid);
      ps.setString(7, blueNameFrozen);
      ps.setInt(8, redWins);
      ps.setInt(9, blueWins);
      ps.setLong(10, frozenAtMs);
      return ps.executeUpdate() == 1;
    }
  }

  static int insertRoundFromLiveMatches(
      Connection conn, int seasonId, int roundNumber, long frozenAtMs) throws SQLException {
    if (!hasTable(conn, "pvp_tournament_match")) {
      return 0;
    }
    ensureSchema(conn);
    String sql = "INSERT OR IGNORE INTO l006_tourn_final_snapshot ("
        + "season_id, round_number, slot_index, red_oid, red_name_frozen, "
        + "blue_oid, blue_name_frozen, red_wins, blue_wins, frozen_at) "
        + "SELECT season_id, round_number, slot_index, red_character_id, red_player_name, "
        + "blue_character_id, blue_player_name, red_wins, blue_wins, ? "
        + "FROM pvp_tournament_match "
        + "WHERE season_id = ? AND round_number = ? "
        + "AND red_character_id > 0 AND blue_character_id > 0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, frozenAtMs);
      ps.setInt(2, seasonId);
      ps.setInt(3, roundNumber);
      return ps.executeUpdate();
    }
  }

  static boolean insertChampionIfAbsent(
      Connection conn,
      int seasonId, long winnerOid, String winnerNameFrozen,
      int finalsWins, int finalsLosses, long crownedAtMs, long displayUntilMs)
      throws SQLException {
    String sql = "INSERT OR IGNORE INTO l006_tourn_hall_of_fame ("
        + "season_id, winner_oid, winner_name_frozen, finals_wins, finals_losses, "
        + "crowned_at, display_until) VALUES (?, ?, ?, ?, ?, ?, ?)";
    ensureSchema(conn);
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      ps.setLong(2, winnerOid);
      ps.setString(3, winnerNameFrozen);
      ps.setInt(4, finalsWins);
      ps.setInt(5, finalsLosses);
      ps.setLong(6, crownedAtMs);
      ps.setLong(7, displayUntilMs);
      return ps.executeUpdate() == 1;
    }
  }

  static Optional<FinalistSnapshot> querySnapshot(
      Connection conn, int seasonId, int roundNumber, int slotIndex) throws SQLException {
    if (!hasTable(conn, TABLE_FINAL_SNAPSHOT)) {
      return Optional.empty();
    }
    String sql = SNAPSHOT_SELECT + "WHERE season_id = ? AND round_number = ? AND slot_index = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      ps.setInt(2, roundNumber);
      ps.setInt(3, slotIndex);
      return readSingleSnapshot(ps);
    }
  }

  static List<FinalistSnapshot> queryRoundSnapshots(
      Connection conn, int seasonId, int roundNumber) throws SQLException {
    if (!hasTable(conn, TABLE_FINAL_SNAPSHOT)) {
      return List.of();
    }
    String sql = SNAPSHOT_SELECT
        + "WHERE season_id = ? AND round_number = ? ORDER BY slot_index ASC";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      ps.setInt(2, roundNumber);
      return readSnapshotList(ps);
    }
  }

  static List<FinalistSnapshot> querySeasonSnapshots(Connection conn, int seasonId)
      throws SQLException {
    if (!hasTable(conn, TABLE_FINAL_SNAPSHOT)) {
      return List.of();
    }
    String sql = SNAPSHOT_SELECT + "WHERE season_id = ? ORDER BY round_number ASC, slot_index ASC";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      return readSnapshotList(ps);
    }
  }

  static Optional<FinalistSnapshot> queryLatestFinalSnapshot(Connection conn, int seasonId)
      throws SQLException {
    if (!hasTable(conn, TABLE_FINAL_SNAPSHOT)) {
      return Optional.empty();
    }
    String sql = SNAPSHOT_SELECT
        + "WHERE season_id = ? ORDER BY round_number DESC, slot_index ASC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      return readSingleSnapshot(ps);
    }
  }

  static List<FinalistSnapshot> querySnapshotsByPlayerOid(Connection conn, long playerOid)
      throws SQLException {
    if (!hasTable(conn, TABLE_FINAL_SNAPSHOT)) {
      return List.of();
    }
    String sql = SNAPSHOT_SELECT
        + "WHERE red_oid = ? OR blue_oid = ? "
        + "ORDER BY season_id ASC, round_number ASC, slot_index ASC";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, playerOid);
      ps.setLong(2, playerOid);
      return readSnapshotList(ps);
    }
  }

  static Optional<HallOfFameEntry> queryDisplayChampion(
      Connection conn, int currentSeasonId, long nowMs) throws SQLException {
    if (!hasTable(conn, TABLE_HALL_OF_FAME)) {
      return Optional.empty();
    }
    String sql = HOF_SELECT
        + "WHERE season_id <= ? AND display_until >= ? ORDER BY season_id DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, currentSeasonId);
      ps.setLong(2, nowMs);
      return readSingleHallOfFame(ps);
    }
  }

  static Optional<HallOfFameEntry> queryHallOfFameBySeason(Connection conn, int seasonId)
      throws SQLException {
    if (!hasTable(conn, TABLE_HALL_OF_FAME)) {
      return Optional.empty();
    }
    String sql = HOF_SELECT + "WHERE season_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      return readSingleHallOfFame(ps);
    }
  }

  static List<HallOfFameEntry> queryHallOfFameByWinnerOid(Connection conn, long winnerOid)
      throws SQLException {
    if (!hasTable(conn, TABLE_HALL_OF_FAME)) {
      return List.of();
    }
    String sql = HOF_SELECT + "WHERE winner_oid = ? ORDER BY season_id ASC";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, winnerOid);
      return readHallOfFameList(ps);
    }
  }

  static Optional<FinalistSnapshot> readSingleSnapshot(PreparedStatement ps)
      throws SQLException {
    try (ResultSet rs = ps.executeQuery()) {
      return rs.next() ? Optional.of(mapSnapshot(rs)) : Optional.empty();
    }
  }

  static List<FinalistSnapshot> readSnapshotList(PreparedStatement ps) throws SQLException {
    List<FinalistSnapshot> results = new ArrayList<>();
    try (ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        results.add(mapSnapshot(rs));
      }
    }
    return List.copyOf(results);
  }

  static Optional<HallOfFameEntry> readSingleHallOfFame(PreparedStatement ps)
      throws SQLException {
    try (ResultSet rs = ps.executeQuery()) {
      return rs.next() ? Optional.of(mapHallOfFame(rs)) : Optional.empty();
    }
  }

  static List<HallOfFameEntry> readHallOfFameList(PreparedStatement ps) throws SQLException {
    List<HallOfFameEntry> results = new ArrayList<>();
    try (ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        results.add(mapHallOfFame(rs));
      }
    }
    return List.copyOf(results);
  }

  private static FinalistSnapshot mapSnapshot(ResultSet rs) throws SQLException {
    return new FinalistSnapshot(
        rs.getInt(1),
        rs.getInt(2),
        rs.getInt(3),
        rs.getLong(4),
        rs.getString(5),
        rs.getLong(6),
        rs.getString(7),
        rs.getInt(8),
        rs.getInt(9),
        rs.getLong(10));
  }

  private static HallOfFameEntry mapHallOfFame(ResultSet rs) throws SQLException {
    return new HallOfFameEntry(
        rs.getInt(1),
        rs.getLong(2),
        rs.getString(3),
        rs.getInt(4),
        rs.getInt(5),
        rs.getLong(6),
        rs.getLong(7));
  }
}

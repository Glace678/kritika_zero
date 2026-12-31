// 【模块职责】维护载具持有表与角色骑乘状态表的 SQLite 读写及表存在性检查。
// 【上游入口与下游输出】供同包 VehicleValidationService 与 PetAndServantLifecycleService 调用，读写 p14_* 载具表、p4_account_collection 及双向互斥清理 p19_servant_ride_state。
// 【线程模型与不变量】所有写入由调用方 WriteTxn 控事务；只读路径不触发建表或写锁；SQL 异常直接向上抛出。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增表字段或查询条件后，运行 VehicleRideStateRegression 与 VehicleMountSecurityRegression。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;
import org.jfzr.data.dao.PermanentVehicleCollection;
import org.jfzr.protocol.OpcodeHash;

final class VehicleRideStore {
  record RideStateRow(int vehicleHash, String vehicleId, boolean mounted) {}

  private static final String SQL_SAVE_RIDE_STATE =
      """
      INSERT INTO p14_vehicle_ride_state(
        character_id, vehicle_hash, vehicle_id, mounted, updated_at
      ) VALUES (?, ?, ?, ?, ?)
      ON CONFLICT(character_id) DO UPDATE SET
        vehicle_hash = excluded.vehicle_hash,
        vehicle_id = excluded.vehicle_id,
        mounted = excluded.mounted,
        updated_at = excluded.updated_at
      """;

  private VehicleRideStore() {}

  static void ensureSchema(Connection connection) throws SQLException {
    PermanentVehicleCollection.ensurePermanentVehicleTable(connection);
    try (var st = connection.createStatement()) {
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS p14_vehicle_ride_state (
            character_id INTEGER PRIMARY KEY,
            vehicle_hash INTEGER NOT NULL,
            vehicle_id TEXT NOT NULL,
            mounted INTEGER NOT NULL,
            updated_at INTEGER NOT NULL
          )
          """);
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS p14_character_vehicle (
            character_id INTEGER NOT NULL,
            vehicle_id TEXT NOT NULL,
            expire_at INTEGER NOT NULL DEFAULT 0,
            PRIMARY KEY (character_id, vehicle_id)
          )
          """);
    }
  }

  static Optional<String> resolveOwnedVehicleId(
      Connection connection, long characterId, int vehicleHash, long nowEpochSeconds)
      throws SQLException {
    return resolveOwnedVehicleId(connection, characterId, vehicleHash, nowEpochSeconds, false);
  }

  static Optional<String> resolveOwnedVehicleId(
      Connection connection,
      long characterId,
      int vehicleHash,
      long nowEpochSeconds,
      boolean requireCharacterTable)
      throws SQLException {
    if (connection == null || characterId <= 0 || vehicleHash == 0) {
      return Optional.empty();
    }
    if (!requireCharacterTable && !hasTable(connection, "game_character")) {
      return Optional.empty();
    }
    long accountId = lookupAccountId(connection, characterId);
    if (accountId <= 0) {
      return Optional.empty();
    }
    if (hasTable(connection, "p14_permanent_vehicle")) {
      Optional<String> permanent =
          findMatchingId(
              connection,
              "SELECT vehicle_id FROM p14_permanent_vehicle WHERE account_id=?",
              accountId,
              vehicleHash);
      if (permanent.isPresent()) {
        return permanent;
      }
    }
    if (hasTable(connection, "p4_account_collection")) {
      Optional<String> collected =
          findMatchingId(
              connection,
              "SELECT collection_id FROM p4_account_collection WHERE account_id=? AND category='VEHICLE'",
              accountId,
              vehicleHash);
      if (collected.isPresent()) {
        return collected;
      }
    }
    if (!hasTable(connection, "p14_character_vehicle")) {
      return Optional.empty();
    }
    return findMatchingCharacterVehicleId(connection, characterId, vehicleHash, nowEpochSeconds);
  }

  static void saveRideState(
      Connection connection,
      long characterId,
      int vehicleHash,
      String vehicleId,
      boolean mounted,
      long updatedAt)
      throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(SQL_SAVE_RIDE_STATE)) {
      ps.setLong(1, characterId);
      ps.setInt(2, vehicleHash);
      ps.setString(3, vehicleId);
      ps.setInt(4, mounted ? 1 : 0);
      ps.setLong(5, updatedAt);
      ps.executeUpdate();
    }
  }

  static void clearServantRideIfActive(Connection connection, long characterId, long updatedAt)
      throws SQLException {
    if (!hasTable(connection, "p19_servant_ride_state")) {
      return;
    }
    String sql =
        "UPDATE p19_servant_ride_state SET riding = 0, updated_at = ? "
            + "WHERE character_id = ? AND riding <> 0";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, updatedAt);
      ps.setLong(2, characterId);
      ps.executeUpdate();
    }
  }

  static void clearVehicleRideIfMounted(Connection connection, long characterId, long updatedAt)
      throws SQLException {
    if (!hasTable(connection, "p14_vehicle_ride_state")) {
      return;
    }
    String sql =
        "UPDATE p14_vehicle_ride_state "
            + "SET vehicle_hash = 0, vehicle_id = '', mounted = 0, updated_at = ? "
            + "WHERE character_id = ? AND mounted <> 0";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, updatedAt);
      ps.setLong(2, characterId);
      ps.executeUpdate();
    }
  }

  static RideStateRow loadRideState(Connection connection, long characterId) throws SQLException {
    String sql =
        "SELECT vehicle_hash, vehicle_id, mounted FROM p14_vehicle_ride_state WHERE character_id=?";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        String vehicleId = rs.getString(2);
        return new RideStateRow(
            rs.getInt(1), vehicleId == null ? "" : vehicleId, rs.getInt(3) != 0);
      }
    }
  }

  static boolean hasTable(Connection connection, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  static boolean isVillageStage(Connection connection, String stageId) throws SQLException {
    if (connection == null || stageId == null || stageId.isBlank()) {
      return false;
    }
    if (!hasTable(connection, "StageInfo") || !hasStageInfoColumn(connection, "StageType")) {
      return false;
    }
    String sql =
        "SELECT 1 FROM StageInfo WHERE Id = ? AND UPPER(TRIM(COALESCE(StageType, ''))) = 'VILLAGE' LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setString(1, stageId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  static boolean isInActivePvpOrSiege(Connection connection, long characterId) throws SQLException {
    if (connection == null || characterId <= 0) {
      return false;
    }
    return hasActivePvpRoom(connection, characterId)
        || hasActiveGuildSiege(connection, characterId)
        || hasActiveTournamentMatch(connection, characterId);
  }

  private static boolean hasStageInfoColumn(Connection connection, String columnName)
      throws SQLException {
    try (var st = connection.createStatement();
        ResultSet rs = st.executeQuery("PRAGMA table_info(StageInfo)")) {
      while (rs.next()) {
        String name = rs.getString("name");
        if (name != null && name.equalsIgnoreCase(columnName)) {
          return true;
        }
      }
    }
    return false;
  }

  private static boolean hasActivePvpRoom(Connection connection, long characterId)
      throws SQLException {
    if (!hasTable(connection, "pvp_room") || !hasTable(connection, "pvp_room_member")) {
      return false;
    }
    String sql =
        """
        SELECT 1
        FROM pvp_room_member m
        JOIN pvp_room r ON r.room_serial = m.room_serial
        WHERE m.character_id = ?
          AND (r.is_playing <> 0 OR UPPER(COALESCE(r.state, '')) = 'PLAYING')
        LIMIT 1
        """;
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean hasActiveGuildSiege(Connection connection, long characterId)
      throws SQLException {
    if (!hasTable(connection, "pvp_guild_siege_entry")) {
      return false;
    }
    String sql =
        """
        SELECT 1
        FROM pvp_guild_siege_entry
        WHERE character_id = ?
          AND UPPER(COALESCE(state, '')) = 'JOINED'
        LIMIT 1
        """;
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean hasActiveTournamentMatch(Connection connection, long characterId)
      throws SQLException {
    if (!hasTable(connection, "pvp_tournament_match")) {
      return false;
    }
    String sql =
        """
        SELECT 1
        FROM pvp_tournament_match
        WHERE (red_character_id = ? OR blue_character_id = ?)
          AND UPPER(COALESCE(state, '')) IN ('PLAYING', 'IN_PROGRESS', 'ACTIVE')
        LIMIT 1
        """;
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setLong(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static long lookupAccountId(Connection connection, long characterId) throws SQLException {
    String sql = "SELECT account_id FROM game_character WHERE id=? AND delete_at IS NULL";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static Optional<String> findMatchingId(
      Connection connection, String sql, long ownerId, int expectedHash) throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, ownerId);
      return scanMatchingHash(ps, expectedHash);
    }
  }

  private static Optional<String> findMatchingCharacterVehicleId(
      Connection connection, long characterId, int expectedHash, long nowEpochSeconds)
      throws SQLException {
    String sql =
        "SELECT vehicle_id FROM p14_character_vehicle WHERE character_id=? AND (expire_at=0 OR expire_at>?)";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setLong(2, nowEpochSeconds);
      return scanMatchingHash(ps, expectedHash);
    }
  }

  private static Optional<String> scanMatchingHash(PreparedStatement ps, int expectedHash)
      throws SQLException {
    try (ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        String id = rs.getString(1);
        if (id != null && (int) OpcodeHash.hash(id) == expectedHash) {
          return Optional.of(id);
        }
      }
    }
    return Optional.empty();
  }
}

// 【模块职责】校验城镇载具双维度持有权、持久化角色骑乘态、构建 0x1089 广播包并支持重登恢复与移速查询。
// 【上游入口与下游输出】供 Phase8GameplayRouter / GameHandler 调用，读写 SQLite 载具表与骑乘状态表。
// 【线程模型与不变量】所有写入经 WriteTxn 原子提交/回滚；hash=0 下马恒允许，拒绝请求不覆盖既有骑乘态。
// 【安全修改指南（供人类与轻量 AI 阅读）】勿采信客户端 Result 或 Serial，勿自创静态表外移速倍率，改动后跑 VehicleRideStateRegression。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiConsumer;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.NativeRequestEnvelope;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

/**
 * Validates account/character ownership of rideable vehicles on opcode {@code 0x1089}, persists
 * authoritative town ride state in SQLite, restores or clears ride state across relog/scene
 * transitions, and queries town move-speed multipliers.
 */
public final class VehicleValidationService {
  public static final int OP_RIDE_VEHICLE = 0x1089;
  public static final int RESULT_OK = 0;
  public static final int RESULT_NOT_OWNED = 1;
  /**
   * Conservative town move-speed multiplier when unmounted or when no static multiplier is defined.
   * 仓库未随附外部静态配置 Common/Database/VehicleCollectionInfo_CN.xml，且 PermanentVehicleCollection
   * 仅证实了 NpcId 与 RideType 字段；无静态移速依据，未自创倍率，缺省返回 1.0f。
   */
  public static final float DEFAULT_MOVE_SPEED_MULTIPLIER = 1.0f;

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

  public record RideOutcome(
      boolean allowed, int result, int playerSerial, int vehicleHash, Packet replyPacket) {}

  private record RideStateRow(int vehicleHash, String vehicleId, boolean mounted) {}

  private VehicleValidationService() {}

  public static void ensureSchema(Connection connection) throws SQLException {
    try (var st = connection.createStatement()) {
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS p14_permanent_vehicle (
            account_id INTEGER NOT NULL,
            vehicle_id TEXT NOT NULL,
            source_uid INTEGER NOT NULL UNIQUE,
            PRIMARY KEY (account_id, vehicle_id)
          )
          """);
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

  public static RideOutcome validateAndBuild(
      Database db, long characterId, int playerSerial, int vehicleHash) {
    return validateAndBuild(db, characterId, playerSerial, vehicleHash, Clock.systemUTC());
  }

  public static RideOutcome validateAndBuild(
      Database db, long characterId, int playerSerial, int vehicleHash, Clock clock) {
    if (db == null || characterId <= 0 || playerSerial <= 0) {
      return rejected(playerSerial, vehicleHash);
    }
    long now = nowEpochSeconds(clock);
    try (Connection connection = db.open();
        WriteTxn txn = new WriteTxn(connection)) {
      ensureSchema(connection);
      if (vehicleHash == 0) {
        saveRideState(connection, characterId, 0, "", false, now);
        txn.commit();
        return dismountedOutcome(playerSerial);
      }
      Optional<String> ownedVehicleId =
          resolveOwnedVehicleId(connection, characterId, vehicleHash, now);
      if (ownedVehicleId.isEmpty()) {
        txn.rollback();
        return rejected(playerSerial, vehicleHash);
      }
      saveRideState(connection, characterId, vehicleHash, ownedVehicleId.get(), true, now);
      txn.commit();
      return mountedOutcome(playerSerial, vehicleHash);
    } catch (SQLException ex) {
      throw new IllegalStateException("Failed to validate and persist vehicle ride state", ex);
    }
  }

  public static RideOutcome restoreRideState(Database db, long characterId, int playerSerial) {
    return restoreRideState(db, characterId, playerSerial, Clock.systemUTC());
  }

  public static RideOutcome restoreRideState(
      Database db, long characterId, int playerSerial, Clock clock) {
    if (db == null || characterId <= 0 || playerSerial <= 0) {
      return rejected(playerSerial, 0);
    }
    long now = nowEpochSeconds(clock);
    try (Connection connection = db.open();
        WriteTxn txn = new WriteTxn(connection)) {
      ensureSchema(connection);
      RideStateRow state = loadRideState(connection, characterId);
      if (state == null || !state.mounted() || state.vehicleHash() == 0) {
        txn.commit();
        return dismountedOutcome(playerSerial);
      }
      Optional<String> owned =
          resolveOwnedVehicleId(connection, characterId, state.vehicleHash(), now);
      if (owned.isPresent()) {
        txn.commit();
        return mountedOutcome(playerSerial, state.vehicleHash());
      }
      saveRideState(connection, characterId, 0, "", false, now);
      txn.commit();
      return dismountedOutcome(playerSerial);
    } catch (SQLException ex) {
      throw new IllegalStateException("Failed to restore vehicle ride state", ex);
    }
  }

  public static boolean clearRideStateOnSceneChange(
      Database db, long characterId, boolean townScene) {
    return clearRideStateOnSceneChange(db, characterId, townScene, Clock.systemUTC());
  }

  public static boolean clearRideStateOnSceneChange(
      Database db, long characterId, boolean townScene, Clock clock) {
    if (townScene || db == null || characterId <= 0) {
      return false;
    }
    long now = nowEpochSeconds(clock);
    try (Connection connection = db.open();
        WriteTxn txn = new WriteTxn(connection)) {
      ensureSchema(connection);
      RideStateRow state = loadRideState(connection, characterId);
      if (state == null || !state.mounted()) {
        txn.commit();
        return false;
      }
      saveRideState(connection, characterId, 0, "", false, now);
      txn.commit();
      return true;
    } catch (SQLException ex) {
      throw new IllegalStateException("Failed to clear vehicle ride state on scene change", ex);
    }
  }

  /**
   * Queries the character's town move-speed multiplier. Returns {@code 1.0f} when unmounted, when
   * the persisted vehicle is no longer owned/active, or when no static multiplier config is
   * provided. 无静态移速依据，未自创倍率。
   */
  public static float queryMoveSpeedMultiplier(Database db, long characterId) {
    return queryMoveSpeedMultiplier(db, characterId, Map.of(), Clock.systemUTC());
  }

  /**
   * Queries the character's town move-speed multiplier using an optional external static vehicle
   * multiplier map keyed by {@code vehicle_id}. 当仓库无静态 VehicleCollectionInfo_CN.xml 或该字段未定义时，
   * 保守回退为 {@code 1.0f}（无静态移速依据，未自创倍率）。
   */
  public static float queryMoveSpeedMultiplier(
      Database db, long characterId, Map<String, Float> staticSpeedMultipliers) {
    return queryMoveSpeedMultiplier(db, characterId, staticSpeedMultipliers, Clock.systemUTC());
  }

  public static float queryMoveSpeedMultiplier(
      Database db, long characterId, Map<String, Float> staticSpeedMultipliers, Clock clock) {
    if (db == null || characterId <= 0) {
      return DEFAULT_MOVE_SPEED_MULTIPLIER;
    }
    long now = nowEpochSeconds(clock);
    try (Connection connection = db.open()) {
      ensureSchema(connection);
      RideStateRow state = loadRideState(connection, characterId);
      if (state == null || !state.mounted() || state.vehicleHash() == 0) {
        return DEFAULT_MOVE_SPEED_MULTIPLIER;
      }
      Optional<String> owned =
          resolveOwnedVehicleId(connection, characterId, state.vehicleHash(), now);
      if (owned.isEmpty() || staticSpeedMultipliers == null) {
        return DEFAULT_MOVE_SPEED_MULTIPLIER;
      }
      Float configured = staticSpeedMultipliers.get(owned.get());
      if (configured != null && Float.isFinite(configured) && configured > 0.0f) {
        return configured;
      }
      return DEFAULT_MOVE_SPEED_MULTIPLIER;
    } catch (SQLException ex) {
      throw new IllegalStateException("Failed to query vehicle move speed multiplier", ex);
    }
  }

  public static RideOutcome handleRideVehicle(
      GameContext ctx,
      Session clientSession,
      Packet packet,
      BiConsumer<Session, Packet> townBroadcaster) {
    if (ctx == null || clientSession == null || packet == null) {
      return rejected(0, 0);
    }
    var reader = new PacketReader(NativeRequestEnvelope.payload(packet, 12, 12));
    reader.u32(); // ignore client Result
    reader.u32(); // ignore client Serial
    int vehicleHash = (int) reader.u32();
    int serial = clientSession.playerSerial();
    RideOutcome outcome =
        validateAndBuild(ctx.database(), clientSession.characterId(), serial, vehicleHash);
    if (outcome.allowed() && townBroadcaster != null) {
      townBroadcaster.accept(clientSession, outcome.replyPacket());
    } else {
      ctx.sendPacket(clientSession, outcome.replyPacket());
    }
    return outcome;
  }

  public static Packet buildRidePacket(int result, int playerSerial, int vehicleHash) {
    return new Packet(
        OP_RIDE_VEHICLE,
        new PacketWriter().u32(result).u32(playerSerial).u32(vehicleHash).toByteArray());
  }

  public static boolean ownsVehicleHash(Database db, long characterId, int vehicleHash) {
    return ownsVehicleHash(db, characterId, vehicleHash, Clock.systemUTC());
  }

  public static boolean ownsVehicleHash(
      Database db, long characterId, int vehicleHash, Clock clock) {
    if (vehicleHash == 0) {
      return true;
    }
    if (db == null || characterId <= 0) {
      return false;
    }
    long now = nowEpochSeconds(clock);
    try (Connection connection = db.open()) {
      ensureSchema(connection);
      return resolveOwnedVehicleId(connection, characterId, vehicleHash, now).isPresent();
    } catch (SQLException ex) {
      throw new IllegalStateException("Failed to validate vehicle ownership", ex);
    }
  }

  /**
   * Resolves the canonical {@code vehicle_id} owned by {@code characterId} matching {@code
   * vehicleHash}, checking account-level permanent vehicles, account collections ({@code
   * category='VEHICLE'}), and non-expired character-level vehicles in order.
   */
  public static Optional<String> resolveOwnedVehicleId(
      Connection connection, long characterId, int vehicleHash, long nowEpochSeconds)
      throws SQLException {
    if (connection == null || characterId <= 0 || vehicleHash == 0) {
      return Optional.empty();
    }
    long accountId = lookupAccountId(connection, characterId);
    if (accountId <= 0) {
      return Optional.empty();
    }
    Optional<String> permanent =
        findMatchingId(
            connection,
            "SELECT vehicle_id FROM p14_permanent_vehicle WHERE account_id=?",
            accountId,
            vehicleHash);
    if (permanent.isPresent()) {
      return permanent;
    }
    if (hasCollectionTable(connection)) {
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
    return findMatchingCharacterVehicleId(connection, characterId, vehicleHash, nowEpochSeconds);
  }

  private static long nowEpochSeconds(Clock clock) {
    Clock effective = clock == null ? Clock.systemUTC() : clock;
    return effective.instant().getEpochSecond();
  }

  private static void saveRideState(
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

  private static RideStateRow loadRideState(Connection connection, long characterId)
      throws SQLException {
    String sql =
        "SELECT vehicle_hash, vehicle_id, mounted FROM p14_vehicle_ride_state WHERE character_id=?";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        String vehicleId = rs.getString(2);
        return new RideStateRow(rs.getInt(1), vehicleId == null ? "" : vehicleId, rs.getInt(3) != 0);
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

  private static boolean hasCollectionTable(Connection connection) throws SQLException {
    String sql =
        "SELECT 1 FROM sqlite_master WHERE type='table' AND name='p4_account_collection' LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next();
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

  private static RideOutcome mountedOutcome(int playerSerial, int vehicleHash) {
    Packet pkt = buildRidePacket(RESULT_OK, playerSerial, vehicleHash);
    return new RideOutcome(true, RESULT_OK, playerSerial, vehicleHash, pkt);
  }

  private static RideOutcome dismountedOutcome(int playerSerial) {
    Packet pkt = buildRidePacket(RESULT_OK, playerSerial, 0);
    return new RideOutcome(true, RESULT_OK, playerSerial, 0, pkt);
  }

  private static RideOutcome rejected(int playerSerial, int vehicleHash) {
    Packet pkt = buildRidePacket(RESULT_NOT_OWNED, playerSerial, 0);
    return new RideOutcome(false, RESULT_NOT_OWNED, playerSerial, vehicleHash, pkt);
  }
}

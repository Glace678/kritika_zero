// 【模块职责】校验城镇载具骑乘请求并构建 0x1089 载具骑乘/下马广播载荷。
// 【上游入口与下游输出】供 Phase8GameplayRouter / GameHandler 委托调用，读 SQLite 载具收藏表并广播。
// 【线程模型与不变量】仅校验数据库已持久化坐骑；hash=0 表示下马恒允许，未持有坐骑一律拒绝。
// 【安全修改指南（供人类与轻量 AI 阅读）】勿采信客户端 Result 或 Serial，扩展坐骑表时同步验证负例。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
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
 * Validates ownership of rideable vehicles on opcode {@code 0x1089} against SQLite collections and
 * builds authoritative town mount/dismount broadcast packets.
 */
public final class VehicleValidationService {
  public static final int OP_RIDE_VEHICLE = 0x1089;
  public static final int RESULT_OK = 0;
  public static final int RESULT_NOT_OWNED = 1;

  public record RideOutcome(
      boolean allowed, int result, int playerSerial, int vehicleHash, Packet replyPacket) {}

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
    }
  }

  public static RideOutcome validateAndBuild(
      Database db, long characterId, int playerSerial, int vehicleHash) {
    if (db == null || characterId <= 0 || playerSerial <= 0) {
      return rejected(playerSerial, vehicleHash);
    }
    if (vehicleHash == 0) {
      Packet pkt = buildRidePacket(RESULT_OK, playerSerial, 0);
      return new RideOutcome(true, RESULT_OK, playerSerial, 0, pkt);
    }
    if (!ownsVehicleHash(db, characterId, vehicleHash)) {
      return rejected(playerSerial, vehicleHash);
    }
    Packet pkt = buildRidePacket(RESULT_OK, playerSerial, vehicleHash);
    return new RideOutcome(true, RESULT_OK, playerSerial, vehicleHash, pkt);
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
    RideOutcome outcome = validateAndBuild(ctx.database(), clientSession.characterId(), serial, vehicleHash);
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
    if (vehicleHash == 0) {
      return true;
    }
    try (Connection connection = db.open()) {
      ensureSchema(connection);
      long accountId = lookupAccountId(connection, characterId);
      if (accountId <= 0) {
        return false;
      }
      if (matchesTableHash(
          connection,
          "SELECT vehicle_id FROM p14_permanent_vehicle WHERE account_id=?",
          accountId,
          vehicleHash)) {
        return true;
      }
      return hasCollectionTable(connection)
          && matchesTableHash(
              connection,
              "SELECT collection_id FROM p4_account_collection WHERE account_id=? AND category='VEHICLE'",
              accountId,
              vehicleHash);
    } catch (SQLException ex) {
      throw new IllegalStateException("Failed to validate vehicle ownership", ex);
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

  private static boolean matchesTableHash(
      Connection connection, String sql, long accountId, int expectedHash) throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String id = rs.getString(1);
          if (id != null && (int) OpcodeHash.hash(id) == expectedHash) {
            return true;
          }
        }
      }
    }
    return false;
  }

  private static RideOutcome rejected(int playerSerial, int vehicleHash) {
    Packet pkt = buildRidePacket(RESULT_NOT_OWNED, playerSerial, 0);
    return new RideOutcome(false, RESULT_NOT_OWNED, playerSerial, vehicleHash, pkt);
  }
}

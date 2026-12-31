// 【模块职责】实现 ActorSystem::SyncKirenosKnightsInfo (0x08EA) 的逐字节帧编解码与领奖成功推送触发接口。
// 【上游入口与下游输出】L004RankRouter_PR991 在 0x2359 领奖成功后触发下发，输出标准 4 字节小端 u32 协议包。
// 【线程模型与不变量】无状态纯函数与只读库查询；空库严禁建表，KirenosKnightsLevel 严格限定 u32 范围。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改字段布局后运行 L004ProtocolWireTest_PR991 核验 0x08EA 逐字节一致性。

package org.jfzr.expansion.l004;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.function.Consumer;
import org.jfzr.data.Database;
import org.jfzr.expansion.l004.L004WireTypes.DecodeError;
import org.jfzr.expansion.l004.L004WireTypes.DecodeResult;
import org.jfzr.expansion.l004.L004WireTypes.SyncKirenosKnightsInfoPush;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;

/**
 * S2C wire encoder, decoder, and post-reward trigger for {@code ActorSystem::SyncKirenosKnightsInfo}
 * ({@code 0x08EA}, field {@code KirenosKnightsLevel|u32|0|0}).
 */
public final class L004KirenosKnightsPush_PR991 {
  public static final int OPCODE = L004OpcodeRegistry_PR991.S2C_SYNC_KIRENOS_KNIGHTS_INFO;
  public static final int BODY_LENGTH = 4;
  public static final long MAX_U32 = 0xFFFF_FFFFL;

  private L004KirenosKnightsPush_PR991() {}

  public static Packet encode(long kirenosKnightsLevel) {
    if (kirenosKnightsLevel < 0L || kirenosKnightsLevel > MAX_U32) {
      throw new IllegalArgumentException(
          "KirenosKnightsLevel out of u32 range: " + kirenosKnightsLevel);
    }
    byte[] body = new PacketWriter().u32(kirenosKnightsLevel).toByteArray();
    return new Packet(OPCODE, body);
  }

  public static DecodeResult<SyncKirenosKnightsInfoPush> decode(Packet packet) {
    if (packet == null) {
      return DecodeResult.fail(DecodeError.NULL_PAYLOAD, "0x08EA packet is null");
    }
    if (packet.opcode() != OPCODE) {
      return DecodeResult.fail(
          DecodeError.UNSUPPORTED_OPCODE,
          String.format("Expected 0x%04X, got 0x%04X", OPCODE, packet.opcode()));
    }
    return decodeBody(packet.body());
  }

  public static DecodeResult<SyncKirenosKnightsInfoPush> decodeBody(byte[] body) {
    if (body == null) {
      return DecodeResult.fail(DecodeError.NULL_PAYLOAD, "0x08EA body is null");
    }
    if (body.length < BODY_LENGTH) {
      return DecodeResult.fail(
          DecodeError.TRUNCATED_PAYLOAD,
          "0x08EA requires 4 bytes for KirenosKnightsLevel, got " + body.length);
    }
    if (body.length > BODY_LENGTH) {
      return DecodeResult.fail(
          DecodeError.TRAILING_BYTES,
          "0x08EA has unexpected trailing bytes: " + (body.length - BODY_LENGTH));
    }
    PacketReader reader = new PacketReader(body);
    return DecodeResult.success(new SyncKirenosKnightsInfoPush(reader.u32()));
  }

  /**
   * Emits {@code 0x08EA} to {@code sink} only when {@code ReceiveKirenosReward} succeeded
   * ({@code rewardResult == 0}).
   */
  public static boolean emitIfClaimed(
      int rewardResult, long kirenosKnightsLevel, Consumer<Packet> sink) {
    if (rewardResult != 0 || sink == null) {
      return false;
    }
    long clamped = Math.max(0L, Math.min(MAX_U32, kirenosKnightsLevel));
    sink.accept(encode(clamped));
    return true;
  }

  /**
   * Read-only lookup of a character's knights level from existing ranking data without creating
   * any tables on an empty database.
   */
  public static long resolveKnightsLevel(Database database, int characterId) {
    if (database == null || characterId <= 0) {
      return 0L;
    }
    try (Connection conn = database.open()) {
      if (!tableExists(conn, "rank_dps_record")) {
        return 0L;
      }
      return queryMaxKnightsLevel(conn, characterId);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to resolve KirenosKnightsLevel", failure);
    }
  }

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static long queryMaxKnightsLevel(Connection conn, int characterId) throws SQLException {
    String sql = "SELECT COALESCE(MAX(level), 0) FROM rank_dps_record WHERE character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return 0L;
        }
        return Math.max(0L, Math.min(MAX_U32, rs.getLong(1)));
      }
    }
  }
}

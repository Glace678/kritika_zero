/* 【模块职责】编码与触发 ActorSystem::SyncKirenosKnightsInfo (0x08EA) 奇雷诺斯骑士团等级推送包与帧。
 * 【上游入口与下游输出】L004RankRouter 与 L004KirenosRewardService 在 0x2359/0x9914 领奖成功后使用；输出 0x08EA Packet 或 NetStream 帧字节。
 * 【线程模型与不变量】纯无状态编解码与只读库查询，不建表不修改表结构；KirenosKnightsLevel 严格按小端 u32 编码。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更字段或帧头后运行 L004ProtocolWireTest 核验 0x08EA 逐字节闭环。
 */

package org.jfzr.expansion.l004;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.function.Consumer;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l004.L004ProtocolModels.L004DecodeResult;
import org.jfzr.expansion.l004.L004ProtocolModels.L004ErrorCode;
import org.jfzr.expansion.l004.L004ProtocolModels.SyncKirenosKnightsInfoPayload;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L004KirenosKnightsPush {
  public static final int OPCODE = L004OpcodeRegistry.S2C_SYNC_KIRENOS_KNIGHTS_INFO;
  public static final int BODY_BYTES = 4;
  public static final int FRAME_BYTES = FrameCodec.HEADER_LEN + BODY_BYTES;
  private static final long MAX_U32 = 0xFFFF_FFFFL;
  private static final Logger log = LoggerFactory.getLogger(L004KirenosKnightsPush.class);

  private L004KirenosKnightsPush() {}

  public static byte[] encodeBody(long kirenosKnightsLevel) {
    long clamped = clampU32(kirenosKnightsLevel);
    return new PacketWriter().u32(clamped).toByteArray();
  }

  public static Packet encodePacket(long kirenosKnightsLevel) {
    return new Packet(OPCODE, encodeBody(kirenosKnightsLevel));
  }

  public static byte[] encodeNetStreamFrame(long kirenosKnightsLevel) {
    return FrameCodec.packetBuffer(
        FrameCodec.HASH_NETSTREAM, OPCODE, encodeBody(kirenosKnightsLevel));
  }

  public static L004DecodeResult<SyncKirenosKnightsInfoPayload> decodeBody(byte[] body) {
    if (body == null) {
      return L004DecodeResult.failure(
          L004ErrorCode.NULL_PAYLOAD, "SyncKirenosKnightsInfo body is null");
    }
    if (body.length < BODY_BYTES) {
      return L004DecodeResult.failure(
          L004ErrorCode.TRUNCATED_PAYLOAD,
          "SyncKirenosKnightsInfo requires 4 bytes, got " + body.length);
    }
    if (body.length > BODY_BYTES) {
      return L004DecodeResult.failure(
          L004ErrorCode.TRAILING_BYTES,
          "SyncKirenosKnightsInfo has trailing bytes: " + (body.length - BODY_BYTES));
    }
    PacketReader reader = new PacketReader(body);
    return L004DecodeResult.success(new SyncKirenosKnightsInfoPayload(reader.u32()));
  }

  public static L004DecodeResult<SyncKirenosKnightsInfoPayload> decodeNetStreamFrame(byte[] frame) {
    if (frame == null) {
      return L004DecodeResult.failure(
          L004ErrorCode.NULL_PAYLOAD, "SyncKirenosKnightsInfo frame is null");
    }
    if (frame.length < FRAME_BYTES) {
      return L004DecodeResult.failure(
          L004ErrorCode.TRUNCATED_PAYLOAD,
          "SyncKirenosKnightsInfo frame requires 10 bytes, got " + frame.length);
    }
    if (frame.length > FRAME_BYTES) {
      return L004DecodeResult.failure(
          L004ErrorCode.TRAILING_BYTES,
          "SyncKirenosKnightsInfo frame has trailing bytes: " + (frame.length - FRAME_BYTES));
    }
    int totalLen = FrameCodec.peekTotalLength(frame);
    int streamHash = FrameCodec.peekStreamHash(frame);
    int opcode = FrameCodec.peekOpcode(frame);
    if (totalLen != FRAME_BYTES || streamHash != FrameCodec.HASH_NETSTREAM || opcode != OPCODE) {
      return L004DecodeResult.failure(
          L004ErrorCode.HEADER_MISMATCH,
          String.format(
              "Unexpected 0x08EA frame header len=%d stream=0x%04X op=0x%04X",
              totalLen, streamHash, opcode));
    }
    byte[] body = new byte[BODY_BYTES];
    System.arraycopy(frame, FrameCodec.HEADER_LEN, body, 0, BODY_BYTES);
    return decodeBody(body);
  }

  public static Packet emit(long kirenosKnightsLevel, Consumer<Packet> sink) {
    Packet pushPacket = encodePacket(kirenosKnightsLevel);
    if (sink != null) {
      sink.accept(pushPacket);
    }
    return pushPacket;
  }

  public static Packet emitAfterRewardClaim(
      P12WaveStateDao dao, int characterId, Consumer<Packet> sink) {
    long knightsLevel = resolveKnightsLevel(dao, characterId);
    return emit(knightsLevel, sink);
  }

  public static long resolveKnightsLevel(P12WaveStateDao dao, int characterId) {
    if (dao == null || dao.database() == null || characterId <= 0) {
      return 1L;
    }
    try (Connection conn = dao.database().open()) {
      long claimedSeasons = queryClaimedSeasonCount(conn, characterId);
      if (claimedSeasons > 0L) {
        return clampU32(claimedSeasons);
      }
      long archivedLevel = queryArchivedCharacterLevel(conn, characterId);
      return archivedLevel > 0L ? clampU32(archivedLevel) : 1L;
    } catch (SQLException failure) {
      log.warn("Failed to resolve KirenosKnightsLevel for charId={}", characterId, failure);
      return 1L;
    }
  }

  private static long queryClaimedSeasonCount(Connection conn, int characterId)
      throws SQLException {
    if (!tableExists(conn, "rank_kirenos_reward_claim")) {
      return 0L;
    }
    String sql = "SELECT COUNT(*) FROM rank_kirenos_reward_claim WHERE character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static long queryArchivedCharacterLevel(Connection conn, int characterId)
      throws SQLException {
    if (!tableExists(conn, "rank_dps_record")) {
      return 0L;
    }
    String sql = "SELECT MAX(level) FROM rank_dps_record WHERE character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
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

  private static long clampU32(long value) {
    if (value < 0L) {
      return 0L;
    }
    return Math.min(value, MAX_U32);
  }
}

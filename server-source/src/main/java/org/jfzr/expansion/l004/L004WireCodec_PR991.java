// 【模块职责】提供 L004 6 条 C2S 请求的逐字节编解码与安全边界解析，并统一暴露 S2C 编解码入口。
// 【上游入口与下游输出】L004RankRouter_PR991 与测试直接调用；S2C 复合响应委托 L004ResponseCodec，0x08EA 委托 L004KirenosKnightsPush_PR991。
// 【线程模型与不变量】无共享可变状态；解码截断或畸形载荷只返回显式 DecodeError，不抛未捕获异常。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更请求或字符串边界校验后运行 L004ProtocolWireTest_PR991 核验容错路径。

package org.jfzr.expansion.l004;

import java.nio.charset.StandardCharsets;
import java.util.Optional;
import org.jfzr.expansion.l004.L004OpcodeRegistry_PR991.ProtocolId;
import org.jfzr.expansion.l004.L004OpcodeRegistry_PR991.Resolution;
import org.jfzr.expansion.l004.L004WireTypes.C2sRequest;
import org.jfzr.expansion.l004.L004WireTypes.DecodeError;
import org.jfzr.expansion.l004.L004WireTypes.DecodeResult;
import org.jfzr.expansion.l004.L004WireTypes.GetWorldBossResultReq;
import org.jfzr.expansion.l004.L004WireTypes.GuildBossRankListResp;
import org.jfzr.expansion.l004.L004WireTypes.GuildCompetitionRankListResp;
import org.jfzr.expansion.l004.L004WireTypes.ListWorldBossContributionReq;
import org.jfzr.expansion.l004.L004WireTypes.MentorRankListResp;
import org.jfzr.expansion.l004.L004WireTypes.ReceiveKirenosRewardReq;
import org.jfzr.expansion.l004.L004WireTypes.ReceiveKirenosRewardResp;
import org.jfzr.expansion.l004.L004WireTypes.RequestGuildBossRankListReq;
import org.jfzr.expansion.l004.L004WireTypes.RequestGuildCompetitionRankListReq;
import org.jfzr.expansion.l004.L004WireTypes.RequestMentorRankListReq;
import org.jfzr.expansion.l004.L004WireTypes.SyncKirenosKnightsInfoPush;
import org.jfzr.expansion.l004.L004WireTypes.WorldBossContributionResp;
import org.jfzr.expansion.l004.L004WireTypes.WorldBossResultResp;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;

/**
 * Byte-for-byte wire codec for all 6 L004 RankSystem C2S requests and 6+1 S2C responses/pushes.
 *
 * <p>Startup hash verification is enforced through {@link L004OpcodeRegistry_PR991#verifyOpcodeHashes()}.
 */
public final class L004WireCodec_PR991 {
  static final int MAX_ARRAY_COUNT = 10_000;
  static final int MAX_WSTRING_UNITS = 1_024;

  static {
    L004OpcodeRegistry_PR991.verifyOpcodeHashes();
  }

  private L004WireCodec_PR991() {}

  // ---- C2S Encoders ----

  public static Packet encodeReceiveKirenosRewardC2s(int c2sOpcode, String seasonKey) {
    if (seasonKey == null || seasonKey.isEmpty()) {
      return new Packet(c2sOpcode, new byte[0]);
    }
    return new Packet(c2sOpcode, RoleListBuilder.wstr(seasonKey));
  }

  public static Packet encodeListWorldBossContributionC2s(int c2sOpcode, int type) {
    byte[] body = new PacketWriter().u32(type).toByteArray();
    return new Packet(c2sOpcode, body);
  }

  public static Packet encodeEmptyC2s(int c2sOpcode) {
    return new Packet(c2sOpcode, new byte[0]);
  }

  // ---- C2S Decoders ----

  public static DecodeResult<C2sRequest> decodeC2s(Packet packet) {
    if (packet == null) {
      return DecodeResult.fail(DecodeError.NULL_PAYLOAD, "C2S packet is null");
    }
    return decodeC2s(packet.opcode(), packet.body());
  }

  public static DecodeResult<C2sRequest> decodeC2s(int c2sOpcode, byte[] body) {
    if (body == null) {
      return DecodeResult.fail(DecodeError.NULL_PAYLOAD, "C2S body is null");
    }
    Optional<Resolution> resolved = L004OpcodeRegistry_PR991.resolveC2s(c2sOpcode);
    if (resolved.isEmpty()) {
      return DecodeResult.fail(
          DecodeError.UNSUPPORTED_OPCODE,
          String.format("Unsupported L004 C2S opcode: 0x%04X", c2sOpcode));
    }
    return decodeByProtocol(resolved.get().entry().id(), body);
  }

  private static DecodeResult<C2sRequest> decodeByProtocol(ProtocolId id, byte[] body) {
    return switch (id) {
      case RECEIVE_KIRENOS_REWARD -> decodeReceiveKirenosReward(body);
      case GET_WORLD_BOSS_RESULT -> decodeEmpty(body, new GetWorldBossResultReq());
      case REQUEST_MENTOR_RANK_LIST -> decodeEmpty(body, new RequestMentorRankListReq());
      case LIST_WORLD_BOSS_CONTRIBUTION -> decodeListWorldBossContribution(body);
      case REQUEST_GUILD_BOSS_RANK_LIST -> decodeEmpty(body, new RequestGuildBossRankListReq());
      case REQUEST_GUILD_COMPETITION_RANK_LIST ->
          decodeEmpty(body, new RequestGuildCompetitionRankListReq());
    };
  }

  private static DecodeResult<C2sRequest> decodeEmpty(byte[] body, C2sRequest emptyRequest) {
    if (body.length != 0) {
      return DecodeResult.fail(
          DecodeError.TRAILING_BYTES,
          "Expected empty C2S payload, got " + body.length + " bytes");
    }
    return DecodeResult.success(emptyRequest);
  }

  private static DecodeResult<C2sRequest> decodeReceiveKirenosReward(byte[] body) {
    if (body.length == 0) {
      return DecodeResult.success(new ReceiveKirenosRewardReq(null));
    }
    PacketReader reader = new PacketReader(body);
    DecodeResult<String> season = readWideString(reader);
    if (!season.ok()) {
      return DecodeResult.fail(season.error(), season.message());
    }
    if (reader.remaining() != 0) {
      return DecodeResult.fail(
          DecodeError.TRAILING_BYTES,
          "ReceiveKirenosReward has trailing bytes: " + reader.remaining());
    }
    String trimmed = season.value().trim();
    String key = trimmed.isEmpty() ? null : trimmed;
    return DecodeResult.success(new ReceiveKirenosRewardReq(key));
  }

  private static DecodeResult<C2sRequest> decodeListWorldBossContribution(byte[] body) {
    if (body.length == 0) {
      return DecodeResult.success(new ListWorldBossContributionReq(0));
    }
    if (body.length < 4) {
      return DecodeResult.fail(
          DecodeError.TRUNCATED_PAYLOAD,
          "ListWorldBossContribution requires 4-byte u32 Type, got " + body.length);
    }
    if (body.length > 4) {
      return DecodeResult.fail(
          DecodeError.TRAILING_BYTES,
          "ListWorldBossContribution has trailing bytes: " + (body.length - 4));
    }
    PacketReader reader = new PacketReader(body);
    long rawType = reader.u32();
    int type = rawType > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) rawType;
    return DecodeResult.success(new ListWorldBossContributionReq(type));
  }

  // ---- S2C Facade ----

  public static Packet encodeReceiveKirenosRewardS2c(ReceiveKirenosRewardResp resp) {
    return L004ResponseCodec.encodeReceiveKirenosReward(resp);
  }

  public static DecodeResult<ReceiveKirenosRewardResp> decodeReceiveKirenosRewardS2c(byte[] body) {
    return L004ResponseCodec.decodeReceiveKirenosReward(body);
  }

  public static Packet encodeWorldBossResultS2c(WorldBossResultResp resp) {
    return L004ResponseCodec.encodeWorldBossResult(resp);
  }

  public static DecodeResult<WorldBossResultResp> decodeWorldBossResultS2c(byte[] body) {
    return L004ResponseCodec.decodeWorldBossResult(body);
  }

  public static Packet encodeMentorRankListS2c(MentorRankListResp resp) {
    return L004ResponseCodec.encodeMentorRankList(resp);
  }

  public static DecodeResult<MentorRankListResp> decodeMentorRankListS2c(byte[] body) {
    return L004ResponseCodec.decodeMentorRankList(body);
  }

  public static Packet encodeWorldBossContributionS2c(
      Resolution resolution, WorldBossContributionResp resp) {
    if (resolution == null || resolution.entry().id() != ProtocolId.LIST_WORLD_BOSS_CONTRIBUTION) {
      throw new IllegalArgumentException("Resolution must target LIST_WORLD_BOSS_CONTRIBUTION");
    }
    return L004ResponseCodec.encodeWorldBossContribution(resolution.targetS2c(), resp);
  }

  public static Packet encodeWorldBossContributionS2c(
      int s2cOpcode, WorldBossContributionResp resp) {
    return L004ResponseCodec.encodeWorldBossContribution(s2cOpcode, resp);
  }

  public static DecodeResult<WorldBossContributionResp> decodeWorldBossContributionS2c(
      byte[] body) {
    return L004ResponseCodec.decodeWorldBossContribution(body);
  }

  public static Packet encodeGuildBossRankListS2c(GuildBossRankListResp resp) {
    return L004GuildRankCodec.encodeGuildBossRankList(resp);
  }

  public static DecodeResult<GuildBossRankListResp> decodeGuildBossRankListS2c(byte[] body) {
    return L004GuildRankCodec.decodeGuildBossRankList(body);
  }

  public static Packet encodeGuildCompetitionRankListS2c(GuildCompetitionRankListResp resp) {
    return L004GuildRankCodec.encodeGuildCompetitionRankList(resp);
  }

  public static DecodeResult<GuildCompetitionRankListResp> decodeGuildCompetitionRankListS2c(
      byte[] body) {
    return L004GuildRankCodec.decodeGuildCompetitionRankList(body);
  }

  public static Packet encodeSyncKirenosKnightsInfoS2c(long kirenosKnightsLevel) {
    return L004KirenosKnightsPush_PR991.encode(kirenosKnightsLevel);
  }

  public static DecodeResult<SyncKirenosKnightsInfoPush> decodeSyncKirenosKnightsInfoS2c(
      Packet packet) {
    return L004KirenosKnightsPush_PR991.decode(packet);
  }

  // ---- Shared Safe Wire Primitives ----

  static DecodeResult<String> readWideString(PacketReader reader) {
    if (reader.remaining() < 2) {
      return DecodeResult.fail(
          DecodeError.TRUNCATED_PAYLOAD, "Missing 2-byte wstring length prefix");
    }
    int codeUnits = reader.u16();
    if (codeUnits < 1 || codeUnits > MAX_WSTRING_UNITS) {
      return DecodeResult.fail(
          DecodeError.INVALID_STRING, "Invalid wstring code unit count: " + codeUnits);
    }
    int byteCount = codeUnits * 2;
    if (reader.remaining() < byteCount) {
      return DecodeResult.fail(
          DecodeError.TRUNCATED_PAYLOAD,
          "Truncated wstring: need " + byteCount + " bytes, remaining=" + reader.remaining());
    }
    byte[] raw = reader.bytes(byteCount);
    if (raw[byteCount - 2] != 0 || raw[byteCount - 1] != 0) {
      return DecodeResult.fail(DecodeError.INVALID_STRING, "Unterminated UTF-16LE wstring");
    }
    return DecodeResult.success(new String(raw, 0, byteCount - 2, StandardCharsets.UTF_16LE));
  }

  static DecodeResult<Boolean> readBool(PacketReader reader) {
    if (reader.remaining() < 1) {
      return DecodeResult.fail(DecodeError.TRUNCATED_PAYLOAD, "Missing bool byte");
    }
    int raw = reader.u8();
    if (raw != 0 && raw != 1) {
      return DecodeResult.fail(DecodeError.INVALID_BOOL, "Invalid bool wire byte: " + raw);
    }
    return DecodeResult.success(raw == 1);
  }

  static DecodeResult<Void> readTagHeader(
      PacketReader reader, int expectedTag16, int expectedType16, String label) {
    if (reader.remaining() < 4) {
      return DecodeResult.fail(
          DecodeError.TRUNCATED_PAYLOAD, "Truncated header for " + label);
    }
    int actualTag = reader.u16();
    int actualType = reader.u16();
    if (actualTag != expectedTag16 || actualType != expectedType16) {
      return DecodeResult.fail(
          DecodeError.INVALID_HEADER,
          label + " header mismatch: got (" + actualTag + "," + actualType + ")");
    }
    return DecodeResult.success(null);
  }

  static DecodeResult<Integer> readArrayHeader(
      PacketReader reader, int expectedTag16, String label) {
    DecodeResult<Void> hdr = readTagHeader(reader, expectedTag16, 14652, label);
    if (!hdr.ok()) {
      return DecodeResult.fail(hdr.error(), hdr.message());
    }
    if (reader.remaining() < 4) {
      return DecodeResult.fail(
          DecodeError.TRUNCATED_PAYLOAD, "Missing array count for " + label);
    }
    long count = reader.u32();
    if (count > MAX_ARRAY_COUNT) {
      return DecodeResult.fail(
          DecodeError.INVALID_COUNT, label + " array count exceeds limit: " + count);
    }
    return DecodeResult.success((int) count);
  }
}

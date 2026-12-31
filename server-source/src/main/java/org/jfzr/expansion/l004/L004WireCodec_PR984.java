/* 【模块职责】提供 L004 6 条 C2S 请求与 6+1 条 S2C 响应的独立逐字节编解码入口及异常容错包装。
 * 【上游入口与下游输出】L004RankRouter_PR984 与单测调用本类；底层委派至 L004RankS2cCodec 与 L004KirenosKnightsPush。
 * 【线程模型与不变量】静态初始化触发 L004OpcodeRegistry.verifyStartupHashes()；解码异常一律收口为 L004DecodeResult 错误码。
 * 【安全修改指南（供人类与轻量 AI 阅读）】禁止放宽截断/尾字节校验；修改后运行 L004ProtocolWireTest 核验容错与闭环。
 */

package org.jfzr.expansion.l004;

import org.jfzr.expansion.l004.L004OpcodeRegistry.RouteMetadata;
import org.jfzr.expansion.l004.L004ProtocolModels.GetWorldBossResultReq;
import org.jfzr.expansion.l004.L004ProtocolModels.GuildBossRankListRes;
import org.jfzr.expansion.l004.L004ProtocolModels.GuildCompetitionRankListRes;
import org.jfzr.expansion.l004.L004ProtocolModels.L004C2sRequest;
import org.jfzr.expansion.l004.L004ProtocolModels.L004DecodeResult;
import org.jfzr.expansion.l004.L004ProtocolModels.L004ErrorCode;
import org.jfzr.expansion.l004.L004ProtocolModels.ListWorldBossContributionReq;
import org.jfzr.expansion.l004.L004ProtocolModels.MentorRankListRes;
import org.jfzr.expansion.l004.L004ProtocolModels.ReceiveKirenosRewardReq;
import org.jfzr.expansion.l004.L004ProtocolModels.ReceiveKirenosRewardRes;
import org.jfzr.expansion.l004.L004ProtocolModels.RequestGuildBossRankListReq;
import org.jfzr.expansion.l004.L004ProtocolModels.RequestGuildCompetitionRankListReq;
import org.jfzr.expansion.l004.L004ProtocolModels.RequestMentorRankListReq;
import org.jfzr.expansion.l004.L004ProtocolModels.SyncKirenosKnightsInfoPayload;
import org.jfzr.expansion.l004.L004ProtocolModels.WorldBossContributionRes;
import org.jfzr.expansion.l004.L004ProtocolModels.WorldBossResultRes;
import org.jfzr.expansion.l004.L004WirePrimitives.WireFormatException;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;

public final class L004WireCodec_PR984 {
  static {
    L004OpcodeRegistry.verifyStartupHashes();
  }

  private L004WireCodec_PR984() {}

  public static Packet encodeRequest(int c2sOpcode, L004C2sRequest request) {
    RouteMetadata route = L004OpcodeRegistry.resolveC2s(c2sOpcode);
    if (route == null || request == null) {
      throw new IllegalArgumentException(
          "Unsupported C2S opcode or null request: 0x" + Integer.toHexString(c2sOpcode));
    }
    byte[] body = encodeRequestBody(request);
    return new Packet(c2sOpcode, body);
  }

  public static L004DecodeResult<L004C2sRequest> decodeRequest(Packet packet) {
    if (packet == null) {
      return L004DecodeResult.failure(L004ErrorCode.NULL_PAYLOAD, "C2S packet is null");
    }
    return decodeRequest(packet.opcode(), packet.body());
  }

  public static L004DecodeResult<L004C2sRequest> decodeRequest(int c2sOpcode, byte[] body) {
    RouteMetadata route = L004OpcodeRegistry.resolveC2s(c2sOpcode);
    if (route == null) {
      return L004DecodeResult.failure(
          L004ErrorCode.UNSUPPORTED_OPCODE,
          "Unsupported L004 C2S opcode: 0x" + Integer.toHexString(c2sOpcode));
    }
    if (body == null) {
      return L004DecodeResult.failure(L004ErrorCode.NULL_PAYLOAD, "C2S body is null");
    }
    try {
      return L004DecodeResult.success(decodeRequestByRoute(route.routeId(), body));
    } catch (WireFormatException failure) {
      return L004DecodeResult.failure(failure.errorCode(), failure.getMessage());
    }
  }

  public static Packet encodeKirenosRewardReply(ReceiveKirenosRewardRes res) {
    return new Packet(
        L004OpcodeRegistry.S2C_RECEIVE_KIRENOS_REWARD, L004RankS2cCodec.encodeKirenosReward(res));
  }

  public static L004DecodeResult<ReceiveKirenosRewardRes> decodeKirenosRewardReply(byte[] body) {
    if (body == null) {
      return L004DecodeResult.failure(L004ErrorCode.NULL_PAYLOAD, "KirenosReward reply body is null");
    }
    try {
      return L004DecodeResult.success(L004RankS2cCodec.decodeKirenosReward(body));
    } catch (WireFormatException failure) {
      return L004DecodeResult.failure(failure.errorCode(), failure.getMessage());
    }
  }

  public static Packet encodeWorldBossResultReply(WorldBossResultRes res) {
    return new Packet(
        L004OpcodeRegistry.S2C_GET_WORLD_BOSS_RESULT, L004RankS2cCodec.encodeWorldBossResult(res));
  }

  public static L004DecodeResult<WorldBossResultRes> decodeWorldBossResultReply(byte[] body) {
    if (body == null) {
      return L004DecodeResult.failure(L004ErrorCode.NULL_PAYLOAD, "WorldBossResult reply body is null");
    }
    try {
      return L004DecodeResult.success(L004RankS2cCodec.decodeWorldBossResult(body));
    } catch (WireFormatException failure) {
      return L004DecodeResult.failure(failure.errorCode(), failure.getMessage());
    }
  }

  public static Packet encodeMentorRankListReply(MentorRankListRes res) {
    return new Packet(
        L004OpcodeRegistry.S2C_MENTOR_RANK_LIST_RESULT, L004RankS2cCodec.encodeMentorRankList(res));
  }

  public static L004DecodeResult<MentorRankListRes> decodeMentorRankListReply(byte[] body) {
    if (body == null) {
      return L004DecodeResult.failure(L004ErrorCode.NULL_PAYLOAD, "MentorRankList reply body is null");
    }
    try {
      return L004DecodeResult.success(L004RankS2cCodec.decodeMentorRankList(body));
    } catch (WireFormatException failure) {
      return L004DecodeResult.failure(failure.errorCode(), failure.getMessage());
    }
  }

  public static Packet encodeWorldBossContributionReply(
      int incomingC2sOpcode, WorldBossContributionRes res) {
    int s2cOpcode = L004OpcodeRegistry.resolveReplyS2cOpcode(incomingC2sOpcode);
    return new Packet(s2cOpcode, L004RankS2cCodec.encodeWorldBossContribution(res));
  }

  public static L004DecodeResult<WorldBossContributionRes> decodeWorldBossContributionReply(
      byte[] body) {
    if (body == null) {
      return L004DecodeResult.failure(
          L004ErrorCode.NULL_PAYLOAD, "WorldBossContribution reply body is null");
    }
    try {
      return L004DecodeResult.success(L004RankS2cCodec.decodeWorldBossContribution(body));
    } catch (WireFormatException failure) {
      return L004DecodeResult.failure(failure.errorCode(), failure.getMessage());
    }
  }

  public static Packet encodeGuildBossRankListReply(GuildBossRankListRes res) {
    return new Packet(
        L004OpcodeRegistry.S2C_GUILD_BOSS_RANK_LIST_RESULT,
        L004RankS2cCodec.encodeGuildBossRankList(res));
  }

  public static L004DecodeResult<GuildBossRankListRes> decodeGuildBossRankListReply(byte[] body) {
    if (body == null) {
      return L004DecodeResult.failure(
          L004ErrorCode.NULL_PAYLOAD, "GuildBossRankList reply body is null");
    }
    try {
      return L004DecodeResult.success(L004RankS2cCodec.decodeGuildBossRankList(body));
    } catch (WireFormatException failure) {
      return L004DecodeResult.failure(failure.errorCode(), failure.getMessage());
    }
  }

  public static Packet encodeGuildCompetitionRankListReply(GuildCompetitionRankListRes res) {
    return new Packet(
        L004OpcodeRegistry.S2C_GUILD_COMPETITION_RANK_LIST_RESULT,
        L004RankS2cCodec.encodeGuildCompetitionRankList(res));
  }

  public static L004DecodeResult<GuildCompetitionRankListRes> decodeGuildCompetitionRankListReply(
      byte[] body) {
    if (body == null) {
      return L004DecodeResult.failure(
          L004ErrorCode.NULL_PAYLOAD, "GuildCompetitionRankList reply body is null");
    }
    try {
      return L004DecodeResult.success(L004RankS2cCodec.decodeGuildCompetitionRankList(body));
    } catch (WireFormatException failure) {
      return L004DecodeResult.failure(failure.errorCode(), failure.getMessage());
    }
  }

  public static Packet encodeSyncKirenosKnightsInfo(long kirenosKnightsLevel) {
    return L004KirenosKnightsPush.encodePacket(kirenosKnightsLevel);
  }

  public static L004DecodeResult<SyncKirenosKnightsInfoPayload> decodeSyncKirenosKnightsInfo(
      byte[] body) {
    return L004KirenosKnightsPush.decodeBody(body);
  }

  private static byte[] encodeRequestBody(L004C2sRequest request) {
    if (request instanceof ReceiveKirenosRewardReq req) {
      if (req.seasonKey() == null || req.seasonKey().isEmpty()) {
        return new byte[0];
      }
      PacketWriter writer = new PacketWriter();
      L004WirePrimitives.writeWstr(writer, req.seasonKey());
      return writer.toByteArray();
    }
    if (request instanceof GetWorldBossResultReq req) {
      return req.bossFilter() == 0L
          ? new byte[0]
          : new PacketWriter().u32(req.bossFilter()).toByteArray();
    }
    if (request instanceof ListWorldBossContributionReq req) {
      return new PacketWriter().u32(req.type()).toByteArray();
    }
    if (request instanceof RequestMentorRankListReq req) {
      return encodeOptionalPage(req.pageIndex(), req.pageSize());
    }
    if (request instanceof RequestGuildBossRankListReq req) {
      return encodeOptionalPage(req.pageIndex(), req.pageSize());
    }
    RequestGuildCompetitionRankListReq req = (RequestGuildCompetitionRankListReq) request;
    return encodeOptionalPage(req.pageIndex(), req.pageSize());
  }

  private static byte[] encodeOptionalPage(long pageIndex, long pageSize) {
    if (pageIndex == 0L && pageSize == 0L) {
      return new byte[0];
    }
    PacketWriter writer = new PacketWriter().u32(pageIndex);
    if (pageSize > 0L) {
      writer.u32(pageSize);
    }
    return writer.toByteArray();
  }

  private static L004C2sRequest decodeRequestByRoute(
      L004OpcodeRegistry.RouteId routeId, byte[] body) throws WireFormatException {
    return switch (routeId) {
      case RECEIVE_KIRENOS_REWARD -> decodeKirenosRewardReq(body);
      case GET_WORLD_BOSS_RESULT -> decodeWorldBossResultReq(body);
      case REQUEST_MENTOR_RANK_LIST -> decodePagedReq(body, RequestMentorRankListReq::new);
      case LIST_WORLD_BOSS_CONTRIBUTION -> decodeWorldBossContributionReq(body);
      case REQUEST_GUILD_BOSS_RANK_LIST -> decodePagedReq(body, RequestGuildBossRankListReq::new);
      case REQUEST_GUILD_COMPETITION_RANK_LIST ->
          decodePagedReq(body, RequestGuildCompetitionRankListReq::new);
    };
  }

  private static ReceiveKirenosRewardReq decodeKirenosRewardReq(byte[] body)
      throws WireFormatException {
    if (body.length == 0) {
      return new ReceiveKirenosRewardReq("");
    }
    PacketReader reader = new PacketReader(body);
    String seasonKey = L004WirePrimitives.readWstr(reader, "SeasonKey");
    L004WirePrimitives.requireConsumed(reader, "ReceiveKirenosRewardReq");
    return new ReceiveKirenosRewardReq(seasonKey);
  }

  private static GetWorldBossResultReq decodeWorldBossResultReq(byte[] body)
      throws WireFormatException {
    if (body.length == 0) {
      return new GetWorldBossResultReq(0L);
    }
    PacketReader reader = new PacketReader(body);
    long bossFilter = L004WirePrimitives.readU32(reader, "BossFilter");
    L004WirePrimitives.requireConsumed(reader, "GetWorldBossResultReq");
    return new GetWorldBossResultReq(bossFilter);
  }

  private static ListWorldBossContributionReq decodeWorldBossContributionReq(byte[] body)
      throws WireFormatException {
    if (body.length == 0) {
      return new ListWorldBossContributionReq(0);
    }
    PacketReader reader = new PacketReader(body);
    int type = L004WirePrimitives.readI32(reader, "Type");
    L004WirePrimitives.requireConsumed(reader, "ListWorldBossContributionReq");
    if (type < 0 || type > 2) {
      throw new WireFormatException(
          L004ErrorCode.INVALID_FIELD_VALUE, "ListWorldBossContribution Type out of range: " + type);
    }
    return new ListWorldBossContributionReq(type);
  }

  @FunctionalInterface
  private interface PagedReqFactory<T extends L004C2sRequest> {
    T create(long pageIndex, long pageSize);
  }

  private static <T extends L004C2sRequest> T decodePagedReq(
      byte[] body, PagedReqFactory<T> factory) throws WireFormatException {
    if (body.length == 0) {
      return factory.create(0L, 0L);
    }
    PacketReader reader = new PacketReader(body);
    long pageIndex = L004WirePrimitives.readU32(reader, "PageIndex");
    if (reader.remaining() == 0) {
      return factory.create(pageIndex, 0L);
    }
    long pageSize = L004WirePrimitives.readU32(reader, "PageSize");
    L004WirePrimitives.requireConsumed(reader, "PagedRankReq");
    return factory.create(pageIndex, pageSize);
  }
}

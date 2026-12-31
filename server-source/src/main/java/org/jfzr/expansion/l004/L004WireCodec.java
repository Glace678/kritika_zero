/* 【模块职责】提供 L004 6+1 协议逐字节编解码与世界 Boss 强类型容器编解码的唯一统一入口。
 * 【上游入口与下游输出】L004RankRouter、L004WorldBossSnapshotReader 与单测调用本类；底层委派 L004RankS2cCodec 与 L004KirenosKnightsPush。
 * 【线程模型与不变量】静态初始化触发 L004OpcodeRegistry.verifyStartupHashes()；畸形载荷收口为 L004DecodeResult 错误码，不抛未捕获异常。
 * 【安全修改指南（供人类与轻量 AI 阅读）】禁止放宽截断/尾字节校验；修改后运行 L004ProtocolWireTest 与 L004WorldBossSnapshotTest。
 */

package org.jfzr.expansion.l004;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Function;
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
import org.jfzr.expansion.l004.L004ProtocolModels.WorldBossGuildRankItem;
import org.jfzr.expansion.l004.L004ProtocolModels.WorldBossIndivRankItem;
import org.jfzr.expansion.l004.L004ProtocolModels.WorldBossResultRes;
import org.jfzr.expansion.l004.L004WirePrimitives.WireFormatException;
import org.jfzr.expansion.l004.L004WorldBossModels.ContributionResponseView;
import org.jfzr.expansion.l004.L004WorldBossModels.GuildSnapshotEntry;
import org.jfzr.expansion.l004.L004WorldBossModels.IndividualRankEntry;
import org.jfzr.expansion.l004.L004WorldBossModels.WorldBossResultView;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;

public final class L004WireCodec {
  public static final int S2C_GET_WORLD_BOSS_RESULT = L004OpcodeRegistry.S2C_GET_WORLD_BOSS_RESULT;
  public static final int S2C_LIST_WORLD_BOSS_CONTRIB =
      L004OpcodeRegistry.S2C_LIST_WORLD_BOSS_CONTRIBUTION_LEGACY;

  public static final int PLAYER_RANK_ARRAY_TAG16 = 36591;
  public static final int GUILD_RANK_ARRAY_TAG16 = 41314;

  public static final int WB_INDIV_RANK_ELEM_TYPE16 =
      OpcodeHash.hash16("Apple::WorldBossIndividualRankInfo");
  public static final int WB_GUILD_RANK_ELEM_TYPE16 =
      OpcodeHash.hash16("Apple::WorldBossGuildRankInfo");

  static {
    L004OpcodeRegistry.verifyStartupHashes();
  }

  private L004WireCodec() {}

  // ---- 6+1 C2S / S2C unified protocol codec ----

  public static Packet encodeRequest(int c2sOpcode, L004C2sRequest request) {
    RouteMetadata route = L004OpcodeRegistry.resolveC2s(c2sOpcode);
    if (route == null || request == null) {
      throw new IllegalArgumentException(
          "Unsupported C2S opcode or null request: 0x" + Integer.toHexString(c2sOpcode));
    }
    return new Packet(c2sOpcode, encodeRequestBody(request));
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
    return decodeSafe(body, "KirenosReward reply", L004RankS2cCodec::decodeKirenosReward);
  }

  public static Packet encodeWorldBossResultReply(WorldBossResultRes res) {
    return new Packet(
        L004OpcodeRegistry.S2C_GET_WORLD_BOSS_RESULT, L004RankS2cCodec.encodeWorldBossResult(res));
  }

  public static L004DecodeResult<WorldBossResultRes> decodeWorldBossResultReply(byte[] body) {
    return decodeSafe(body, "WorldBossResult reply", L004RankS2cCodec::decodeWorldBossResult);
  }

  public static Packet encodeMentorRankListReply(MentorRankListRes res) {
    return new Packet(
        L004OpcodeRegistry.S2C_MENTOR_RANK_LIST_RESULT, L004RankS2cCodec.encodeMentorRankList(res));
  }

  public static L004DecodeResult<MentorRankListRes> decodeMentorRankListReply(byte[] body) {
    return decodeSafe(body, "MentorRankList reply", L004RankS2cCodec::decodeMentorRankList);
  }

  public static Packet encodeWorldBossContributionReply(
      int incomingC2sOpcode, WorldBossContributionRes res) {
    int s2cOpcode = L004OpcodeRegistry.resolveReplyS2cOpcode(incomingC2sOpcode);
    return new Packet(s2cOpcode, L004RankS2cCodec.encodeWorldBossContribution(res));
  }

  public static L004DecodeResult<WorldBossContributionRes> decodeWorldBossContributionReply(
      byte[] body) {
    return decodeSafe(
        body, "WorldBossContribution reply", L004RankS2cCodec::decodeWorldBossContribution);
  }

  public static Packet encodeGuildBossRankListReply(GuildBossRankListRes res) {
    return new Packet(
        L004OpcodeRegistry.S2C_GUILD_BOSS_RANK_LIST_RESULT,
        L004RankS2cCodec.encodeGuildBossRankList(res));
  }

  public static L004DecodeResult<GuildBossRankListRes> decodeGuildBossRankListReply(byte[] body) {
    return decodeSafe(body, "GuildBossRankList reply", L004RankS2cCodec::decodeGuildBossRankList);
  }

  public static Packet encodeGuildCompetitionRankListReply(GuildCompetitionRankListRes res) {
    return new Packet(
        L004OpcodeRegistry.S2C_GUILD_COMPETITION_RANK_LIST_RESULT,
        L004RankS2cCodec.encodeGuildCompetitionRankList(res));
  }

  public static L004DecodeResult<GuildCompetitionRankListRes> decodeGuildCompetitionRankListReply(
      byte[] body) {
    return decodeSafe(
        body, "GuildCompetitionRankList reply", L004RankS2cCodec::decodeGuildCompetitionRankList);
  }

  public static Packet encodeSyncKirenosKnightsInfo(long kirenosKnightsLevel) {
    return L004KirenosKnightsPush.encodePacket(kirenosKnightsLevel);
  }

  public static L004DecodeResult<SyncKirenosKnightsInfoPayload> decodeSyncKirenosKnightsInfo(
      byte[] body) {
    return L004KirenosKnightsPush.decodeBody(body);
  }

  // ---- WorldBoss snapshot view & typed ContainerPayload helpers ----

  public static ContainerPayload toIndividualContainerPayload(List<IndividualRankEntry> rows) {
    if (rows == null || rows.isEmpty()) {
      return ContainerPayload.arrayOf(List.of(), 0);
    }
    List<byte[]> items = new ArrayList<>(rows.size());
    for (IndividualRankEntry row : rows) {
      items.add(new PacketWriter()
          .u32(row.rank())
          .u64(row.characterId())
          .bytes(RoleListBuilder.wstr(row.playerName()))
          .u32(row.classType())
          .u64(row.totalDamage())
          .u64(row.guildId())
          .toByteArray());
    }
    return ContainerPayload.arrayOf(items, WB_INDIV_RANK_ELEM_TYPE16);
  }

  public static ContainerPayload toGuildContainerPayload(List<GuildSnapshotEntry> rows) {
    if (rows == null || rows.isEmpty()) {
      return ContainerPayload.arrayOf(List.of(), 0);
    }
    List<byte[]> items = new ArrayList<>(rows.size());
    for (GuildSnapshotEntry row : rows) {
      items.add(new PacketWriter()
          .u32(row.rank())
          .u64(row.guildId())
          .bytes(RoleListBuilder.wstr(row.guildName()))
          .u32(row.guildLevel())
          .u64(row.totalDamage())
          .u32(row.memberCount())
          .toByteArray());
    }
    return ContainerPayload.arrayOf(items, WB_GUILD_RANK_ELEM_TYPE16);
  }

  public static Packet encodeContributionReply(ContributionResponseView view) {
    ContributionResponseView safe = view == null ? ContributionResponseView.empty(0) : view;
    List<WorldBossIndivRankItem> players = new ArrayList<>(safe.playerRanks().size());
    for (IndividualRankEntry p : safe.playerRanks()) {
      players.add(new WorldBossIndivRankItem(
          p.rank(), p.characterId(), p.playerName(), p.classType(), p.totalDamage(), p.guildId()));
    }
    List<WorldBossGuildRankItem> guilds = new ArrayList<>(safe.guildRanks().size());
    for (GuildSnapshotEntry g : safe.guildRanks()) {
      guilds.add(new WorldBossGuildRankItem(
          g.rank(), g.guildId(), g.guildName(), g.guildLevel(), g.totalDamage(), g.memberCount()));
    }
    byte[] body = L004RankS2cCodec.encodeWorldBossContribution(
        new WorldBossContributionRes(safe.type(), players, guilds));
    return new Packet(S2C_LIST_WORLD_BOSS_CONTRIB, body);
  }

  public static ContributionResponseView decodeContributionReply(byte[] body) {
    L004DecodeResult<WorldBossContributionRes> decoded = decodeWorldBossContributionReply(body);
    if (!decoded.ok()) {
      throw new IllegalArgumentException(decoded.detail());
    }
    WorldBossContributionRes res = decoded.value();
    List<IndividualRankEntry> players = new ArrayList<>(res.playerRanks().size());
    for (WorldBossIndivRankItem p : res.playerRanks()) {
      players.add(new IndividualRankEntry(
          (int) p.rank(), p.characterId(), p.playerName(), (int) p.classType(),
          p.totalDamage(), p.guildId()));
    }
    List<GuildSnapshotEntry> guilds = new ArrayList<>(res.guildRanks().size());
    for (WorldBossGuildRankItem g : res.guildRanks()) {
      guilds.add(new GuildSnapshotEntry(
          (int) g.rank(), g.guildId(), g.guildName(), (int) g.guildLevel(),
          g.totalDamage(), (int) g.memberCount(), 0L));
    }
    return new ContributionResponseView(res.type(), players, guilds);
  }

  public static Packet encodeResultReply(WorldBossResultView view) {
    WorldBossResultView safe = view == null ? WorldBossResultView.empty() : view;
    WorldBossResultRes res = new WorldBossResultRes(
        safe.bossIndex(), safe.bossLevel(), safe.hpPercent(), safe.finishPlayerName(),
        safe.finishClassType(), safe.overcome(), safe.updateTimeTicks(),
        safe.individualRank(), safe.individualTotal(), safe.individualDamage(),
        safe.guildRank(), safe.guildTotal(), safe.guildDamage());
    return encodeWorldBossResultReply(res);
  }

  public static WorldBossResultView decodeResultReply(byte[] body) {
    L004DecodeResult<WorldBossResultRes> decoded = decodeWorldBossResultReply(body);
    if (!decoded.ok()) {
      throw new IllegalArgumentException(decoded.detail());
    }
    WorldBossResultRes r = decoded.value();
    return new WorldBossResultView(
        0L, (int) r.index(), (int) r.level(), r.hpPercent(), r.playerName(), r.classType(),
        r.isOvercome(), r.updateTimeTicks(), (int) r.individualRank(), r.individualTotalRank(),
        r.individualContribute(), (int) r.guildRank(), r.guildTotalRank(), r.guildContribute());
  }

  public static <T> void writeTypedArray(
      PacketWriter writer,
      int fieldTag16,
      int elemType16,
      List<T> items,
      BiConsumer<PacketWriter, T> elementEncoder) {
    int count = items == null ? 0 : items.size();
    L004WirePrimitives.writeArrayHeader(writer, fieldTag16, count);
    for (int index = 0; index < count; index++) {
      if (elemType16 > 0) {
        L004WirePrimitives.writeItemHeader(writer, index, elemType16);
      }
      elementEncoder.accept(writer, items.get(index));
    }
  }

  public static <T> List<T> readTypedArray(
      PacketReader reader,
      int expectedFieldTag16,
      int expectedElemType16,
      Function<PacketReader, T> elementDecoder) {
    try {
      int count = L004WirePrimitives.readArrayHeader(reader, expectedFieldTag16, "Array");
      List<T> items = new ArrayList<>(count);
      for (int index = 0; index < count; index++) {
        if (expectedElemType16 > 0) {
          L004WirePrimitives.readItemHeader(reader, index, expectedElemType16, "ArrayItem");
        }
        items.add(elementDecoder.apply(reader));
      }
      return List.copyOf(items);
    } catch (WireFormatException failure) {
      throw new IllegalArgumentException(failure.getMessage(), failure);
    }
  }

  // ---- Internal helpers ----

  @FunctionalInterface
  private interface BodyDecoder<T> {
    T decode(byte[] body) throws WireFormatException;
  }

  private static <T> L004DecodeResult<T> decodeSafe(
      byte[] body, String label, BodyDecoder<T> decoder) {
    if (body == null) {
      return L004DecodeResult.failure(L004ErrorCode.NULL_PAYLOAD, label + " body is null");
    }
    try {
      return L004DecodeResult.success(decoder.decode(body));
    } catch (WireFormatException failure) {
      return L004DecodeResult.failure(failure.errorCode(), failure.getMessage());
    }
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
    if (reader.remaining() == 4) {
      L004WirePrimitives.readU32(reader, "ClassType");
    }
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

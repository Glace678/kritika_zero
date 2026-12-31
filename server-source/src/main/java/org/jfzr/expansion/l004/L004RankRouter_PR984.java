/* 【模块职责】承接 L004 6 条冷门 RankSystem 真实 C2S 与历史别名双哈希路由、S2C 分流与 0x08EA 后置推送。
 * 【上游入口与下游输出】可独立调用或次日 2 行挂载至 P12WaveRouter；业务委派 RankingPersistenceService，不修改既有源码。
 * 【线程模型与不变量】无全局可变状态；畸形载荷返回明确错误码回包不抛未捕获异常；0xE727 仅响应 0x385F，与 0xCF54/开箱隔离。
 * 【安全修改指南（供人类与轻量 AI 阅读）】挂载或调整分流策略后运行 L004ProtocolWireTest 与 WorldBossMentorKirenosRankRegression。
 */

package org.jfzr.expansion.l004;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l004.L004OpcodeRegistry.RouteId;
import org.jfzr.expansion.l004.L004OpcodeRegistry.RouteMetadata;
import org.jfzr.expansion.l004.L004ProtocolModels.GuildBossRankListRes;
import org.jfzr.expansion.l004.L004ProtocolModels.GuildCompetitionRankListRes;
import org.jfzr.expansion.l004.L004ProtocolModels.L004C2sRequest;
import org.jfzr.expansion.l004.L004ProtocolModels.L004DecodeResult;
import org.jfzr.expansion.l004.L004ProtocolModels.L004ErrorCode;
import org.jfzr.expansion.l004.L004ProtocolModels.MentorRankListRes;
import org.jfzr.expansion.l004.L004ProtocolModels.ReceiveKirenosRewardRes;
import org.jfzr.expansion.l004.L004ProtocolModels.WorldBossContributionRes;
import org.jfzr.expansion.l004.L004ProtocolModels.WorldBossResultRes;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.pvp.RankingPersistenceService;
import org.jfzr.session.Session;

public final class L004RankRouter_PR984 {
  private static final String ENABLED_FLAG = "jfzr.expansion.l004.enabled";

  public record L004DispatchOutcome(
      boolean handled,
      L004ErrorCode decodeError,
      int replyS2cOpcode,
      boolean kirenosPushEmitted) {}

  private L004RankRouter_PR984() {}

  public static boolean isEnabled() {
    return Boolean.parseBoolean(System.getProperty(ENABLED_FLAG, "true"));
  }

  public static boolean supportsC2s(int opcode) {
    return L004OpcodeRegistry.supportsC2s(opcode);
  }

  public static boolean tryHandle(GameContext context, Session clientSession, Packet packet) {
    if (!isEnabled() || context == null || clientSession == null || packet == null) {
      return false;
    }
    if (!L004OpcodeRegistry.supportsC2s(packet.opcode())) {
      return false;
    }
    L004DispatchOutcome outcome =
        dispatchDetailed(
            context.database(),
            clientSession,
            packet,
            reply -> context.sendPacket(clientSession, reply));
    return outcome.handled();
  }

  public static boolean dispatch(
      Database database, Session clientSession, Packet packet, Consumer<Packet> replySink) {
    return dispatchDetailed(database, clientSession, packet, replySink).handled();
  }

  public static L004DispatchOutcome dispatchDetailed(
      Database database, Session clientSession, Packet packet, Consumer<Packet> replySink) {
    if (!isEnabled() || database == null || clientSession == null || packet == null) {
      return new L004DispatchOutcome(false, L004ErrorCode.NULL_PAYLOAD, 0, false);
    }
    RouteMetadata route = L004OpcodeRegistry.resolveC2s(packet.opcode());
    if (route == null) {
      return new L004DispatchOutcome(false, L004ErrorCode.UNSUPPORTED_OPCODE, 0, false);
    }
    int replyS2cOpcode = route.resolveReplyS2cOpcode(packet.opcode());
    L004DecodeResult<L004C2sRequest> decoded = L004WireCodec_PR984.decodeRequest(packet);
    if (!decoded.ok()) {
      emitErrorReply(route, replyS2cOpcode, decoded.code(), replySink);
      return new L004DispatchOutcome(true, decoded.code(), replyS2cOpcode, false);
    }
    return executeAuthorizedRoute(
        database, clientSession, packet, route, replyS2cOpcode, replySink);
  }

  private static L004DispatchOutcome executeAuthorizedRoute(
      Database database,
      Session clientSession,
      Packet packet,
      RouteMetadata route,
      int replyS2cOpcode,
      Consumer<Packet> replySink) {
    P12WaveStateDao dao = new P12WaveStateDao(database);
    int characterId = Math.max(0, clientSession.characterId());
    Packet normalized = new Packet(route.legacyC2sOpcode(), packet.body());
    Map<String, Object> overrides = new LinkedHashMap<>();
    RankingPersistenceService.handlePacket(dao, characterId, clientSession, normalized, overrides);

    P12BinaryWireCodec.RouteSchema legacySchema =
        P12BinaryWireCodec.route(route.legacyC2sOpcode());
    Packet encoded = P12BinaryWireCodec.encodeReply(legacySchema, overrides);
    Packet replyPacket = new Packet(replyS2cOpcode, encoded.body());
    if (replySink != null) {
      replySink.accept(replyPacket);
    }
    boolean pushed = maybeEmitKirenosPush(route, dao, characterId, overrides, replySink);
    return new L004DispatchOutcome(true, L004ErrorCode.OK, replyS2cOpcode, pushed);
  }

  private static boolean maybeEmitKirenosPush(
      RouteMetadata route,
      P12WaveStateDao dao,
      int characterId,
      Map<String, Object> overrides,
      Consumer<Packet> replySink) {
    if (route.routeId() != RouteId.RECEIVE_KIRENOS_REWARD) {
      return false;
    }
    Object rawResult = overrides.get("Result");
    if (!(rawResult instanceof Number resultNum) || resultNum.intValue() != 0) {
      return false;
    }
    L004KirenosKnightsPush.emitAfterRewardClaim(dao, characterId, replySink);
    return true;
  }

  private static void emitErrorReply(
      RouteMetadata route,
      int replyS2cOpcode,
      L004ErrorCode errorCode,
      Consumer<Packet> replySink) {
    if (replySink == null) {
      return;
    }
    int wireErr = errorCode.wireResultCode();
    byte[] body =
        switch (route.routeId()) {
          case RECEIVE_KIRENOS_REWARD ->
              L004RankS2cCodec.encodeKirenosReward(new ReceiveKirenosRewardRes(wireErr));
          case GET_WORLD_BOSS_RESULT ->
              L004RankS2cCodec.encodeWorldBossResult(
                  new WorldBossResultRes(0L, 0L, 0L, "", 0, false, 0L, 0L, 0L, 0L, 0L, 0L, 0L));
          case REQUEST_MENTOR_RANK_LIST ->
              L004RankS2cCodec.encodeMentorRankList(new MentorRankListRes(wireErr, List.of()));
          case LIST_WORLD_BOSS_CONTRIBUTION ->
              L004RankS2cCodec.encodeWorldBossContribution(
                  new WorldBossContributionRes(wireErr, List.of(), List.of()));
          case REQUEST_GUILD_BOSS_RANK_LIST ->
              L004RankS2cCodec.encodeGuildBossRankList(
                  new GuildBossRankListRes(wireErr, List.of(), List.of()));
          case REQUEST_GUILD_COMPETITION_RANK_LIST ->
              L004RankS2cCodec.encodeGuildCompetitionRankList(
                  new GuildCompetitionRankListRes(
                      wireErr, List.of(), 0L, 0L, 0L, "", "", 0L, 0L));
        };
    replySink.accept(new Packet(replyS2cOpcode, body));
  }
}

// 【模块职责】承接 L004 范围 6 条真实 C2S 与 6 条历史别名路由分发，完成 S2C 协议号分流与 0x08EA 联动推送。
// 【上游入口与下游输出】供 P12WaveRouter 次日两行挂载调用；委派既有 RankingPersistenceService 查库，经回执回调发包。
// 【线程模型与不变量】无共享可变状态；畸形包不抛未捕获异常，0x385F->0xE727 与 0x8C25->0xCF54 严格上下文隔离。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改分发或领奖推送后运行 L004ProtocolWireTest_PR991 与 WorldBossMentorKirenosRankRegression。

package org.jfzr.expansion.l004;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.IntToLongFunction;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l004.L004OpcodeRegistry_PR991.OpcodeSource;
import org.jfzr.expansion.l004.L004OpcodeRegistry_PR991.ProtocolId;
import org.jfzr.expansion.l004.L004OpcodeRegistry_PR991.Resolution;
import org.jfzr.expansion.l004.L004WireTypes.C2sRequest;
import org.jfzr.expansion.l004.L004WireTypes.DecodeError;
import org.jfzr.expansion.l004.L004WireTypes.DecodeResult;
import org.jfzr.expansion.l004.L004WireTypes.GuildBossRankListResp;
import org.jfzr.expansion.l004.L004WireTypes.GuildCompetitionEntry;
import org.jfzr.expansion.l004.L004WireTypes.GuildCompetitionRankListResp;
import org.jfzr.expansion.l004.L004WireTypes.MentorRankListResp;
import org.jfzr.expansion.l004.L004WireTypes.ReceiveKirenosRewardResp;
import org.jfzr.expansion.l004.L004WireTypes.WorldBossContributionResp;
import org.jfzr.expansion.l004.L004WireTypes.WorldBossResultResp;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.pvp.RankingPersistenceService;
import org.jfzr.session.Session;

/**
 * Pluggable dual-hash dispatcher for the 6 L004 RankSystem protocols and {@code 0x08EA} push.
 *
 * <p>Accepts both authoritative {@code opcodes.csv} C2S opcodes and legacy alias opcodes, bridges
 * business queries to {@link RankingPersistenceService} without mutating legacy classes, routes
 * {@code ListWorldBossContribution} replies to {@code 0xE727} (authoritative) or {@code 0xCF54}
 * (legacy), and emits {@code 0x08EA} when authoritative {@code ReceiveKirenosReward} succeeds.
 */
public final class L004RankRouter_PR991 {
  private static final String FLAG_KEY = "jfzr.expansion.l004";

  public record DispatchOutcome(
      boolean handled,
      DecodeError decodeError,
      String errorMessage,
      Resolution resolution,
      List<Packet> outboundPackets) {
    public boolean ok() {
      return handled && decodeError == DecodeError.OK;
    }
  }

  private L004RankRouter_PR991() {}

  public static boolean isEnabled() {
    return Boolean.parseBoolean(System.getProperty(FLAG_KEY, "true"));
  }

  public static boolean supports(int c2sOpcode) {
    return L004OpcodeRegistry_PR991.supportsC2s(c2sOpcode);
  }

  /** Convenience entry point for 2-line integration inside {@code P12WaveRouter.tryHandle}. */
  public static boolean tryHandle(GameContext context, Session clientSession, Packet packet) {
    if (!isEnabled() || context == null || clientSession == null || packet == null) {
      return false;
    }
    if (!supports(packet.opcode())) {
      return false;
    }
    return dispatch(
        context.database(),
        clientSession,
        packet,
        reply -> context.sendPacket(clientSession, reply));
  }

  public static boolean dispatch(
      Database database, Session clientSession, Packet packet, Consumer<Packet> replySink) {
    return dispatchWithOutcome(database, clientSession, packet, replySink, null).handled();
  }

  public static DispatchOutcome dispatchWithOutcome(
      Database database,
      Session clientSession,
      Packet packet,
      Consumer<Packet> replySink,
      IntToLongFunction knightsLevelProvider) {
    if (!isEnabled() || database == null || clientSession == null || packet == null) {
      return new DispatchOutcome(false, DecodeError.OK, "", null, List.of());
    }
    Optional<Resolution> resolved = L004OpcodeRegistry_PR991.resolveC2s(packet.opcode());
    if (resolved.isEmpty()) {
      return new DispatchOutcome(false, DecodeError.UNSUPPORTED_OPCODE, "", null, List.of());
    }
    Resolution resolution = resolved.get();
    DecodeResult<C2sRequest> decoded = L004WireCodec_PR991.decodeC2s(packet);
    if (!decoded.ok()) {
      return emitDecodeErrorReply(resolution, decoded, replySink);
    }
    return executeAndEmit(database, clientSession, packet, resolution, replySink, knightsLevelProvider);
  }

  private static DispatchOutcome emitDecodeErrorReply(
      Resolution resolution, DecodeResult<C2sRequest> failed, Consumer<Packet> replySink) {
    Packet errorReply = buildErrorReply(resolution, failed.errorCode());
    if (replySink != null) {
      replySink.accept(errorReply);
    }
    return new DispatchOutcome(
        true, failed.error(), failed.message(), resolution, List.of(errorReply));
  }

  private static Packet buildErrorReply(Resolution resolution, int errorCode) {
    return switch (resolution.entry().id()) {
      case RECEIVE_KIRENOS_REWARD ->
          L004WireCodec_PR991.encodeReceiveKirenosRewardS2c(new ReceiveKirenosRewardResp(errorCode));
      case GET_WORLD_BOSS_RESULT ->
          L004WireCodec_PR991.encodeWorldBossResultS2c(
              new WorldBossResultResp(0L, 0L, 0L, "", 0, false, 0L, 0L, 0L, 0L, 0L, 0L, 0L));
      case REQUEST_MENTOR_RANK_LIST ->
          L004WireCodec_PR991.encodeMentorRankListS2c(new MentorRankListResp(errorCode, List.of()));
      case LIST_WORLD_BOSS_CONTRIBUTION ->
          L004WireCodec_PR991.encodeWorldBossContributionS2c(
              resolution, new WorldBossContributionResp(-errorCode, List.of(), List.of()));
      case REQUEST_GUILD_BOSS_RANK_LIST ->
          L004WireCodec_PR991.encodeGuildBossRankListS2c(
              new GuildBossRankListResp(errorCode, List.of(), List.of()));
      case REQUEST_GUILD_COMPETITION_RANK_LIST ->
          L004WireCodec_PR991.encodeGuildCompetitionRankListS2c(
              new GuildCompetitionRankListResp(
                  errorCode,
                  List.of(),
                  0L,
                  new GuildCompetitionEntry(0L, 0L, "", "", 0L, 0L)));
    };
  }

  private static DispatchOutcome executeAndEmit(
      Database database,
      Session clientSession,
      Packet incoming,
      Resolution resolution,
      Consumer<Packet> replySink,
      IntToLongFunction knightsLevelProvider) {
    int legacyOpcode = resolution.entry().legacyAliasC2s();
    int characterId = Math.max(0, clientSession.characterId());
    P12WaveStateDao dao = new P12WaveStateDao(database);
    Map<String, Object> overrides = new HashMap<>();
    Packet bridged = new Packet(legacyOpcode, incoming.body());
    RankingPersistenceService.handlePacket(dao, characterId, clientSession, bridged, overrides);

    P12BinaryWireCodec.RouteSchema legacySchema = P12BinaryWireCodec.route(legacyOpcode);
    Packet encodedLegacy = P12BinaryWireCodec.encodeReply(legacySchema, overrides);
    Packet replyPacket = new Packet(resolution.targetS2c(), encodedLegacy.body());

    List<Packet> outbound = new ArrayList<>(2);
    outbound.add(replyPacket);
    if (replySink != null) {
      replySink.accept(replyPacket);
    }
    maybeEmitKirenosPush(
        database, characterId, resolution, overrides, outbound, replySink, knightsLevelProvider);
    return new DispatchOutcome(true, DecodeError.OK, "", resolution, List.copyOf(outbound));
  }

  private static void maybeEmitKirenosPush(
      Database database,
      int characterId,
      Resolution resolution,
      Map<String, Object> overrides,
      List<Packet> outbound,
      Consumer<Packet> replySink,
      IntToLongFunction knightsLevelProvider) {
    if (resolution.entry().id() != ProtocolId.RECEIVE_KIRENOS_REWARD
        || resolution.source() != OpcodeSource.AUTHORITATIVE) {
      return;
    }
    Object rawResult = overrides.get("Result");
    int result = rawResult instanceof Number num ? num.intValue() : 1;
    if (result != 0) {
      return;
    }
    long level = knightsLevelProvider != null
        ? knightsLevelProvider.applyAsLong(characterId)
        : L004KirenosKnightsPush_PR991.resolveKnightsLevel(database, characterId);
    L004KirenosKnightsPush_PR991.emitIfClaimed(
        result,
        level,
        push -> {
          outbound.add(push);
          if (replySink != null) {
            replySink.accept(push);
          }
        });
  }
}

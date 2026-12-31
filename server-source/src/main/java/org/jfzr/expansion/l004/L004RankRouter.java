/* 【模块职责】L004 唯一权威门面路由器：承接 6 条权威 C2S 与 6 条历史别名，直连 L004 内部安全模块并输出合规 S2C。
 * 【上游入口与下游输出】供 P12WaveRouter 2 行挂载调用；内部直连 L004KirenosRewardService、L004WorldBossSnapshotReader、L004GuildRankQueryService 与 L004MentorRankQueryService。
 * 【线程模型与不变量】无全局可变状态；统一受 -Djfzr.expansion.l004.enabled 控制；畸形包/空库/未登录角色均返回明确回包且不抛未捕获异常；0x385F->0xE727 与 0x8C25->0xCF54 严格隔离。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更路由或协议映射后运行 L004ProtocolWireTest、L004KirenosRewardSecurityTest、L004PaginationDosDefenseTest 与 L004GuildMentorIsolationTest。
 */

package org.jfzr.expansion.l004;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l004.L004GuildRankQueryService.GuildMemberRankRow;
import org.jfzr.expansion.l004.L004GuildRankQueryService.GuildRankRow;
import org.jfzr.expansion.l004.L004KirenosRewardService.ClaimOutcome;
import org.jfzr.expansion.l004.L004MentorRankQueryService.MentorRankRow;
import org.jfzr.expansion.l004.L004OpcodeRegistry.RouteMetadata;
import org.jfzr.expansion.l004.L004PageGuard.L004PageRequest;
import org.jfzr.expansion.l004.L004ProtocolModels.GuildBossGuildRankItem;
import org.jfzr.expansion.l004.L004ProtocolModels.GuildBossMemberRankItem;
import org.jfzr.expansion.l004.L004ProtocolModels.GuildBossRankListRes;
import org.jfzr.expansion.l004.L004ProtocolModels.GuildCompetitionRankItem;
import org.jfzr.expansion.l004.L004ProtocolModels.GuildCompetitionRankListRes;
import org.jfzr.expansion.l004.L004ProtocolModels.L004C2sRequest;
import org.jfzr.expansion.l004.L004ProtocolModels.L004DecodeResult;
import org.jfzr.expansion.l004.L004ProtocolModels.L004ErrorCode;
import org.jfzr.expansion.l004.L004ProtocolModels.ListWorldBossContributionReq;
import org.jfzr.expansion.l004.L004ProtocolModels.MentorRankItem;
import org.jfzr.expansion.l004.L004ProtocolModels.MentorRankListRes;
import org.jfzr.expansion.l004.L004ProtocolModels.ReceiveKirenosRewardRes;
import org.jfzr.expansion.l004.L004ProtocolModels.RequestGuildBossRankListReq;
import org.jfzr.expansion.l004.L004ProtocolModels.RequestGuildCompetitionRankListReq;
import org.jfzr.expansion.l004.L004ProtocolModels.RequestMentorRankListReq;
import org.jfzr.expansion.l004.L004ProtocolModels.WorldBossContributionRes;
import org.jfzr.expansion.l004.L004ProtocolModels.WorldBossGuildRankItem;
import org.jfzr.expansion.l004.L004ProtocolModels.WorldBossIndivRankItem;
import org.jfzr.expansion.l004.L004ProtocolModels.WorldBossResultRes;
import org.jfzr.expansion.l004.L004WorldBossModels.ContributionResponseView;
import org.jfzr.expansion.l004.L004WorldBossModels.GuildSnapshotEntry;
import org.jfzr.expansion.l004.L004WorldBossModels.IndividualRankEntry;
import org.jfzr.expansion.l004.L004WorldBossModels.WorldBossResultView;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

public final class L004RankRouter {
  public static final String ENABLED_FLAG = "jfzr.expansion.l004.enabled";

  public static final int OP_KIRENOS_REWARD = L004OpcodeRegistry.C2S_RECEIVE_KIRENOS_REWARD;
  public static final int OP_WB_RESULT = L004OpcodeRegistry.C2S_GET_WORLD_BOSS_RESULT;
  public static final int OP_MENTOR_RANK = L004OpcodeRegistry.C2S_REQUEST_MENTOR_RANK_LIST;
  public static final int OP_WB_CONTRIB = L004OpcodeRegistry.C2S_LIST_WORLD_BOSS_CONTRIBUTION;
  public static final int OP_GUILD_BOSS_RANK = L004OpcodeRegistry.C2S_REQUEST_GUILD_BOSS_RANK_LIST;
  public static final int OP_GUILD_COMP_RANK =
      L004OpcodeRegistry.C2S_REQUEST_GUILD_COMPETITION_RANK_LIST;

  public record L004DispatchOutcome(
      boolean handled,
      L004ErrorCode decodeError,
      int replyS2cOpcode,
      boolean kirenosPushEmitted) {}

  private L004RankRouter() {}

  public static boolean isEnabled() {
    return Boolean.parseBoolean(System.getProperty(ENABLED_FLAG, "true"));
  }

  public static boolean supportsC2s(int opcode) {
    return L004OpcodeRegistry.supportsC2s(opcode);
  }

  public static boolean supports(int opcode) {
    return supportsC2s(opcode);
  }

  public static boolean tryHandle(GameContext context, Session clientSession, Packet packet) {
    if (!isEnabled() || context == null || clientSession == null || packet == null) {
      return false;
    }
    if (!supportsC2s(packet.opcode())) {
      return false;
    }
    L004DispatchOutcome outcome = dispatchDetailed(
        context.database(), clientSession, packet, reply -> context.sendPacket(clientSession, reply));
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
    L004DecodeResult<L004C2sRequest> decoded = L004WireCodec.decodeRequest(packet);
    if (!decoded.ok()) {
      emitErrorReply(route, replyS2cOpcode, decoded.code(), replySink);
      return new L004DispatchOutcome(true, decoded.code(), replyS2cOpcode, false);
    }
    return executeRoute(
        database, Math.max(0, clientSession.characterId()), packet, route,
        decoded.value(), replyS2cOpcode, replySink);
  }

  /** 只读 overrides 兼容分发入口（供隔离与回归测试调用，输出标准线协议键）。 */
  public static boolean dispatch(
      P12WaveStateDao dao, int characterId, int opcode, Map<String, Object> overrides) {
    if (!isEnabled() || dao == null || overrides == null || !supportsC2s(opcode)) {
      return false;
    }
    RouteMetadata route = L004OpcodeRegistry.resolveC2s(opcode);
    return switch (route.routeId()) {
      case GET_WORLD_BOSS_RESULT -> {
        L004WorldBossSnapshotReader.fillWorldBossResultOverrides(
            dao.database(), characterId, overrides, Instant.now());
        yield true;
      }
      case LIST_WORLD_BOSS_CONTRIBUTION -> {
        L004WorldBossSnapshotReader.fillContributionOverrides(
            dao.database(), new byte[0], overrides, Instant.now());
        yield true;
      }
      case REQUEST_GUILD_BOSS_RANK_LIST -> {
        fillGuildSummaryOverrides(
            dao, characterId, L004GuildScoreAttributionStore.MODE_GUILD_BOSS, overrides);
        yield true;
      }
      case REQUEST_GUILD_COMPETITION_RANK_LIST -> {
        fillGuildSummaryOverrides(
            dao, characterId, L004GuildScoreAttributionStore.MODE_GUILD_COMPETITION, overrides);
        yield true;
      }
      case REQUEST_MENTOR_RANK_LIST -> {
        fillMentorSummaryOverrides(dao, characterId, overrides);
        yield true;
      }
      case RECEIVE_KIRENOS_REWARD -> {
        ClaimOutcome out = new L004KirenosRewardService(dao.database())
            .handleReceiveReward(characterId, new byte[0], null);
        overrides.put("Result", out.resultCode());
        yield true;
      }
    };
  }

  private static L004DispatchOutcome executeRoute(
      Database database,
      int characterId,
      Packet packet,
      RouteMetadata route,
      L004C2sRequest request,
      int replyS2cOpcode,
      Consumer<Packet> replySink) {
    return switch (route.routeId()) {
      case RECEIVE_KIRENOS_REWARD ->
          handleKirenosReward(database, characterId, packet, replyS2cOpcode, replySink);
      case GET_WORLD_BOSS_RESULT -> {
        handleWorldBossResult(database, characterId, replySink);
        yield new L004DispatchOutcome(true, L004ErrorCode.OK, replyS2cOpcode, false);
      }
      case LIST_WORLD_BOSS_CONTRIBUTION -> {
        handleWorldBossContribution(
            database, packet.opcode(), (ListWorldBossContributionReq) request, replySink);
        yield new L004DispatchOutcome(true, L004ErrorCode.OK, replyS2cOpcode, false);
      }
      case REQUEST_GUILD_BOSS_RANK_LIST -> {
        handleGuildBossRank(
            new P12WaveStateDao(database), characterId,
            (RequestGuildBossRankListReq) request, replySink);
        yield new L004DispatchOutcome(true, L004ErrorCode.OK, replyS2cOpcode, false);
      }
      case REQUEST_GUILD_COMPETITION_RANK_LIST -> {
        handleGuildCompetitionRank(
            new P12WaveStateDao(database), characterId,
            (RequestGuildCompetitionRankListReq) request, replySink);
        yield new L004DispatchOutcome(true, L004ErrorCode.OK, replyS2cOpcode, false);
      }
      case REQUEST_MENTOR_RANK_LIST -> {
        handleMentorRank(
            new P12WaveStateDao(database), (RequestMentorRankListReq) request, replySink);
        yield new L004DispatchOutcome(true, L004ErrorCode.OK, replyS2cOpcode, false);
      }
    };
  }

  private static L004DispatchOutcome handleKirenosReward(
      Database database,
      int characterId,
      Packet packet,
      int replyS2cOpcode,
      Consumer<Packet> replySink) {
    ClaimOutcome outcome = new L004KirenosRewardService(database)
        .handleReceiveReward(characterId, packet.body(), replySink);
    boolean pushed = outcome.succeeded() && outcome.syncKnightsPacket() != null;
    return new L004DispatchOutcome(true, L004ErrorCode.OK, replyS2cOpcode, pushed);
  }

  private static void handleWorldBossResult(
      Database database, int characterId, Consumer<Packet> replySink) {
    WorldBossResultView view =
        L004WorldBossSnapshotReader.readWorldBossResult(database, characterId, Instant.now());
    emitPacket(L004WireCodec.encodeResultReply(view), replySink);
  }

  private static void handleWorldBossContribution(
      Database database,
      int incomingOpcode,
      ListWorldBossContributionReq request,
      Consumer<Packet> replySink) {
    ContributionResponseView view = L004WorldBossSnapshotReader.readContribution(
        database, request.type(), L004PageGuard.MAX_PAGE_SIZE, Instant.now());
    List<WorldBossIndivRankItem> players = new ArrayList<>(view.playerRanks().size());
    for (IndividualRankEntry entry : view.playerRanks()) {
      players.add(new WorldBossIndivRankItem(
          entry.rank(), entry.characterId(), entry.playerName(),
          entry.classType(), entry.totalDamage(), entry.guildId()));
    }
    List<WorldBossGuildRankItem> guilds = new ArrayList<>(view.guildRanks().size());
    for (GuildSnapshotEntry entry : view.guildRanks()) {
      guilds.add(new WorldBossGuildRankItem(
          entry.rank(), entry.guildId(), entry.guildName(),
          entry.guildLevel(), entry.totalDamage(), entry.memberCount()));
    }
    Packet reply = L004WireCodec.encodeWorldBossContributionReply(
        incomingOpcode, new WorldBossContributionRes(view.type(), players, guilds));
    emitPacket(reply, replySink);
  }

  private static void handleGuildBossRank(
      P12WaveStateDao dao,
      int characterId,
      RequestGuildBossRankListReq request,
      Consumer<Packet> replySink) {
    String season = L004GuildScoreAttributionStore.DEFAULT_SEASON_KEY;
    L004PageRequest pageReq = toPageRequest(request.pageIndex(), request.pageSize());
    List<GuildRankRow> guildRows = L004GuildRankQueryService.queryGuildLeaderboardPage(
        dao, L004GuildScoreAttributionStore.MODE_GUILD_BOSS, season, pageReq);
    GuildRankRow self = L004GuildRankQueryService.querySelfGuildRank(
        dao, characterId, L004GuildScoreAttributionStore.MODE_GUILD_BOSS, season);
    List<GuildMemberRankRow> memberRows = self == null
        ? List.of()
        : L004GuildRankQueryService.queryGuildBossMemberRanks(
            dao, self.guildId(), season, L004PageGuard.MAX_PAGE_SIZE);
    List<GuildBossGuildRankItem> guilds = new ArrayList<>(guildRows.size());
    for (GuildRankRow row : guildRows) {
      guilds.add(new GuildBossGuildRankItem(
          row.rank(), row.guildLevel(), row.guildName(),
          row.masterName(), row.totalScore(), row.memberCount()));
    }
    List<GuildBossMemberRankItem> members = new ArrayList<>(memberRows.size());
    for (GuildMemberRankRow row : memberRows) {
      members.add(new GuildBossMemberRankItem(
          row.rank(), row.characterId(), row.characterName(), row.score(), row.stageCleared()));
    }
    emitPacket(
        L004WireCodec.encodeGuildBossRankListReply(new GuildBossRankListRes(0, guilds, members)),
        replySink);
  }

  private static void handleGuildCompetitionRank(
      P12WaveStateDao dao,
      int characterId,
      RequestGuildCompetitionRankListReq request,
      Consumer<Packet> replySink) {
    String season = L004GuildScoreAttributionStore.DEFAULT_SEASON_KEY;
    L004PageRequest pageReq = toPageRequest(request.pageIndex(), request.pageSize());
    List<GuildRankRow> guildRows = L004GuildRankQueryService.queryGuildLeaderboardPage(
        dao, L004GuildScoreAttributionStore.MODE_GUILD_COMPETITION, season, pageReq);
    GuildRankRow self = L004GuildRankQueryService.querySelfGuildRank(
        dao, characterId, L004GuildScoreAttributionStore.MODE_GUILD_COMPETITION, season);
    Map<Integer, Long> warPoints = loadScopedWarPoints(dao, season, guildRows, self);
    List<GuildCompetitionRankItem> infos = new ArrayList<>(guildRows.size());
    for (GuildRankRow row : guildRows) {
      infos.add(new GuildCompetitionRankItem(
          row.rank(), row.guildLevel(), row.guildName(), row.masterName(),
          row.totalScore(), warPoints.getOrDefault(row.guildId(), 0L)));
    }
    GuildCompetitionRankListRes res = new GuildCompetitionRankListRes(
        0, infos, infos.size(),
        self == null ? 0L : self.rank(),
        self == null ? 0L : self.guildLevel(),
        self == null ? "" : self.guildName(),
        self == null ? "" : self.masterName(),
        self == null ? 0L : self.totalScore(),
        self == null ? 0L : warPoints.getOrDefault(self.guildId(), 0L));
    emitPacket(L004WireCodec.encodeGuildCompetitionRankListReply(res), replySink);
  }

  private static void handleMentorRank(
      P12WaveStateDao dao, RequestMentorRankListReq request, Consumer<Packet> replySink) {
    L004PageRequest pageReq = toPageRequest(request.pageIndex(), request.pageSize());
    List<MentorRankRow> rows = L004MentorRankQueryService.queryMentorRankPage(dao, pageReq);
    List<MentorRankItem> items = new ArrayList<>(rows.size());
    for (MentorRankRow row : rows) {
      items.add(new MentorRankItem(
          row.rank(), row.mentorId(), row.mentorName(),
          row.totalPoints(), row.graduatedCount(), row.activeCount()));
    }
    emitPacket(L004WireCodec.encodeMentorRankListReply(new MentorRankListRes(0, items)), replySink);
  }

  private static Map<Integer, Long> loadScopedWarPoints(
      P12WaveStateDao dao, String season, List<GuildRankRow> pageGuilds, GuildRankRow self) {
    Set<Integer> scoped = new LinkedHashSet<>(pageGuilds.size() + 1);
    for (GuildRankRow row : pageGuilds) {
      if (row.guildId() > 0 && scoped.size() < L004PageGuard.MAX_PAGE_SIZE) {
        scoped.add(row.guildId());
      }
    }
    if (self != null && self.guildId() > 0) {
      scoped.add(self.guildId());
    }
    if (scoped.isEmpty()) {
      return Map.of();
    }
    try (Connection conn = dao.database().open()) {
      return L004GuildRankQuery.queryScopedGuildWarPoints(conn, season, scoped);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query scoped guild war points", failure);
    }
  }

  private static void fillGuildSummaryOverrides(
      P12WaveStateDao dao, int characterId, String mode, Map<String, Object> overrides) {
    String season = L004GuildScoreAttributionStore.DEFAULT_SEASON_KEY;
    List<GuildRankRow> top = L004GuildRankQueryService.queryGuildLeaderboardPage(
        dao, mode, season, L004PageRequest.of(1, L004PageGuard.MAX_PAGE_SIZE));
    GuildRankRow self = L004GuildRankQueryService.querySelfGuildRank(dao, characterId, mode, season);
    overrides.put("Result", 0);
    overrides.put("RankListCount", (long) top.size());
    overrides.put("Rank", self == null ? 0L : (long) self.rank());
  }

  private static void fillMentorSummaryOverrides(
      P12WaveStateDao dao, int characterId, Map<String, Object> overrides) {
    List<MentorRankRow> top = L004MentorRankQueryService.queryMentorRankPage(
        dao, L004PageRequest.of(1, L004PageGuard.MAX_PAGE_SIZE));
    MentorRankRow self = L004MentorRankQueryService.findMentorRank(dao, characterId);
    overrides.put("Result", 0);
    overrides.put("RankListCount", (long) top.size());
    overrides.put("Rank", self == null ? 0L : (long) self.rank());
  }

  private static L004PageRequest toPageRequest(long pageIndex, long pageSize) {
    int safePage = (int) Math.min(Integer.MAX_VALUE, Math.max(0L, pageIndex));
    int safeSize = (int) Math.min(Integer.MAX_VALUE, Math.max(0L, pageSize));
    return L004PageRequest.of(safePage, safeSize);
  }

  private static void emitPacket(Packet packet, Consumer<Packet> replySink) {
    if (replySink != null && packet != null) {
      replySink.accept(packet);
    }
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
    byte[] body = switch (route.routeId()) {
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

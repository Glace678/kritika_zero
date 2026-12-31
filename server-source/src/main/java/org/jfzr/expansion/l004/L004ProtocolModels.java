/* 【模块职责】定义 L004 6+1 协议双哈希编解码的请求、响应、错误码与解码结果不可变模型。
 * 【上游入口与下游输出】L004WireCodec_PR984、L004RankS2cCodec、L004KirenosKnightsPush 与 L004RankRouter_PR984 共用本模型。
 * 【线程模型与不变量】全部为不可变 record/enum，跨 Netty 事件循环与测试线程安全共享；列表字段一律防拷贝冻结。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整字段类型或顺序须同步核对 p12_wire_schemas.tsv 并运行 L004ProtocolWireTest。
 */

package org.jfzr.expansion.l004;

import java.util.List;

public final class L004ProtocolModels {
  private L004ProtocolModels() {}

  public enum L004ErrorCode {
    OK(0),
    NULL_PAYLOAD(1001),
    UNSUPPORTED_OPCODE(1002),
    TRUNCATED_PAYLOAD(1003),
    TRAILING_BYTES(1004),
    INVALID_STRING_LENGTH(1005),
    UNTERMINATED_STRING(1006),
    INVALID_BOOL(1007),
    HEADER_MISMATCH(1008),
    INVALID_COUNT(1009),
    INVALID_FIELD_VALUE(1010);

    private final int wireResultCode;

    L004ErrorCode(int wireResultCode) {
      this.wireResultCode = wireResultCode;
    }

    public int wireResultCode() {
      return this.wireResultCode;
    }
  }

  public record L004DecodeResult<T>(L004ErrorCode code, T value, String detail) {
    public boolean ok() {
      return this.code == L004ErrorCode.OK;
    }

    public static <T> L004DecodeResult<T> success(T value) {
      return new L004DecodeResult<>(L004ErrorCode.OK, value, "");
    }

    public static <T> L004DecodeResult<T> failure(L004ErrorCode code, String detail) {
      String message = detail == null ? "" : detail;
      return new L004DecodeResult<>(code, null, message);
    }
  }

  public sealed interface L004C2sRequest
      permits ReceiveKirenosRewardReq,
          GetWorldBossResultReq,
          RequestMentorRankListReq,
          ListWorldBossContributionReq,
          RequestGuildBossRankListReq,
          RequestGuildCompetitionRankListReq {}

  public record ReceiveKirenosRewardReq(String seasonKey) implements L004C2sRequest {}

  public record GetWorldBossResultReq(long bossFilter) implements L004C2sRequest {}

  public record RequestMentorRankListReq(long pageIndex, long pageSize)
      implements L004C2sRequest {}

  public record ListWorldBossContributionReq(int type) implements L004C2sRequest {}

  public record RequestGuildBossRankListReq(long pageIndex, long pageSize)
      implements L004C2sRequest {}

  public record RequestGuildCompetitionRankListReq(long pageIndex, long pageSize)
      implements L004C2sRequest {}

  public record ReceiveKirenosRewardRes(int result) {}

  public record WorldBossResultRes(
      long index,
      long level,
      long hpPercent,
      String playerName,
      int classType,
      boolean isOvercome,
      long updateTimeTicks,
      long individualRank,
      long individualTotalRank,
      long individualContribute,
      long guildRank,
      long guildTotalRank,
      long guildContribute) {}

  public record MentorRankItem(
      long rank,
      long mentorId,
      String mentorName,
      long totalMilestonePoints,
      long graduatedCount,
      long activeApprenticeCount) {}

  public record MentorRankListRes(int result, List<MentorRankItem> ranks) {
    public MentorRankListRes {
      ranks = ranks == null ? List.of() : List.copyOf(ranks);
    }
  }

  public record WorldBossIndivRankItem(
      long rank,
      long characterId,
      String playerName,
      long classType,
      long totalDamage,
      long guildId) {}

  public record WorldBossGuildRankItem(
      long rank,
      long guildId,
      String guildName,
      long guildLevel,
      long totalDamage,
      long memberCount) {}

  public record WorldBossContributionRes(
      int type,
      List<WorldBossIndivRankItem> playerRanks,
      List<WorldBossGuildRankItem> guildRanks) {
    public WorldBossContributionRes {
      playerRanks = playerRanks == null ? List.of() : List.copyOf(playerRanks);
      guildRanks = guildRanks == null ? List.of() : List.copyOf(guildRanks);
    }
  }

  public record GuildBossGuildRankItem(
      long rank,
      long guildLevel,
      String guildName,
      String masterName,
      long totalScore,
      long memberCount) {}

  public record GuildBossMemberRankItem(
      long rank,
      long characterId,
      String playerName,
      long score,
      long stageCleared) {}

  public record GuildBossRankListRes(
      int result,
      List<GuildBossGuildRankItem> guildRanks,
      List<GuildBossMemberRankItem> memberRanks) {
    public GuildBossRankListRes {
      guildRanks = guildRanks == null ? List.of() : List.copyOf(guildRanks);
      memberRanks = memberRanks == null ? List.of() : List.copyOf(memberRanks);
    }
  }

  public record GuildCompetitionRankItem(
      long rank,
      long guildLevel,
      String guildName,
      String masterName,
      long ratingPoint,
      long warPoint) {}

  public record GuildCompetitionRankListRes(
      int result,
      List<GuildCompetitionRankItem> infos,
      long rankListCount,
      long myRank,
      long myGuildLevel,
      String myGuildName,
      String myGuildMasterName,
      long myRatingPoint,
      long myWarPoint) {
    public GuildCompetitionRankListRes {
      infos = infos == null ? List.of() : List.copyOf(infos);
      myGuildName = myGuildName == null ? "" : myGuildName;
      myGuildMasterName = myGuildMasterName == null ? "" : myGuildMasterName;
    }
  }

  public record SyncKirenosKnightsInfoPayload(long kirenosKnightsLevel) {}
}

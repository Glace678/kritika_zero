// 【模块职责】定义 L004 模块 6 条 C2S 请求、6 条 S2C 响应、0x08EA 推送与显式错误码解码结果数据结构。
// 【上游入口与下游输出】由 L004WireCodec_PR991、L004ResponseCodec、L004KirenosKnightsPush_PR991 与 L004RankRouter_PR991 共享。
// 【线程模型与不变量】所有记录类型及集合拷贝均不可变；解码失败统一以 DecodeError 表达，不抛未捕获异常。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整字段定义前先核对 p12_wire_schemas.tsv:268-279 与 p12_s2c_catalog.tsv:62。

package org.jfzr.expansion.l004;

import java.util.List;

/** Immutable wire DTOs and explicit decode error envelopes for L004 protocols. */
public final class L004WireTypes {
  private L004WireTypes() {}

  public enum DecodeError {
    OK(0),
    NULL_PAYLOAD(1001),
    UNSUPPORTED_OPCODE(1002),
    TRUNCATED_PAYLOAD(1003),
    TRAILING_BYTES(1004),
    INVALID_STRING(1005),
    INVALID_HEADER(1006),
    INVALID_BOOL(1007),
    INVALID_COUNT(1008),
    INVALID_VALUE(1009);

    private final int code;

    DecodeError(int code) {
      this.code = code;
    }

    public int code() {
      return code;
    }
  }

  public record DecodeResult<T>(DecodeError error, T value, String message) {
    public boolean ok() {
      return error == DecodeError.OK;
    }

    public int errorCode() {
      return error.code();
    }

    public static <T> DecodeResult<T> success(T value) {
      return new DecodeResult<>(DecodeError.OK, value, "");
    }

    public static <T> DecodeResult<T> fail(DecodeError error, String message) {
      String detail = message == null ? "" : message;
      return new DecodeResult<>(error, null, detail);
    }
  }

  // ---- 6 C2S Request Payloads ----

  public sealed interface C2sRequest
      permits ReceiveKirenosRewardReq,
          GetWorldBossResultReq,
          RequestMentorRankListReq,
          ListWorldBossContributionReq,
          RequestGuildBossRankListReq,
          RequestGuildCompetitionRankListReq {}

  public record ReceiveKirenosRewardReq(String seasonKey) implements C2sRequest {}

  public record GetWorldBossResultReq() implements C2sRequest {}

  public record RequestMentorRankListReq() implements C2sRequest {}

  public record ListWorldBossContributionReq(int type) implements C2sRequest {}

  public record RequestGuildBossRankListReq() implements C2sRequest {}

  public record RequestGuildCompetitionRankListReq() implements C2sRequest {}

  // ---- 6 S2C Response Payloads ----

  public record ReceiveKirenosRewardResp(int result) {}

  public record WorldBossResultResp(
      long index,
      long level,
      long hpPercent,
      String playerName,
      int classType,
      boolean overcome,
      long updateTimeTicks,
      long indivRank,
      long indivTotalRank,
      long indivContribute,
      long guildRank,
      long guildTotalRank,
      long guildContribute) {}

  public record MentorRankEntry(
      long rank,
      long mentorId,
      String mentorName,
      long totalMilestonePoints,
      long graduatedCount,
      long activeApprenticeCount) {}

  public record MentorRankListResp(int result, List<MentorRankEntry> ranks) {
    public MentorRankListResp {
      ranks = ranks == null ? List.of() : List.copyOf(ranks);
    }
  }

  public record WbIndivContributionEntry(
      long rank,
      long characterId,
      String playerName,
      long classType,
      long totalDamage,
      long guildId) {}

  public record WbGuildContributionEntry(
      long rank,
      long guildId,
      String guildName,
      long guildLevel,
      long totalDamage,
      long memberCount) {}

  public record WorldBossContributionResp(
      int type,
      List<WbIndivContributionEntry> playerRanks,
      List<WbGuildContributionEntry> guildRanks) {
    public WorldBossContributionResp {
      playerRanks = playerRanks == null ? List.of() : List.copyOf(playerRanks);
      guildRanks = guildRanks == null ? List.of() : List.copyOf(guildRanks);
    }
  }

  public record GuildBossGuildEntry(
      long rank,
      long guildLevel,
      String guildName,
      String masterName,
      long totalScore,
      long memberCount) {}

  public record GuildBossMemberEntry(
      long rank,
      long characterId,
      String playerName,
      long score,
      long stageCleared) {}

  public record GuildBossRankListResp(
      int result,
      List<GuildBossGuildEntry> guildRanks,
      List<GuildBossMemberEntry> memberRanks) {
    public GuildBossRankListResp {
      guildRanks = guildRanks == null ? List.of() : List.copyOf(guildRanks);
      memberRanks = memberRanks == null ? List.of() : List.copyOf(memberRanks);
    }
  }

  public record GuildCompetitionEntry(
      long rank,
      long guildLevel,
      String guildName,
      String masterName,
      long ratingPoint,
      long warPoint) {}

  public record GuildCompetitionRankListResp(
      int result,
      List<GuildCompetitionEntry> infos,
      long rankListCount,
      GuildCompetitionEntry myRank) {
    public GuildCompetitionRankListResp {
      infos = infos == null ? List.of() : List.copyOf(infos);
      myRank = myRank == null ? new GuildCompetitionEntry(0L, 0L, "", "", 0L, 0L) : myRank;
    }
  }

  // ---- +1 S2C Push Payload (0x08EA) ----

  public record SyncKirenosKnightsInfoPush(long kirenosKnightsLevel) {}
}

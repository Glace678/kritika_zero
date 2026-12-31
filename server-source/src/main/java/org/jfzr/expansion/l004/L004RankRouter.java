// 【模块职责】统一承接 L004 榜单路由（0x6CDA 公会 Boss 榜、0x73E9 公会争霸榜、0x1E48 师徒榜）并分发至独立只读查询服务。
// 【上游入口与下游输出】次日由主路由器接入（见 docs/expansion_wiring/L004_wiring.md），下游委派 L004GuildRankQueryService 与 L004MentorRankQueryService。
// 【线程模型与不变量】无状态纯只读分发器，不建表、不写库；未命中 opcode 返回 false 交由原链路处理。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增或调整路由映射后同步更新 L004_wiring.md 与 L004GuildMentorIsolationTest。
package org.jfzr.expansion.l004;

import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l004.L004GuildRankQueryService.GuildRankRow;
import org.jfzr.expansion.l004.L004MentorRankQueryService.MentorRankRow;

public final class L004RankRouter {
  public static final int OP_GUILD_BOSS_RANK = 0x6CDA;
  public static final int OP_GUILD_COMP_RANK = 0x73E9;
  public static final int OP_MENTOR_RANK = 0x1E48;

  public static final Set<Integer> SUPPORTED_OPCODES = Set.of(
      OP_GUILD_BOSS_RANK, OP_GUILD_COMP_RANK, OP_MENTOR_RANK);

  private static final int DEFAULT_LIMIT = 100;

  private L004RankRouter() {}

  public static boolean supports(int opcode) {
    return SUPPORTED_OPCODES.contains(opcode);
  }

  /** 分发 0x6CDA / 0x73E9 / 0x1E48 只读查询并将结构化结果写入 overrides。 */
  public static boolean dispatch(
      P12WaveStateDao dao, int characterId, int opcode, Map<String, Object> overrides) {
    if (dao == null || overrides == null || !supports(opcode)) {
      return false;
    }
    if (opcode == OP_GUILD_BOSS_RANK) {
      fillGuildRank(
          dao, characterId, L004GuildScoreAttributionStore.MODE_GUILD_BOSS, overrides);
      return true;
    }
    if (opcode == OP_GUILD_COMP_RANK) {
      fillGuildRank(
          dao, characterId, L004GuildScoreAttributionStore.MODE_GUILD_COMPETITION, overrides);
      return true;
    }
    fillMentorRank(dao, characterId, overrides);
    return true;
  }

  private static void fillGuildRank(
      P12WaveStateDao dao, int characterId, String mode, Map<String, Object> overrides) {
    String season = L004GuildScoreAttributionStore.DEFAULT_SEASON_KEY;
    List<GuildRankRow> top = L004GuildRankQueryService.queryGuildLeaderboard(
        dao, mode, season, DEFAULT_LIMIT);
    GuildRankRow self = L004GuildRankQueryService.querySelfGuildRank(dao, characterId, mode, season);
    overrides.put("Result", 0);
    overrides.put("L004GuildTopRanks", top);
    overrides.put("L004SelfGuildRank", self);
    overrides.put("RankListCount", (long) top.size());
    overrides.put("Rank", self == null ? 0L : (long) self.rank());
  }

  private static void fillMentorRank(
      P12WaveStateDao dao, int characterId, Map<String, Object> overrides) {
    List<MentorRankRow> top = L004MentorRankQueryService.topMentorRanks(dao, DEFAULT_LIMIT);
    MentorRankRow self = L004MentorRankQueryService.findMentorRank(dao, characterId);
    overrides.put("Result", 0);
    overrides.put("L004MentorTopRanks", top);
    overrides.put("L004SelfMentorRank", self);
    overrides.put("RankListCount", (long) top.size());
    overrides.put("Rank", self == null ? 0L : (long) self.rank());
  }
}

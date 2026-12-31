// 【模块职责】统一分发 5 条 L004 冷门榜单路由(0x1018/0x1E48/0x385F/0x6CDA/0x73E9)至防 DoS 分页查询器。
// 【上游入口与下游输出】接收外部路由委派的 Packet 与 overrides，下发至 L004WorldBossRankQuery、L004GuildRankQuery 与 L004MentorRankQuery。
// 【线程模型与不变量】无状态静态路由，线程安全；仅处理 5 条声明的冷门榜单操作码，未命中返回 false。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增或调整路由映射后同步更新 L004_wiring.md 与 L004PaginationDosDefenseTest。
package org.jfzr.expansion.l004;

import java.util.Map;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.Packet;

public final class L004RankingRouter {
  public static final int OP_WB_INDIV_RANK = 0x1018;
  public static final int OP_MENTOR_RANK = 0x1E48;
  public static final int OP_WB_CONTRIB = 0x385F;
  public static final int OP_GUILD_BOSS_RANK = 0x6CDA;
  public static final int OP_GUILD_COMP_RANK = 0x73E9;

  public static final Set<Integer> SUPPORTED_OPCODES = Set.of(
      OP_WB_INDIV_RANK, OP_MENTOR_RANK, OP_WB_CONTRIB, OP_GUILD_BOSS_RANK, OP_GUILD_COMP_RANK);

  private L004RankingRouter() {}

  public static boolean supports(int opcode) {
    return SUPPORTED_OPCODES.contains(opcode);
  }

  public static boolean handlePacket(
      P12WaveStateDao dao, int characterId, Packet packet, Map<String, Object> overrides) {
    if (dao == null || packet == null || overrides == null) {
      return false;
    }
    int opcode = packet.opcode();
    byte[] body = packet.body();
    if (opcode == OP_WB_INDIV_RANK) {
      L004WorldBossRankQuery.fillIndividualOverrides(dao, characterId, false, body, overrides);
      return true;
    }
    if (opcode == OP_WB_CONTRIB) {
      L004WorldBossRankQuery.fillContributionOverrides(dao, body, overrides);
      return true;
    }
    if (opcode == OP_GUILD_BOSS_RANK) {
      L004GuildRankQuery.fillGuildBossOverrides(dao, characterId, body, overrides);
      return true;
    }
    if (opcode == OP_GUILD_COMP_RANK) {
      L004GuildRankQuery.fillGuildCompetitionOverrides(dao, characterId, body, overrides);
      return true;
    }
    if (opcode == OP_MENTOR_RANK) {
      L004MentorRankQuery.fillMentorRankOverrides(dao, characterId, body, overrides);
      return true;
    }
    return false;
  }
}

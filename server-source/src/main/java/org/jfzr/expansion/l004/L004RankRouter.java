// 【模块职责】统一承接 L004 全部 5 条冷门榜单路由（0x1018/0xB010、0x385F/0x8C25、0x6CDA、0x73E9、0x1E48）并分发至权威快照与归属读模型。
// 【上游入口与下游输出】由上层路由委派 Packet 与 overrides；下游分别委派 L004WorldBossSnapshotReader、L004GuildRankQueryService 与 L004MentorRankQueryService。
// 【线程模型与不变量】无状态纯只读分发器，空库零建表零异常；0x1018/0xB010 唯一返回 GetWorldBossResult(0xA1D7)，其余 4 榜均经 L004PageGuard 下推分页。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增或调整路由映射后同步更新 L004_wiring.md 并运行 L004PaginationAndIsolationTest。
package org.jfzr.expansion.l004;

import java.util.Map;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.Packet;

public final class L004RankRouter {
  public static final int OP_WB_RESULT_MD5 = L004WorldBossSnapshotReader.OP_C2S_GET_RESULT_MD5;
  public static final int OP_WB_RESULT_WIRE = L004WorldBossSnapshotReader.OP_C2S_GET_RESULT_WIRE;
  public static final int OP_WB_CONTRIB_MD5 = L004WorldBossSnapshotReader.OP_C2S_LIST_CONTRIB_MD5;
  public static final int OP_WB_CONTRIB_WIRE = L004WorldBossSnapshotReader.OP_C2S_LIST_CONTRIB_WIRE;
  public static final int OP_GUILD_BOSS_RANK = 0x6CDA;
  public static final int OP_GUILD_COMP_RANK = 0x73E9;
  public static final int OP_MENTOR_RANK = 0x1E48;

  public static final Set<Integer> SUPPORTED_OPCODES = Set.of(
      OP_WB_RESULT_MD5,
      OP_WB_RESULT_WIRE,
      OP_WB_CONTRIB_MD5,
      OP_WB_CONTRIB_WIRE,
      OP_GUILD_BOSS_RANK,
      OP_GUILD_COMP_RANK,
      OP_MENTOR_RANK);

  private L004RankRouter() {}

  public static boolean supports(int opcode) {
    return SUPPORTED_OPCODES.contains(opcode);
  }

  /** 统一包级分发入口：解析分页载荷并将权威只读结果写入 overrides。 */
  public static boolean handlePacket(
      P12WaveStateDao dao, int characterId, Packet packet, Map<String, Object> overrides) {
    if (dao == null || packet == null || overrides == null) {
      return false;
    }
    int opcode = packet.opcode();
    if (L004WorldBossSnapshotReader.supportsOpcode(opcode)) {
      return L004WorldBossSnapshotReader.handlePacket(dao, characterId, packet, overrides);
    }
    byte[] body = packet.body();
    if (opcode == OP_GUILD_BOSS_RANK) {
      L004GuildRankQueryService.fillGuildBossOverrides(dao, characterId, body, overrides);
      return true;
    }
    if (opcode == OP_GUILD_COMP_RANK) {
      L004GuildRankQueryService.fillGuildCompetitionOverrides(dao, characterId, body, overrides);
      return true;
    }
    if (opcode == OP_MENTOR_RANK) {
      L004MentorRankQueryService.fillMentorRankOverrides(dao, characterId, body, overrides);
      return true;
    }
    return false;
  }

  /** 兼容无请求体分发调用，等价于空载荷 handlePacket。 */
  public static boolean dispatch(
      P12WaveStateDao dao, int characterId, int opcode, Map<String, Object> overrides) {
    if (!supports(opcode)) {
      return false;
    }
    return handlePacket(dao, characterId, new Packet(opcode, new byte[0]), overrides);
  }
}

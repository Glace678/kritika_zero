// 【模块职责】为 L004 公会 Boss 榜(0x6CDA)、公会争霸榜(0x73E9)与师徒榜(0x1E48)提供线协议容器载荷编码工具。
// 【上游入口与下游输出】由 L004GuildRankQueryService 与 L004MentorRankQueryService 调用，输出 P12BinaryWireCodec.ContainerPayload。
// 【线程模型与不变量】无状态纯函数，线程安全；字段顺序与元素类型标签严格对齐原版 S2C 协议定义。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更条目字段布局后运行 L004PaginationAndIsolationTest 核验编解码一致性。
package org.jfzr.expansion.l004;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.expansion.l004.L004GuildRankQueryService.GuildMemberRankRow;
import org.jfzr.expansion.l004.L004GuildRankQueryService.GuildRankRow;
import org.jfzr.expansion.l004.L004MentorRankQueryService.MentorRankRow;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.RankingPersistenceService;

final class L004RankPayloadEncoder {
  private L004RankPayloadEncoder() {}

  static ContainerPayload encodeGuildBossGuilds(List<GuildRankRow> rows) {
    if (rows == null || rows.isEmpty()) {
      return ContainerPayload.arrayOf(List.of(), 0);
    }
    List<byte[]> items = new ArrayList<>(rows.size());
    for (GuildRankRow row : rows) {
      items.add(new PacketWriter()
          .u32(row.rank())
          .u32(row.guildLevel())
          .bytes(RoleListBuilder.wstr(row.guildName()))
          .bytes(RoleListBuilder.wstr(row.masterName()))
          .u64(row.totalScore())
          .u32(row.memberCount())
          .toByteArray());
    }
    return ContainerPayload.arrayOf(
        items, RankingPersistenceService.GUILD_BOSS_GUILD_RANK_ELEM_TYPE16);
  }

  static ContainerPayload encodeGuildBossMembers(List<GuildMemberRankRow> rows) {
    if (rows == null || rows.isEmpty()) {
      return ContainerPayload.arrayOf(List.of(), 0);
    }
    List<byte[]> items = new ArrayList<>(rows.size());
    for (GuildMemberRankRow row : rows) {
      items.add(new PacketWriter()
          .u32(row.rank())
          .u64(row.characterId())
          .bytes(RoleListBuilder.wstr(row.characterName()))
          .u64(row.score())
          .u32(row.stageCleared())
          .toByteArray());
    }
    return ContainerPayload.arrayOf(
        items, RankingPersistenceService.GUILD_BOSS_MEMBER_RANK_ELEM_TYPE16);
  }

  static ContainerPayload encodeGuildCompetitionInfos(
      List<GuildRankRow> rows, Map<Integer, Long> warPoints) {
    if (rows == null || rows.isEmpty()) {
      return ContainerPayload.arrayOf(List.of(), 0);
    }
    List<byte[]> items = new ArrayList<>(rows.size());
    for (GuildRankRow row : rows) {
      long warPoint = warPoints == null ? 0L : warPoints.getOrDefault(row.guildId(), 0L);
      items.add(new PacketWriter()
          .u32(row.rank())
          .u32(row.guildLevel())
          .bytes(RoleListBuilder.wstr(row.guildName()))
          .bytes(RoleListBuilder.wstr(row.masterName()))
          .u32(row.totalScore())
          .u32(warPoint)
          .toByteArray());
    }
    return ContainerPayload.arrayOf(items, RankingPersistenceService.GUILD_COMP_RANK_ELEM_TYPE16);
  }

  static ContainerPayload encodeMentorRanks(List<MentorRankRow> rows) {
    if (rows == null || rows.isEmpty()) {
      return ContainerPayload.arrayOf(List.of(), 0);
    }
    List<byte[]> items = new ArrayList<>(rows.size());
    for (MentorRankRow row : rows) {
      items.add(new PacketWriter()
          .u32(row.rank())
          .u64(row.mentorId())
          .bytes(RoleListBuilder.wstr(row.mentorName()))
          .u32(row.totalPoints())
          .u32(row.graduatedCount())
          .u32(row.activeCount())
          .toByteArray());
    }
    return ContainerPayload.arrayOf(items, RankingPersistenceService.MENTOR_RANK_ELEM_TYPE16);
  }
}

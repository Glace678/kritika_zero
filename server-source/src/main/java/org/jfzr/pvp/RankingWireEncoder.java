// 【模块职责】将 RankSystem 全量榜单与 PvP 0x6897 排行记录编码为 P12 二进制 ContainerPayload。
// 【上游入口与下游输出】RankingPersistenceService 与 PvpPacketHandler 调用，输出交 P12ValueFields 写线。
// 【线程模型与不变量】纯函数无共享状态；空列表返回空容器且不虚构任何假榜单条目。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整元素布局或 type16 后运行 RankAndPvpWireContainerRegression。
package org.jfzr.pvp;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.protocol.LoginProtocolCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.PvpMatchService.PvpRankRow;
import org.jfzr.pvp.RankingBoardQueries.MentorRankRow;
import org.jfzr.pvp.RankingBoardQueries.VipRankRow;
import org.jfzr.pvp.RankingBoardQueries.WorldBossGuildRow;
import org.jfzr.pvp.RankingBoardQueries.WorldBossIndivRow;
import org.jfzr.pvp.RankingPersistenceService.DpsRankEntry;
import org.jfzr.pvp.RankingPersistenceService.GuildRankEntry;

public final class RankingWireEncoder {
  public static final int DPS_RANK_TYPE16 = 26202;
  public static final int DPS_STAGE_RANK_TYPE16 = 21824;
  public static final int VIP_RANK_TYPE16 = 18207;
  public static final int GUILD_COMP_RANK_TYPE16 = 5252;
  public static final int WB_RANK_TYPE16 = 50329;
  public static final int MENTOR_RANK_TYPE16 = 24442;
  public static final int CHAOS_RANK_TYPE16 = 34561;
  public static final int PVP_RANK_TYPE16 = 34092;
  public static final int PVP_RECORD_VALUE_TYPE16 = 34545;

  public static final int CREATED_DATE_TAG16 = 58343;
  public static final int DPS_UPDATED_DATE_TAG16 = 64177;
  public static final int PVP_RANKED_RECORD_KEY = 1;

  private RankingWireEncoder() {}

  public static long appleMicrosNow() {
    return LoginProtocolCodec.appleMicroseconds(LocalDateTime.now());
  }

  static ContainerPayload encodeDpsRanks(
      List<DpsRankEntry> entries, int dateTag16, long dateTicks) {
    List<byte[]> items = new ArrayList<>(entries.size());
    for (DpsRankEntry entry : entries) {
      items.add(encodeDpsRankEntry(entry, dateTag16, dateTicks));
    }
    return ContainerPayload.arrayOf(items, DPS_RANK_TYPE16);
  }

  private static byte[] encodeDpsRankEntry(DpsRankEntry entry, int dateTag16, long dateTicks) {
    return new PacketWriter()
        .u32(entry.rank())
        .u64(entry.characterId())
        .bytes(RoleListBuilder.wstr(safe(entry.playerName())))
        .u32(entry.level())
        .u32(entry.classType())
        .u64(entry.dps())
        .bytes(RoleListBuilder.wstr(safe(entry.guildName())))
        .u16(dateTag16)
        .u16(P12BinaryWireCodec.DATETIME_TYPE_TAG)
        .u64(dateTicks)
        .u8(entry.overcome() ? 1 : 0)
        .toByteArray();
  }

  static ContainerPayload encodeDpsStageRanks(List<DpsRankEntry> entries) {
    List<byte[]> items = new ArrayList<>(entries.size());
    for (DpsRankEntry entry : entries) {
      items.add(new PacketWriter()
          .u32(entry.rank())
          .u64(entry.characterId())
          .bytes(RoleListBuilder.wstr(safe(entry.playerName())))
          .u32(entry.level())
          .bytes(RoleListBuilder.wstr(safe(entry.stageGroupId())))
          .u32(entry.classType())
          .u64(entry.dps())
          .u8(entry.overcome() ? 1 : 0)
          .toByteArray());
    }
    return ContainerPayload.arrayOf(items, DPS_STAGE_RANK_TYPE16);
  }

  static ContainerPayload encodeGuildCompRanks(List<GuildRankEntry> entries) {
    List<byte[]> items = new ArrayList<>(entries.size());
    for (GuildRankEntry entry : entries) {
      long score = Math.max(0L, entry.totalScore());
      items.add(new PacketWriter()
          .u32(entry.rank())
          .u32(entry.guildLevel())
          .bytes(RoleListBuilder.wstr(safe(entry.guildName())))
          .bytes(RoleListBuilder.wstr(safe(entry.masterName())))
          .u32(score)
          .u32(score)
          .toByteArray());
    }
    return ContainerPayload.arrayOf(items, GUILD_COMP_RANK_TYPE16);
  }

  static ContainerPayload encodeVipRanks(List<VipRankRow> entries) {
    List<byte[]> items = new ArrayList<>(entries.size());
    for (VipRankRow entry : entries) {
      items.add(new PacketWriter()
          .u32(entry.rank())
          .bytes(RoleListBuilder.wstr(safe(entry.playerName())))
          .u32(Math.max(0L, entry.useCashAmount()))
          .toByteArray());
    }
    return ContainerPayload.arrayOf(items, VIP_RANK_TYPE16);
  }

  static ContainerPayload encodeWorldBossIndivRanks(List<WorldBossIndivRow> entries) {
    List<byte[]> items = new ArrayList<>(entries.size());
    for (WorldBossIndivRow entry : entries) {
      items.add(new PacketWriter()
          .u32(entry.rank())
          .u64(entry.characterId())
          .bytes(RoleListBuilder.wstr(safe(entry.playerName())))
          .u32(entry.classType())
          .u64(Math.max(0L, entry.damage()))
          .toByteArray());
    }
    return ContainerPayload.arrayOf(items, WB_RANK_TYPE16);
  }

  static ContainerPayload encodeWorldBossGuildRanks(List<WorldBossGuildRow> entries) {
    List<byte[]> items = new ArrayList<>(entries.size());
    for (WorldBossGuildRow entry : entries) {
      items.add(new PacketWriter()
          .u32(entry.rank())
          .u64(entry.guildId())
          .bytes(RoleListBuilder.wstr(safe(entry.guildName())))
          .u64(Math.max(0L, entry.damage()))
          .toByteArray());
    }
    return ContainerPayload.arrayOf(items, WB_RANK_TYPE16);
  }

  static ContainerPayload encodeMentorRanks(List<MentorRankRow> entries) {
    List<byte[]> items = new ArrayList<>(entries.size());
    for (MentorRankRow entry : entries) {
      items.add(new PacketWriter()
          .u32(entry.rank())
          .u64(entry.characterId())
          .bytes(RoleListBuilder.wstr(safe(entry.playerName())))
          .u32(Math.max(0L, entry.points()))
          .toByteArray());
    }
    return ContainerPayload.arrayOf(items, MENTOR_RANK_TYPE16);
  }

  static ContainerPayload encodeChaosRanks(List<DpsRankEntry> entries) {
    List<byte[]> items = new ArrayList<>(entries.size());
    for (DpsRankEntry entry : entries) {
      items.add(new PacketWriter()
          .u32(entry.rank())
          .u64(entry.characterId())
          .bytes(RoleListBuilder.wstr(safe(entry.playerName())))
          .u32(entry.level())
          .u32(entry.classType())
          .u64(entry.dps())
          .u64(Math.max(0L, entry.clearTimeMs()))
          .u8(entry.overcome() ? 1 : 0)
          .toByteArray());
    }
    return ContainerPayload.arrayOf(items, CHAOS_RANK_TYPE16);
  }

  static ContainerPayload encodePvpRanks(List<PvpRankRow> entries) {
    List<byte[]> items = new ArrayList<>(entries.size());
    for (PvpRankRow entry : entries) {
      items.add(new PacketWriter()
          .u32(entry.rank())
          .u64(entry.characterId())
          .bytes(RoleListBuilder.wstr(safe(entry.playerName())))
          .u32(Math.max(0, entry.rating()))
          .u32(Math.max(0, entry.gradeNumber()))
          .u32(Math.max(0, entry.wins()))
          .u32(Math.max(0, entry.losses()))
          .u32(Math.max(0, entry.draws()))
          .u32(Math.max(0, entry.streak()))
          .toByteArray());
    }
    return ContainerPayload.arrayOf(items, PVP_RANK_TYPE16);
  }

  static ContainerPayload encodePvpRecordInfos(PvpRankRow selfRow) {
    byte[] key = new PacketWriter().u32(PVP_RANKED_RECORD_KEY).toByteArray();
    byte[] value = new PacketWriter()
        .u32(Math.max(0, selfRow.wins()))
        .u32(Math.max(0, selfRow.losses()))
        .toByteArray();
    return ContainerPayload.mapOf(List.of(Map.entry(key, value)), 0, PVP_RECORD_VALUE_TYPE16);
  }

  private static String safe(String text) {
    return text == null ? "" : text;
  }
}

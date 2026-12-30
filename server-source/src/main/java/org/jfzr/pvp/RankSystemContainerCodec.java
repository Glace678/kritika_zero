// 【模块职责】按 p12_wire_schemas.tsv 为全部 10 类 RankSystem 数组字段提供统一 ContainerPayload 线编码。
// 【上游入口与下游输出】RankingPersistenceService 传入实库榜单条目；输出经 P12ValueFields 写入原版二进制帧。
// 【线程模型与不变量】无状态纯函数；空列表不伪造占位元素，未验证 elemType16 的子榜保持原版空数组契约。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更元素字段顺序或 type16 后运行 StageRankingHardeningRegression。
package org.jfzr.pvp;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.RankingPersistenceService.DpsRankEntry;
import org.jfzr.pvp.RankingPersistenceService.GuildRankEntry;
import org.jfzr.pvp.RankingPersistenceService.VipRankEntry;

final class RankSystemContainerCodec {
  // Verified from p12_wire_schemas.tsv:L260-L281 struct_hdr type16 & OpcodeHash.hash16
  static final int DPS_RANK_ELEM_TYPE16 = 26202; // Apple::DpsRank
  static final int DPS_STAGE_RANK_ELEM_TYPE16 = 21824; // Apple::DpsStageRank
  static final int GUILD_COMP_RANK_ELEM_TYPE16 = 5252; // Apple::GuildCompetitionRankInfo
  static final int VIP_RANK_ELEM_TYPE16 = 18207; // Apple::VipRankInfo

  static final int CREATED_DATE_TIME_TAG16 = 58343;
  static final int DPS_UPDATED_DATE_TIME_TAG16 = 64177;
  static final int REQUEST_TIME_TAG16 = 46207;
  private static final int DATETIME_TYPE_TAG = P12BinaryWireCodec.DATETIME_TYPE_TAG;
  private static final long MAX_U32 = 0xFFFF_FFFFL;

  // All 10 RankSystem array field names from p12_wire_schemas.tsv:L260-L281
  static final String FIELD_RANK_LIST = "RankList";
  static final String FIELD_RANKS = "Ranks";
  static final String FIELD_INFOS = "Infos";
  static final String FIELD_GUILD_RANKS = "GuildRanks";
  static final String FIELD_MEMBER_RANKS = "MemberRanks";
  static final String FIELD_TOP100_RANK = "Top100Rank";
  static final String FIELD_RANK = "Rank";
  static final String FIELD_TOP_RANKS = "TopRanks";
  static final String FIELD_PLAYER_RANK = "PlayerRank";
  static final String FIELD_GUILD_RANK = "GuildRank";

  private static final ContainerPayload EMPTY_ARRAY = ContainerPayload.arrayOf(List.of(), 0);

  private RankSystemContainerCodec() {}

  static ContainerPayload encodeDpsRanks(List<DpsRankEntry> entries, boolean kirenosVariant) {
    if (entries == null || entries.isEmpty()) {
      return EMPTY_ARRAY;
    }
    int dateTag = kirenosVariant ? DPS_UPDATED_DATE_TIME_TAG16 : CREATED_DATE_TIME_TAG16;
    List<byte[]> items = new ArrayList<>(entries.size());
    for (DpsRankEntry entry : entries) {
      items.add(encodeDpsRankItem(entry, dateTag));
    }
    return ContainerPayload.arrayOf(items, DPS_RANK_ELEM_TYPE16);
  }

  static ContainerPayload encodeDpsStageRanks(List<DpsRankEntry> entries) {
    if (entries == null || entries.isEmpty()) {
      return EMPTY_ARRAY;
    }
    List<byte[]> items = new ArrayList<>(entries.size());
    for (DpsRankEntry entry : entries) {
      items.add(encodeDpsStageRankItem(entry));
    }
    return ContainerPayload.arrayOf(items, DPS_STAGE_RANK_ELEM_TYPE16);
  }

  static ContainerPayload encodeGuildCompetitionRanks(List<GuildRankEntry> entries) {
    if (entries == null || entries.isEmpty()) {
      return EMPTY_ARRAY;
    }
    List<byte[]> items = new ArrayList<>(entries.size());
    for (GuildRankEntry entry : entries) {
      items.add(encodeGuildCompetitionItem(entry));
    }
    return ContainerPayload.arrayOf(items, GUILD_COMP_RANK_ELEM_TYPE16);
  }

  static ContainerPayload encodeVipRanks(List<VipRankEntry> entries) {
    if (entries == null || entries.isEmpty()) {
      return EMPTY_ARRAY;
    }
    List<byte[]> items = new ArrayList<>(entries.size());
    for (VipRankEntry entry : entries) {
      items.add(encodeVipRankItem(entry));
    }
    return ContainerPayload.arrayOf(items, VIP_RANK_ELEM_TYPE16);
  }

  static void putDpsArray(
      int opcode, List<DpsRankEntry> entries, Map<String, Object> overrides) {
    switch (opcode) {
      case RankingPersistenceService.OP_TOP100_DPS,
          RankingPersistenceService.OP_MY_DPS ->
          putArray(overrides, FIELD_RANK_LIST, encodeDpsRanks(entries, false));
      case RankingPersistenceService.OP_KIRENOS_TOP100,
          RankingPersistenceService.OP_KIRENOS_MY ->
          putArray(overrides, FIELD_RANK_LIST, encodeDpsRanks(entries, true));
      case RankingPersistenceService.OP_TOP100_DPS_STAGE,
          RankingPersistenceService.OP_MY_DPS_STAGE ->
          putArray(overrides, FIELD_RANK_LIST, encodeDpsStageRanks(entries));
      case RankingPersistenceService.OP_PAST_DPS ->
          putArray(overrides, FIELD_RANKS, encodeDpsRanks(entries, false));
      case RankingPersistenceService.OP_KIRENOS_PAST ->
          putArray(overrides, FIELD_RANKS, encodeDpsRanks(entries, true));
      default -> {
        // Non-array DPS routes (e.g. OP_WEEKLY_DPS_NAMES) leave overrides untouched.
      }
    }
  }

  static int putGuildArray(
      int opcode, List<GuildRankEntry> entries, Map<String, Object> overrides) {
    if (opcode == RankingPersistenceService.OP_GUILD_COMP_RANK) {
      ContainerPayload payload = encodeGuildCompetitionRanks(entries);
      putArray(overrides, FIELD_INFOS, payload);
      return payload.arrayItems().size();
    }
    if (opcode == RankingPersistenceService.OP_GUILD_BOSS_RANK) {
      // GuildBossRankListResult element elemType16 is not exported in p12_wire_schemas.tsv;
      // preserve empty array contract rather than guessing unverified element tags.
      putArray(overrides, FIELD_GUILD_RANKS, EMPTY_ARRAY);
      putArray(overrides, FIELD_MEMBER_RANKS, EMPTY_ARRAY);
    }
    return 0;
  }

  static void putVipArray(List<VipRankEntry> entries, Map<String, Object> overrides) {
    putArray(overrides, FIELD_TOP_RANKS, encodeVipRanks(entries));
  }

  static void putEmptyArraysForOpcode(int opcode, Map<String, Object> overrides) {
    // Routes whose array element elemType16 is not present in p12_wire_schemas.tsv stay empty.
    switch (opcode) {
      case RankingPersistenceService.OP_WB_INDIV_RANK,
          RankingPersistenceService.OP_WB_GUILD_RANK,
          RankingPersistenceService.OP_WB_INDIV_MY,
          RankingPersistenceService.OP_CHAOS_TOP100 ->
          putArray(overrides, FIELD_RANKS, EMPTY_ARRAY);
      case RankingPersistenceService.OP_MENTOR_TOP100 ->
          putArray(overrides, FIELD_TOP100_RANK, EMPTY_ARRAY);
      case RankingPersistenceService.OP_MENTOR_MY,
          RankingPersistenceService.OP_CHAOS_MY ->
          putArray(overrides, FIELD_RANK, EMPTY_ARRAY);
      case RankingPersistenceService.OP_WB_CONTRIB -> {
        putArray(overrides, FIELD_PLAYER_RANK, EMPTY_ARRAY);
        putArray(overrides, FIELD_GUILD_RANK, EMPTY_ARRAY);
      }
      default -> {
        // Non-array routes require no array override.
      }
    }
  }

  private static void putArray(
      Map<String, Object> overrides, String fieldName, ContainerPayload payload) {
    if (payload != null && !payload.arrayItems().isEmpty()) {
      overrides.put(fieldName, payload);
      return;
    }
    overrides.put(fieldName, EMPTY_ARRAY);
  }

  private static byte[] encodeDpsRankItem(DpsRankEntry entry, int dateTag) {
    return new PacketWriter()
        .u32(clampU32(entry.rank()))
        .u64(entry.characterId())
        .bytes(RoleListBuilder.wstr(safeText(entry.playerName())))
        .u32(clampU32(entry.level()))
        .u32(entry.classType())
        .u64(entry.dps())
        .bytes(RoleListBuilder.wstr(safeText(entry.guildName())))
        .u16(dateTag)
        .u16(DATETIME_TYPE_TAG)
        .u64(0L)
        .u8(entry.overcome() ? 1 : 0)
        .toByteArray();
  }

  private static byte[] encodeDpsStageRankItem(DpsRankEntry entry) {
    return new PacketWriter()
        .u32(clampU32(entry.rank()))
        .u64(entry.characterId())
        .bytes(RoleListBuilder.wstr(safeText(entry.playerName())))
        .u32(clampU32(entry.level()))
        .bytes(RoleListBuilder.wstr(safeText(entry.stageGroupId())))
        .u32(entry.classType())
        .u64(entry.dps())
        .u8(entry.overcome() ? 1 : 0)
        .toByteArray();
  }

  private static byte[] encodeGuildCompetitionItem(GuildRankEntry entry) {
    long scoreU32 = clampU32(entry.totalScore());
    return new PacketWriter()
        .u32(clampU32(entry.rank()))
        .u32(clampU32(entry.guildLevel()))
        .bytes(RoleListBuilder.wstr(safeText(entry.guildName())))
        .bytes(RoleListBuilder.wstr(safeText(entry.masterName())))
        .u32(scoreU32)
        .u32(scoreU32)
        .toByteArray();
  }

  private static byte[] encodeVipRankItem(VipRankEntry entry) {
    return new PacketWriter()
        .u32(clampU32(entry.rank()))
        .bytes(RoleListBuilder.wstr(safeText(entry.playerName())))
        .u32(clampU32(entry.useCashAmount()))
        .u16(REQUEST_TIME_TAG16)
        .u16(DATETIME_TYPE_TAG)
        .u64(entry.requestTime())
        .toByteArray();
  }

  private static long clampU32(long value) {
    if (value <= 0L) {
      return 0L;
    }
    return Math.min(value, MAX_U32);
  }

  private static String safeText(String text) {
    return text == null ? "" : text;
  }
}

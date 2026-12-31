/* 【模块职责】实现 L004 6 条冷门 RankSystem S2C 响应的逐字节编码与解码逻辑。
 * 【上游入口与下游输出】L004WireCodec_PR984 委派至此；字段顺序与标签严格对齐 p12_wire_schemas.tsv 与 RankingPersistenceService。
 * 【线程模型与不变量】纯无状态编解码；所有数组/结构体标签与元素类型均按原版常量校验，不修改任何全局状态。
 * 【安全修改指南（供人类与轻量 AI 阅读）】严禁擅自调整字段顺序或字节序；修改后运行 L004ProtocolWireTest 校验双向逐字节一致。
 */

package org.jfzr.expansion.l004;

import java.util.ArrayList;
import java.util.List;
import org.jfzr.expansion.l004.L004ProtocolModels.GuildBossGuildRankItem;
import org.jfzr.expansion.l004.L004ProtocolModels.GuildBossMemberRankItem;
import org.jfzr.expansion.l004.L004ProtocolModels.GuildBossRankListRes;
import org.jfzr.expansion.l004.L004ProtocolModels.GuildCompetitionRankItem;
import org.jfzr.expansion.l004.L004ProtocolModels.GuildCompetitionRankListRes;
import org.jfzr.expansion.l004.L004ProtocolModels.MentorRankItem;
import org.jfzr.expansion.l004.L004ProtocolModels.MentorRankListRes;
import org.jfzr.expansion.l004.L004ProtocolModels.ReceiveKirenosRewardRes;
import org.jfzr.expansion.l004.L004ProtocolModels.WorldBossContributionRes;
import org.jfzr.expansion.l004.L004ProtocolModels.WorldBossGuildRankItem;
import org.jfzr.expansion.l004.L004ProtocolModels.WorldBossIndivRankItem;
import org.jfzr.expansion.l004.L004ProtocolModels.WorldBossResultRes;
import org.jfzr.expansion.l004.L004WirePrimitives.WireFormatException;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.RankingPersistenceService;

final class L004RankS2cCodec {
  private static final int TAG_FINISH_DATA = 51999;
  private static final int TYPE_FINISH_DATA = 1221;
  private static final int TAG_PLAYER = 22370;
  private static final int TYPE_PLAYER = 41688;
  private static final int TAG_UPDATE_TIME = 61304;
  private static final int TAG_INDIVIDUAL = 10074;
  private static final int TAG_GUILD = 60245;
  private static final int TYPE_RANK_STAT = 50329;

  private static final int TAG_MENTOR_RANK = 10381;
  private static final int TAG_WB_PLAYER_RANK = 36591;
  private static final int TAG_WB_GUILD_RANK = 41314;
  private static final int TAG_GUILD_BOSS_GUILDS = 2804;
  private static final int TAG_GUILD_BOSS_MEMBERS = 19182;
  private static final int TAG_GUILD_COMP_INFOS = 57575;
  private static final int TAG_MY_RANK = 31738;

  private L004RankS2cCodec() {}

  static byte[] encodeKirenosReward(ReceiveKirenosRewardRes res) {
    return new PacketWriter().u32(res.result()).toByteArray();
  }

  static ReceiveKirenosRewardRes decodeKirenosReward(byte[] body) throws WireFormatException {
    PacketReader reader = new PacketReader(body);
    int result = L004WirePrimitives.readI32(reader, "Result");
    L004WirePrimitives.requireConsumed(reader, "ReceiveKirenosRewardRes");
    return new ReceiveKirenosRewardRes(result);
  }

  static byte[] encodeWorldBossResult(WorldBossResultRes res) {
    PacketWriter writer = new PacketWriter();
    L004WirePrimitives.writeStructHeader(writer, TAG_FINISH_DATA, TYPE_FINISH_DATA);
    writer.u32(res.index()).u32(res.level()).u32(res.hpPercent());
    L004WirePrimitives.writeStructHeader(writer, TAG_PLAYER, TYPE_PLAYER);
    L004WirePrimitives.writeWstr(writer, res.playerName());
    writer.u32(res.classType()).u8(res.isOvercome() ? 1 : 0);
    L004WirePrimitives.writeDateTime(writer, TAG_UPDATE_TIME, res.updateTimeTicks());
    L004WirePrimitives.writeStructHeader(writer, TAG_INDIVIDUAL, TYPE_RANK_STAT);
    writer.u32(res.individualRank()).u32(res.individualTotalRank()).u64(res.individualContribute());
    L004WirePrimitives.writeStructHeader(writer, TAG_GUILD, TYPE_RANK_STAT);
    writer.u32(res.guildRank()).u32(res.guildTotalRank()).u64(res.guildContribute());
    return writer.toByteArray();
  }

  static WorldBossResultRes decodeWorldBossResult(byte[] body) throws WireFormatException {
    PacketReader reader = new PacketReader(body);
    L004WirePrimitives.readStructHeader(reader, TAG_FINISH_DATA, TYPE_FINISH_DATA, "FinishData");
    long index = L004WirePrimitives.readU32(reader, "Index");
    long level = L004WirePrimitives.readU32(reader, "Level");
    long hpPercent = L004WirePrimitives.readU32(reader, "HpPercent");
    L004WirePrimitives.readStructHeader(reader, TAG_PLAYER, TYPE_PLAYER, "Player");
    String playerName = L004WirePrimitives.readWstr(reader, "PlayerName");
    int classType = L004WirePrimitives.readI32(reader, "ClassType");
    boolean overcome = L004WirePrimitives.readBool(reader, "IsOvercome");
    long updateTicks = L004WirePrimitives.readDateTime(reader, TAG_UPDATE_TIME, "UpdateTime");
    L004WirePrimitives.readStructHeader(reader, TAG_INDIVIDUAL, TYPE_RANK_STAT, "Individual");
    long indivRank = L004WirePrimitives.readU32(reader, "Individual.Rank");
    long indivTotal = L004WirePrimitives.readU32(reader, "Individual.TotalRank");
    long indivContrib = L004WirePrimitives.readU64(reader, "Individual.Contribute");
    L004WirePrimitives.readStructHeader(reader, TAG_GUILD, TYPE_RANK_STAT, "Guild");
    long guildRank = L004WirePrimitives.readU32(reader, "Guild.Rank");
    long guildTotal = L004WirePrimitives.readU32(reader, "Guild.TotalRank");
    long guildContrib = L004WirePrimitives.readU64(reader, "Guild.Contribute");
    L004WirePrimitives.requireConsumed(reader, "WorldBossResultRes");
    return new WorldBossResultRes(
        index, level, hpPercent, playerName, classType, overcome, updateTicks,
        indivRank, indivTotal, indivContrib, guildRank, guildTotal, guildContrib);
  }

  static byte[] encodeMentorRankList(MentorRankListRes res) {
    PacketWriter writer = new PacketWriter();
    writer.u32(res.result());
    List<MentorRankItem> items = res.ranks();
    L004WirePrimitives.writeArrayHeader(writer, TAG_MENTOR_RANK, items.size());
    for (int i = 0; i < items.size(); i++) {
      MentorRankItem item = items.get(i);
      L004WirePrimitives.writeItemHeader(writer, i, RankingPersistenceService.MENTOR_RANK_ELEM_TYPE16);
      writer.u32(item.rank()).u64(item.mentorId());
      L004WirePrimitives.writeWstr(writer, item.mentorName());
      writer.u32(item.totalMilestonePoints()).u32(item.graduatedCount()).u32(item.activeApprenticeCount());
    }
    return writer.toByteArray();
  }

  static MentorRankListRes decodeMentorRankList(byte[] body) throws WireFormatException {
    PacketReader reader = new PacketReader(body);
    int result = L004WirePrimitives.readI32(reader, "Result");
    int count = L004WirePrimitives.readArrayHeader(reader, TAG_MENTOR_RANK, "Rank");
    List<MentorRankItem> items = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      L004WirePrimitives.readItemHeader(reader, i, RankingPersistenceService.MENTOR_RANK_ELEM_TYPE16, "Rank");
      long rank = L004WirePrimitives.readU32(reader, "Rank.rank");
      long mentorId = L004WirePrimitives.readU64(reader, "Rank.mentorId");
      String name = L004WirePrimitives.readWstr(reader, "Rank.mentorName");
      long points = L004WirePrimitives.readU32(reader, "Rank.points");
      long graduated = L004WirePrimitives.readU32(reader, "Rank.graduated");
      long active = L004WirePrimitives.readU32(reader, "Rank.active");
      items.add(new MentorRankItem(rank, mentorId, name, points, graduated, active));
    }
    L004WirePrimitives.requireConsumed(reader, "MentorRankListRes");
    return new MentorRankListRes(result, items);
  }

  static byte[] encodeWorldBossContribution(WorldBossContributionRes res) {
    PacketWriter writer = new PacketWriter();
    writer.u32(res.type());
    writeWbPlayerRanks(writer, res.playerRanks());
    writeWbGuildRanks(writer, res.guildRanks());
    return writer.toByteArray();
  }

  static WorldBossContributionRes decodeWorldBossContribution(byte[] body) throws WireFormatException {
    PacketReader reader = new PacketReader(body);
    int type = L004WirePrimitives.readI32(reader, "Type");
    List<WorldBossIndivRankItem> players = readWbPlayerRanks(reader);
    List<WorldBossGuildRankItem> guilds = readWbGuildRanks(reader);
    L004WirePrimitives.requireConsumed(reader, "WorldBossContributionRes");
    return new WorldBossContributionRes(type, players, guilds);
  }

  static byte[] encodeGuildBossRankList(GuildBossRankListRes res) {
    PacketWriter writer = new PacketWriter();
    writer.u32(res.result());
    writeGuildBossGuilds(writer, res.guildRanks());
    writeGuildBossMembers(writer, res.memberRanks());
    return writer.toByteArray();
  }

  static GuildBossRankListRes decodeGuildBossRankList(byte[] body) throws WireFormatException {
    PacketReader reader = new PacketReader(body);
    int result = L004WirePrimitives.readI32(reader, "Result");
    List<GuildBossGuildRankItem> guilds = readGuildBossGuilds(reader);
    List<GuildBossMemberRankItem> members = readGuildBossMembers(reader);
    L004WirePrimitives.requireConsumed(reader, "GuildBossRankListRes");
    return new GuildBossRankListRes(result, guilds, members);
  }

  static byte[] encodeGuildCompetitionRankList(GuildCompetitionRankListRes res) {
    PacketWriter writer = new PacketWriter();
    writer.u32(res.result());
    writeGuildCompInfos(writer, res.infos());
    writer.u32(res.rankListCount());
    L004WirePrimitives.writeStructHeader(
        writer, TAG_MY_RANK, RankingPersistenceService.GUILD_COMP_RANK_ELEM_TYPE16);
    writer.u32(res.myRank()).u32(res.myGuildLevel());
    L004WirePrimitives.writeWstr(writer, res.myGuildName());
    L004WirePrimitives.writeWstr(writer, res.myGuildMasterName());
    writer.u32(res.myRatingPoint()).u32(res.myWarPoint());
    return writer.toByteArray();
  }

  static GuildCompetitionRankListRes decodeGuildCompetitionRankList(byte[] body)
      throws WireFormatException {
    PacketReader reader = new PacketReader(body);
    int result = L004WirePrimitives.readI32(reader, "Result");
    List<GuildCompetitionRankItem> infos = readGuildCompInfos(reader);
    long rankListCount = L004WirePrimitives.readU32(reader, "RankListCount");
    L004WirePrimitives.readStructHeader(
        reader, TAG_MY_RANK, RankingPersistenceService.GUILD_COMP_RANK_ELEM_TYPE16, "MyRank");
    long myRank = L004WirePrimitives.readU32(reader, "MyRank.Rank");
    long myGuildLevel = L004WirePrimitives.readU32(reader, "MyRank.GuildLevel");
    String myGuildName = L004WirePrimitives.readWstr(reader, "MyRank.GuildName");
    String myMasterName = L004WirePrimitives.readWstr(reader, "MyRank.GuildMasterName");
    long myRating = L004WirePrimitives.readU32(reader, "MyRank.RatingPoint");
    long myWar = L004WirePrimitives.readU32(reader, "MyRank.WarPoint");
    L004WirePrimitives.requireConsumed(reader, "GuildCompetitionRankListRes");
    return new GuildCompetitionRankListRes(
        result, infos, rankListCount, myRank, myGuildLevel, myGuildName, myMasterName, myRating, myWar);
  }

  private static void writeWbPlayerRanks(PacketWriter writer, List<WorldBossIndivRankItem> items) {
    L004WirePrimitives.writeArrayHeader(writer, TAG_WB_PLAYER_RANK, items.size());
    for (int i = 0; i < items.size(); i++) {
      WorldBossIndivRankItem item = items.get(i);
      L004WirePrimitives.writeItemHeader(writer, i, RankingPersistenceService.WB_INDIV_RANK_ELEM_TYPE16);
      writer.u32(item.rank()).u64(item.characterId());
      L004WirePrimitives.writeWstr(writer, item.playerName());
      writer.u32(item.classType()).u64(item.totalDamage()).u64(item.guildId());
    }
  }

  private static List<WorldBossIndivRankItem> readWbPlayerRanks(PacketReader reader)
      throws WireFormatException {
    int count = L004WirePrimitives.readArrayHeader(reader, TAG_WB_PLAYER_RANK, "PlayerRank");
    List<WorldBossIndivRankItem> out = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      L004WirePrimitives.readItemHeader(
          reader, i, RankingPersistenceService.WB_INDIV_RANK_ELEM_TYPE16, "PlayerRank");
      out.add(new WorldBossIndivRankItem(
          L004WirePrimitives.readU32(reader, "PlayerRank.rank"),
          L004WirePrimitives.readU64(reader, "PlayerRank.charId"),
          L004WirePrimitives.readWstr(reader, "PlayerRank.name"),
          L004WirePrimitives.readU32(reader, "PlayerRank.classType"),
          L004WirePrimitives.readU64(reader, "PlayerRank.damage"),
          L004WirePrimitives.readU64(reader, "PlayerRank.guildId")));
    }
    return out;
  }

  private static void writeWbGuildRanks(PacketWriter writer, List<WorldBossGuildRankItem> items) {
    L004WirePrimitives.writeArrayHeader(writer, TAG_WB_GUILD_RANK, items.size());
    for (int i = 0; i < items.size(); i++) {
      WorldBossGuildRankItem item = items.get(i);
      L004WirePrimitives.writeItemHeader(writer, i, RankingPersistenceService.WB_GUILD_RANK_ELEM_TYPE16);
      writer.u32(item.rank()).u64(item.guildId());
      L004WirePrimitives.writeWstr(writer, item.guildName());
      writer.u32(item.guildLevel()).u64(item.totalDamage()).u32(item.memberCount());
    }
  }

  private static List<WorldBossGuildRankItem> readWbGuildRanks(PacketReader reader)
      throws WireFormatException {
    int count = L004WirePrimitives.readArrayHeader(reader, TAG_WB_GUILD_RANK, "GuildRank");
    List<WorldBossGuildRankItem> out = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      L004WirePrimitives.readItemHeader(
          reader, i, RankingPersistenceService.WB_GUILD_RANK_ELEM_TYPE16, "GuildRank");
      out.add(new WorldBossGuildRankItem(
          L004WirePrimitives.readU32(reader, "GuildRank.rank"),
          L004WirePrimitives.readU64(reader, "GuildRank.guildId"),
          L004WirePrimitives.readWstr(reader, "GuildRank.name"),
          L004WirePrimitives.readU32(reader, "GuildRank.level"),
          L004WirePrimitives.readU64(reader, "GuildRank.damage"),
          L004WirePrimitives.readU32(reader, "GuildRank.members")));
    }
    return out;
  }

  private static void writeGuildBossGuilds(PacketWriter writer, List<GuildBossGuildRankItem> items) {
    L004WirePrimitives.writeArrayHeader(writer, TAG_GUILD_BOSS_GUILDS, items.size());
    for (int i = 0; i < items.size(); i++) {
      GuildBossGuildRankItem item = items.get(i);
      L004WirePrimitives.writeItemHeader(
          writer, i, RankingPersistenceService.GUILD_BOSS_GUILD_RANK_ELEM_TYPE16);
      writer.u32(item.rank()).u32(item.guildLevel());
      L004WirePrimitives.writeWstr(writer, item.guildName());
      L004WirePrimitives.writeWstr(writer, item.masterName());
      writer.u64(item.totalScore()).u32(item.memberCount());
    }
  }

  private static List<GuildBossGuildRankItem> readGuildBossGuilds(PacketReader reader)
      throws WireFormatException {
    int count = L004WirePrimitives.readArrayHeader(reader, TAG_GUILD_BOSS_GUILDS, "GuildRanks");
    List<GuildBossGuildRankItem> out = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      L004WirePrimitives.readItemHeader(
          reader, i, RankingPersistenceService.GUILD_BOSS_GUILD_RANK_ELEM_TYPE16, "GuildRanks");
      out.add(new GuildBossGuildRankItem(
          L004WirePrimitives.readU32(reader, "GuildRanks.rank"),
          L004WirePrimitives.readU32(reader, "GuildRanks.level"),
          L004WirePrimitives.readWstr(reader, "GuildRanks.guildName"),
          L004WirePrimitives.readWstr(reader, "GuildRanks.masterName"),
          L004WirePrimitives.readU64(reader, "GuildRanks.totalScore"),
          L004WirePrimitives.readU32(reader, "GuildRanks.memberCount")));
    }
    return out;
  }

  private static void writeGuildBossMembers(
      PacketWriter writer, List<GuildBossMemberRankItem> items) {
    L004WirePrimitives.writeArrayHeader(writer, TAG_GUILD_BOSS_MEMBERS, items.size());
    for (int i = 0; i < items.size(); i++) {
      GuildBossMemberRankItem item = items.get(i);
      L004WirePrimitives.writeItemHeader(
          writer, i, RankingPersistenceService.GUILD_BOSS_MEMBER_RANK_ELEM_TYPE16);
      writer.u32(item.rank()).u64(item.characterId());
      L004WirePrimitives.writeWstr(writer, item.playerName());
      writer.u64(item.score()).u32(item.stageCleared());
    }
  }

  private static List<GuildBossMemberRankItem> readGuildBossMembers(PacketReader reader)
      throws WireFormatException {
    int count = L004WirePrimitives.readArrayHeader(reader, TAG_GUILD_BOSS_MEMBERS, "MemberRanks");
    List<GuildBossMemberRankItem> out = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      L004WirePrimitives.readItemHeader(
          reader, i, RankingPersistenceService.GUILD_BOSS_MEMBER_RANK_ELEM_TYPE16, "MemberRanks");
      out.add(new GuildBossMemberRankItem(
          L004WirePrimitives.readU32(reader, "MemberRanks.rank"),
          L004WirePrimitives.readU64(reader, "MemberRanks.charId"),
          L004WirePrimitives.readWstr(reader, "MemberRanks.playerName"),
          L004WirePrimitives.readU64(reader, "MemberRanks.score"),
          L004WirePrimitives.readU32(reader, "MemberRanks.stageCleared")));
    }
    return out;
  }

  private static void writeGuildCompInfos(
      PacketWriter writer, List<GuildCompetitionRankItem> items) {
    L004WirePrimitives.writeArrayHeader(writer, TAG_GUILD_COMP_INFOS, items.size());
    for (int i = 0; i < items.size(); i++) {
      GuildCompetitionRankItem item = items.get(i);
      L004WirePrimitives.writeItemHeader(
          writer, i, RankingPersistenceService.GUILD_COMP_RANK_ELEM_TYPE16);
      writer.u32(item.rank()).u32(item.guildLevel());
      L004WirePrimitives.writeWstr(writer, item.guildName());
      L004WirePrimitives.writeWstr(writer, item.masterName());
      writer.u32(item.ratingPoint()).u32(item.warPoint());
    }
  }

  private static List<GuildCompetitionRankItem> readGuildCompInfos(PacketReader reader)
      throws WireFormatException {
    int count = L004WirePrimitives.readArrayHeader(reader, TAG_GUILD_COMP_INFOS, "Infos");
    List<GuildCompetitionRankItem> out = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      L004WirePrimitives.readItemHeader(
          reader, i, RankingPersistenceService.GUILD_COMP_RANK_ELEM_TYPE16, "Infos");
      out.add(new GuildCompetitionRankItem(
          L004WirePrimitives.readU32(reader, "Infos.rank"),
          L004WirePrimitives.readU32(reader, "Infos.level"),
          L004WirePrimitives.readWstr(reader, "Infos.guildName"),
          L004WirePrimitives.readWstr(reader, "Infos.masterName"),
          L004WirePrimitives.readU32(reader, "Infos.ratingPoint"),
          L004WirePrimitives.readU32(reader, "Infos.warPoint")));
    }
    return out;
  }
}

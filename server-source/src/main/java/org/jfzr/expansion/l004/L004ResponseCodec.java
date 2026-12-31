// 【模块职责】按原版线协议逐字节编解码 L004 的 6 条 RankSystem S2C 响应包并校验结构体/数组标签。
// 【上游入口与下游输出】由 L004WireCodec_PR991 内部委派调用，输出原生 Packet 或带显式错误码的 DecodeResult。
// 【线程模型与不变量】无状态纯函数；严格遵循 p12_wire_schemas.tsv:268-279 字段顺序与小端字节序。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改任何响应字段顺序后运行 L004ProtocolWireTest_PR991 比对原生字节流。

package org.jfzr.expansion.l004;

import java.util.ArrayList;
import java.util.List;
import org.jfzr.expansion.l004.L004WireTypes.DecodeError;
import org.jfzr.expansion.l004.L004WireTypes.DecodeResult;
import org.jfzr.expansion.l004.L004WireTypes.MentorRankEntry;
import org.jfzr.expansion.l004.L004WireTypes.MentorRankListResp;
import org.jfzr.expansion.l004.L004WireTypes.ReceiveKirenosRewardResp;
import org.jfzr.expansion.l004.L004WireTypes.WbGuildContributionEntry;
import org.jfzr.expansion.l004.L004WireTypes.WbIndivContributionEntry;
import org.jfzr.expansion.l004.L004WireTypes.WorldBossContributionResp;
import org.jfzr.expansion.l004.L004WireTypes.WorldBossResultResp;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;

/** Byte-exact S2C encoders and decoders for the 6 L004 RankSystem response messages. */
final class L004ResponseCodec {
  private static final int ARRAY_TYPE = P12BinaryWireCodec.ARRAY_TYPE_TAG;
  private static final int DATETIME_TYPE = P12BinaryWireCodec.DATETIME_TYPE_TAG;

  // Struct & field tags extracted verbatim from p12_wire_schemas.tsv:268-279
  private static final int TAG_WB_FINISH_DATA = 51999;
  private static final int TYPE_WB_FINISH_DATA = 1221;
  private static final int TAG_WB_PLAYER = 22370;
  private static final int TYPE_WB_PLAYER = 41688;
  private static final int TAG_WB_UPDATE_TIME = 61304;
  private static final int TAG_WB_INDIVIDUAL = 10074;
  private static final int TAG_WB_GUILD = 60245;
  private static final int TYPE_WB_RANK_SUMMARY = 50329;

  private static final int TAG_MENTOR_RANK_ARRAY = 10381;
  private static final int TAG_WB_PLAYER_RANK_ARRAY = 36591;
  private static final int TAG_WB_GUILD_RANK_ARRAY = 41314;

  private static final int ELEM_MENTOR_RANK = OpcodeHash.hash16("Apple::MentorRankInfo");
  private static final int ELEM_WB_INDIV = OpcodeHash.hash16("Apple::WorldBossIndividualRankInfo");
  private static final int ELEM_WB_GUILD = OpcodeHash.hash16("Apple::WorldBossGuildRankInfo");

  private L004ResponseCodec() {}

  // ---- 1) ReceiveKirenosReward (0xBEA6) ----

  static Packet encodeReceiveKirenosReward(ReceiveKirenosRewardResp resp) {
    int result = resp == null ? 1 : resp.result();
    return new Packet(
        L004OpcodeRegistry_PR991.S2C_RECEIVE_KIRENOS_REWARD,
        new PacketWriter().u32(result).toByteArray());
  }

  static DecodeResult<ReceiveKirenosRewardResp> decodeReceiveKirenosReward(byte[] body) {
    if (body == null) {
      return DecodeResult.fail(DecodeError.NULL_PAYLOAD, "ReceiveKirenosReward S2C body is null");
    }
    if (body.length < 4) {
      return DecodeResult.fail(
          DecodeError.TRUNCATED_PAYLOAD, "ReceiveKirenosReward S2C requires 4 bytes");
    }
    if (body.length > 4) {
      return DecodeResult.fail(
          DecodeError.TRAILING_BYTES, "ReceiveKirenosReward S2C has trailing bytes");
    }
    return DecodeResult.success(new ReceiveKirenosRewardResp((int) new PacketReader(body).u32()));
  }

  // ---- 2) GetWorldBossResult (0xA1D7) ----

  static Packet encodeWorldBossResult(WorldBossResultResp r) {
    PacketWriter w = new PacketWriter();
    w.u16(TAG_WB_FINISH_DATA).u16(TYPE_WB_FINISH_DATA);
    w.u32(r.index()).u32(r.level()).u32(r.hpPercent());
    w.u16(TAG_WB_PLAYER).u16(TYPE_WB_PLAYER);
    w.bytes(RoleListBuilder.wstr(r.playerName() == null ? "" : r.playerName()));
    w.u32(r.classType()).u8(r.overcome() ? 1 : 0);
    w.u16(TAG_WB_UPDATE_TIME).u16(DATETIME_TYPE).u64(r.updateTimeTicks());
    w.u16(TAG_WB_INDIVIDUAL).u16(TYPE_WB_RANK_SUMMARY);
    w.u32(r.indivRank()).u32(r.indivTotalRank()).u64(r.indivContribute());
    w.u16(TAG_WB_GUILD).u16(TYPE_WB_RANK_SUMMARY);
    w.u32(r.guildRank()).u32(r.guildTotalRank()).u64(r.guildContribute());
    return new Packet(L004OpcodeRegistry_PR991.S2C_GET_WORLD_BOSS_RESULT, w.toByteArray());
  }

  static DecodeResult<WorldBossResultResp> decodeWorldBossResult(byte[] body) {
    if (body == null) {
      return DecodeResult.fail(DecodeError.NULL_PAYLOAD, "GetWorldBossResult S2C body is null");
    }
    PacketReader rd = new PacketReader(body);
    DecodeResult<Void> h1 =
        L004WireCodec_PR991.readTagHeader(rd, TAG_WB_FINISH_DATA, TYPE_WB_FINISH_DATA, "FinishData");
    if (!h1.ok()) {
      return DecodeResult.fail(h1.error(), h1.message());
    }
    if (rd.remaining() < 12) {
      return DecodeResult.fail(DecodeError.TRUNCATED_PAYLOAD, "Truncated FinishData scalars");
    }
    long index = rd.u32();
    long level = rd.u32();
    long hpPercent = rd.u32();
    DecodeResult<Void> h2 =
        L004WireCodec_PR991.readTagHeader(rd, TAG_WB_PLAYER, TYPE_WB_PLAYER, "Player");
    if (!h2.ok()) {
      return DecodeResult.fail(h2.error(), h2.message());
    }
    DecodeResult<String> name = L004WireCodec_PR991.readWideString(rd);
    if (!name.ok()) {
      return DecodeResult.fail(name.error(), name.message());
    }
    return decodeWorldBossResultTail(rd, index, level, hpPercent, name.value());
  }

  private static DecodeResult<WorldBossResultResp> decodeWorldBossResultTail(
      PacketReader rd, long index, long level, long hpPercent, String playerName) {
    if (rd.remaining() < 4) {
      return DecodeResult.fail(DecodeError.TRUNCATED_PAYLOAD, "Missing ClassType");
    }
    int classType = (int) rd.u32();
    DecodeResult<Boolean> overcome = L004WireCodec_PR991.readBool(rd);
    if (!overcome.ok()) {
      return DecodeResult.fail(overcome.error(), overcome.message());
    }
    DecodeResult<Void> dt =
        L004WireCodec_PR991.readTagHeader(rd, TAG_WB_UPDATE_TIME, DATETIME_TYPE, "UpdateTime");
    if (!dt.ok() || rd.remaining() < 8) {
      return dt.ok()
          ? DecodeResult.fail(DecodeError.TRUNCATED_PAYLOAD, "Missing UpdateTime ticks")
          : DecodeResult.fail(dt.error(), dt.message());
    }
    long ticks = rd.u64();
    DecodeResult<long[]> indiv = readWbSummary(rd, TAG_WB_INDIVIDUAL, "Individual");
    if (!indiv.ok()) {
      return DecodeResult.fail(indiv.error(), indiv.message());
    }
    DecodeResult<long[]> guild = readWbSummary(rd, TAG_WB_GUILD, "Guild");
    if (!guild.ok()) {
      return DecodeResult.fail(guild.error(), guild.message());
    }
    if (rd.remaining() != 0) {
      return DecodeResult.fail(DecodeError.TRAILING_BYTES, "GetWorldBossResult trailing bytes");
    }
    long[] iv = indiv.value();
    long[] gv = guild.value();
    return DecodeResult.success(
        new WorldBossResultResp(
            index, level, hpPercent, playerName, classType, overcome.value(), ticks,
            iv[0], iv[1], iv[2], gv[0], gv[1], gv[2]));
  }

  private static DecodeResult<long[]> readWbSummary(PacketReader rd, int tag, String label) {
    DecodeResult<Void> hdr = L004WireCodec_PR991.readTagHeader(rd, tag, TYPE_WB_RANK_SUMMARY, label);
    if (!hdr.ok()) {
      return DecodeResult.fail(hdr.error(), hdr.message());
    }
    if (rd.remaining() < 16) {
      return DecodeResult.fail(DecodeError.TRUNCATED_PAYLOAD, "Truncated " + label + " summary");
    }
    return DecodeResult.success(new long[] {rd.u32(), rd.u32(), rd.u64()});
  }

  // ---- 3) MentorRankListResult (0x2152) ----

  static Packet encodeMentorRankList(MentorRankListResp resp) {
    PacketWriter w = new PacketWriter();
    w.u32(resp.result());
    w.u16(TAG_MENTOR_RANK_ARRAY).u16(ARRAY_TYPE).u32(resp.ranks().size());
    for (int i = 0; i < resp.ranks().size(); i++) {
      MentorRankEntry e = resp.ranks().get(i);
      w.u16(P12BinaryWireCodec.itemTag16(i)).u16(ELEM_MENTOR_RANK);
      w.u32(e.rank()).u64(e.mentorId());
      w.bytes(RoleListBuilder.wstr(e.mentorName() == null ? "" : e.mentorName()));
      w.u32(e.totalMilestonePoints()).u32(e.graduatedCount()).u32(e.activeApprenticeCount());
    }
    return new Packet(L004OpcodeRegistry_PR991.S2C_MENTOR_RANK_LIST_RESULT, w.toByteArray());
  }

  static DecodeResult<MentorRankListResp> decodeMentorRankList(byte[] body) {
    if (body == null) {
      return DecodeResult.fail(DecodeError.NULL_PAYLOAD, "MentorRankListResult body is null");
    }
    PacketReader rd = new PacketReader(body);
    if (rd.remaining() < 4) {
      return DecodeResult.fail(DecodeError.TRUNCATED_PAYLOAD, "Missing MentorRank Result");
    }
    int result = (int) rd.u32();
    DecodeResult<Integer> count =
        L004WireCodec_PR991.readArrayHeader(rd, TAG_MENTOR_RANK_ARRAY, "MentorRank");
    if (!count.ok()) {
      return DecodeResult.fail(count.error(), count.message());
    }
    List<MentorRankEntry> rows = new ArrayList<>(count.value());
    for (int i = 0; i < count.value(); i++) {
      DecodeResult<MentorRankEntry> item = readMentorEntry(rd, i);
      if (!item.ok()) {
        return DecodeResult.fail(item.error(), item.message());
      }
      rows.add(item.value());
    }
    if (rd.remaining() != 0) {
      return DecodeResult.fail(DecodeError.TRAILING_BYTES, "MentorRankListResult trailing bytes");
    }
    return DecodeResult.success(new MentorRankListResp(result, rows));
  }

  private static DecodeResult<MentorRankEntry> readMentorEntry(PacketReader rd, int index) {
    DecodeResult<Void> hdr = L004WireCodec_PR991.readTagHeader(
        rd, P12BinaryWireCodec.itemTag16(index), ELEM_MENTOR_RANK, "MentorRank[" + index + "]");
    if (!hdr.ok()) {
      return DecodeResult.fail(hdr.error(), hdr.message());
    }
    if (rd.remaining() < 12) {
      return DecodeResult.fail(DecodeError.TRUNCATED_PAYLOAD, "Truncated MentorRank prefix");
    }
    long rank = rd.u32();
    long mentorId = rd.u64();
    DecodeResult<String> name = L004WireCodec_PR991.readWideString(rd);
    if (!name.ok()) {
      return DecodeResult.fail(name.error(), name.message());
    }
    if (rd.remaining() < 12) {
      return DecodeResult.fail(DecodeError.TRUNCATED_PAYLOAD, "Truncated MentorRank tail");
    }
    return DecodeResult.success(
        new MentorRankEntry(rank, mentorId, name.value(), rd.u32(), rd.u32(), rd.u32()));
  }

  // ---- 4) ListWorldBossContribution (0xE727 / 0xCF54) ----

  static Packet encodeWorldBossContribution(int s2cOpcode, WorldBossContributionResp resp) {
    PacketWriter w = new PacketWriter();
    w.u32(resp.type());
    w.u16(TAG_WB_PLAYER_RANK_ARRAY).u16(ARRAY_TYPE).u32(resp.playerRanks().size());
    for (int i = 0; i < resp.playerRanks().size(); i++) {
      WbIndivContributionEntry e = resp.playerRanks().get(i);
      w.u16(P12BinaryWireCodec.itemTag16(i)).u16(ELEM_WB_INDIV);
      w.u32(e.rank()).u64(e.characterId());
      w.bytes(RoleListBuilder.wstr(e.playerName() == null ? "" : e.playerName()));
      w.u32(e.classType()).u64(e.totalDamage()).u64(e.guildId());
    }
    w.u16(TAG_WB_GUILD_RANK_ARRAY).u16(ARRAY_TYPE).u32(resp.guildRanks().size());
    for (int i = 0; i < resp.guildRanks().size(); i++) {
      WbGuildContributionEntry e = resp.guildRanks().get(i);
      w.u16(P12BinaryWireCodec.itemTag16(i)).u16(ELEM_WB_GUILD);
      w.u32(e.rank()).u64(e.guildId());
      w.bytes(RoleListBuilder.wstr(e.guildName() == null ? "" : e.guildName()));
      w.u32(e.guildLevel()).u64(e.totalDamage()).u32(e.memberCount());
    }
    return new Packet(s2cOpcode, w.toByteArray());
  }

  static DecodeResult<WorldBossContributionResp> decodeWorldBossContribution(byte[] body) {
    if (body == null) {
      return DecodeResult.fail(DecodeError.NULL_PAYLOAD, "ListWorldBossContribution body is null");
    }
    PacketReader rd = new PacketReader(body);
    if (rd.remaining() < 4) {
      return DecodeResult.fail(DecodeError.TRUNCATED_PAYLOAD, "Missing contribution Type");
    }
    int type = (int) rd.u32();
    DecodeResult<List<WbIndivContributionEntry>> players = readWbPlayerArray(rd);
    if (!players.ok()) {
      return DecodeResult.fail(players.error(), players.message());
    }
    DecodeResult<List<WbGuildContributionEntry>> guilds = readWbGuildArray(rd);
    if (!guilds.ok()) {
      return DecodeResult.fail(guilds.error(), guilds.message());
    }
    if (rd.remaining() != 0) {
      return DecodeResult.fail(
          DecodeError.TRAILING_BYTES, "ListWorldBossContribution trailing bytes");
    }
    return DecodeResult.success(
        new WorldBossContributionResp(type, players.value(), guilds.value()));
  }

  private static DecodeResult<List<WbIndivContributionEntry>> readWbPlayerArray(PacketReader rd) {
    DecodeResult<Integer> count =
        L004WireCodec_PR991.readArrayHeader(rd, TAG_WB_PLAYER_RANK_ARRAY, "PlayerRank");
    if (!count.ok()) {
      return DecodeResult.fail(count.error(), count.message());
    }
    List<WbIndivContributionEntry> out = new ArrayList<>(count.value());
    for (int i = 0; i < count.value(); i++) {
      DecodeResult<Void> hdr = L004WireCodec_PR991.readTagHeader(
          rd, P12BinaryWireCodec.itemTag16(i), ELEM_WB_INDIV, "PlayerRank[" + i + "]");
      if (!hdr.ok() || rd.remaining() < 12) {
        return hdr.ok()
            ? DecodeResult.fail(DecodeError.TRUNCATED_PAYLOAD, "Truncated PlayerRank prefix")
            : DecodeResult.fail(hdr.error(), hdr.message());
      }
      long rank = rd.u32();
      long charId = rd.u64();
      DecodeResult<String> name = L004WireCodec_PR991.readWideString(rd);
      if (!name.ok() || rd.remaining() < 20) {
        return name.ok()
            ? DecodeResult.fail(DecodeError.TRUNCATED_PAYLOAD, "Truncated PlayerRank tail")
            : DecodeResult.fail(name.error(), name.message());
      }
      out.add(new WbIndivContributionEntry(
          rank, charId, name.value(), rd.u32(), rd.u64(), rd.u64()));
    }
    return DecodeResult.success(out);
  }

  private static DecodeResult<List<WbGuildContributionEntry>> readWbGuildArray(PacketReader rd) {
    DecodeResult<Integer> count =
        L004WireCodec_PR991.readArrayHeader(rd, TAG_WB_GUILD_RANK_ARRAY, "GuildRank");
    if (!count.ok()) {
      return DecodeResult.fail(count.error(), count.message());
    }
    List<WbGuildContributionEntry> out = new ArrayList<>(count.value());
    for (int i = 0; i < count.value(); i++) {
      DecodeResult<Void> hdr = L004WireCodec_PR991.readTagHeader(
          rd, P12BinaryWireCodec.itemTag16(i), ELEM_WB_GUILD, "GuildRank[" + i + "]");
      if (!hdr.ok() || rd.remaining() < 12) {
        return hdr.ok()
            ? DecodeResult.fail(DecodeError.TRUNCATED_PAYLOAD, "Truncated GuildRank prefix")
            : DecodeResult.fail(hdr.error(), hdr.message());
      }
      long rank = rd.u32();
      long guildId = rd.u64();
      DecodeResult<String> name = L004WireCodec_PR991.readWideString(rd);
      if (!name.ok() || rd.remaining() < 16) {
        return name.ok()
            ? DecodeResult.fail(DecodeError.TRUNCATED_PAYLOAD, "Truncated GuildRank tail")
            : DecodeResult.fail(name.error(), name.message());
      }
      out.add(new WbGuildContributionEntry(
          rank, guildId, name.value(), rd.u32(), rd.u64(), rd.u32()));
    }
    return DecodeResult.success(out);
  }
}

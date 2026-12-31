// 【模块职责】按原版线协议逐字节编解码 L004 的公会首领榜(0xD532)与公会争霸榜(0xEAA6) S2C 响应包。
// 【上游入口与下游输出】由 L004WireCodec_PR991 委派调用，输出原生 Packet 或带显式错误码的 DecodeResult。
// 【线程模型与不变量】无状态纯函数；严格遵循 p12_wire_schemas.tsv:268,279 字段顺序与数组元素标签。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改公会榜字段布局后运行 L004ProtocolWireTest_PR991 核验编解码闭环。

package org.jfzr.expansion.l004;

import java.util.ArrayList;
import java.util.List;
import org.jfzr.expansion.l004.L004WireTypes.DecodeError;
import org.jfzr.expansion.l004.L004WireTypes.DecodeResult;
import org.jfzr.expansion.l004.L004WireTypes.GuildBossGuildEntry;
import org.jfzr.expansion.l004.L004WireTypes.GuildBossMemberEntry;
import org.jfzr.expansion.l004.L004WireTypes.GuildBossRankListResp;
import org.jfzr.expansion.l004.L004WireTypes.GuildCompetitionEntry;
import org.jfzr.expansion.l004.L004WireTypes.GuildCompetitionRankListResp;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;

/** Byte-exact S2C encoders and decoders for GuildBoss (0xD532) and GuildCompetition (0xEAA6). */
final class L004GuildRankCodec {
  private static final int ARRAY_TYPE = P12BinaryWireCodec.ARRAY_TYPE_TAG;
  private static final int TAG_GUILD_BOSS_GUILD_ARRAY = 2804;
  private static final int TAG_GUILD_BOSS_MEMBER_ARRAY = 19182;
  private static final int TAG_GUILD_COMP_INFOS_ARRAY = 57575;
  private static final int TAG_GUILD_COMP_MY_RANK = 31738;

  private static final int ELEM_GUILD_BOSS_GUILD =
      OpcodeHash.hash16("Apple::GuildBossGuildRankInfo");
  private static final int ELEM_GUILD_BOSS_MEMBER =
      OpcodeHash.hash16("Apple::GuildBossMemberRankInfo");
  private static final int ELEM_GUILD_COMP = 5252;

  private L004GuildRankCodec() {}

  // ---- GuildBossRankListResult (0xD532) ----

  static Packet encodeGuildBossRankList(GuildBossRankListResp resp) {
    PacketWriter w = new PacketWriter();
    w.u32(resp.result());
    w.u16(TAG_GUILD_BOSS_GUILD_ARRAY).u16(ARRAY_TYPE).u32(resp.guildRanks().size());
    for (int i = 0; i < resp.guildRanks().size(); i++) {
      GuildBossGuildEntry e = resp.guildRanks().get(i);
      w.u16(P12BinaryWireCodec.itemTag16(i)).u16(ELEM_GUILD_BOSS_GUILD);
      w.u32(e.rank()).u32(e.guildLevel());
      w.bytes(RoleListBuilder.wstr(e.guildName() == null ? "" : e.guildName()));
      w.bytes(RoleListBuilder.wstr(e.masterName() == null ? "" : e.masterName()));
      w.u64(e.totalScore()).u32(e.memberCount());
    }
    w.u16(TAG_GUILD_BOSS_MEMBER_ARRAY).u16(ARRAY_TYPE).u32(resp.memberRanks().size());
    for (int i = 0; i < resp.memberRanks().size(); i++) {
      GuildBossMemberEntry e = resp.memberRanks().get(i);
      w.u16(P12BinaryWireCodec.itemTag16(i)).u16(ELEM_GUILD_BOSS_MEMBER);
      w.u32(e.rank()).u64(e.characterId());
      w.bytes(RoleListBuilder.wstr(e.playerName() == null ? "" : e.playerName()));
      w.u64(e.score()).u32(e.stageCleared());
    }
    return new Packet(L004OpcodeRegistry_PR991.S2C_GUILD_BOSS_RANK_LIST_RESULT, w.toByteArray());
  }

  static DecodeResult<GuildBossRankListResp> decodeGuildBossRankList(byte[] body) {
    if (body == null) {
      return DecodeResult.fail(DecodeError.NULL_PAYLOAD, "GuildBossRankListResult body is null");
    }
    PacketReader rd = new PacketReader(body);
    if (rd.remaining() < 4) {
      return DecodeResult.fail(DecodeError.TRUNCATED_PAYLOAD, "Missing GuildBoss Result");
    }
    int result = (int) rd.u32();
    DecodeResult<List<GuildBossGuildEntry>> guilds = readGuildBossGuilds(rd);
    if (!guilds.ok()) {
      return DecodeResult.fail(guilds.error(), guilds.message());
    }
    DecodeResult<List<GuildBossMemberEntry>> members = readGuildBossMembers(rd);
    if (!members.ok()) {
      return DecodeResult.fail(members.error(), members.message());
    }
    if (rd.remaining() != 0) {
      return DecodeResult.fail(
          DecodeError.TRAILING_BYTES, "GuildBossRankListResult trailing bytes");
    }
    return DecodeResult.success(new GuildBossRankListResp(result, guilds.value(), members.value()));
  }

  private static DecodeResult<List<GuildBossGuildEntry>> readGuildBossGuilds(PacketReader rd) {
    DecodeResult<Integer> count =
        L004WireCodec_PR991.readArrayHeader(rd, TAG_GUILD_BOSS_GUILD_ARRAY, "GuildRanks");
    if (!count.ok()) {
      return DecodeResult.fail(count.error(), count.message());
    }
    List<GuildBossGuildEntry> out = new ArrayList<>(count.value());
    for (int i = 0; i < count.value(); i++) {
      DecodeResult<GuildBossGuildEntry> item = readGuildBossGuildItem(rd, i);
      if (!item.ok()) {
        return DecodeResult.fail(item.error(), item.message());
      }
      out.add(item.value());
    }
    return DecodeResult.success(out);
  }

  private static DecodeResult<GuildBossGuildEntry> readGuildBossGuildItem(
      PacketReader rd, int index) {
    DecodeResult<Void> hdr = L004WireCodec_PR991.readTagHeader(
        rd, P12BinaryWireCodec.itemTag16(index), ELEM_GUILD_BOSS_GUILD, "GuildRanks[" + index + "]");
    if (!hdr.ok() || rd.remaining() < 8) {
      return hdr.ok()
          ? DecodeResult.fail(DecodeError.TRUNCATED_PAYLOAD, "Truncated GuildRanks prefix")
          : DecodeResult.fail(hdr.error(), hdr.message());
    }
    long rank = rd.u32();
    long level = rd.u32();
    DecodeResult<String> gName = L004WireCodec_PR991.readWideString(rd);
    if (!gName.ok()) {
      return DecodeResult.fail(gName.error(), gName.message());
    }
    DecodeResult<String> mName = L004WireCodec_PR991.readWideString(rd);
    if (!mName.ok() || rd.remaining() < 12) {
      return mName.ok()
          ? DecodeResult.fail(DecodeError.TRUNCATED_PAYLOAD, "Truncated GuildRanks tail")
          : DecodeResult.fail(mName.error(), mName.message());
    }
    return DecodeResult.success(
        new GuildBossGuildEntry(rank, level, gName.value(), mName.value(), rd.u64(), rd.u32()));
  }

  private static DecodeResult<List<GuildBossMemberEntry>> readGuildBossMembers(PacketReader rd) {
    DecodeResult<Integer> count =
        L004WireCodec_PR991.readArrayHeader(rd, TAG_GUILD_BOSS_MEMBER_ARRAY, "MemberRanks");
    if (!count.ok()) {
      return DecodeResult.fail(count.error(), count.message());
    }
    List<GuildBossMemberEntry> out = new ArrayList<>(count.value());
    for (int i = 0; i < count.value(); i++) {
      DecodeResult<Void> hdr = L004WireCodec_PR991.readTagHeader(
          rd, P12BinaryWireCodec.itemTag16(i), ELEM_GUILD_BOSS_MEMBER, "MemberRanks[" + i + "]");
      if (!hdr.ok() || rd.remaining() < 12) {
        return hdr.ok()
            ? DecodeResult.fail(DecodeError.TRUNCATED_PAYLOAD, "Truncated MemberRanks prefix")
            : DecodeResult.fail(hdr.error(), hdr.message());
      }
      long rank = rd.u32();
      long charId = rd.u64();
      DecodeResult<String> pName = L004WireCodec_PR991.readWideString(rd);
      if (!pName.ok() || rd.remaining() < 12) {
        return pName.ok()
            ? DecodeResult.fail(DecodeError.TRUNCATED_PAYLOAD, "Truncated MemberRanks tail")
            : DecodeResult.fail(pName.error(), pName.message());
      }
      out.add(new GuildBossMemberEntry(rank, charId, pName.value(), rd.u64(), rd.u32()));
    }
    return DecodeResult.success(out);
  }

  // ---- GuildCompetitionRankListResult (0xEAA6) ----

  static Packet encodeGuildCompetitionRankList(GuildCompetitionRankListResp resp) {
    PacketWriter w = new PacketWriter();
    w.u32(resp.result());
    w.u16(TAG_GUILD_COMP_INFOS_ARRAY).u16(ARRAY_TYPE).u32(resp.infos().size());
    for (int i = 0; i < resp.infos().size(); i++) {
      w.u16(P12BinaryWireCodec.itemTag16(i)).u16(ELEM_GUILD_COMP);
      writeGuildCompBody(w, resp.infos().get(i));
    }
    w.u32(resp.rankListCount());
    w.u16(TAG_GUILD_COMP_MY_RANK).u16(ELEM_GUILD_COMP);
    writeGuildCompBody(w, resp.myRank());
    return new Packet(L004OpcodeRegistry_PR991.S2C_GUILD_COMPETITION_RANK_LIST_RESULT, w.toByteArray());
  }

  private static void writeGuildCompBody(PacketWriter w, GuildCompetitionEntry e) {
    w.u32(e.rank()).u32(e.guildLevel());
    w.bytes(RoleListBuilder.wstr(e.guildName() == null ? "" : e.guildName()));
    w.bytes(RoleListBuilder.wstr(e.masterName() == null ? "" : e.masterName()));
    w.u32(e.ratingPoint()).u32(e.warPoint());
  }

  static DecodeResult<GuildCompetitionRankListResp> decodeGuildCompetitionRankList(byte[] body) {
    if (body == null) {
      return DecodeResult.fail(
          DecodeError.NULL_PAYLOAD, "GuildCompetitionRankListResult body is null");
    }
    PacketReader rd = new PacketReader(body);
    if (rd.remaining() < 4) {
      return DecodeResult.fail(DecodeError.TRUNCATED_PAYLOAD, "Missing GuildComp Result");
    }
    int result = (int) rd.u32();
    DecodeResult<Integer> count =
        L004WireCodec_PR991.readArrayHeader(rd, TAG_GUILD_COMP_INFOS_ARRAY, "Infos");
    if (!count.ok()) {
      return DecodeResult.fail(count.error(), count.message());
    }
    List<GuildCompetitionEntry> infos = new ArrayList<>(count.value());
    for (int i = 0; i < count.value(); i++) {
      DecodeResult<Void> hdr = L004WireCodec_PR991.readTagHeader(
          rd, P12BinaryWireCodec.itemTag16(i), ELEM_GUILD_COMP, "Infos[" + i + "]");
      if (!hdr.ok()) {
        return DecodeResult.fail(hdr.error(), hdr.message());
      }
      DecodeResult<GuildCompetitionEntry> item = readGuildCompBody(rd);
      if (!item.ok()) {
        return DecodeResult.fail(item.error(), item.message());
      }
      infos.add(item.value());
    }
    return decodeGuildCompTail(rd, result, infos);
  }

  private static DecodeResult<GuildCompetitionRankListResp> decodeGuildCompTail(
      PacketReader rd, int result, List<GuildCompetitionEntry> infos) {
    if (rd.remaining() < 4) {
      return DecodeResult.fail(DecodeError.TRUNCATED_PAYLOAD, "Missing RankListCount");
    }
    long rankListCount = rd.u32();
    DecodeResult<Void> myHdr =
        L004WireCodec_PR991.readTagHeader(rd, TAG_GUILD_COMP_MY_RANK, ELEM_GUILD_COMP, "MyRank");
    if (!myHdr.ok()) {
      return DecodeResult.fail(myHdr.error(), myHdr.message());
    }
    DecodeResult<GuildCompetitionEntry> myRank = readGuildCompBody(rd);
    if (!myRank.ok()) {
      return DecodeResult.fail(myRank.error(), myRank.message());
    }
    if (rd.remaining() != 0) {
      return DecodeResult.fail(
          DecodeError.TRAILING_BYTES, "GuildCompetitionRankListResult trailing bytes");
    }
    return DecodeResult.success(
        new GuildCompetitionRankListResp(result, infos, rankListCount, myRank.value()));
  }

  private static DecodeResult<GuildCompetitionEntry> readGuildCompBody(PacketReader rd) {
    if (rd.remaining() < 8) {
      return DecodeResult.fail(DecodeError.TRUNCATED_PAYLOAD, "Truncated GuildComp prefix");
    }
    long rank = rd.u32();
    long level = rd.u32();
    DecodeResult<String> gName = L004WireCodec_PR991.readWideString(rd);
    if (!gName.ok()) {
      return DecodeResult.fail(gName.error(), gName.message());
    }
    DecodeResult<String> mName = L004WireCodec_PR991.readWideString(rd);
    if (!mName.ok() || rd.remaining() < 8) {
      return mName.ok()
          ? DecodeResult.fail(DecodeError.TRUNCATED_PAYLOAD, "Truncated GuildComp tail")
          : DecodeResult.fail(mName.error(), mName.message());
    }
    return DecodeResult.success(
        new GuildCompetitionEntry(rank, level, gName.value(), mName.value(), rd.u32(), rd.u32()));
  }
}

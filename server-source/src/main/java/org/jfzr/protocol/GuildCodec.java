/* 【模块职责】编解码登记的公会请求和原生公会回包。
 * 【上游入口与下游输出】GameHandler 用 REQUESTS 登记，GuildHandler 与 GuildSync 调用具体编码。
 * 【线程模型与不变量】本类不写公会关系；请求范围和类型必须由调用方及业务另外验证。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改字段后跑 ZenithGuildStageRegression 和 ZenithSocialRegression。
 */

package org.jfzr.protocol;

import java.util.Arrays;
import java.util.Map;
import java.util.Set;

public final class GuildCodec {
  public static final Set<Integer> REQUESTS =
      Set.of(
          42501, 65315, 4224, 49769, 38596, 54617, 58391, 33255, 14256, 40135, 46106, 41007, 10952,
          16180, 28561, 25565, 17947, 20947, 5767, 30322, 5589);

  private GuildCodec() {}

  public static Map<String, Object> request(int requestIndex, byte[] payload) {
    if (!REQUESTS.contains(requestIndex)) {
      throw new IllegalArgumentException("Not a guild request");
    }
    byte[] currentPayload = Arrays.copyOf(payload, Math.max(0, payload.length - 3));
    NativeWireCodec.Wire wire = new NativeWireCodec.Wire(currentPayload, null);
    visit(requestIndex, wire);
    wire.finish();
    return wire.values;
  }

  public static byte[] encode(int encodeIndex, Map<String, Object> lookup) {
    NativeWireCodec.Wire wire = new NativeWireCodec.Wire(null, lookup);
    visit(encodeIndex, wire);
    wire.finish();
    return wire.out.toByteArray();
  }

  public static NativeWireCodec.Decoded decode(int decodeIndex, byte[] payload) {
    NativeWireCodec.Wire wire = new NativeWireCodec.Wire(payload, null);
    visit(decodeIndex, wire);
    wire.finish();
    return new NativeWireCodec.Decoded(decodeIndex, wire.values, wire.fields);
  }

  private static void visit(int visitIndex, NativeWireCodec.Wire wire) {
    if (visitGuildInvitations(visitIndex, wire)
        || visitGuildMembership(visitIndex, wire)
        || visitGuildRosters(visitIndex, wire)
        || visitGuildMemberChanges(visitIndex, wire)
        || visitGuildCommonResults(visitIndex, wire)) {
      return;
    }
    throw new IllegalArgumentException("Unproved guild schema " + Integer.toHexString(visitIndex));
  }

  private static boolean visitGuildInvitations(int visitIndex, NativeWireCodec.Wire wire) {
    switch (visitIndex) {
      case 2091:
        wire.string("GuildId");
        wire.string("InviterId");
        wire.object(
            "InviteeMember",
            "InviteeMember",
            NativeWireCodec.hash("Apple::Guild::Member"),
            MiscProtocolCodec::guildMember);
        wire.u32("Result");
        wire.date("BlockExpiration");
        return true;
      case 5767:
        wire.string("GuildId");
        wire.string("InviterId");
        wire.string("InviteeId");
        return true;
      case 14307:
        wire.string("GuildId");
        wire.u64("OidGuild");
        wire.string("InviterId");
        wire.u64("OidInviter");
        wire.string("InviteeId");
        wire.u32("Result");
        wire.date("BlockExpiration");
        return true;
      case 30322:
        wire.string("GuildId");
        wire.u64("OidGuild");
        wire.string("InviterId");
        wire.u64("OidInviter");
        wire.string("InviteeId");
        wire.u32("Result");
        return true;
      default:
        return false;
    }
  }

  private static boolean visitGuildMembership(int visitIndex, NativeWireCodec.Wire wire) {
    switch (visitIndex) {
      case 10184:
        wire.u32("Result");
        wire.string("GuildId");
        wire.date("BlockExpiration");
        wire.object(
            "MyGuild", "MyGuild", NativeWireCodec.hash("Apple::Guild"), MiscProtocolCodec::guild);
        return true;
      case 10664:
        wire.string("GuildId");
        wire.u32("Result");
        wire.date("BlockExpiration");
        wire.bool8("IsNoviceGuild");
        return true;
      case 21060:
        wire.u32("Result");
        wire.object(
            "MyGuild", "MyGuild", NativeWireCodec.hash("Apple::Guild"), MiscProtocolCodec::guild);
        return true;
      case 36917:
        wire.u32("Result");
        wire.string("ApplicationGuildID");
        wire.u64("ApplicationGuildOid");
        return true;
      case 38596:
        wire.string("TargetGuildID");
        wire.string("Memo");
        wire.u64("OidGuild");
        return true;
      default:
        return visitGuildApplications(visitIndex, wire);
    }
  }

  private static boolean visitGuildApplications(int visitIndex, NativeWireCodec.Wire wire) {
    switch (visitIndex) {
      case 48053:
        wire.u32("Result");
        wire.objects("ApplicantList", "Apple::GuildApplicant", GuildCodec::applicant);
        return true;
      case 49769:
        wire.string("TargetGuildID");
        return true;
      case 59755:
        wire.u32("Result");
        wire.u64("OidGuild");
        wire.string("GuildId");
        wire.date("BlockExpiration");
        return true;
      case 63803:
        wire.string("GuildId");
        wire.u32("Result");
        wire.bool8("IsForTargetUser");
        wire.bool8("IsNoviceGuild");
        return true;
      default:
        return false;
    }
  }

  private static boolean visitGuildRosters(int visitIndex, NativeWireCodec.Wire wire) {
    switch (visitIndex) {
      case 10952:
        wire.string("PlayerId");
        wire.bool8("IsNeedOtherPlayerInfo");
        return true;
      case 14256:
      case 33255:
        wire.string("GuildId");
        wire.u64("OidTargetPlayer");
        return true;
      case 17472:
        wire.string("GuildId");
        wire.string("PlayerId");
        wire.i32("MemberCountOfGuild");
        return true;
      case 20878:
        visitGuildRosterMemos(wire);
        return true;
      case 20947:
      case 42501:
        return true;
      case 24556:
        wire.u32("Result");
        wire.objects("GuildList", "Apple::Guild::Public", GuildCodec::publicData);
        return true;
      case 32185:
        visitGuildSearchPlayers(wire);
        return true;
      default:
        return visitGuildRosterDetails(visitIndex, wire);
    }
  }

  private static boolean visitGuildRosterDetails(int visitIndex, NativeWireCodec.Wire wire) {
    switch (visitIndex) {
      case 34327:
        wire.u32("Step");
        wire.objects("MemberList", "Apple::Guild::Member", MiscProtocolCodec::guildMember);
        return true;
      case 55338:
        wire.string("GuildId");
        wire.object(
            "Member",
            "Member",
            NativeWireCodec.hash("Apple::Guild::Member"),
            MiscProtocolCodec::guildMember);
        return true;
      case 59635:
        wire.string("GuildId");
        wire.string("PlayerId");
        return true;
      case 65315:
        wire.string("SearchWord");
        wire.u32("SearchType");
        wire.u32("AlignType");
        wire.i32("MinimumLevel");
        wire.i32("MaximumLevel");
        return true;
      default:
        return false;
    }
  }

  private static boolean visitGuildMemberChanges(int visitIndex, NativeWireCodec.Wire wire) {
    switch (visitIndex) {
      case 5589:
        wire.string("GuildId");
        wire.string("CurrentGuildMasterId");
        wire.string("NewGuildMasterId");
        return true;
      case 15682:
        wire.string("GuildId");
        wire.string("CurrentMasterId");
        wire.string("NewMasterId");
        wire.u32("Grade");
        return true;
      case 16180:
        wire.string("GuildId");
        wire.string("TargetPlayerID");
        wire.string("Memo");
        return true;
      case 17947:
        wire.string("GuildId");
        wire.string("TargetPlayerId");
        wire.string("Title");
        wire.u32("Grade");
        return true;
      case 21371:
        wire.string("GuildId");
        wire.string("ExpelleeId");
        wire.i32("MemberCountOfGuild");
        wire.bool8("IsNoviceGuild");
        return true;
      case 32941:
        wire.string("GuildId");
        wire.string("CurrentMasterId");
        wire.string("NewMasterId");
        wire.string("Result");
        return true;
      case 38447:
        wire.u32("Result");
        wire.string("TargetId");
        wire.u64("TargetOidPlayer");
        wire.string("Memo");
        wire.date("BlockExpiration");
        return true;
      case 46106:
        wire.string("GuildId");
        wire.string("ExpelleeId");
        return true;
      default:
        return false;
    }
  }

  private static boolean visitGuildCommonResults(int visitIndex, NativeWireCodec.Wire wire) {
    switch (visitIndex) {
      case 1135:
      case 12395:
      case 30280:
        wire.u32("Result");
        return true;
      case 3479:
        wire.u32("Result");
        wire.date("BlockExpiration");
        return true;
      case 4224:
        wire.string("GuildId");
        wire.string("Promotion");
        return true;
      case 25565:
        wire.string("GuildId");
        wire.string("Promotion");
        return true;
      case 28561:
        wire.string("GuildId");
        wire.string("Title");
        wire.string("Content");
        return true;
      case 33600:
        wire.string("GuildId");
        wire.u32("Result");
        return true;
      default:
        return visitGuildBlockedResults(visitIndex, wire);
    }
  }

  private static boolean visitGuildBlockedResults(int visitIndex, NativeWireCodec.Wire wire) {
    switch (visitIndex) {
      case 37745:
      case 59588:
        wire.u32("Result");
        wire.string("BlockReason");
        wire.date("BlockExpiration");
        return true;
      case 40135:
      case 41007:
      case 58391:
        wire.string("GuildId");
        return true;
      case 41093:
        wire.string("RequesterId");
        wire.u32("Result");
        wire.string("BlockReason");
        wire.date("BlockExpiration");
        return true;
      case 54617:
        wire.string("GuildId");
        wire.u64("OidGuild");
        return true;
      default:
        return false;
    }
  }

  private static void visitGuildRosterMemos(NativeWireCodec.Wire wire) {
    wire.u32("Step");
    wire.list(
        "MemoList",
        52878,
        inputWire -> {
          inputWire.u64("Key");
          inputWire.string("Value");
        });
  }

  private static void visitGuildSearchPlayers(NativeWireCodec.Wire wire) {
    wire.list(
        "PlayerList",
        14652,
        localWire ->
            localWire.object(
                "Value",
                "item_" + localWire.index,
                32185,
                wire2 -> {
                  wire2.string("PlayerId");
                  wire2.string("GuildName");
                  wire2.string("MemberNickName");
                }));
  }

  private static void publicData(NativeWireCodec.Wire wire) {
    wire.u64("OidGuild");
    wire.string("GuildId");
    wire.string("Promotion");
    wire.string("GuildMasterId");
    wire.i32("NumberOfGuildMember");
    wire.i32("MaxNumberOfGuildMember");
    wire.i32("Level");
  }

  private static void applicant(NativeWireCodec.Wire wire) {
    wire.u64("OidPlayer");
    wire.string("PlayerId");
    wire.string("ClassType");
    wire.i32("Level");
    wire.string("Message");
    wire.bool8("IsOvercome");
  }
}

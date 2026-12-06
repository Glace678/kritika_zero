package org.jfzr.protocol;

import java.util.Arrays;
import java.util.Map;
import java.util.Set;

public final class GuildCodec {
  public static final Set<Integer> REQUESTS = Set.of(
    42501, 65315, 4224, 49769, 38596, 54617, 58391, 33255, 14256, 40135, 46106, 41007, 10952, 16180, 28561, 25565, 17947, 20947, 5767, 30322, 5589
  );

  private GuildCodec() {
  }

  public static Map<String, Object> request(int var0, byte[] var1) {
    if (!REQUESTS.contains(var0)) {
      throw new IllegalArgumentException("Not a guild request");
    } else {
      byte[] var2 = Arrays.copyOf(var1, Math.max(0, var1.length - 3));
      NativeWireCodec.Wire var3 = new NativeWireCodec.Wire(var2, null);
      visit(var0, var3);
      var3.finish();
      return var3.values;
    }
  }

  public static byte[] encode(int var0, Map<String, Object> var1) {
    NativeWireCodec.Wire var2 = new NativeWireCodec.Wire(null, var1);
    visit(var0, var2);
    var2.finish();
    return var2.out.toByteArray();
  }

  public static NativeWireCodec.Decoded decode(int var0, byte[] var1) {
    NativeWireCodec.Wire var2 = new NativeWireCodec.Wire(var1, null);
    visit(var0, var2);
    var2.finish();
    return new NativeWireCodec.Decoded(var0, var2.values, var2.fields);
  }

  private static void visit(int var0, NativeWireCodec.Wire var1) {
    switch (var0) {
      case 1135:
      case 12395:
      case 30280:
        var1.u32("Result");
        break;
      case 2091:
        var1.string("GuildId");
        var1.string("InviterId");
        var1.object("InviteeMember", "InviteeMember", NativeWireCodec.hash("Apple::Guild::Member"), MiscProtocolCodec::guildMember);
        var1.u32("Result");
        var1.date("BlockExpiration");
        break;
      case 3479:
        var1.u32("Result");
        var1.date("BlockExpiration");
        break;
      case 4224:
        var1.string("GuildId");
        var1.string("Promotion");
        break;
      case 5589:
        var1.string("GuildId");
        var1.string("CurrentGuildMasterId");
        var1.string("NewGuildMasterId");
        break;
      case 5767:
        var1.string("GuildId");
        var1.string("InviterId");
        var1.string("InviteeId");
        break;
      case 10184:
        var1.u32("Result");
        var1.string("GuildId");
        var1.date("BlockExpiration");
        var1.object("MyGuild", "MyGuild", NativeWireCodec.hash("Apple::Guild"), MiscProtocolCodec::guild);
        break;
      case 10664:
        var1.string("GuildId");
        var1.u32("Result");
        var1.date("BlockExpiration");
        var1.bool8("IsNoviceGuild");
        break;
      case 10952:
        var1.string("PlayerId");
        var1.bool8("IsNeedOtherPlayerInfo");
        break;
      case 14256:
      case 33255:
        var1.string("GuildId");
        var1.u64("OidTargetPlayer");
        break;
      case 14307:
        var1.string("GuildId");
        var1.u64("OidGuild");
        var1.string("InviterId");
        var1.u64("OidInviter");
        var1.string("InviteeId");
        var1.u32("Result");
        var1.date("BlockExpiration");
        break;
      case 15682:
        var1.string("GuildId");
        var1.string("CurrentMasterId");
        var1.string("NewMasterId");
        var1.u32("Grade");
        break;
      case 16180:
        var1.string("GuildId");
        var1.string("TargetPlayerID");
        var1.string("Memo");
        break;
      case 17472:
        var1.string("GuildId");
        var1.string("PlayerId");
        var1.i32("MemberCountOfGuild");
        break;
      case 17947:
        var1.string("GuildId");
        var1.string("TargetPlayerId");
        var1.string("Title");
        var1.u32("Grade");
        break;
      case 20878:
        var1.u32("Step");
        var1.list("MemoList", 52878, var0x -> {
          var0x.u64("Key");
          var0x.string("Value");
        });
      case 20947:
      case 42501:
        break;
      case 21060:
        var1.u32("Result");
        var1.object("MyGuild", "MyGuild", NativeWireCodec.hash("Apple::Guild"), MiscProtocolCodec::guild);
        break;
      case 21371:
        var1.string("GuildId");
        var1.string("ExpelleeId");
        var1.i32("MemberCountOfGuild");
        var1.bool8("IsNoviceGuild");
        break;
      case 24556:
        var1.u32("Result");
        var1.objects("GuildList", "Apple::Guild::Public", GuildCodec::publicData);
        break;
      case 25565:
        var1.string("GuildId");
        var1.string("Promotion");
        break;
      case 28561:
        var1.string("GuildId");
        var1.string("Title");
        var1.string("Content");
        break;
      case 30322:
        var1.string("GuildId");
        var1.u64("OidGuild");
        var1.string("InviterId");
        var1.u64("OidInviter");
        var1.string("InviteeId");
        var1.u32("Result");
        break;
      case 32185:
        var1.list("PlayerList", 14652, var0x -> var0x.object("Value", "item_" + var0x.index, 32185, var0xx -> {
            var0xx.string("PlayerId");
            var0xx.string("GuildName");
            var0xx.string("MemberNickName");
          }));
        break;
      case 32941:
        var1.string("GuildId");
        var1.string("CurrentMasterId");
        var1.string("NewMasterId");
        var1.string("Result");
        break;
      case 33600:
        var1.string("GuildId");
        var1.u32("Result");
        break;
      case 34327:
        var1.u32("Step");
        var1.objects("MemberList", "Apple::Guild::Member", MiscProtocolCodec::guildMember);
        break;
      case 36917:
        var1.u32("Result");
        var1.string("ApplicationGuildID");
        var1.u64("ApplicationGuildOid");
        break;
      case 37745:
      case 59588:
        var1.u32("Result");
        var1.string("BlockReason");
        var1.date("BlockExpiration");
        break;
      case 38447:
        var1.u32("Result");
        var1.string("TargetId");
        var1.u64("TargetOidPlayer");
        var1.string("Memo");
        var1.date("BlockExpiration");
        break;
      case 38596:
        var1.string("TargetGuildID");
        var1.string("Memo");
        var1.u64("OidGuild");
        break;
      case 40135:
      case 41007:
      case 58391:
        var1.string("GuildId");
        break;
      case 41093:
        var1.string("RequesterId");
        var1.u32("Result");
        var1.string("BlockReason");
        var1.date("BlockExpiration");
        break;
      case 46106:
        var1.string("GuildId");
        var1.string("ExpelleeId");
        break;
      case 48053:
        var1.u32("Result");
        var1.objects("ApplicantList", "Apple::GuildApplicant", GuildCodec::applicant);
        break;
      case 49769:
        var1.string("TargetGuildID");
        break;
      case 54617:
        var1.string("GuildId");
        var1.u64("OidGuild");
        break;
      case 55338:
        var1.string("GuildId");
        var1.object("Member", "Member", NativeWireCodec.hash("Apple::Guild::Member"), MiscProtocolCodec::guildMember);
        break;
      case 59635:
        var1.string("GuildId");
        var1.string("PlayerId");
        break;
      case 59755:
        var1.u32("Result");
        var1.u64("OidGuild");
        var1.string("GuildId");
        var1.date("BlockExpiration");
        break;
      case 63803:
        var1.string("GuildId");
        var1.u32("Result");
        var1.bool8("IsForTargetUser");
        var1.bool8("IsNoviceGuild");
        break;
      case 65315:
        var1.string("SearchWord");
        var1.u32("SearchType");
        var1.u32("AlignType");
        var1.i32("MinimumLevel");
        var1.i32("MaximumLevel");
        break;
      default:
        throw new IllegalArgumentException("Unproved guild schema " + Integer.toHexString(var0));
    }
  }

  private static void publicData(NativeWireCodec.Wire var0) {
    var0.u64("OidGuild");
    var0.string("GuildId");
    var0.string("Promotion");
    var0.string("GuildMasterId");
    var0.i32("NumberOfGuildMember");
    var0.i32("MaxNumberOfGuildMember");
    var0.i32("Level");
  }

  private static void applicant(NativeWireCodec.Wire var0) {
    var0.u64("OidPlayer");
    var0.string("PlayerId");
    var0.string("ClassType");
    var0.i32("Level");
    var0.string("Message");
    var0.bool8("IsOvercome");
  }
}

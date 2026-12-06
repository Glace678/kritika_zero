package org.jfzr.protocol;

import java.util.Map;
import java.util.Objects;
import java.util.Set;

public final class MiscProtocolCodec {
  private MiscProtocolCodec() {
  }

  public static Set<Integer> opcodes() {
    return Set.of(44858, 30236, 32185, 21060, 16849);
  }

  public static NativeWireCodec.Decoded decode(int var0, byte[] var1) {
    NativeWireCodec.Wire var2 = new NativeWireCodec.Wire(Objects.requireNonNull(var1), null);
    visit(var0, var2);
    var2.finish();
    return new NativeWireCodec.Decoded(var0, var2.values, var2.fields);
  }

  public static byte[] encode(int var0, Map<String, Object> var1) {
    NativeWireCodec.Wire var2 = new NativeWireCodec.Wire(null, var1);
    visit(var0, var2);
    var2.finish();
    return var2.out.toByteArray();
  }

  private static void visit(int var0, NativeWireCodec.Wire var1) {
    switch (var0) {
      case 16849:
        var1.object("Info", "Info", NativeWireCodec.hash("Apple::Sdb::SpecialOfferCashShopInfo"), var0x -> {
          var0x.bool8("Enable");
          var0x.string("StartTime");
          var0x.string("EndTime");
        });
        break;
      case 21060:
        var1.u32("Result");
        var1.object("MyGuild", "MyGuild", NativeWireCodec.hash("Apple::Guild"), MiscProtocolCodec::guild);
        break;
      case 30236:
        schedule(var1, "StartPopStageList");
        schedule(var1, "EndPopStageList");
        break;
      case 32185:
        var1.list("PlayerList", 14652, var0x -> var0x.object("Value", "item_" + var0x.index, 32185, var0xx -> {
            var0xx.string("PlayerId");
            var0xx.string("GuildName");
            var0xx.string("MemberNickName");
          }));
        break;
      case 44858:
        var1.string("AccountId");
        var1.list("ChangeInfos", 52878, var0x -> {
          var0x.string("Key");
          var0x.object("Value", "item_second_" + var0x.index, NativeWireCodec.hash("Apple::AccountInfo"), var0xx -> {
            var0xx.string("NewValue");
            var0xx.string("OldValue");
          });
        });
        break;
      default:
        throw new IllegalArgumentException("No proven misc schema for " + Integer.toHexString(var0));
    }
  }

  private static void schedule(NativeWireCodec.Wire var0, String var1) {
    var0.list(
      var1,
      52878,
      var0x -> {
        var0x.header("Key", "item_first_" + var0x.index, 30425);
        var0x.i64("Key");
        var0x.list(
          "Value",
          "item_second_" + var0x.index,
          14652,
          var0xx -> var0xx.object("Value", "item_" + var0xx.index, NativeWireCodec.hash("Apple::PopStage"), var0xxx -> {
              var0xxx.string("StageId");
              var0xxx.date("OpenTime");
              var0xxx.date("CloseTime");
              var0xxx.bool8("IsOpenByCheat");
            })
        );
      }
    );
  }

  static void guild(NativeWireCodec.Wire var0) {
    var0.object("PublicData", "PublicData", NativeWireCodec.hash("Apple::Guild::Public"), var0x -> {
      var0x.u64("OidGuild");
      var0x.string("GuildId");
      var0x.string("Promotion");
      var0x.string("GuildMasterId");
      var0x.i32("NumberOfGuildMember");
      var0x.i32("MaxNumberOfGuildMember");
      var0x.i32("Level");
    });
    var0.string("TitleOfNotice");
    var0.string("ContentOfNotice");
    var0.date("ModifiedDateTimeOfNotice");
    var0.string("NoticeWriterId");
    var0.objects("MemberList", "Apple::Guild::Member", MiscProtocolCodec::guildMember);
    var0.list("StageClearRecords", 52878, var0x -> {
      var0x.string("Key");
      var0x.object("Value", "item_second_" + var0x.index, NativeWireCodec.hash("Apple::Guild::StageClearRecord"), var0xx -> {
        var0xx.i64("ClearTime");
        var0xx.string("Players");
      });
    });
    var0.objects("Skills", "Apple::Guild::GuildSkill", var0x -> {
      var0x.string("Id");
      var0x.i32("Level");
    });
    var0.i32("UsedSp");
    var0.i32("Xp");
    var0.i32("Dia");
    var0.date("SkillExpirationTime");
    var0.bool8("IsNoviceGuild");
    var0.object("GuildCompetition", "GuildCompetition", NativeWireCodec.hash("Apple::Guild::GuildCompetitionInfo"), var0x -> {
      var0x.i32("RatingPoint");
      var0x.i32("WarPoint");
    });
    var0.object("Siege", "Siege", NativeWireCodec.hash("Apple::Guild::SiegeInfo"), var0x -> {
      var0x.i32("Point");
      var0x.i32("AttackWinCount");
      var0x.i32("DefenceWinCount");
      var0x.i32("WeeklyDonateWarPoint");
      var0x.date("WeeklyDonateWarPointTime");
    });
    var0.list("GuildManagementAuthorityList", 52878, var0x -> {
      var0x.i32("Key");
      var0x.i32("Value");
    });
    var0.list("Buffs", 52878, var0x -> {
      var0x.u32("Key");
      var0x.object("Value", "item_second_" + var0x.index, NativeWireCodec.hash("Apple::Guild::Buff"), var0xx -> {
        var0xx.u32("Level");
        var0xx.date("ExpirationDate");
      });
    });
    var0.strings("HasSiegeZones");
  }

  static void guildMember(NativeWireCodec.Wire var0) {
    var0.u64("OidPlayer");
    var0.string("PlayerId");
    var0.string("ClassType");
    var0.i32("Level");
    var0.string("Grade");
    var0.string("Title");
    var0.date("LatestLogOutTime");
    var0.date("Joined");
    var0.string("Memo");
    var0.string("ChannelName");
    var0.string("ChannelId");
    var0.string("CurrentStageId");
    dateMap(var0, "ReceivedSiegeReward");
    dateMap(var0, "AttendedSiege");
    var0.bool8("IsOnline");
    var0.bool8("IsParty");
    var0.bool8("IsVillage");
    var0.bool8("IsReturnee");
    var0.i32("PvpGradeNumber");
    var0.i32("Coin");
    var0.i32("ContributionPoint");
    var0.i64("AttackPower");
    var0.bool8("IsOvercome");
    var0.i32("BossPoint");
    var0.i32("WeeklyContributionWarPoint");
    var0.i32("SiegeCoin");
    var0.i32("TotalSiegePoint");
    var0.i32("WeeklySiegePoint");
    var0.i32("WeeklyDonateCoinForSiege");
    var0.i32("ReceivedDia");
  }

  private static void dateMap(NativeWireCodec.Wire var0, String var1) {
    var0.list(var1, 52878, var0x -> {
      var0x.i32("Key");
      var0x.header("Value", "item_second_" + var0x.index, 30425);
      var0x.i64("Value");
    });
  }
}

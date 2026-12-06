package org.jfzr.protocol;

import java.util.List;
import java.util.Map;
import java.util.Set;

public final class StageLifecycleNativeCodec {
  public static final Set<Integer> OPCODES = Set.of(36249, 40805, 47658, 62935, 3872, 27309);

  private StageLifecycleNativeCodec() {
  }

  public static NativeWireCodec.Decoded decode(int var0, byte[] var1) {
    if (!OPCODES.contains(var0)) {
      throw new IllegalArgumentException("Unsupported stage lifecycle opcode");
    } else {
      NativeWireCodec.Wire var2 = new NativeWireCodec.Wire(var1, null);
      schema(var0, var2);
      var2.finish();
      return new NativeWireCodec.Decoded(var0, var2.values, var2.fields);
    }
  }

  public static byte[] encode(int var0, Map<String, Object> var1) {
    if (!OPCODES.contains(var0)) {
      throw new IllegalArgumentException("Unsupported stage lifecycle opcode");
    } else {
      NativeWireCodec.Wire var2 = new NativeWireCodec.Wire(null, var1);
      schema(var0, var2);
      var2.finish();
      return var2.out.toByteArray();
    }
  }

  private static int hash(String var0) {
    return NativeWireCodec.hash(var0);
  }

  private static void schema(int var0, NativeWireCodec.Wire var1) {
    switch (var0) {
      case 3872:
        var1.objects("Positions", "FromServer::StageSystem::VillagePositionSync::PositionData", var0x -> {
          var0x.u32("Serial");
          var0x.node("Direction", var0xx -> {
            var0xx.f32("X");
            var0xx.f32("Z");
          });
          var0x.node("Position", var0xx -> {
            var0xx.f32("X");
            var0xx.f32("Y");
            var0xx.f32("Z");
          });
        });
        break;
      case 27309:
        var1.u32("ActorSerial");
        var1.list("StatusBundle", 52878, var0x -> {
          var0x.u32("Key");
          var0x.string("Value");
        });
        var1.bool8("IsRevive");
        break;
      case 36249:
        var1.u32("StageHash");
        var1.string("SectorId");
        var1.u32("Difficulty");
        var1.u32("TimeStamp");
        var1.bool8("IsRestart");
        var1.u16("SelectedRouteIndex");
        var1.u32("IntrusionType");
        var1.bool8("UsingIntrusionItem");
        var1.u32("SpecialType");
        var1.u32("ChangeStageLevel");
        var1.i32("AffixLevel");
        var1.u32("WeekDay");
        NativeItemCodec.stringFloatMap(var1, "AddStatusByQuest");
        var1.strings("RandomSectorIds");
        var1.list("RandomSelectedRoles", 14652, var0x -> var0x.i32("Value"));
        var1.i32("ParallelMazeStep");
        break;
      case 40805:
        var1.object("LoadEndInfos", "LoadEndInfos", hash("FromServer::StageSystem::StageClear::PersonalReport"), var0x -> {
          var0x.bool8("UsedFatigutTicket");
          var0x.bool8("UsedStagePlayCountTicket");
          var0x.i32("StagePlayCount");
          var0x.string("UsedStagePlayCountTicketId");
        });
        break;
      case 47658:
        clear(var1);
        break;
      case 62935:
        var1.list(
          "RewardItems",
          14652,
          var0x -> var0x.object(
              "Value",
              "item_" + var0x.index,
              45978,
              var0xx -> {
                var0xx.string("Key");
                var0xx.list(
                  "Value",
                  "value",
                  14652,
                  var0xxx -> var0xxx.object("Value", "item_" + var0xxx.index, hash("Apple::StageRewardItem"), StageLifecycleNativeCodec::stageRewardItem)
                );
              }
            )
        );
        var1.string("MvpPlayerId");
        var1.u32("SelectedIndex");
        break;
      default:
        throw new IllegalArgumentException("Unsupported stage lifecycle opcode");
    }
  }

  private static void stageRewardItem(NativeWireCodec.Wire var0) {
    var0.u32("RewardType");
    var0.constant("Item.$fieldTag", 2, (long)hash("Item"));
    var0.node("Item", NativeItemCodec::schema);
  }

  private static void clear(NativeWireCodec.Wire var0) {
    var0.f32("PlayTime");
    var0.f32("PlayTimeByServer");
    var0.i32("Score");
    var0.i32("AssistScore");
    var0.f32("AverageScore");
    var0.f32("BonusAverageScore");
    var0.i32("KillCount");
    var0.i32("GotHitCount");
    var0.i32("DeadCount");
    var0.bool8("IsPerfect");
    var0.string("Grade");
    var0.string("Medal");
    var0.string("MvpId");
    var0.object(
      "ExpReport",
      "ExpReport",
      hash("Apple::Serializable::ExpReportData"),
      var0x -> {
        for (String var2 : List.of(
          "TotalExp",
          "BaseExp",
          "PartyExp",
          "RankExp",
          "ChannelExp",
          "PcCafeExp",
          "PartyExpForStageClear",
          "StageDiffExp",
          "StageMinDiffExp",
          "SecondaryExp",
          "EventExp",
          "MembershipExp",
          "AllSectorClearExp",
          "SectorClearRewardExp",
          "TgpPrivilegeExp",
          "AbilityExp",
          "AddByItemExp"
        )) {
          var0x.i32(var2);
        }
      }
    );
    var0.list("SectorRewardItems", 14652, var0x -> {
      var0x.constant("Value.$fieldTag", 2, (long)hash("item_" + var0x.index));
      var0x.node("Value", NativeItemCodec::schema);
    });
    var0.string("QuestMoviePath");
    var0.i32("AbilityPoint");
    var0.bool8("IsParallelMazeTimeOver");
  }
}

package org.jfzr.protocol;

import java.util.List;
import java.util.Map;
import java.util.Set;

public final class QuestStateNativeCodec {
  public static final Set<Integer> OPCODES = Set.of(59898, 5389, 7263, 4227, 20597, 15742, 44644);

  private QuestStateNativeCodec() {
  }

  static int hash(String var0) {
    return NativeWireCodec.hash(var0);
  }

  public static NativeWireCodec.Decoded decode(int var0, byte[] var1) {
    if (!OPCODES.contains(var0)) {
      throw new IllegalArgumentException("Unsupported quest opcode");
    } else {
      NativeWireCodec.Wire var2 = new NativeWireCodec.Wire(var1, null);
      schema(var0, var2);
      var2.finish();
      return new NativeWireCodec.Decoded(var0, var2.values, var2.fields);
    }
  }

  public static byte[] encode(int var0, Map<String, Object> var1) {
    if (!OPCODES.contains(var0)) {
      throw new IllegalArgumentException("Unsupported quest opcode");
    } else {
      NativeWireCodec.Wire var2 = new NativeWireCodec.Wire(null, var1);
      schema(var0, var2);
      var2.finish();
      return var2.out.toByteArray();
    }
  }

  private static void schema(int var0, NativeWireCodec.Wire var1) {
    switch (var0) {
      case 4227:
        var1.list("QuestStates", 52878, var0x -> {
          var0x.u32("Key");
          var0x.string("Value");
        });
        break;
      case 5389:
      case 44644:
        var1.list("CompletedQuests", 52878, var0x -> {
          var0x.string("Key");
          var0x.object("Value", "item_second_" + var0x.index, 42259, var0xx -> {
            var0xx.i16("Count");
            var0xx.date("CompletedTime");
            var0xx.u64("OidQuestComplete");
          });
        });
        break;
      case 7263:
        var1.list("Miscs", 52878, var0x -> {
          var0x.string("Key");
          var0x.list("Value", "item_second_" + var0x.index, 52878, var0xx -> {
            var0xx.string("Key");
            var0xx.i32("Value");
          });
        });
        break;
      case 15742:
        var1.strings("QuestsOnNoticeList");
        break;
      case 20597:
        var1.list("RandomQuestIdTable", 52878, var0x -> {
          var0x.string("Key");
          var0x.string("Value");
        });
        var1.strings("RandomPvpMissionIdTable");
        var1.bool8("PlayerSelected");
        var1.date("ServerDateTime");
        var1.date("ResetDaily");
        break;
      case 59898:
        var1.string("PlayerId");
        var1.objects("ChangedQuests", "Apple::Protocol::FromServer::QuestSystem::ChangedQuestType", var0x -> {
          var0x.string("QuestId");
          long var1x = var0x.u32("State");
          var0x.u32("ConditionType");
          if (var1x == 1L || var1x == 3L) {
            var0x.object("AcceptState", "AcceptState", hash("Apple::ActiveCondition"), QuestStateNativeCodec::activeCondition);
          }

          if (var1x == 3L) {
            var0x.objects("Changes", "Apple::Protocol::FromServer::QuestSystem::ChangeType", QuestStateNativeCodec::change);
          }

          if (var1x == 4L) {
            var0x.date("CompletedTime");
          }
        });
        var1.bool8("IsDirectClear");
        break;
      default:
        throw new IllegalArgumentException("Unsupported quest opcode");
    }
  }

  private static void change(NativeWireCodec.Wire var0) {
    for (String var2 : List.of(
      "ChangedId",
      "ChangedSubId",
      "MatchingNpcType",
      "MatchingNpcKey",
      "MatchingModeType",
      "MatchingTargetType",
      "MatchingTargetKey",
      "MatchingPlayerType",
      "MatchingPlayerKey"
    )) {
      var0.string(var2);
    }

    var0.i32("Count");
    var0.u32("FullCount");
  }

  static void activeCondition(NativeWireCodec.Wire var0) {
    var0.string("Id");
    var0.u32("Conditions");
    var0.bool8("Completable");
    var0.bool8("IsImmediateCompletable");
    var0.object("RemainCondition", "RemainCondition", hash("Apple::ActiveCondition::RemainConditionInfo"), QuestStateNativeCodec::remainCondition);
    var0.u64("OidActiveCondition");
  }

  private static void remainCondition(NativeWireCodec.Wire var0) {
    var0.objects("RemainUseItems", "Apple::ActiveCondition::RemainUseItemInfo", var0x -> {
      var0x.string("ItemId");
      var0x.objects("UsingItemAreas", "pair", var0xx -> {
        var0xx.string("Key");
        var0xx.list("Value", "value", 14652, var0xxx -> var0xxx.string("Value"));
      });
      var0x.i32("Count");
      var0x.u32("UseEffect");
    });
    var0.objects("RemainKillNpcInfos", "Apple::ActiveCondition::RemainNpcCondition", var0x -> {
      var0x.string("Type");
      var0x.string("Key");

      for (String var2 : List.of("Value", "BackAttackCount", "SpecialAttackUseCount", "DeadlySkillUseCount", "SummonNpcHuntingCount")) {
        var0x.u32(var2);
      }

      var0x.objects("SkillUsageCounts", "pair", var0xx -> {
        var0xx.string("Key");
        var0xx.i32("Value");
      });
      var0x.strings("Stages");
      var0x.list("NpcKillBySkill", 52878, var0xx -> {
        var0xx.string("Key");
        var0xx.string("Value");
      });
    });
    var0.objects(
      "RemainPvpConditions",
      "Apple::ActiveCondition::RemainPvpConditionInfo",
      var0x -> {
        for (String var2 : List.of("ModeType", "TargetType", "TargetKey", "PlayerType", "PlayerKey")) {
          var0x.string(var2);
        }

        for (String var4 : List.of(
          "KillCount",
          "AssistCount",
          "WinCount",
          "ContinuousWinCount",
          "ContinuousLoseCount",
          "PlayCount",
          "PickUpPotionCount",
          "DeadlySkillUseCount",
          "CarryFlagCount",
          "DeathCount",
          "MvpCount"
        )) {
          var0x.i32(var4);
        }

        var0x.bool8("IsSingleRoom");
        var0x.bool8("IsSingleGame");
      }
    );
    var0.strings("RemainStageIds");
    var0.objects("RemainEnhance", "Apple::ActiveCondition::RemainEnhanceItemInfo", var0x -> {
      var0x.string("ItemId");
      var0x.node("GradeRange", var0xx -> {
        var0xx.i32("X");
        var0xx.i32("Y");
      });
      var0x.i32("EnhanceLevel");
    });
    var0.objects("RemainEquips", "Apple::ActiveCondition::RemainEquipItemInfo", var0x -> {
      var0x.string("EquipPart");
      var0x.i32("Grade");
      var0x.i32("EnhanceLevel");
      var0x.string("EquipTab");
      var0x.bool8("IsCheckUpgraded");
    });
    var0.list("RemainStatus", 52878, var0x -> {
      var0x.u32("Key");
      var0x.f64("Value");
    });
    var0.objects("RemainBuffs", "Apple::ActiveCondition::RemainBuffConditionInfo", var0x -> {
      var0x.string("BuffId");
      var0x.i32("BuffCount");
    });
    var0.objects("RemainGeneralConditions", "Apple::ActiveCondition::RemainGeneralConditionInfo", var0x -> {
      var0x.i32("SuitableStageClearCount");
      var0x.i32("UseFatigue");
      var0x.i32("CatchingFishCount");
    });
    var0.objects("RemainGuildSiegeConditions", "Apple::ActiveCondition::RemainGuildSiegeConditionInfo", var0x -> var0x.i32("DonateGuildSiegeMedalCount"));
    var0.objects("RemainRaidConditions", "Apple::ActiveCondition::RemainRaidConditionInfo", var0x -> {
      var0x.string("RegionId");
      var0x.i32("StepNumber");
      var0x.i32("ClearCount");
    });
    var0.object(
      "RemainItemTransform",
      "RemainItemTransform",
      hash("Apple::ActiveCondition::RemainItemTransformInfo"),
      var0x -> {
        for (String var2 : List.of(
          "InheritEnhanceCount",
          "OverrideItemBaseStatusCount",
          "ItemBaseStatusChangeCount",
          "UseRuneCount",
          "UseDestroyPreventItemCount",
          "AttemptEnhanceCount"
        )) {
          var0x.i32(var2);
        }
      }
    );
    var0.list("RemainStageConditions", 52878, var0x -> {
      var0x.string("Key");
      var0x.object("Value", "item_second_" + var0x.index, hash("Apple::ActiveCondition::RemainStageConditionInfo"), var0xx -> {
        var0xx.string("StageId");
        var0xx.i32("ClearCount");
        var0xx.i32("EnterCount");
      });
    });
    var0.objects("RemainAutoBattleConditions", "Apple::ActiveCondition::RemainAutoBattleConditionInfo", var0x -> {
      var0x.i32("WinCount");
      var0x.i32("ContinuousWinCount");
      var0x.i32("PlayCount");
    });
  }
}

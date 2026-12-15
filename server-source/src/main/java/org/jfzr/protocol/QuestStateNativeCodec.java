/*
 * 【模块职责】编解码原生任务状态包与任务通知。
 * 【上游入口与下游输出】QuestGuideWire 经本类回读；0xE9FA 与 0x3D7E 等布局使用 NativeWireCodec.Wire。
 * 【线程模型与不变量】每包独立校验字段；任务包不是持久化事实，也不能用于反推领奖资格。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改布局后跑 QuestGuideWire 和 zenith_native_journey.py。
 */
package org.jfzr.protocol;

import java.util.List;
import java.util.Map;
import java.util.Set;

public final class QuestStateNativeCodec {
  public static final Set<Integer> OPCODES = Set.of(59898, 5389, 7263, 4227, 20597, 15742, 44644);

  private QuestStateNativeCodec() {}

  static int hash(String hashKey) {
    return NativeWireCodec.hash(hashKey);
  }

  public static NativeWireCodec.Decoded decode(int decodeIndex, byte[] payload) {
    if (!OPCODES.contains(decodeIndex)) {
      throw new IllegalArgumentException("Unsupported quest opcode");
    } else {
      NativeWireCodec.Wire wire = new NativeWireCodec.Wire(payload, null);
      schema(decodeIndex, wire);
      wire.finish();
      return new NativeWireCodec.Decoded(decodeIndex, wire.values, wire.fields);
    }
  }

  public static byte[] encode(int encodeIndex, Map<String, Object> lookup) {
    if (!OPCODES.contains(encodeIndex)) {
      throw new IllegalArgumentException("Unsupported quest opcode");
    } else {
      NativeWireCodec.Wire wire = new NativeWireCodec.Wire(null, lookup);
      schema(encodeIndex, wire);
      wire.finish();
      return wire.out.toByteArray();
    }
  }

  private static void schema(int schemaIndex, NativeWireCodec.Wire wire) {
    switch (schemaIndex) {
      case 4227:
        wire.list(
            "QuestStates",
            52878,
            inputWire -> {
              inputWire.u32("Key");
              inputWire.string("Value");
            });
        break;
      case 5389:
      case 44644:
        visitCompletedQuests(wire);
        break;
      case 7263:
        visitQuestMiscCounters(wire);
        break;
      case 15742:
        wire.strings("QuestsOnNoticeList");
        break;
      case 20597:
        wire.list(
            "RandomQuestIdTable",
            52878,
            wire5 -> {
              wire5.string("Key");
              wire5.string("Value");
            });
        wire.strings("RandomPvpMissionIdTable");
        wire.bool8("PlayerSelected");
        wire.date("ServerDateTime");
        wire.date("ResetDaily");
        break;
      case 59898:
        visitChangedQuests(wire);
        break;
      default:
        throw new IllegalArgumentException("Unsupported quest opcode");
    }
  }

  private static void visitCompletedQuests(NativeWireCodec.Wire wire) {
    wire.list(
        "CompletedQuests",
        52878,
        localWire -> {
          localWire.string("Key");
          localWire.object(
              "Value",
              "item_second_" + localWire.index,
              42259,
              wire2 -> {
                wire2.i16("Count");
                wire2.date("CompletedTime");
                wire2.u64("OidQuestComplete");
              });
        });
  }

  private static void visitQuestMiscCounters(NativeWireCodec.Wire wire) {
    wire.list(
        "Miscs",
        52878,
        wire3 -> {
          wire3.string("Key");
          wire3.list(
              "Value",
              "item_second_" + wire3.index,
              52878,
              wire4 -> {
                wire4.string("Key");
                wire4.i32("Value");
              });
        });
  }

  private static void visitChangedQuests(NativeWireCodec.Wire wire) {
    wire.string("PlayerId");
    wire.objects(
        "ChangedQuests",
        "Apple::Protocol::FromServer::QuestSystem::ChangedQuestType",
        wire6 -> {
          wire6.string("QuestId");
          long u32 = wire6.u32("State");
          wire6.u32("ConditionType");
          if (u32 == 1L || u32 == 3L) {
            wire6.object(
                "AcceptState",
                "AcceptState",
                hash("Apple::ActiveCondition"),
                QuestStateNativeCodec::activeCondition);
          }

          if (u32 == 3L) {
            wire6.objects(
                "Changes",
                "Apple::Protocol::FromServer::QuestSystem::ChangeType",
                QuestStateNativeCodec::change);
          }

          if (u32 == 4L) {
            wire6.date("CompletedTime");
          }
        });
    wire.bool8("IsDirectClear");
  }

  private static void change(NativeWireCodec.Wire wire) {
    for (String text :
        List.of(
            "ChangedId",
            "ChangedSubId",
            "MatchingNpcType",
            "MatchingNpcKey",
            "MatchingModeType",
            "MatchingTargetType",
            "MatchingTargetKey",
            "MatchingPlayerType",
            "MatchingPlayerKey")) {
      wire.string(text);
    }

    wire.i32("Count");
    wire.u32("FullCount");
  }

  static void activeCondition(NativeWireCodec.Wire wire) {
    wire.string("Id");
    wire.u32("Conditions");
    wire.bool8("Completable");
    wire.bool8("IsImmediateCompletable");
    wire.object(
        "RemainCondition",
        "RemainCondition",
        hash("Apple::ActiveCondition::RemainConditionInfo"),
        QuestStateNativeCodec::remainCondition);
    wire.u64("OidActiveCondition");
  }

  private static void remainCondition(NativeWireCodec.Wire wire) {
    visitUseAndHuntConditions(wire);
    visitPvpAndEquipmentConditions(wire);
    visitStatusAndActivityConditions(wire);
    visitStageAndAutoBattleConditions(wire);
  }

  private static void visitUseAndHuntConditions(NativeWireCodec.Wire wire) {
    wire.objects(
        "RemainUseItems",
        "Apple::ActiveCondition::RemainUseItemInfo",
        inputWire -> {
          inputWire.string("ItemId");
          inputWire.objects(
              "UsingItemAreas",
              "pair",
              localWire -> {
                localWire.string("Key");
                localWire.list("Value", "value", 14652, wire2 -> wire2.string("Value"));
              });
          inputWire.i32("Count");
          inputWire.u32("UseEffect");
        });
    wire.objects(
        "RemainKillNpcInfos",
        "Apple::ActiveCondition::RemainNpcCondition",
        wire3 -> {
          wire3.string("Type");
          wire3.string("Key");

          for (String text :
              List.of(
                  "Value",
                  "BackAttackCount",
                  "SpecialAttackUseCount",
                  "DeadlySkillUseCount",
                  "SummonNpcHuntingCount")) {
            wire3.u32(text);
          }

          wire3.objects(
              "SkillUsageCounts",
              "pair",
              wire4 -> {
                wire4.string("Key");
                wire4.i32("Value");
              });
          wire3.strings("Stages");
          wire3.list(
              "NpcKillBySkill",
              52878,
              wire5 -> {
                wire5.string("Key");
                wire5.string("Value");
              });
        });
  }

  private static void visitPvpAndEquipmentConditions(NativeWireCodec.Wire wire) {
    wire.objects(
        "RemainPvpConditions",
        "Apple::ActiveCondition::RemainPvpConditionInfo",
        wire6 -> {
          for (String currentText :
              List.of("ModeType", "TargetType", "TargetKey", "PlayerType", "PlayerKey")) {
            wire6.string(currentText);
          }

          for (String localText :
              List.of(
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
                  "MvpCount")) {
            wire6.i32(localText);
          }

          wire6.bool8("IsSingleRoom");
          wire6.bool8("IsSingleGame");
        });
    wire.strings("RemainStageIds");
    wire.objects(
        "RemainEnhance",
        "Apple::ActiveCondition::RemainEnhanceItemInfo",
        wire7 -> {
          wire7.string("ItemId");
          wire7.node(
              "GradeRange",
              wire8 -> {
                wire8.i32("X");
                wire8.i32("Y");
              });
          wire7.i32("EnhanceLevel");
        });
    wire.objects(
        "RemainEquips",
        "Apple::ActiveCondition::RemainEquipItemInfo",
        wire9 -> {
          wire9.string("EquipPart");
          wire9.i32("Grade");
          wire9.i32("EnhanceLevel");
          wire9.string("EquipTab");
          wire9.bool8("IsCheckUpgraded");
        });
  }

  private static void visitStatusAndActivityConditions(NativeWireCodec.Wire wire) {
    wire.list(
        "RemainStatus",
        52878,
        wire10 -> {
          wire10.u32("Key");
          wire10.f64("Value");
        });
    wire.objects(
        "RemainBuffs",
        "Apple::ActiveCondition::RemainBuffConditionInfo",
        wire11 -> {
          wire11.string("BuffId");
          wire11.i32("BuffCount");
        });
    wire.objects(
        "RemainGeneralConditions",
        "Apple::ActiveCondition::RemainGeneralConditionInfo",
        wire12 -> {
          wire12.i32("SuitableStageClearCount");
          wire12.i32("UseFatigue");
          wire12.i32("CatchingFishCount");
        });
    wire.objects(
        "RemainGuildSiegeConditions",
        "Apple::ActiveCondition::RemainGuildSiegeConditionInfo",
        wire13 -> wire13.i32("DonateGuildSiegeMedalCount"));
    wire.objects(
        "RemainRaidConditions",
        "Apple::ActiveCondition::RemainRaidConditionInfo",
        wire14 -> {
          wire14.string("RegionId");
          wire14.i32("StepNumber");
          wire14.i32("ClearCount");
        });
    wire.object(
        "RemainItemTransform",
        "RemainItemTransform",
        hash("Apple::ActiveCondition::RemainItemTransformInfo"),
        wire15 -> {
          for (String text2 :
              List.of(
                  "InheritEnhanceCount",
                  "OverrideItemBaseStatusCount",
                  "ItemBaseStatusChangeCount",
                  "UseRuneCount",
                  "UseDestroyPreventItemCount",
                  "AttemptEnhanceCount")) {
            wire15.i32(text2);
          }
        });
  }

  private static void visitStageAndAutoBattleConditions(NativeWireCodec.Wire wire) {
    wire.list(
        "RemainStageConditions",
        52878,
        wire16 -> {
          wire16.string("Key");
          wire16.object(
              "Value",
              "item_second_" + wire16.index,
              hash("Apple::ActiveCondition::RemainStageConditionInfo"),
              wire17 -> {
                wire17.string("StageId");
                wire17.i32("ClearCount");
                wire17.i32("EnterCount");
              });
        });
    wire.objects(
        "RemainAutoBattleConditions",
        "Apple::ActiveCondition::RemainAutoBattleConditionInfo",
        wire18 -> {
          wire18.i32("WinCount");
          wire18.i32("ContinuousWinCount");
          wire18.i32("PlayCount");
        });
  }
}

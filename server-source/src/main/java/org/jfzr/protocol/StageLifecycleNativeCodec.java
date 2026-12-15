/*
 * 【模块职责】处理关卡载入参数、村庄位置、状态束、清关和选奖布局。
 * 【上游入口与下游输出】NativeWireCodec 按登记 opcode 委托；0x8D99 是载入参数，0x6AAD 携带状态束。
 * 【线程模型与不变量】包体回读按 schema 消耗完整字段；不改房间、背包或奖励账本。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增字段时同步编码和回读；用 zenith_native_journey.py 检查进图与结算。
 */
package org.jfzr.protocol;

import java.util.List;
import java.util.Map;
import java.util.Set;

public final class StageLifecycleNativeCodec {
  public static final Set<Integer> OPCODES = Set.of(36249, 40805, 47658, 62935, 3872, 27309);

  private StageLifecycleNativeCodec() {}

  public static NativeWireCodec.Decoded decode(int decodeIndex, byte[] payload) {
    if (!OPCODES.contains(decodeIndex)) {
      throw new IllegalArgumentException("Unsupported stage lifecycle opcode");
    } else {
      NativeWireCodec.Wire wire = new NativeWireCodec.Wire(payload, null);
      schema(decodeIndex, wire);
      wire.finish();
      return new NativeWireCodec.Decoded(decodeIndex, wire.values, wire.fields);
    }
  }

  public static byte[] encode(int encodeIndex, Map<String, Object> lookup) {
    if (!OPCODES.contains(encodeIndex)) {
      throw new IllegalArgumentException("Unsupported stage lifecycle opcode");
    } else {
      NativeWireCodec.Wire wire = new NativeWireCodec.Wire(null, lookup);
      schema(encodeIndex, wire);
      wire.finish();
      return wire.out.toByteArray();
    }
  }

  private static int hash(String hashKey) {
    return NativeWireCodec.hash(hashKey);
  }

  private static void schema(int schemaIndex, NativeWireCodec.Wire wire) {
    switch (schemaIndex) {
      case 3872:
        visitVillagePositions(wire);
        break;
      case 27309:
        wire.u32("ActorSerial");
        wire.list(
            "StatusBundle",
            52878,
            wire3 -> {
              wire3.u32("Key");
              wire3.string("Value");
            });
        wire.bool8("IsRevive");
        break;
      case 36249:
        visitStageLoadParameters(wire);
        break;
      case 40805:
        wire.object(
            "LoadEndInfos",
            "LoadEndInfos",
            hash("FromServer::StageSystem::StageClear::PersonalReport"),
            wire5 -> {
              wire5.bool8("UsedFatigutTicket");
              wire5.bool8("UsedStagePlayCountTicket");
              wire5.i32("StagePlayCount");
              wire5.string("UsedStagePlayCountTicketId");
            });
        break;
      case 47658:
        clear(wire);
        break;
      case 62935:
        visitStageRewardSelection(wire);
        break;
      default:
        throw new IllegalArgumentException("Unsupported stage lifecycle opcode");
    }
  }

  private static void visitVillagePositions(NativeWireCodec.Wire wire) {
    wire.objects(
        "Positions",
        "FromServer::StageSystem::VillagePositionSync::PositionData",
        inputWire -> {
          inputWire.u32("Serial");
          inputWire.node(
              "Direction",
              localWire -> {
                localWire.f32("X");
                localWire.f32("Z");
              });
          inputWire.node(
              "Position",
              wire2 -> {
                wire2.f32("X");
                wire2.f32("Y");
                wire2.f32("Z");
              });
        });
  }

  private static void visitStageLoadParameters(NativeWireCodec.Wire wire) {
    wire.u32("StageHash");
    wire.string("SectorId");
    wire.u32("Difficulty");
    wire.u32("TimeStamp");
    wire.bool8("IsRestart");
    wire.u16("SelectedRouteIndex");
    wire.u32("IntrusionType");
    wire.bool8("UsingIntrusionItem");
    wire.u32("SpecialType");
    wire.u32("ChangeStageLevel");
    wire.i32("AffixLevel");
    wire.u32("WeekDay");
    NativeItemCodec.stringFloatMap(wire, "AddStatusByQuest");
    wire.strings("RandomSectorIds");
    wire.list("RandomSelectedRoles", 14652, wire4 -> wire4.i32("Value"));
    wire.i32("ParallelMazeStep");
  }

  private static void visitStageRewardSelection(NativeWireCodec.Wire wire) {
    wire.list(
        "RewardItems",
        14652,
        wire6 ->
            wire6.object(
                "Value",
                "item_" + wire6.index,
                45978,
                wire7 -> {
                  wire7.string("Key");
                  wire7.list(
                      "Value",
                      "value",
                      14652,
                      wire8 ->
                          wire8.object(
                              "Value",
                              "item_" + wire8.index,
                              hash("Apple::StageRewardItem"),
                              StageLifecycleNativeCodec::stageRewardItem));
                }));
    wire.string("MvpPlayerId");
    wire.u32("SelectedIndex");
  }

  private static void stageRewardItem(NativeWireCodec.Wire wire) {
    wire.u32("RewardType");
    wire.constant("Item.$fieldTag", 2, (long) hash("Item"));
    wire.node("Item", NativeItemCodec::schema);
  }

  private static void clear(NativeWireCodec.Wire wire) {
    wire.f32("PlayTime");
    wire.f32("PlayTimeByServer");
    wire.i32("Score");
    wire.i32("AssistScore");
    wire.f32("AverageScore");
    wire.f32("BonusAverageScore");
    wire.i32("KillCount");
    wire.i32("GotHitCount");
    wire.i32("DeadCount");
    wire.bool8("IsPerfect");
    wire.string("Grade");
    wire.string("Medal");
    wire.string("MvpId");
    wire.object(
        "ExpReport",
        "ExpReport",
        hash("Apple::Serializable::ExpReportData"),
        inputWire -> {
          for (String text :
              List.of(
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
                  "AddByItemExp")) {
            inputWire.i32(text);
          }
        });
    wire.list(
        "SectorRewardItems",
        14652,
        localWire -> {
          localWire.constant("Value.$fieldTag", 2, (long) hash("item_" + localWire.index));
          localWire.node("Value", NativeItemCodec::schema);
        });
    wire.string("QuestMoviePath");
    wire.i32("AbilityPoint");
    wire.bool8("IsParallelMazeTimeOver");
  }
}

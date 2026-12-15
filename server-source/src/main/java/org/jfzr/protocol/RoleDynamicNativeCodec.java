/*
 * 【模块职责】维护角色动态属性的原生结构和字段解释。
 * 【上游入口与下游输出】0x3D6C 的动态段也由其他角色、场景角色和局部更新编码器复用。
 * 【线程模型与不变量】模式只处理快照；不计算战斗伤害或更新存档，数组和状态字段需按原布局。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更结构后跑 p4_feature_completion_e2e.py 与 RecoveryRegression。
 */
package org.jfzr.protocol;

import java.util.List;
import java.util.Map;

public final class RoleDynamicNativeCodec {
  public static final int OPCODE = 15724;

  private RoleDynamicNativeCodec() {}

  private static int hash(String hashKey) {
    return NativeWireCodec.hash(hashKey);
  }

  public static NativeWireCodec.Decoded decode(byte[] payload) {
    NativeWireCodec.Wire wire = new NativeWireCodec.Wire(payload, null);
    partial(wire);
    wire.finish();
    return new NativeWireCodec.Decoded(15724, wire.values, wire.fields);
  }

  public static byte[] encode(Map<String, Object> lookup) {
    NativeWireCodec.Wire wire = new NativeWireCodec.Wire(null, lookup);
    partial(wire);
    wire.finish();
    return wire.out.toByteArray();
  }

  private static void partial(NativeWireCodec.Wire wire) {
    wire.string("AccountId");
    wire.string("PlayerId");
    wire.object(
        "DynamicInfo",
        "DynamicInfo",
        hash("Apple::DynamicPlayerInfo"),
        RoleDynamicNativeCodec::schema);
  }

  static void empty(NativeWireCodec.Wire wire, String emptyKey, int emptyIndex) {
    NativeItemCodec.empty(wire, emptyKey, emptyIndex);
  }

  static void ints(NativeWireCodec.Wire wire, String... parts) {
    for (String text : parts) {
      wire.i32(text);
    }
  }

  static void bools(NativeWireCodec.Wire wire, String... parts) {
    for (String text : parts) {
      wire.bool8(text);
    }
  }

  static void vector(NativeWireCodec.Wire wire, String vectorKey) {
    wire.list(vectorKey, 14652, inputWire -> inputWire.i32("Value"));
  }

  static void intMap(NativeWireCodec.Wire wire, String intMapKey) {
    wire.list(
        intMapKey,
        52878,
        inputWire -> {
          inputWire.i32("Key");
          inputWire.i32("Value");
        });
  }

  static void boolMap(NativeWireCodec.Wire wire, String boolMapKey) {
    wire.list(
        boolMapKey,
        52878,
        inputWire -> {
          inputWire.i32("Key");
          inputWire.bool8("Value");
        });
  }

  static void vectorMap(NativeWireCodec.Wire wire, String vectorMapKey) {
    wire.list(
        vectorMapKey,
        52878,
        inputWire -> {
          inputWire.i32("Key");
          inputWire.list(
              "Value",
              "item_second_" + inputWire.index,
              14652,
              localWire -> localWire.i32("Value"));
        });
  }

  static void schema(NativeWireCodec.Wire wire) {
    visitLevelAndLoginState(wire);
    visitPvpAttendanceAndGuild(wire);
    visitSkillResourcesAndVillageRewards(wire);
    visitNightmareAndPassiveActivity(wire);
    visitArenaEnhancementAndMissions(wire);
    visitMazeAffixesAndAppearance(wire);
  }

  private static void visitLevelAndLoginState(NativeWireCodec.Wire wire) {
    ints(wire, "GameLv", "GameXp", "Gold", "FriendPoint");
    wire.bool8("FriendApplyDenyOption");
    ints(
        wire,
        "ResurrectionStoneCount_Event",
        "ResurrectionStoneCount_PcCafe",
        "ResurrectionStoneCount_Vip",
        "ResurrectionStoneCount_Daily",
        "ResurrectionStoneCount",
        "TalentLv",
        "Fatigue",
        "EventFatigue",
        "PremiumFatigue",
        "MembershipFatigue",
        "SpentFatigue",
        "SlotIndex",
        "TierAttackPower");
    wire.string("RecentBaseVillageId");
    wire.date("ResetDaily");
    wire.i32("PlayingSecondsFromLevelUp");
    wire.date("PlayerSelectTime");
    wire.date("LastUpdateTime");
    wire.string("AasState");
  }

  private static void visitPvpAttendanceAndGuild(NativeWireCodec.Wire wire) {
    wire.list(
        "PvpRecordInfos",
        52878,
        inputWire -> {
          inputWire.i32("Key");
          inputWire.object(
              "Value",
              "item_second_" + inputWire.index,
              hash("Apple::PvpRecordInfo"),
              localWire -> ints(localWire, "WinCount", "LoseCount"));
        });
    wire.object(
        "PvpGradeInfo",
        "PvpGradeInfo",
        hash("Apple::PvpGradeInfo"),
        wire2 -> ints(wire2, "PvpGradeNumber", "BattlePoint", "BattlePointOnline"));
    wire.date("EloMatchingBlockExpiration");
    wire.bool8("EnableInventoryLock");
    wire.date("PrevAttendTime");
    ints(
        wire,
        "ContinuousAttendCount",
        "AttendRoulettePosition",
        "PlayedTimeOnTheStage",
        "SpendFatigueOnTheStage",
        "DailyPlayingSecondsInKeepConnectionEvent",
        "DailyPlayingSecondsInKeepConnectionEvent_PcCafe",
        "StackPlayingSecondsInKeepConnectionEvent_PcCafe",
        "StackPlayingSecondsInKeepConnectionEvent");
    wire.date("StackKeepConnectionUpdateTime");
    wire.u64("OidGuild");
    wire.string("GradeInGuild");
    wire.string("NoviceGuildJoin");
    wire.list("ProjectileOverrideIdByItem", 14652, wire3 -> wire3.u32("Value"));
    bools(wire, "IsPcCafe", "IsVip", "IsAwaken");
    wire.u16("SelectedSkillTabIndex");
    wire.bool8("IsExtendSkillTab");
  }

  private static void visitSkillResourcesAndVillageRewards(NativeWireCodec.Wire wire) {
    for (String text : List.of("GameSps", "AwakeningPoints", "GameOverClockSps")) {
      vector(wire, text);
    }

    for (String currentText :
        List.of(
            "BlockExpiration",
            "BlockChatExpiration",
            "BlockItemTransferExpiration",
            "BlockSendMailExpiration",
            "BlockStageExpiration")) {
      wire.date(currentText);
    }

    bools(wire, "IsPvpAwaiting", "IsRequiredSkillReset");
    vectorMap(wire, "UnlockedEquipSlotList");
    NativeItemCodec.stringFloatMap(wire, "PartyIntrusionProbabilites");
    ints(wire, "MonsterWavePoint", "InventoryExpandLevel");
    wire.object(
        "EventInfo",
        "EventInfo",
        hash("Apple::DynamicPlayerInfo::EventPlayerInfo"),
        wire4 -> {
          wire4.bool8("IsBurningFatigue");
          ints(
              wire4,
              "KeypushMiniGamePlayCount",
              "KeypushMiniGameHighestScore",
              "GachaBoardResetCount");
          empty(wire4, "KripetEvolveInfos", 52878);
        });
    wire.i64("VillageDps");
    wire.i64("MaxVillageDps");
    wire.i32("VillageBaseStatusValue");
    wire.list(
        "ReceiveDpsRankRewardDateTimes",
        52878,
        wire5 -> {
          wire5.i32("Key");
          wire5.object(
              "Value",
              "item_second_" + wire5.index,
              hash("Apple::DateTime"),
              wire6 -> wire6.i64("Microseconds"));
        });
    wire.i32("ParkingVillageCount");
    wire.string("AutoConsumePetFoodId");
    wire.list(
        "DpsStageInfos",
        52878,
        wire7 -> {
          wire7.u32("Key");
          wire7.i64("Value");
        });
    wire.date("ReceiveDpsStageRankRewardDateTime");
  }

  private static void visitNightmareAndPassiveActivity(NativeWireCodec.Wire wire) {
    wire.object(
        "NightmareStageSpecificInfo",
        "NightmareStageSpecificInfo",
        hash("Apple::NightmareStageSpecificInfo"),
        wire8 -> ints(wire8, "ClearFloorNumber", "RetryCount"));
    wire.i32("EventPresentGauge");
    empty(wire, "EventPresentReadyInfos", 52878);
    wire.i32("ImprintingCoinCount");
    wire.f32("Viability");
    bools(wire, "IsAllowDisplayPlayerInfo", "DisableWeaponInVillage");
    boolMap(wire, "HiddenEquipments");
    wire.object(
        "AutoHunting",
        "AutoHunting",
        hash("Apple::AutoHuntingInfo"),
        wire9 -> {
          wire9.string("RegionId");
          wire9.i32("HuntingTimeMin");
          wire9.date("StartTime");
          wire9.i32("StepLevel");
        });
    boolMap(wire, "CheckFatigueSeedGift");
    bools(wire, "IsJumpingCharacter", "IsOvercome");
    ints(
        wire,
        "Pet2StatusPercentage",
        "ShopNpcIntrusionRenewalCount",
        "ShopNpcIntrusionSpentFatigue",
        "ShopNpcIntrusionSpentFatigueParty",
        "ShopNpcIntrusionAddedProbabilityByItem",
        "BuildingFloorCount");
    vector(wire, "BuildingEventRewardFloors");
  }

  private static void visitArenaEnhancementAndMissions(NativeWireCodec.Wire wire) {
    wire.object(
        "ArenaStageSpecificInfo",
        "ArenaStageSpecificInfo",
        hash("Apple::ArenaStageSpecificInfo"),
        wire10 -> {
          ints(
              wire10,
              "LastSectorClearTime",
              "ClearFloorNumber",
              "StartedFloorNumber",
              "OneTimeRewardSectorWhenStarted",
              "OneTimeRewardSector");
          wire10.bool8("NeedNewArenaInfo");
          wire10.date("LastPenaltyTime");
          wire10.date("LastPlayTime");
          wire10.u32("SectorChangeType");
        });
    wire.object(
        "EnhancePointInfo",
        "EnhancePointInfo",
        hash("Apple::EnhancePointInfo"),
        wire11 -> {
          ints(wire11, "EnhancePoint", "ExpirationEnhancePoint");
          wire11.date("ExpireTime");
        });

    for (String localText : List.of("PrevPreventLeaving", "CurrentPreventLeaving")) {
      wire.object(
          localText, localText, hash("Apple::PreventLeaving"), RoleDynamicNativeCodec::prevention);
    }

    for (String text2 : List.of("ItemDropRate", "MonsterKillXpRate", "StageClearXpRate")) {
      wire.f32(text2);
    }

    wire.u32("StaminaStep");
    wire.object(
        "SpecialTimeAttackMission",
        "SpecialTimeAttackMission",
        hash("Apple::SpecialTimeAttackMissionInfo"),
        wire12 -> {
          wire12.string("TimeAttackId");
          wire12.i32("SpentFatigue");
          bools(wire12, "IsComplete", "IsReward");
          wire12.date("EndTime");
          wire12.date("CompletedTime");
        });
    empty(wire, "PartyMiniGameCountInfoList", 52878);
    wire.i32("ExpSupportPoint");
    wire.date("ExpSupportReceiveRewardTime");
    ints(wire, "ExpSupportRewardItemReceivedCount", "ExpSupportRewardItemReceivableCount");
    empty(wire, "RaidPlayCountList", 52878);
    wire.string("RecentVillageSectorId");
  }

  private static void visitMazeAffixesAndAppearance(NativeWireCodec.Wire wire) {
    wire.list(
        "ParallelMazeInfos",
        52878,
        wire13 -> {
          wire13.i32("Key");
          wire13.object(
              "Value",
              "item_second_" + wire13.index,
              hash("Apple::DynamicPlayerInfo::ParallelMazeInfo"),
              wire14 -> ints(wire14, "MaxClearStep", "AbilityPoint"));
        });
    wire.list(
        "EquipAbilities",
        52878,
        wire15 -> {
          wire15.i32("Key");
          wire15.u32("Value");
        });
    intMap(wire, "GaugePoints");
    wire.i32("LevelUpRewardPoint");
    wire.object(
        "AffixBoard",
        "AffixBoard",
        hash("Apple::AffixBoardInfo"),
        wire16 -> {
          bools(
              wire16,
              "IsFixed",
              "IsReceiveBothJackpot",
              "IsReceiveStageJackpot",
              "IsReceiveLevelJackpot");
          ints(wire16, "RerollCount", "RewardRerollCount");
          wire16.date("UpdateTime");
        });
    vector(wire, "ReceivedLevelRewards");
    wire.date("LastReceivedDailyLevelUpRewardTime");
    wire.i32("PlantPremiumSlotCount");
    wire.object(
        "AppearanceChangeSlot",
        "AppearanceChangeSlot",
        hash("Apple::AppearanceChangeSlotInfo"),
        wire17 -> {
          wire17.u32("Type");
          wire17.string("Id");
          wire17.date("ExpireTime");
          bools(wire17, "IsActive", "IgnoreCoolDown");
        });
    wire.i32("AvatarQuickSlotPremiumCount");
    wire.date("AvatarQuickSlotCoolTime");
    wire.object(
        "PetExplorationInfo",
        "PetExplorationInfo",
        hash("Apple::PetExplorationInfo"),
        wire18 -> {
          wire18.u64("ItemSerial");
          wire18.u32("PetHash");
          wire18.i32("Level");
          wire18.date("CompleteTime");
          wire18.bool8("IsRepeat");
        });
  }

  private static void prevention(NativeWireCodec.Wire wire) {
    ints(
        wire,
        "TotalPoint",
        "ConnectActivityPoint",
        "SpentFatigue",
        "SpecificStageActivityPoint",
        "NonBattleActivityPoint");
    bools(
        wire,
        "IsTodayConnection",
        "IsTodayFishing",
        "IsTodayAutoHunting",
        "IsTodayUseMarket",
        "IsTodayEnhance");
    wire.date("StartTime");
    wire.date("EndTime");
  }
}

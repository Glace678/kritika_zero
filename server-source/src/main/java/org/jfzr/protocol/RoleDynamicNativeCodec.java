package org.jfzr.protocol;

import java.util.List;
import java.util.Map;

public final class RoleDynamicNativeCodec {
  public static final int OPCODE = 15724;

  private RoleDynamicNativeCodec() {
  }

  private static int hash(String var0) {
    return NativeWireCodec.hash(var0);
  }

  public static NativeWireCodec.Decoded decode(byte[] var0) {
    NativeWireCodec.Wire var1 = new NativeWireCodec.Wire(var0, null);
    partial(var1);
    var1.finish();
    return new NativeWireCodec.Decoded(15724, var1.values, var1.fields);
  }

  public static byte[] encode(Map<String, Object> var0) {
    NativeWireCodec.Wire var1 = new NativeWireCodec.Wire(null, var0);
    partial(var1);
    var1.finish();
    return var1.out.toByteArray();
  }

  private static void partial(NativeWireCodec.Wire var0) {
    var0.string("AccountId");
    var0.string("PlayerId");
    var0.object("DynamicInfo", "DynamicInfo", hash("Apple::DynamicPlayerInfo"), RoleDynamicNativeCodec::schema);
  }

  static void empty(NativeWireCodec.Wire var0, String var1, int var2) {
    NativeItemCodec.empty(var0, var1, var2);
  }

  static void ints(NativeWireCodec.Wire var0, String... var1) {
    for (String var5 : var1) {
      var0.i32(var5);
    }
  }

  static void bools(NativeWireCodec.Wire var0, String... var1) {
    for (String var5 : var1) {
      var0.bool8(var5);
    }
  }

  static void vector(NativeWireCodec.Wire var0, String var1) {
    var0.list(var1, 14652, var0x -> var0x.i32("Value"));
  }

  static void intMap(NativeWireCodec.Wire var0, String var1) {
    var0.list(var1, 52878, var0x -> {
      var0x.i32("Key");
      var0x.i32("Value");
    });
  }

  static void boolMap(NativeWireCodec.Wire var0, String var1) {
    var0.list(var1, 52878, var0x -> {
      var0x.i32("Key");
      var0x.bool8("Value");
    });
  }

  static void vectorMap(NativeWireCodec.Wire var0, String var1) {
    var0.list(var1, 52878, var0x -> {
      var0x.i32("Key");
      var0x.list("Value", "item_second_" + var0x.index, 14652, var0xx -> var0xx.i32("Value"));
    });
  }

  static void schema(NativeWireCodec.Wire var0) {
    ints(var0, "GameLv", "GameXp", "Gold", "FriendPoint");
    var0.bool8("FriendApplyDenyOption");
    ints(
      var0,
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
      "TierAttackPower"
    );
    var0.string("RecentBaseVillageId");
    var0.date("ResetDaily");
    var0.i32("PlayingSecondsFromLevelUp");
    var0.date("PlayerSelectTime");
    var0.date("LastUpdateTime");
    var0.string("AasState");
    var0.list("PvpRecordInfos", 52878, var0x -> {
      var0x.i32("Key");
      var0x.object("Value", "item_second_" + var0x.index, hash("Apple::PvpRecordInfo"), var0xx -> ints(var0xx, "WinCount", "LoseCount"));
    });
    var0.object("PvpGradeInfo", "PvpGradeInfo", hash("Apple::PvpGradeInfo"), var0x -> ints(var0x, "PvpGradeNumber", "BattlePoint", "BattlePointOnline"));
    var0.date("EloMatchingBlockExpiration");
    var0.bool8("EnableInventoryLock");
    var0.date("PrevAttendTime");
    ints(
      var0,
      "ContinuousAttendCount",
      "AttendRoulettePosition",
      "PlayedTimeOnTheStage",
      "SpendFatigueOnTheStage",
      "DailyPlayingSecondsInKeepConnectionEvent",
      "DailyPlayingSecondsInKeepConnectionEvent_PcCafe",
      "StackPlayingSecondsInKeepConnectionEvent_PcCafe",
      "StackPlayingSecondsInKeepConnectionEvent"
    );
    var0.date("StackKeepConnectionUpdateTime");
    var0.u64("OidGuild");
    var0.string("GradeInGuild");
    var0.string("NoviceGuildJoin");
    var0.list("ProjectileOverrideIdByItem", 14652, var0x -> var0x.u32("Value"));
    bools(var0, "IsPcCafe", "IsVip", "IsAwaken");
    var0.u16("SelectedSkillTabIndex");
    var0.bool8("IsExtendSkillTab");

    for (String var2 : List.of("GameSps", "AwakeningPoints", "GameOverClockSps")) {
      vector(var0, var2);
    }

    for (String var6 : List.of("BlockExpiration", "BlockChatExpiration", "BlockItemTransferExpiration", "BlockSendMailExpiration", "BlockStageExpiration")) {
      var0.date(var6);
    }

    bools(var0, "IsPvpAwaiting", "IsRequiredSkillReset");
    vectorMap(var0, "UnlockedEquipSlotList");
    NativeItemCodec.stringFloatMap(var0, "PartyIntrusionProbabilites");
    ints(var0, "MonsterWavePoint", "InventoryExpandLevel");
    var0.object("EventInfo", "EventInfo", hash("Apple::DynamicPlayerInfo::EventPlayerInfo"), var0x -> {
      var0x.bool8("IsBurningFatigue");
      ints(var0x, "KeypushMiniGamePlayCount", "KeypushMiniGameHighestScore", "GachaBoardResetCount");
      empty(var0x, "KripetEvolveInfos", 52878);
    });
    var0.i64("VillageDps");
    var0.i64("MaxVillageDps");
    var0.i32("VillageBaseStatusValue");
    var0.list("ReceiveDpsRankRewardDateTimes", 52878, var0x -> {
      var0x.i32("Key");
      var0x.object("Value", "item_second_" + var0x.index, hash("Apple::DateTime"), var0xx -> var0xx.i64("Microseconds"));
    });
    var0.i32("ParkingVillageCount");
    var0.string("AutoConsumePetFoodId");
    var0.list("DpsStageInfos", 52878, var0x -> {
      var0x.u32("Key");
      var0x.i64("Value");
    });
    var0.date("ReceiveDpsStageRankRewardDateTime");
    var0.object(
      "NightmareStageSpecificInfo",
      "NightmareStageSpecificInfo",
      hash("Apple::NightmareStageSpecificInfo"),
      var0x -> ints(var0x, "ClearFloorNumber", "RetryCount")
    );
    var0.i32("EventPresentGauge");
    empty(var0, "EventPresentReadyInfos", 52878);
    var0.i32("ImprintingCoinCount");
    var0.f32("Viability");
    bools(var0, "IsAllowDisplayPlayerInfo", "DisableWeaponInVillage");
    boolMap(var0, "HiddenEquipments");
    var0.object("AutoHunting", "AutoHunting", hash("Apple::AutoHuntingInfo"), var0x -> {
      var0x.string("RegionId");
      var0x.i32("HuntingTimeMin");
      var0x.date("StartTime");
      var0x.i32("StepLevel");
    });
    boolMap(var0, "CheckFatigueSeedGift");
    bools(var0, "IsJumpingCharacter", "IsOvercome");
    ints(
      var0,
      "Pet2StatusPercentage",
      "ShopNpcIntrusionRenewalCount",
      "ShopNpcIntrusionSpentFatigue",
      "ShopNpcIntrusionSpentFatigueParty",
      "ShopNpcIntrusionAddedProbabilityByItem",
      "BuildingFloorCount"
    );
    vector(var0, "BuildingEventRewardFloors");
    var0.object("ArenaStageSpecificInfo", "ArenaStageSpecificInfo", hash("Apple::ArenaStageSpecificInfo"), var0x -> {
      ints(var0x, "LastSectorClearTime", "ClearFloorNumber", "StartedFloorNumber", "OneTimeRewardSectorWhenStarted", "OneTimeRewardSector");
      var0x.bool8("NeedNewArenaInfo");
      var0x.date("LastPenaltyTime");
      var0x.date("LastPlayTime");
      var0x.u32("SectorChangeType");
    });
    var0.object("EnhancePointInfo", "EnhancePointInfo", hash("Apple::EnhancePointInfo"), var0x -> {
      ints(var0x, "EnhancePoint", "ExpirationEnhancePoint");
      var0x.date("ExpireTime");
    });

    for (String var7 : List.of("PrevPreventLeaving", "CurrentPreventLeaving")) {
      var0.object(var7, var7, hash("Apple::PreventLeaving"), RoleDynamicNativeCodec::prevention);
    }

    for (String var8 : List.of("ItemDropRate", "MonsterKillXpRate", "StageClearXpRate")) {
      var0.f32(var8);
    }

    var0.u32("StaminaStep");
    var0.object("SpecialTimeAttackMission", "SpecialTimeAttackMission", hash("Apple::SpecialTimeAttackMissionInfo"), var0x -> {
      var0x.string("TimeAttackId");
      var0x.i32("SpentFatigue");
      bools(var0x, "IsComplete", "IsReward");
      var0x.date("EndTime");
      var0x.date("CompletedTime");
    });
    empty(var0, "PartyMiniGameCountInfoList", 52878);
    var0.i32("ExpSupportPoint");
    var0.date("ExpSupportReceiveRewardTime");
    ints(var0, "ExpSupportRewardItemReceivedCount", "ExpSupportRewardItemReceivableCount");
    empty(var0, "RaidPlayCountList", 52878);
    var0.string("RecentVillageSectorId");
    var0.list(
      "ParallelMazeInfos",
      52878,
      var0x -> {
        var0x.i32("Key");
        var0x.object(
          "Value", "item_second_" + var0x.index, hash("Apple::DynamicPlayerInfo::ParallelMazeInfo"), var0xx -> ints(var0xx, "MaxClearStep", "AbilityPoint")
        );
      }
    );
    var0.list("EquipAbilities", 52878, var0x -> {
      var0x.i32("Key");
      var0x.u32("Value");
    });
    intMap(var0, "GaugePoints");
    var0.i32("LevelUpRewardPoint");
    var0.object("AffixBoard", "AffixBoard", hash("Apple::AffixBoardInfo"), var0x -> {
      bools(var0x, "IsFixed", "IsReceiveBothJackpot", "IsReceiveStageJackpot", "IsReceiveLevelJackpot");
      ints(var0x, "RerollCount", "RewardRerollCount");
      var0x.date("UpdateTime");
    });
    vector(var0, "ReceivedLevelRewards");
    var0.date("LastReceivedDailyLevelUpRewardTime");
    var0.i32("PlantPremiumSlotCount");
    var0.object("AppearanceChangeSlot", "AppearanceChangeSlot", hash("Apple::AppearanceChangeSlotInfo"), var0x -> {
      var0x.u32("Type");
      var0x.string("Id");
      var0x.date("ExpireTime");
      bools(var0x, "IsActive", "IgnoreCoolDown");
    });
    var0.i32("AvatarQuickSlotPremiumCount");
    var0.date("AvatarQuickSlotCoolTime");
    var0.object("PetExplorationInfo", "PetExplorationInfo", hash("Apple::PetExplorationInfo"), var0x -> {
      var0x.u64("ItemSerial");
      var0x.u32("PetHash");
      var0x.i32("Level");
      var0x.date("CompleteTime");
      var0x.bool8("IsRepeat");
    });
  }

  private static void prevention(NativeWireCodec.Wire var0) {
    ints(var0, "TotalPoint", "ConnectActivityPoint", "SpentFatigue", "SpecificStageActivityPoint", "NonBattleActivityPoint");
    bools(var0, "IsTodayConnection", "IsTodayFishing", "IsTodayAutoHunting", "IsTodayUseMarket", "IsTodayEnhance");
    var0.date("StartTime");
    var0.date("EndTime");
  }
}

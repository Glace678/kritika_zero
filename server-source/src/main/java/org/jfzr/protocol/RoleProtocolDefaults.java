package org.jfzr.protocol;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class RoleProtocolDefaults {
  private RoleProtocolDefaults() {
  }

  public static List<Integer> equipmentGroupSlots() {
    return List.of(22, 15, 15, 20);
  }

  public static List<Integer> skillSetKeys() {
    return List.of(0, 1, 8, 9);
  }

  public static List<Map<String, Object>> emptySelectedTitles() {
    ArrayList var0 = new ArrayList();

    for (int var1 = 0; var1 < 5; var1++) {
      var0.add(map("Value", map("TitleId", "")));
    }

    return var0;
  }

  public static List<Map<String, Object>> emptySelectedTitleIds() {
    ArrayList var0 = new ArrayList();

    for (int var1 = 0; var1 < 5; var1++) {
      var0.add(map("Value", ""));
    }

    return var0;
  }

  public static long micros(LocalDateTime var0) {
    return ChronoUnit.MICROS.between(LocalDateTime.of(1400, 1, 1, 0, 0), var0);
  }

  public static Map<String, Object> map(Object... var0) {
    LinkedHashMap var1 = new LinkedHashMap();

    for (byte var2 = 0; var2 < var0.length; var2 += 2) {
      var1.put((String)var0[var2], var0[var2 + 1]);
    }

    return var1;
  }

  private static void numbers(Map<String, Object> var0, long var1, String... var3) {
    for (String var7 : var3) {
      var0.put(var7, var1);
    }
  }

  private static void empties(Map<String, Object> var0, String... var1) {
    for (String var5 : var1) {
      var0.put(var5, List.of());
    }
  }

  private static List<Map<String, Object>> twoZeroes() {
    return List.of(map("Value", 0L), map("Value", 0L));
  }

  public static Map<String, Object> dynamic() {
    long var0 = micros(LocalDateTime.of(1900, 1, 1, 0, 0));
    Map var2 = map(
      "GameLv",
      1L,
      "RecentBaseVillageId",
      "",
      "AasState",
      "UNMANAGED",
      "GradeInGuild",
      "UNKNOWN",
      "NoviceGuildJoin",
      "NONE",
      "AutoConsumePetFoodId",
      "",
      "RecentVillageSectorId",
      ""
    );
    numbers(
      var2,
      0L,
      "GameXp",
      "Gold",
      "FriendPoint",
      "FriendApplyDenyOption",
      "ResurrectionStoneCount_Event",
      "ResurrectionStoneCount_PcCafe",
      "ResurrectionStoneCount_Daily",
      "ResurrectionStoneCount",
      "TalentLv",
      "Fatigue",
      "EventFatigue",
      "PremiumFatigue",
      "SpentFatigue",
      "SlotIndex",
      "TierAttackPower",
      "PlayingSecondsFromLevelUp",
      "ContinuousAttendCount",
      "PlayedTimeOnTheStage",
      "SpendFatigueOnTheStage",
      "DailyPlayingSecondsInKeepConnectionEvent",
      "DailyPlayingSecondsInKeepConnectionEvent_PcCafe",
      "StackPlayingSecondsInKeepConnectionEvent_PcCafe",
      "StackPlayingSecondsInKeepConnectionEvent",
      "OidGuild",
      "IsPcCafe",
      "IsVip",
      "IsAwaken",
      "SelectedSkillTabIndex",
      "IsExtendSkillTab",
      "IsPvpAwaiting",
      "IsRequiredSkillReset",
      "InventoryExpandLevel",
      "VillageDps",
      "MaxVillageDps",
      "VillageBaseStatusValue",
      "ParkingVillageCount",
      "EventPresentGauge",
      "ImprintingCoinCount",
      "DisableWeaponInVillage",
      "IsJumpingCharacter",
      "IsOvercome",
      "Pet2StatusPercentage",
      "ShopNpcIntrusionRenewalCount",
      "ShopNpcIntrusionSpentFatigue",
      "ShopNpcIntrusionSpentFatigueParty",
      "ShopNpcIntrusionAddedProbabilityByItem",
      "BuildingFloorCount",
      "ExpSupportPoint",
      "ExpSupportRewardItemReceivedCount",
      "ExpSupportRewardItemReceivableCount",
      "LevelUpRewardPoint",
      "PlantPremiumSlotCount",
      "AvatarQuickSlotPremiumCount"
    );
    numbers(var2, -1L, "ResurrectionStoneCount_Vip", "MembershipFatigue", "MonsterWavePoint", "AttendRoulettePosition");
    numbers(var2, 4294967295L, "StaminaStep");
    numbers(var2, 1L, "EnableInventoryLock", "IsAllowDisplayPlayerInfo");

    for (String var4 : List.of(
      "ResetDaily",
      "PlayerSelectTime",
      "LastUpdateTime",
      "EloMatchingBlockExpiration",
      "PrevAttendTime",
      "BlockExpiration",
      "BlockChatExpiration",
      "BlockItemTransferExpiration",
      "BlockSendMailExpiration",
      "BlockStageExpiration",
      "ExpSupportReceiveRewardTime"
    )) {
      var2.put(var4, 0L);
    }

    numbers(var2, var0, "StackKeepConnectionUpdateTime", "LastReceivedDailyLevelUpRewardTime", "AvatarQuickSlotCoolTime");
    var2.put("ReceiveDpsStageRankRewardDateTime", micros(LocalDateTime.of(2050, 12, 30, 0, 0)));

    for (String var6 : List.of("ItemDropRate", "MonsterKillXpRate", "StageClearXpRate")) {
      var2.put(var6, 1.0F);
    }

    var2.put("Viability", 0.0F);
    var2.put("GameSps", twoZeroes());
    var2.put("AwakeningPoints", twoZeroes());
    var2.put("GameOverClockSps", twoZeroes());
    empties(
      var2,
      "PvpRecordInfos",
      "ProjectileOverrideIdByItem",
      "UnlockedEquipSlotList",
      "PartyIntrusionProbabilites",
      "ReceiveDpsRankRewardDateTimes",
      "DpsStageInfos",
      "EventPresentReadyInfos",
      "HiddenEquipments",
      "CheckFatigueSeedGift",
      "BuildingEventRewardFloors",
      "PartyMiniGameCountInfoList",
      "RaidPlayCountList",
      "ParallelMazeInfos",
      "EquipAbilities",
      "GaugePoints",
      "ReceivedLevelRewards"
    );
    var2.put("PvpGradeInfo", map("PvpGradeNumber", -1L, "BattlePoint", -1L, "BattlePointOnline", 0L));
    var2.put(
      "EventInfo",
      map("IsBurningFatigue", 0L, "KeypushMiniGamePlayCount", 0L, "KeypushMiniGameHighestScore", 0L, "GachaBoardResetCount", 0L, "KripetEvolveInfos", List.of())
    );
    var2.put("NightmareStageSpecificInfo", map("ClearFloorNumber", -1L, "RetryCount", -1L));
    var2.put("AutoHunting", map("RegionId", "", "HuntingTimeMin", 0L, "StartTime", 0L, "StepLevel", 0L));
    var2.put(
      "ArenaStageSpecificInfo",
      map(
        "LastSectorClearTime",
        -1L,
        "ClearFloorNumber",
        -1L,
        "StartedFloorNumber",
        0L,
        "OneTimeRewardSectorWhenStarted",
        0L,
        "OneTimeRewardSector",
        -1L,
        "NeedNewArenaInfo",
        1L,
        "LastPenaltyTime",
        var0,
        "LastPlayTime",
        var0,
        "SectorChangeType",
        0L
      )
    );
    var2.put("EnhancePointInfo", map("EnhancePoint", 0L, "ExpirationEnhancePoint", 0L, "ExpireTime", var0));
    var2.put("PrevPreventLeaving", prevention());
    var2.put("CurrentPreventLeaving", prevention());
    var2.put("SpecialTimeAttackMission", map("TimeAttackId", "", "SpentFatigue", 0L, "IsComplete", 0L, "IsReward", 0L, "EndTime", 0L, "CompletedTime", 0L));
    var2.put(
      "AffixBoard",
      map(
        "IsFixed",
        1L,
        "IsReceiveBothJackpot",
        0L,
        "IsReceiveStageJackpot",
        0L,
        "IsReceiveLevelJackpot",
        0L,
        "RerollCount",
        0L,
        "RewardRerollCount",
        0L,
        "UpdateTime",
        var0
      )
    );
    var2.put(
      "AppearanceChangeSlot",
      map("Type", 4294967295L, "Id", "", "ExpireTime", micros(LocalDateTime.of(9999, 12, 31, 0, 0)), "IsActive", 0L, "IgnoreCoolDown", 0L)
    );
    var2.put("PetExplorationInfo", map("ItemSerial", 0L, "PetHash", 0L, "Level", 0L, "CompleteTime", var0, "IsRepeat", 0L));
    return var2;
  }

  private static Map<String, Object> prevention() {
    Map var0 = map();
    numbers(
      var0,
      0L,
      "TotalPoint",
      "ConnectActivityPoint",
      "SpentFatigue",
      "SpecificStageActivityPoint",
      "NonBattleActivityPoint",
      "IsTodayConnection",
      "IsTodayFishing",
      "IsTodayAutoHunting",
      "IsTodayUseMarket",
      "IsTodayEnhance",
      "StartTime",
      "EndTime"
    );
    return var0;
  }

  public static Map<String, Object> etc() {
    Map var0 = map(
      "SecondCharacterXpBonusLimitLevel",
      0L,
      "EnableSecondCharacterXpBonus",
      0L,
      "CustomizingData",
      map("CustomizingPartDatas", List.of(), "SelectedSkinColorIndex", 0L),
      "VolatileEventInfo",
      map("OnTimeEventIds", List.of(), "EffectiveEventIds", List.of())
    );
    empties(
      var0,
      "TitleSubGroupRewardStatus",
      "TitleSubGroupStepReward",
      "TitleSubGroupStepRewardEventOption",
      "Tutorials",
      "SubAvatarSlots",
      "StageLimits",
      "RecoveredFatigues",
      "VisibleAvatar",
      "DailyItemUseCounts",
      "PlayerBankItemLockInfos",
      "AvatarBankItemLockInfos",
      "StashItemLockInfos"
    );
    numbers(
      var0,
      0L,
      "MarketAccountUsage",
      "MarketCharacterUsage",
      "CashExchangeAccountUsage",
      "CashExchangeCharacterUsage",
      "MailAccountUsage",
      "MailCharacterUsage",
      "GoldTradeAccountUsage",
      "GoldTradeCharacterUsage",
      "PersonalTradeUsage",
      "ItemLockCount",
      "IsExistOldSkills"
    );
    return var0;
  }
}

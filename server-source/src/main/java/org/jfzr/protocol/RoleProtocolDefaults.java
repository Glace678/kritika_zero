/* 【模块职责】构造角色动态与其他包段的默认容器、栏位和日期。
 * 【上游入口与下游输出】RoleBusinessFrames 读取 dynamic、etc 等默认值，再合并 DAO 的角色数据。
 * 【线程模型与不变量】默认结构不是实际存档，也不赋予能力；返回容器供当前包独立填充。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改结构后跑 p4_feature_completion_e2e.py 并确认角色快照重登一致。
 */

package org.jfzr.protocol;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12EventSessionService;
import org.jfzr.feature.P12TownConvenienceService;

public final class RoleProtocolDefaults {
  private RoleProtocolDefaults() {}

  public static List<Integer> equipmentGroupSlots() {
    return List.of(22, 15, 15, 20);
  }

  public static List<Integer> skillSetKeys() {
    return List.of(0, 1, 8, 9);
  }

  public static List<Map<String, Object>> emptySelectedTitles() {
    ArrayList entries = new ArrayList();

    for (int index = 0; index < 5; index++) {
      entries.add(map("Value", map("TitleId", "")));
    }

    return entries;
  }

  public static List<Map<String, Object>> emptySelectedTitleIds() {
    ArrayList entries = new ArrayList();

    for (int index = 0; index < 5; index++) {
      entries.add(map("Value", ""));
    }

    return entries;
  }

  public static long micros(LocalDateTime localDateTime) {
    return ChronoUnit.MICROS.between(LocalDateTime.of(1400, 1, 1, 0, 0), localDateTime);
  }

  public static Map<String, Object> map(Object... arguments) {
    LinkedHashMap orderedLookup = new LinkedHashMap();

    for (byte flag = 0; flag < arguments.length; flag += 2) {
      orderedLookup.put((String) arguments[flag], arguments[flag + 1]);
    }

    return orderedLookup;
  }

  private static void numbers(Map<String, Object> lookup, long numbersId, String... parts) {
    for (String text : parts) {
      lookup.put(text, numbersId);
    }
  }

  private static void empties(Map<String, Object> lookup, String... parts) {
    for (String text : parts) {
      lookup.put(text, List.of());
    }
  }

  private static List<Map<String, Object>> twoZeroes() {
    return List.of(map("Value", 0L), map("Value", 0L));
  }

  public static long allowDisplayPlayerInfo(P12WaveStateDao stateDao, int characterId) {
    return P12EventSessionService.loadAllowDisplayPlayerInfo(stateDao, characterId) ? 1L : 0L;
  }

  public static long avatarQuickSlotPremiumCount(Database database, long characterId) {
    return P12TownConvenienceService.loadAvatarQuickSlotPremiumCount(database, characterId);
  }

  public static Map<String, Object> dynamic(P12WaveStateDao stateDao, int characterId) {
    Map<String, Object> lookup = dynamic();
    lookup.put("IsAllowDisplayPlayerInfo", allowDisplayPlayerInfo(stateDao, characterId));
    lookup.put(
        "AvatarQuickSlotPremiumCount",
        avatarQuickSlotPremiumCount(stateDao == null ? null : stateDao.database(), characterId));
    return lookup;
  }

  public static Map<String, Object> dynamic() {
    long currentMicros = micros(LocalDateTime.of(1900, 1, 1, 0, 0));
    Map lookup =
        map(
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
            "");
    addZeroedProgressionFields(lookup);
    addCounterAndClockDefaults(lookup, currentMicros);
    addSocialAndActivityDefaults(lookup);
    addArenaAndChallengeDefaults(lookup, currentMicros);
    addEquipmentAndPetDefaults(lookup, currentMicros);
    return lookup;
  }

  private static void addZeroedProgressionFields(Map<String, Object> lookup) {
    numbers(
        lookup,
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
        "AvatarQuickSlotPremiumCount");
  }

  private static void addCounterAndClockDefaults(Map<String, Object> lookup, long currentMicros) {
    numbers(
        lookup,
        -1L,
        "ResurrectionStoneCount_Vip",
        "MembershipFatigue",
        "MonsterWavePoint",
        "AttendRoulettePosition");
    numbers(lookup, 4294967295L, "StaminaStep");
    numbers(lookup, 1L, "EnableInventoryLock", "IsAllowDisplayPlayerInfo");

    for (String text :
        List.of(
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
            "ExpSupportReceiveRewardTime")) {
      lookup.put(text, 0L);
    }

    numbers(
        lookup,
        currentMicros,
        "StackKeepConnectionUpdateTime",
        "LastReceivedDailyLevelUpRewardTime",
        "AvatarQuickSlotCoolTime");
    lookup.put("ReceiveDpsStageRankRewardDateTime", micros(LocalDateTime.of(2050, 12, 30, 0, 0)));

    for (String currentText : List.of("ItemDropRate", "MonsterKillXpRate", "StageClearXpRate")) {
      lookup.put(currentText, 1.0F);
    }

    lookup.put("Viability", 0.0F);
    lookup.put("GameSps", twoZeroes());
    lookup.put("AwakeningPoints", twoZeroes());
    lookup.put("GameOverClockSps", twoZeroes());
  }

  private static void addSocialAndActivityDefaults(Map<String, Object> lookup) {
    empties(
        lookup,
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
        "ReceivedLevelRewards");
    lookup.put(
        "PvpGradeInfo", map("PvpGradeNumber", -1L, "BattlePoint", -1L, "BattlePointOnline", 0L));
    lookup.put(
        "EventInfo",
        map(
            "IsBurningFatigue",
            0L,
            "KeypushMiniGamePlayCount",
            0L,
            "KeypushMiniGameHighestScore",
            0L,
            "GachaBoardResetCount",
            0L,
            "KripetEvolveInfos",
            List.of()));
    lookup.put("NightmareStageSpecificInfo", map("ClearFloorNumber", -1L, "RetryCount", -1L));
    lookup.put(
        "AutoHunting", map("RegionId", "", "HuntingTimeMin", 0L, "StartTime", 0L, "StepLevel", 0L));
  }

  private static void addArenaAndChallengeDefaults(Map<String, Object> lookup, long currentMicros) {
    lookup.put(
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
            currentMicros,
            "LastPlayTime",
            currentMicros,
            "SectorChangeType",
            0L));
    lookup.put(
        "EnhancePointInfo",
        map("EnhancePoint", 0L, "ExpirationEnhancePoint", 0L, "ExpireTime", currentMicros));
    lookup.put("PrevPreventLeaving", prevention());
    lookup.put("CurrentPreventLeaving", prevention());
    lookup.put(
        "SpecialTimeAttackMission",
        map(
            "TimeAttackId",
            "",
            "SpentFatigue",
            0L,
            "IsComplete",
            0L,
            "IsReward",
            0L,
            "EndTime",
            0L,
            "CompletedTime",
            0L));
  }

  private static void addEquipmentAndPetDefaults(Map<String, Object> lookup, long currentMicros) {
    lookup.put(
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
            currentMicros));
    lookup.put(
        "AppearanceChangeSlot",
        map(
            "Type",
            4294967295L,
            "Id",
            "",
            "ExpireTime",
            micros(LocalDateTime.of(9999, 12, 31, 0, 0)),
            "IsActive",
            0L,
            "IgnoreCoolDown",
            0L));
    lookup.put(
        "PetExplorationInfo",
        map(
            "ItemSerial",
            0L,
            "PetHash",
            0L,
            "Level",
            0L,
            "CompleteTime",
            currentMicros,
            "IsRepeat",
            0L));
  }

  private static Map<String, Object> prevention() {
    Map lookup = map();
    numbers(
        lookup,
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
        "EndTime");
    return lookup;
  }

  public static Map<String, Object> etc() {
    Map lookup =
        map(
            "SecondCharacterXpBonusLimitLevel",
            0L,
            "EnableSecondCharacterXpBonus",
            0L,
            "CustomizingData",
            map("CustomizingPartDatas", List.of(), "SelectedSkinColorIndex", 0L),
            "VolatileEventInfo",
            map("OnTimeEventIds", List.of(), "EffectiveEventIds", List.of()));
    empties(
        lookup,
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
        "StashItemLockInfos");
    numbers(
        lookup,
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
        "IsExistOldSkills");
    return lookup;
  }
}

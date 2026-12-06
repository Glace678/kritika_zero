package org.jfzr.protocol;

import java.util.List;
import java.util.Map;

public final class RolePlayerInfoNativeCodec {
  public static final int OPCODE = 1230;

  private RolePlayerInfoNativeCodec() {
  }

  private static int hash(String var0) {
    return NativeWireCodec.hash(var0);
  }

  private static void empty(NativeWireCodec.Wire var0, String var1, int var2) {
    NativeItemCodec.empty(var0, var1, var2);
  }

  private static void ints(NativeWireCodec.Wire var0, String... var1) {
    RoleDynamicNativeCodec.ints(var0, var1);
  }

  public static NativeWireCodec.Decoded decode(byte[] var0) {
    NativeWireCodec.Wire var1 = new NativeWireCodec.Wire(var0, null);
    result(var1);
    var1.finish();
    return new NativeWireCodec.Decoded(1230, var1.values, var1.fields);
  }

  public static byte[] encode(Map<String, Object> var0) {
    NativeWireCodec.Wire var1 = new NativeWireCodec.Wire(null, var0);
    result(var1);
    var1.finish();
    return var1.out.toByteArray();
  }

  private static void result(NativeWireCodec.Wire var0) {
    long var1 = var0.u32("Result");
    var0.date("BlockExpiration");
    if (var1 == 0L) {
      var0.object("Player", "Player", hash("Apple::PlayerInfo"), RolePlayerInfoNativeCodec::schema);
    }
  }

  static void staticInfo(NativeWireCodec.Wire var0) {
    var0.string("PlayerName");
    var0.u64("PlayerSerial");
    var0.string("PlayerGender");
    var0.string("ClassType");
    var0.date("CreatedDateTime");
    var0.date("DeletedDateTime");
    var0.bool8("IsDeleted");
  }

  static void skills(NativeWireCodec.Wire var0) {
    var0.list("Skills", 52878, var0x -> {
      var0x.u32("Key");
      var0x.list("Value", "item_second_" + var0x.index, 14652, var0xx -> var0xx.object("Value", "item_" + var0xx.index, hash("Apple::Skill"), var0xxx -> {
          var0xxx.string("Id");
          var0xxx.u32("Level");
          NativeItemCodec.events(var0xxx, "EventOptions");
          var0xxx.u32("BonusPoint");
          var0xxx.u64("OidSkill");
          var0xxx.f32("BonusCooldown");
          var0xxx.i32("CatalapisConsumeCount");
          var0xxx.i16("UseOverClockPoint");
        }));
    });
  }

  static void quickSlots(NativeWireCodec.Wire var0) {
    var0.list("QuickSlots", 14652, var0x -> var0x.list("Value", "item_" + var0x.index, 52878, var0xx -> {
        var0xx.u32("Key");
        var0xx.object("Value", "item_second_" + var0xx.index, hash("Apple::QuickSlot"), var0xxx -> {
          var0xxx.string("QuickSlotType");
          var0xxx.string("Command");
        });
      }));
  }

  static void itemGroups(NativeWireCodec.Wire var0, String var1) {
    var0.list(var1, 14652, var0x -> var0x.list("Value", "item_" + var0x.index, 14652, var0xx -> {
        var0xx.constant("$fieldTag", 2, (long)hash("item_" + var0xx.index));
        var0xx.node("Item", NativeItemCodec::schema);
      }));
  }

  static void subAvatars(NativeWireCodec.Wire var0) {
    var0.list("SubAvatarSlots", 52878, var0x -> {
      var0x.i32("Key");
      var0x.list("Value", "item_second_" + var0x.index, 14652, var0xx -> var0xx.string("Value"));
    });
  }

  static void buffs(NativeWireCodec.Wire var0) {
    var0.objects("List", "Apple::BuffInstance", var0x -> {
      var0x.string("BuffId");

      for (String var2 : List.of("Level", "Serial", "CasterSerial", "CasterOwnerSerial", "TargetSerial")) {
        var0x.u32(var2);
      }

      var0x.date("EndTime");
      var0x.f32("Duration");
      var0x.u32("RandomSeed");
    });
    var0.u32("NextSerial");
  }

  static void itemEffects(NativeWireCodec.Wire var0) {
    var0.list("ItemEffectPeriods", 52878, var0x -> {
      var0x.u32("Key");
      var0x.object("Value", "item_second_" + var0x.index, hash("Apple::ItemEffectPeriodInfo"), var0xx -> {
        var0xx.u32("ItemSdbHash");
        var0xx.date("ExpirationTime");
      });
    });
  }

  static void rank(NativeWireCodec.Wire var0) {
    var0.i64("RankValue1");
    var0.i64("RankValue2");
    var0.date("LastUpdateDate");
  }

  static void daily(NativeWireCodec.Wire var0) {
    ints(var0, "DayPoint", "WeekPoint", "WeekReward", "UserResetCount");
    var0.bool8("IsWeeklyRewardReceived");
  }

  static void schema(NativeWireCodec.Wire var0) {
    var0.object("StaticInfo", "StaticInfo", hash("Apple::StaticPlayerInfo"), RolePlayerInfoNativeCodec::staticInfo);
    var0.object("DynamicInfo", "DynamicInfo", hash("Apple::DynamicPlayerInfo"), RoleDynamicNativeCodec::schema);
    skills(var0);
    quickSlots(var0);
    NativeItemCodec.stringMap(var0, "Licenses");
    itemGroups(var0, "EquipItems");
    subAvatars(var0);
    var0.list("VisibleAvatars", 52878, var0x -> {
      var0x.i32("Key");
      var0x.list("Value", "item_second_" + var0x.index, 52878, var0xx -> {
        var0xx.i32("Key");
        var0xx.bool8("Value");
      });
    });
    itemGroups(var0, "Inventories");

    for (String var2 : List.of("PlayerBankItemLockInfos", "AvatarBankItemLockInfos", "StashItemLockInfos")) {
      empty(var0, var2, 52878);
    }

    var0.object("Buffs", "Buffs", hash("Apple::BuffContainer"), RolePlayerInfoNativeCodec::buffs);

    for (String var10 : List.of("AcceptedQuests", "PartyAcceptedQuests")) {
      empty(var0, var10, 52878);
    }

    for (String var11 : List.of("QuestsOnNoticeList", "CraftsOnNoticeList", "UpgradesOnNoticeList")) {
      var0.strings(var11);
    }

    for (String var12 : List.of("CompletedQuests", "TitleSubGroupRewardStatus", "TitleSubGroupStepReward", "TitleSubGroupStepRewardEventOption", "ActiveTitles")) {
      empty(var0, var12, 52878);
    }

    var0.objects("SelectedTitles", "Apple::Title", RolePartialNativeCodec::title);
    var0.strings("Tutorials");
    var0.object("CustomizingData", "CustomizingData", hash("Apple::CustomizingData"), RoleOtherPlayerNativeCodec::customizing);
    empty(var0, "EquipmentSets", 52878);

    for (String var13 : List.of("Friends", "SentRequests", "ReceivedRequests")) {
      empty(var0, var13, 14652);
    }

    var0.object("MyRankInfo", "MyRankInfo", hash("Apple::RankInfo"), RolePlayerInfoNativeCodec::rank);
    empty(var0, "BlockingFriends", 14652);
    empty(var0, "StageLimits", 52878);
    var0.object("VolatileEventInfo", "VolatileEventInfo", hash("Apple::VolatileEventInfo"), var0x -> {
      var0x.strings("OnTimeEventIds");
      var0x.strings("EffectiveEventIds");
    });
    empty(var0, "RebuyItems", 14652);
    var0.strings("AcceptedPvpMissions");
    empty(var0, "AcceptedDailyToDoList", 52878);
    empty(var0, "CompletedDailyToDoList", 52878);
    var0.object("DailyTodoAchievement", "DailyTodoAchievement", hash("Apple::Sdb::DailyTodoAchievement"), RolePlayerInfoNativeCodec::daily);
    empty(var0, "EventMissions", 14652);
    RoleDynamicNativeCodec.intMap(var0, "Abilities");
    ints(var0, "MarketAccountUsage", "MarketCharacterUsage", "CashExchangeAccountUsage", "CashExchangeCharacterUsage", "MailAccountUsage", "MailCharacterUsage");
    RoleDynamicNativeCodec.intMap(var0, "RecoveredFatigues");
    ints(var0, "GoldTradeAccountUsage", "GoldTradeCharacterUsage", "PersonalTradeUsage", "ItemLockCount");
    var0.bool8("IsExistOldSkills");

    for (String var14 : List.of("LimitedNpcShopItems", "AccountLimitedNpcShopItems", "TitleStepRewardItems", "DailyItemUseCounts", "Contracts")) {
      empty(var0, var14, 52878);
    }

    itemEffects(var0);

    for (String var15 : List.of("Imprintings", "ImprintingSlots", "ActiveForces", "PlantInfos", "CrestInfos", "CustomHudOffsets")) {
      empty(var0, var15, 52878);
    }

    empty(var0, "EquipSouls", 14652);

    for (String var16 : List.of("AffixBoard", "AffixReward", "Tolerances", "ToleranceMaterials")) {
      empty(var0, var16, 52878);
    }

    var0.object("MentorInfo", "MentorInfo", hash("Apple::MentorInfo"), RolePlayerInfoNativeCodec::mentor);
    empty(var0, "AvatarQuickSlots", 52878);
    empty(var0, "DamageFontInfo", 52878);
    empty(var0, "PetStorageInfos", 14652);
  }

  private static void mentor(NativeWireCodec.Wire var0) {
    var0.string("Type");
    ints(var0, "MentorPoint", "MenteePoint", "TodayPoint", "ReservedPoint", "GraduateCount");
    var0.bool8("IsGraduated");
    var0.string("GraduateMentorName");
    var0.date("PenaltyExpireDateTime");
    var0.object("OpponentInfo", "OpponentInfo", hash("Apple::MentorInfo::OpponentInfo"), var0x -> {
      var0x.u64("OidPlayer");
      var0x.string("CharacterName");
      var0x.string("ClassName");
      var0x.i64("VillageDps");
      ints(var0x, "Level", "Viability", "Point");
      var0x.bool8("OnLine");
      var0x.bool8("IsOvercome");
    });
    var0.object("Enrollment", "Enrollment", hash("Apple::MentorInfo::EnrollmentInfo"), var0x -> {
      var0x.u64("OidRegist");
      var0x.u64("OidPlayer");

      for (String var2 : List.of("ClassType", "CharacterName", "Title", "Message")) {
        var0x.string(var2);
      }

      var0x.i32("Level");
      var0x.i16("TimeType");
      var0x.i64("VillageDps");
      var0x.bool8("IsOverCome");
      var0x.date("ExpiredTime");
    });
    empty(var0, "ApplyRequestInfos", 52878);
    var0.object("BreakRequest", "BreakRequest", hash("Apple::MentorInfo::BreakRequestInfo"), var0x -> {
      var0x.u64("OidRequest");
      var0x.u64("OidPlayer");
      var0x.date("ExpireDate");
    });
    var0.date("GraduateDateTime");
  }
}

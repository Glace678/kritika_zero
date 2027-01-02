/* 【模块职责】编解码原生完整角色信息。
 * 【上游入口与下游输出】CreateReplyBuilder 与 RoleBusinessFrames 生成 0x04CE，供新角及角色资料布局使用。
 * 【线程模型与不变量】从同一角色快照读字段；不创建角色、装备或库存。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改字段后跑 zenith_native_journey.py 与 p4_feature_completion_e2e.py 的建角。
 */

package org.jfzr.protocol;

import java.util.List;
import java.util.Map;

public final class RolePlayerInfoNativeCodec {
  public static final int OPCODE = 1230;

  private RolePlayerInfoNativeCodec() {}

  private static int hash(String hashKey) {
    return NativeWireCodec.hash(hashKey);
  }

  private static void empty(NativeWireCodec.Wire wire, String emptyKey, int emptyIndex) {
    NativeItemCodec.empty(wire, emptyKey, emptyIndex);
  }

  private static void ints(NativeWireCodec.Wire wire, String... parts) {
    RoleDynamicNativeCodec.ints(wire, parts);
  }

  public static NativeWireCodec.Decoded decode(byte[] payload) {
    NativeWireCodec.Wire wire = new NativeWireCodec.Wire(payload, null);
    result(wire);
    wire.finish();
    return new NativeWireCodec.Decoded(1230, wire.values, wire.fields);
  }

  public static byte[] encode(Map<String, Object> lookup) {
    NativeWireCodec.Wire wire = new NativeWireCodec.Wire(null, lookup);
    result(wire);
    wire.finish();
    return wire.out.toByteArray();
  }

  private static void result(NativeWireCodec.Wire wire) {
    long u32 = wire.u32("Result");
    wire.date("BlockExpiration");
    if (u32 == 0L) {
      wire.object("Player", "Player", hash("Apple::PlayerInfo"), RolePlayerInfoNativeCodec::schema);
    }
  }

  static void staticInfo(NativeWireCodec.Wire wire) {
    wire.string("PlayerName");
    wire.u64("PlayerSerial");
    wire.string("PlayerGender");
    wire.string("ClassType");
    wire.date("CreatedDateTime");
    wire.date("DeletedDateTime");
    wire.bool8("IsDeleted");
  }

  static void skills(NativeWireCodec.Wire wire) {
    wire.list(
        "Skills",
        52878,
        inputWire -> {
          inputWire.u32("Key");
          inputWire.list(
              "Value",
              "item_second_" + inputWire.index,
              14652,
              localWire ->
                  localWire.object(
                      "Value",
                      "item_" + localWire.index,
                      hash("Apple::Skill"),
                      wire2 -> {
                        wire2.string("Id");
                        wire2.u32("Level");
                        NativeItemCodec.events(wire2, "EventOptions");
                        wire2.u32("BonusPoint");
                        wire2.u64("OidSkill");
                        wire2.f32("BonusCooldown");
                        wire2.i32("CatalapisConsumeCount");
                        wire2.i16("UseOverClockPoint");
                      }));
        });
  }

  static void quickSlots(NativeWireCodec.Wire wire) {
    wire.list(
        "QuickSlots",
        14652,
        inputWire ->
            inputWire.list(
                "Value",
                "item_" + inputWire.index,
                52878,
                localWire -> {
                  localWire.u32("Key");
                  localWire.object(
                      "Value",
                      "item_second_" + localWire.index,
                      hash("Apple::QuickSlot"),
                      wire2 -> {
                        wire2.string("QuickSlotType");
                        wire2.string("Command");
                      });
                }));
  }

  static void itemGroups(NativeWireCodec.Wire wire, String itemGroupsKey) {
    wire.list(
        itemGroupsKey,
        14652,
        inputWire ->
            inputWire.list(
                "Value",
                "item_" + inputWire.index,
                14652,
                localWire -> {
                  localWire.constant("$fieldTag", 2, (long) hash("item_" + localWire.index));
                  localWire.node("Item", NativeItemCodec::schema);
                }));
  }

  static void subAvatars(NativeWireCodec.Wire wire) {
    wire.list(
        "SubAvatarSlots",
        52878,
        inputWire -> {
          inputWire.i32("Key");
          inputWire.list(
              "Value",
              "item_second_" + inputWire.index,
              14652,
              localWire -> localWire.string("Value"));
        });
  }

  static void buffs(NativeWireCodec.Wire wire) {
    wire.objects(
        "List",
        "Apple::BuffInstance",
        inputWire -> {
          inputWire.string("BuffId");

          for (String text :
              List.of("Level", "Serial", "CasterSerial", "CasterOwnerSerial", "TargetSerial")) {
            inputWire.u32(text);
          }

          inputWire.date("EndTime");
          inputWire.f32("Duration");
          inputWire.u32("RandomSeed");
        });
    wire.u32("NextSerial");
  }

  static void itemEffects(NativeWireCodec.Wire wire) {
    wire.list(
        "ItemEffectPeriods",
        52878,
        inputWire -> {
          inputWire.u32("Key");
          inputWire.object(
              "Value",
              "item_second_" + inputWire.index,
              hash("Apple::ItemEffectPeriodInfo"),
              localWire -> {
                localWire.u32("ItemSdbHash");
                localWire.date("ExpirationTime");
              });
        });
  }

  static void rank(NativeWireCodec.Wire wire) {
    wire.i64("RankValue1");
    wire.i64("RankValue2");
    wire.date("LastUpdateDate");
  }

  static void daily(NativeWireCodec.Wire wire) {
    ints(wire, "DayPoint", "WeekPoint", "WeekReward", "UserResetCount");
    wire.bool8("IsWeeklyRewardReceived");
  }

  static void schema(NativeWireCodec.Wire wire) {
    visitIdentityAndOwnedItems(wire);
    visitQuestsTitlesAndSocialState(wire);
    visitDailyGoalsAndTradeLimits(wire);
    visitLateGameCollections(wire);
  }

  private static void visitIdentityAndOwnedItems(NativeWireCodec.Wire wire) {
    wire.object(
        "StaticInfo",
        "StaticInfo",
        hash("Apple::StaticPlayerInfo"),
        RolePlayerInfoNativeCodec::staticInfo);
    wire.object(
        "DynamicInfo",
        "DynamicInfo",
        hash("Apple::DynamicPlayerInfo"),
        RoleDynamicNativeCodec::schema);
    skills(wire);
    quickSlots(wire);
    NativeItemCodec.stringMap(wire, "Licenses");
    itemGroups(wire, "EquipItems");
    subAvatars(wire);
    wire.list(
        "VisibleAvatars",
        52878,
        inputWire -> {
          inputWire.i32("Key");
          inputWire.list(
              "Value",
              "item_second_" + inputWire.index,
              52878,
              localWire -> {
                localWire.i32("Key");
                localWire.bool8("Value");
              });
        });
    itemGroups(wire, "Inventories");

    for (String text :
        List.of("PlayerBankItemLockInfos", "AvatarBankItemLockInfos", "StashItemLockInfos")) {
      empty(wire, text, 52878);
    }

    wire.object("Buffs", "Buffs", hash("Apple::BuffContainer"), RolePlayerInfoNativeCodec::buffs);
  }

  private static void visitQuestsTitlesAndSocialState(NativeWireCodec.Wire wire) {
    for (String currentText : List.of("AcceptedQuests", "PartyAcceptedQuests")) {
      empty(wire, currentText, 52878);
    }

    for (String localText :
        List.of("QuestsOnNoticeList", "CraftsOnNoticeList", "UpgradesOnNoticeList")) {
      wire.strings(localText);
    }

    for (String text2 :
        List.of(
            "CompletedQuests",
            "TitleSubGroupRewardStatus",
            "TitleSubGroupStepReward",
            "TitleSubGroupStepRewardEventOption",
            "ActiveTitles")) {
      empty(wire, text2, 52878);
    }

    wire.objects("SelectedTitles", "Apple::Title", RolePartialNativeCodec::title);
    wire.strings("Tutorials");
    wire.object(
        "CustomizingData",
        "CustomizingData",
        hash("Apple::CustomizingData"),
        RoleOtherPlayerNativeCodec::customizing);
    empty(wire, "EquipmentSets", 52878);

    for (String text3 : List.of("Friends", "SentRequests", "ReceivedRequests")) {
      empty(wire, text3, 14652);
    }

    wire.object(
        "MyRankInfo", "MyRankInfo", hash("Apple::RankInfo"), RolePlayerInfoNativeCodec::rank);
    empty(wire, "BlockingFriends", 14652);
    empty(wire, "StageLimits", 52878);
  }

  private static void visitDailyGoalsAndTradeLimits(NativeWireCodec.Wire wire) {
    wire.object(
        "VolatileEventInfo",
        "VolatileEventInfo",
        hash("Apple::VolatileEventInfo"),
        wire2 -> {
          wire2.strings("OnTimeEventIds");
          wire2.strings("EffectiveEventIds");
        });
    empty(wire, "RebuyItems", 14652);
    wire.strings("AcceptedPvpMissions");
    empty(wire, "AcceptedDailyToDoList", 52878);
    empty(wire, "CompletedDailyToDoList", 52878);
    wire.object(
        "DailyTodoAchievement",
        "DailyTodoAchievement",
        hash("Apple::Sdb::DailyTodoAchievement"),
        RolePlayerInfoNativeCodec::daily);
    empty(wire, "EventMissions", 14652);
    RoleDynamicNativeCodec.intMap(wire, "Abilities");
    ints(
        wire,
        "MarketAccountUsage",
        "MarketCharacterUsage",
        "CashExchangeAccountUsage",
        "CashExchangeCharacterUsage",
        "MailAccountUsage",
        "MailCharacterUsage");
    RoleDynamicNativeCodec.intMap(wire, "RecoveredFatigues");
    ints(
        wire,
        "GoldTradeAccountUsage",
        "GoldTradeCharacterUsage",
        "PersonalTradeUsage",
        "ItemLockCount");
    wire.bool8("IsExistOldSkills");
  }

  private static void visitLateGameCollections(NativeWireCodec.Wire wire) {
    for (String text4 :
        List.of(
            "LimitedNpcShopItems",
            "AccountLimitedNpcShopItems",
            "TitleStepRewardItems",
            "DailyItemUseCounts",
            "Contracts")) {
      empty(wire, text4, 52878);
    }

    itemEffects(wire);

    for (String text5 :
        List.of(
            "Imprintings",
            "ImprintingSlots",
            "ActiveForces",
            "PlantInfos",
            "CrestInfos")) {
      empty(wire, text5, 52878);
    }
    customHudOffsets(wire);

    empty(wire, "EquipSouls", 14652);

    for (String text6 : List.of("AffixBoard", "AffixReward", "Tolerances", "ToleranceMaterials")) {
      empty(wire, text6, 52878);
    }

    wire.object(
        "MentorInfo", "MentorInfo", hash("Apple::MentorInfo"), RolePlayerInfoNativeCodec::mentor);
    avatarQuickSlots(wire);
    empty(wire, "DamageFontInfo", 52878);
    empty(wire, "PetStorageInfos", 14652);
  }

  private static void mentor(NativeWireCodec.Wire wire) {
    wire.string("Type");
    ints(wire, "MentorPoint", "MenteePoint", "TodayPoint", "ReservedPoint", "GraduateCount");
    wire.bool8("IsGraduated");
    wire.string("GraduateMentorName");
    wire.date("PenaltyExpireDateTime");
    wire.object(
        "OpponentInfo",
        "OpponentInfo",
        hash("Apple::MentorInfo::OpponentInfo"),
        inputWire -> {
          inputWire.u64("OidPlayer");
          inputWire.string("CharacterName");
          inputWire.string("ClassName");
          inputWire.i64("VillageDps");
          ints(inputWire, "Level", "Viability", "Point");
          inputWire.bool8("OnLine");
          inputWire.bool8("IsOvercome");
        });
    wire.object(
        "Enrollment",
        "Enrollment",
        hash("Apple::MentorInfo::EnrollmentInfo"),
        localWire -> {
          localWire.u64("OidRegist");
          localWire.u64("OidPlayer");

          for (String text : List.of("ClassType", "CharacterName", "Title", "Message")) {
            localWire.string(text);
          }

          localWire.i32("Level");
          localWire.i16("TimeType");
          localWire.i64("VillageDps");
          localWire.bool8("IsOverCome");
          localWire.date("ExpiredTime");
        });
    empty(wire, "ApplyRequestInfos", 52878);
    wire.object(
        "BreakRequest",
        "BreakRequest",
        hash("Apple::MentorInfo::BreakRequestInfo"),
        wire2 -> {
          wire2.u64("OidRequest");
          wire2.u64("OidPlayer");
          wire2.date("ExpireDate");
        });
    wire.date("GraduateDateTime");
  }

  static void avatarQuickSlots(NativeWireCodec.Wire wire) {
    wire.list(
        "AvatarQuickSlots",
        52878,
        inputWire -> {
          inputWire.u32("Key");
          inputWire.list(
              "Value",
              "item_second_" + inputWire.index,
              52878,
              localWire -> {
                localWire.u32("Key");
                localWire.u64("Value");
              });
        });
  }

  static void customHudOffsets(NativeWireCodec.Wire wire) {
    if (!wire.reading && writeRawCustomHudOffsetsMap(wire)) {
      return;
    }
    wire.list(
        "CustomHudOffsets",
        52878,
        entryWire -> {
          entryWire.string("Key");
          entryWire.header(
              "Value", "item_second_" + entryWire.index, hash("Apple::CustomHudOffset"));
          if (entryWire.reading) {
            throw entryWire.error("Nonempty CustomHudOffsets decode requires proven element size");
          }
          Object raw = entryWire.input("RawValue");
          if (!(raw instanceof byte[] bytes) || bytes.length == 0) {
            throw entryWire.error("Expected non-empty CustomHudOffset RawValue bytes");
          }
          entryWire.out.writeBytes(bytes);
        });
  }

  private static boolean writeRawCustomHudOffsetsMap(NativeWireCodec.Wire wire) {
    byte[] rawMap =
        CustomHudOffsetsCodec.extractRawMapPayload(wire.values.get("CustomHudOffsets"));
    if (rawMap == null) {
      return false;
    }
    wire.input("CustomHudOffsets");
    int startPos = wire.position();
    wire.out.writeBytes(rawMap);
    wire.field("CustomHudOffsets", "raw_map", startPos, rawMap.length);
    return true;
  }
}

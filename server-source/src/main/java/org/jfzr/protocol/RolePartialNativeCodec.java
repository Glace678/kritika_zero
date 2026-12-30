/* 【模块职责】集中处理角色局部变化的各个原生布局。
 * 【上游入口与下游输出】RoleBusinessFrames、RoleListBuilder 生成局部字段，RolePlayerInfoNativeCodec 复用其结构。
 * 【线程模型与不变量】只按消息声明的字段修改快照；缺失字段不是清除装备或数值的指令。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改 schema 后跑 p4_feature_completion_e2e.py 的角色状态对照。
 */

package org.jfzr.protocol;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class RolePartialNativeCodec {
  public static final Set<Integer> OPCODES =
      Set.of(
          48117, 16326, 53959, 58553, 62307, 16947, 53848, 31904, 8002, 58906, 5473, 32568, 10667,
          54275, 42575, 42893, 8568, 10406, 21030, 45706, 39371);
  private static final Map<Integer, List<String>> EMPTY_FIELDS =
      Map.ofEntries(
          Map.entry(58906, List.of("EquipSouls:array", "SoulEquipSets:array")),
          Map.entry(5473, List.of("RebuyItems:array")),
          Map.entry(
              32568,
              List.of(
                  "EventMissions:array",
                  "AffixBoard:associative_array",
                  "AffixReward:associative_array")),
          Map.entry(10667, List.of("OldSkills:array", "OldSkillQuickSlots:associative_array")),
          Map.entry(54275, List.of("CompletedDailyToDoList:associative_array")),
          Map.entry(42575, List.of("Abilities:associative_array")),
          Map.entry(42893, List.of("CrestInfos:associative_array", "PetStorageInfos:array")),
          Map.entry(
              8568,
              List.of(
                  "CustomHudOffsets:associative_array",
                  "Tolerances:associative_array",
                  "ToleranceMaterials:associative_array")),
          Map.entry(10406, List.of("PlantInfos:associative_array")),
          Map.entry(
              21030, List.of("Imprintings:associative_array", "ImprintingSlots:associative_array")),
          Map.entry(45706, List.of("ActiveForces:associative_array")));

  private RolePartialNativeCodec() {}

  public static byte[] encode(int encodeIndex, Map<String, Object> lookup) {
    NativeWireCodec.Wire wire = new NativeWireCodec.Wire(null, lookup);
    schema(encodeIndex, wire);
    wire.finish();
    return wire.out.toByteArray();
  }

  public static NativeWireCodec.Decoded decode(int decodeIndex, byte[] payload) {
    NativeWireCodec.Wire wire = new NativeWireCodec.Wire(payload, null);
    schema(decodeIndex, wire);
    wire.finish();
    return new NativeWireCodec.Decoded(decodeIndex, wire.values, wire.fields);
  }

  private static int hash(String hashKey) {
    return NativeWireCodec.hash(hashKey);
  }

  private static void schema(int schemaIndex, NativeWireCodec.Wire wire) {
    wire.string("AccountId");
    wire.string("PlayerId");
    if (schemaIndex == 8568) {
      RolePlayerInfoNativeCodec.customHudOffsets(wire);
      NativeItemCodec.empty(wire, "Tolerances", 52878);
      NativeItemCodec.empty(wire, "ToleranceMaterials", 52878);
    } else if (EMPTY_FIELDS.containsKey(schemaIndex)) {
      for (String text : EMPTY_FIELDS.get(schemaIndex)) {
        String[] split = text.split(":");
        NativeItemCodec.empty(wire, split[0], hash(split[1]));
      }
    } else if (schemaIndex == 53959) {
      RolePlayerInfoNativeCodec.skills(wire);
    } else if (schemaIndex == 58553) {
      RolePlayerInfoNativeCodec.quickSlots(wire);
      NativeItemCodec.empty(wire, "AvatarQuickSlots", 52878);
      NativeItemCodec.empty(wire, "DamageFontInfo", 52878);
    } else if (schemaIndex == 62307) {
      NativeItemCodec.empty(wire, "Friends", 14652);
      wire.object(
          "MyRankInfo", "MyRankInfo", hash("Apple::RankInfo"), RolePlayerInfoNativeCodec::rank);

      for (String currentText : List.of("SentRequests", "ReceivedRequests", "BlockingFriends")) {
        NativeItemCodec.empty(wire, currentText, 14652);
      }
    } else if (schemaIndex == 16947) {
      wire.object(
          "DailyTodoAchievement",
          "DailyTodoAchievement",
          hash("Apple::Sdb::DailyTodoAchievement"),
          RolePlayerInfoNativeCodec::daily);
    } else if (schemaIndex == 53848) {
      wire.object("Buffs", "Buffs", hash("Apple::BuffContainer"), RolePlayerInfoNativeCodec::buffs);
    } else if (schemaIndex == 31904) {
      NativeItemCodec.empty(wire, "Contracts", 52878);
      RolePlayerInfoNativeCodec.itemEffects(wire);
    } else if (schemaIndex == 8002) {
      wire.objects("SelectedTitles", "Apple::Title", RolePartialNativeCodec::title);
    } else if (schemaIndex == 39371) {
      wire.list(
          "TitleActiveCondition",
          52878,
          inputWire -> {
            inputWire.string("Key");
            inputWire.object(
                "Value",
                "item_second_" + inputWire.index,
                hash("Apple::ActiveCondition"),
                QuestStateNativeCodec::activeCondition);
          });
      wire.i32("CurrentPage");
      wire.i32("TotalPage");
    } else if (schemaIndex == 48117) {
      RolePlayerInfoNativeCodec.itemGroups(wire, "EquipItems");
      NativeItemCodec.empty(wire, "EquipmentSets", 52878);
    } else if (schemaIndex != 16326) {
      throw new IllegalArgumentException("Unsupported role partial opcode");
    } else {
      visitRoleMiscInfo(wire);
    }
  }

  private static void visitRoleMiscInfo(NativeWireCodec.Wire wire) {
    NativeItemCodec.stringFloatMap(wire, "TitleSubGroupRewardStatus");
    NativeItemCodec.empty(wire, "TitleSubGroupStepReward", 52878);
    NativeItemCodec.empty(wire, "TitleSubGroupStepRewardEventOption", 52878);
    wire.strings("Tutorials");
    wire.i32("SecondCharacterXpBonusLimitLevel");
    wire.bool8("EnableSecondCharacterXpBonus");
    wire.object(
        "CustomizingData",
        "CustomizingData",
        hash("Apple::CustomizingData"),
        RoleOtherPlayerNativeCodec::customizing);
    RolePlayerInfoNativeCodec.subAvatars(wire);
    NativeItemCodec.empty(wire, "StageLimits", 52878);
    wire.object(
        "VolatileEventInfo",
        "VolatileEventInfo",
        hash("Apple::VolatileEventInfo"),
        localWire -> {
          localWire.strings("OnTimeEventIds");
          localWire.strings("EffectiveEventIds");
        });
    RoleDynamicNativeCodec.ints(
        wire,
        "MarketAccountUsage",
        "MarketCharacterUsage",
        "CashExchangeAccountUsage",
        "CashExchangeCharacterUsage",
        "MailAccountUsage",
        "MailCharacterUsage");
    RoleDynamicNativeCodec.intMap(wire, "RecoveredFatigues");
    RoleDynamicNativeCodec.ints(
        wire, "GoldTradeAccountUsage", "GoldTradeCharacterUsage", "PersonalTradeUsage");
    wire.list(
        "VisibleAvatar",
        52878,
        wire2 -> {
          wire2.i32("Key");
          wire2.list(
              "Value",
              "item_second_" + wire2.index,
              52878,
              wire3 -> {
                wire3.i32("Key");
                wire3.bool8("Value");
              });
        });

    for (String localText :
        List.of(
            "DailyItemUseCounts",
            "PlayerBankItemLockInfos",
            "AvatarBankItemLockInfos",
            "StashItemLockInfos")) {
      NativeItemCodec.empty(wire, localText, 52878);
    }

    wire.i32("ItemLockCount");
    wire.bool8("IsExistOldSkills");
  }

  public static Map<String, Object> emptyValues(int emptyValuesIndex) {
    LinkedHashMap orderedLookup = new LinkedHashMap();
    List entries = EMPTY_FIELDS.get(emptyValuesIndex);
    if (entries == null) {
      throw new IllegalArgumentException("Not an absent-system partial opcode");
    } else {
      for (String text : (java.lang.Iterable<String>) (java.lang.Iterable<?>) (entries)) {
        orderedLookup.put(text.split(":")[0], List.of());
      }

      return orderedLookup;
    }
  }

  static void title(NativeWireCodec.Wire wire) {
    wire.string("TitleId");
    if (!((String) wire.values.get("TitleId")).isEmpty()) {
      wire.u64("OidTitle");
      NativeItemCodec.stringFloatMap(wire, "Status");
      NativeItemCodec.events(wire, "EventOptions");
      wire.object(
          "PeriodOption",
          "PeriodOption",
          hash("Apple::Title::PeriodOptionInfo"),
          inputWire -> {
            NativeItemCodec.stringFloatMap(inputWire, "Status");
            NativeItemCodec.events(inputWire, "EventOptions");
            inputWire.date("ExpirationTime");
          });
      wire.date("ExpirationTime");
    }
  }
}

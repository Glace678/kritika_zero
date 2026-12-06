package org.jfzr.protocol;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class RolePartialNativeCodec {
  public static final Set<Integer> OPCODES = Set.of(
    48117, 16326, 53959, 58553, 62307, 16947, 53848, 31904, 8002, 58906, 5473, 32568, 10667, 54275, 42575, 42893, 8568, 10406, 21030, 45706, 39371
  );
  private static final Map<Integer, List<String>> EMPTY_FIELDS = Map.ofEntries(
    Map.entry(58906, List.of("EquipSouls:array", "SoulEquipSets:array")),
    Map.entry(5473, List.of("RebuyItems:array")),
    Map.entry(32568, List.of("EventMissions:array", "AffixBoard:associative_array", "AffixReward:associative_array")),
    Map.entry(10667, List.of("OldSkills:array", "OldSkillQuickSlots:associative_array")),
    Map.entry(54275, List.of("CompletedDailyToDoList:associative_array")),
    Map.entry(42575, List.of("Abilities:associative_array")),
    Map.entry(42893, List.of("CrestInfos:associative_array", "PetStorageInfos:array")),
    Map.entry(8568, List.of("CustomHudOffsets:associative_array", "Tolerances:associative_array", "ToleranceMaterials:associative_array")),
    Map.entry(10406, List.of("PlantInfos:associative_array")),
    Map.entry(21030, List.of("Imprintings:associative_array", "ImprintingSlots:associative_array")),
    Map.entry(45706, List.of("ActiveForces:associative_array"))
  );

  private RolePartialNativeCodec() {
  }

  public static byte[] encode(int var0, Map<String, Object> var1) {
    NativeWireCodec.Wire var2 = new NativeWireCodec.Wire(null, var1);
    schema(var0, var2);
    var2.finish();
    return var2.out.toByteArray();
  }

  public static NativeWireCodec.Decoded decode(int var0, byte[] var1) {
    NativeWireCodec.Wire var2 = new NativeWireCodec.Wire(var1, null);
    schema(var0, var2);
    var2.finish();
    return new NativeWireCodec.Decoded(var0, var2.values, var2.fields);
  }

  private static int hash(String var0) {
    return NativeWireCodec.hash(var0);
  }

  private static void schema(int var0, NativeWireCodec.Wire var1) {
    var1.string("AccountId");
    var1.string("PlayerId");
    if (EMPTY_FIELDS.containsKey(var0)) {
      for (String var8 : EMPTY_FIELDS.get(var0)) {
        String[] var4 = var8.split(":");
        NativeItemCodec.empty(var1, var4[0], hash(var4[1]));
      }
    } else if (var0 == 53959) {
      RolePlayerInfoNativeCodec.skills(var1);
    } else if (var0 == 58553) {
      RolePlayerInfoNativeCodec.quickSlots(var1);
      NativeItemCodec.empty(var1, "AvatarQuickSlots", 52878);
      NativeItemCodec.empty(var1, "DamageFontInfo", 52878);
    } else if (var0 == 62307) {
      NativeItemCodec.empty(var1, "Friends", 14652);
      var1.object("MyRankInfo", "MyRankInfo", hash("Apple::RankInfo"), RolePlayerInfoNativeCodec::rank);

      for (String var7 : List.of("SentRequests", "ReceivedRequests", "BlockingFriends")) {
        NativeItemCodec.empty(var1, var7, 14652);
      }
    } else if (var0 == 16947) {
      var1.object("DailyTodoAchievement", "DailyTodoAchievement", hash("Apple::Sdb::DailyTodoAchievement"), RolePlayerInfoNativeCodec::daily);
    } else if (var0 == 53848) {
      var1.object("Buffs", "Buffs", hash("Apple::BuffContainer"), RolePlayerInfoNativeCodec::buffs);
    } else if (var0 == 31904) {
      NativeItemCodec.empty(var1, "Contracts", 52878);
      RolePlayerInfoNativeCodec.itemEffects(var1);
    } else if (var0 == 8002) {
      var1.objects("SelectedTitles", "Apple::Title", RolePartialNativeCodec::title);
    } else if (var0 == 39371) {
      var1.list("TitleActiveCondition", 52878, var0x -> {
        var0x.string("Key");
        var0x.object("Value", "item_second_" + var0x.index, hash("Apple::ActiveCondition"), QuestStateNativeCodec::activeCondition);
      });
      var1.i32("CurrentPage");
      var1.i32("TotalPage");
    } else if (var0 == 48117) {
      RolePlayerInfoNativeCodec.itemGroups(var1, "EquipItems");
      NativeItemCodec.empty(var1, "EquipmentSets", 52878);
    } else if (var0 != 16326) {
      throw new IllegalArgumentException("Unsupported role partial opcode");
    } else {
      NativeItemCodec.stringFloatMap(var1, "TitleSubGroupRewardStatus");
      NativeItemCodec.empty(var1, "TitleSubGroupStepReward", 52878);
      NativeItemCodec.empty(var1, "TitleSubGroupStepRewardEventOption", 52878);
      var1.strings("Tutorials");
      var1.i32("SecondCharacterXpBonusLimitLevel");
      var1.bool8("EnableSecondCharacterXpBonus");
      var1.object("CustomizingData", "CustomizingData", hash("Apple::CustomizingData"), RoleOtherPlayerNativeCodec::customizing);
      RolePlayerInfoNativeCodec.subAvatars(var1);
      NativeItemCodec.empty(var1, "StageLimits", 52878);
      var1.object("VolatileEventInfo", "VolatileEventInfo", hash("Apple::VolatileEventInfo"), var0x -> {
        var0x.strings("OnTimeEventIds");
        var0x.strings("EffectiveEventIds");
      });
      RoleDynamicNativeCodec.ints(
        var1, "MarketAccountUsage", "MarketCharacterUsage", "CashExchangeAccountUsage", "CashExchangeCharacterUsage", "MailAccountUsage", "MailCharacterUsage"
      );
      RoleDynamicNativeCodec.intMap(var1, "RecoveredFatigues");
      RoleDynamicNativeCodec.ints(var1, "GoldTradeAccountUsage", "GoldTradeCharacterUsage", "PersonalTradeUsage");
      var1.list("VisibleAvatar", 52878, var0x -> {
        var0x.i32("Key");
        var0x.list("Value", "item_second_" + var0x.index, 52878, var0xx -> {
          var0xx.i32("Key");
          var0xx.bool8("Value");
        });
      });

      for (String var3 : List.of("DailyItemUseCounts", "PlayerBankItemLockInfos", "AvatarBankItemLockInfos", "StashItemLockInfos")) {
        NativeItemCodec.empty(var1, var3, 52878);
      }

      var1.i32("ItemLockCount");
      var1.bool8("IsExistOldSkills");
    }
  }

  public static Map<String, Object> emptyValues(int var0) {
    LinkedHashMap var1 = new LinkedHashMap();
    List var2 = EMPTY_FIELDS.get(var0);
    if (var2 == null) {
      throw new IllegalArgumentException("Not an absent-system partial opcode");
    } else {
      for (String var4 : (java.lang.Iterable<String>)(java.lang.Iterable<?>)(var2)) {
        var1.put(var4.split(":")[0], List.of());
      }

      return var1;
    }
  }

  static void title(NativeWireCodec.Wire var0) {
    var0.string("TitleId");
    if (!((String)var0.values.get("TitleId")).isEmpty()) {
      var0.u64("OidTitle");
      NativeItemCodec.stringFloatMap(var0, "Status");
      NativeItemCodec.events(var0, "EventOptions");
      var0.object("PeriodOption", "PeriodOption", hash("Apple::Title::PeriodOptionInfo"), var0x -> {
        NativeItemCodec.stringFloatMap(var0x, "Status");
        NativeItemCodec.events(var0x, "EventOptions");
        var0x.date("ExpirationTime");
      });
      var0.date("ExpirationTime");
    }
  }
}

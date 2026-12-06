package org.jfzr.protocol;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class ActorInventoryNativeCodec {
  public static final Set<Integer> OPCODES = Set.of(2300, 25271, 30112, 60812, 19427, 43787, 6821);

  private ActorInventoryNativeCodec() {
  }

  public static NativeWireCodec.Decoded decode(int var0, byte[] var1) {
    if (!OPCODES.contains(var0)) {
      throw new IllegalArgumentException("Unsupported actor/inventory opcode");
    } else {
      NativeWireCodec.Wire var2 = new NativeWireCodec.Wire(var1, null);
      schema(var0, var2);
      var2.finish();
      return new NativeWireCodec.Decoded(var0, var2.values, var2.fields);
    }
  }

  public static byte[] encode(int var0, Map<String, Object> var1) {
    if (!OPCODES.contains(var0)) {
      throw new IllegalArgumentException("Unsupported actor/inventory opcode");
    } else {
      NativeWireCodec.Wire var2 = new NativeWireCodec.Wire(null, var1);
      schema(var0, var2);
      var2.finish();
      return var2.out.toByteArray();
    }
  }

  private static int hash(String var0) {
    return NativeItemCodec.hash(var0);
  }

  public static byte[] skillLevel(String var0, int var1, int var2, int var3, boolean var4) {
    if (var0 != null && !var0.isBlank() && var1 >= 0 && var3 >= 0 && var3 <= 65535) {
      LinkedHashMap var5 = new LinkedHashMap();
      var5.put("Id", var0);
      var5.put("Level", Long.valueOf((long)var1));
      var5.put("EventOptions", List.of());
      var5.put("BonusPoint", Long.valueOf(0L));
      var5.put("OidSkill", Long.valueOf(0L));
      var5.put("BonusCooldown", Float.valueOf(0.0F));
      var5.put("CatalapisConsumeCount", Long.valueOf(0L));
      var5.put("UseOverClockPoint", Long.valueOf(0L));
      return encode(
        6821,
        Map.of(
          "ActorSerial",
          Integer.toUnsignedLong(var2),
          "Skills",
          List.of(Map.of("Value", var5)),
          "RemovedEventOptionSerials",
          List.of(),
          "IsLearnSkill",
          var4 ? 1L : 0L,
          "SkillTabIndex",
          (long)var3
        )
      );
    } else {
      throw new IllegalArgumentException("Invalid skill state");
    }
  }

  private static void schema(int var0, NativeWireCodec.Wire var1) {
    switch (var0) {
      case 2300:
        var1.string("EquipTab");
        var1.u32("EquipSlot");
        var1.f32("Durability");
        break;
      case 6821:
        var1.u32("ActorSerial");
        var1.objects("Skills", "Apple::Skill", var0x -> {
          var0x.string("Id");
          var0x.u32("Level");
          NativeItemCodec.events(var0x, "EventOptions");
          var0x.u32("BonusPoint");
          var0x.u64("OidSkill");
          var0x.f32("BonusCooldown");
          var0x.i32("CatalapisConsumeCount");
          var0x.i16("UseOverClockPoint");
        });
        var1.list("RemovedEventOptionSerials", 14652, var0x -> var0x.u32("Value"));
        var1.bool8("IsLearnSkill");
        var1.u16("SkillTabIndex");
        break;
      case 19427:
        equipment(var1);
        break;
      case 25271:
        var1.string("PlayerId");

        for (String var3 : List.of("InventoryTab", "EquipTab")) {
          var1.list(var3, 52878, var0x -> {
            var0x.i32("Key");
            var0x.f32("Value");
          });
        }
        break;
      case 30112:
        var1.objects("Items", "Apple::Logic::Actor", var0x -> {
          actor(var0x);
          long var1x = var0x.bool8("ItemExists");
          if (var1x != 0L) {
            var0x.u32("OwnerSerial");
            item(var0x, "ItemInstance");
            var0x.u32("DropNpcRankType");
          }
        });
        break;
      case 43787:
        var1.list("Buffs", 14652, var0x -> var0x.object("Value", "item_" + var0x.index, 47950, var0xx -> {
            for (String var2 : List.of("Serial", "TargetSerial", "CasterSerial", "CasterOwnerSerial", "Hash")) {
              var0xx.u32(var2);
            }

            var0xx.u16("Level");
            var0xx.f32("Duration");
            var0xx.u32("RandomSeed");
          }));
        break;
      case 60812:
        var1.u32("TabIndex");
        item(var1, "ItemInfo");
        var1.u16("SlotIndex");
        var1.i32("DeltaStackCount");
        var1.u32("ChangeReason");
        var1.string("OldItemId");
        break;
      default:
        throw new IllegalArgumentException("Unsupported opcode");
    }
  }

  private static void item(NativeWireCodec.Wire var0, String var1) {
    var0.constant(var1 + ".$fieldTag", 2, (long)hash(var1));
    var0.node(var1, NativeItemCodec::schema);
  }

  private static void pair(NativeWireCodec.Wire var0, String var1, String var2) {
    var0.object(var1, var2, 45978, var0x -> {
      var0x.u16("Tab");
      var0x.u16("Slot");
    });
  }

  private static void equipment(NativeWireCodec.Wire var0) {
    var0.string("PlayerId");
    var0.u32("Serial");
    var0.string("EquipmentChangeType");
    var0.list("EquipInfo", 52878, var0x -> {
      pair(var0x, "Key", "item_first_" + var0x.index);
      var0x.constant("Value.$fieldTag", 2, (long)hash("item_second_" + var0x.index));
      var0x.node("Value", NativeItemCodec::schema);
    });

    for (String var2 : List.of("OldSubAvatarSlots", "NewSubAvatarSlots")) {
      var0.list(var2, 52878, var0x -> {
        pair(var0x, "Key", "item_first_" + var0x.index);
        var0x.list("Value", "item_second_" + var0x.index, 14652, var0xx -> var0xx.u16("Value"));
      });
    }

    NativeItemCodec.empty(var0, "AvatarSetVisualEffectInfos", 14652);
  }

  private static void actor(NativeWireCodec.Wire var0) {
    var0.u32("Serial");
    var0.string("ActionListId");
    var0.string("ActorId");

    for (String var2 : List.of("Position", "Direction", "Scale")) {
      var0.constant(var2 + ".$fieldTag", 2, (long)hash(var2));
      var0.node(var2, var0x -> {
        var0x.f32("X");
        var0x.f32("Y");
        var0x.f32("Z");
      });
    }

    var0.u32("ObjectType");
    var0.object("Buffs", "Buffs", hash("Apple::BuffContainer"), var0x -> {
      var0x.objects("List", "Apple::BuffInstance", var0xx -> {
        var0xx.string("BuffId");

        for (String var2x : List.of("Level", "Serial", "CasterSerial", "CasterOwnerSerial", "TargetSerial")) {
          var0xx.u32(var2x);
        }

        var0xx.date("EndTime");
        var0xx.f32("Duration");
        var0xx.u32("RandomSeed");
      });
      var0x.u32("NextSerial");
    });
    var0.string("DefaultActionId");
    var0.u32("RandomSeed");
    var0.string("Team");
    var0.u32("Level");
    var0.constant("CollisionGroup.$fieldTag", 2, (long)hash("CollisionGroup"));
    var0.u32("CollisionGroup");
    var0.bool8("IsControllable");
    var0.i64("Hp");
    var0.i64("MaxHp");
    var0.bool8("IsDead");
    var0.i32("Mp");
    var0.i32("MaxMp");
  }
}

/* 【模块职责】维护演员库存、技能等级和装备变动的原生布局。
 * 【上游入口与下游输出】BackpackSender 使用 0xED8C 库存定义；EquipmentSync 输出 0x4BE3，SkillActions 复用技能布局。
 * 【线程模型与不变量】按 opcode 选择布局；只是编码或回读快照，不改变物品和角色。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改字段时跑 p4_feature_completion_e2e.py 和 RecoveryRegression。
 */

package org.jfzr.protocol;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class ActorInventoryNativeCodec {
  public static final Set<Integer> OPCODES = Set.of(2300, 25271, 30112, 60812, 19427, 43787, 6821);
  private static final int MIN_TAB_ENTRY_BYTES = 8;
  private static final int MIN_BUFF_BYTES = 34;
  private static final int MIN_SKILL_BYTES = 42;
  private static final int MIN_EQUIP_INFO_BYTES = 18;
  private static final int MIN_SUB_AVATAR_BYTES = 16;
  private static final int MIN_DROPPED_ACTOR_BYTES = 127;
  private static final int MIN_ACTOR_BUFF_BYTES = 48;

  private ActorInventoryNativeCodec() {}

  public static NativeWireCodec.Decoded decode(int decodeIndex, byte[] payload) {
    if (!OPCODES.contains(decodeIndex)) {
      throw new IllegalArgumentException("Unsupported actor/inventory opcode");
    }
    if (payload == null) {
      throw new IllegalArgumentException("Actor/inventory payload must not be null");
    }
    NativeWireCodec.Wire wire = NativeWireCodec.Wire.reader(payload);
    schema(decodeIndex, wire);
    wire.finish();
    return new NativeWireCodec.Decoded(decodeIndex, wire.values, wire.fields);
  }

  public static byte[] encode(int encodeIndex, Map<String, Object> lookup) {
    if (!OPCODES.contains(encodeIndex)) {
      throw new IllegalArgumentException("Unsupported actor/inventory opcode");
    }
    if (lookup == null) {
      throw new IllegalArgumentException("Actor/inventory lookup must not be null");
    }
    NativeWireCodec.Wire wire = NativeWireCodec.Wire.writer(lookup);
    schema(encodeIndex, wire);
    wire.finish();
    return wire.out.toByteArray();
  }

  private static int hash(String hashKey) {
    return NativeItemCodec.hash(hashKey);
  }

  private static float nonNegativeF32(NativeWireCodec.Wire wire, String key) {
    float value = wire.f32(key);
    if (value < 0.0f) {
      throw wire.error("Negative " + key + ": " + value);
    }
    return value;
  }

  private static long nonNegativeI16(NativeWireCodec.Wire wire, String key) {
    long value = wire.i16(key);
    if (value < 0L) {
      throw wire.error("Negative " + key + ": " + value);
    }
    return value;
  }

  private static long nonNegativeI32(NativeWireCodec.Wire wire, String key) {
    long value = wire.i32(key);
    if (value < 0L) {
      throw wire.error("Negative " + key + ": " + value);
    }
    return value;
  }

  private static long nonNegativeI64(NativeWireCodec.Wire wire, String key) {
    long value = wire.i64(key);
    if (value < 0L) {
      throw wire.error("Negative " + key + ": " + value);
    }
    return value;
  }

  public static byte[] skillLevel(
      String skillLevelKey,
      int skillLevelIndex,
      int inputSkillLevelIndex,
      int localSkillLevelIndex,
      boolean enabled) {
    if (skillLevelKey != null
        && !skillLevelKey.isBlank()
        && skillLevelIndex >= 0
        && localSkillLevelIndex >= 0
        && localSkillLevelIndex <= 65535) {
      LinkedHashMap orderedLookup = new LinkedHashMap();
      orderedLookup.put("Id", skillLevelKey);
      orderedLookup.put("Level", Long.valueOf((long) skillLevelIndex));
      orderedLookup.put("EventOptions", List.of());
      orderedLookup.put("BonusPoint", Long.valueOf(0L));
      orderedLookup.put("OidSkill", Long.valueOf(0L));
      orderedLookup.put("BonusCooldown", Float.valueOf(0.0F));
      orderedLookup.put("CatalapisConsumeCount", Long.valueOf(0L));
      orderedLookup.put("UseOverClockPoint", Long.valueOf(0L));
      return encode(
          6821,
          Map.of(
              "ActorSerial",
              Integer.toUnsignedLong(inputSkillLevelIndex),
              "Skills",
              List.of(Map.of("Value", orderedLookup)),
              "RemovedEventOptionSerials",
              List.of(),
              "IsLearnSkill",
              enabled ? 1L : 0L,
              "SkillTabIndex",
              (long) localSkillLevelIndex));
    } else {
      throw new IllegalArgumentException("Invalid skill state");
    }
  }

  private static void schema(int schemaIndex, NativeWireCodec.Wire wire) {
    switch (schemaIndex) {
      case 2300:
        wire.string("EquipTab");
        wire.u32("EquipSlot");
        nonNegativeF32(wire, "Durability");
        break;
      case 6821:
        visitSkillAndRemovedOptions(wire);
        break;
      case 19427:
        equipment(wire);
        break;
      case 25271:
        wire.string("PlayerId");

        for (String text : List.of("InventoryTab", "EquipTab")) {
          wire.list(
              text,
              52878,
              MIN_TAB_ENTRY_BYTES,
              wire2 -> {
                wire2.i32("Key");
                wire2.f32("Value");
              });
        }
        break;
      case 30112:
        visitDroppedInventoryActors(wire);
        break;
      case 43787:
        visitActorBuffs(wire);
        break;
      case 60812:
        wire.u32("TabIndex");
        item(wire, "ItemInfo");
        wire.u16("SlotIndex");
        wire.i32("DeltaStackCount");
        wire.u32("ChangeReason");
        wire.string("OldItemId");
        break;
      default:
        throw new IllegalArgumentException("Unsupported opcode");
    }
  }

  private static void visitSkillAndRemovedOptions(NativeWireCodec.Wire wire) {
    wire.u32("ActorSerial");
    wire.objects(
        "Skills",
        "Apple::Skill",
        MIN_SKILL_BYTES,
        inputWire -> {
          inputWire.string("Id");
          inputWire.u32("Level");
          NativeItemCodec.events(inputWire, "EventOptions");
          inputWire.u32("BonusPoint");
          inputWire.u64("OidSkill");
          inputWire.f32("BonusCooldown");
          nonNegativeI32(inputWire, "CatalapisConsumeCount");
          nonNegativeI16(inputWire, "UseOverClockPoint");
        });
    wire.list("RemovedEventOptionSerials", 14652, 4, localWire -> localWire.u32("Value"));
    wire.bool8("IsLearnSkill");
    wire.u16("SkillTabIndex");
  }

  private static void visitDroppedInventoryActors(NativeWireCodec.Wire wire) {
    wire.objects(
        "Items",
        "Apple::Logic::Actor",
        MIN_DROPPED_ACTOR_BYTES,
        wire3 -> {
          actor(wire3);
          long bool8 = wire3.bool8("ItemExists");
          if (bool8 != 0L) {
            wire3.u32("OwnerSerial");
            item(wire3, "ItemInstance");
            wire3.u32("DropNpcRankType");
          }
        });
  }

  private static void visitActorBuffs(NativeWireCodec.Wire wire) {
    wire.list(
        "Buffs",
        14652,
        MIN_BUFF_BYTES,
        wire4 ->
            wire4.object(
                "Value",
                "item_" + wire4.index,
                47950,
                wire5 -> {
                  for (String currentText :
                      List.of(
                          "Serial", "TargetSerial", "CasterSerial", "CasterOwnerSerial", "Hash")) {
                    wire5.u32(currentText);
                  }

                  wire5.u16("Level");
                  nonNegativeF32(wire5, "Duration");
                  wire5.u32("RandomSeed");
                }));
  }

  private static void item(NativeWireCodec.Wire wire, String itemKey) {
    wire.constant(itemKey + ".$fieldTag", 2, (long) hash(itemKey));
    wire.node(itemKey, NativeItemCodec::schema);
  }

  private static void pair(NativeWireCodec.Wire wire, String pairKey, String inputPairKey) {
    wire.object(
        pairKey,
        inputPairKey,
        45978,
        inputWire -> {
          inputWire.u16("Tab");
          inputWire.u16("Slot");
        });
  }

  private static void equipment(NativeWireCodec.Wire wire) {
    wire.string("PlayerId");
    wire.u32("Serial");
    wire.string("EquipmentChangeType");
    wire.list(
        "EquipInfo",
        52878,
        MIN_EQUIP_INFO_BYTES,
        inputWire -> {
          pair(inputWire, "Key", "item_first_" + inputWire.index);
          inputWire.constant("Value.$fieldTag", 2, (long) hash("item_second_" + inputWire.index));
          inputWire.node("Value", NativeItemCodec::schema);
        });

    for (String text : List.of("OldSubAvatarSlots", "NewSubAvatarSlots")) {
      wire.list(
          text,
          52878,
          MIN_SUB_AVATAR_BYTES,
          localWire -> {
            pair(localWire, "Key", "item_first_" + localWire.index);
            localWire.list(
                "Value", "item_second_" + localWire.index, 14652, 2, wire2 -> wire2.u16("Value"));
          });
    }

    NativeItemCodec.empty(wire, "AvatarSetVisualEffectInfos", 14652);
  }

  private static void actor(NativeWireCodec.Wire wire) {
    wire.u32("Serial");
    wire.string("ActionListId");
    wire.string("ActorId");

    for (String text : List.of("Position", "Direction", "Scale")) {
      wire.constant(text + ".$fieldTag", 2, (long) hash(text));
      wire.node(
          text,
          inputWire -> {
            inputWire.f32("X");
            inputWire.f32("Y");
            inputWire.f32("Z");
          });
    }

    wire.u32("ObjectType");
    wire.object(
        "Buffs",
        "Buffs",
        hash("Apple::BuffContainer"),
        localWire -> {
          localWire.objects(
              "List",
              "Apple::BuffInstance",
              MIN_ACTOR_BUFF_BYTES,
              wire2 -> {
                wire2.string("BuffId");

                for (String currentText :
                    List.of(
                        "Level", "Serial", "CasterSerial", "CasterOwnerSerial", "TargetSerial")) {
                  wire2.u32(currentText);
                }

                wire2.date("EndTime");
                nonNegativeF32(wire2, "Duration");
                wire2.u32("RandomSeed");
              });
          localWire.u32("NextSerial");
        });
    wire.string("DefaultActionId");
    wire.u32("RandomSeed");
    wire.string("Team");
    wire.u32("Level");
    wire.constant("CollisionGroup.$fieldTag", 2, (long) hash("CollisionGroup"));
    wire.u32("CollisionGroup");
    wire.bool8("IsControllable");
    nonNegativeI64(wire, "Hp");
    nonNegativeI64(wire, "MaxHp");
    wire.bool8("IsDead");
    nonNegativeI32(wire, "Mp");
    nonNegativeI32(wire, "MaxMp");
  }
}

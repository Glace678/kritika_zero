/* 【模块职责】验证 ActorInventoryNativeCodec 与 NativeItemCodec 编解码双向非负数值守卫及合法边界。
 * 【上游入口与下游输出】直接调用 ActorInventoryNativeCodec 与 NativeItemCodec 的 encode/decode/decodePrefix，校验拒包与回环。
 * 【线程模型与不变量】纯内存无状态单元测试；非负域拒绝负值并接受 0 边界，有符号差值与冷却修正保留负值语义。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更库存/物品协议校验后，先跑 build.py 再运行本类与 RecoveryRegression。
 */

package org.jfzr.zenith;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.protocol.ActorInventoryNativeCodec;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.NativeItemCodec;
import org.jfzr.protocol.NativeWireCodec;

public final class L044ActorInventoryCodecTest_PR1116 {
  private L044ActorInventoryCodecTest_PR1116() {}

  public static void main(String[] args) {
    verifyDurabilityOpcode2300();
    verifySkillOpcode6821();
    verifyActorBuffsOpcode43787();
    verifyDroppedActorOpcode30112();
    verifyInventoryItemOpcode60812();
    verifyNativeItemCodecGuards();
    System.out.println("L044_ACTOR_INVENTORY_CODEC_TEST passed=true");
  }

  private static void verifyDurabilityOpcode2300() {
    Map<String, Object> zero = Map.of("EquipTab", "EQUIP", "EquipSlot", 0L, "Durability", 0.0f);
    byte[] zeroBytes = ActorInventoryNativeCodec.encode(2300, zero);
    NativeWireCodec.Decoded decoded = ActorInventoryNativeCodec.decode(2300, zeroBytes);
    require(((Float) decoded.values().get("Durability")) == 0.0f, "2300 zero durability roundtrip");

    expectIllegalArg(
        () ->
            ActorInventoryNativeCodec.encode(
                2300, Map.of("EquipTab", "EQUIP", "EquipSlot", 0L, "Durability", -0.01f)),
        "2300 encode negative durability");

    byte[] forged = patchFloatField(zeroBytes, decoded, "Durability", -1.0f);
    expectIllegalArg(
        () -> ActorInventoryNativeCodec.decode(2300, forged), "2300 decode negative durability");
  }

  private static void verifySkillOpcode6821() {
    Map<String, Object> valid = skillPacket(-2.5f, 0L, 0L);
    byte[] validBytes = ActorInventoryNativeCodec.encode(6821, valid);
    NativeWireCodec.Decoded decoded = ActorInventoryNativeCodec.decode(6821, validBytes);
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> skills = (List<Map<String, Object>>) decoded.values().get("Skills");
    @SuppressWarnings("unchecked")
    Map<String, Object> skill = (Map<String, Object>) skills.get(0).get("Value");
    require(((Float) skill.get("BonusCooldown")) == -2.5f, "6821 negative BonusCooldown allowed");
    require(((Long) skill.get("CatalapisConsumeCount")) == 0L, "6821 zero CatalapisConsumeCount");
    require(((Long) skill.get("UseOverClockPoint")) == 0L, "6821 zero UseOverClockPoint");

    expectIllegalArg(
        () -> ActorInventoryNativeCodec.encode(6821, skillPacket(0.0f, -1L, 0L)),
        "6821 encode negative CatalapisConsumeCount");
    expectIllegalArg(
        () -> ActorInventoryNativeCodec.encode(6821, skillPacket(0.0f, 0L, -1L)),
        "6821 encode negative UseOverClockPoint");

    byte[] badConsume =
        patchIntField(validBytes, decoded, "Skills[0].Value.CatalapisConsumeCount", -1);
    expectIllegalArg(
        () -> ActorInventoryNativeCodec.decode(6821, badConsume),
        "6821 decode negative CatalapisConsumeCount");

    byte[] badOverclock =
        patchShortField(validBytes, decoded, "Skills[0].Value.UseOverClockPoint", (short) -1);
    expectIllegalArg(
        () -> ActorInventoryNativeCodec.decode(6821, badOverclock),
        "6821 decode negative UseOverClockPoint");
  }

  private static void verifyActorBuffsOpcode43787() {
    Map<String, Object> zero = buffPacket(0.0f);
    byte[] zeroBytes = ActorInventoryNativeCodec.encode(43787, zero);
    NativeWireCodec.Decoded decoded = ActorInventoryNativeCodec.decode(43787, zeroBytes);
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> buffs = (List<Map<String, Object>>) decoded.values().get("Buffs");
    @SuppressWarnings("unchecked")
    Map<String, Object> buff = (Map<String, Object>) buffs.get(0).get("Value");
    require(((Float) buff.get("Duration")) == 0.0f, "43787 zero Duration roundtrip");

    expectIllegalArg(
        () -> ActorInventoryNativeCodec.encode(43787, buffPacket(-0.5f)),
        "43787 encode negative Duration");

    byte[] badDuration = patchFloatField(zeroBytes, decoded, "Buffs[0].Value.Duration", -5.0f);
    expectIllegalArg(
        () -> ActorInventoryNativeCodec.decode(43787, badDuration),
        "43787 decode negative Duration");
  }

  private static void verifyDroppedActorOpcode30112() {
    Map<String, Object> zero = droppedActorPacket(0L, 0L, 0L, 0L);
    byte[] zeroBytes = ActorInventoryNativeCodec.encode(30112, zero);
    NativeWireCodec.Decoded decoded = ActorInventoryNativeCodec.decode(30112, zeroBytes);
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> items = (List<Map<String, Object>>) decoded.values().get("Items");
    @SuppressWarnings("unchecked")
    Map<String, Object> actor = (Map<String, Object>) items.get(0).get("Value");
    require(((Long) actor.get("Hp")) == 0L, "30112 zero Hp allowed");
    require(((Long) actor.get("MaxHp")) == 0L, "30112 zero MaxHp allowed");
    require(((Long) actor.get("Mp")) == 0L, "30112 zero Mp allowed");
    require(((Long) actor.get("MaxMp")) == 0L, "30112 zero MaxMp allowed");

    expectIllegalArg(
        () -> ActorInventoryNativeCodec.encode(30112, droppedActorPacket(-1L, 100L, 10L, 10L)),
        "30112 encode negative Hp");
    expectIllegalArg(
        () -> ActorInventoryNativeCodec.encode(30112, droppedActorPacket(0L, -1L, 10L, 10L)),
        "30112 encode negative MaxHp");
    expectIllegalArg(
        () -> ActorInventoryNativeCodec.encode(30112, droppedActorPacket(0L, 100L, -1L, 10L)),
        "30112 encode negative Mp");
    expectIllegalArg(
        () -> ActorInventoryNativeCodec.encode(30112, droppedActorPacket(0L, 100L, 10L, -1L)),
        "30112 encode negative MaxMp");

    for (String longField : List.of("Items[0].Value.Hp", "Items[0].Value.MaxHp")) {
      byte[] bad = patchLongField(zeroBytes, decoded, longField, -1L);
      expectIllegalArg(
          () -> ActorInventoryNativeCodec.decode(30112, bad), "30112 decode negative " + longField);
    }
    for (String intField : List.of("Items[0].Value.Mp", "Items[0].Value.MaxMp")) {
      byte[] bad = patchIntField(zeroBytes, decoded, intField, -1);
      expectIllegalArg(
          () -> ActorInventoryNativeCodec.decode(30112, bad), "30112 decode negative " + intField);
    }
  }

  private static void verifyInventoryItemOpcode60812() {
    Map<String, Object> item = validItemMap();
    Map<String, Object> packet =
        Map.of(
            "TabIndex", 0L,
            "ItemInfo", item,
            "SlotIndex", 1L,
            "DeltaStackCount", -3L,
            "ChangeReason", 0L,
            "OldItemId", "");
    byte[] bytes = ActorInventoryNativeCodec.encode(60812, packet);
    NativeWireCodec.Decoded decoded = ActorInventoryNativeCodec.decode(60812, bytes);
    require(
        ((Long) decoded.values().get("DeltaStackCount")) == -3L,
        "60812 negative DeltaStackCount must remain allowed");

    Map<String, Object> badItem = validItemMap();
    badItem.put("StackCount", -1L);
    expectIllegalArg(
        () ->
            ActorInventoryNativeCodec.encode(
                60812,
                Map.of(
                    "TabIndex", 0L,
                    "ItemInfo", badItem,
                    "SlotIndex", 1L,
                    "DeltaStackCount", 0L,
                    "ChangeReason", 0L,
                    "OldItemId", "")),
        "60812 encode nested negative item StackCount");
  }

  private static void verifyNativeItemCodecGuards() {
    Map<String, Object> zeroItem = validItemMap();
    byte[] encoded = NativeItemCodec.encode(zeroItem);
    NativeWireCodec.Decoded decoded = NativeItemCodec.decode(encoded);
    NativeItemCodec.Parsed parsed = NativeItemCodec.decodePrefix(encoded, 0);
    require(parsed.end() == encoded.length, "NativeItemCodec decodePrefix exact length");
    require(((Long) decoded.values().get("StackCount")) == 0L, "zero StackCount allowed");
    require(((Float) decoded.values().get("Durability")) == 0.0f, "zero Durability allowed");
    require(((Float) decoded.values().get("MaxDurability")) == 0.0f, "zero MaxDurability allowed");
    require(((Long) decoded.values().get("EnhanceLevel")) == 0L, "zero EnhanceLevel allowed");
    require(((Long) decoded.values().get("GoldValue")) == 0L, "zero GoldValue allowed");

    for (String intField : List.of("StackCount", "EnhanceLevel", "GoldValue")) {
      Map<String, Object> badMap = validItemMap();
      badMap.put(intField, -1L);
      expectIllegalArg(
          () -> NativeItemCodec.encode(badMap), "NativeItemCodec encode negative " + intField);

      byte[] badBytes = patchIntField(encoded, decoded, intField, -1);
      expectIllegalArg(
          () -> NativeItemCodec.decode(badBytes), "NativeItemCodec decode negative " + intField);
      expectIllegalArg(
          () -> NativeItemCodec.decodePrefix(badBytes, 0),
          "NativeItemCodec decodePrefix negative " + intField);
    }

    for (String floatField : List.of("Durability", "MaxDurability")) {
      Map<String, Object> badMap = validItemMap();
      badMap.put(floatField, -0.25f);
      expectIllegalArg(
          () -> NativeItemCodec.encode(badMap), "NativeItemCodec encode negative " + floatField);

      byte[] badBytes = patchFloatField(encoded, decoded, floatField, -0.25f);
      expectIllegalArg(
          () -> NativeItemCodec.decode(badBytes), "NativeItemCodec decode negative " + floatField);
      expectIllegalArg(
          () -> NativeItemCodec.decodePrefix(badBytes, 0),
          "NativeItemCodec decodePrefix negative " + floatField);
    }
  }

  private static Map<String, Object> validItemMap() {
    return new LinkedHashMap<>(
        NativeItemCodec.basic(
            ItemHash.of("L044_TEST_ITEM"),
            1001L,
            0,
            "COMMON",
            0.0f,
            0.0f,
            Map.of(),
            0L,
            0L,
            List.of()));
  }

  private static Map<String, Object> skillPacket(
      float bonusCooldown, long catalapisConsumeCount, long useOverClockPoint) {
    Map<String, Object> skill = new LinkedHashMap<>();
    skill.put("Id", "SKILL_TEST");
    skill.put("Level", 1L);
    skill.put("EventOptions", List.of());
    skill.put("BonusPoint", 0L);
    skill.put("OidSkill", 0L);
    skill.put("BonusCooldown", bonusCooldown);
    skill.put("CatalapisConsumeCount", catalapisConsumeCount);
    skill.put("UseOverClockPoint", useOverClockPoint);
    return Map.of(
        "ActorSerial", 1L,
        "Skills", List.of(Map.of("Value", skill)),
        "RemovedEventOptionSerials", List.of(),
        "IsLearnSkill", 0L,
        "SkillTabIndex", 0L);
  }

  private static Map<String, Object> buffPacket(float duration) {
    Map<String, Object> buff = new LinkedHashMap<>();
    buff.put("Serial", 1L);
    buff.put("TargetSerial", 2L);
    buff.put("CasterSerial", 2L);
    buff.put("CasterOwnerSerial", 2L);
    buff.put("Hash", 3L);
    buff.put("Level", 1L);
    buff.put("Duration", duration);
    buff.put("RandomSeed", 7L);
    return Map.of("Buffs", List.of(Map.of("Value", buff)));
  }

  private static Map<String, Object> droppedActorPacket(long hp, long maxHp, long mp, long maxMp) {
    Map<String, Object> vec = Map.of("X", 0.0f, "Y", 0.0f, "Z", 0.0f);
    Map<String, Object> actor = new LinkedHashMap<>();
    actor.put("Serial", 10L);
    actor.put("ActionListId", "ACT");
    actor.put("ActorId", "ACTOR");
    actor.put("Position", vec);
    actor.put("Direction", vec);
    actor.put("Scale", vec);
    actor.put("ObjectType", 0L);
    actor.put("Buffs", Map.of("List", List.of(), "NextSerial", 1L));
    actor.put("DefaultActionId", "IDLE");
    actor.put("RandomSeed", 1L);
    actor.put("Team", "ALLY");
    actor.put("Level", 1L);
    actor.put("CollisionGroup", 0L);
    actor.put("IsControllable", 0L);
    actor.put("Hp", hp);
    actor.put("MaxHp", maxHp);
    actor.put("IsDead", 1L);
    actor.put("Mp", mp);
    actor.put("MaxMp", maxMp);
    actor.put("ItemExists", 0L);
    return Map.of("Items", List.of(Map.of("Value", actor)));
  }

  private static NativeWireCodec.Field findField(NativeWireCodec.Decoded decoded, String name) {
    for (NativeWireCodec.Field field : decoded.fields()) {
      if (field.name().equals(name)) {
        return field;
      }
    }
    throw new AssertionError("Missing wire field " + name);
  }

  private static byte[] patchFloatField(
      byte[] source, NativeWireCodec.Decoded decoded, String name, float value) {
    NativeWireCodec.Field field = findField(decoded, name);
    byte[] copy = source.clone();
    ByteBuffer.wrap(copy, field.offset(), 4).order(ByteOrder.LITTLE_ENDIAN).putFloat(value);
    return copy;
  }

  private static byte[] patchShortField(
      byte[] source, NativeWireCodec.Decoded decoded, String name, short value) {
    NativeWireCodec.Field field = findField(decoded, name);
    byte[] copy = source.clone();
    ByteBuffer.wrap(copy, field.offset(), 2).order(ByteOrder.LITTLE_ENDIAN).putShort(value);
    return copy;
  }

  private static byte[] patchIntField(
      byte[] source, NativeWireCodec.Decoded decoded, String name, int value) {
    NativeWireCodec.Field field = findField(decoded, name);
    byte[] copy = source.clone();
    ByteBuffer.wrap(copy, field.offset(), 4).order(ByteOrder.LITTLE_ENDIAN).putInt(value);
    return copy;
  }

  private static byte[] patchLongField(
      byte[] source, NativeWireCodec.Decoded decoded, String name, long value) {
    NativeWireCodec.Field field = findField(decoded, name);
    byte[] copy = source.clone();
    ByteBuffer.wrap(copy, field.offset(), 8).order(ByteOrder.LITTLE_ENDIAN).putLong(value);
    return copy;
  }

  private static void expectIllegalArg(Runnable action, String label) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException for " + label);
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}

/*
 * 【模块职责】定义场景角色快照的原生字段。
 * 【上游入口与下游输出】RoleBusinessFrames 与 RoleListBuilder 输出 0x1DD9，并复用角色身份和动态段。
 * 【线程模型与不变量】单包投影不决定房间中的真实角色位置；序号、角色名和外观须同源。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改字段后跑 zenith_native_journey.py 的进图与切区过程。
 */
package org.jfzr.protocol;

import java.util.List;
import java.util.Map;

public final class RoleScenePlayerNativeCodec {
  public static final int OPCODE = 7641;

  private RoleScenePlayerNativeCodec() {}

  private static int hash(String hashKey) {
    return NativeWireCodec.hash(hashKey);
  }

  public static NativeWireCodec.Decoded decode(byte[] payload) {
    NativeWireCodec.Wire wire = new NativeWireCodec.Wire(payload, null);
    schema(wire);
    wire.finish();
    return new NativeWireCodec.Decoded(7641, wire.values, wire.fields);
  }

  public static byte[] encode(Map<String, Object> lookup) {
    NativeWireCodec.Wire wire = new NativeWireCodec.Wire(null, lookup);
    schema(wire);
    wire.finish();
    return wire.out.toByteArray();
  }

  private static void schema(NativeWireCodec.Wire wire) {
    wire.object(
        "Player", "Player", hash("Apple::Logic::Actor"), RoleScenePlayerNativeCodec::player);
    wire.object(
        "Status",
        "Status",
        hash("Apple::Logic::EncryptedStatusContainer"),
        EncryptedStatusNativeCodec::schema);
    RolePlayerInfoNativeCodec.skills(wire);
    RoleOtherPlayerNativeCodec.renderItems(wire);
    wire.bool8("IsStageMaster");
    wire.u32("BenefitType");
    wire.u16("SelectedSkillTabIndex");
    wire.bool8("IsMembership");
    RoleDynamicNativeCodec.vectorMap(wire, "SubAvatarSlots");
    NativeItemCodec.empty(wire, "ImprintingSlots", 52878);
    RolePlayerInfoNativeCodec.itemEffects(wire);
    NativeItemCodec.empty(wire, "AvatarSetVisualEffectInfos", 14652);
    wire.u32("VipStep");
    wire.string("GraduateMentorName");
  }

  private static void player(NativeWireCodec.Wire wire) {
    wire.u32("Serial");
    wire.string("ActionListId");
    wire.string("ActorId");

    for (String text : List.of("Position", "Direction", "Scale")) {
      wire.constant(text + ".$fieldTag", 2, (long) hash(text));
      wire.node(text, inputWire -> RoleOtherPlayerNativeCodec.floats(inputWire, "X", "Y", "Z"));
    }

    wire.u32("ObjectType");
    wire.object("Buffs", "Buffs", hash("Apple::BuffContainer"), RolePlayerInfoNativeCodec::buffs);
    wire.string("DefaultActionId");
    wire.u32("RandomSeed");
    wire.string("Team");
    wire.u32("Level");
    wire.constant("CollisionGroup.$fieldTag", 2, (long) hash("CollisionGroup"));
    wire.u32("CollisionGroup");
    wire.bool8("IsControllable");
    wire.i64("Hp");
    wire.i64("MaxHp");
    wire.bool8("IsDead");
    wire.i32("Mp");
    wire.i32("MaxMp");
    wire.u64("PlayerSerial");
    wire.string("ClassType");
    wire.object(
        "CustomizingData",
        "CustomizingData",
        hash("Apple::CustomizingData"),
        RoleOtherPlayerNativeCodec::customizing);
    wire.u32("TierAttackPower");
    wire.bool8("IsAwaken");

    for (String currentText : List.of("AwakeningPoints", "GameSps", "GameOverClockSps")) {
      RoleDynamicNativeCodec.vector(wire, currentText);
    }

    wire.strings("SelectedTitleIds");
    wire.list(
        "PetSerials",
        52878,
        localWire -> {
          localWire.u32("Key");
          localWire.u32("Value");
        });
    wire.u32("VehicleHash");
    wire.u32("VehicleSerial");
    wire.i32("BaseStatusSkillLevel");
    wire.bool8("IsOvercome");
    wire.i32("CatalapisExModeUseCount");
    wire.bool8("IsBaseStatusChangedByBuff");
    wire.constant("TransformNpcHash.$fieldTag", 2, (long) hash("TransformNpcHash"));
    wire.u32("TransformNpcHash");
  }
}

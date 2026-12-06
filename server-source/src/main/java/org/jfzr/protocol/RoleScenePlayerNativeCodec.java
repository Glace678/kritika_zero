package org.jfzr.protocol;

import java.util.List;
import java.util.Map;

public final class RoleScenePlayerNativeCodec {
  public static final int OPCODE = 7641;

  private RoleScenePlayerNativeCodec() {
  }

  private static int hash(String var0) {
    return NativeWireCodec.hash(var0);
  }

  public static NativeWireCodec.Decoded decode(byte[] var0) {
    NativeWireCodec.Wire var1 = new NativeWireCodec.Wire(var0, null);
    schema(var1);
    var1.finish();
    return new NativeWireCodec.Decoded(7641, var1.values, var1.fields);
  }

  public static byte[] encode(Map<String, Object> var0) {
    NativeWireCodec.Wire var1 = new NativeWireCodec.Wire(null, var0);
    schema(var1);
    var1.finish();
    return var1.out.toByteArray();
  }

  private static void schema(NativeWireCodec.Wire var0) {
    var0.object("Player", "Player", hash("Apple::Logic::Actor"), RoleScenePlayerNativeCodec::player);
    var0.object("Status", "Status", hash("Apple::Logic::EncryptedStatusContainer"), EncryptedStatusNativeCodec::schema);
    RolePlayerInfoNativeCodec.skills(var0);
    RoleOtherPlayerNativeCodec.renderItems(var0);
    var0.bool8("IsStageMaster");
    var0.u32("BenefitType");
    var0.u16("SelectedSkillTabIndex");
    var0.bool8("IsMembership");
    RoleDynamicNativeCodec.vectorMap(var0, "SubAvatarSlots");
    NativeItemCodec.empty(var0, "ImprintingSlots", 52878);
    RolePlayerInfoNativeCodec.itemEffects(var0);
    NativeItemCodec.empty(var0, "AvatarSetVisualEffectInfos", 14652);
    var0.u32("VipStep");
    var0.string("GraduateMentorName");
  }

  private static void player(NativeWireCodec.Wire var0) {
    var0.u32("Serial");
    var0.string("ActionListId");
    var0.string("ActorId");

    for (String var2 : List.of("Position", "Direction", "Scale")) {
      var0.constant(var2 + ".$fieldTag", 2, (long)hash(var2));
      var0.node(var2, var0x -> RoleOtherPlayerNativeCodec.floats(var0x, "X", "Y", "Z"));
    }

    var0.u32("ObjectType");
    var0.object("Buffs", "Buffs", hash("Apple::BuffContainer"), RolePlayerInfoNativeCodec::buffs);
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
    var0.u64("PlayerSerial");
    var0.string("ClassType");
    var0.object("CustomizingData", "CustomizingData", hash("Apple::CustomizingData"), RoleOtherPlayerNativeCodec::customizing);
    var0.u32("TierAttackPower");
    var0.bool8("IsAwaken");

    for (String var4 : List.of("AwakeningPoints", "GameSps", "GameOverClockSps")) {
      RoleDynamicNativeCodec.vector(var0, var4);
    }

    var0.strings("SelectedTitleIds");
    var0.list("PetSerials", 52878, var0x -> {
      var0x.u32("Key");
      var0x.u32("Value");
    });
    var0.u32("VehicleHash");
    var0.u32("VehicleSerial");
    var0.i32("BaseStatusSkillLevel");
    var0.bool8("IsOvercome");
    var0.i32("CatalapisExModeUseCount");
    var0.bool8("IsBaseStatusChangedByBuff");
    var0.constant("TransformNpcHash.$fieldTag", 2, (long)hash("TransformNpcHash"));
    var0.u32("TransformNpcHash");
  }
}

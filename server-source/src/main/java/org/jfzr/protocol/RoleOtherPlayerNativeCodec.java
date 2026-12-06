package org.jfzr.protocol;

import java.nio.charset.StandardCharsets;
import java.util.Map;

public final class RoleOtherPlayerNativeCodec {
  public static final int OPCODE = 24299;

  private RoleOtherPlayerNativeCodec() {
  }

  private static int hash(String var0) {
    return NativeWireCodec.hash(var0);
  }

  public static NativeWireCodec.Decoded decode(byte[] var0) {
    NativeWireCodec.Wire var1 = new NativeWireCodec.Wire(var0, null);
    schema(var1);
    var1.finish();
    return new NativeWireCodec.Decoded(24299, var1.values, var1.fields);
  }

  public static byte[] encode(Map<String, Object> var0) {
    NativeWireCodec.Wire var1 = new NativeWireCodec.Wire(null, var0);
    schema(var1);
    var1.finish();
    return var1.out.toByteArray();
  }

  private static void schema(NativeWireCodec.Wire var0) {
    var0.object("Player", "Player", hash("Apple::Logic::SimpleActor"), var0x -> {
      var0x.u32("Serial");
      var0x.string("ActorId");
      var0x.node("Position", var0xx -> floats(var0xx, "X", "Y", "Z"));
      var0x.node("Direction", var0xx -> floats(var0xx, "X", "Z"));
      var0x.u32("ObjectType");
      var0x.integer("Level", 1, false);
      var0x.i64("MaxHp");
      var0x.i32("MaxMp");
      var0x.string("ClassType");
      var0x.u64("OidPlayer");
      var0x.list("PetSerials", 52878, var0xx -> {
        var0xx.u32("Key");
        var0xx.u32("Value");
      });
      var0x.u32("VehicleHash");
      var0x.u32("VehicleSerial");
      var0x.object("CustomizingData", "CustomizingData", hash("Apple::CustomizingData"), RoleOtherPlayerNativeCodec::customizing);
      var0x.strings("SelectedTitleIds");
      var0x.bool8("IsOvercome");
      var0x.u32("TransformNpcHash");
    });
    var0.objects("Status", "pair", var0x -> {
      var0x.u32("Key");
      narrow(var0x, "Value");
    });
    renderItems(var0);
    var0.u32("BenefitType");
    var0.bool8("IsMembership");
    var0.bool8("DisableWeaponInVillage");
    RoleDynamicNativeCodec.boolMap(var0, "HiddenEquipments");
    RoleDynamicNativeCodec.vectorMap(var0, "SubAvatarSlots");
    var0.u32("NameDecoboard");
    var0.u32("SpeechBubble");
    NativeItemCodec.empty(var0, "AvatarSetVisualEffectInfos", 14652);
    var0.u32("VipStep");
    var0.string("GraduateMentorName");
  }

  static void floats(NativeWireCodec.Wire var0, String... var1) {
    for (String var5 : var1) {
      var0.f32(var5);
    }
  }

  static void customizing(NativeWireCodec.Wire var0) {
    var0.objects("CustomizingPartDatas", "Apple::CustomizingData::CustomizingPartData", var0x -> {
      var0x.string("PartType");
      var0x.integer("SelectedMeshInfoIndex", 1, true);
      var0x.integer("SelectedPart1ColorIndex", 1, true);
      var0x.integer("SelectedPart2ColorIndex", 1, true);
    });
    var0.i32("SelectedSkinColorIndex");
  }

  static void renderItems(NativeWireCodec.Wire var0) {
    var0.list("MinimumEquipRenderInfos", 52878, var0x -> {
      var0x.object("Key", "item_first_" + var0x.index, hash("pair"), var0xx -> {
        var0xx.u16("Tab");
        var0xx.u16("Slot");
      });
      var0x.object("Value", "item_second_" + var0x.index, hash("Apple::RenderItem"), RoleOtherPlayerNativeCodec::renderItem);
    });
  }

  private static void renderItem(NativeWireCodec.Wire var0) {
    var0.string("ItemId");
    if (!((String)var0.values.get("ItemId")).isEmpty()) {
      var0.string("OptionId");
      var0.i32("EnhanceLevel");
      var0.f32("Durability");
      var0.bool8("IsVisible");
      var0.bool8("IsBroken");
      var0.string("GradeId");
      var0.string("GivenName");
      var0.list("ChannelColors", 14652, var0x -> floats(var0x, "R", "G", "B", "A"));
      var0.string("PetInfoId");
      var0.i32("PetExp");
    }
  }

  static void narrow(NativeWireCodec.Wire var0, String var1) {
    String var3;
    int var2 = var0.position();
    if (var0.reading) {
      int var4 = (int)var0.raw(2, 0L);
      if (var4 < 1) {
        throw var0.error("Missing narrow string NUL");
      }

      var0.need(var4);
      if (var0.body[var0.root.pos + var4 - 1] != 0) {
        throw var0.error("Unterminated narrow string");
      }

      var3 = new String(var0.body, var0.root.pos, var4 - 1, StandardCharsets.UTF_8);
      var0.root.pos += var4;
      if (var3.indexOf(0) >= 0) {
        throw var0.error("Embedded narrow string NUL");
      }

      var0.values.put(var1, var3);
    } else {
      if (!(var0.input(var1) instanceof String)) {
        throw var0.error("Expected narrow string");
      }
      var3 = (String)var0.input(var1);

      byte[] var5 = var3.getBytes(StandardCharsets.UTF_8);
      if (var5.length > 65534 || var3.indexOf(0) >= 0) {
        throw var0.error("Invalid narrow string");
      }

      var0.raw(2, (long)(var5.length + 1));
      var0.out.writeBytes(var5);
      var0.raw(1, 0L);
    }

    var0.field(var1, "narrow-string", var2, var3);
  }
}

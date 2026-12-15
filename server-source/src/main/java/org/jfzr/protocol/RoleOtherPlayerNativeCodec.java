/*
 * 【模块职责】编解码其他角色的原生快照。
 * 【上游入口与下游输出】RoleBusinessFrames 与 RoleListBuilder 生成 0x5EEB，对应布局复用角色动态读写。
 * 【线程模型与不变量】按被观察的角色取投影；不改其会话，正文不应混入观察者自己的装备。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改布局后用 p4_feature_completion_e2e.py 核对同账号切角时的快照归属。
 */
package org.jfzr.protocol;

import java.nio.charset.StandardCharsets;
import java.util.Map;

public final class RoleOtherPlayerNativeCodec {
  public static final int OPCODE = 24299;

  private RoleOtherPlayerNativeCodec() {}

  private static int hash(String hashKey) {
    return NativeWireCodec.hash(hashKey);
  }

  public static NativeWireCodec.Decoded decode(byte[] payload) {
    NativeWireCodec.Wire wire = new NativeWireCodec.Wire(payload, null);
    schema(wire);
    wire.finish();
    return new NativeWireCodec.Decoded(24299, wire.values, wire.fields);
  }

  public static byte[] encode(Map<String, Object> lookup) {
    NativeWireCodec.Wire wire = new NativeWireCodec.Wire(null, lookup);
    schema(wire);
    wire.finish();
    return wire.out.toByteArray();
  }

  private static void schema(NativeWireCodec.Wire wire) {
    wire.object(
        "Player",
        "Player",
        hash("Apple::Logic::SimpleActor"),
        inputWire -> {
          inputWire.u32("Serial");
          inputWire.string("ActorId");
          inputWire.node("Position", localWire -> floats(localWire, "X", "Y", "Z"));
          inputWire.node("Direction", wire2 -> floats(wire2, "X", "Z"));
          inputWire.u32("ObjectType");
          inputWire.integer("Level", 1, false);
          inputWire.i64("MaxHp");
          inputWire.i32("MaxMp");
          inputWire.string("ClassType");
          inputWire.u64("OidPlayer");
          inputWire.list(
              "PetSerials",
              52878,
              wire3 -> {
                wire3.u32("Key");
                wire3.u32("Value");
              });
          inputWire.u32("VehicleHash");
          inputWire.u32("VehicleSerial");
          inputWire.object(
              "CustomizingData",
              "CustomizingData",
              hash("Apple::CustomizingData"),
              RoleOtherPlayerNativeCodec::customizing);
          inputWire.strings("SelectedTitleIds");
          inputWire.bool8("IsOvercome");
          inputWire.u32("TransformNpcHash");
        });
    wire.objects(
        "Status",
        "pair",
        wire4 -> {
          wire4.u32("Key");
          narrow(wire4, "Value");
        });
    renderItems(wire);
    wire.u32("BenefitType");
    wire.bool8("IsMembership");
    wire.bool8("DisableWeaponInVillage");
    RoleDynamicNativeCodec.boolMap(wire, "HiddenEquipments");
    RoleDynamicNativeCodec.vectorMap(wire, "SubAvatarSlots");
    wire.u32("NameDecoboard");
    wire.u32("SpeechBubble");
    NativeItemCodec.empty(wire, "AvatarSetVisualEffectInfos", 14652);
    wire.u32("VipStep");
    wire.string("GraduateMentorName");
  }

  static void floats(NativeWireCodec.Wire wire, String... parts) {
    for (String text : parts) {
      wire.f32(text);
    }
  }

  static void customizing(NativeWireCodec.Wire wire) {
    wire.objects(
        "CustomizingPartDatas",
        "Apple::CustomizingData::CustomizingPartData",
        inputWire -> {
          inputWire.string("PartType");
          inputWire.integer("SelectedMeshInfoIndex", 1, true);
          inputWire.integer("SelectedPart1ColorIndex", 1, true);
          inputWire.integer("SelectedPart2ColorIndex", 1, true);
        });
    wire.i32("SelectedSkinColorIndex");
  }

  static void renderItems(NativeWireCodec.Wire wire) {
    wire.list(
        "MinimumEquipRenderInfos",
        52878,
        inputWire -> {
          inputWire.object(
              "Key",
              "item_first_" + inputWire.index,
              hash("pair"),
              localWire -> {
                localWire.u16("Tab");
                localWire.u16("Slot");
              });
          inputWire.object(
              "Value",
              "item_second_" + inputWire.index,
              hash("Apple::RenderItem"),
              RoleOtherPlayerNativeCodec::renderItem);
        });
  }

  private static void renderItem(NativeWireCodec.Wire wire) {
    wire.string("ItemId");
    if (!((String) wire.values.get("ItemId")).isEmpty()) {
      wire.string("OptionId");
      wire.i32("EnhanceLevel");
      wire.f32("Durability");
      wire.bool8("IsVisible");
      wire.bool8("IsBroken");
      wire.string("GradeId");
      wire.string("GivenName");
      wire.list("ChannelColors", 14652, inputWire -> floats(inputWire, "R", "G", "B", "A"));
      wire.string("PetInfoId");
      wire.i32("PetExp");
    }
  }

  static void narrow(NativeWireCodec.Wire wire, String narrowKey) {
    String text;
    int position = wire.position();
    if (wire.reading) {
      int raw = (int) wire.raw(2, 0L);
      if (raw < 1) {
        throw wire.error("Missing narrow string NUL");
      }

      wire.need(raw);
      if (wire.body[wire.root.pos + raw - 1] != 0) {
        throw wire.error("Unterminated narrow string");
      }

      text = new String(wire.body, wire.root.pos, raw - 1, StandardCharsets.UTF_8);
      wire.root.pos += raw;
      if (text.indexOf(0) >= 0) {
        throw wire.error("Embedded narrow string NUL");
      }

      wire.values.put(narrowKey, text);
    } else {
      if (!(wire.input(narrowKey) instanceof String)) {
        throw wire.error("Expected narrow string");
      }
      text = (String) wire.input(narrowKey);

      byte[] payload = text.getBytes(StandardCharsets.UTF_8);
      if (payload.length > 65534 || text.indexOf(0) >= 0) {
        throw wire.error("Invalid narrow string");
      }

      wire.raw(2, (long) (payload.length + 1));
      wire.out.writeBytes(payload);
      wire.raw(1, 0L);
    }

    wire.field(narrowKey, "narrow-string", position, text);
  }
}

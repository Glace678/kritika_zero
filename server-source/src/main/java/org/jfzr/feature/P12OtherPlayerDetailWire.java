/* 【模块职责】编码 0x2F5A 他人角色详情帧的 12 个二进制容器载荷（装备、染色、捏脸、显隐、解锁槽、称号与属性）。
 * 【上游入口与下游输出】供 P12TownConvenienceService 调用，按 RoleOtherPlayerNativeCodec 与 QuestEquipUnlockSnapshot 原生布局输出 ContainerPayload。
 * 【线程模型与不变量】纯无状态静态编码器；空集合返回 null，不写库、不修改会话状态。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整元素布局后运行 P12OtherPlayerDetailRegression 与 P12AllWavesRegression 校验全字段反序列化。
 */

package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
import java.util.AbstractMap.SimpleImmutableEntry;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.feature.CharacterAppearanceService.AppearanceSnapshot;
import org.jfzr.feature.CharacterAppearanceService.RgbaColor;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;

final class P12OtherPlayerDetailWire {
  static final int TYPE_PAIR = OpcodeHash.hash16("pair");
  static final int TYPE_RENDER_ITEM = OpcodeHash.hash16("Apple::RenderItem");
  static final int TAG_CHANNEL_COLORS = OpcodeHash.hash16("ChannelColors");
  static final int TYPE_CUSTOM_PART =
      OpcodeHash.hash16("Apple::CustomizingData::CustomizingPartData");

  private P12OtherPlayerDetailWire() {}

  record CustomPart(String partType, int meshIndex, int color1, int color2) {}

  static String decodeTargetName(byte[] body) {
    if (body == null || body.length < 4) {
      return "";
    }
    int codeUnits = (body[0] & 0xFF) | ((body[1] & 0xFF) << 8);
    int totalBytes = 2 + codeUnits * 2;
    if (codeUnits < 2 || totalBytes > body.length
        || body[totalBytes - 2] != 0 || body[totalBytes - 1] != 0) {
      return "";
    }
    String raw = new String(body, 2, (codeUnits - 1) * 2, StandardCharsets.UTF_16LE);
    return raw.indexOf(0) >= 0 ? "" : raw.trim();
  }

  static void putContainers(
      Map<Integer, Integer> tolerances,
      Map<String, Double> stats,
      AppearanceSnapshot appearance,
      EquipmentSnapshot equipment,
      List<CustomPart> customParts,
      List<Integer> unlockedSlots,
      List<String> selectedTitles,
      Map<String, Object> overrides) {
    putContainers(
        tolerances,
        stats,
        appearance,
        equipment,
        Map.of(),
        customParts,
        unlockedSlots,
        selectedTitles,
        overrides);
  }

  static void putContainers(
      Map<Integer, Integer> tolerances,
      Map<String, Double> stats,
      AppearanceSnapshot appearance,
      EquipmentSnapshot equipment,
      Map<Long, String> givenNames,
      List<CustomPart> customParts,
      List<Integer> unlockedSlots,
      List<String> selectedTitles,
      Map<String, Object> overrides) {
    if (!tolerances.isEmpty()) {
      overrides.put("Tolerances", encodeIntMap(tolerances));
    }
    if (!stats.isEmpty()) {
      overrides.put("DefaultStatusData", encodeStringFloatMap(stats));
    }
    ContainerPayload equipPayload = encodeEquipInfo(appearance, equipment, givenNames);
    if (equipPayload != null) {
      overrides.put("EquipInfo", equipPayload);
    }
    if (!customParts.isEmpty()) {
      overrides.put("CustomizingPartDatas", encodeCustomizingParts(customParts));
    }
    if (appearance != null && !appearance.avatarVisibility().isEmpty()) {
      overrides.put("AvatarVisibleInfo", encodeAvatarVisibleInfo(appearance.avatarVisibility()));
    }
    if (!unlockedSlots.isEmpty()) {
      overrides.put("UnlockedEquipSlotList", encodeUnlockedSlots(unlockedSlots));
    }
    if (!selectedTitles.isEmpty()) {
      overrides.put("SelectedTitles", encodeWideStringArray(selectedTitles));
    }
  }

  static ContainerPayload encodeEquipInfo(
      AppearanceSnapshot appearance, EquipmentSnapshot equipment) {
    return encodeEquipInfo(appearance, equipment, Map.of());
  }

  static ContainerPayload encodeEquipInfo(
      AppearanceSnapshot appearance, EquipmentSnapshot equipment, Map<Long, String> givenNames) {
    Map<Long, String> safeGivenNames = givenNames == null ? Map.of() : givenNames;
    Map<String, Map.Entry<byte[], byte[]>> merged = new java.util.LinkedHashMap<>();
    if (equipment != null) {
      for (var item : equipment.items()) {
        int slot = equipment.slotIndices().getOrDefault(item.slot(), 0);
        byte[] key = new PacketWriter().u16(0).u16(slot).toByteArray();
        String grade = item.grade() == null ? "" : item.grade();
        String givenName = safeGivenNames.getOrDefault(item.serial(), "");
        byte[] val =
            encodeRenderItem(
                item.definitionId(), item.enhanceLevel(), item.durability(),
                true, item.durability() <= 0.0F, grade, givenName, List.of(), "");
        merged.put("0:" + slot, new SimpleImmutableEntry<>(key, val));
      }
    }
    if (appearance != null) {
      for (var p : appearance.displayedParts()) {
        byte[] key = new PacketWriter().u16(p.tab()).u16(p.slot()).toByteArray();
        byte[] val =
            encodeRenderItem(
                p.itemId(), p.enhanceLevel(), p.durability(), p.visible(),
                p.broken(), p.gradeId(), p.givenName(), p.channelColors(), p.petInfoId());
        merged.put(p.tab() + ":" + p.slot(), new SimpleImmutableEntry<>(key, val));
      }
    }
    return merged.isEmpty()
        ? null
        : ContainerPayload.mapOf(new ArrayList<>(merged.values()), TYPE_PAIR, TYPE_RENDER_ITEM);
  }

  private static byte[] encodeRenderItem(
      String itemId, int enhance, float durability, boolean visible, boolean broken,
      String gradeId, String givenName, List<RgbaColor> colors, String petInfoId) {
    PacketWriter w = new PacketWriter().bytes(RoleListBuilder.wstr(itemId));
    if (!itemId.isEmpty()) {
      int visByte = visible ? 1 : 0;
      int brokenByte = broken ? 1 : 0;
      w.bytes(RoleListBuilder.wstr(""))
          .u32(enhance)
          .f32(durability)
          .u8(visByte)
          .u8(brokenByte)
          .bytes(RoleListBuilder.wstr(gradeId))
          .bytes(RoleListBuilder.wstr(givenName == null ? "" : givenName))
          .u16(TAG_CHANNEL_COLORS)
          .u16(P12BinaryWireCodec.ARRAY_TYPE_TAG)
          .u32(colors.size());
      for (RgbaColor color : colors) {
        w.f32(color.r()).f32(color.g()).f32(color.b()).f32(color.a());
      }
      w.bytes(RoleListBuilder.wstr(petInfoId)).u32(0L);
    }
    return w.toByteArray();
  }

  static ContainerPayload encodeCustomizingParts(List<CustomPart> parts) {
    List<byte[]> items = new ArrayList<>(parts.size());
    for (CustomPart part : parts) {
      byte[] raw =
          new PacketWriter()
              .bytes(RoleListBuilder.wstr(part.partType()))
              .u8(part.meshIndex() & 0xFF)
              .u8(part.color1() & 0xFF)
              .u8(part.color2() & 0xFF)
              .toByteArray();
      items.add(raw);
    }
    return ContainerPayload.arrayOf(items, TYPE_CUSTOM_PART);
  }

  static ContainerPayload encodeAvatarVisibleInfo(Map<Integer, Map<Integer, Boolean>> vis) {
    List<Map.Entry<byte[], byte[]>> entries = new ArrayList<>(vis.size());
    for (var group : new TreeMap<>(vis).entrySet()) {
      byte[] key = new PacketWriter().u32(group.getKey()).toByteArray();
      PacketWriter val = new PacketWriter().u32(group.getValue().size());
      for (var slotEntry : new TreeMap<>(group.getValue()).entrySet()) {
        val.u32(slotEntry.getKey()).u8(Boolean.TRUE.equals(slotEntry.getValue()) ? 1 : 0);
      }
      entries.add(new SimpleImmutableEntry<>(key, val.toByteArray()));
    }
    return ContainerPayload.mapOf(entries, 0, P12BinaryWireCodec.MAP_TYPE_TAG);
  }

  static ContainerPayload encodeUnlockedSlots(List<Integer> slots) {
    byte[] key = new PacketWriter().u32(0L).toByteArray();
    PacketWriter val = new PacketWriter().u32(slots.size());
    for (int slot : slots) {
      val.u32(slot);
    }
    return ContainerPayload.mapOf(
        List.of(new SimpleImmutableEntry<>(key, val.toByteArray())),
        0,
        P12BinaryWireCodec.ARRAY_TYPE_TAG);
  }

  static ContainerPayload encodeWideStringArray(List<String> values) {
    List<byte[]> items = new ArrayList<>(values.size());
    for (String value : values) {
      items.add(RoleListBuilder.wstr(value));
    }
    return ContainerPayload.arrayOf(items, 0);
  }

  static ContainerPayload encodeStringFloatMap(Map<String, Double> stats) {
    List<Map.Entry<byte[], byte[]>> entries = new ArrayList<>(stats.size());
    for (var entry : stats.entrySet()) {
      if (entry.getValue() != null && Double.isFinite(entry.getValue())) {
        byte[] key = RoleListBuilder.wstr(entry.getKey());
        byte[] val = new PacketWriter().f32(entry.getValue().floatValue()).toByteArray();
        entries.add(new SimpleImmutableEntry<>(key, val));
      }
    }
    return ContainerPayload.mapOf(entries);
  }

  static ContainerPayload encodeIntMap(Map<Integer, Integer> map) {
    List<Map.Entry<byte[], byte[]>> entries = new ArrayList<>(map.size());
    for (var entry : map.entrySet()) {
      byte[] key = new PacketWriter().u32(entry.getKey()).toByteArray();
      byte[] val = new PacketWriter().u32(entry.getValue()).toByteArray();
      entries.add(new SimpleImmutableEntry<>(key, val));
    }
    return ContainerPayload.mapOf(entries);
  }
}

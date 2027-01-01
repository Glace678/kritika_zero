// 【模块职责】按原版线格式编码 0x58AE 他人时装显隐与 0xA68F 他人装备渲染增量包。
// 【上游入口与下游输出】L015AppearanceBroadcastCoordinator_PR1028 传入角色外观快照，输出可直接下发的 Packet。
// 【线程模型与不变量】纯无状态静态编码器；字段顺序、哈希标签及容器类型码与 p12_s2c_catalog.tsv 严格一致。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整字段布局后必须运行 L015AppearanceAoiBroadcastTest 校验往返字节一致。

package org.jfzr.expansion.l015;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;

public final class L015AppearanceBroadcastCodec {
  public static final int OPCODE_SET_OTHER_PLAYER_VISIBLE_AVATAR = 0x58AE; // 22702
  public static final int OPCODE_SET_OTHER_PLAYER_EQUIPMENT = 0xA68F; // 42639

  public static final int TYPE_TAG_MAP = 52878;
  public static final int TYPE_TAG_ARRAY = 14652;
  public static final int TYPE_TAG_PAIR = OpcodeHash.hash16("pair");
  public static final int TYPE_TAG_RENDER_ITEM = OpcodeHash.hash16("Apple::RenderItem");

  public static final int TAG_VISIBLE_INFOS = OpcodeHash.hash16("VisibleInfos");
  public static final int TAG_EQUIP_RENDER_INFO = OpcodeHash.hash16("EquipRenderInfo");
  public static final int TAG_SUB_AVATAR_SLOTS = OpcodeHash.hash16("SubAvatarSlots");
  public static final int TAG_AVATAR_SET_VISUAL_EFFECT_INFOS =
      OpcodeHash.hash16("AvatarSetVisualEffectInfos");
  public static final int TAG_CHANNEL_COLORS = OpcodeHash.hash16("ChannelColors");
  public static final int MAX_DYE_CHANNELS = 16;

  private L015AppearanceBroadcastCodec() {}

  public record RgbaColor(float r, float g, float b, float a) {}

  public record RenderItem(
      int tab,
      int slot,
      String itemId,
      String optionId,
      int enhanceLevel,
      float durability,
      boolean visible,
      boolean broken,
      String gradeId,
      String givenName,
      List<RgbaColor> channelColors,
      String petInfoId,
      int petExp) {
    public RenderItem {
      itemId = itemId == null ? "" : itemId;
      optionId = optionId == null ? "" : optionId;
      gradeId = gradeId == null ? "" : gradeId;
      givenName = givenName == null ? "" : givenName;
      channelColors = channelColors == null ? List.of() : List.copyOf(channelColors);
      petInfoId = petInfoId == null ? "" : petInfoId;
    }
  }

  public static Packet encodeSetOtherPlayerVisibleAvatar(
      String playerId, int actorSerial, List<Map<String, Object>> visibleInfos) {
    Map<Integer, Map<Integer, Boolean>> normalized = normalizeVisibleInfos(visibleInfos);
    return encodeSetOtherPlayerVisibleAvatarMap(playerId, actorSerial, normalized);
  }

  public static Packet encodeSetOtherPlayerVisibleAvatarMap(
      String playerId, int actorSerial, Map<Integer, Map<Integer, Boolean>> visibleInfos) {
    validateIdentity(playerId, actorSerial);
    Map<Integer, Map<Integer, Boolean>> ordered = new TreeMap<>();
    if (visibleInfos != null) {
      for (Map.Entry<Integer, Map<Integer, Boolean>> entry : visibleInfos.entrySet()) {
        if (entry.getKey() != null && entry.getValue() != null) {
          ordered.put(entry.getKey(), new TreeMap<>(entry.getValue()));
        }
      }
    }

    PacketWriter writer = new PacketWriter();
    writeWstr(writer, playerId);
    writer.u32(Integer.toUnsignedLong(actorSerial));
    writeVisibleInfos(writer, ordered);
    return new Packet(OPCODE_SET_OTHER_PLAYER_VISIBLE_AVATAR, writer.toByteArray());
  }

  public static Packet encodeSetOtherPlayerEquipment(
      String playerId,
      int actorSerial,
      List<RenderItem> renderItems,
      Map<Integer, List<Integer>> subAvatarSlots,
      List<String> avatarSetVisualEffectInfos) {
    validateIdentity(playerId, actorSerial);
    List<RenderItem> safeItems = renderItems == null ? List.of() : renderItems;
    Map<Integer, List<Integer>> safeSubSlots =
        subAvatarSlots == null ? Map.of() : new TreeMap<>(subAvatarSlots);
    List<String> safeEffects =
        avatarSetVisualEffectInfos == null ? List.of() : avatarSetVisualEffectInfos;

    PacketWriter writer = new PacketWriter();
    writeWstr(writer, playerId);
    writer.u32(Integer.toUnsignedLong(actorSerial));
    writeEquipRenderInfo(writer, safeItems);
    writeSubAvatarSlots(writer, safeSubSlots);
    writeAvatarSetVisualEffectInfos(writer, safeEffects);
    return new Packet(OPCODE_SET_OTHER_PLAYER_EQUIPMENT, writer.toByteArray());
  }

  private static void validateIdentity(String playerId, int actorSerial) {
    if (playerId == null || playerId.isBlank()) {
      throw new IllegalArgumentException("PlayerId must be non-blank");
    }
    if (actorSerial == 0) {
      throw new IllegalArgumentException("Actor serial must be non-zero");
    }
  }

  private static void writeVisibleInfos(
      PacketWriter writer, Map<Integer, Map<Integer, Boolean>> visibleInfos) {
    writer.u16(TAG_VISIBLE_INFOS).u16(TYPE_TAG_MAP).u32(visibleInfos.size());
    int index = 0;
    for (Map.Entry<Integer, Map<Integer, Boolean>> tabEntry : visibleInfos.entrySet()) {
      writer.u32(Integer.toUnsignedLong(tabEntry.getKey()));
      Map<Integer, Boolean> slotMap = tabEntry.getValue();
      writer
          .u16(OpcodeHash.hash16("item_second_" + index))
          .u16(TYPE_TAG_MAP)
          .u32(slotMap.size());
      for (Map.Entry<Integer, Boolean> slotEntry : slotMap.entrySet()) {
        int flag = Boolean.TRUE.equals(slotEntry.getValue()) ? 1 : 0;
        writer.u32(Integer.toUnsignedLong(slotEntry.getKey())).u8(flag);
      }
      index++;
    }
  }

  private static void writeEquipRenderInfo(PacketWriter writer, List<RenderItem> renderItems) {
    writer.u16(TAG_EQUIP_RENDER_INFO).u16(TYPE_TAG_MAP).u32(renderItems.size());
    for (int index = 0; index < renderItems.size(); index++) {
      RenderItem item = renderItems.get(index);
      writer
          .u16(OpcodeHash.hash16("item_first_" + index))
          .u16(TYPE_TAG_PAIR)
          .u16(item.tab())
          .u16(item.slot());
      writer.u16(OpcodeHash.hash16("item_second_" + index)).u16(TYPE_TAG_RENDER_ITEM);
      writeRenderItemBody(writer, item);
    }
  }

  private static void writeRenderItemBody(PacketWriter writer, RenderItem item) {
    writeWstr(writer, item.itemId());
    if (item.itemId().isEmpty()) {
      return;
    }
    int visibleByte = item.visible() ? 1 : 0;
    int brokenByte = item.broken() ? 1 : 0;
    writeWstr(writer, item.optionId());
    writer.u32(Integer.toUnsignedLong(item.enhanceLevel()));
    writer.f32(item.durability());
    writer.u8(visibleByte);
    writer.u8(brokenByte);
    writeWstr(writer, item.gradeId());
    writeWstr(writer, item.givenName());
    writeChannelColors(writer, item.channelColors());
    writeWstr(writer, item.petInfoId());
    writer.u32(Integer.toUnsignedLong(item.petExp()));
  }

  private static void writeChannelColors(PacketWriter writer, List<RgbaColor> colors) {
    writer.u16(TAG_CHANNEL_COLORS).u16(TYPE_TAG_ARRAY).u32(colors.size());
    for (RgbaColor color : colors) {
      writer.f32(color.r()).f32(color.g()).f32(color.b()).f32(color.a());
    }
  }

  private static void writeSubAvatarSlots(
      PacketWriter writer, Map<Integer, List<Integer>> subAvatarSlots) {
    writer.u16(TAG_SUB_AVATAR_SLOTS).u16(TYPE_TAG_MAP).u32(subAvatarSlots.size());
    int index = 0;
    for (Map.Entry<Integer, List<Integer>> entry : subAvatarSlots.entrySet()) {
      List<Integer> values = entry.getValue() == null ? List.of() : entry.getValue();
      writer.u32(Integer.toUnsignedLong(entry.getKey()));
      writer
          .u16(OpcodeHash.hash16("item_second_" + index))
          .u16(TYPE_TAG_ARRAY)
          .u32(values.size());
      for (Integer slotValue : values) {
        int resolved = slotValue == null ? 0 : slotValue;
        writer.u32(Integer.toUnsignedLong(resolved));
      }
      index++;
    }
  }

  private static void writeAvatarSetVisualEffectInfos(
      PacketWriter writer, List<String> effectInfos) {
    writer.u16(TAG_AVATAR_SET_VISUAL_EFFECT_INFOS).u16(TYPE_TAG_ARRAY).u32(effectInfos.size());
    for (String effectId : effectInfos) {
      writeWstr(writer, effectId);
    }
  }

  private static void writeWstr(PacketWriter writer, String text) {
    String safe = text == null ? "" : text;
    if (safe.length() > 65534 || safe.indexOf('\0') >= 0) {
      throw new IllegalArgumentException("Invalid wire wide string");
    }
    writer.u16(safe.length() + 1);
    if (!safe.isEmpty()) {
      writer.bytes(safe.getBytes(StandardCharsets.UTF_16LE));
    }
    writer.u16(0);
  }

  @SuppressWarnings("unchecked")
  private static Map<Integer, Map<Integer, Boolean>> normalizeVisibleInfos(
      List<Map<String, Object>> visibleInfos) {
    Map<Integer, Map<Integer, Boolean>> result = new TreeMap<>();
    if (visibleInfos == null) {
      return result;
    }
    for (Map<String, Object> tabEntry : visibleInfos) {
      if (tabEntry == null || !(tabEntry.get("Key") instanceof Number tabKey)) {
        continue;
      }
      Map<Integer, Boolean> slotMap = new TreeMap<>();
      Object rawSlots = tabEntry.get("Value");
      if (rawSlots instanceof List<?> slotEntries) {
        populateSlotVisibility(slotMap, (List<Map<String, Object>>) slotEntries);
      }
      result.put(tabKey.intValue(), slotMap);
    }
    return result;
  }

  private static void populateSlotVisibility(
      Map<Integer, Boolean> slotMap, List<Map<String, Object>> slotEntries) {
    for (Map<String, Object> slotEntry : slotEntries) {
      if (slotEntry == null || !(slotEntry.get("Key") instanceof Number slotKey)) {
        continue;
      }
      Object rawVal = slotEntry.get("Value");
      boolean visible = rawVal instanceof Boolean boolVal
          ? boolVal
          : (rawVal instanceof Number numVal && numVal.intValue() != 0);
      slotMap.put(slotKey.intValue(), visible);
    }
  }

  public static List<RgbaColor> resolveColors(
      Map<Integer, List<Float>> paletteCatalog, Map<Integer, Integer> channels) {
    if (channels == null || channels.isEmpty()) {
      return List.of();
    }
    int maxChannel = -1;
    for (Integer channel : channels.keySet()) {
      if (channel != null && channel >= 0 && channel < MAX_DYE_CHANNELS && channel > maxChannel) {
        maxChannel = channel;
      }
    }
    if (maxChannel < 0) {
      return List.of();
    }
    List<RgbaColor> result = new ArrayList<>(maxChannel + 1);
    for (int channel = 0; channel <= maxChannel; channel++) {
      Integer rawColorIndex = channels.get(channel);
      int colorIndex = rawColorIndex == null ? 0 : rawColorIndex;
      result.add(toRgbaColor(paletteCatalog, colorIndex));
    }
    return List.copyOf(result);
  }

  private static RgbaColor toRgbaColor(Map<Integer, List<Float>> catalog, int colorIndex) {
    List<Float> rgba = catalog == null ? null : catalog.get(colorIndex);
    if (rgba == null && catalog != null) {
      rgba = catalog.get(0);
    }
    if (rgba == null || rgba.size() != 4) {
      return new RgbaColor(1.0f, 1.0f, 1.0f, 1.0f);
    }
    return new RgbaColor(rgba.get(0), rgba.get(1), rgba.get(2), rgba.get(3));
  }
}

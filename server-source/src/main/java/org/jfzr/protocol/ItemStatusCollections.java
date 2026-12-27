// 【模块职责】处理装备附加属性、事件选项、精华与附魔集合。
// 【上游入口与下游输出】物品消息组件委托集合处理，获得原有元素记录与顺序。
// 【线程模型与不变量】序列化不改扣款、发奖、战斗与选项效果。
// 【安全修改指南（供人类与轻量 AI 阅读）】对空、小集合及多值记录做正常往返并检查字节相等。

package org.jfzr.protocol;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import static org.jfzr.protocol.P12ItemWireHelper.ARRAY_TAG;
import static org.jfzr.protocol.P12ItemWireHelper.EnchantData;
import static org.jfzr.protocol.P12ItemWireHelper.EssenceData;
import static org.jfzr.protocol.P12ItemWireHelper.EventOption;
import static org.jfzr.protocol.P12ItemWireHelper.IncreaseStatus;
import static org.jfzr.protocol.P12ItemWireHelper.MAP_TAG;
import static org.jfzr.protocol.P12ItemWireHelper.TYPE_ENCHANT_DATA;
import static org.jfzr.protocol.P12ItemWireHelper.TYPE_ESSENCE_DATA;
import static org.jfzr.protocol.P12ItemWireHelper.TYPE_EVENT_OPTION;
import static org.jfzr.protocol.P12ItemWireHelper.TYPE_INCREASE_STATUS;

final class ItemStatusCollections {
  private ItemStatusCollections() {}

  static void writeIncreaseStatusList(
      PacketWriter writer, String fieldName, List<IncreaseStatus> items) {
    List<IncreaseStatus> safe = items == null ? List.of() : items;
    writer.u16(OpcodeHash.hash16(fieldName)).u16(ARRAY_TAG).u32(safe.size());
    for (int index = 0; index < safe.size(); index++) {
      IncreaseStatus elem = safe.get(index);
      writer.u16(P12BinaryWireCodec.itemTag16(index)).u16(TYPE_INCREASE_STATUS);
      ItemPrimitiveCollections.writeWstr(writer, elem.id());
      ItemPrimitiveCollections.writeWstr(writer, elem.increaseType());
      writer.f32(elem.value()).f32(elem.relativeRate());
    }
  }

  static List<IncreaseStatus> readIncreaseStatusList(PacketReader reader, String fieldName) {
    int count = ItemPrimitiveCollections.readContainerSize(reader, fieldName, ARRAY_TAG);
    List<IncreaseStatus> items = new ArrayList<>(count);
    for (int index = 0; index < count; index++) {
      ItemPrimitiveCollections.expectRawHeader(reader, P12BinaryWireCodec.itemTag16(index), TYPE_INCREASE_STATUS);
      items.add(new IncreaseStatus(
          ItemPrimitiveCollections.readWstr(reader), ItemPrimitiveCollections.readWstr(reader),
          ItemPrimitiveCollections.readF32(reader), ItemPrimitiveCollections.readF32(reader)));
    }
    return List.copyOf(items);
  }

  static void writeEventOptions(
      PacketWriter writer, String fieldName, List<EventOption> items) {
    List<EventOption> safe = items == null ? List.of() : items;
    writer.u16(OpcodeHash.hash16(fieldName)).u16(ARRAY_TAG).u32(safe.size());
    for (int index = 0; index < safe.size(); index++) {
      EventOption opt = safe.get(index);
      writer.u16(P12BinaryWireCodec.itemTag16(index)).u16(TYPE_EVENT_OPTION);
      writer.u32(Integer.toUnsignedLong(opt.hash()));
      ItemPrimitiveCollections.writeWstr(writer, opt.skillId());
      writer.u32(Integer.toUnsignedLong(opt.skillLevel()));
      ItemPrimitiveCollections.writeStringFloatMap(writer, "Params", opt.params());
      ItemPrimitiveCollections.writeWstr(writer, opt.parentType());
      writer.u32(Integer.toUnsignedLong(opt.serial()));
      writer.u8(opt.useInPvp() ? 1 : 0);
      ItemPrimitiveCollections.writeWstr(writer, opt.abilityEffect());
      writer.f32(opt.abilityIncreaseValue());
    }
  }

  static List<EventOption> readEventOptions(PacketReader reader, String fieldName) {
    int count = ItemPrimitiveCollections.readContainerSize(reader, fieldName, ARRAY_TAG);
    List<EventOption> items = new ArrayList<>(count);
    for (int index = 0; index < count; index++) {
      ItemPrimitiveCollections.expectRawHeader(reader, P12BinaryWireCodec.itemTag16(index), TYPE_EVENT_OPTION);
      int hash = (int) reader.u32();
      String skillId = ItemPrimitiveCollections.readWstr(reader);
      int skillLevel = (int) reader.u32();
      Map<String, Float> params = ItemPrimitiveCollections.readStringFloatMap(reader, "Params");
      String parentType = ItemPrimitiveCollections.readWstr(reader);
      int serial = (int) reader.u32();
      boolean useInPvp = ItemPrimitiveCollections.readBool(reader);
      String effect = ItemPrimitiveCollections.readWstr(reader);
      float incValue = ItemPrimitiveCollections.readF32(reader);
      items.add(
          new EventOption(
              hash, skillId, skillLevel, params, parentType, serial, useInPvp, effect, incValue));
    }
    return List.copyOf(items);
  }

  static void writeEssences(PacketWriter writer, String fieldName, List<EssenceData> list) {
    List<EssenceData> safe = list == null ? List.of() : list;
    writer.u16(OpcodeHash.hash16(fieldName)).u16(ARRAY_TAG).u32(safe.size());
    for (int index = 0; index < safe.size(); index++) {
      EssenceData elem = safe.get(index);
      writer.u16(P12BinaryWireCodec.itemTag16(index)).u16(TYPE_ESSENCE_DATA);
      ItemPrimitiveCollections.writeWstr(writer, elem.id());
      writer.u32(Integer.toUnsignedLong(elem.limitMinLevelMinus()));
      writeEventOptions(writer, "EventOptions", elem.eventOptions());
    }
  }

  static List<EssenceData> readEssences(PacketReader reader, String fieldName) {
    int count = ItemPrimitiveCollections.readContainerSize(reader, fieldName, ARRAY_TAG);
    List<EssenceData> items = new ArrayList<>(count);
    for (int index = 0; index < count; index++) {
      ItemPrimitiveCollections.expectRawHeader(reader, P12BinaryWireCodec.itemTag16(index), TYPE_ESSENCE_DATA);
      items.add(new EssenceData(
          ItemPrimitiveCollections.readWstr(reader), (int) reader.u32(),
          readEventOptions(reader, "EventOptions")));
    }
    return List.copyOf(items);
  }

  static void writeEnchantsMap(
      PacketWriter writer, String fieldName, Map<Integer, EnchantData> map) {
    Map<Integer, EnchantData> safe = map == null ? Map.of() : map;
    writer.u16(OpcodeHash.hash16(fieldName)).u16(MAP_TAG).u32(safe.size());
    int index = 0;
    for (Map.Entry<Integer, EnchantData> entry : safe.entrySet()) {
      writer.u32(Integer.toUnsignedLong(entry.getKey()));
      writer.u16(P12BinaryWireCodec.mapValueTag16(index)).u16(TYPE_ENCHANT_DATA);
      ItemUpgradeMessageFields.writeEnchantDataBody(writer, entry.getValue());
      index++;
    }
  }

  static Map<Integer, EnchantData> readEnchantsMap(PacketReader reader, String fieldName) {
    int count = ItemPrimitiveCollections.readContainerSize(reader, fieldName, MAP_TAG);
    Map<Integer, EnchantData> map = new LinkedHashMap<>(count * 2);
    for (int index = 0; index < count; index++) {
      int key = (int) reader.u32();
      ItemPrimitiveCollections.expectRawHeader(reader, P12BinaryWireCodec.mapValueTag16(index), TYPE_ENCHANT_DATA);
      map.put(key, ItemUpgradeMessageFields.readEnchantDataBody(reader));
    }
    return Map.copyOf(map);
  }
}

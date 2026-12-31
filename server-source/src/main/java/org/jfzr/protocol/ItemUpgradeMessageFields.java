// 【模块职责】读写附魔、符文、周期、星刻及扩展数据。
// 【上游入口与下游输出】自有物品协议组件传入已声明的升级记录。
// 【线程模型与不变量】没有共享状态，不重新计算装备数值和概率。
// 【安全修改指南（供人类与轻量 AI 阅读）】覆盖各合法标志的已有字段、计数和时间顺序。

package org.jfzr.protocol;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import static org.jfzr.protocol.P12ItemWireHelper.EnchantData;
import static org.jfzr.protocol.P12ItemWireHelper.EventOption;
import static org.jfzr.protocol.P12ItemWireHelper.ExtendData;
import static org.jfzr.protocol.P12ItemWireHelper.IncreaseStatus;
import static org.jfzr.protocol.P12ItemWireHelper.MAP_TAG;
import static org.jfzr.protocol.P12ItemWireHelper.PROVEN_EXTEND_FLAGS;
import static org.jfzr.protocol.P12ItemWireHelper.PeriodOptionInfo;
import static org.jfzr.protocol.P12ItemWireHelper.PieceInfo;
import static org.jfzr.protocol.P12ItemWireHelper.StarEngraveData;
import static org.jfzr.protocol.P12ItemWireHelper.TYPE_ENCHANT_DATA;
import static org.jfzr.protocol.P12ItemWireHelper.TYPE_EXTEND_DATA;
import static org.jfzr.protocol.P12ItemWireHelper.TYPE_PERIOD_OPTION;
import static org.jfzr.protocol.P12ItemWireHelper.TYPE_STAR_ENGRAVE;
import static org.jfzr.protocol.P12ItemWireHelper.TYPE_TALISMAN_DATA;
import static org.jfzr.protocol.P12ItemWireHelper.TalismanData;

final class ItemUpgradeMessageFields {
  private ItemUpgradeMessageFields() {}

  static void writeEnchantDataBody(PacketWriter writer, EnchantData data) {
    ItemPrimitiveCollections.writeWstr(writer, data.id());
    ItemStatusCollections.writeIncreaseStatusList(writer, "Statuses", data.statuses());
    ItemStatusCollections.writeEventOptions(writer, "EventOptions", data.eventOptions());
  }

  static EnchantData readTaggedEnchant(PacketReader reader, String fieldName) {
    ItemPrimitiveCollections.expectHeader(reader, fieldName, TYPE_ENCHANT_DATA);
    return readEnchantDataBody(reader);
  }

  static EnchantData readEnchantDataBody(PacketReader reader) {
    String id = ItemPrimitiveCollections.readWstr(reader);
    List<IncreaseStatus> statuses = ItemStatusCollections.readIncreaseStatusList(reader, "Statuses");
    List<EventOption> opts = ItemStatusCollections.readEventOptions(reader, "EventOptions");
    return new EnchantData(id, statuses, opts);
  }

  static void writeTalismanDataBody(PacketWriter writer, TalismanData data) {
    writer.u32(Integer.toUnsignedLong(data.level()));
    ItemPrimitiveCollections.writeStringIntMap(writer, "Status", data.status());
    ItemPrimitiveCollections.writeStringFloatMap(writer, "ConvertedStatus", data.convertedStatus());
  }

  static TalismanData readTaggedTalisman(PacketReader reader, String fieldName) {
    ItemPrimitiveCollections.expectHeader(reader, fieldName, TYPE_TALISMAN_DATA);
    int level = (int) reader.u32();
    Map<String, Integer> status = ItemPrimitiveCollections.readStringIntMap(reader, "Status");
    Map<String, Float> converted = ItemPrimitiveCollections.readStringFloatMap(reader, "ConvertedStatus");
    return new TalismanData(level, status, converted);
  }

  static void writePeriodOptionBody(PacketWriter writer, PeriodOptionInfo info) {
    ItemPrimitiveCollections.writeStringFloatMap(writer, "Status", info.status());
    ItemStatusCollections.writeEventOptions(writer, "EventOptions", info.eventOptions());
  }

  static PeriodOptionInfo readTaggedPeriod(PacketReader reader) {
    ItemPrimitiveCollections.expectHeader(reader, "PeriodOption", TYPE_PERIOD_OPTION);
    return new PeriodOptionInfo(
        ItemPrimitiveCollections.readStringFloatMap(reader, "Status"),
        ItemStatusCollections.readEventOptions(reader, "EventOptions"));
  }

  static void writeStarEngraveBody(PacketWriter writer, StarEngraveData data) {
    writer.u32(Integer.toUnsignedLong(data.level()));
    Map<Integer, PieceInfo> pieces = data.pieces() == null ? Map.of() : data.pieces();
    writer.u16(OpcodeHash.hash16("Pieces")).u16(MAP_TAG).u32(pieces.size());
    int index = 0;
    for (Map.Entry<Integer, PieceInfo> entry : pieces.entrySet()) {
      writer.u32(Integer.toUnsignedLong(entry.getKey()));
      writer.u16(P12BinaryWireCodec.mapValueTag16(index)).u16(TYPE_STAR_ENGRAVE);
      writer.u8(entry.getValue().active() ? 1 : 0);
      writer.u32(Integer.toUnsignedLong(entry.getValue().attemptCount()));
      index++;
    }
  }

  static StarEngraveData readTaggedStarEngrave(PacketReader reader) {
    ItemPrimitiveCollections.expectHeader(reader, "StarEngraveInfo", TYPE_STAR_ENGRAVE);
    int level = (int) reader.u32();
    int count = ItemPrimitiveCollections.readContainerSize(reader, "Pieces", MAP_TAG);
    Map<Integer, PieceInfo> pieces = new LinkedHashMap<>(count * 2);
    for (int index = 0; index < count; index++) {
      int key = (int) reader.u32();
      ItemPrimitiveCollections.expectRawHeader(reader, P12BinaryWireCodec.mapValueTag16(index), TYPE_STAR_ENGRAVE);
      pieces.put(key, new PieceInfo(ItemPrimitiveCollections.readBool(reader), (int) reader.u32()));
    }
    return new StarEngraveData(level, Map.copyOf(pieces));
  }

  static void writeExtendDataBody(PacketWriter writer, ExtendData ext) {
    int flags = ext.flags();
    if ((flags & ~PROVEN_EXTEND_FLAGS) != 0) {
      throw new IllegalArgumentException("Unproven Item::ExtendData optional flags: " + flags);
    }
    writer.u32(Integer.toUnsignedLong(flags)).u32(Integer.toUnsignedLong(ext.version()));
    if ((flags & 1) != 0) {
      writer.u32(Integer.toUnsignedLong(ext.unbindCount()));
    }
    if ((flags & 2) != 0) {
      writer.u32(Integer.toUnsignedLong(ext.reidentifyCount()));
    }
    if ((flags & 4) != 0) {
      writer.u32(Integer.toUnsignedLong(ext.eventOptionChangeCount()));
    }
    if ((flags & 32) != 0) {
      ItemPrimitiveCollections.writeDateTime(writer, "ExpirationTime", ext.expirationTime());
    }
    if ((flags & 8) != 0) {
      writer.u32(Integer.toUnsignedLong(ext.addBonusLevel()));
    }
    if ((flags & 64) != 0) {
      ItemPrimitiveCollections.writeStringList(writer, "MasteryStatusIds", ext.masteryStatusIds());
    }
    if ((flags & 128) != 0) {
      writer.u32(Integer.toUnsignedLong(ext.rebalanceVersion()));
    }
    writeExtendDataTail(writer, ext, flags);
  }

  private static void writeExtendDataTail(PacketWriter writer, ExtendData ext, int flags) {
    if ((flags & 256) != 0) {
      ItemPrimitiveCollections.writeWstr(writer, ext.primaryJewelSocketShapeId());
    }
    if ((flags & 512) != 0) {
      ItemPrimitiveCollections.writeWstr(writer, ext.secondaryJewelSocketShapeId());
    }
    if ((flags & 2048) != 0) {
      ItemPrimitiveCollections.writeStringMap(writer, "Categories", ext.categories());
    }
    if ((flags & 4096) != 0) {
      ItemPrimitiveCollections.writeStringFloatMap(writer, "ShiftOptionStatus", ext.shiftOptionStatus());
    }
    if ((flags & 8192) != 0) {
      ItemPrimitiveCollections.writeDateTime(writer, "ShiftOptionExpire", ext.shiftOptionExpire());
    }
    if ((flags & 32768) != 0) {
      writer.u8(ext.tempShiftOption() ? 1 : 0);
    }
    if ((flags & 16384) != 0) {
      writer.u8(ext.changedBindType() ? 1 : 0);
    }
    if ((flags & 65536) != 0) {
      ItemPrimitiveCollections.writeWstr(writer, ext.petShapeId());
    }
    if ((flags & 131072) != 0) {
      writer.u32(Integer.toUnsignedLong(ext.enhancePoint()));
    }
    if ((flags & 524288) != 0) {
      writer.u32(Integer.toUnsignedLong(ext.enhanceRate()));
    }
    if ((flags & 4194304) != 0) {
      ItemPrimitiveCollections.writeStringList(writer, "Essences", ext.essences());
    }
  }

  static ExtendData readTaggedExtend(PacketReader reader) {
    ItemPrimitiveCollections.expectHeader(reader, "ExtendInfo", TYPE_EXTEND_DATA);
    int flags = (int) reader.u32();
    if ((flags & ~PROVEN_EXTEND_FLAGS) != 0) {
      throw new IllegalArgumentException("Unproven Item::ExtendData optional flags: " + flags);
    }
    int version = (int) reader.u32();
    int unbind = (flags & 1) != 0 ? (int) reader.u32() : 0;
    int reid = (flags & 2) != 0 ? (int) reader.u32() : 0;
    int optChg = (flags & 4) != 0 ? (int) reader.u32() : 0;
    long exp = (flags & 32) != 0 ? ItemPrimitiveCollections.readDateTime(reader, "ExpirationTime") : 0L;
    int bonus = (flags & 8) != 0 ? (int) reader.u32() : 0;
    List<String> mastery =
        (flags & 64) != 0 ? ItemPrimitiveCollections.readStringList(reader, "MasteryStatusIds") : List.of();
    int rebal = (flags & 128) != 0 ? (int) reader.u32() : 0;
    String sock1 = (flags & 256) != 0 ? ItemPrimitiveCollections.readWstr(reader) : "";
    String sock2 = (flags & 512) != 0 ? ItemPrimitiveCollections.readWstr(reader) : "";
    Map<String, String> cats = (flags & 2048) != 0
        ? ItemPrimitiveCollections.readStringMap(reader, "Categories") : Map.of();
    Map<String, Float> shift =
        (flags & 4096) != 0 ? ItemPrimitiveCollections.readStringFloatMap(reader, "ShiftOptionStatus") : Map.of();
    long shiftExp = (flags & 8192) != 0 ? ItemPrimitiveCollections.readDateTime(reader, "ShiftOptionExpire") : 0L;
    boolean tempShift = (flags & 32768) != 0 && ItemPrimitiveCollections.readBool(reader);
    boolean chgBind = (flags & 16384) != 0 && ItemPrimitiveCollections.readBool(reader);
    String petShape = (flags & 65536) != 0 ? ItemPrimitiveCollections.readWstr(reader) : "";
    int enhPt = (flags & 131072) != 0 ? (int) reader.u32() : 0;
    int enhRate = (flags & 524288) != 0 ? (int) reader.u32() : 0;
    List<String> ess = (flags & 4194304) != 0
        ? ItemPrimitiveCollections.readStringList(reader, "Essences") : List.of();
    return new ExtendData(
        flags, version, unbind, reid, optChg, exp, bonus, mastery, rebal, sock1, sock2, cats,
        shift, shiftExp, tempShift, chgBind, petShape, enhPt, enhRate, ess);
  }

  static Map<String, Object> buildSocketExtendInfoMap(
      String primarySocketShapeId, String secondarySocketShapeId) {
    LinkedHashMap<String, Object> extendInfo = new LinkedHashMap<>();
    long flags = 0L;
    if (!primarySocketShapeId.isEmpty()) {
      flags |= 256L;
    }
    if (!secondarySocketShapeId.isEmpty()) {
      flags |= 512L;
    }
    extendInfo.put("Flags", flags);
    extendInfo.put("Version", 0L);
    if (!primarySocketShapeId.isEmpty()) {
      extendInfo.put("PrimaryJewelSocketShapeId", primarySocketShapeId);
    }
    if (!secondarySocketShapeId.isEmpty()) {
      extendInfo.put("SecondaryJewelSocketShapeId", secondarySocketShapeId);
    }
    return extendInfo;
  }

  static Map<String, Object> buildStarEngraveInfoMap(StarEngraveData data) {
    LinkedHashMap<String, Object> info = new LinkedHashMap<>();
    info.put("Level", Integer.toUnsignedLong(data.level()));
    List<Map<String, Object>> pieces =
        data.pieces().entrySet().stream()
            .map(
                entry -> {
                  LinkedHashMap<String, Object> val = new LinkedHashMap<>();
                  val.put("Active", entry.getValue().active() ? 1L : 0L);
                  val.put("AttemptCount", Integer.toUnsignedLong(entry.getValue().attemptCount()));
                  return Map.<String, Object>of(
                      "Key", Integer.toUnsignedLong(entry.getKey()),
                      "Value", val);
                })
            .toList();
    info.put("Pieces", pieces);
    return info;
  }
}

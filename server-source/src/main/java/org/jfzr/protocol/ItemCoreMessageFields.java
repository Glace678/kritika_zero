// 【模块职责】组织普通物品头、可选中段与尾部状态字段。
// 【上游入口与下游输出】P12ItemWireHelper 的既有入口传来物品数据和读写器。
// 【线程模型与不变量】不操作背包或角色，按原标志位顺序消费字段。
// 【安全修改指南（供人类与轻量 AI 阅读）】比较空物品与包含合法可选字段物品的双向消息。

package org.jfzr.protocol;

import java.util.List;
import java.util.Map;
import static org.jfzr.protocol.P12ItemWireHelper.EnchantData;
import static org.jfzr.protocol.P12ItemWireHelper.EssenceData;
import static org.jfzr.protocol.P12ItemWireHelper.EventOption;
import static org.jfzr.protocol.P12ItemWireHelper.ExtendData;
import static org.jfzr.protocol.P12ItemWireHelper.FLAG_EXTEND;
import static org.jfzr.protocol.P12ItemWireHelper.FLAG_PERIOD_OPTION;
import static org.jfzr.protocol.P12ItemWireHelper.FLAG_STAR_ENGRAVE;
import static org.jfzr.protocol.P12ItemWireHelper.FLAG_TALISMAN;
import static org.jfzr.protocol.P12ItemWireHelper.FLAG_TIER_ENCHANT;
import static org.jfzr.protocol.P12ItemWireHelper.IncreaseStatus;
import static org.jfzr.protocol.P12ItemWireHelper.ItemData;
import static org.jfzr.protocol.P12ItemWireHelper.PROVEN_ITEM_FLAGS;
import static org.jfzr.protocol.P12ItemWireHelper.PeriodOptionInfo;
import static org.jfzr.protocol.P12ItemWireHelper.StarEngraveData;
import static org.jfzr.protocol.P12ItemWireHelper.TYPE_ENCHANT_DATA;
import static org.jfzr.protocol.P12ItemWireHelper.TYPE_EXTEND_DATA;
import static org.jfzr.protocol.P12ItemWireHelper.TYPE_ITEM;
import static org.jfzr.protocol.P12ItemWireHelper.TYPE_PERIOD_OPTION;
import static org.jfzr.protocol.P12ItemWireHelper.TYPE_STAR_ENGRAVE;
import static org.jfzr.protocol.P12ItemWireHelper.TYPE_TALISMAN_DATA;
import static org.jfzr.protocol.P12ItemWireHelper.TalismanData;

final class ItemCoreMessageFields {
  private ItemCoreMessageFields() {}

  static void writeItemBody(PacketWriter writer, ItemData item) {
    ItemData safe = item == null ? ItemData.empty() : item;
    int flags = safe.itemHash() == 0 ? 0 : safe.computedFlags();
    writer.u16(TYPE_ITEM).u16(flags).u32(Integer.toUnsignedLong(safe.itemHash()));
    if (safe.itemHash() == 0) {
      return;
    }
    writeItemCoreHead(writer, safe);
    writeItemOptionalHead(writer, safe, flags);
    writeItemFlagsAndDates(writer, safe);
    writeItemOptionalMiddle(writer, safe, flags);
    writeItemTail(writer, safe, flags);
  }

  static ItemData readItemBody(PacketReader reader) {
    if (reader.u16() != TYPE_ITEM) {
      throw new IllegalArgumentException("Expected Apple::Item type tag 24720");
    }
    int flags = reader.u16();
    if ((flags & ~PROVEN_ITEM_FLAGS) != 0) {
      throw new IllegalArgumentException("Unproven Apple::Item optional flags: " + flags);
    }
    int itemHash = (int) reader.u32();
    if (itemHash == 0) {
      return ItemData.empty();
    }
    return readNonEmptyItemBody(reader, itemHash, flags);
  }

  private static void writeItemCoreHead(PacketWriter writer, ItemData item) {
    writer.u64(item.serial()).u32(Integer.toUnsignedLong(item.stackCount()));
    ItemPrimitiveCollections.writeWstr(writer, item.gradeId());
    writer.f32(item.durability());
    ItemPrimitiveCollections.writeStringFloatMap(writer, "Status", item.status());
    ItemPrimitiveCollections.writeStringFloatMap(writer, "EnhanceFactors", item.enhanceFactors());
    ItemStatusCollections.writeIncreaseStatusList(writer, "IncreaseStatusList", item.increaseStatusList());
    ItemPrimitiveCollections.writeStringMap(writer, "Categories", item.categories());
    ItemStatusCollections.writeEventOptions(writer, "EventOptions", item.eventOptions());
    ItemStatusCollections.writeEventOptions(writer, "SpecialEventOptions", item.specialEventOptions());
    writer.u32(Integer.toUnsignedLong(item.enhanceLevel()));
    ItemStatusCollections.writeIncreaseStatusList(writer, "IdentifiedOptions", item.identifiedOptions());
    ItemStatusCollections.writeEssences(writer, "Essences", item.essences());
    ItemStatusCollections.writeEnchantsMap(writer, "Enchants", item.enchants());
  }

  private static void writeItemOptionalHead(PacketWriter writer, ItemData item, int flags) {
    if ((flags & FLAG_TIER_ENCHANT) != 0) {
      writer.u16(OpcodeHash.hash16("TierEnchantInfo")).u16(TYPE_ENCHANT_DATA);
      ItemUpgradeMessageFields.writeEnchantDataBody(writer, item.tierEnchantInfo());
    }
    if ((flags & FLAG_TALISMAN) != 0) {
      writer.u16(OpcodeHash.hash16("TalismanInfo")).u16(TYPE_TALISMAN_DATA);
      ItemUpgradeMessageFields.writeTalismanDataBody(writer, item.talismanInfo());
    }
  }

  private static void writeItemFlagsAndDates(PacketWriter writer, ItemData item) {
    writer.u8(item.sealed() ? 1 : 0);
    writer.u8(item.boosting() ? 1 : 0);
    writer.u8(item.unidentified() ? 1 : 0);
    writer.u8(item.tradable() ? 1 : 0);
    writer.u32(Integer.toUnsignedLong(item.goldValue()));
    writer.u8(item.itemLock() ? 1 : 0);
    ItemPrimitiveCollections.writeDateTime(writer, "ItemLockExpirationTime", item.itemLockExpirationTime());
    ItemPrimitiveCollections.writeWstr(writer, item.prefixOptionName());
    ItemPrimitiveCollections.writeWstr(writer, item.bindType());
    ItemPrimitiveCollections.writeDateTime(writer, "ExpirationTime", item.expirationTime());
  }

  private static void writeItemOptionalMiddle(PacketWriter writer, ItemData item, int flags) {
    if ((flags & FLAG_EXTEND) != 0) {
      writer.u16(OpcodeHash.hash16("ExtendInfo")).u16(TYPE_EXTEND_DATA);
      ItemUpgradeMessageFields.writeExtendDataBody(writer, item.extendInfo());
    }
    if ((flags & FLAG_PERIOD_OPTION) != 0) {
      writer.u16(OpcodeHash.hash16("PeriodOption")).u16(TYPE_PERIOD_OPTION);
      ItemUpgradeMessageFields.writePeriodOptionBody(writer, item.periodOption());
    }
  }

  private static void writeItemTail(PacketWriter writer, ItemData item, int flags) {
    writer.u8(item.upgradable() ? 1 : 0);
    ItemPrimitiveCollections.writeWstr(writer, item.primaryJewelId());
    ItemPrimitiveCollections.writeWstr(writer, item.secondaryJewelId());
    ItemPrimitiveCollections.writeIntIntMap(writer, "DyePartColors", item.dyePartColors());
    writer.f32(item.maxDurability());
    writer.u8(item.applyPetShapeId() ? 1 : 0);
    ItemPrimitiveCollections.writeWstr(writer, item.titleType());
    if ((flags & FLAG_STAR_ENGRAVE) != 0) {
      writer.u16(OpcodeHash.hash16("StarEngraveInfo")).u16(TYPE_STAR_ENGRAVE);
      ItemUpgradeMessageFields.writeStarEngraveBody(writer, item.starEngraveInfo());
    }
  }

  private static ItemData readNonEmptyItemBody(PacketReader reader, int itemHash, int flags) {
    long serial = reader.u64();
    int stackCount = (int) reader.u32();
    String gradeId = ItemPrimitiveCollections.readWstr(reader);
    float durability = ItemPrimitiveCollections.readF32(reader);
    Map<String, Float> status = ItemPrimitiveCollections.readStringFloatMap(reader, "Status");
    Map<String, Float> enhanceFactors = ItemPrimitiveCollections.readStringFloatMap(reader, "EnhanceFactors");
    List<IncreaseStatus> incStatus = ItemStatusCollections.readIncreaseStatusList(reader, "IncreaseStatusList");
    Map<String, String> categories = ItemPrimitiveCollections.readStringMap(reader, "Categories");
    List<EventOption> eventOpts = ItemStatusCollections.readEventOptions(reader, "EventOptions");
    List<EventOption> specEventOpts = ItemStatusCollections.readEventOptions(reader, "SpecialEventOptions");
    int enhanceLevel = (int) reader.u32();
    List<IncreaseStatus> identified = ItemStatusCollections.readIncreaseStatusList(reader, "IdentifiedOptions");
    List<EssenceData> essences = ItemStatusCollections.readEssences(reader, "Essences");
    Map<Integer, EnchantData> enchants = ItemStatusCollections.readEnchantsMap(reader, "Enchants");
    EnchantData tierEnchant =
        (flags & FLAG_TIER_ENCHANT) != 0
            ? ItemUpgradeMessageFields.readTaggedEnchant(reader, "TierEnchantInfo") : null;
    TalismanData talisman =
        (flags & FLAG_TALISMAN) != 0
            ? ItemUpgradeMessageFields.readTaggedTalisman(reader, "TalismanInfo") : null;
    return readItemTailFields(
        reader,
        itemHash,
        flags,
        serial,
        stackCount,
        gradeId,
        durability,
        status,
        enhanceFactors,
        incStatus,
        categories,
        eventOpts,
        specEventOpts,
        enhanceLevel,
        identified,
        essences,
        enchants,
        tierEnchant,
        talisman);
  }

  private static ItemData readItemTailFields(
      PacketReader reader,
      int itemHash,
      int flags,
      long serial,
      int stackCount,
      String gradeId,
      float durability,
      Map<String, Float> status,
      Map<String, Float> enhanceFactors,
      List<IncreaseStatus> incStatus,
      Map<String, String> categories,
      List<EventOption> eventOpts,
      List<EventOption> specEventOpts,
      int enhanceLevel,
      List<IncreaseStatus> identified,
      List<EssenceData> essences,
      Map<Integer, EnchantData> enchants,
      EnchantData tierEnchant,
      TalismanData talisman) {
    boolean sealed = ItemPrimitiveCollections.readBool(reader);
    boolean boosting = ItemPrimitiveCollections.readBool(reader);
    boolean unidentified = ItemPrimitiveCollections.readBool(reader);
    boolean tradable = ItemPrimitiveCollections.readBool(reader);
    int goldValue = (int) reader.u32();
    boolean itemLock = ItemPrimitiveCollections.readBool(reader);
    long lockExp = ItemPrimitiveCollections.readDateTime(reader, "ItemLockExpirationTime");
    String prefix = ItemPrimitiveCollections.readWstr(reader);
    String bindType = ItemPrimitiveCollections.readWstr(reader);
    long expTime = ItemPrimitiveCollections.readDateTime(reader, "ExpirationTime");
    ExtendData extend = (flags & FLAG_EXTEND) != 0 ? ItemUpgradeMessageFields.readTaggedExtend(reader) : null;
    PeriodOptionInfo period = (flags & FLAG_PERIOD_OPTION) != 0
        ? ItemUpgradeMessageFields.readTaggedPeriod(reader) : null;
    boolean upgradable = ItemPrimitiveCollections.readBool(reader);
    String jewel1 = ItemPrimitiveCollections.readWstr(reader);
    String jewel2 = ItemPrimitiveCollections.readWstr(reader);
    Map<Integer, Integer> dye = ItemPrimitiveCollections.readIntIntMap(reader, "DyePartColors");
    float maxDurability = ItemPrimitiveCollections.readF32(reader);
    boolean applyPetShape = ItemPrimitiveCollections.readBool(reader);
    String titleType = ItemPrimitiveCollections.readWstr(reader);
    StarEngraveData starEngrave =
        (flags & FLAG_STAR_ENGRAVE) != 0 ? ItemUpgradeMessageFields.readTaggedStarEngrave(reader) : null;
    return new ItemData(
        itemHash, serial, stackCount, gradeId, durability, status, enhanceFactors, incStatus,
        categories, eventOpts, specEventOpts, enhanceLevel, identified, essences, enchants,
        tierEnchant, talisman, sealed, boosting, unidentified, tradable, goldValue, itemLock,
        lockExp, prefix, bindType, expTime, extend, period, upgradable, jewel1, jewel2, dye,
        maxDurability, applyPetShape, titleType, starEngrave);
  }
}

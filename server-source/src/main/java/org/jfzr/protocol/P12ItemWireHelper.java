/*
 * 【模块职责】处理原生物品子结构与依标志出现的强化、刻印等附加字段。
 * 【上游入口与下游输出】P12ConditionalS2cCodec 使用本类读写物品；Apple::Item 类型标签为 24720。
 * 【线程模型与不变量】每次只处理当前物品，保留 UID、字段顺序和标志关联；不碰背包存储。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改子结构跑 P12DeepeningRegression，核对附加字段有无的两种布局。
 */
package org.jfzr.protocol;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Full 5-bitmask binary wire codec for {@code Apple::Item} extracted from {@code JFZR.exe@0x518950}.
 *
 * <p>Bitmask flags proven from {@code Apple::Item::Serialize} ({@code 0x5189dc..0x51905b}):
 * <ul>
 *   <li>{@code 0x0001} {@code ExtendInfo} ({@code Apple::Item::ExtendData})
 *   <li>{@code 0x0002} {@code PeriodOption} ({@code Apple::Item::PeriodOptionInfo @ 0x50a440})
 *   <li>{@code 0x0004} {@code TierEnchantInfo} ({@code Apple::Item::EnchantData @ 0x50a5e0})
 *   <li>{@code 0x0008} {@code TalismanInfo} ({@code Apple::Item::TalismanData @ 0x50a6a0})
 *   <li>{@code 0x0020} {@code StarEngraveInfo} ({@code Apple::Item::StarEngraveData @ 0x50a700})
 * </ul>
 *
 * <p>Byte-for-byte compatible with {@link NativeItemCodec} when flags are {@code 0x0000} or
 * {@code 0x0001}, while extending full support to all five binary-verified optional blocks and
 * non-empty nested containers ({@code IncreaseStatus}, {@code EssenceData}, {@code EnchantData},
 * {@code PieceInfo}).
 */
public final class P12ItemWireHelper {
  public static final int TYPE_ITEM = 24720;
  public static final int TYPE_ENCHANT_DATA = 36918;
  public static final int TYPE_TALISMAN_DATA = 23373;
  public static final int TYPE_EXTEND_DATA = 34326;
  public static final int TYPE_PERIOD_OPTION = 41655;
  public static final int TYPE_STAR_ENGRAVE = 55494;
  public static final int TYPE_INCREASE_STATUS = OpcodeHash.hash16("Apple::IncreaseStatus");
  public static final int TYPE_EVENT_OPTION = OpcodeHash.hash16("Apple::EventOption");
  public static final int TYPE_ESSENCE_DATA = OpcodeHash.hash16("Apple::Item::EssenceData");

  public static final int FLAG_EXTEND = 0x0001;
  public static final int FLAG_PERIOD_OPTION = 0x0002;
  public static final int FLAG_TIER_ENCHANT = 0x0004;
  public static final int FLAG_TALISMAN = 0x0008;
  public static final int FLAG_STAR_ENGRAVE = 0x0020;
  public static final int PROVEN_ITEM_FLAGS =
      FLAG_EXTEND | FLAG_PERIOD_OPTION | FLAG_TIER_ENCHANT | FLAG_TALISMAN | FLAG_STAR_ENGRAVE;
  public static final int PROVEN_EXTEND_FLAGS = 4979695;

  private static final int ARRAY_TAG = P12BinaryWireCodec.ARRAY_TYPE_TAG;
  private static final int MAP_TAG = P12BinaryWireCodec.MAP_TYPE_TAG;
  private static final int DATETIME_TAG = P12BinaryWireCodec.DATETIME_TYPE_TAG;
  private static final int MAX_ITEMS = 4096;

  private P12ItemWireHelper() {}

  public record IncreaseStatus(String id, String increaseType, float value, float relativeRate) {}

  public record EventOption(
      int hash,
      String skillId,
      int skillLevel,
      Map<String, Float> params,
      String parentType,
      int serial,
      boolean useInPvp,
      String abilityEffect,
      float abilityIncreaseValue) {}

  public record EssenceData(String id, int limitMinLevelMinus, List<EventOption> eventOptions) {}

  public record EnchantData(
      String id, List<IncreaseStatus> statuses, List<EventOption> eventOptions) {}

  public record TalismanData(
      int level, Map<String, Integer> status, Map<String, Float> convertedStatus) {}

  public record PeriodOptionInfo(Map<String, Float> status, List<EventOption> eventOptions) {}

  public record PieceInfo(boolean active, int attemptCount) {}

  public record StarEngraveData(int level, Map<Integer, PieceInfo> pieces) {}

  public record ExtendData(
      int flags,
      int version,
      int unbindCount,
      int reidentifyCount,
      int eventOptionChangeCount,
      long expirationTime,
      int addBonusLevel,
      List<String> masteryStatusIds,
      int rebalanceVersion,
      String primaryJewelSocketShapeId,
      String secondaryJewelSocketShapeId,
      Map<String, String> categories,
      Map<String, Float> shiftOptionStatus,
      long shiftOptionExpire,
      boolean tempShiftOption,
      boolean changedBindType,
      String petShapeId,
      int enhancePoint,
      int enhanceRate,
      List<String> essences) {
    public static ExtendData minimal(int version, int unbindCount, int reidentifyCount) {
      int mask = 0;
      if (unbindCount > 0) {
        mask |= 1;
      }
      if (reidentifyCount > 0) {
        mask |= 2;
      }
      return new ExtendData(
          mask,
          version,
          unbindCount,
          reidentifyCount,
          0,
          0L,
          0,
          List.of(),
          0,
          "",
          "",
          Map.of(),
          Map.of(),
          0L,
          false,
          false,
          "",
          0,
          0,
          List.of());
    }
  }

  public record ItemData(
      int itemHash,
      long serial,
      int stackCount,
      String gradeId,
      float durability,
      Map<String, Float> status,
      Map<String, Float> enhanceFactors,
      List<IncreaseStatus> increaseStatusList,
      Map<String, String> categories,
      List<EventOption> eventOptions,
      List<EventOption> specialEventOptions,
      int enhanceLevel,
      List<IncreaseStatus> identifiedOptions,
      List<EssenceData> essences,
      Map<Integer, EnchantData> enchants,
      EnchantData tierEnchantInfo,
      TalismanData talismanInfo,
      boolean sealed,
      boolean boosting,
      boolean unidentified,
      boolean tradable,
      int goldValue,
      boolean itemLock,
      long itemLockExpirationTime,
      String prefixOptionName,
      String bindType,
      long expirationTime,
      ExtendData extendInfo,
      PeriodOptionInfo periodOption,
      boolean upgradable,
      String primaryJewelId,
      String secondaryJewelId,
      Map<Integer, Integer> dyePartColors,
      float maxDurability,
      boolean applyPetShapeId,
      String titleType,
      StarEngraveData starEngraveInfo) {
    public int computedFlags() {
      int flags = 0;
      if (this.extendInfo != null) {
        flags |= FLAG_EXTEND;
      }
      if (this.periodOption != null) {
        flags |= FLAG_PERIOD_OPTION;
      }
      if (this.tierEnchantInfo != null) {
        flags |= FLAG_TIER_ENCHANT;
      }
      if (this.talismanInfo != null) {
        flags |= FLAG_TALISMAN;
      }
      if (this.starEngraveInfo != null) {
        flags |= FLAG_STAR_ENGRAVE;
      }
      return flags;
    }

    public static ItemData empty() {
      return basic(0, 0L, 0, "", 0.0F, 0.0F);
    }

    public static ItemData basic(
        int itemHash,
        long serial,
        int stackCount,
        String gradeId,
        float durability,
        float maxDurability) {
      return new ItemData(
          itemHash,
          serial,
          stackCount,
          gradeId == null ? "" : gradeId,
          durability,
          Map.of(),
          Map.of(),
          List.of(),
          Map.of(),
          List.of(),
          List.of(),
          0,
          List.of(),
          List.of(),
          Map.of(),
          null,
          null,
          false,
          false,
          false,
          true,
          0,
          false,
          0L,
          "",
          "UNDEFINED",
          0L,
          null,
          null,
          false,
          "",
          "",
          Map.of(),
          maxDurability,
          false,
          "NONE",
          null);
    }
  }

  public static void writeTaggedItem(PacketWriter writer, String fieldName, ItemData item) {
    writer.u16(OpcodeHash.hash16(fieldName));
    writeItemBody(writer, item);
  }

  public static ItemData readTaggedItem(PacketReader reader, String fieldName) {
    int actualTag = reader.u16();
    int expectedTag = OpcodeHash.hash16(fieldName);
    if (actualTag != expectedTag) {
      throw new IllegalArgumentException(
          "Item field tag mismatch for " + fieldName + ": " + actualTag);
    }
    return readItemBody(reader);
  }

  public static void writeItemBody(PacketWriter writer, ItemData item) {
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

  public static ItemData readItemBody(PacketReader reader) {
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
    writeWstr(writer, item.gradeId());
    writer.f32(item.durability());
    writeStringFloatMap(writer, "Status", item.status());
    writeStringFloatMap(writer, "EnhanceFactors", item.enhanceFactors());
    writeIncreaseStatusList(writer, "IncreaseStatusList", item.increaseStatusList());
    writeStringMap(writer, "Categories", item.categories());
    writeEventOptions(writer, "EventOptions", item.eventOptions());
    writeEventOptions(writer, "SpecialEventOptions", item.specialEventOptions());
    writer.u32(Integer.toUnsignedLong(item.enhanceLevel()));
    writeIncreaseStatusList(writer, "IdentifiedOptions", item.identifiedOptions());
    writeEssences(writer, "Essences", item.essences());
    writeEnchantsMap(writer, "Enchants", item.enchants());
  }

  private static void writeItemOptionalHead(PacketWriter writer, ItemData item, int flags) {
    if ((flags & FLAG_TIER_ENCHANT) != 0) {
      writer.u16(OpcodeHash.hash16("TierEnchantInfo")).u16(TYPE_ENCHANT_DATA);
      writeEnchantDataBody(writer, item.tierEnchantInfo());
    }
    if ((flags & FLAG_TALISMAN) != 0) {
      writer.u16(OpcodeHash.hash16("TalismanInfo")).u16(TYPE_TALISMAN_DATA);
      writeTalismanDataBody(writer, item.talismanInfo());
    }
  }

  private static void writeItemFlagsAndDates(PacketWriter writer, ItemData item) {
    writer.u8(item.sealed() ? 1 : 0);
    writer.u8(item.boosting() ? 1 : 0);
    writer.u8(item.unidentified() ? 1 : 0);
    writer.u8(item.tradable() ? 1 : 0);
    writer.u32(Integer.toUnsignedLong(item.goldValue()));
    writer.u8(item.itemLock() ? 1 : 0);
    writeDateTime(writer, "ItemLockExpirationTime", item.itemLockExpirationTime());
    writeWstr(writer, item.prefixOptionName());
    writeWstr(writer, item.bindType());
    writeDateTime(writer, "ExpirationTime", item.expirationTime());
  }

  private static void writeItemOptionalMiddle(PacketWriter writer, ItemData item, int flags) {
    if ((flags & FLAG_EXTEND) != 0) {
      writer.u16(OpcodeHash.hash16("ExtendInfo")).u16(TYPE_EXTEND_DATA);
      writeExtendDataBody(writer, item.extendInfo());
    }
    if ((flags & FLAG_PERIOD_OPTION) != 0) {
      writer.u16(OpcodeHash.hash16("PeriodOption")).u16(TYPE_PERIOD_OPTION);
      writePeriodOptionBody(writer, item.periodOption());
    }
  }

  private static void writeItemTail(PacketWriter writer, ItemData item, int flags) {
    writer.u8(item.upgradable() ? 1 : 0);
    writeWstr(writer, item.primaryJewelId());
    writeWstr(writer, item.secondaryJewelId());
    writeIntIntMap(writer, "DyePartColors", item.dyePartColors());
    writer.f32(item.maxDurability());
    writer.u8(item.applyPetShapeId() ? 1 : 0);
    writeWstr(writer, item.titleType());
    if ((flags & FLAG_STAR_ENGRAVE) != 0) {
      writer.u16(OpcodeHash.hash16("StarEngraveInfo")).u16(TYPE_STAR_ENGRAVE);
      writeStarEngraveBody(writer, item.starEngraveInfo());
    }
  }

  private static ItemData readNonEmptyItemBody(PacketReader reader, int itemHash, int flags) {
    long serial = reader.u64();
    int stackCount = (int) reader.u32();
    String gradeId = readWstr(reader);
    float durability = readF32(reader);
    Map<String, Float> status = readStringFloatMap(reader, "Status");
    Map<String, Float> enhanceFactors = readStringFloatMap(reader, "EnhanceFactors");
    List<IncreaseStatus> incStatus = readIncreaseStatusList(reader, "IncreaseStatusList");
    Map<String, String> categories = readStringMap(reader, "Categories");
    List<EventOption> eventOpts = readEventOptions(reader, "EventOptions");
    List<EventOption> specEventOpts = readEventOptions(reader, "SpecialEventOptions");
    int enhanceLevel = (int) reader.u32();
    List<IncreaseStatus> identified = readIncreaseStatusList(reader, "IdentifiedOptions");
    List<EssenceData> essences = readEssences(reader, "Essences");
    Map<Integer, EnchantData> enchants = readEnchantsMap(reader, "Enchants");
    EnchantData tierEnchant =
        (flags & FLAG_TIER_ENCHANT) != 0 ? readTaggedEnchant(reader, "TierEnchantInfo") : null;
    TalismanData talisman =
        (flags & FLAG_TALISMAN) != 0 ? readTaggedTalisman(reader, "TalismanInfo") : null;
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
    boolean sealed = readBool(reader);
    boolean boosting = readBool(reader);
    boolean unidentified = readBool(reader);
    boolean tradable = readBool(reader);
    int goldValue = (int) reader.u32();
    boolean itemLock = readBool(reader);
    long lockExp = readDateTime(reader, "ItemLockExpirationTime");
    String prefix = readWstr(reader);
    String bindType = readWstr(reader);
    long expTime = readDateTime(reader, "ExpirationTime");
    ExtendData extend = (flags & FLAG_EXTEND) != 0 ? readTaggedExtend(reader) : null;
    PeriodOptionInfo period = (flags & FLAG_PERIOD_OPTION) != 0 ? readTaggedPeriod(reader) : null;
    boolean upgradable = readBool(reader);
    String jewel1 = readWstr(reader);
    String jewel2 = readWstr(reader);
    Map<Integer, Integer> dye = readIntIntMap(reader, "DyePartColors");
    float maxDurability = readF32(reader);
    boolean applyPetShape = readBool(reader);
    String titleType = readWstr(reader);
    StarEngraveData starEngrave =
        (flags & FLAG_STAR_ENGRAVE) != 0 ? readTaggedStarEngrave(reader) : null;
    return new ItemData(
        itemHash, serial, stackCount, gradeId, durability, status, enhanceFactors, incStatus,
        categories, eventOpts, specEventOpts, enhanceLevel, identified, essences, enchants,
        tierEnchant, talisman, sealed, boosting, unidentified, tradable, goldValue, itemLock,
        lockExp, prefix, bindType, expTime, extend, period, upgradable, jewel1, jewel2, dye,
        maxDurability, applyPetShape, titleType, starEngrave);
  }

  private static void writeEnchantDataBody(PacketWriter writer, EnchantData data) {
    writeWstr(writer, data.id());
    writeIncreaseStatusList(writer, "Statuses", data.statuses());
    writeEventOptions(writer, "EventOptions", data.eventOptions());
  }

  private static EnchantData readTaggedEnchant(PacketReader reader, String fieldName) {
    expectHeader(reader, fieldName, TYPE_ENCHANT_DATA);
    return readEnchantDataBody(reader);
  }

  private static EnchantData readEnchantDataBody(PacketReader reader) {
    String id = readWstr(reader);
    List<IncreaseStatus> statuses = readIncreaseStatusList(reader, "Statuses");
    List<EventOption> opts = readEventOptions(reader, "EventOptions");
    return new EnchantData(id, statuses, opts);
  }

  private static void writeTalismanDataBody(PacketWriter writer, TalismanData data) {
    writer.u32(Integer.toUnsignedLong(data.level()));
    writeStringIntMap(writer, "Status", data.status());
    writeStringFloatMap(writer, "ConvertedStatus", data.convertedStatus());
  }

  private static TalismanData readTaggedTalisman(PacketReader reader, String fieldName) {
    expectHeader(reader, fieldName, TYPE_TALISMAN_DATA);
    int level = (int) reader.u32();
    Map<String, Integer> status = readStringIntMap(reader, "Status");
    Map<String, Float> converted = readStringFloatMap(reader, "ConvertedStatus");
    return new TalismanData(level, status, converted);
  }

  private static void writePeriodOptionBody(PacketWriter writer, PeriodOptionInfo info) {
    writeStringFloatMap(writer, "Status", info.status());
    writeEventOptions(writer, "EventOptions", info.eventOptions());
  }

  private static PeriodOptionInfo readTaggedPeriod(PacketReader reader) {
    expectHeader(reader, "PeriodOption", TYPE_PERIOD_OPTION);
    return new PeriodOptionInfo(
        readStringFloatMap(reader, "Status"), readEventOptions(reader, "EventOptions"));
  }

  private static void writeStarEngraveBody(PacketWriter writer, StarEngraveData data) {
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

  private static StarEngraveData readTaggedStarEngrave(PacketReader reader) {
    expectHeader(reader, "StarEngraveInfo", TYPE_STAR_ENGRAVE);
    int level = (int) reader.u32();
    int count = readContainerSize(reader, "Pieces", MAP_TAG);
    Map<Integer, PieceInfo> pieces = new LinkedHashMap<>(count * 2);
    for (int index = 0; index < count; index++) {
      int key = (int) reader.u32();
      expectRawHeader(reader, P12BinaryWireCodec.mapValueTag16(index), TYPE_STAR_ENGRAVE);
      pieces.put(key, new PieceInfo(readBool(reader), (int) reader.u32()));
    }
    return new StarEngraveData(level, Map.copyOf(pieces));
  }

  private static void writeExtendDataBody(PacketWriter writer, ExtendData ext) {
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
      writeDateTime(writer, "ExpirationTime", ext.expirationTime());
    }
    if ((flags & 8) != 0) {
      writer.u32(Integer.toUnsignedLong(ext.addBonusLevel()));
    }
    if ((flags & 64) != 0) {
      writeStringList(writer, "MasteryStatusIds", ext.masteryStatusIds());
    }
    if ((flags & 128) != 0) {
      writer.u32(Integer.toUnsignedLong(ext.rebalanceVersion()));
    }
    writeExtendDataTail(writer, ext, flags);
  }

  private static void writeExtendDataTail(PacketWriter writer, ExtendData ext, int flags) {
    if ((flags & 256) != 0) {
      writeWstr(writer, ext.primaryJewelSocketShapeId());
    }
    if ((flags & 512) != 0) {
      writeWstr(writer, ext.secondaryJewelSocketShapeId());
    }
    if ((flags & 2048) != 0) {
      writeStringMap(writer, "Categories", ext.categories());
    }
    if ((flags & 4096) != 0) {
      writeStringFloatMap(writer, "ShiftOptionStatus", ext.shiftOptionStatus());
    }
    if ((flags & 8192) != 0) {
      writeDateTime(writer, "ShiftOptionExpire", ext.shiftOptionExpire());
    }
    if ((flags & 32768) != 0) {
      writer.u8(ext.tempShiftOption() ? 1 : 0);
    }
    if ((flags & 16384) != 0) {
      writer.u8(ext.changedBindType() ? 1 : 0);
    }
    if ((flags & 65536) != 0) {
      writeWstr(writer, ext.petShapeId());
    }
    if ((flags & 131072) != 0) {
      writer.u32(Integer.toUnsignedLong(ext.enhancePoint()));
    }
    if ((flags & 524288) != 0) {
      writer.u32(Integer.toUnsignedLong(ext.enhanceRate()));
    }
    if ((flags & 4194304) != 0) {
      writeStringList(writer, "Essences", ext.essences());
    }
  }

  private static ExtendData readTaggedExtend(PacketReader reader) {
    expectHeader(reader, "ExtendInfo", TYPE_EXTEND_DATA);
    int flags = (int) reader.u32();
    if ((flags & ~PROVEN_EXTEND_FLAGS) != 0) {
      throw new IllegalArgumentException("Unproven Item::ExtendData optional flags: " + flags);
    }
    int version = (int) reader.u32();
    int unbind = (flags & 1) != 0 ? (int) reader.u32() : 0;
    int reid = (flags & 2) != 0 ? (int) reader.u32() : 0;
    int optChg = (flags & 4) != 0 ? (int) reader.u32() : 0;
    long exp = (flags & 32) != 0 ? readDateTime(reader, "ExpirationTime") : 0L;
    int bonus = (flags & 8) != 0 ? (int) reader.u32() : 0;
    List<String> mastery =
        (flags & 64) != 0 ? readStringList(reader, "MasteryStatusIds") : List.of();
    int rebal = (flags & 128) != 0 ? (int) reader.u32() : 0;
    String sock1 = (flags & 256) != 0 ? readWstr(reader) : "";
    String sock2 = (flags & 512) != 0 ? readWstr(reader) : "";
    Map<String, String> cats = (flags & 2048) != 0 ? readStringMap(reader, "Categories") : Map.of();
    Map<String, Float> shift =
        (flags & 4096) != 0 ? readStringFloatMap(reader, "ShiftOptionStatus") : Map.of();
    long shiftExp = (flags & 8192) != 0 ? readDateTime(reader, "ShiftOptionExpire") : 0L;
    boolean tempShift = (flags & 32768) != 0 && readBool(reader);
    boolean chgBind = (flags & 16384) != 0 && readBool(reader);
    String petShape = (flags & 65536) != 0 ? readWstr(reader) : "";
    int enhPt = (flags & 131072) != 0 ? (int) reader.u32() : 0;
    int enhRate = (flags & 524288) != 0 ? (int) reader.u32() : 0;
    List<String> ess = (flags & 4194304) != 0 ? readStringList(reader, "Essences") : List.of();
    return new ExtendData(
        flags, version, unbind, reid, optChg, exp, bonus, mastery, rebal, sock1, sock2, cats,
        shift, shiftExp, tempShift, chgBind, petShape, enhPt, enhRate, ess);
  }

  private static void writeIncreaseStatusList(
      PacketWriter writer, String fieldName, List<IncreaseStatus> items) {
    List<IncreaseStatus> safe = items == null ? List.of() : items;
    writer.u16(OpcodeHash.hash16(fieldName)).u16(ARRAY_TAG).u32(safe.size());
    for (int index = 0; index < safe.size(); index++) {
      IncreaseStatus elem = safe.get(index);
      writer.u16(P12BinaryWireCodec.itemTag16(index)).u16(TYPE_INCREASE_STATUS);
      writeWstr(writer, elem.id());
      writeWstr(writer, elem.increaseType());
      writer.f32(elem.value()).f32(elem.relativeRate());
    }
  }

  private static List<IncreaseStatus> readIncreaseStatusList(PacketReader reader, String fieldName) {
    int count = readContainerSize(reader, fieldName, ARRAY_TAG);
    List<IncreaseStatus> items = new ArrayList<>(count);
    for (int index = 0; index < count; index++) {
      expectRawHeader(reader, P12BinaryWireCodec.itemTag16(index), TYPE_INCREASE_STATUS);
      items.add(new IncreaseStatus(readWstr(reader), readWstr(reader), readF32(reader), readF32(reader)));
    }
    return List.copyOf(items);
  }

  private static void writeEventOptions(
      PacketWriter writer, String fieldName, List<EventOption> items) {
    List<EventOption> safe = items == null ? List.of() : items;
    writer.u16(OpcodeHash.hash16(fieldName)).u16(ARRAY_TAG).u32(safe.size());
    for (int index = 0; index < safe.size(); index++) {
      EventOption opt = safe.get(index);
      writer.u16(P12BinaryWireCodec.itemTag16(index)).u16(TYPE_EVENT_OPTION);
      writer.u32(Integer.toUnsignedLong(opt.hash()));
      writeWstr(writer, opt.skillId());
      writer.u32(Integer.toUnsignedLong(opt.skillLevel()));
      writeStringFloatMap(writer, "Params", opt.params());
      writeWstr(writer, opt.parentType());
      writer.u32(Integer.toUnsignedLong(opt.serial()));
      writer.u8(opt.useInPvp() ? 1 : 0);
      writeWstr(writer, opt.abilityEffect());
      writer.f32(opt.abilityIncreaseValue());
    }
  }

  private static List<EventOption> readEventOptions(PacketReader reader, String fieldName) {
    int count = readContainerSize(reader, fieldName, ARRAY_TAG);
    List<EventOption> items = new ArrayList<>(count);
    for (int index = 0; index < count; index++) {
      expectRawHeader(reader, P12BinaryWireCodec.itemTag16(index), TYPE_EVENT_OPTION);
      int hash = (int) reader.u32();
      String skillId = readWstr(reader);
      int skillLevel = (int) reader.u32();
      Map<String, Float> params = readStringFloatMap(reader, "Params");
      String parentType = readWstr(reader);
      int serial = (int) reader.u32();
      boolean useInPvp = readBool(reader);
      String effect = readWstr(reader);
      float incValue = readF32(reader);
      items.add(
          new EventOption(
              hash, skillId, skillLevel, params, parentType, serial, useInPvp, effect, incValue));
    }
    return List.copyOf(items);
  }

  private static void writeEssences(PacketWriter writer, String fieldName, List<EssenceData> list) {
    List<EssenceData> safe = list == null ? List.of() : list;
    writer.u16(OpcodeHash.hash16(fieldName)).u16(ARRAY_TAG).u32(safe.size());
    for (int index = 0; index < safe.size(); index++) {
      EssenceData elem = safe.get(index);
      writer.u16(P12BinaryWireCodec.itemTag16(index)).u16(TYPE_ESSENCE_DATA);
      writeWstr(writer, elem.id());
      writer.u32(Integer.toUnsignedLong(elem.limitMinLevelMinus()));
      writeEventOptions(writer, "EventOptions", elem.eventOptions());
    }
  }

  private static List<EssenceData> readEssences(PacketReader reader, String fieldName) {
    int count = readContainerSize(reader, fieldName, ARRAY_TAG);
    List<EssenceData> items = new ArrayList<>(count);
    for (int index = 0; index < count; index++) {
      expectRawHeader(reader, P12BinaryWireCodec.itemTag16(index), TYPE_ESSENCE_DATA);
      items.add(new EssenceData(readWstr(reader), (int) reader.u32(), readEventOptions(reader, "EventOptions")));
    }
    return List.copyOf(items);
  }

  private static void writeEnchantsMap(
      PacketWriter writer, String fieldName, Map<Integer, EnchantData> map) {
    Map<Integer, EnchantData> safe = map == null ? Map.of() : map;
    writer.u16(OpcodeHash.hash16(fieldName)).u16(MAP_TAG).u32(safe.size());
    int index = 0;
    for (Map.Entry<Integer, EnchantData> entry : safe.entrySet()) {
      writer.u32(Integer.toUnsignedLong(entry.getKey()));
      writer.u16(P12BinaryWireCodec.mapValueTag16(index)).u16(TYPE_ENCHANT_DATA);
      writeEnchantDataBody(writer, entry.getValue());
      index++;
    }
  }

  private static Map<Integer, EnchantData> readEnchantsMap(PacketReader reader, String fieldName) {
    int count = readContainerSize(reader, fieldName, MAP_TAG);
    Map<Integer, EnchantData> map = new LinkedHashMap<>(count * 2);
    for (int index = 0; index < count; index++) {
      int key = (int) reader.u32();
      expectRawHeader(reader, P12BinaryWireCodec.mapValueTag16(index), TYPE_ENCHANT_DATA);
      map.put(key, readEnchantDataBody(reader));
    }
    return Map.copyOf(map);
  }

  static void writeStringList(PacketWriter writer, String fieldName, List<String> values) {
    List<String> safe = values == null ? List.of() : values;
    writer.u16(OpcodeHash.hash16(fieldName)).u16(ARRAY_TAG).u32(safe.size());
    for (String text : safe) {
      writeWstr(writer, text);
    }
  }

  static List<String> readStringList(PacketReader reader, String fieldName) {
    int count = readContainerSize(reader, fieldName, ARRAY_TAG);
    List<String> values = new ArrayList<>(count);
    for (int index = 0; index < count; index++) {
      values.add(readWstr(reader));
    }
    return List.copyOf(values);
  }

  static void writeStringMap(PacketWriter writer, String fieldName, Map<String, String> values) {
    Map<String, String> safe = values == null ? Map.of() : values;
    writer.u16(OpcodeHash.hash16(fieldName)).u16(MAP_TAG).u32(safe.size());
    for (Map.Entry<String, String> entry : safe.entrySet()) {
      writeWstr(writer, entry.getKey());
      writeWstr(writer, entry.getValue());
    }
  }

  static Map<String, String> readStringMap(PacketReader reader, String fieldName) {
    int count = readContainerSize(reader, fieldName, MAP_TAG);
    Map<String, String> values = new LinkedHashMap<>(count * 2);
    for (int index = 0; index < count; index++) {
      values.put(readWstr(reader), readWstr(reader));
    }
    return Map.copyOf(values);
  }

  static void writeStringFloatMap(
      PacketWriter writer, String fieldName, Map<String, Float> values) {
    Map<String, Float> safe = values == null ? Map.of() : values;
    writer.u16(OpcodeHash.hash16(fieldName)).u16(MAP_TAG).u32(safe.size());
    for (Map.Entry<String, Float> entry : safe.entrySet()) {
      writeWstr(writer, entry.getKey());
      writer.f32(entry.getValue());
    }
  }

  static Map<String, Float> readStringFloatMap(PacketReader reader, String fieldName) {
    int count = readContainerSize(reader, fieldName, MAP_TAG);
    Map<String, Float> values = new LinkedHashMap<>(count * 2);
    for (int index = 0; index < count; index++) {
      values.put(readWstr(reader), readF32(reader));
    }
    return Map.copyOf(values);
  }

  static void writeStringIntMap(
      PacketWriter writer, String fieldName, Map<String, Integer> values) {
    Map<String, Integer> safe = values == null ? Map.of() : values;
    writer.u16(OpcodeHash.hash16(fieldName)).u16(MAP_TAG).u32(safe.size());
    for (Map.Entry<String, Integer> entry : safe.entrySet()) {
      writeWstr(writer, entry.getKey());
      writer.u32(Integer.toUnsignedLong(entry.getValue()));
    }
  }

  static Map<String, Integer> readStringIntMap(PacketReader reader, String fieldName) {
    int count = readContainerSize(reader, fieldName, MAP_TAG);
    Map<String, Integer> values = new LinkedHashMap<>(count * 2);
    for (int index = 0; index < count; index++) {
      values.put(readWstr(reader), (int) reader.u32());
    }
    return Map.copyOf(values);
  }

  static void writeIntIntMap(PacketWriter writer, String fieldName, Map<Integer, Integer> values) {
    Map<Integer, Integer> safe = values == null ? Map.of() : values;
    writer.u16(OpcodeHash.hash16(fieldName)).u16(MAP_TAG).u32(safe.size());
    for (Map.Entry<Integer, Integer> entry : safe.entrySet()) {
      writer.u32(Integer.toUnsignedLong(entry.getKey()));
      writer.u32(Integer.toUnsignedLong(entry.getValue()));
    }
  }

  static Map<Integer, Integer> readIntIntMap(PacketReader reader, String fieldName) {
    int count = readContainerSize(reader, fieldName, MAP_TAG);
    Map<Integer, Integer> values = new LinkedHashMap<>(count * 2);
    for (int index = 0; index < count; index++) {
      values.put((int) reader.u32(), (int) reader.u32());
    }
    return Map.copyOf(values);
  }

  static void writeDateTime(PacketWriter writer, String fieldName, long micros) {
    writer.u16(OpcodeHash.hash16(fieldName)).u16(DATETIME_TAG).u64(micros);
  }

  static long readDateTime(PacketReader reader, String fieldName) {
    expectHeader(reader, fieldName, DATETIME_TAG);
    return reader.u64();
  }

  static void writeWstr(PacketWriter writer, String text) {
    writer.bytes(RoleListBuilder.wstr(text == null ? "" : text));
  }

  static String readWstr(PacketReader reader) {
    int codeUnits = reader.u16();
    if (codeUnits < 1 || codeUnits * 2 > reader.remaining()) {
      throw new IllegalArgumentException("Invalid wide string length: " + codeUnits);
    }
    byte[] raw = reader.bytes(codeUnits * 2);
    if (raw[raw.length - 1] != 0 || raw[raw.length - 2] != 0) {
      throw new IllegalArgumentException("Unterminated wide string");
    }
    String decoded = new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
    if (decoded.indexOf('\0') >= 0) {
      throw new IllegalArgumentException("Embedded NUL in wide string");
    }
    return decoded;
  }

  static boolean readBool(PacketReader reader) {
    int raw = reader.u8();
    if (raw > 1) {
      throw new IllegalArgumentException("Invalid bool byte: " + raw);
    }
    return raw == 1;
  }

  static float readF32(PacketReader reader) {
    return Float.intBitsToFloat((int) reader.u32());
  }

  static int readContainerSize(PacketReader reader, String fieldName, int expectedType) {
    expectHeader(reader, fieldName, expectedType);
    long count = reader.u32();
    if (count < 0L || count > MAX_ITEMS || count > reader.remaining()) {
      throw new IllegalArgumentException("Container count out of bounds for " + fieldName + ": " + count);
    }
    return (int) count;
  }

  static void expectHeader(PacketReader reader, String fieldName, int expectedType) {
    expectRawHeader(reader, OpcodeHash.hash16(fieldName), expectedType);
  }

  static void expectRawHeader(PacketReader reader, int expectedTag, int expectedType) {
    int actualTag = reader.u16();
    int actualType = reader.u16();
    if (actualTag != expectedTag || actualType != expectedType) {
      throw new IllegalArgumentException(
          "Wire header mismatch expected=" + expectedTag + ":" + expectedType
              + " actual=" + actualTag + ":" + actualType);
    }
  }
}

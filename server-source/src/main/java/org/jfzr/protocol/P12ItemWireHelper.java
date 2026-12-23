/* 【模块职责】处理原生物品子结构与依标志出现的强化、刻印等附加字段。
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

  static final int ARRAY_TAG = P12BinaryWireCodec.ARRAY_TYPE_TAG;
  static final int MAP_TAG = P12BinaryWireCodec.MAP_TYPE_TAG;
  static final int DATETIME_TAG = P12BinaryWireCodec.DATETIME_TYPE_TAG;
  static final int MAX_ITEMS = 4096;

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
    ItemCoreMessageFields.writeItemBody(writer, item);
  }

  public static ItemData readTaggedItem(PacketReader reader, String fieldName) {
    int actualTag = reader.u16();
    int expectedTag = OpcodeHash.hash16(fieldName);
    if (actualTag != expectedTag) {
      throw new IllegalArgumentException(
          "Item field tag mismatch for " + fieldName + ": " + actualTag);
    }
    return ItemCoreMessageFields.readItemBody(reader);
  }

  public static void writeItemBody(PacketWriter writer, ItemData item) {
    ItemCoreMessageFields.writeItemBody(writer, item);
  }

  public static ItemData readItemBody(PacketReader reader) {
    return ItemCoreMessageFields.readItemBody(reader);
  }

  static void writeStringList(PacketWriter writer, String fieldName, List<String> values) {
    ItemPrimitiveCollections.writeStringList(writer, fieldName, values);
  }

  static List<String> readStringList(PacketReader reader, String fieldName) {
    return ItemPrimitiveCollections.readStringList(reader, fieldName);
  }

  static void writeStringMap(PacketWriter writer, String fieldName, Map<String, String> values) {
    ItemPrimitiveCollections.writeStringMap(writer, fieldName, values);
  }

  static Map<String, String> readStringMap(PacketReader reader, String fieldName) {
    return ItemPrimitiveCollections.readStringMap(reader, fieldName);
  }

  static void writeStringFloatMap(
      PacketWriter writer, String fieldName, Map<String, Float> values) {
    ItemPrimitiveCollections.writeStringFloatMap(writer, fieldName, values);
  }

  static Map<String, Float> readStringFloatMap(PacketReader reader, String fieldName) {
    return ItemPrimitiveCollections.readStringFloatMap(reader, fieldName);
  }

  static void writeStringIntMap(
      PacketWriter writer, String fieldName, Map<String, Integer> values) {
    ItemPrimitiveCollections.writeStringIntMap(writer, fieldName, values);
  }

  static Map<String, Integer> readStringIntMap(PacketReader reader, String fieldName) {
    return ItemPrimitiveCollections.readStringIntMap(reader, fieldName);
  }

  static void writeIntIntMap(PacketWriter writer, String fieldName, Map<Integer, Integer> values) {
    ItemPrimitiveCollections.writeIntIntMap(writer, fieldName, values);
  }

  static Map<Integer, Integer> readIntIntMap(PacketReader reader, String fieldName) {
    return ItemPrimitiveCollections.readIntIntMap(reader, fieldName);
  }

  static void writeDateTime(PacketWriter writer, String fieldName, long micros) {
    ItemPrimitiveCollections.writeDateTime(writer, fieldName, micros);
  }

  static long readDateTime(PacketReader reader, String fieldName) {
    return ItemPrimitiveCollections.readDateTime(reader, fieldName);
  }

  static void writeWstr(PacketWriter writer, String text) {
    ItemPrimitiveCollections.writeWstr(writer, text);
  }

  static String readWstr(PacketReader reader) {
    return ItemPrimitiveCollections.readWstr(reader);
  }

  static boolean readBool(PacketReader reader) {
    return ItemPrimitiveCollections.readBool(reader);
  }

  static float readF32(PacketReader reader) {
    return ItemPrimitiveCollections.readF32(reader);
  }

  static int readContainerSize(PacketReader reader, String fieldName, int expectedType) {
    return ItemPrimitiveCollections.readContainerSize(reader, fieldName, expectedType);
  }

  static void expectHeader(PacketReader reader, String fieldName, int expectedType) {
    ItemPrimitiveCollections.expectHeader(reader, fieldName, expectedType);
  }

  static void expectRawHeader(PacketReader reader, int expectedTag, int expectedType) {
    ItemPrimitiveCollections.expectRawHeader(reader, expectedTag, expectedType);
  }
}

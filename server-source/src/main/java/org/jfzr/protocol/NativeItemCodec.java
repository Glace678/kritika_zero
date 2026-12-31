/* 【模块职责】编解码原生物品及可复用的嵌入前缀。
 * 【上游入口与下游输出】MailSync、BankSync 和 RebuyWire 处理不同容器时复用同一物品结构。
 * 【线程模型与不变量】前缀返回精确已用字节；只读写当前物品，UID 不可重新分配。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改布局后跑 Phase8PlayabilityRegression，覆盖仓库和邮件物品表示。
 */

package org.jfzr.protocol;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class NativeItemCodec {
  private static final int MIN_STRING_FLOAT_ENTRY_BYTES = 8;
  private static final int MIN_STRING_MAP_ENTRY_BYTES = 8;
  private static final int MIN_EVENT_OPTION_BYTES = 41;
  private static final int MIN_INCREASE_STATUS_BYTES = 20;
  private static final int MIN_ENCHANT_ENTRY_BYTES = 28;
  private static final int MIN_STAR_ENGRAVE_PIECE_BYTES = 13;
  private static final int MIN_DYE_PART_COLOR_BYTES = 8;

  private NativeItemCodec() {}

  public static NativeItemCodec.Parsed decodePrefix(byte[] payload, int pos) {
    if (payload != null && pos >= 0 && pos <= payload.length) {
      NativeWireCodec.Wire wire = new NativeWireCodec.Wire(payload, null);
      wire.pos = pos;
      schema(wire);
      return new NativeItemCodec.Parsed(wire.values, wire.fields, pos, wire.pos);
    } else {
      throw new IllegalArgumentException("Invalid Item offset");
    }
  }

  public static NativeWireCodec.Decoded decode(byte[] payload) {
    NativeWireCodec.Wire wire = new NativeWireCodec.Wire(payload, null);
    schema(wire);
    wire.finish();
    return new NativeWireCodec.Decoded(0, wire.values, wire.fields);
  }

  public static byte[] encode(Map<String, Object> lookup) {
    NativeWireCodec.Wire wire = new NativeWireCodec.Wire(null, lookup);
    schema(wire);
    wire.finish();
    return wire.out.toByteArray();
  }

  static int hash(String hashKey) {
    return NativeWireCodec.hash(hashKey);
  }

  private static long nonNegativeI32(NativeWireCodec.Wire wire, String key) {
    long value = wire.i32(key);
    if (value < 0L) {
      throw wire.error("Negative " + key + ": " + value);
    }
    return value;
  }

  private static float nonNegativeF32(NativeWireCodec.Wire wire, String key) {
    float value = wire.f32(key);
    if (value < 0.0f) {
      throw wire.error("Negative " + key + ": " + value);
    }
    return value;
  }

  static void empty(NativeWireCodec.Wire wire, String emptyKey, int emptyIndex) {
    wire.header(emptyKey, emptyKey, emptyIndex);
    int currentPosition = wire.position();
    if (wire.reading) {
      long count = wire.raw(4, 0L);
      if (count != 0L) {
        throw wire.error("Nonempty " + emptyKey + " needs a proven element codec");
      }
      wire.values.put(emptyKey, new ArrayList<>());
    } else {
      Object currentInput = wire.input(emptyKey);
      if (!(currentInput instanceof List)) {
        throw wire.error("Expected list " + emptyKey);
      }
      if (!((List<?>) currentInput).isEmpty()) {
        throw wire.error("Nonempty " + emptyKey + " needs a proven element codec");
      }
      wire.raw(4, 0L);
    }
    wire.field(emptyKey + ".size", "u32", currentPosition, 0);
  }

  static void stringFloatMap(NativeWireCodec.Wire wire, String stringFloatMapKey) {
    wire.list(
        stringFloatMapKey,
        52878,
        MIN_STRING_FLOAT_ENTRY_BYTES,
        inputWire -> {
          inputWire.string("Key");
          inputWire.f32("Value");
        });
  }

  static void stringMap(NativeWireCodec.Wire wire, String stringMapKey) {
    wire.list(
        stringMapKey,
        52878,
        MIN_STRING_MAP_ENTRY_BYTES,
        inputWire -> {
          inputWire.string("Key");
          inputWire.string("Value");
        });
  }

  static void events(NativeWireCodec.Wire wire, String eventsKey) {
    wire.objects(
        eventsKey,
        "Apple::EventOption",
        MIN_EVENT_OPTION_BYTES,
        inputWire -> {
          inputWire.u32("Hash");
          inputWire.string("SkillId");
          inputWire.u32("SkillLevel");
          stringFloatMap(inputWire, "Params");
          inputWire.string("ParentType");
          inputWire.u32("Serial");
          inputWire.bool8("UseInPvp");
          inputWire.string("AbilityEffect");
          inputWire.f32("AbilityIncreaseValue");
        });
  }

  static void enchantData(NativeWireCodec.Wire wire) {
    wire.string("Id");
    wire.objects(
        "Statuses",
        "Apple::IncreaseStatus",
        MIN_INCREASE_STATUS_BYTES,
        statusWire -> {
          statusWire.string("Id");
          statusWire.string("IncreaseType");
          statusWire.f32("Value");
          statusWire.f32("RelativeRate");
        });
    events(wire, "EventOptions");
  }

  static void enchants(NativeWireCodec.Wire wire, String enchantsKey) {
    wire.list(
        enchantsKey,
        52878,
        MIN_ENCHANT_ENTRY_BYTES,
        entryWire -> {
          entryWire.u32("Key");
          entryWire.object(
              "Value",
              "item_second_" + entryWire.index,
              hash("Apple::Item::EnchantData"),
              NativeItemCodec::enchantData);
        });
  }

  static void starEngrave(NativeWireCodec.Wire wire) {
    wire.u32("Level");
    wire.list(
        "Pieces",
        52878,
        MIN_STAR_ENGRAVE_PIECE_BYTES,
        entryWire -> {
          entryWire.u32("Key");
          entryWire.object(
              "Value",
              "item_second_" + entryWire.index,
              P12ItemWireHelper.TYPE_STAR_ENGRAVE,
              pieceWire -> {
                pieceWire.bool8("Active");
                pieceWire.u32("AttemptCount");
              });
        });
  }

  static void schema(NativeWireCodec.Wire wire) {
    wire.constant("$typeTag", 2, 24720L);
    long u16 = wire.u16("OptionalFlags");
    long allowedFlags = P12ItemWireHelper.FLAG_EXTEND | P12ItemWireHelper.FLAG_STAR_ENGRAVE;
    if ((u16 & ~allowedFlags) != 0L) {
      throw wire.error("Unproven Apple::Item optional flags: " + u16);
    } else {
      long u32 = wire.u32("ItemHash");
      if (u32 != 0L) {
        wire.u64("Serial");
        nonNegativeI32(wire, "StackCount");
        wire.string("GradeId");
        nonNegativeF32(wire, "Durability");
        stringFloatMap(wire, "Status");
        stringFloatMap(wire, "EnhanceFactors");
        empty(wire, "IncreaseStatusList", 14652);
        stringMap(wire, "Categories");
        events(wire, "EventOptions");
        events(wire, "SpecialEventOptions");
        nonNegativeI32(wire, "EnhanceLevel");
        empty(wire, "IdentifiedOptions", 14652);
        empty(wire, "Essences", 14652);
        enchants(wire, "Enchants");

        for (String text : List.of("IsSealed", "IsBoosting", "IsUnidentified", "IsTradable")) {
          wire.bool8(text);
        }

        nonNegativeI32(wire, "GoldValue");
        wire.bool8("IsItemLock");
        wire.date("ItemLockExpirationTime");
        wire.string("PrefixOptionName");
        wire.string("BindType");
        wire.date("ExpirationTime");
        if ((u16 & 1L) != 0L) {
          wire.object(
              "ExtendInfo", "ExtendInfo", hash("Apple::Item::ExtendData"), NativeItemCodec::extend);
        }

        wire.bool8("IsUpgradable");
        wire.string("PrimaryJewelId");
        wire.string("SecondaryJewelId");
        wire.list(
            "DyePartColors",
            52878,
            MIN_DYE_PART_COLOR_BYTES,
            inputWire -> {
              inputWire.i32("Key");
              inputWire.i32("Value");
            });
        nonNegativeF32(wire, "MaxDurability");
        wire.bool8("IsApplyPetShapeId");
        wire.string("TitleType");
        if ((u16 & P12ItemWireHelper.FLAG_STAR_ENGRAVE) != 0L) {
          wire.object(
              "StarEngraveInfo",
              "StarEngraveInfo",
              P12ItemWireHelper.TYPE_STAR_ENGRAVE,
              NativeItemCodec::starEngrave);
        }
      }
    }
  }

  static void extend(NativeWireCodec.Wire wire) {
    long u32 = wire.u32("Flags");
    long identifier = 4979695L;
    if ((u32 & ~identifier) != 0L) {
      throw wire.error("Unproven Item::ExtendData optional flags: " + u32);
    } else {
      wire.i32("Version");
      if ((u32 & 1L) != 0L) {
        nonNegativeI32(wire, "UnBindCount");
      }

      if ((u32 & 2L) != 0L) {
        nonNegativeI32(wire, "ReidentifyCount");
      }

      if ((u32 & 4L) != 0L) {
        nonNegativeI32(wire, "EventOptionChangeCount");
      }

      if ((u32 & 32L) != 0L) {
        wire.date("ExpirationTime");
      }

      if ((u32 & 8L) != 0L) {
        wire.i32("AddBonusLevel");
      }

      if ((u32 & 64L) != 0L) {
        wire.strings("MasteryStatusIds");
      }

      if ((u32 & 128L) != 0L) {
        wire.i32("RebalanceVersion");
      }

      if ((u32 & 256L) != 0L) {
        wire.string("PrimaryJewelSocketShapeId");
      }

      if ((u32 & 512L) != 0L) {
        wire.string("SecondaryJewelSocketShapeId");
      }

      if ((u32 & 2048L) != 0L) {
        stringMap(wire, "Categories");
      }

      if ((u32 & 4096L) != 0L) {
        stringFloatMap(wire, "ShiftOptionStatus");
      }

      if ((u32 & 8192L) != 0L) {
        wire.date("ShiftOptionExpire");
      }

      if ((u32 & 32768L) != 0L) {
        wire.bool8("IsTempShiftOption");
      }

      if ((u32 & 16384L) != 0L) {
        wire.bool8("IsChangedBindType");
      }

      if ((u32 & 65536L) != 0L) {
        wire.string("PetShapeId");
      }

      if ((u32 & 131072L) != 0L) {
        nonNegativeI32(wire, "EnhancePoint");
      }

      if ((u32 & 524288L) != 0L) {
        nonNegativeI32(wire, "EnhanceRate");
      }

      if ((u32 & 4194304L) != 0L) {
        wire.strings("Essences");
      }
    }
  }

  public static Map<String, Object> basic(
      int basicIndex,
      long basicId,
      int inputBasicIndex,
      String basicKey,
      float amount,
      float inputAmount,
      Map<String, Float> lookup,
      long inputBasicId,
      long localBasicId) {
    List<Map<String, Object>> liveEnchants =
        org.jfzr.economy.EnchantService.loadWireEnchantsBySerial(basicId);
    return basic(
        basicIndex,
        basicId,
        inputBasicIndex,
        basicKey,
        amount,
        inputAmount,
        lookup,
        inputBasicId,
        localBasicId,
        liveEnchants);
  }

  public record ItemExtensions(
      String primarySocketShapeId,
      String secondarySocketShapeId,
      String primaryJewelId,
      String secondaryJewelId,
      P12ItemWireHelper.StarEngraveData starEngraveData) {
    public static final ItemExtensions EMPTY = new ItemExtensions("", "", "", "", null);

    public ItemExtensions {
      primarySocketShapeId = primarySocketShapeId == null ? "" : primarySocketShapeId;
      secondarySocketShapeId = secondarySocketShapeId == null ? "" : secondarySocketShapeId;
      primaryJewelId = primaryJewelId == null ? "" : primaryJewelId;
      secondaryJewelId = secondaryJewelId == null ? "" : secondaryJewelId;
    }

    public boolean hasSocketShapes() {
      return !primarySocketShapeId.isEmpty() || !secondarySocketShapeId.isEmpty();
    }

    public boolean hasStarEngrave() {
      return starEngraveData != null
          && (starEngraveData.level() > 0 || !starEngraveData.pieces().isEmpty());
    }
  }

  public static Map<String, Object> basic(
      int basicIndex,
      long basicId,
      int inputBasicIndex,
      String basicKey,
      float amount,
      float inputAmount,
      Map<String, Float> lookup,
      long inputBasicId,
      long localBasicId,
      List<Map<String, Object>> enchants) {
    return basic(
        basicIndex,
        basicId,
        inputBasicIndex,
        basicKey,
        amount,
        inputAmount,
        lookup,
        inputBasicId,
        localBasicId,
        enchants,
        ItemExtensions.EMPTY);
  }

  public static Map<String, Object> basic(
      int basicIndex,
      long basicId,
      int inputBasicIndex,
      String basicKey,
      float amount,
      float inputAmount,
      Map<String, Float> lookup,
      long inputBasicId,
      long localBasicId,
      List<Map<String, Object>> enchants,
      ItemExtensions extensions) {
    LinkedHashMap orderedLookup = new LinkedHashMap();
    orderedLookup.put("OptionalFlags", Long.valueOf(0L));
    orderedLookup.put("ItemHash", Long.valueOf(Integer.toUnsignedLong(basicIndex)));
    if (basicIndex == 0) {
      return orderedLookup;
    } else {
      ItemExtensions ext = extensions == null ? ItemExtensions.EMPTY : extensions;
      long optionalFlags = 0L;
      orderedLookup.put("Serial", Long.valueOf(basicId));
      orderedLookup.put("StackCount", Long.valueOf((long) inputBasicIndex));
      orderedLookup.put("GradeId", basicKey);
      orderedLookup.put("Durability", Float.valueOf(amount));
      orderedLookup.put(
          "Status",
          lookup.entrySet().stream()
              .map(entry -> Map.of("Key", entry.getKey(), "Value", entry.getValue()))
              .toList());

      for (String text : List.of("EnhanceFactors", "IncreaseStatusList", "Categories",
          "EventOptions", "SpecialEventOptions", "IdentifiedOptions", "Essences", "DyePartColors")) {
        orderedLookup.put(text, List.of());
      }
      orderedLookup.put("Enchants", enchants == null ? List.of() : List.copyOf(enchants));
      orderedLookup.put("EnhanceLevel", Long.valueOf(0L));

      for (String currentText : List.of("IsSealed", "IsBoosting", "IsUnidentified",
          "IsItemLock", "IsUpgradable", "IsApplyPetShapeId")) {
        orderedLookup.put(currentText, Long.valueOf(0L));
      }

      orderedLookup.put("IsTradable", Long.valueOf(1L));
      orderedLookup.put("GoldValue", Long.valueOf(0L));
      orderedLookup.put("ItemLockExpirationTime", Long.valueOf(inputBasicId));
      orderedLookup.put("PrefixOptionName", "");
      orderedLookup.put("BindType", "UNDEFINED");
      orderedLookup.put("ExpirationTime", Long.valueOf(localBasicId));
      if (ext.hasSocketShapes()) {
        optionalFlags |= P12ItemWireHelper.FLAG_EXTEND;
        orderedLookup.put(
            "ExtendInfo",
            ItemUpgradeMessageFields.buildSocketExtendInfoMap(
                ext.primarySocketShapeId(), ext.secondarySocketShapeId()));
      }
      orderedLookup.put("PrimaryJewelId", ext.primaryJewelId());
      orderedLookup.put("SecondaryJewelId", ext.secondaryJewelId());
      orderedLookup.put("MaxDurability", Float.valueOf(inputAmount));
      orderedLookup.put("TitleType", "NONE");
      if (ext.hasStarEngrave()) {
        optionalFlags |= P12ItemWireHelper.FLAG_STAR_ENGRAVE;
        orderedLookup.put(
            "StarEngraveInfo",
            ItemUpgradeMessageFields.buildStarEngraveInfoMap(ext.starEngraveData()));
      }
      orderedLookup.put("OptionalFlags", Long.valueOf(optionalFlags));
      return orderedLookup;
    }
  }

  public static record Parsed(
      Map<String, Object> values, List<NativeWireCodec.Field> fields, int offset, int end) {
    public Parsed(
        Map<String, Object> values, List<NativeWireCodec.Field> fields, int offset, int end) {
      values = Collections.unmodifiableMap(new LinkedHashMap(values));
      fields = List.copyOf(fields);
      this.values = values;
      this.fields = fields;
      this.offset = offset;
      this.end = end;
    }
  }
}

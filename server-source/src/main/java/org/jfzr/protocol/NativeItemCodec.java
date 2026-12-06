package org.jfzr.protocol;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class NativeItemCodec {
  private NativeItemCodec() {
  }

  public static NativeItemCodec.Parsed decodePrefix(byte[] var0, int var1) {
    if (var0 != null && var1 >= 0 && var1 <= var0.length) {
      NativeWireCodec.Wire var2 = new NativeWireCodec.Wire(var0, null);
      var2.pos = var1;
      schema(var2);
      return new NativeItemCodec.Parsed(var2.values, var2.fields, var1, var2.pos);
    } else {
      throw new IllegalArgumentException("Invalid Item offset");
    }
  }

  public static NativeWireCodec.Decoded decode(byte[] var0) {
    NativeWireCodec.Wire var1 = new NativeWireCodec.Wire(var0, null);
    schema(var1);
    var1.finish();
    return new NativeWireCodec.Decoded(0, var1.values, var1.fields);
  }

  public static byte[] encode(Map<String, Object> var0) {
    NativeWireCodec.Wire var1 = new NativeWireCodec.Wire(null, var0);
    schema(var1);
    var1.finish();
    return var1.out.toByteArray();
  }

  static int hash(String var0) {
    return NativeWireCodec.hash(var0);
  }

  static void empty(NativeWireCodec.Wire var0, String var1, int var2) {
    var0.list(var1, var2, var1x -> {
      throw var1x.error("Nonempty " + var1 + " needs a proven element codec");
    });
  }

  static void stringFloatMap(NativeWireCodec.Wire var0, String var1) {
    var0.list(var1, 52878, var0x -> {
      var0x.string("Key");
      var0x.f32("Value");
    });
  }

  static void stringMap(NativeWireCodec.Wire var0, String var1) {
    var0.list(var1, 52878, var0x -> {
      var0x.string("Key");
      var0x.string("Value");
    });
  }

  static void events(NativeWireCodec.Wire var0, String var1) {
    var0.objects(var1, "Apple::EventOption", var0x -> {
      var0x.u32("Hash");
      var0x.string("SkillId");
      var0x.u32("SkillLevel");
      stringFloatMap(var0x, "Params");
      var0x.string("ParentType");
      var0x.u32("Serial");
      var0x.bool8("UseInPvp");
      var0x.string("AbilityEffect");
      var0x.f32("AbilityIncreaseValue");
    });
  }

  static void schema(NativeWireCodec.Wire var0) {
    var0.constant("$typeTag", 2, 24720L);
    long var1 = var0.u16("OptionalFlags");
    if ((var1 & -2L) != 0L) {
      throw var0.error("Unproven Apple::Item optional flags: " + var1);
    } else {
      long var3 = var0.u32("ItemHash");
      if (var3 != 0L) {
        var0.u64("Serial");
        var0.i32("StackCount");
        var0.string("GradeId");
        var0.f32("Durability");
        stringFloatMap(var0, "Status");
        stringFloatMap(var0, "EnhanceFactors");
        empty(var0, "IncreaseStatusList", 14652);
        stringMap(var0, "Categories");
        events(var0, "EventOptions");
        events(var0, "SpecialEventOptions");
        var0.i32("EnhanceLevel");
        empty(var0, "IdentifiedOptions", 14652);
        empty(var0, "Essences", 14652);
        empty(var0, "Enchants", 52878);

        for (String var6 : List.of("IsSealed", "IsBoosting", "IsUnidentified", "IsTradable")) {
          var0.bool8(var6);
        }

        var0.i32("GoldValue");
        var0.bool8("IsItemLock");
        var0.date("ItemLockExpirationTime");
        var0.string("PrefixOptionName");
        var0.string("BindType");
        var0.date("ExpirationTime");
        if ((var1 & 1L) != 0L) {
          var0.object("ExtendInfo", "ExtendInfo", hash("Apple::Item::ExtendData"), NativeItemCodec::extend);
        }

        var0.bool8("IsUpgradable");
        var0.string("PrimaryJewelId");
        var0.string("SecondaryJewelId");
        var0.list("DyePartColors", 52878, var0x -> {
          var0x.i32("Key");
          var0x.i32("Value");
        });
        var0.f32("MaxDurability");
        var0.bool8("IsApplyPetShapeId");
        var0.string("TitleType");
      }
    }
  }

  static void extend(NativeWireCodec.Wire var0) {
    long var1 = var0.u32("Flags");
    long var3 = 4979695L;
    if ((var1 & ~var3) != 0L) {
      throw var0.error("Unproven Item::ExtendData optional flags: " + var1);
    } else {
      var0.i32("Version");
      if ((var1 & 1L) != 0L) {
        var0.i32("UnBindCount");
      }

      if ((var1 & 2L) != 0L) {
        var0.i32("ReidentifyCount");
      }

      if ((var1 & 4L) != 0L) {
        var0.i32("EventOptionChangeCount");
      }

      if ((var1 & 32L) != 0L) {
        var0.date("ExpirationTime");
      }

      if ((var1 & 8L) != 0L) {
        var0.i32("AddBonusLevel");
      }

      if ((var1 & 64L) != 0L) {
        var0.strings("MasteryStatusIds");
      }

      if ((var1 & 128L) != 0L) {
        var0.i32("RebalanceVersion");
      }

      if ((var1 & 256L) != 0L) {
        var0.string("PrimaryJewelSocketShapeId");
      }

      if ((var1 & 512L) != 0L) {
        var0.string("SecondaryJewelSocketShapeId");
      }

      if ((var1 & 2048L) != 0L) {
        stringMap(var0, "Categories");
      }

      if ((var1 & 4096L) != 0L) {
        stringFloatMap(var0, "ShiftOptionStatus");
      }

      if ((var1 & 8192L) != 0L) {
        var0.date("ShiftOptionExpire");
      }

      if ((var1 & 32768L) != 0L) {
        var0.bool8("IsTempShiftOption");
      }

      if ((var1 & 16384L) != 0L) {
        var0.bool8("IsChangedBindType");
      }

      if ((var1 & 65536L) != 0L) {
        var0.string("PetShapeId");
      }

      if ((var1 & 131072L) != 0L) {
        var0.i32("EnhancePoint");
      }

      if ((var1 & 524288L) != 0L) {
        var0.i32("EnhanceRate");
      }

      if ((var1 & 4194304L) != 0L) {
        var0.strings("Essences");
      }
    }
  }

  public static Map<String, Object> basic(int var0, long var1, int var3, String var4, float var5, float var6, Map<String, Float> var7, long var8, long var10) {
    LinkedHashMap var12 = new LinkedHashMap();
    var12.put("OptionalFlags", Long.valueOf(0L));
    var12.put("ItemHash", Long.valueOf(Integer.toUnsignedLong(var0)));
    if (var0 == 0) {
      return var12;
    } else {
      var12.put("Serial", Long.valueOf(var1));
      var12.put("StackCount", Long.valueOf((long)var3));
      var12.put("GradeId", var4);
      var12.put("Durability", Float.valueOf(var5));
      var12.put("Status", var7.entrySet().stream().map(var0x -> Map.of("Key", var0x.getKey(), "Value", var0x.getValue())).toList());

      for (String var14 : List.of(
        "EnhanceFactors",
        "IncreaseStatusList",
        "Categories",
        "EventOptions",
        "SpecialEventOptions",
        "IdentifiedOptions",
        "Essences",
        "Enchants",
        "DyePartColors"
      )) {
        var12.put(var14, List.of());
      }

      var12.put("EnhanceLevel", Long.valueOf(0L));

      for (String var16 : List.of("IsSealed", "IsBoosting", "IsUnidentified", "IsItemLock", "IsUpgradable", "IsApplyPetShapeId")) {
        var12.put(var16, Long.valueOf(0L));
      }

      var12.put("IsTradable", Long.valueOf(1L));
      var12.put("GoldValue", Long.valueOf(0L));
      var12.put("ItemLockExpirationTime", Long.valueOf(var8));
      var12.put("PrefixOptionName", "");
      var12.put("BindType", "UNDEFINED");
      var12.put("ExpirationTime", Long.valueOf(var10));
      var12.put("PrimaryJewelId", "");
      var12.put("SecondaryJewelId", "");
      var12.put("MaxDurability", Float.valueOf(var6));
      var12.put("TitleType", "NONE");
      return var12;
    }
  }

  public static record Parsed(Map<String, Object> values, List<NativeWireCodec.Field> fields, int offset, int end) {
    public Parsed(Map<String, Object> values, List<NativeWireCodec.Field> fields, int offset, int end) {
      values = Collections.unmodifiableMap(new LinkedHashMap(values));
      fields = List.copyOf(fields);
      this.values = values;
      this.fields = fields;
      this.offset = offset;
      this.end = end;
    }
  }
}

package org.jfzr.protocol;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

public final class EncryptedStatusNativeCodec {
  private EncryptedStatusNativeCodec() {
  }

  public static EncryptedStatusNativeCodec.Parsed decodePrefix(byte[] var0, int var1) {
    if (var0 != null && var1 >= 0 && var1 <= var0.length) {
      NativeWireCodec.Wire var2 = new NativeWireCodec.Wire(var0, null);
      var2.pos = var1;
      root(var2);
      return new EncryptedStatusNativeCodec.Parsed(var2.values, var2.fields, var2.pos);
    } else {
      throw new IllegalArgumentException("Invalid status offset");
    }
  }

  public static NativeWireCodec.Decoded decode(byte[] var0) {
    NativeWireCodec.Wire var1 = new NativeWireCodec.Wire(var0, null);
    root(var1);
    var1.finish();
    return new NativeWireCodec.Decoded(0, var1.values, var1.fields);
  }

  public static byte[] encode(Map<String, Object> var0) {
    NativeWireCodec.Wire var1 = new NativeWireCodec.Wire(null, var0);
    root(var1);
    var1.finish();
    return var1.out.toByteArray();
  }

  private static void root(NativeWireCodec.Wire var0) {
    var0.object("Status", "Status", NativeWireCodec.hash("Apple::Logic::EncryptedStatusContainer"), EncryptedStatusNativeCodec::schema);
  }

  static void schema(NativeWireCodec.Wire var0) {
    var0.list("StringContainer", 14652, var0x -> RoleOtherPlayerNativeCodec.narrow(var0x, "Value"));
    var0.list("FloatContainer", 14652, var0x -> encryptedFloat(var0x, "Value"));
    var0.list("IntContainer", 14652, var0x -> encryptedInt(var0x, "Value", 4));
    var0.list("BoolContainer", 14652, var0x -> var0x.bool8("Value"));
    var0.list("VectorContainer", 14652, var0x -> RoleOtherPlayerNativeCodec.floats(var0x, "X", "Y", "Z"));
    var0.list("Int64Container", 14652, var0x -> encryptedInt(var0x, "Value", 8));
    var0.objects("KeyDataContainer", "Apple::Logic::KeyData", var0x -> {
      var0x.u32("HashKey");
      var0x.string("StatusType");
      var0x.i32("Index");
    });
    validateIndexes(var0);
  }

  private static void encryptedFloat(NativeWireCodec.Wire var0, String var1) {
    int var2 = var0.position();
    float var3;
    if (var0.reading) {
      var3 = Float.intBitsToFloat(~((int)var0.raw(4, 0L)));
      var0.values.put(var1, var3);
    } else {
      Object var4 = var0.input(var1);
      if (!(var4 instanceof Number)) {
        throw var0.error("Expected business float");
      }

      var3 = ((Number)var4).floatValue();
      var0.raw(4, Integer.toUnsignedLong(~Float.floatToRawIntBits(var3)));
    }

    if (!Float.isFinite(var3)) {
      throw var0.error("Nonfinite decoded status value");
    } else {
      var0.field(var1, "bitwise-not-f32", var2, var3);
    }
  }

  private static void encryptedInt(NativeWireCodec.Wire var0, String var1, int var2) {
    int var3 = var0.position();
    long var4;
    if (var0.reading) {
      long var6 = var0.raw(var2, 0L);
      var4 = var2 == 4 ? (long)(~((int)var6)) : ~var6;
      var0.values.put(var1, var4);
    } else {
      Object var8 = var0.input(var1);
      if (!(var8 instanceof Byte) && !(var8 instanceof Short) && !(var8 instanceof Integer) && !(var8 instanceof Long)) {
        throw var0.error("Expected business integer");
      }

      var4 = ((Number)var8).longValue();
      if (var2 == 4 && (var4 < -2147483648L || var4 > 2147483647L)) {
        throw var0.error("Status integer overflow");
      }

      var0.raw(var2, ~var4);
    }

    var0.field(var1, "bitwise-not-i" + var2 * 8, var3, var4);
  }

  private static void validateIndexes(NativeWireCodec.Wire var0) {
    List var1 = (List)var0.values.get("KeyDataContainer");
    long var2 = -1L;

    for (Map var5 : (java.lang.Iterable<Map>)(java.lang.Iterable<?>)(var1)) {
      Map var6 = (Map)var5.get("Value");
      long var7 = ((Number)var6.get("HashKey")).longValue();
      if (var7 <= var2) {
        throw var0.error("Status keys must be unique and in unsigned-key order");
      }

      var2 = var7;
      String var9 = (String)var6.get("StatusType");
      EncryptedStatusNativeCodec.Kind var10 = Arrays.<EncryptedStatusNativeCodec.Kind>stream(EncryptedStatusNativeCodec.Kind.values())
        .filter(var1x -> var1x.wireName.equals(var9))
        .findFirst()
        .orElseThrow(() -> var0.error("Unsupported status type " + var9));
      long var11 = ((Number)var6.get("Index")).longValue();
      int var13 = ((List)var0.values.get(var10.container)).size();
      if (var11 < 0L || var11 >= (long)var13) {
        throw var0.error("Status index out of range for " + var9);
      }
    }
  }

  public static Map<String, Object> business(Collection<EncryptedStatusNativeCodec.StatusValue> var0) {
    Objects.requireNonNull(var0);
    TreeMap var1 = new TreeMap<>(Integer::compareUnsigned);

    for (EncryptedStatusNativeCodec.StatusValue var3 : var0) {
      if (var1.put(var3.hash, var3) != null) {
        throw new IllegalArgumentException("Duplicate status hash");
      }
    }

    LinkedHashMap var11 = new LinkedHashMap();
    EnumMap var12 = new EnumMap<>(EncryptedStatusNativeCodec.Kind.class);

    for (EncryptedStatusNativeCodec.Kind var7 : EncryptedStatusNativeCodec.Kind.values()) {
      ArrayList var8 = new ArrayList();
      var12.put(var7, var8);
      var11.put(var7.container, var8);
    }

    ArrayList var13 = new ArrayList();
    var11.put("KeyDataContainer", var13);

    for (EncryptedStatusNativeCodec.StatusValue var15 : (java.lang.Iterable<EncryptedStatusNativeCodec.StatusValue>)(java.lang.Iterable<?>)(var1.values())) {
      List var16 = (List)var12.get(var15.kind);
      int var17 = var16.size();
      Object var9 = var15.value;
      if (var15.kind == EncryptedStatusNativeCodec.Kind.VECTOR) {
        if (!(var9 instanceof EncryptedStatusNativeCodec.Vec3 var10)) {
          throw new IllegalArgumentException("Expected Vec3 status");
        }

        var16.add(Map.of("X", var10.x, "Y", var10.y, "Z", var10.z));
      } else {
        if (var15.kind == EncryptedStatusNativeCodec.Kind.BOOL) {
          if (!(var9 instanceof Boolean)) {
            throw new IllegalArgumentException("Expected boolean status");
          }

          var9 = (Boolean)var9 ? 1L : 0L;
        }

        var16.add(Map.of("Value", var9));
      }

      var13.add(Map.of("Value", Map.of("HashKey", Integer.toUnsignedLong(var15.hash), "StatusType", var15.kind.wireName, "Index", (long)var17)));
    }

    return Map.of("Status", var11);
  }

  public static enum Kind {
    STRING("String", "StringContainer"),
    INT("Int", "IntContainer"),
    BOOL("Bool", "BoolContainer"),
    FLOAT("Float", "FloatContainer"),
    VECTOR("Vector", "VectorContainer"),
    INT64("Int64", "Int64Container");

    final String wireName;
    final String container;

    private Kind(String nullxx, String nullxxx) {
      this.wireName = nullxx;
      this.container = nullxxx;
    }
  }

  public static record Parsed(Map<String, Object> values, List<NativeWireCodec.Field> fields, int end) {
    public Parsed(Map<String, Object> values, List<NativeWireCodec.Field> fields, int end) {
      values = Collections.unmodifiableMap(new LinkedHashMap(values));
      fields = List.copyOf(fields);
      this.values = values;
      this.fields = fields;
      this.end = end;
    }
  }

  public static record StatusValue(int hash, EncryptedStatusNativeCodec.Kind kind, Object value) {
    public StatusValue(int hash, EncryptedStatusNativeCodec.Kind kind, Object value) {
      Objects.requireNonNull(kind);
      Objects.requireNonNull(value);
      this.hash = hash;
      this.kind = kind;
      this.value = value;
    }

    public static EncryptedStatusNativeCodec.StatusValue named(String var0, EncryptedStatusNativeCodec.Kind var1, Object var2) {
      return new EncryptedStatusNativeCodec.StatusValue(StatusBundleCodec.statusKey(var0), var1, var2);
    }
  }

  public static record Vec3(float x, float y, float z) {
    public Vec3(float x, float y, float z) {
      if (Float.isFinite(x) && Float.isFinite(y) && Float.isFinite(z)) {
        this.x = x;
        this.y = y;
        this.z = z;
      } else {
        throw new IllegalArgumentException("Invalid vector");
      }
    }
  }
}

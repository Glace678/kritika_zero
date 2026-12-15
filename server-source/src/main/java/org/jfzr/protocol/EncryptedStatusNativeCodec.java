/*
 * 【模块职责】编码和解析演员状态内的加密包装结构。
 * 【上游入口与下游输出】RoleScenePlayerNativeCodec 复用 schema，P12ConditionalS2cCodec 读写对应下行状态。
 * 【线程模型与不变量】每包独立，包装类型和字段边界须保持；不把包装当作会话加密。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改后跑 P12DeepeningRegression 与 zenith_native_journey.py 的场景身份。
 */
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
  private EncryptedStatusNativeCodec() {}

  public static EncryptedStatusNativeCodec.Parsed decodePrefix(byte[] payload, int pos) {
    if (payload != null && pos >= 0 && pos <= payload.length) {
      NativeWireCodec.Wire wire = new NativeWireCodec.Wire(payload, null);
      wire.pos = pos;
      root(wire);
      return new EncryptedStatusNativeCodec.Parsed(wire.values, wire.fields, wire.pos);
    } else {
      throw new IllegalArgumentException("Invalid status offset");
    }
  }

  public static NativeWireCodec.Decoded decode(byte[] payload) {
    NativeWireCodec.Wire wire = new NativeWireCodec.Wire(payload, null);
    root(wire);
    wire.finish();
    return new NativeWireCodec.Decoded(0, wire.values, wire.fields);
  }

  public static byte[] encode(Map<String, Object> lookup) {
    NativeWireCodec.Wire wire = new NativeWireCodec.Wire(null, lookup);
    root(wire);
    wire.finish();
    return wire.out.toByteArray();
  }

  private static void root(NativeWireCodec.Wire wire) {
    wire.object(
        "Status",
        "Status",
        NativeWireCodec.hash("Apple::Logic::EncryptedStatusContainer"),
        EncryptedStatusNativeCodec::schema);
  }

  static void schema(NativeWireCodec.Wire wire) {
    wire.list(
        "StringContainer",
        14652,
        inputWire -> RoleOtherPlayerNativeCodec.narrow(inputWire, "Value"));
    wire.list("FloatContainer", 14652, localWire -> encryptedFloat(localWire, "Value"));
    wire.list("IntContainer", 14652, wire2 -> encryptedInt(wire2, "Value", 4));
    wire.list("BoolContainer", 14652, wire3 -> wire3.bool8("Value"));
    wire.list(
        "VectorContainer", 14652, wire4 -> RoleOtherPlayerNativeCodec.floats(wire4, "X", "Y", "Z"));
    wire.list("Int64Container", 14652, wire5 -> encryptedInt(wire5, "Value", 8));
    wire.objects(
        "KeyDataContainer",
        "Apple::Logic::KeyData",
        wire6 -> {
          wire6.u32("HashKey");
          wire6.string("StatusType");
          wire6.i32("Index");
        });
    validateIndexes(wire);
  }

  private static void encryptedFloat(NativeWireCodec.Wire wire, String encryptedFloatKey) {
    int position = wire.position();
    float amount;
    if (wire.reading) {
      amount = Float.intBitsToFloat(~((int) wire.raw(4, 0L)));
      wire.values.put(encryptedFloatKey, amount);
    } else {
      Object input = wire.input(encryptedFloatKey);
      if (!(input instanceof Number)) {
        throw wire.error("Expected business float");
      }

      amount = ((Number) input).floatValue();
      wire.raw(4, Integer.toUnsignedLong(~Float.floatToRawIntBits(amount)));
    }

    if (!Float.isFinite(amount)) {
      throw wire.error("Nonfinite decoded status value");
    } else {
      wire.field(encryptedFloatKey, "bitwise-not-f32", position, amount);
    }
  }

  private static void encryptedInt(
      NativeWireCodec.Wire wire, String encryptedIntKey, int encryptedIntIndex) {
    int position = wire.position();
    long identifier;
    if (wire.reading) {
      long raw = wire.raw(encryptedIntIndex, 0L);
      identifier = encryptedIntIndex == 4 ? (long) (~((int) raw)) : ~raw;
      wire.values.put(encryptedIntKey, identifier);
    } else {
      Object input = wire.input(encryptedIntKey);
      if (!(input instanceof Byte)
          && !(input instanceof Short)
          && !(input instanceof Integer)
          && !(input instanceof Long)) {
        throw wire.error("Expected business integer");
      }

      identifier = ((Number) input).longValue();
      if (encryptedIntIndex == 4 && (identifier < -2147483648L || identifier > 2147483647L)) {
        throw wire.error("Status integer overflow");
      }

      wire.raw(encryptedIntIndex, ~identifier);
    }

    wire.field(encryptedIntKey, "bitwise-not-i" + encryptedIntIndex * 8, position, identifier);
  }

  private static void validateIndexes(NativeWireCodec.Wire wire) {
    List entries = (List) wire.values.get("KeyDataContainer");
    long identifier = -1L;

    for (Map lookup : (java.lang.Iterable<Map>) (java.lang.Iterable<?>) (entries)) {
      Map currentLookup = (Map) lookup.get("Value");
      long hashKey = ((Number) currentLookup.get("HashKey")).longValue();
      if (hashKey <= identifier) {
        throw wire.error("Status keys must be unique and in unsigned-key order");
      }

      identifier = hashKey;
      String statusType = (String) currentLookup.get("StatusType");
      EncryptedStatusNativeCodec.Kind currentKind =
          Arrays.<EncryptedStatusNativeCodec.Kind>stream(EncryptedStatusNativeCodec.Kind.values())
              .filter(inputKind -> inputKind.wireName.equals(statusType))
              .findFirst()
              .orElseThrow(() -> wire.error("Unsupported status type " + statusType));
      long currentIndex = ((Number) currentLookup.get("Index")).longValue();
      int number = ((List) wire.values.get(currentKind.container)).size();
      if (currentIndex < 0L || currentIndex >= (long) number) {
        throw wire.error("Status index out of range for " + statusType);
      }
    }
  }

  public static Map<String, Object> business(
      Collection<EncryptedStatusNativeCodec.StatusValue> inputValues) {
    Objects.requireNonNull(inputValues);
    TreeMap sortedLookup = new TreeMap<>(Integer::compareUnsigned);

    for (EncryptedStatusNativeCodec.StatusValue statusValue : inputValues) {
      if (sortedLookup.put(statusValue.hash, statusValue) != null) {
        throw new IllegalArgumentException("Duplicate status hash");
      }
    }

    LinkedHashMap orderedLookup = new LinkedHashMap();
    EnumMap enumMap = new EnumMap<>(EncryptedStatusNativeCodec.Kind.class);

    for (EncryptedStatusNativeCodec.Kind currentKind : EncryptedStatusNativeCodec.Kind.values()) {
      ArrayList entries = new ArrayList();
      enumMap.put(currentKind, entries);
      orderedLookup.put(currentKind.container, entries);
    }

    ArrayList currentEntries = new ArrayList();
    orderedLookup.put("KeyDataContainer", currentEntries);

    for (EncryptedStatusNativeCodec.StatusValue currentStatusValue :
        (java.lang.Iterable<EncryptedStatusNativeCodec.StatusValue>)
            (java.lang.Iterable<?>) (sortedLookup.values())) {
      List localEntries = (List) enumMap.get(currentStatusValue.kind);
      int number = localEntries.size();
      Object currentValue = currentStatusValue.value;
      if (currentStatusValue.kind == EncryptedStatusNativeCodec.Kind.VECTOR) {
        if (!(currentValue instanceof EncryptedStatusNativeCodec.Vec3 vec3)) {
          throw new IllegalArgumentException("Expected Vec3 status");
        }

        localEntries.add(Map.of("X", vec3.x, "Y", vec3.y, "Z", vec3.z));
      } else {
        if (currentStatusValue.kind == EncryptedStatusNativeCodec.Kind.BOOL) {
          if (!(currentValue instanceof Boolean)) {
            throw new IllegalArgumentException("Expected boolean status");
          }

          currentValue = (Boolean) currentValue ? 1L : 0L;
        }

        localEntries.add(Map.of("Value", currentValue));
      }

      currentEntries.add(
          Map.of(
              "Value",
              Map.of(
                  "HashKey",
                  Integer.toUnsignedLong(currentStatusValue.hash),
                  "StatusType",
                  currentStatusValue.kind.wireName,
                  "Index",
                  (long) number)));
    }

    return Map.of("Status", orderedLookup);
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

  public static record Parsed(
      Map<String, Object> values, List<NativeWireCodec.Field> fields, int end) {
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

    public static EncryptedStatusNativeCodec.StatusValue named(
        String namedKey, EncryptedStatusNativeCodec.Kind inputKind, Object inputValue) {
      return new EncryptedStatusNativeCodec.StatusValue(
          StatusBundleCodec.statusKey(namedKey), inputKind, inputValue);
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

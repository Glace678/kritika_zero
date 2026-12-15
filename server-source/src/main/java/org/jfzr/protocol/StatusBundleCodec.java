/*
 * 【模块职责】编解码玩家属性状态束及其原始数值。
 * 【上游入口与下游输出】GameHandler 和 ActorEquipmentStatusSync 使用 0x221A；容器类型为 52878。
 * 【线程模型与不变量】只处理快照和字段标签，不自行计算 Buff、技能消耗或伤害。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改数值表示后跑 ZenithCastBoundaryRegression 与 ToughnessRegression。
 */
package org.jfzr.protocol;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.Map.Entry;

public final class StatusBundleCodec {
  public static final int OPCODE = 8730;
  public static final int STATUS_BUNDLE_FIELD = 18230;
  private static final int ASSOCIATIVE_ARRAY = 52878;

  private StatusBundleCodec() {}

  public static int statusKey(String statusKeyKey) {
    if (statusKeyKey != null && !statusKeyKey.isBlank() && statusKeyKey.indexOf(0) < 0) {
      int number = 0;

      for (int index = 0; index < statusKeyKey.length(); index++) {
        number = number * 65599 + Character.toLowerCase(statusKeyKey.charAt(index));
      }

      return number;
    } else {
      throw new IllegalArgumentException("Missing or invalid status name");
    }
  }

  public static byte[] build(int buildIndex, Map<String, ? extends Number> inputBody) {
    if (inputBody == null) {
      throw new IllegalArgumentException("Missing status values");
    } else {
      TreeMap sortedLookup = new TreeMap<>(Integer::compareUnsigned);

      for (Entry currentEntry : inputBody.entrySet()) {
        int currentStatusKey = statusKey((String) currentEntry.getKey());
        Number number = (Number) currentEntry.getValue();
        if (number == null || !Double.isFinite(number.doubleValue())) {
          throw new IllegalArgumentException(
              "Invalid status value: " + (String) currentEntry.getKey());
        }

        if (sortedLookup.putIfAbsent(currentStatusKey, number.doubleValue()) != null) {
          throw new IllegalArgumentException(
              "Duplicate canonical status key: " + (String) currentEntry.getKey());
        }
      }

      return encode(new StatusBundleCodec.Bundle(buildIndex, sortedLookup));
    }
  }

  public static byte[] buildRaw(int rawIndex, Map<Integer, Double> inputBody) {
    Map lookup = immutableValues(inputBody);
    TreeMap sortedLookup = new TreeMap<>(Integer::compareUnsigned);
    sortedLookup.putAll(lookup);
    return encode(new StatusBundleCodec.Bundle(rawIndex, sortedLookup));
  }

  public static byte[] encode(StatusBundleCodec.Bundle inputBundle) {
    if (inputBundle == null) {
      throw new IllegalArgumentException("Missing status bundle");
    } else {
      ByteArrayOutputStream payloadStream =
          new ByteArrayOutputStream(12 + inputBundle.values.size() * 12);
      u32(payloadStream, inputBundle.serial);
      u16(payloadStream, 18230);
      u16(payloadStream, 52878);
      u32(payloadStream, inputBundle.values.size());
      inputBundle.values.forEach(
          (number, inputPosition) -> {
            u32(payloadStream, number);
            long doubleToRawLongBits = Double.doubleToRawLongBits(inputPosition);
            u32(payloadStream, (int) doubleToRawLongBits);
            u32(payloadStream, (int) (doubleToRawLongBits >>> 32));
          });
      return payloadStream.toByteArray();
    }
  }

  public static StatusBundleCodec.Bundle parse(byte[] payload) {
    StatusBundleCodec.Cursor cursor = new StatusBundleCodec.Cursor(payload, 0);
    int currentU32 = cursor.u32();
    StatusBundleCodec.LocatedBundle locatedBundle = parseContainer(payload, cursor.position);
    if (locatedBundle.fieldHash == 18230 && locatedBundle.end == payload.length) {
      return new StatusBundleCodec.Bundle(currentU32, locatedBundle.values);
    } else {
      throw new IllegalArgumentException("Unexpected status bundle field or trailing bytes");
    }
  }

  public static StatusBundleCodec.LocatedBundle parseContainer(byte[] payload, int inputBody) {
    StatusBundleCodec.Cursor cursor = new StatusBundleCodec.Cursor(payload, inputBody);
    int currentU16 = cursor.u16();
    if (cursor.u16() != 52878) {
      throw cursor.error("Expected associative_array");
    } else {
      int currentU32 = cursor.u32();
      if (currentU32 >= 0 && (long) currentU32 * 12L <= (long) (payload.length - cursor.position)) {
        LinkedHashMap orderedLookup = new LinkedHashMap();

        for (int index = 0; index < currentU32; index++) {
          int localU32 = cursor.u32();
          double longBitsToDouble = Double.longBitsToDouble(cursor.u64());
          if (!Double.isFinite(longBitsToDouble)
              || orderedLookup.putIfAbsent(localU32, longBitsToDouble) != null) {
            throw cursor.error("Invalid or duplicate status entry");
          }
        }

        return new StatusBundleCodec.LocatedBundle(
            inputBody, cursor.position, currentU16, orderedLookup);
      } else {
        throw cursor.error("Invalid status count");
      }
    }
  }

  public static List<StatusBundleCodec.LocatedBundle> findCreatePlayerBundles(byte[] payload) {
    return findContainers(payload, null);
  }

  public static List<StatusBundleCodec.LocatedBundle> findStatusMapCandidates(
      byte[] payload, Set<Integer> inputBody) {
    return inputBody != null && !inputBody.isEmpty()
        ? findContainers(payload, Set.copyOf(inputBody))
        : List.of();
  }

  private static List<StatusBundleCodec.LocatedBundle> findContainers(
      byte[] payload, Set<Integer> inputBody) {
    if (payload == null || payload.length < 8) {
      throw new IllegalArgumentException("Missing CreatePlayer body");
    }
    ArrayList entries = new ArrayList();

    for (int index = 8; index + 8 <= payload.length; index++) {
      if (unsigned16(payload, index + 2) == 52878
          && (inputBody != null || unsigned16(payload, index) == 18230)) {
        try {
          StatusBundleCodec.LocatedBundle locatedBundle = parseContainer(payload, index);
          if (inputBody == null
              || !locatedBundle.values.isEmpty()
                  && inputBody.containsAll(locatedBundle.values.keySet())) {
            entries.add(locatedBundle);
          }
        } catch (IllegalArgumentException illegalArgumentException) {
        }
      }
    }

    return List.copyOf(entries);
  }

  private static Map<Integer, Double> immutableValues(Map<Integer, Double> lookup) {
    if (lookup == null) {
      throw new IllegalArgumentException("Missing status values");
    } else {
      LinkedHashMap orderedLookup = new LinkedHashMap();
      lookup.forEach(
          (number, inputPosition) -> {
            if (number != null && inputPosition != null && Double.isFinite(inputPosition)) {
              orderedLookup.put(number, inputPosition);
            } else {
              throw new IllegalArgumentException("Invalid status key or value");
            }
          });
      return Collections.unmodifiableMap(orderedLookup);
    }
  }

  private static int unsigned16(byte[] payload, int inputBody) {
    return payload[inputBody] & 0xFF | (payload[inputBody + 1] & 0xFF) << 8;
  }

  private static void u16(ByteArrayOutputStream payloadStream, int inputBody) {
    payloadStream.write(inputBody & 0xFF);
    payloadStream.write(inputBody >>> 8 & 0xFF);
  }

  private static void u32(ByteArrayOutputStream payloadStream, int inputBody) {
    u16(payloadStream, inputBody);
    u16(payloadStream, inputBody >>> 16);
  }

  public static record Bundle(int serial, Map<Integer, Double> values) {
    public Bundle(int serial, Map<Integer, Double> values) {
      values = StatusBundleCodec.immutableValues(values);
      this.serial = serial;
      this.values = values;
    }
  }

  private static final class Cursor {
    private final byte[] body;
    private int position;

    Cursor(byte[] inputBody, int inputPosition) {
      if (inputBody != null && inputPosition >= 0 && inputPosition <= inputBody.length) {
        this.body = inputBody;
        this.position = inputPosition;
      } else {
        throw new IllegalArgumentException("Invalid status body or offset");
      }
    }

    IllegalArgumentException error(String errorKey) {
      return new IllegalArgumentException(errorKey + " at byte " + this.position);
    }

    int u16() {
      if (this.body.length - this.position < 2) {
        throw this.error("Truncated status bundle");
      } else {
        int currentUnsigned16 = StatusBundleCodec.unsigned16(this.body, this.position);
        this.position += 2;
        return currentUnsigned16;
      }
    }

    int u32() {
      return this.u16() | this.u16() << 16;
    }

    long u64() {
      return Integer.toUnsignedLong(this.u32()) | Integer.toUnsignedLong(this.u32()) << 32;
    }
  }

  public static record LocatedBundle(
      int offset, int end, int fieldHash, Map<Integer, Double> values) {
    public LocatedBundle(int offset, int end, int fieldHash, Map<Integer, Double> values) {
      values = StatusBundleCodec.immutableValues(values);
      this.offset = offset;
      this.end = end;
      this.fieldHash = fieldHash;
      this.values = values;
    }
  }
}

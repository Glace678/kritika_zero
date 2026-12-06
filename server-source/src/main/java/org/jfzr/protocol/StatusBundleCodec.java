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

  private StatusBundleCodec() {
  }

  public static int statusKey(String var0) {
    if (var0 != null && !var0.isBlank() && var0.indexOf(0) < 0) {
      int var1 = 0;

      for (int var2 = 0; var2 < var0.length(); var2++) {
        var1 = var1 * 65599 + Character.toLowerCase(var0.charAt(var2));
      }

      return var1;
    } else {
      throw new IllegalArgumentException("Missing or invalid status name");
    }
  }

  public static byte[] build(int var0, Map<String, ? extends Number> var1) {
    if (var1 == null) {
      throw new IllegalArgumentException("Missing status values");
    } else {
      TreeMap var2 = new TreeMap<>(Integer::compareUnsigned);

      for (Entry var4 : var1.entrySet()) {
        int var5 = statusKey((String)var4.getKey());
        Number var6 = (Number)var4.getValue();
        if (var6 == null || !Double.isFinite(var6.doubleValue())) {
          throw new IllegalArgumentException("Invalid status value: " + (String)var4.getKey());
        }

        if (var2.putIfAbsent(var5, var6.doubleValue()) != null) {
          throw new IllegalArgumentException("Duplicate canonical status key: " + (String)var4.getKey());
        }
      }

      return encode(new StatusBundleCodec.Bundle(var0, var2));
    }
  }

  public static byte[] buildRaw(int var0, Map<Integer, Double> var1) {
    Map var2 = immutableValues(var1);
    TreeMap var3 = new TreeMap<>(Integer::compareUnsigned);
    var3.putAll(var2);
    return encode(new StatusBundleCodec.Bundle(var0, var3));
  }

  public static byte[] encode(StatusBundleCodec.Bundle var0) {
    if (var0 == null) {
      throw new IllegalArgumentException("Missing status bundle");
    } else {
      ByteArrayOutputStream var1 = new ByteArrayOutputStream(12 + var0.values.size() * 12);
      u32(var1, var0.serial);
      u16(var1, 18230);
      u16(var1, 52878);
      u32(var1, var0.values.size());
      var0.values.forEach((var1x, var2) -> {
        u32(var1, var1x);
        long var3 = Double.doubleToRawLongBits(var2);
        u32(var1, (int)var3);
        u32(var1, (int)(var3 >>> 32));
      });
      return var1.toByteArray();
    }
  }

  public static StatusBundleCodec.Bundle parse(byte[] var0) {
    StatusBundleCodec.Cursor var1 = new StatusBundleCodec.Cursor(var0, 0);
    int var2 = var1.u32();
    StatusBundleCodec.LocatedBundle var3 = parseContainer(var0, var1.position);
    if (var3.fieldHash == 18230 && var3.end == var0.length) {
      return new StatusBundleCodec.Bundle(var2, var3.values);
    } else {
      throw new IllegalArgumentException("Unexpected status bundle field or trailing bytes");
    }
  }

  public static StatusBundleCodec.LocatedBundle parseContainer(byte[] var0, int var1) {
    StatusBundleCodec.Cursor var2 = new StatusBundleCodec.Cursor(var0, var1);
    int var3 = var2.u16();
    if (var2.u16() != 52878) {
      throw var2.error("Expected associative_array");
    } else {
      int var4 = var2.u32();
      if (var4 >= 0 && (long)var4 * 12L <= (long)(var0.length - var2.position)) {
        LinkedHashMap var5 = new LinkedHashMap();

        for (int var6 = 0; var6 < var4; var6++) {
          int var7 = var2.u32();
          double var8 = Double.longBitsToDouble(var2.u64());
          if (!Double.isFinite(var8) || var5.putIfAbsent(var7, var8) != null) {
            throw var2.error("Invalid or duplicate status entry");
          }
        }

        return new StatusBundleCodec.LocatedBundle(var1, var2.position, var3, var5);
      } else {
        throw var2.error("Invalid status count");
      }
    }
  }

  public static List<StatusBundleCodec.LocatedBundle> findCreatePlayerBundles(byte[] var0) {
    return findContainers(var0, null);
  }

  public static List<StatusBundleCodec.LocatedBundle> findStatusMapCandidates(byte[] var0, Set<Integer> var1) {
    return var1 != null && !var1.isEmpty() ? findContainers(var0, Set.copyOf(var1)) : List.of();
  }

  private static List<StatusBundleCodec.LocatedBundle> findContainers(byte[] var0, Set<Integer> var1) {
    if (var0 != null && var0.length >= 8) {
      ArrayList var2 = new ArrayList();

      for (int var3 = 8; var3 + 8 <= var0.length; var3++) {
        if (unsigned16(var0, var3 + 2) == 52878 && (var1 != null || unsigned16(var0, var3) == 18230)) {
          try {
            StatusBundleCodec.LocatedBundle var4 = parseContainer(var0, var3);
            if (var1 == null || !var4.values.isEmpty() && var1.containsAll(var4.values.keySet())) {
              var2.add(var4);
            }
          } catch (IllegalArgumentException var5) {
          }
        }
      }

      return List.copyOf(var2);
    } else {
      throw new IllegalArgumentException("Missing CreatePlayer body");
    }
  }

  private static Map<Integer, Double> immutableValues(Map<Integer, Double> var0) {
    if (var0 == null) {
      throw new IllegalArgumentException("Missing status values");
    } else {
      LinkedHashMap var1 = new LinkedHashMap();
      var0.forEach((var1x, var2) -> {
        if (var1x != null && var2 != null && Double.isFinite(var2)) {
          var1.put(var1x, var2);
        } else {
          throw new IllegalArgumentException("Invalid status key or value");
        }
      });
      return Collections.unmodifiableMap(var1);
    }
  }

  private static int unsigned16(byte[] var0, int var1) {
    return var0[var1] & 0xFF | (var0[var1 + 1] & 0xFF) << 8;
  }

  private static void u16(ByteArrayOutputStream var0, int var1) {
    var0.write(var1 & 0xFF);
    var0.write(var1 >>> 8 & 0xFF);
  }

  private static void u32(ByteArrayOutputStream var0, int var1) {
    u16(var0, var1);
    u16(var0, var1 >>> 16);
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

    Cursor(byte[] var1, int var2) {
      if (var1 != null && var2 >= 0 && var2 <= var1.length) {
        this.body = var1;
        this.position = var2;
      } else {
        throw new IllegalArgumentException("Invalid status body or offset");
      }
    }

    IllegalArgumentException error(String var1) {
      return new IllegalArgumentException(var1 + " at byte " + this.position);
    }

    int u16() {
      if (this.body.length - this.position < 2) {
        throw this.error("Truncated status bundle");
      } else {
        int var1 = StatusBundleCodec.unsigned16(this.body, this.position);
        this.position += 2;
        return var1;
      }
    }

    int u32() {
      return this.u16() | this.u16() << 16;
    }

    long u64() {
      return Integer.toUnsignedLong(this.u32()) | Integer.toUnsignedLong(this.u32()) << 32;
    }
  }

  public static record LocatedBundle(int offset, int end, int fieldHash, Map<Integer, Double> values) {
    public LocatedBundle(int offset, int end, int fieldHash, Map<Integer, Double> values) {
      values = StatusBundleCodec.immutableValues(values);
      this.offset = offset;
      this.end = end;
      this.fieldHash = fieldHash;
      this.values = values;
    }
  }
}

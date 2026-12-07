package org.jfzr.protocol;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public final class NativeScalarCodec {
  private static final Map<Integer, NativeScalarCodec.Schema> SCHEMAS = load();

  private static final Map<Integer,java.util.Set<String>> FIELD_NAMES=SCHEMAS.values().stream().collect(java.util.stream.Collectors.toUnmodifiableMap(Schema::opcode, s->s.fields().stream().map(Field::name).collect(java.util.stream.Collectors.toUnmodifiableSet())));
  private NativeScalarCodec() {
  }

  public static Map<Integer, NativeScalarCodec.Schema> schemas() {
    return SCHEMAS;
  }

  public static boolean supports(int var0) {
    return SCHEMAS.containsKey(var0);
  }

  public static Packet encode(int var0, Map<String, ?> var1) {
    NativeScalarCodec.Schema var2 = schema(var0);
    Objects.requireNonNull(var1, "Missing protocol business values");
    if (!FIELD_NAMES.get(var0).equals(var1.keySet())) {
      throw new IllegalArgumentException("Protocol fields differ from native schema: " + var2.nativeClass());
    } else {
      PacketWriter var13 = new PacketWriter();

      for (NativeScalarCodec.Field var6 : var2.fields()) {
        Object var7 = var1.get(var6.name());
        if (var7 == null) {
          throw new IllegalArgumentException("Missing native field " + var6.name());
        }

        String var8 = var6.type();
        switch (var8) {
          case "wstring":
            if (var7 instanceof String var16 && var16.indexOf(0) < 0 && var16.length() <= 32766) {
              var13.bytes(RoleListBuilder.wstr(var16));
              break;
            }

            throw new IllegalArgumentException("Invalid native wstring");
          case "bool":
            if (!(var7 instanceof Boolean var15)) {
              throw new IllegalArgumentException("Native bool requires Boolean");
            }

            var13.u8(var15 ? 1 : 0);
            break;
          case "u8":
            var13.u8((int)integer(var7, 0L, 255L));
            break;
          case "i8":
            var13.u8((int)integer(var7, -128L, 127L));
            break;
          case "u16":
            var13.u16((int)integer(var7, 0L, 65535L));
            break;
          case "i16":
            var13.u16((int)integer(var7, -32768L, 32767L));
            break;
          case "u32":
            var13.u32(integer(var7, 0L, 4294967295L));
            break;
          case "i32":
            var13.u32(integer(var7, -2147483648L, 2147483647L));
            break;
          case "u64":
          case "i64":
            var13.u64(longBits(var7));
            break;
          case "f32":
            var13.f32(f32(var7));
            break;
          case "f64":
            var13.f64(f64(var7));
            break;
          case "vec2f":
          case "vec3f":
            if (var7 instanceof List var10 && var10.size() == (var6.type().equals("vec2f") ? 2 : 3)) {
              for (Object var12 : var10) {
                var13.f32(f32(var12));
              }
              break;
            }

            throw new IllegalArgumentException("Wrong native vector dimension");
          case "date_time":
            var13.fieldTag(var6.name()).u16(30425).u64(longBits(var7));
            break;
          default:
            throw new IllegalArgumentException("Unsupported native field type: " + var6.type());
        }
      }

      return new Packet(var0, var13.toByteArray());
    }
  }

  public static Map<String, Object> decode(Packet var0) {
    NativeScalarCodec.Schema var1 = schema(var0.opcode());
    PacketReader var2 = new PacketReader(var0.body());
    LinkedHashMap var3 = new LinkedHashMap();

    try {
      for (NativeScalarCodec.Field var5 : var1.fields()) {
        String var7 = var5.type();
        byte var8 = -1;
        switch (var7.hashCode()) {
          case -248858434:
            if (var7.equals("date_time")) {
              var8 = 14;
            }
            break;
          case 3311:
            if (var7.equals("i8")) {
              var8 = 3;
            }
            break;
          case 3683:
            if (var7.equals("u8")) {
              var8 = 2;
            }
            break;
          case 99653:
            if (var7.equals("f32")) {
              var8 = 10;
            }
            break;
          case 99748:
            if (var7.equals("f64")) {
              var8 = 11;
            }
            break;
          case 102478:
            if (var7.equals("i16")) {
              var8 = 5;
            }
            break;
          case 102536:
            if (var7.equals("i32")) {
              var8 = 7;
            }
            break;
          case 102631:
            if (var7.equals("i64")) {
              var8 = 9;
            }
            break;
          case 114010:
            if (var7.equals("u16")) {
              var8 = 4;
            }
            break;
          case 114068:
            if (var7.equals("u32")) {
              var8 = 6;
            }
            break;
          case 114163:
            if (var7.equals("u64")) {
              var8 = 8;
            }
            break;
          case 3029738:
            if (var7.equals("bool")) {
              var8 = 1;
            }
            break;
          case 112081160:
            if (var7.equals("vec2f")) {
              var8 = 12;
            }
            break;
          case 112081191:
            if (var7.equals("vec3f")) {
              var8 = 13;
            }
            break;
          case 1641737032:
            if (var7.equals("wstring")) {
              var8 = 0;
            }
        }

        Object var10000 = switch (var8) {
          case 0 -> string(var2);
          case 1 -> {
            int var12 = var2.u8();
            if (var12 > 1) {
              throw new IllegalArgumentException("Invalid native bool");
            }

            yield var12 == 1;
          }
          case 2 -> var2.u8();
          case 3 -> Integer.valueOf((byte)var2.u8());
          case 4 -> var2.u16();
          case 5 -> Integer.valueOf((short)var2.u16());
          case 6 -> var2.u32();
          case 7 -> (int)var2.u32();
          case 8, 9 -> var2.u64();
          case 10 -> f32(Float.intBitsToFloat((int)var2.u32()));
          case 11 -> f64(Double.longBitsToDouble(var2.u64()));
          case 12, 13 -> {
            ArrayList var9 = new ArrayList();

            for (int var10 = 0; var10 < (var5.type().equals("vec2f") ? 2 : 3); var10++) {
              var9.add(f32(Float.intBitsToFloat((int)var2.u32())));
            }

            yield List.copyOf(var9);
          }
          case 14 -> {
            if (var2.u16() != OpcodeHash.hash16(var5.name()) || var2.u16() != 30425) {
              throw new IllegalArgumentException("Unexpected native DateTime field");
            }

            yield var2.u64();
          }
          default -> throw new IllegalArgumentException("Unsupported native field type: " + var5.type());
        };

        Object var6 = var10000;
        if (var3.put(var5.name(), var6) != null) {
          throw new IllegalStateException("Duplicate native schema field");
        }
      }
    } catch (IndexOutOfBoundsException var11) {
      throw new IllegalArgumentException("Truncated native scalar message", var11);
    }

    if (var2.remaining() != 0) {
      throw new IllegalArgumentException("Unread native message suffix");
    } else {
      return Collections.unmodifiableMap(var3);
    }
  }

  private static NativeScalarCodec.Schema schema(int var0) {
    NativeScalarCodec.Schema var1 = SCHEMAS.get(var0);
    if (var1 == null) {
      throw new IllegalArgumentException("No independent schema for opcode " + Integer.toHexString(var0));
    } else {
      return var1;
    }
  }

  private static String string(PacketReader var0) {
    int var1 = var0.u16();
    if (var1 >= 1 && var1 <= 32767 && var1 * 2 <= var0.remaining()) {
      byte[] var2 = var0.bytes(var1 * 2);
      if (var2[var2.length - 1] == 0 && var2[var2.length - 2] == 0) {
        String var3 = new String(var2, 0, var2.length - 2, StandardCharsets.UTF_16LE);
        if (var3.indexOf(0) >= 0) {
          throw new IllegalArgumentException("Embedded string terminator");
        } else {
          return var3;
        }
      } else {
        throw new IllegalArgumentException("Unterminated native string");
      }
    } else {
      throw new IllegalArgumentException("Invalid native string size");
    }
  }

  private static long integer(Object var0, long var1, long var3) {
    long var5 = longBits(var0);
    if (var5 >= var1 && var5 <= var3) {
      return var5;
    } else {
      throw new IllegalArgumentException("Native integer outside field range");
    }
  }

  private static long longBits(Object var0) {
    if (!(var0 instanceof Byte) && !(var0 instanceof Short) && !(var0 instanceof Integer) && !(var0 instanceof Long)) {
      throw new IllegalArgumentException("Native integer requires integral Java value");
    } else {
      return ((Number)var0).longValue();
    }
  }

  private static float f32(Object var0) {
    if (var0 instanceof Number var1 && Float.isFinite(var1.floatValue())) {
      return var1.floatValue();
    }

    throw new IllegalArgumentException("Nonfinite native float");
  }

  private static double f64(Object var0) {
    if (var0 instanceof Number var1 && Double.isFinite(var1.doubleValue())) {
      return var1.doubleValue();
    }

    throw new IllegalArgumentException("Nonfinite native double");
  }

  private static Map<Integer, NativeScalarCodec.Schema> load() {
    LinkedHashMap<Integer, List<NativeScalarCodec.Field>> var0 = new LinkedHashMap<>();
    LinkedHashMap var1 = new LinkedHashMap();

    try (InputStream var2 = NativeScalarCodec.class.getResourceAsStream("/native_scalar_schema.tsv")) {
      if (var2 == null) {
        throw new IllegalStateException("Missing native scalar field definitions");
      }

      String var4;
      try (BufferedReader var3 = new BufferedReader(new InputStreamReader(var2, StandardCharsets.UTF_8))) {
        while ((var4 = var3.readLine()) != null) {
          if (!var4.isBlank() && !var4.startsWith("#")) {
            String[] var5 = var4.split("\t", -1);
            if (var5.length != 7) {
              throw new IllegalArgumentException("Bad native schema row");
            }

            int var6 = Integer.parseInt(var5[0]);
            int var7 = Integer.parseInt(var5[2]);
            List var8 = var0.computeIfAbsent(Integer.valueOf(var6), var0x -> new ArrayList());
            var1.putIfAbsent(Integer.valueOf(var6), var5);
            if (var7 >= 0) {
              if (var7 != var8.size()) {
                throw new IllegalArgumentException("Native fields out of order");
              }

              var8.add(new NativeScalarCodec.Field(var5[3], var5[4]));
            }
          }
        }
      }
    } catch (IOException var13) {
      throw new IllegalStateException("Read independent native schema failed", var13);
    }

    LinkedHashMap var14 = new LinkedHashMap();
    var0.forEach((var2x, var3x) -> {
      String[] var4x = (String[])var1.get(var2x);
      var14.put(var2x, new NativeScalarCodec.Schema(var2x, var4x[1], (List<NativeScalarCodec.Field>)var3x, var4x[5], var4x[6]));
    });
    return Collections.unmodifiableMap(var14);
  }

  public static record Field(String name, String type) {
  }

  public static record Schema(int opcode, String nativeClass, List<NativeScalarCodec.Field> fields, String writer, String reader) {
    public Schema(int opcode, String nativeClass, List<NativeScalarCodec.Field> fields, String writer, String reader) {
      fields = List.copyOf(fields);
      this.opcode = opcode;
      this.nativeClass = nativeClass;
      this.fields = fields;
      this.writer = writer;
      this.reader = reader;
    }
  }
}

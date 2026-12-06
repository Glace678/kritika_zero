package org.jfzr.protocol;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

public final class NativeWireCodec {
  private NativeWireCodec() {
  }

  static int hash(String var0) {
    long var1 = 0L;

    for (int var3 = 0; var3 < var0.length(); var3++) {
      var1 = ((long)(var0.charAt(var3) % 31) + var1 * 31L) % 64000000L;
    }

    return (int)var1 & 65535;
  }

  public static record Decoded(int opcode, Map<String, Object> values, List<NativeWireCodec.Field> fields) {
    public Decoded(int opcode, Map<String, Object> values, List<NativeWireCodec.Field> fields) {
      values = Collections.unmodifiableMap(new LinkedHashMap(values));
      fields = List.copyOf(fields);
      this.opcode = opcode;
      this.values = values;
      this.fields = fields;
    }
  }

  public static record Field(String name, String type, int offset, int bytes, Object value) {
  }

  @FunctionalInterface
  interface Structure {
    void apply(NativeWireCodec.Wire var1);
  }

  static final class Wire {
    final byte[] body;
    final ByteArrayOutputStream out;
    final boolean reading;
    final Map<String, Object> values;
    final Set<String> used = new HashSet<>();
    final List<NativeWireCodec.Field> fields;
    final String path;
    final NativeWireCodec.Wire root;
    int pos;
    int index;

    Wire(byte[] var1, Map<String, Object> var2) {
      this.reading = var1 != null;
      this.body = var1;
      this.out = this.reading ? null : new ByteArrayOutputStream();
      this.values = (Map<String, Object>)(this.reading ? new LinkedHashMap<>() : Objects.requireNonNull(var2));
      this.fields = new ArrayList<>();
      this.path = "";
      this.root = this;
    }

    Wire(NativeWireCodec.Wire var1, String var2, Map<String, Object> var3, int var4) {
      this.reading = var1.reading;
      this.body = var1.body;
      this.out = var1.out;
      this.values = var3;
      this.fields = var1.fields;
      this.path = var1.path.isEmpty() ? var2 : var1.path + "." + var2;
      this.root = var1.root;
      this.index = var4;
    }

    int position() {
      return this.reading ? this.root.pos : this.out.size();
    }

    IllegalArgumentException error(String var1) {
      return new IllegalArgumentException(var1 + " at " + this.path + " byte " + this.position());
    }

    void need(int var1) {
      if (var1 < 0 || var1 > this.body.length - this.root.pos) {
        throw this.error("Truncated quest packet");
      }
    }

    long raw(int var1, long var2) {
      if (this.reading) {
        this.need(var1);
        var2 = 0L;

        for (int var4 = 0; var4 < var1; var4++) {
          var2 |= (long)(this.body[this.root.pos++] & 255) << 8 * var4;
        }
      } else {
        for (int var5 = 0; var5 < var1; var5++) {
          this.out.write((int)(var2 >>> 8 * var5));
        }
      }

      return var2;
    }

    String full(String var1) {
      return this.path.isEmpty() ? var1 : this.path + "." + var1;
    }

    void field(String var1, String var2, int var3, Object var4) {
      this.fields.add(new NativeWireCodec.Field(this.full(var1), var2, var3, this.position() - var3, var4));
    }

    Object input(String var1) {
      this.used.add(var1);
      if (!this.values.containsKey(var1)) {
        throw this.error("Missing field " + var1);
      } else {
        return this.values.get(var1);
      }
    }

    long integer(String var1, int var2, boolean var3) {
      int var4 = this.position();
      long var5 = 0L;
      if (!this.reading) {
        Object var7 = this.input(var1);
        if (!(var7 instanceof Byte) && !(var7 instanceof Short) && !(var7 instanceof Integer) && !(var7 instanceof Long)) {
          throw this.error("Expected integral number " + var1);
        }

        Number var8 = (Number)var7;
        var5 = var8.longValue();
        if (var2 < 8) {
          long var9 = var3 ? -(1L << var2 * 8 - 1) : 0L;
          long var11 = var3 ? (1L << var2 * 8 - 1) - 1L : (1L << var2 * 8) - 1L;
          if (var5 < var9 || var5 > var11) {
            throw this.error("Out of range " + var1);
          }
        }
      }

      var5 = this.raw(var2, var5);
      if (var3 && var2 < 8) {
        var5 = var5 << 64 - var2 * 8 >> 64 - var2 * 8;
      }

      if (this.reading) {
        this.values.put(var1, var5);
      }

      this.field(var1, (var3 ? "i" : "u") + var2 * 8, var4, var2 == 8 && !var3 ? Long.toUnsignedString(var5) : var5);
      return var5;
    }

    long u32(String var1) {
      return this.integer(var1, 4, false);
    }

    long i32(String var1) {
      return this.integer(var1, 4, true);
    }

    long u16(String var1) {
      return this.integer(var1, 2, false);
    }

    long i16(String var1) {
      return this.integer(var1, 2, true);
    }

    long u64(String var1) {
      return this.integer(var1, 8, false);
    }

    long i64(String var1) {
      return this.integer(var1, 8, true);
    }

    long bool8(String var1) {
      long var2 = this.integer(var1, 1, false);
      NativeWireCodec.Field var4 = this.fields.remove(this.fields.size() - 1);
      this.fields.add(new NativeWireCodec.Field(var4.name(), "bool8", var4.offset(), var4.bytes(), var4.value()));
      return var2;
    }

    void constant(String var1, int var2, long var3) {
      int var5 = this.position();
      long var6 = this.raw(var2, var3);
      if (var6 != var3) {
        throw this.error("Unexpected constant " + var1);
      } else {
        this.field(var1, "u" + var2 * 8, var5, var6);
      }
    }

    float f32(String var1) {
      int var2 = this.position();
      float var3;
      if (this.reading) {
        var3 = Float.intBitsToFloat((int)this.raw(4, 0L));
      } else {
        Object var4 = this.input(var1);
        if (!(var4 instanceof Number)) {
          throw this.error("Expected float " + var1);
        }

        var3 = ((Number)var4).floatValue();
        this.raw(4, (long)Float.floatToRawIntBits(var3));
      }

      if (!Float.isFinite(var3)) {
        throw this.error("Nonfinite float");
      } else {
        if (this.reading) {
          this.values.put(var1, var3);
        }

        this.field(var1, "f32", var2, var3);
        return var3;
      }
    }

    double f64(String var1) {
      int var2 = this.position();
      double var3;
      if (this.reading) {
        var3 = Double.longBitsToDouble(this.raw(8, 0L));
      } else {
        Object var5 = this.input(var1);
        if (!(var5 instanceof Number)) {
          throw this.error("Expected double " + var1);
        }

        var3 = ((Number)var5).doubleValue();
        this.raw(8, Double.doubleToRawLongBits(var3));
      }

      if (!Double.isFinite(var3)) {
        throw this.error("Nonfinite double");
      } else {
        if (this.reading) {
          this.values.put(var1, var3);
        }

        this.field(var1, "f64", var2, var3);
        return var3;
      }
    }

    void string(String var1) {
    String var3;
      int var2 = this.position();
      if (this.reading) {
        int var4 = (int)this.raw(2, 0L);
        if (var4 == 0) {
          throw this.error("Missing wire string NUL");
        }

        this.need(var4 * 2);
        int var5 = this.root.pos + var4 * 2;
        if (this.body[var5 - 2] != 0 || this.body[var5 - 1] != 0) {
          throw this.error("Unterminated wire string");
        }

        var3 = new String(this.body, this.root.pos, (var4 - 1) * 2, StandardCharsets.UTF_16LE);
        this.root.pos = var5;
        if (var3.indexOf(0) >= 0) {
          throw this.error("Embedded string NUL");
        }

        this.values.put(var1, var3);
      } else {
        if (!(this.input(var1) instanceof String)) {
          throw this.error("Expected wire string " + var1);
        }
        var3 = (String)this.input(var1);

        if (var3.length() > 65534 || var3.indexOf(0) >= 0) {
          throw this.error("Invalid wire string");
        }

        this.raw(2, (long)(var3.length() + 1));
        this.out.writeBytes(var3.getBytes(StandardCharsets.UTF_16LE));
        this.raw(2, 0L);
      }

      this.field(var1, "wstring", var2, var3);
    }

    void header(String var1, String var2, int var3) {
      int var4 = this.position();
      long var5 = this.raw(2, (long)NativeWireCodec.hash(var2));
      if (var5 != (long)NativeWireCodec.hash(var2)) {
        throw this.error("Wrong field tag " + var2);
      } else {
        this.field(var1 + ".$fieldTag", "u16", var4, var5);
        var4 = this.position();
        long var7 = this.raw(2, (long)var3);
        if (var7 != (long)var3) {
          throw this.error("Wrong type tag " + var2);
        } else {
          this.field(var1 + ".$typeTag", "u16", var4, var7);
        }
      }
    }

    void date(String var1) {
      this.header(var1, var1, 30425);
      this.i64(var1);
    }

    void object(String var1, String var2, int var3, NativeWireCodec.Structure var4) {
      this.header(var1, var2, var3);
      this.node(var1, var4);
    }

    void node(String var1, NativeWireCodec.Structure var2) {
      Object var3;
      if (this.reading) {
        var3 = new LinkedHashMap();
        this.values.put(var1, var3);
      } else {
        Object var4 = this.input(var1);
        if (!(var4 instanceof Map)) {
          throw this.error("Expected object " + var1);
        }

        var3 = (Map)var4;
      }

      NativeWireCodec.Wire var5 = new NativeWireCodec.Wire(this, var1, (Map<String, Object>)var3, this.index);
      var2.apply(var5);
      var5.checkUsed();
    }

    void list(String var1, int var2, NativeWireCodec.Structure var3) {
      this.list(var1, var1, var2, var3);
    }

    void list(String var1, String var2, int var3, NativeWireCodec.Structure var4) {
      this.header(var1, var2, var3);
      int var7 = this.position();
      int var5;
      List var6;
      if (this.reading) {
        long var8 = this.raw(4, 0L);
        if (var8 > 65535L || var8 > (long)(this.body.length - this.root.pos)) {
          throw this.error("Invalid container size");
        }

        var5 = (int)var8;
        var6 = new ArrayList();
        this.values.put(var1, var6);
      } else {
        Object var11 = this.input(var1);
        if (!(var11 instanceof List)) {
          throw this.error("Expected list " + var1);
        }

        var6 = (List)var11;
        var5 = var6.size();
        if (var5 > 65535) {
          throw this.error("Oversized list");
        }

        this.raw(4, (long)var5);
      }

      this.field(var1 + ".size", "u32", var7, var5);

      for (int var12 = 0; var12 < var5; var12++) {
        Object var9;
        if (this.reading) {
          var9 = new LinkedHashMap();
          var6.add(var9);
        } else {
          var9 = (Map)var6.get(var12);
        }

        NativeWireCodec.Wire var10 = new NativeWireCodec.Wire(this, var1 + "[" + var12 + "]", (Map<String, Object>)var9, var12);
        var4.apply(var10);
        var10.checkUsed();
      }
    }

    void strings(String var1) {
      this.list(var1, 14652, var0 -> var0.string("Value"));
    }

    void objects(String var1, String var2, NativeWireCodec.Structure var3) {
      this.list(var1, 14652, var2x -> var2x.object("Value", "item_" + var2x.index, NativeWireCodec.hash(var2), var3));
    }

    void checkUsed() {
      if (!this.reading && !this.used.equals(this.values.keySet())) {
        throw this.error("Unexpected fields " + this.values.keySet());
      }
    }

    void finish() {
      this.checkUsed();
      if (this.reading && this.root.pos != this.body.length) {
        throw this.error("Unread quest bytes");
      }
    }
  }
}

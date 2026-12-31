/* 【模块职责】按逐 opcode 标量模式编码和校验固定布局包体。
 * 【上游入口与下游输出】读取 native_scalar_schema.tsv；StageBusinessFrames 使用已登记字段构造切扇区等回执。
 * 【线程模型与不变量】每包独立读取；字段类型与字节宽度来自模式，不从值大小猜测。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改字段后跑 zenith_native_journey.py 检查场景切换和回执兼容。
 */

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

  private static final Map<Integer, java.util.Set<String>> FIELD_NAMES =
      SCHEMAS.values().stream()
          .collect(
              java.util.stream.Collectors.toUnmodifiableMap(
                  Schema::opcode,
                  inputSchema ->
                      inputSchema.fields().stream()
                          .map(Field::name)
                          .collect(java.util.stream.Collectors.toUnmodifiableSet())));

  private NativeScalarCodec() {}

  public static Map<Integer, NativeScalarCodec.Schema> schemas() {
    return SCHEMAS;
  }

  public static boolean supports(int supportsIndex) {
    return SCHEMAS.containsKey(supportsIndex);
  }

  public static Packet encode(int encodeIndex, Map<String, ?> lookup) {
    NativeScalarCodec.Schema currentSchema = schema(encodeIndex);
    Objects.requireNonNull(lookup, "Missing protocol business values");
    if (!FIELD_NAMES.get(encodeIndex).equals(lookup.keySet())) {
      throw new IllegalArgumentException(
          "Protocol fields differ from native schema: " + currentSchema.nativeClass());
    }
    PacketWriter packetWriter = new PacketWriter();
    for (NativeScalarCodec.Field currentField : currentSchema.fields()) {
      Object currentValue = lookup.get(currentField.name());
      if (currentValue == null) {
        throw new IllegalArgumentException("Missing native field " + currentField.name());
      }
      writeField(packetWriter, currentField, currentValue);
    }
    return new Packet(encodeIndex, packetWriter.toByteArray());
  }

  private static void writeField(PacketWriter writer, Field field, Object value) {
    switch (field.type()) {
      case "wstring" -> writeString(writer, value);
      case "bool" -> writeBoolean(writer, value);
      case "u8" -> writer.u8((int) integer(value, 0L, 255L));
      case "i8" -> writer.u8((int) integer(value, -128L, 127L));
      case "u16" -> writer.u16((int) integer(value, 0L, 65535L));
      case "i16" -> writer.u16((int) integer(value, -32768L, 32767L));
      case "u32" -> writer.u32(integer(value, 0L, 4294967295L));
      case "i32" -> writer.u32(integer(value, -2147483648L, 2147483647L));
      case "u64", "i64" -> writer.u64(longBits(value));
      case "f32" -> writer.f32(f32(value));
      case "f64" -> writer.f64(f64(value));
      case "vec2f", "vec3f" -> writeVector(writer, field, value);
      case "date_time" -> writer.fieldTag(field.name()).u16(30425).u64(longBits(value));
      default -> throw new IllegalArgumentException("Unsupported native field type: " + field.type());
    }
  }

  private static void writeString(PacketWriter writer, Object value) {
    if (!(value instanceof String text) || text.indexOf(0) >= 0 || text.length() > 32766) {
      throw new IllegalArgumentException("Invalid native wstring");
    }
    writer.bytes(RoleListBuilder.wstr(text));
  }

  private static void writeBoolean(PacketWriter writer, Object value) {
    if (!(value instanceof Boolean enabled)) {
      throw new IllegalArgumentException("Native bool requires Boolean");
    }
    writer.u8(enabled ? 1 : 0);
  }

  private static void writeVector(
      PacketWriter packetWriter, Field currentField, Object currentValue) {
    if (currentValue instanceof List<?> entries
        && entries.size() == (currentField.type().equals("vec2f") ? 2 : 3)) {
      for (Object localValue : entries) {
        packetWriter.f32(f32(localValue));
      }
      return;
    }

    throw new IllegalArgumentException("Wrong native vector dimension");
  }

  public static Map<String, Object> decode(Packet packet) {
    NativeScalarCodec.Schema currentSchema = schema(packet.opcode());
    PacketReader packetReader = new PacketReader(packet.body());
    var orderedLookup = new LinkedHashMap<String, Object>();

    try {
      for (NativeScalarCodec.Field currentField : currentSchema.fields()) {
        Object localValue = readField(packetReader, currentField);
        if (orderedLookup.put(currentField.name(), localValue) != null) {
          throw new IllegalStateException("Duplicate native schema field");
        }
      }
    } catch (IndexOutOfBoundsException indexOutOfBoundsException) {
      throw new IllegalArgumentException(
          "Truncated native scalar message", indexOutOfBoundsException);
    }

    if (packetReader.remaining() != 0) {
      throw new IllegalArgumentException("Unread native message suffix");
    } else {
      return Collections.unmodifiableMap(orderedLookup);
    }
  }

  private static Object readField(PacketReader packetReader, Field currentField) {
    return switch (currentField.type()) {
      case "wstring" -> string(packetReader);
      case "bool" -> readBool(packetReader);
      case "u8" -> packetReader.u8();
      case "i8" -> Integer.valueOf((byte) packetReader.u8());
      case "u16" -> packetReader.u16();
      case "i16" -> Integer.valueOf((short) packetReader.u16());
      case "u32" -> packetReader.u32();
      case "i32" -> (int) packetReader.u32();
      case "u64", "i64" -> packetReader.u64();
      case "f32" -> f32(Float.intBitsToFloat((int) packetReader.u32()));
      case "f64" -> f64(Double.longBitsToDouble(packetReader.u64()));
      case "vec2f", "vec3f" ->
          readVector(packetReader, currentField.type().equals("vec2f") ? 2 : 3);
      case "date_time" -> readDateTime(packetReader, currentField.name());
      default ->
          throw new IllegalArgumentException(
              "Unsupported native field type: " + currentField.type());
    };
  }

  private static boolean readBool(PacketReader packetReader) {
    int number = packetReader.u8();
    if (number > 1) {
      throw new IllegalArgumentException("Invalid native bool");
    }
    return number == 1;
  }

  private static List<Float> readVector(PacketReader packetReader, int dimensions) {
    List<Float> entries = new ArrayList<>();
    for (int index = 0; index < dimensions; index++) {
      entries.add(f32(Float.intBitsToFloat((int) packetReader.u32())));
    }
    return List.copyOf(entries);
  }

  private static long readDateTime(PacketReader packetReader, String fieldName) {
    if (packetReader.u16() != OpcodeHash.hash16(fieldName) || packetReader.u16() != 30425) {
      throw new IllegalArgumentException("Unexpected native DateTime field");
    }
    return packetReader.u64();
  }

  private static NativeScalarCodec.Schema schema(int schemaIndex) {
    NativeScalarCodec.Schema currentSchema = SCHEMAS.get(schemaIndex);
    if (currentSchema == null) {
      throw new IllegalArgumentException(
          "No independent schema for opcode " + Integer.toHexString(schemaIndex));
    } else {
      return currentSchema;
    }
  }

  private static String string(PacketReader packetReader) {
    int currentU16 = packetReader.u16();
    if (currentU16 >= 1 && currentU16 <= 32767 && currentU16 * 2 <= packetReader.remaining()) {
      byte[] bytes = packetReader.bytes(currentU16 * 2);
      if (bytes[bytes.length - 1] == 0 && bytes[bytes.length - 2] == 0) {
        String text = new String(bytes, 0, bytes.length - 2, StandardCharsets.UTF_16LE);
        if (text.indexOf(0) >= 0) {
          throw new IllegalArgumentException("Embedded string terminator");
        } else {
          return text;
        }
      } else {
        throw new IllegalArgumentException("Unterminated native string");
      }
    } else {
      throw new IllegalArgumentException("Invalid native string size");
    }
  }

  private static long integer(Object inputValue, long integerId, long inputIntegerId) {
    long currentLongBits = longBits(inputValue);
    if (currentLongBits >= integerId && currentLongBits <= inputIntegerId) {
      return currentLongBits;
    } else {
      throw new IllegalArgumentException("Native integer outside field range");
    }
  }

  private static long longBits(Object inputValue) {
    if (!(inputValue instanceof Byte)
        && !(inputValue instanceof Short)
        && !(inputValue instanceof Integer)
        && !(inputValue instanceof Long)) {
      throw new IllegalArgumentException("Native integer requires integral Java value");
    } else {
      return ((Number) inputValue).longValue();
    }
  }

  private static float f32(Object inputValue) {
    if (inputValue instanceof Number number && Float.isFinite(number.floatValue())) {
      return number.floatValue();
    }

    throw new IllegalArgumentException("Nonfinite native float");
  }

  private static double f64(Object inputValue) {
    if (inputValue instanceof Number number && Double.isFinite(number.doubleValue())) {
      return number.doubleValue();
    }

    throw new IllegalArgumentException("Nonfinite native double");
  }

  private static Map<Integer, NativeScalarCodec.Schema> load() {
    LinkedHashMap<Integer, List<NativeScalarCodec.Field>> fieldByKey = new LinkedHashMap<>();
    LinkedHashMap<Integer, String[]> orderedLookup = new LinkedHashMap<>();

    try (InputStream input =
        NativeScalarCodec.class.getResourceAsStream("/native_scalar_schema.tsv")) {
      if (input == null) {
        throw new IllegalStateException("Missing native scalar field definitions");
      }

      try (BufferedReader reader =
          new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
        readSchemaRows(reader, fieldByKey, orderedLookup);
      }
    } catch (IOException ioException) {
      throw new IllegalStateException("Read independent native schema failed", ioException);
    }

    var currentOrderedLookup = new LinkedHashMap<Integer, Schema>();
    fieldByKey.forEach(
        (localNumber, fieldList) -> {
          String[] parts = orderedLookup.get(localNumber);
          currentOrderedLookup.put(
              localNumber,
              new NativeScalarCodec.Schema(
                  localNumber,
                  parts[1],
                  fieldList,
                  parts[5],
                  parts[6]));
        });
    return Collections.unmodifiableMap(currentOrderedLookup);
  }

  private static void readSchemaRows(BufferedReader reader,
      Map<Integer, List<Field>> fields, Map<Integer, String[]> sources) throws IOException {
    String line;
    while ((line = reader.readLine()) != null) {
      if (line.isBlank() || line.startsWith("#")) {
        continue;
      }
      addSchemaRow(line, fields, sources);
    }
  }

  private static void addSchemaRow(
      String text, Map<Integer, List<Field>> fieldByKey, Map<Integer, String[]> orderedLookup) {
    String[] split = text.split("\t", -1);
    if (split.length != 7) {
      throw new IllegalArgumentException("Bad native schema row");
    }

    int number = Integer.parseInt(split[0]);
    int currentNumber = Integer.parseInt(split[2]);
    List<Field> entries =
        fieldByKey.computeIfAbsent(Integer.valueOf(number), inputNumber -> new ArrayList<>());
    orderedLookup.putIfAbsent(Integer.valueOf(number), split);
    if (currentNumber >= 0) {
      if (currentNumber != entries.size()) {
        throw new IllegalArgumentException("Native fields out of order");
      }

      entries.add(new NativeScalarCodec.Field(split[3], split[4]));
    }
  }

  public static record Field(String name, String type) {}

  public static record Schema(
      int opcode,
      String nativeClass,
      List<NativeScalarCodec.Field> fields,
      String writer,
      String reader) {
    public Schema(
        int opcode,
        String nativeClass,
        List<NativeScalarCodec.Field> fields,
        String writer,
        String reader) {
      fields = List.copyOf(fields);
      this.opcode = opcode;
      this.nativeClass = nativeClass;
      this.fields = fields;
      this.writer = writer;
      this.reader = reader;
    }
  }
}

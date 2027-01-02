// 【模块职责】按本项目登记的字段规格读写普通业务的标量、向量与容器。
// 【上游入口与下游输出】业务目录传入已有规格和值；这里不注册入口，不改变游戏数值。
// 【线程模型与不变量】读写器只属于一次调用，保持原字段顺序、合法类型和容器边界。
// 【安全修改指南（供人类与轻量 AI 阅读）】用自建的正常业务值比对双向结果，目录仍由原类拥有。

package org.jfzr.protocol;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.protocol.P12BinaryWireCodec.FieldSpec;
import org.jfzr.protocol.P12BinaryWireCodec.S2cSchema;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import static org.jfzr.protocol.P12BinaryWireCodec.ARRAY_TYPE_TAG;
import static org.jfzr.protocol.P12BinaryWireCodec.MAP_TYPE_TAG;
import static org.jfzr.protocol.P12BinaryWireCodec.DATETIME_TYPE_TAG;
import static org.jfzr.protocol.P12BinaryWireCodec.itemTag16;
import static org.jfzr.protocol.P12BinaryWireCodec.mapKeyTag16;
import static org.jfzr.protocol.P12BinaryWireCodec.mapValueTag16;
import static org.jfzr.protocol.P12BinaryWireCodec.s2cSchema;

final class P12ValueFields {
  private static final int MAX_CONTAINER_ELEMENTS = 65535;
  private static final int MAX_WIRE_STRING_LENGTH = 65534;
  private static final int S2C_REFORGE_DICE = 0x6768;
  private static final int TAG_CHANGE_EVENT_OPTIONS = 55673;
  private static final int MIN_U32_WSTRING_ENTRY_BYTES = 8;
  private P12ValueFields() {}

  static Packet encodeFields(
      int s2cOpcode, List<FieldSpec> fields, Map<String, Object> overrides) {
    PacketWriter writer = new PacketWriter();
    Map<String, Object> values = overrides == null ? Collections.emptyMap() : overrides;
    boolean hasOverrides = !values.isEmpty();
    for (int index = 0; index < fields.size(); index++) {
      FieldSpec fieldSpec = fields.get(index);
      Object supplied = null;
      if (hasOverrides) {
        supplied = values.get(fieldSpec.indexedKey());
        if (supplied == null) {
          supplied = values.get(fieldSpec.name());
        }
      }
      writeField(writer, fieldSpec, supplied);
    }
    return new Packet(s2cOpcode, writer.toByteArray());
  }

  static Map<String, Object> decodeFields(
      int s2cOpcode, List<FieldSpec> fields, byte[] body) {
    PacketReader reader = new PacketReader(body);
    LinkedHashMap<String, Object> decoded = new LinkedHashMap<>(fields.size() * 2);
    for (int index = 0; index < fields.size(); index++) {
      FieldSpec fieldSpec = fields.get(index);
      Object value = readField(s2cOpcode, reader, fieldSpec);
      String key = decoded.containsKey(fieldSpec.name())
          ? fieldSpec.indexedKey()
          : fieldSpec.name();
      decoded.put(key, value);
    }
    if (reader.remaining() != 0) {
      throw new IllegalArgumentException(
          "Unread reply bytes remaining=" + reader.remaining() + " op=" + s2cOpcode);
    }
    return Collections.unmodifiableMap(decoded);
  }

  private static void writeField(PacketWriter writer, FieldSpec fieldSpec, Object supplied) {
    switch (fieldSpec.type()) {
      case "bool" -> writer.u8(asBoolean(supplied, fieldSpec.name()) ? 1 : 0);
      case "u8" -> writer.u8((int) requireIntRange(asLong(supplied, fieldSpec.name()), 0L, 0xFFL, fieldSpec));
      case "i8" -> writer.u8((int) requireIntRange(asLong(supplied, fieldSpec.name()), Byte.MIN_VALUE, Byte.MAX_VALUE, fieldSpec));
      case "u16" -> writer.u16((int) requireIntRange(asLong(supplied, fieldSpec.name()), 0L, 0xFFFFL, fieldSpec));
      case "i16" -> writer.u16((int) requireIntRange(asLong(supplied, fieldSpec.name()), Short.MIN_VALUE, Short.MAX_VALUE, fieldSpec));
      case "u32" -> writer.u32(requireIntRange(asLong(supplied, fieldSpec.name()), 0L, 0xFFFFFFFFL, fieldSpec));
      case "i32" -> writer.u32(requireIntRange(asLong(supplied, fieldSpec.name()), Integer.MIN_VALUE, Integer.MAX_VALUE, fieldSpec));
      case "u64", "i64" -> writer.u64(asLong(supplied, fieldSpec.name()));
      case "f32" -> writer.f32(asFloat(supplied, fieldSpec.name()));
      case "f64" -> writer.f64(asDouble(supplied, fieldSpec.name()));
      case "wstring" -> writeWideString(writer, asString(supplied, fieldSpec.name()));
      case "string" -> writeNarrowString(writer, asString(supplied, fieldSpec.name()));
      case "vec2f" -> writeVec(writer, 2, supplied, fieldSpec.name());
      case "vec3f" -> writeVec(writer, 3, supplied, fieldSpec.name());
      case "vec4f" -> writeVec(writer, 4, supplied, fieldSpec.name());
      case "date_time" -> writer.u16(fieldSpec.tag16()).u16(DATETIME_TYPE_TAG).u64(asLong(supplied, fieldSpec.name()));
      case "array" -> writeArrayField(writer, fieldSpec, supplied);
      case "map" -> writeMapField(writer, fieldSpec, supplied);
      case "struct_hdr" -> writer.u16(fieldSpec.tag16()).u16(fieldSpec.type16());
      default -> throw new IllegalArgumentException("Unsupported P12 wire type: " + fieldSpec.type());
    }
  }

  private static void writeArrayField(PacketWriter writer, FieldSpec fieldSpec, Object supplied) {
    writer.u16(fieldSpec.tag16()).u16(ARRAY_TYPE_TAG);
    if (supplied instanceof ContainerPayload payload && !payload.arrayItems().isEmpty()) {
      List<byte[]> items = payload.arrayItems();
      if (items.size() > MAX_CONTAINER_ELEMENTS) {
        throw new IllegalArgumentException(
            "Array container element count out of bounds: " + items.size());
      }
      writer.u32(items.size());
      for (int index = 0; index < items.size(); index++) {
        if (payload.elemType16() > 0) {
          writer.u16(itemTag16(index)).u16(payload.elemType16());
        }
        writer.bytes(items.get(index));
      }
      return;
    }
    writer.u32(0L);
  }

  private static void writeMapField(PacketWriter writer, FieldSpec fieldSpec, Object supplied) {
    writer.u16(fieldSpec.tag16()).u16(MAP_TYPE_TAG);
    if (supplied instanceof ContainerPayload payload && !payload.mapEntries().isEmpty()) {
      List<Map.Entry<byte[], byte[]>> entries = payload.mapEntries();
      if (entries.size() > MAX_CONTAINER_ELEMENTS) {
        throw new IllegalArgumentException(
            "Map container element count out of bounds: " + entries.size());
      }
      writer.u32(entries.size());
      for (int index = 0; index < entries.size(); index++) {
        Map.Entry<byte[], byte[]> entry = entries.get(index);
        if (payload.keyType16() > 0) {
          writer.u16(mapKeyTag16(index)).u16(payload.keyType16());
        }
        writer.bytes(entry.getKey());
        if (payload.valueType16() > 0) {
          writer.u16(mapValueTag16(index)).u16(payload.valueType16());
        }
        writer.bytes(entry.getValue());
      }
      return;
    }
    writer.u32(0L);
  }

  private static Object readField(int s2cOpcode, PacketReader reader, FieldSpec fieldSpec) {
    return switch (fieldSpec.type()) {
      case "bool" -> readBool(reader);
      case "u8" -> reader.u8();
      case "i8" -> (int) (byte) reader.u8();
      case "u16" -> reader.u16();
      case "i16" -> (int) (short) reader.u16();
      case "u32" -> reader.u32();
      case "i32" -> (int) reader.u32();
      case "u64", "i64" -> reader.u64();
      case "f32" -> requireFiniteFloat(Float.intBitsToFloat((int) reader.u32()), fieldSpec.name());
      case "f64" -> requireFiniteDouble(Double.longBitsToDouble(reader.u64()), fieldSpec.name());
      case "wstring" -> readWideString(reader);
      case "string" -> readNarrowString(reader);
      case "vec2f" -> readVec(reader, 2, fieldSpec.name());
      case "vec3f" -> readVec(reader, 3, fieldSpec.name());
      case "vec4f" -> readVec(reader, 4, fieldSpec.name());
      case "date_time" -> readDateTime(reader, fieldSpec.tag16());
      case "array" -> readContainerHeader(reader, fieldSpec.tag16(), ARRAY_TYPE_TAG);
      case "map" -> readMapField(s2cOpcode, reader, fieldSpec);
      case "struct_hdr" -> readStructHeader(reader, fieldSpec.tag16(), fieldSpec.type16());
      default -> throw new IllegalArgumentException("Unsupported P12 wire type: " + fieldSpec.type());
    };
  }

  private static Object readMapField(int s2cOpcode, PacketReader reader, FieldSpec fieldSpec) {
    if (s2cOpcode == S2C_REFORGE_DICE
        && "ChangeEventOptionIds".equals(fieldSpec.name())
        && fieldSpec.tag16() == TAG_CHANGE_EVENT_OPTIONS) {
      return readU32WstringMap(reader, fieldSpec.tag16());
    }
    return readContainerHeader(reader, fieldSpec.tag16(), MAP_TYPE_TAG);
  }

  private static Map<Integer, String> readU32WstringMap(PacketReader reader, int expectedTag) {
    int actualTag = reader.u16();
    int actualType = reader.u16();
    if (actualTag != expectedTag || actualType != MAP_TYPE_TAG) {
      throw new IllegalArgumentException("Container header mismatch");
    }
    int count =
        validateElementCount(reader.u32(), reader.remaining(), MIN_U32_WSTRING_ENTRY_BYTES);
    if (count == 0) {
      return Map.of();
    }
    LinkedHashMap<Integer, String> entries = new LinkedHashMap<>(count * 2);
    for (int index = 0; index < count; index++) {
      int key = (int) reader.u32();
      String value = readWideString(reader);
      entries.put(key, value);
    }
    return Collections.unmodifiableMap(entries);
  }

  private static boolean readBool(PacketReader reader) {
    int rawValue = reader.u8();
    if (rawValue > 1) {
      throw new IllegalArgumentException("Invalid bool wire byte: " + rawValue);
    }
    return rawValue == 1;
  }

  private static void writeWideString(PacketWriter writer, String text) {
    if (text.length() > MAX_WIRE_STRING_LENGTH || text.indexOf('\0') >= 0) {
      throw new IllegalArgumentException("Invalid wide string");
    }
    writer.u16(text.length() + 1);
    writer.bytes(text.getBytes(StandardCharsets.UTF_16LE));
    writer.u16(0);
  }

  private static void writeNarrowString(PacketWriter writer, String text) {
    if (text.length() > MAX_WIRE_STRING_LENGTH || text.indexOf('\0') >= 0) {
      throw new IllegalArgumentException("Invalid narrow string");
    }
    for (int index = 0; index < text.length(); index++) {
      if (text.charAt(index) > 0xFF) {
        throw new IllegalArgumentException("Non-ISO-8859-1 character in narrow string");
      }
    }
    byte[] asciiBytes = text.getBytes(StandardCharsets.ISO_8859_1);
    writer.u16(asciiBytes.length + 1);
    writer.bytes(asciiBytes);
    writer.u8(0);
  }

  private static String readNarrowString(PacketReader reader) {
    int count = reader.u16();
    if (count < 1 || count > reader.remaining()) {
      throw new IllegalArgumentException("Invalid narrow string length: " + count);
    }
    byte[] raw = reader.bytes(count);
    if (raw[count - 1] != 0) {
      throw new IllegalArgumentException("Unterminated narrow string");
    }
    String decoded = new String(raw, 0, count - 1, StandardCharsets.ISO_8859_1);
    if (decoded.indexOf('\0') >= 0) {
      throw new IllegalArgumentException("Embedded narrow string NUL");
    }
    return decoded;
  }

  private static String readWideString(PacketReader reader) {
    int codeUnits = reader.u16();
    if (codeUnits < 1 || codeUnits * 2 > reader.remaining()) {
      throw new IllegalArgumentException("Invalid wide string length: " + codeUnits);
    }
    byte[] raw = reader.bytes(codeUnits * 2);
    if (raw[raw.length - 1] != 0 || raw[raw.length - 2] != 0) {
      throw new IllegalArgumentException("Unterminated wide string");
    }
    String decoded = new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
    if (decoded.indexOf('\0') >= 0) {
      throw new IllegalArgumentException("Embedded wide string NUL");
    }
    return decoded;
  }

  private static void writeVec(
      PacketWriter writer, int dims, Object supplied, String fieldName) {
    if (supplied == null) {
      for (int index = 0; index < dims; index++) {
        writer.f32(0.0F);
      }
      return;
    }
    if (supplied instanceof float[] vector) {
      writeFloatArrayVec(writer, dims, vector, fieldName);
      return;
    }
    if (supplied instanceof List<?> list) {
      writeListVec(writer, dims, list, fieldName);
      return;
    }
    throw new IllegalArgumentException(
        "Expected float[] or List<? extends Number> for vector field "
            + fieldName
            + ", got "
            + supplied.getClass().getName());
  }

  private static void writeFloatArrayVec(
      PacketWriter writer, int dims, float[] vector, String fieldName) {
    if (vector.length != dims) {
      throw new IllegalArgumentException(
          "Vector field " + fieldName + " requires " + dims + " components, got " + vector.length);
    }
    for (int index = 0; index < dims; index++) {
      writer.f32(requireFiniteFloat(vector[index], fieldName + "[" + index + "]"));
    }
  }

  private static void writeListVec(
      PacketWriter writer, int dims, List<?> list, String fieldName) {
    if (list.size() != dims) {
      throw new IllegalArgumentException(
          "Vector field " + fieldName + " requires " + dims + " components, got " + list.size());
    }
    for (int index = 0; index < dims; index++) {
      Object element = list.get(index);
      if (!(element instanceof Number number)) {
        throw new IllegalArgumentException(
            "Vector field " + fieldName + "[" + index + "] requires numeric component");
      }
      writer.f32(requireFiniteFloat(number.floatValue(), fieldName + "[" + index + "]"));
    }
  }

  private static List<Float> readVec(PacketReader reader, int dims, String fieldName) {
    List<Float> components = new ArrayList<>(dims);
    for (int index = 0; index < dims; index++) {
      float component = Float.intBitsToFloat((int) reader.u32());
      components.add(requireFiniteFloat(component, fieldName + "[" + index + "]"));
    }
    return List.copyOf(components);
  }

  private static long readDateTime(PacketReader reader, int expectedTag) {
    int actualTag = reader.u16();
    int actualType = reader.u16();
    if (actualTag != expectedTag || actualType != DATETIME_TYPE_TAG) {
      throw new IllegalArgumentException("DateTime header mismatch");
    }
    return reader.u64();
  }

  private static long readContainerHeader(PacketReader reader, int expectedTag, int expectedType) {
    int actualTag = reader.u16();
    int actualType = reader.u16();
    if (actualTag != expectedTag || actualType != expectedType) {
      throw new IllegalArgumentException("Container header mismatch");
    }
    long count = reader.u32();
    if (count > 0L) {
      throw new IllegalArgumentException(
          "Non-empty container requires typed element decoder (count=" + count + ")");
    }
    return count;
  }

  /** Decodes a single-field non-empty array S2C body with fixed-size scalar or object elements. */
  static List<byte[]> decodeFixedArrayS2c(
      int s2cOpcode, byte[] body, int elemByteSize, boolean hasElemType16) {
    S2cSchema schema = s2cSchema(s2cOpcode);
    if (schema == null
        || schema.fields().size() != 1
        || !"array".equals(schema.fields().get(0).type())) {
      throw new IllegalArgumentException("Opcode is not a single-array S2C: " + s2cOpcode);
    }
    if (elemByteSize < 0) {
      throw new IllegalArgumentException("Negative element size: " + elemByteSize);
    }
    long minBytesPerItem = (long) elemByteSize + (hasElemType16 ? 4L : 0L);
    if (minBytesPerItem <= 0L) {
      throw new IllegalArgumentException("Array element size must be positive: " + minBytesPerItem);
    }
    FieldSpec field = schema.fields().get(0);
    PacketReader reader = new PacketReader(body);
    if (reader.u16() != field.tag16() || reader.u16() != ARRAY_TYPE_TAG) {
      throw new IllegalArgumentException("Array container header mismatch");
    }
    int count = validateElementCount(reader.u32(), reader.remaining(), minBytesPerItem);
    List<byte[]> items = new ArrayList<>(count);
    for (int index = 0; index < count; index++) {
      if (hasElemType16) {
        if (reader.u16() != itemTag16(index)) {
          throw new IllegalArgumentException("Array item tag mismatch at index " + index);
        }
        reader.u16();
      }
      items.add(reader.bytes(elemByteSize));
    }
    if (reader.remaining() != 0) {
      throw new IllegalArgumentException("Unread array bytes remaining=" + reader.remaining());
    }
    return List.copyOf(items);
  }

  /** Decodes a single-field non-empty map S2C body with fixed-size scalar key/value entries. */
  static List<Map.Entry<byte[], byte[]>> decodeFixedMapS2c(
      int s2cOpcode, byte[] body, int keyByteSize, int valByteSize) {
    return decodeFixedMapS2c(s2cOpcode, body, keyByteSize, valByteSize, false, false);
  }

  /** Decodes a single-field non-empty map S2C body with optional object key/value tags. */
  static List<Map.Entry<byte[], byte[]>> decodeFixedMapS2c(
      int s2cOpcode, byte[] body, int keyByteSize, int valByteSize,
      boolean hasKeyType16, boolean hasValType16) {
    S2cSchema schema = s2cSchema(s2cOpcode);
    if (schema == null || schema.fields().size() != 1
        || !"map".equals(schema.fields().get(0).type())) {
      throw new IllegalArgumentException("Opcode is not a single-map S2C: " + s2cOpcode);
    }
    if (keyByteSize < 0 || valByteSize < 0) {
      throw new IllegalArgumentException("Negative map entry size");
    }
    long keyOverhead = hasKeyType16 ? 4L : 0L;
    long valOverhead = hasValType16 ? 4L : 0L;
    long minBytesPerItem = (long) keyByteSize + (long) valByteSize + keyOverhead + valOverhead;
    if (minBytesPerItem <= 0L) {
      throw new IllegalArgumentException("Map entry size must be positive: " + minBytesPerItem);
    }
    FieldSpec field = schema.fields().get(0);
    PacketReader reader = new PacketReader(body);
    if (reader.u16() != field.tag16() || reader.u16() != MAP_TYPE_TAG) {
      throw new IllegalArgumentException("Map container header mismatch");
    }
    int count = validateElementCount(reader.u32(), reader.remaining(), minBytesPerItem);
    List<Map.Entry<byte[], byte[]>> entries = new ArrayList<>(count);
    for (int index = 0; index < count; index++) {
      if (hasKeyType16) {
        if (reader.u16() != mapKeyTag16(index)) {
          throw new IllegalArgumentException("Map key tag mismatch at index " + index);
        }
        reader.u16();
      }
      byte[] key = reader.bytes(keyByteSize);
      if (hasValType16) {
        if (reader.u16() != mapValueTag16(index)) {
          throw new IllegalArgumentException("Map value tag mismatch at index " + index);
        }
        reader.u16();
      }
      byte[] value = reader.bytes(valByteSize);
      entries.add(Map.entry(key, value));
    }
    if (reader.remaining() != 0) {
      throw new IllegalArgumentException("Unread map bytes remaining=" + reader.remaining());
    }
    return List.copyOf(entries);
  }

  private static int validateElementCount(long count, int remainingBytes, long minBytesPerItem) {
    if (minBytesPerItem <= 0L) {
      throw new IllegalArgumentException("Non-positive minimum item size: " + minBytesPerItem);
    }
    if (remainingBytes < 0) {
      throw new IllegalArgumentException("Negative remaining bytes: " + remainingBytes);
    }
    if (count < 0L || count > MAX_CONTAINER_ELEMENTS) {
      throw new IllegalArgumentException("Container element count out of bounds: " + count);
    }
    if (count > (long) remainingBytes / minBytesPerItem) {
      throw new IllegalArgumentException(
          "Container element count exceeds remaining bytes: count=" + count);
    }
    return (int) count;
  }

  private static String readStructHeader(PacketReader reader, int expectedTag, int expectedType) {
    int actualTag = reader.u16();
    int actualType = reader.u16();
    if (actualTag != expectedTag || actualType != expectedType) {
      throw new IllegalArgumentException("Struct header mismatch");
    }
    return actualTag + ":" + actualType;
  }

  private static boolean asBoolean(Object value, String fieldName) {
    if (value == null) {
      return false;
    }
    if (value instanceof Boolean flag) {
      return flag;
    }
    if (value instanceof Number number) {
      return number.longValue() != 0L;
    }
    throw new IllegalArgumentException(
        "Expected boolean or numeric value for bool field "
            + fieldName
            + ", got "
            + value.getClass().getName());
  }

  private static long asLong(Object value, String fieldName) {
    if (value == null) {
      return 0L;
    }
    if (value instanceof Number number) {
      return number.longValue();
    }
    throw new IllegalArgumentException(
        "Expected numeric value for integer field "
            + fieldName
            + ", got "
            + value.getClass().getName());
  }

  private static long requireIntRange(long value, long min, long max, FieldSpec fieldSpec) {
    if (value < min || value > max) {
      throw new IllegalArgumentException(
          "Integer value out of range for "
              + fieldSpec.type()
              + " field "
              + fieldSpec.name()
              + ": "
              + value
              + " (expected "
              + min
              + ".."
              + max
              + ")");
    }
    return value;
  }

  private static float requireFiniteFloat(float value, String fieldName) {
    if (!Float.isFinite(value)) {
      throw new IllegalArgumentException(
          "Non-finite float value for field " + fieldName + ": " + value);
    }
    return value;
  }

  private static double requireFiniteDouble(double value, String fieldName) {
    if (!Double.isFinite(value)) {
      throw new IllegalArgumentException(
          "Non-finite double value for field " + fieldName + ": " + value);
    }
    return value;
  }

  private static float asFloat(Object value, String fieldName) {
    if (value == null) {
      return 0.0F;
    }
    if (value instanceof Number number) {
      return requireFiniteFloat(number.floatValue(), fieldName);
    }
    throw new IllegalArgumentException(
        "Expected numeric value for f32 field " + fieldName + ", got " + value.getClass().getName());
  }

  private static double asDouble(Object value, String fieldName) {
    if (value == null) {
      return 0.0;
    }
    if (value instanceof Number number) {
      return requireFiniteDouble(number.doubleValue(), fieldName);
    }
    throw new IllegalArgumentException(
        "Expected numeric value for f64 field " + fieldName + ", got " + value.getClass().getName());
  }

  private static String asString(Object value, String fieldName) {
    if (value == null) {
      return "";
    }
    if (value instanceof String text) {
      return text;
    }
    throw new IllegalArgumentException(
        "Expected String value for string field "
            + fieldName
            + ", got "
            + value.getClass().getName());
  }
}

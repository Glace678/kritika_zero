// 【模块职责】读写物品字段使用的文本、日期和基础映射。
// 【上游入口与下游输出】原编解码入口继续沿用，交付既有类型和值。
// 【线程模型与不变量】每次只使用调用方的游标，保留原长度、布尔及类型检查。
// 【安全修改指南（供人类与轻量 AI 阅读）】验证本地化文本、空集合和合法种类，不弱化边界检查。

package org.jfzr.protocol;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import static org.jfzr.protocol.P12ItemWireHelper.ARRAY_TAG;
import static org.jfzr.protocol.P12ItemWireHelper.DATETIME_TAG;
import static org.jfzr.protocol.P12ItemWireHelper.MAP_TAG;
import static org.jfzr.protocol.P12ItemWireHelper.MAX_ITEMS;

final class ItemPrimitiveCollections {
  private ItemPrimitiveCollections() {}

  static void writeStringList(PacketWriter writer, String fieldName, List<String> values) {
    List<String> safe = values == null ? List.of() : values;
    writer.u16(OpcodeHash.hash16(fieldName)).u16(ARRAY_TAG).u32(safe.size());
    for (String text : safe) {
      writeWstr(writer, text);
    }
  }

  static List<String> readStringList(PacketReader reader, String fieldName) {
    int count = readContainerSize(reader, fieldName, ARRAY_TAG);
    List<String> values = new ArrayList<>(count);
    for (int index = 0; index < count; index++) {
      values.add(readWstr(reader));
    }
    return List.copyOf(values);
  }

  static void writeStringMap(PacketWriter writer, String fieldName, Map<String, String> values) {
    Map<String, String> safe = values == null ? Map.of() : values;
    writer.u16(OpcodeHash.hash16(fieldName)).u16(MAP_TAG).u32(safe.size());
    for (Map.Entry<String, String> entry : safe.entrySet()) {
      writeWstr(writer, entry.getKey());
      writeWstr(writer, entry.getValue());
    }
  }

  static Map<String, String> readStringMap(PacketReader reader, String fieldName) {
    int count = readContainerSize(reader, fieldName, MAP_TAG);
    Map<String, String> values = new LinkedHashMap<>(count * 2);
    for (int index = 0; index < count; index++) {
      values.put(readWstr(reader), readWstr(reader));
    }
    return Map.copyOf(values);
  }

  static void writeStringFloatMap(
      PacketWriter writer, String fieldName, Map<String, Float> values) {
    Map<String, Float> safe = values == null ? Map.of() : values;
    writer.u16(OpcodeHash.hash16(fieldName)).u16(MAP_TAG).u32(safe.size());
    for (Map.Entry<String, Float> entry : safe.entrySet()) {
      writeWstr(writer, entry.getKey());
      writer.f32(entry.getValue());
    }
  }

  static Map<String, Float> readStringFloatMap(PacketReader reader, String fieldName) {
    int count = readContainerSize(reader, fieldName, MAP_TAG);
    Map<String, Float> values = new LinkedHashMap<>(count * 2);
    for (int index = 0; index < count; index++) {
      values.put(readWstr(reader), readF32(reader));
    }
    return Map.copyOf(values);
  }

  static void writeStringIntMap(
      PacketWriter writer, String fieldName, Map<String, Integer> values) {
    Map<String, Integer> safe = values == null ? Map.of() : values;
    writer.u16(OpcodeHash.hash16(fieldName)).u16(MAP_TAG).u32(safe.size());
    for (Map.Entry<String, Integer> entry : safe.entrySet()) {
      writeWstr(writer, entry.getKey());
      writer.u32(Integer.toUnsignedLong(entry.getValue()));
    }
  }

  static Map<String, Integer> readStringIntMap(PacketReader reader, String fieldName) {
    int count = readContainerSize(reader, fieldName, MAP_TAG);
    Map<String, Integer> values = new LinkedHashMap<>(count * 2);
    for (int index = 0; index < count; index++) {
      values.put(readWstr(reader), (int) reader.u32());
    }
    return Map.copyOf(values);
  }

  static void writeIntIntMap(PacketWriter writer, String fieldName, Map<Integer, Integer> values) {
    Map<Integer, Integer> safe = values == null ? Map.of() : values;
    writer.u16(OpcodeHash.hash16(fieldName)).u16(MAP_TAG).u32(safe.size());
    for (Map.Entry<Integer, Integer> entry : safe.entrySet()) {
      writer.u32(Integer.toUnsignedLong(entry.getKey()));
      writer.u32(Integer.toUnsignedLong(entry.getValue()));
    }
  }

  static Map<Integer, Integer> readIntIntMap(PacketReader reader, String fieldName) {
    int count = readContainerSize(reader, fieldName, MAP_TAG);
    Map<Integer, Integer> values = new LinkedHashMap<>(count * 2);
    for (int index = 0; index < count; index++) {
      values.put((int) reader.u32(), (int) reader.u32());
    }
    return Map.copyOf(values);
  }

  static void writeDateTime(PacketWriter writer, String fieldName, long micros) {
    writer.u16(OpcodeHash.hash16(fieldName)).u16(DATETIME_TAG).u64(micros);
  }

  static long readDateTime(PacketReader reader, String fieldName) {
    expectHeader(reader, fieldName, DATETIME_TAG);
    return reader.u64();
  }

  static void writeWstr(PacketWriter writer, String text) {
    writer.bytes(RoleListBuilder.wstr(text == null ? "" : text));
  }

  static String readWstr(PacketReader reader) {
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
      throw new IllegalArgumentException("Embedded NUL in wide string");
    }
    return decoded;
  }

  static boolean readBool(PacketReader reader) {
    int raw = reader.u8();
    if (raw > 1) {
      throw new IllegalArgumentException("Invalid bool byte: " + raw);
    }
    return raw == 1;
  }

  static float readF32(PacketReader reader) {
    return Float.intBitsToFloat((int) reader.u32());
  }

  static int readContainerSize(PacketReader reader, String fieldName, int expectedType) {
    expectHeader(reader, fieldName, expectedType);
    long count = reader.u32();
    if (count < 0L || count > MAX_ITEMS || count > reader.remaining()) {
      throw new IllegalArgumentException("Container count out of bounds for " + fieldName + ": " + count);
    }
    return (int) count;
  }

  static void expectHeader(PacketReader reader, String fieldName, int expectedType) {
    expectRawHeader(reader, OpcodeHash.hash16(fieldName), expectedType);
  }

  static void expectRawHeader(PacketReader reader, int expectedTag, int expectedType) {
    int actualTag = reader.u16();
    int actualType = reader.u16();
    if (actualTag != expectedTag || actualType != expectedType) {
      throw new IllegalArgumentException(
          "Wire header mismatch expected=" + expectedTag + ":" + expectedType
              + " actual=" + actualTag + ":" + actualType);
    }
  }
}

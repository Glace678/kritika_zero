/* 【模块职责】提供 L020 宽字符串严格边界编解码与 Apple::Title / EventOption / PeriodOptionInfo 线缆读写。
 * 【上游入口与下游输出】L020TitleCollectionCodec 委派本类完成 0xEC12 称号子结构与公共宽串/容器边界校验。
 * 【线程模型与不变量】无状态纯函数；拒绝 null、内嵌 NUL、超 65534 码元宽串、非有限浮点与超上限容器。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 Apple::Title 字段布局后运行 L020TitleCollectionPushTest 与 build.py。
 */

package org.jfzr.expansion.l020;

import java.nio.charset.StandardCharsets;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.expansion.l020.L020TitleCollectionCodec.ItemCollectionEntry;
import org.jfzr.expansion.l020.L020TitleCollectionCodec.TitleEntry;
import org.jfzr.expansion.l020.L020TitleCollectionCodec.TitleEventOption;
import org.jfzr.expansion.l020.L020TitleCollectionCodec.TitlePeriodOption;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;

/** Package-private wire helpers for strict wide strings and {@code Apple::Title} serialization. */
final class L020AppleTitleWire {
  static final int MAX_WIRE_STRING_LENGTH = 65534;
  static final int MAX_CONTAINER_ITEMS = 65535;
  static final long MAX_U32 = 0xFFFFFFFFL;

  static final int TAG_STATUS = OpcodeHash.hash16("Status");
  static final int TAG_EVENT_OPTIONS = OpcodeHash.hash16("EventOptions");
  static final int TAG_PARAMS = OpcodeHash.hash16("Params");
  static final int TAG_PERIOD_OPTION = OpcodeHash.hash16("PeriodOption");
  static final int TAG_EXPIRATION_TIME = OpcodeHash.hash16("ExpirationTime");

  static final int TYPE_TITLE = OpcodeHash.hash16("Apple::Title");
  static final int TYPE_EVENT_OPTION = OpcodeHash.hash16("Apple::EventOption");
  static final int TYPE_PERIOD_OPTION_INFO = OpcodeHash.hash16("Apple::Title::PeriodOptionInfo");
  static final int TYPE_DATETIME = P12BinaryWireCodec.DATETIME_TYPE_TAG;

  private L020AppleTitleWire() {}

  static byte[] encodeWstr(String text) {
    PacketWriter writer = new PacketWriter();
    writeWstr(writer, text);
    return writer.toByteArray();
  }

  static void writeWstr(PacketWriter writer, String text) {
    if (text == null) {
      throw new IllegalArgumentException("Wide string must not be null");
    }
    if (text.length() > MAX_WIRE_STRING_LENGTH || text.indexOf('\0') >= 0) {
      throw new IllegalArgumentException("Invalid wide string");
    }
    writer.u16(text.length() + 1);
    writer.bytes(text.getBytes(StandardCharsets.UTF_16LE));
    writer.u16(0);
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
      throw new IllegalArgumentException("Embedded wide string NUL");
    }
    return decoded;
  }

  static boolean readBool(PacketReader reader, String fieldName) {
    int raw = reader.u8();
    if (raw > 1) {
      throw new IllegalArgumentException("Invalid boolean byte for " + fieldName + ": " + raw);
    }
    return raw == 1;
  }

  static int readContainerCount(PacketReader reader, int expectedTag16, int expectedType16) {
    int actualTag = reader.u16();
    int actualType = reader.u16();
    if (actualTag != expectedTag16 || actualType != expectedType16) {
      throw new IllegalArgumentException(
          "Container header mismatch: tag=" + actualTag + " type=" + actualType);
    }
    long count = reader.u32();
    if (count < 0L || count > MAX_CONTAINER_ITEMS) {
      throw new IllegalArgumentException("Container count out of bounds: " + count);
    }
    return (int) count;
  }

  static void requireContainerCount(int count, String fieldName) {
    if (count < 0 || count > MAX_CONTAINER_ITEMS) {
      throw new IllegalArgumentException(fieldName + " count out of bounds: " + count);
    }
  }

  static void requireU32(long value, String fieldName) {
    if (value < 0L || value > MAX_U32) {
      throw new IllegalArgumentException(fieldName + " out of u32 range: " + value);
    }
  }

  static String requireNonBlank(String value, String fieldName) {
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException(fieldName + " must not be null or blank");
    }
    return value;
  }

  static float requireFiniteFloat(float value, String fieldName) {
    if (!Float.isFinite(value)) {
      throw new IllegalArgumentException(fieldName + " must be finite: " + value);
    }
    return value;
  }

  static void requireEnd(PacketReader reader, int opcode) {
    if (reader.remaining() != 0) {
      throw new IllegalArgumentException(
          "Unread trailing bytes=" + reader.remaining() + " opcode=" + opcode);
    }
  }

  static Map<String, Float> copyFloatMap(Map<String, Float> source, String fieldName) {
    if (source == null || source.isEmpty()) {
      return Map.of();
    }
    requireContainerCount(source.size(), fieldName);
    LinkedHashMap<String, Float> copy = new LinkedHashMap<>(source.size() * 2);
    for (Map.Entry<String, Float> entry : source.entrySet()) {
      String key = entry.getKey();
      Float value = entry.getValue();
      if (key == null || value == null) {
        throw new IllegalArgumentException(fieldName + " key and value must not be null");
      }
      copy.put(key, requireFiniteFloat(value, fieldName + "[" + key + "]"));
    }
    return Collections.unmodifiableMap(copy);
  }

  static List<TitleEventOption> copyEventList(List<TitleEventOption> source, String fieldName) {
    if (source == null || source.isEmpty()) {
      return List.of();
    }
    requireContainerCount(source.size(), fieldName);
    List<TitleEventOption> copy = new ArrayList<>(source.size());
    for (TitleEventOption option : source) {
      if (option == null) {
        throw new IllegalArgumentException(fieldName + " element must not be null");
      }
      copy.add(option);
    }
    return List.copyOf(copy);
  }

  static byte[] encodeTitle(TitleEntry title) {
    if (title == null) {
      throw new IllegalArgumentException("TitleEntry must not be null");
    }
    PacketWriter writer = new PacketWriter();
    writeWstr(writer, title.titleId());
    if (!title.titleId().isEmpty()) {
      writer.u64(title.oidTitle());
      writeStringFloatMap(writer, TAG_STATUS, title.status());
      writeEventOptions(writer, title.eventOptions());
      writePeriodOption(writer, title.periodOption());
      writeDateTime(writer, TAG_EXPIRATION_TIME, title.expirationTime());
    }
    return writer.toByteArray();
  }

  static TitleEntry readTitle(PacketReader reader) {
    String titleId = readWstr(reader);
    if (titleId.isEmpty()) {
      return TitleEntry.empty();
    }
    long oidTitle = reader.u64();
    Map<String, Float> status = readStringFloatMap(reader, TAG_STATUS);
    List<TitleEventOption> eventOptions = readEventOptions(reader);
    TitlePeriodOption periodOption = readPeriodOption(reader);
    long expirationTime = readDateTime(reader, TAG_EXPIRATION_TIME);
    return new TitleEntry(titleId, oidTitle, status, eventOptions, periodOption, expirationTime);
  }

  private static void writePeriodOption(PacketWriter writer, TitlePeriodOption period) {
    TitlePeriodOption safe = period == null ? TitlePeriodOption.EMPTY : period;
    writer.u16(TAG_PERIOD_OPTION).u16(TYPE_PERIOD_OPTION_INFO);
    writeStringFloatMap(writer, TAG_STATUS, safe.status());
    writeEventOptions(writer, safe.eventOptions());
    writeDateTime(writer, TAG_EXPIRATION_TIME, safe.expirationTime());
  }

  private static TitlePeriodOption readPeriodOption(PacketReader reader) {
    int actualTag = reader.u16();
    int actualType = reader.u16();
    if (actualTag != TAG_PERIOD_OPTION || actualType != TYPE_PERIOD_OPTION_INFO) {
      throw new IllegalArgumentException(
          "PeriodOption header mismatch: tag=" + actualTag + " type=" + actualType);
    }
    Map<String, Float> status = readStringFloatMap(reader, TAG_STATUS);
    List<TitleEventOption> eventOptions = readEventOptions(reader);
    long expirationTime = readDateTime(reader, TAG_EXPIRATION_TIME);
    return new TitlePeriodOption(status, eventOptions, expirationTime);
  }

  private static void writeStringFloatMap(
      PacketWriter writer, int tag16, Map<String, Float> entries) {
    requireContainerCount(entries.size(), "Status");
    writer.u16(tag16).u16(P12BinaryWireCodec.MAP_TYPE_TAG).u32(entries.size());
    for (Map.Entry<String, Float> entry : entries.entrySet()) {
      writeWstr(writer, entry.getKey());
      writer.f32(requireFiniteFloat(entry.getValue(), "Status[" + entry.getKey() + "]"));
    }
  }

  private static Map<String, Float> readStringFloatMap(PacketReader reader, int expectedTag16) {
    int count = readContainerCount(reader, expectedTag16, P12BinaryWireCodec.MAP_TYPE_TAG);
    if (count == 0) {
      return Map.of();
    }
    LinkedHashMap<String, Float> result = new LinkedHashMap<>(count * 2);
    for (int i = 0; i < count; i++) {
      String key = readWstr(reader);
      float value = requireFiniteFloat(Float.intBitsToFloat((int) reader.u32()), "Status");
      result.put(key, value);
    }
    return Collections.unmodifiableMap(result);
  }

  private static void writeEventOptions(PacketWriter writer, List<TitleEventOption> options) {
    requireContainerCount(options.size(), "EventOptions");
    writer.u16(TAG_EVENT_OPTIONS).u16(P12BinaryWireCodec.ARRAY_TYPE_TAG).u32(options.size());
    for (int i = 0; i < options.size(); i++) {
      TitleEventOption opt = options.get(i);
      writer.u16(P12BinaryWireCodec.itemTag16(i)).u16(TYPE_EVENT_OPTION);
      writer.u32(opt.hash());
      writeWstr(writer, opt.skillId());
      writer.u32(opt.skillLevel());
      writeStringFloatMap(writer, TAG_PARAMS, opt.params());
      writeWstr(writer, opt.parentType());
      writer.u32(opt.serial());
      writer.u8(opt.useInPvp() ? 1 : 0);
      writeWstr(writer, opt.abilityEffect());
      writer.f32(requireFiniteFloat(opt.abilityIncreaseValue(), "AbilityIncreaseValue"));
    }
  }

  private static List<TitleEventOption> readEventOptions(PacketReader reader) {
    int count = readContainerCount(reader, TAG_EVENT_OPTIONS, P12BinaryWireCodec.ARRAY_TYPE_TAG);
    if (count == 0) {
      return List.of();
    }
    List<TitleEventOption> result = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      int itemTag = reader.u16();
      int itemType = reader.u16();
      if (itemTag != P12BinaryWireCodec.itemTag16(i) || itemType != TYPE_EVENT_OPTION) {
        throw new IllegalArgumentException(
            "EventOption header mismatch at index " + i + ": " + itemTag + "/" + itemType);
      }
      long hash = reader.u32();
      String skillId = readWstr(reader);
      long skillLevel = reader.u32();
      Map<String, Float> params = readStringFloatMap(reader, TAG_PARAMS);
      String parentType = readWstr(reader);
      long serial = reader.u32();
      boolean useInPvp = readBool(reader, "UseInPvp");
      String abilityEffect = readWstr(reader);
      float increaseValue =
          requireFiniteFloat(Float.intBitsToFloat((int) reader.u32()), "AbilityIncreaseValue");
      result.add(
          new TitleEventOption(
              hash, skillId, skillLevel, params, parentType, serial, useInPvp, abilityEffect,
              increaseValue));
    }
    return List.copyOf(result);
  }

  private static void writeDateTime(PacketWriter writer, int tag16, long micros) {
    writer.u16(tag16).u16(TYPE_DATETIME).u64(micros);
  }

  private static long readDateTime(PacketReader reader, int expectedTag16) {
    int actualTag = reader.u16();
    int actualType = reader.u16();
    if (actualTag != expectedTag16 || actualType != TYPE_DATETIME) {
      throw new IllegalArgumentException(
          "DateTime header mismatch: tag=" + actualTag + " type=" + actualType);
    }
    return reader.u64();
  }

  static Map.Entry<byte[], byte[]> serializeItemCollectionEntry(ItemCollectionEntry entry) {
    byte[] keyBytes = encodeWstr(entry.storageKey());
    PacketWriter valueWriter = new PacketWriter();
    valueWriter.u32(entry.collectionIdHash());
    valueWriter.u8(entry.registered() ? 1 : 0);
    valueWriter.u8(entry.bookmarked() ? 1 : 0);
    writeWstr(valueWriter, entry.category());
    writeWstr(valueWriter, entry.collectionId());
    return new AbstractMap.SimpleImmutableEntry<>(keyBytes, valueWriter.toByteArray());
  }

  static int encodedItemCollectionEntryBytes(ItemCollectionEntry entry, int entryHeaderBytes) {
    Map.Entry<byte[], byte[]> pair = serializeItemCollectionEntry(entry);
    return pair.getKey().length + entryHeaderBytes + pair.getValue().length;
  }

  static void writeWstrArray(
      PacketWriter writer, int tag16, List<String> items, String fieldName) {
    requireContainerCount(items.size(), fieldName);
    writer.u16(tag16).u16(P12BinaryWireCodec.ARRAY_TYPE_TAG).u32(items.size());
    for (String item : items) {
      writeWstr(writer, item);
    }
  }

  static List<String> readWstrArray(PacketReader reader, int expectedTag16) {
    int count = readContainerCount(reader, expectedTag16, P12BinaryWireCodec.ARRAY_TYPE_TAG);
    List<String> items = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      items.add(readWstr(reader));
    }
    return List.copyOf(items);
  }

  static List<ItemCollectionEntry> copyCollectionList(List<ItemCollectionEntry> source) {
    if (source == null) {
      throw new IllegalArgumentException("ItemCollectionList must not be null");
    }
    requireContainerCount(source.size(), "ItemCollectionList");
    if (source.isEmpty()) {
      return List.of();
    }
    List<ItemCollectionEntry> copy = new ArrayList<>(source.size());
    for (ItemCollectionEntry entry : source) {
      if (entry == null) {
        throw new IllegalArgumentException("ItemCollectionEntry must not be null");
      }
      copy.add(entry);
    }
    return List.copyOf(copy);
  }

  static List<String> copyStringList(List<String> source, String fieldName) {
    if (source == null || source.isEmpty()) {
      return List.of();
    }
    requireContainerCount(source.size(), fieldName);
    List<String> copy = new ArrayList<>(source.size());
    for (String item : source) {
      copy.add(requireNonNullString(item, fieldName + " element"));
    }
    return List.copyOf(copy);
  }

  static String requireNonNullString(String value, String fieldName) {
    if (value == null) {
      throw new IllegalArgumentException(fieldName + " must not be null");
    }
    return value;
  }
}

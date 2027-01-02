/* 【模块职责】校验并解码 0xDEDD 持久化的 CustomHudOffsets 原始 map 载荷，支持多面板无损透传。
 * 【上游入口与下游输出】供 RoleCreatedProjection 读库恢复，供 RolePlayerInfoNativeCodec 在 1230/8568 写出阶段直透原始 map 字节。
 * 【线程模型与不变量】无状态纯函数；严格校验 map 头(52878)、条目数上限(64)、长度上限与条目结构，异常载荷记录 WARN 并安全降级为空列表。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更边界或格式校验后运行 CustomHudOffsetsPassthroughRegression 与 build.py。
 */

package org.jfzr.protocol;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.jfzr.feature.P12SessionPreferenceStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class CustomHudOffsetsCodec {
  static final String RAW_MAP_PAYLOAD_KEY = "RawMapPayload";
  static final int MAP_TYPE_TAG = 52878;
  static final int MAX_ENTRIES = 64;
  static final int MAX_PAYLOAD_BYTES = P12SessionPreferenceStore.MAX_RAW_PAYLOAD_BYTES;

  private static final int MIN_ENTRY_BYTES = 9;
  private static final int MAP_FIELD_TAG = NativeWireCodec.hash("CustomHudOffsets");
  private static final int VALUE_TYPE_TAG = NativeWireCodec.hash("Apple::CustomHudOffset");
  private static final Logger log = LoggerFactory.getLogger(CustomHudOffsetsCodec.class);

  private CustomHudOffsetsCodec() {}

  static List<Map<String, Object>> decode(byte[] rawPayload, long characterId) {
    if (rawPayload == null || rawPayload.length == 0) {
      return List.of();
    }
    if (rawPayload.length > MAX_PAYLOAD_BYTES) {
      log.warn(
          "Ignoring oversized CustomHudOffsets payload for characterId={} bytes={} max={}",
          characterId,
          rawPayload.length,
          MAX_PAYLOAD_BYTES);
      return List.of();
    }
    if (rawPayload.length < 8) {
      log.warn(
          "Ignoring truncated CustomHudOffsets payload for characterId={} bytes={}",
          characterId,
          rawPayload.length);
      return List.of();
    }
    if (hasFramedMapHeader(rawPayload)) {
      return decodeFramedMap(rawPayload, characterId);
    }
    List<Map<String, Object>> legacySingle = decodeSingleEntry(rawPayload, 0);
    if (legacySingle.isEmpty()) {
      log.warn(
          "Ignoring malformed CustomHudOffsets payload for characterId={} bytes={}",
          characterId,
          rawPayload.length);
    }
    return legacySingle;
  }

  static byte[] extractRawMapPayload(Object candidate) {
    if (!(candidate instanceof List<?> list) || list.size() != 1) {
      return null;
    }
    if (!(list.get(0) instanceof Map<?, ?> entry) || !entry.containsKey(RAW_MAP_PAYLOAD_KEY)) {
      return null;
    }
    Object raw = entry.get(RAW_MAP_PAYLOAD_KEY);
    if (entry.size() != 1 || !(raw instanceof byte[] bytes) || !isValidFramedMap(bytes)) {
      throw new IllegalArgumentException("Invalid CustomHudOffsets RawMapPayload");
    }
    return bytes;
  }

  static boolean isValidFramedMap(byte[] raw) {
    if (raw == null || raw.length < 8 + MIN_ENTRY_BYTES || raw.length > MAX_PAYLOAD_BYTES) {
      return false;
    }
    if (!hasFramedMapHeader(raw)) {
      return false;
    }
    long count = readU32(raw, 4);
    if (count < 1L || count > MAX_ENTRIES) {
      return false;
    }
    return validateEntries(raw, (int) count);
  }

  private static List<Map<String, Object>> decodeFramedMap(byte[] raw, long characterId) {
    long count = readU32(raw, 4);
    if (count == 0L) {
      if (raw.length == 8) {
        return List.of();
      }
      log.warn(
          "Ignoring CustomHudOffsets empty map with trailing bytes for characterId={} bytes={}",
          characterId,
          raw.length);
      return List.of();
    }
    if (count == 1L) {
      List<Map<String, Object>> single = decodeSingleEntry(raw, 8);
      if (single.isEmpty()) {
        log.warn(
            "Ignoring malformed single-entry CustomHudOffsets for characterId={} bytes={}",
            characterId,
            raw.length);
      }
      return single;
    }
    if (count > MAX_ENTRIES || !validateEntries(raw, (int) count)) {
      log.warn(
          "Ignoring invalid multi-entry CustomHudOffsets for characterId={} count={} bytes={}",
          characterId,
          count,
          raw.length);
      return List.of();
    }
    return List.of(
        RoleAppearanceValues.m(RAW_MAP_PAYLOAD_KEY, Arrays.copyOf(raw, raw.length)));
  }

  private static boolean validateEntries(byte[] raw, int count) {
    long minTotalBytes = 8L + (long) count * MIN_ENTRY_BYTES;
    if (raw.length < minTotalBytes) {
      return false;
    }
    int firstValueStart = validateEntry0Prefix(raw, 8);
    if (firstValueStart < 0) {
      return false;
    }
    int searchFrom = firstValueStart + 1 + 4;
    for (int i = 1; i < count; i++) {
      int headerPos = findEntryHeader(raw, searchFrom, i);
      if (headerPos < 0) {
        return false;
      }
      searchFrom = headerPos + 4 + 1 + 4;
    }
    return true;
  }

  private static int validateEntry0Prefix(byte[] raw, int offset) {
    if (offset + 6 > raw.length) {
      return -1;
    }
    int codeUnits = readU16(raw, offset);
    long keyEndLong = (long) offset + 2L + (long) codeUnits * 2L;
    if (codeUnits < 1 || keyEndLong + 5L > raw.length) {
      return -1;
    }
    int keyEnd = (int) keyEndLong;
    if (!hasValidUtf16Key(raw, offset + 2, keyEnd)) {
      return -1;
    }
    int itemTag = NativeWireCodec.hash("item_second_0");
    if (readU16(raw, keyEnd) != itemTag || readU16(raw, keyEnd + 2) != VALUE_TYPE_TAG) {
      return -1;
    }
    return keyEnd + 4;
  }

  private static int findEntryHeader(byte[] raw, int searchFrom, int index) {
    int itemTag = NativeWireCodec.hash("item_second_" + index);
    int limit = raw.length - 5;
    for (int pos = searchFrom; pos <= limit; pos++) {
      if (raw[pos - 2] == 0
          && raw[pos - 1] == 0
          && readU16(raw, pos) == itemTag
          && readU16(raw, pos + 2) == VALUE_TYPE_TAG) {
        return pos;
      }
    }
    return -1;
  }

  private static List<Map<String, Object>> decodeSingleEntry(byte[] raw, int offset) {
    int valueStart = validateEntry0Prefix(raw, offset);
    if (valueStart < 0) {
      return List.of();
    }
    int codeUnits = readU16(raw, offset);
    String key = new String(raw, offset + 2, (codeUnits - 1) * 2, StandardCharsets.UTF_16LE);
    byte[] valueBytes = Arrays.copyOfRange(raw, valueStart, raw.length);
    return List.of(RoleAppearanceValues.m("Key", key, "RawValue", valueBytes));
  }

  private static boolean hasValidUtf16Key(byte[] raw, int start, int keyEnd) {
    if (raw[keyEnd - 2] != 0 || raw[keyEnd - 1] != 0) {
      return false;
    }
    for (int pos = start; pos < keyEnd - 2; pos += 2) {
      if (raw[pos] == 0 && raw[pos + 1] == 0) {
        return false;
      }
    }
    return true;
  }

  private static boolean hasFramedMapHeader(byte[] raw) {
    return readU16(raw, 0) == MAP_FIELD_TAG && readU16(raw, 2) == MAP_TYPE_TAG;
  }

  private static int readU16(byte[] buf, int off) {
    return (buf[off] & 0xFF) | ((buf[off + 1] & 0xFF) << 8);
  }

  private static long readU32(byte[] buf, int off) {
    return (buf[off] & 0xFFL)
        | ((buf[off + 1] & 0xFFL) << 8)
        | ((buf[off + 2] & 0xFFL) << 16)
        | ((buf[off + 3] & 0xFFL) << 24);
  }
}

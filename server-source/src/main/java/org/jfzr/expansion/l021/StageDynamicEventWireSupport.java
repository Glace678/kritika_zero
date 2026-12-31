/* 【模块职责】为 StageDynamicEventPushCodec 提供容器型 S2C 协议（0xDF84/0x761C/0x7EAE）的底层二进制读写辅助。
 * 【上游入口与下游输出】仅由同包 StageDynamicEventPushCodec 调用；复用 PacketReader/PacketWriter 与 P12BinaryWireCodec。
 * 【线程模型与不变量】无状态包内私有纯工具类，线程安全；严格校验 tag16、type16、元素上限与尾部零残余字节。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更容器解析后须运行 L021TimeAttackGuardTest、L021HiddenWavePushTest 与 L021CodecWireParityTest。
 */

package org.jfzr.expansion.l021;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.expansion.l021.StageDynamicEventPushCodec.CompressedPopStageInfos;
import org.jfzr.expansion.l021.StageDynamicEventPushCodec.PopStageClose;
import org.jfzr.expansion.l021.StageDynamicEventPushCodec.PopStageSchedule;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.P12BinaryWireCodec.FieldSpec;
import org.jfzr.protocol.P12BinaryWireCodec.S2cSchema;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;

final class StageDynamicEventWireSupport {
  static final int LZMA_PROP_COUNT = 5;
  private static final int MAX_CONTAINER_ITEMS = 65535;
  private static final int MAP_TAG_OVERHEAD = 4;

  private StageDynamicEventWireSupport() {}

  static Packet encodePopStageClose(PopStageClose payload) {
    Map<String, String> currentMap =
        payload == null || payload.currentPopStages() == null
            ? Collections.emptyMap()
            : payload.currentPopStages();
    List<String> closedList =
        payload == null || payload.closedPopStages() == null
            ? Collections.emptyList()
            : payload.closedPopStages();
    validateContainerSize(currentMap.size(), "CurrentPopStageList");
    validateContainerSize(closedList.size(), "ClosedPopStageList");

    PacketWriter writer = new PacketWriter();
    writer
        .u16(StageDynamicEventPushCodec.TAG_CURRENT_POP_STAGE_LIST)
        .u16(StageDynamicEventPushCodec.TAG_MAP_TYPE)
        .u32(currentMap.size());
    for (Map.Entry<String, String> entry : currentMap.entrySet()) {
      writer.bytes(RoleListBuilder.wstr(safeString(entry.getKey())));
      writer.bytes(RoleListBuilder.wstr(safeString(entry.getValue())));
    }
    writer
        .u16(StageDynamicEventPushCodec.TAG_CLOSED_POP_STAGE_LIST)
        .u16(StageDynamicEventPushCodec.TAG_ARRAY_TYPE)
        .u32(closedList.size());
    for (String stageId : closedList) {
      writer.bytes(RoleListBuilder.wstr(safeString(stageId)));
    }
    return new Packet(StageDynamicEventPushCodec.OP_POP_STAGE_CLOSE, writer.toByteArray());
  }

  static PopStageClose decodePopStageClose(byte[] body) {
    PacketReader reader = new PacketReader(body);
    int currentCount =
        readContainerCount(
            reader,
            StageDynamicEventPushCodec.TAG_CURRENT_POP_STAGE_LIST,
            StageDynamicEventPushCodec.TAG_MAP_TYPE);
    LinkedHashMap<String, String> currentMap = new LinkedHashMap<>(currentCount * 2);
    for (int index = 0; index < currentCount; index++) {
      currentMap.put(readWideString(reader), readWideString(reader));
    }
    int closedCount =
        readContainerCount(
            reader,
            StageDynamicEventPushCodec.TAG_CLOSED_POP_STAGE_LIST,
            StageDynamicEventPushCodec.TAG_ARRAY_TYPE);
    List<String> closedList = new ArrayList<>(closedCount);
    for (int index = 0; index < closedCount; index++) {
      closedList.add(readWideString(reader));
    }
    requireFullyConsumed(reader, StageDynamicEventPushCodec.OP_POP_STAGE_CLOSE);
    return new PopStageClose(
        Collections.unmodifiableMap(currentMap), Collections.unmodifiableList(closedList));
  }

  static PopStageSchedule decodePopStageSchedule(
      byte[] body,
      int keyByteSize,
      int valByteSize,
      boolean hasKeyType16,
      boolean hasValType16) {
    if (keyByteSize < 0 || valByteSize < 0) {
      throw new IllegalArgumentException("Map element byte sizes must be non-negative");
    }
    S2cSchema schema = requireSchema(StageDynamicEventPushCodec.OP_POP_STAGE_SCHEDULE);
    PacketReader reader = new PacketReader(body);
    List<Map.Entry<byte[], byte[]>> starts =
        readMapEntries(
            reader, schema.fields().get(0), keyByteSize, valByteSize, hasKeyType16, hasValType16);
    List<Map.Entry<byte[], byte[]>> ends =
        readMapEntries(
            reader, schema.fields().get(1), keyByteSize, valByteSize, hasKeyType16, hasValType16);
    requireFullyConsumed(reader, StageDynamicEventPushCodec.OP_POP_STAGE_SCHEDULE);
    int keyType = hasKeyType16 ? 1 : 0;
    int valType = hasValType16 ? 1 : 0;
    return new PopStageSchedule(
        ContainerPayload.mapOf(starts, keyType, valType),
        ContainerPayload.mapOf(ends, keyType, valType));
  }

  static CompressedPopStageInfos decodeSetPopStageInfos(byte[] body) {
    S2cSchema schema = requireSchema(StageDynamicEventPushCodec.OP_SET_POP_STAGE_INFOS);
    FieldSpec structField = schema.fields().get(0);
    FieldSpec bufferField = schema.fields().get(1);
    PacketReader reader = new PacketReader(body);
    if (reader.u16() != structField.tag16() || reader.u16() != structField.type16()) {
      throw new IllegalArgumentException(
          "0x7EAE CompressedSetPopStageInfos struct header mismatch");
    }
    if (reader.u16() != bufferField.tag16()
        || reader.u16() != P12BinaryWireCodec.ARRAY_TYPE_TAG) {
      throw new IllegalArgumentException("0x7EAE Buffer array header mismatch");
    }
    int bufferLen = validateCount(reader.u32(), reader.remaining(), 1);
    byte[] buffer = reader.bytes(bufferLen);
    int compressSize = (int) reader.u32();
    int uncompressSize = (int) reader.u32();
    byte[] props = new byte[LZMA_PROP_COUNT];
    for (int index = 0; index < LZMA_PROP_COUNT; index++) {
      props[index] = (byte) reader.u8();
    }
    requireFullyConsumed(reader, StageDynamicEventPushCodec.OP_SET_POP_STAGE_INFOS);
    return new CompressedPopStageInfos(buffer, compressSize, uncompressSize, props);
  }

  static Packet encodeCreateNpc(StageDynamicEventPushCodec.CreateNpcSpec spec) {
    Map<String, Object> values = new LinkedHashMap<>(24);
    values.put("NpcId", safeString(spec.npcId()));
    values.put("TeamId", safeString(spec.teamId()));
    values.put("DefaultActionId", safeString(spec.defaultActionId()));
    values.put("LocationId", safeString(spec.locationId()));
    values.put("Serial", spec.serial());
    values.put("OwnerSerial", spec.ownerSerial());
    values.put("Hp", spec.hp());
    values.put("MaxHp", spec.maxHp());
    values.put("Level", spec.level());
    values.put("Position", new float[] {spec.posX(), spec.posZ()});
    values.put("Direction", new float[] {0.0F, 0.0F, 1.0F});
    values.put("Scale", new float[] {1.0F, 1.0F, 1.0F});
    values.put("DropItemWhenDie", true);
    values.put("GiveExpWhenDie", true);
    values.put("IsIntrusionNpcDropItem", spec.intrusionDropItem());
    return P12BinaryWireCodec.encodeS2c(StageDynamicEventPushCodec.OP_CREATE_NPC, values);
  }

  static List<byte[]> splitSingleBytes(byte[] raw) {
    if (raw.length == 0) {
      return List.of();
    }
    List<byte[]> items = new ArrayList<>(raw.length);
    for (byte value : raw) {
      items.add(new byte[] {value});
    }
    return items;
  }

  static byte[] normalizeLzmaProperties(byte[] props) {
    if (props == null || props.length == 0) {
      return new byte[LZMA_PROP_COUNT];
    }
    if (props.length != LZMA_PROP_COUNT) {
      throw new IllegalArgumentException("LZMA properties must have exactly 5 bytes");
    }
    return props.clone();
  }

  static void requireUnsigned32(long value, String fieldName) {
    if (value < 0L || value > 0xFFFFFFFFL) {
      throw new IllegalArgumentException(fieldName + " out of u32 range: " + value);
    }
  }

  static void requireEmptyBody(byte[] body, int opcode) {
    if (body != null && body.length > 0) {
      throw new IllegalArgumentException(
          "Expected empty body for opcode 0x"
              + Integer.toHexString(opcode)
              + " but got "
              + body.length
              + " bytes");
    }
  }

  static String safeString(String text) {
    return text == null ? "" : text;
  }

  private static List<Map.Entry<byte[], byte[]>> readMapEntries(
      PacketReader reader,
      FieldSpec field,
      int keyByteSize,
      int valByteSize,
      boolean hasKeyType16,
      boolean hasValType16) {
    if (reader.u16() != field.tag16() || reader.u16() != P12BinaryWireCodec.MAP_TYPE_TAG) {
      throw new IllegalArgumentException("Map header mismatch for " + field.name());
    }
    int overhead = 0;
    if (hasKeyType16) {
      overhead += MAP_TAG_OVERHEAD;
    }
    if (hasValType16) {
      overhead += MAP_TAG_OVERHEAD;
    }
    int count =
        validateCount(reader.u32(), reader.remaining(), keyByteSize + valByteSize + overhead);
    List<Map.Entry<byte[], byte[]>> entries = new ArrayList<>(count);
    for (int index = 0; index < count; index++) {
      if (hasKeyType16) {
        verifyTag(reader.u16(), P12BinaryWireCodec.mapKeyTag16(index), "map key", index);
        reader.u16();
      }
      byte[] key = reader.bytes(keyByteSize);
      if (hasValType16) {
        verifyTag(reader.u16(), P12BinaryWireCodec.mapValueTag16(index), "map value", index);
        reader.u16();
      }
      byte[] val = reader.bytes(valByteSize);
      entries.add(Map.entry(key, val));
    }
    return List.copyOf(entries);
  }

  private static String readWideString(PacketReader reader) {
    int codeUnits = reader.u16();
    if (codeUnits < 1 || codeUnits * 2 > reader.remaining()) {
      throw new IllegalArgumentException("Invalid wide string code unit count: " + codeUnits);
    }
    byte[] raw = reader.bytes(codeUnits * 2);
    if (raw[raw.length - 1] != 0 || raw[raw.length - 2] != 0) {
      throw new IllegalArgumentException("Unterminated wide string payload");
    }
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  private static int readContainerCount(PacketReader reader, int expectedTag, int expectedType) {
    int actualTag = reader.u16();
    int actualType = reader.u16();
    if (actualTag != expectedTag || actualType != expectedType) {
      throw new IllegalArgumentException(
          "Container header mismatch: tag=" + actualTag + " type=" + actualType);
    }
    long count = reader.u32();
    if (count < 0L || count > MAX_CONTAINER_ITEMS) {
      throw new IllegalArgumentException("Container count out of bounds: " + count);
    }
    return (int) count;
  }

  private static void verifyTag(int actual, int expected, String label, int index) {
    if (actual != expected) {
      throw new IllegalArgumentException(
          "Mismatch " + label + " tag at index " + index + ": " + actual + " != " + expected);
    }
  }

  private static int validateCount(long count, int remaining, int minBytesPerItem) {
    if (count < 0L || count > MAX_CONTAINER_ITEMS) {
      throw new IllegalArgumentException("Container count out of bounds: " + count);
    }
    if (minBytesPerItem > 0 && count * (long) minBytesPerItem > remaining) {
      throw new IllegalArgumentException("Container count exceeds remaining bytes: " + count);
    }
    return (int) count;
  }

  private static void validateContainerSize(int size, String name) {
    if (size < 0 || size > MAX_CONTAINER_ITEMS) {
      throw new IllegalArgumentException(name + " size out of bounds: " + size);
    }
  }

  private static void requireFullyConsumed(PacketReader reader, int opcode) {
    if (reader.remaining() != 0) {
      throw new IllegalArgumentException(
          "Unread trailing bytes remaining="
              + reader.remaining()
              + " op=0x"
              + Integer.toHexString(opcode));
    }
  }

  private static S2cSchema requireSchema(int opcode) {
    S2cSchema schema = P12BinaryWireCodec.s2cSchema(opcode);
    if (schema == null) {
      throw new IllegalStateException("Missing P12 S2C catalog schema for opcode: " + opcode);
    }
    return schema;
  }
}

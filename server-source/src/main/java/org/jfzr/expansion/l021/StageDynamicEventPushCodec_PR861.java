/* 【模块职责】严格对表 p12_s2c_catalog.tsv 实现副本隐藏波次与乱入 6 项 S2C 协议的逐字节编解码。
 * 【上游入口与下游输出】由 HiddenWaveWarningScheduler 与副本波次扩展调用，复用 P12BinaryWireCodec 输出标准 Packet。
 * 【线程模型与不变量】无状态纯静态编解码工具；严格保持原版字段顺序、tag16 与 type16，不篡改既有 opcode。
 * 【安全修改指南（供人类与轻量 AI 阅读）】任何字段变动必须先核对 p12_s2c_catalog.tsv，再运行 L021HiddenWavePushTest。
 */

package org.jfzr.expansion.l021;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.P12BinaryWireCodec.FieldSpec;
import org.jfzr.protocol.P12BinaryWireCodec.S2cSchema;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;

public final class StageDynamicEventPushCodec_PR861 {
  public static final int OP_SYNC_MONSTER_WAVE_INFO = 0x08F3;
  public static final int OP_CREATE_NPC = 0x6D54;
  public static final int OP_POP_STAGE_SCHEDULE = 0x761C;
  public static final int OP_SET_POP_STAGE_INFOS = 0x7EAE;
  public static final int OP_SUMMON_NPC_BY_ITEM = 0xD66C;
  public static final int OP_NOTIFY_INTRUSION = 0x1DFB;

  private static final int LZMA_PROP_COUNT = 5;
  private static final int MAX_CONTAINER_ITEMS = 65535;
  private static final int MAP_TAG_OVERHEAD = 4;

  private StageDynamicEventPushCodec_PR861() {}

  public record MonsterWaveInfo(long topPoint, long lastPoint, long lastPlayedDate) {}

  public record PopStageSchedule(
      ContainerPayload startPopStageList, ContainerPayload endPopStageList) {
    public static PopStageSchedule empty() {
      return new PopStageSchedule(
          ContainerPayload.mapOf(List.of()), ContainerPayload.mapOf(List.of()));
    }
  }

  public record CompressedPopStageInfos(
      byte[] buffer, int compressSize, int uncompressSize, byte[] properties) {
    public CompressedPopStageInfos {
      buffer = buffer == null ? new byte[0] : buffer.clone();
      properties = normalizeProperties(properties);
    }

    @Override
    public byte[] buffer() {
      return buffer.clone();
    }

    @Override
    public byte[] properties() {
      return properties.clone();
    }
  }

  public record SummonNpcByItem(
      int result,
      long remainingChallengeCount,
      long reviveLimitCount,
      String playerId,
      String npcId) {}

  public record IntrusionNotice(int intrusionIdHash) {}

  public record CreateNpcSpec(
      String npcId,
      String teamId,
      String defaultActionId,
      String locationId,
      int serial,
      int ownerSerial,
      long hp,
      long maxHp,
      int level,
      float posX,
      float posZ,
      boolean intrusionDropItem) {}

  public static Packet encodeSyncMonsterWaveInfo(MonsterWaveInfo info) {
    Objects.requireNonNull(info, "MonsterWaveInfo must not be null");
    requireUnsigned32(info.topPoint(), "TopPoint");
    requireUnsigned32(info.lastPoint(), "LastPoint");
    Map<String, Object> values = new LinkedHashMap<>(4);
    values.put("TopPoint", info.topPoint());
    values.put("LastPoint", info.lastPoint());
    values.put("LastPlayedDate", info.lastPlayedDate());
    return P12BinaryWireCodec.encodeS2c(OP_SYNC_MONSTER_WAVE_INFO, values);
  }

  public static Packet encodePopStageSchedule(PopStageSchedule schedule) {
    Objects.requireNonNull(schedule, "PopStageSchedule must not be null");
    Map<String, Object> values = new LinkedHashMap<>(4);
    if (schedule.startPopStageList() != null) {
      values.put("StartPopStageList", schedule.startPopStageList());
    }
    if (schedule.endPopStageList() != null) {
      values.put("EndPopStageList", schedule.endPopStageList());
    }
    return P12BinaryWireCodec.encodeS2c(OP_POP_STAGE_SCHEDULE, values);
  }

  public static Packet encodeSetPopStageInfos(CompressedPopStageInfos infos) {
    Objects.requireNonNull(infos, "CompressedPopStageInfos must not be null");
    byte[] rawBuffer = infos.buffer();
    byte[] props = infos.properties();
    Map<String, Object> values = new LinkedHashMap<>(12);
    values.put("Buffer", ContainerPayload.arrayOf(splitSingleBytes(rawBuffer), 0));
    values.put("CompressSize", infos.compressSize());
    values.put("UncompressSize", infos.uncompressSize());
    values.put("Propertices0", Byte.toUnsignedInt(props[0]));
    values.put("Propertices1", Byte.toUnsignedInt(props[1]));
    values.put("Propertices2", Byte.toUnsignedInt(props[2]));
    values.put("Propertices3", Byte.toUnsignedInt(props[3]));
    values.put("Propertices4", Byte.toUnsignedInt(props[4]));
    return P12BinaryWireCodec.encodeS2c(OP_SET_POP_STAGE_INFOS, values);
  }

  public static Packet encodeSummonNpcByItem(SummonNpcByItem summon) {
    Objects.requireNonNull(summon, "SummonNpcByItem must not be null");
    requireUnsigned32(summon.remainingChallengeCount(), "RemainingChallengeCount");
    requireUnsigned32(summon.reviveLimitCount(), "NpcSummonStageReviveLimitCount");
    Map<String, Object> values = new LinkedHashMap<>(8);
    values.put("Result", summon.result());
    values.put("RemainingChallengeCount", summon.remainingChallengeCount());
    values.put("NpcSummonStageReviveLimitCount", summon.reviveLimitCount());
    values.put("PlayerId", summon.playerId() == null ? "" : summon.playerId());
    values.put("NpcId", summon.npcId() == null ? "" : summon.npcId());
    return P12BinaryWireCodec.encodeS2c(OP_SUMMON_NPC_BY_ITEM, values);
  }

  public static Packet encodeNotifyIntrusion(IntrusionNotice notice) {
    Objects.requireNonNull(notice, "IntrusionNotice must not be null");
    return P12BinaryWireCodec.encodeS2c(
        OP_NOTIFY_INTRUSION, Map.of("IntrusionIdHash", notice.intrusionIdHash()));
  }

  public static Packet encodeCreateNpc(CreateNpcSpec spec) {
    Objects.requireNonNull(spec, "CreateNpcSpec must not be null");
    Map<String, Object> values = new LinkedHashMap<>(24);
    values.put("NpcId", spec.npcId() == null ? "" : spec.npcId());
    values.put("TeamId", spec.teamId() == null ? "" : spec.teamId());
    values.put("DefaultActionId", spec.defaultActionId() == null ? "" : spec.defaultActionId());
    values.put("LocationId", spec.locationId() == null ? "" : spec.locationId());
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
    return P12BinaryWireCodec.encodeS2c(OP_CREATE_NPC, values);
  }

  public static PopStageSchedule decodePopStageSchedule(
      byte[] body,
      int keyByteSize,
      int valByteSize,
      boolean hasKeyType16,
      boolean hasValType16) {
    if (keyByteSize < 0 || valByteSize < 0) {
      throw new IllegalArgumentException("Map element byte sizes must be non-negative");
    }
    S2cSchema schema = requireSchema(OP_POP_STAGE_SCHEDULE);
    PacketReader reader = new PacketReader(body);
    List<Map.Entry<byte[], byte[]>> starts =
        readMapEntries(
            reader, schema.fields().get(0), keyByteSize, valByteSize, hasKeyType16, hasValType16);
    List<Map.Entry<byte[], byte[]>> ends =
        readMapEntries(
            reader, schema.fields().get(1), keyByteSize, valByteSize, hasKeyType16, hasValType16);
    requireFullyConsumed(reader, OP_POP_STAGE_SCHEDULE);
    int keyType = hasKeyType16 ? 1 : 0;
    int valType = hasValType16 ? 1 : 0;
    return new PopStageSchedule(
        ContainerPayload.mapOf(starts, keyType, valType),
        ContainerPayload.mapOf(ends, keyType, valType));
  }

  public static CompressedPopStageInfos decodeSetPopStageInfos(byte[] body) {
    S2cSchema schema = requireSchema(OP_SET_POP_STAGE_INFOS);
    FieldSpec structField = schema.fields().get(0);
    FieldSpec bufferField = schema.fields().get(1);
    PacketReader reader = new PacketReader(body);
    if (reader.u16() != structField.tag16() || reader.u16() != structField.type16()) {
      throw new IllegalArgumentException("0x7EAE CompressedSetPopStageInfos struct header mismatch");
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
    requireFullyConsumed(reader, OP_SET_POP_STAGE_INFOS);
    return new CompressedPopStageInfos(buffer, compressSize, uncompressSize, props);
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
    int count = validateCount(reader.u32(), reader.remaining(), keyByteSize + valByteSize + overhead);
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

  private static void requireFullyConsumed(PacketReader reader, int opcode) {
    if (reader.remaining() != 0) {
      throw new IllegalArgumentException(
          "Unread trailing bytes remaining=" + reader.remaining() + " op=" + opcode);
    }
  }

  private static S2cSchema requireSchema(int opcode) {
    S2cSchema schema = P12BinaryWireCodec.s2cSchema(opcode);
    if (schema == null) {
      throw new IllegalStateException("Missing P12 S2C catalog schema for opcode: " + opcode);
    }
    return schema;
  }

  private static List<byte[]> splitSingleBytes(byte[] raw) {
    if (raw.length == 0) {
      return List.of();
    }
    List<byte[]> items = new ArrayList<>(raw.length);
    for (byte value : raw) {
      items.add(new byte[] {value});
    }
    return items;
  }

  private static byte[] normalizeProperties(byte[] props) {
    if (props == null || props.length == 0) {
      return new byte[LZMA_PROP_COUNT];
    }
    if (props.length != LZMA_PROP_COUNT) {
      throw new IllegalArgumentException("LZMA properties must have exactly 5 bytes");
    }
    return props.clone();
  }

  private static void requireUnsigned32(long value, String fieldName) {
    if (value < 0L || value > 0xFFFFFFFFL) {
      throw new IllegalArgumentException(fieldName + " out of u32 range: " + value);
    }
  }
}

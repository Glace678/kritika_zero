/* 【模块职责】编码 L021 Boss 阶段与隐藏波次的原版 S2C；不同事件有各自的字段布局。
 * 【上游入口与下游输出】BossPhaseStateMachine 组装事件载荷调用本类；底层委托 P12BinaryWireCodec 与 P12ConditionalS2cCodec。
 * 【线程模型与不变量】无状态纯工具类，线程安全；各项 opcode 与字段布局严格对齐 p12_s2c_catalog.tsv。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更任何字段顺序或标签后必须运行 L021BossPhaseLockTest 和 L021HiddenWavePushTest 回读。
 */

package org.jfzr.expansion.l021;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Map;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.P12BinaryWireCodec.FieldSpec;
import org.jfzr.protocol.P12BinaryWireCodec.S2cSchema;
import org.jfzr.protocol.P12ConditionalS2cCodec;
import org.jfzr.protocol.P12ConditionalS2cCodec.BuffDurationEntry;
import org.jfzr.protocol.P12ConditionalS2cCodec.ChangeBuffDurationData;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;

public final class StageDynamicEventPushCodec {
  /** {@code 0x7E6B} (32363) RaidSystem::AddRaidPatternBuffs — AddPatternBuffs|array|44531|14652. */
  public static final int OP_ADD_RAID_PATTERN_BUFFS = 0x7E6B;
  /** {@code 0x3105} (12549) RaidSystem::UpdateRaidStageState — StageId, ChangeStageState, StageStateStartTime. */
  public static final int OP_UPDATE_RAID_STAGE_STATE = 0x3105;
  /** {@code 0x79D9} (31193) StageSystem::NotifyFailBuffIgnored — EMPTY. */
  public static final int OP_NOTIFY_FAIL_BUFF_IGNORED = 0x79D9;
  /** {@code 0x3D5E} (15710) StageSystem::SectorClear — GotHitCountInSector, QuestMoviePath, isGainFirstClearReward. */
  public static final int OP_SECTOR_CLEAR = 0x3D5E;
  /** {@code 0x43D1} (17361) StageSystem::EnableWarpGate — Result|i32. */
  public static final int OP_ENABLE_WARP_GATE = 0x43D1;
  /** {@code 0x6009} (24585) StageSystem::OnSetStepLevelStage — Id|wstring. */
  public static final int OP_ON_SET_STEP_LEVEL_STAGE = 0x6009;
  /** {@code 0x7E42} (32322) BuffSystem::ChangeBuffDuration — ActorSerial, BuffDurationDatas|array|42018|14652. */
  public static final int OP_CHANGE_BUFF_DURATION = P12ConditionalS2cCodec.OP_CHANGE_BUFF_DURATION;

  static final int TYPE_RAID_PATTERN_BUFF = OpcodeHash.hash16("AddRaidPatternBuffs::PatternBuff");
  static final int PATTERN_BUFF_ELEMENT_BYTES = 16;

  private StageDynamicEventPushCodec() {}

  /** Typed element payload for {@code 0x7E6B AddRaidPatternBuffs} (outer array tags match catalog). */
  public record RaidPatternBuffEntry(
      int actorSerial, int buffIdHash, int stacks, float durationSec) {}

  public record RaidStageStateData(
      String stageId, int changeStageState, long stageStateStartTime) {}

  public record SectorClearData(
      int gotHitCountInSector, String questMoviePath, boolean gainFirstClearReward) {}

  public record EnableWarpGateData(int result) {}

  public record StepLevelStageData(String id) {}

  public static Packet encodeAddRaidPatternBuffs(List<RaidPatternBuffEntry> entries) {
    List<RaidPatternBuffEntry> safe = entries == null ? List.of() : entries;
    List<byte[]> items = new ArrayList<>(safe.size());
    for (RaidPatternBuffEntry entry : safe) {
      PacketWriter writer = new PacketWriter();
      writer.u32(Integer.toUnsignedLong(entry.actorSerial()));
      writer.u32(Integer.toUnsignedLong(entry.buffIdHash()));
      writer.u32(Integer.toUnsignedLong(entry.stacks()));
      writer.f32(Math.max(0.0F, entry.durationSec()));
      items.add(writer.toByteArray());
    }
    ContainerPayload payload = ContainerPayload.arrayOf(items, TYPE_RAID_PATTERN_BUFF);
    return P12BinaryWireCodec.encodeS2c(
        OP_ADD_RAID_PATTERN_BUFFS, Map.of("AddPatternBuffs", payload));
  }

  public static List<RaidPatternBuffEntry> decodeAddRaidPatternBuffs(byte[] body) {
    List<byte[]> rawItems =
        P12BinaryWireCodec.decodeFixedArrayS2c(
            OP_ADD_RAID_PATTERN_BUFFS, body, PATTERN_BUFF_ELEMENT_BYTES, true);
    List<RaidPatternBuffEntry> entries = new ArrayList<>(rawItems.size());
    for (byte[] item : rawItems) {
      PacketReader reader = new PacketReader(item);
      int actorSerial = (int) reader.u32();
      int buffIdHash = (int) reader.u32();
      int stacks = (int) reader.u32();
      float durationSec = Float.intBitsToFloat((int) reader.u32());
      entries.add(new RaidPatternBuffEntry(actorSerial, buffIdHash, stacks, durationSec));
    }
    return List.copyOf(entries);
  }

  public static Packet encodeUpdateRaidStageState(
      String stageId, int changeStageState, long stageStateStartTime) {
    String normalizedStageId = stageId == null ? "" : stageId;
    return P12BinaryWireCodec.encodeS2c(
        OP_UPDATE_RAID_STAGE_STATE,
        Map.of(
            "StageId", normalizedStageId,
            "ChangeStageState", Integer.toUnsignedLong(changeStageState),
            "StageStateStartTime", stageStateStartTime));
  }

  public static RaidStageStateData decodeUpdateRaidStageState(byte[] body) {
    Map<String, Object> decoded =
        P12BinaryWireCodec.decodeS2c(OP_UPDATE_RAID_STAGE_STATE, body);
    String stageId = (String) decoded.get("StageId");
    int state = ((Number) decoded.get("ChangeStageState")).intValue();
    long startTime = ((Number) decoded.get("StageStateStartTime")).longValue();
    return new RaidStageStateData(stageId, state, startTime);
  }

  public static Packet encodeNotifyFailBuffIgnored() {
    return P12BinaryWireCodec.encodeS2c(OP_NOTIFY_FAIL_BUFF_IGNORED, Map.of());
  }

  public static void decodeNotifyFailBuffIgnored(byte[] body) {
    Map<String, Object> decoded =
        P12BinaryWireCodec.decodeS2c(OP_NOTIFY_FAIL_BUFF_IGNORED, body);
    if (!decoded.isEmpty()) {
      throw new IllegalArgumentException(
          "Expected empty NotifyFailBuffIgnored payload, got fields=" + decoded.size());
    }
  }

  public static Packet encodeSectorClear(
      int gotHitCountInSector, String questMoviePath, boolean gainFirstClearReward) {
    String normalizedPath = questMoviePath == null ? "" : questMoviePath;
    return P12BinaryWireCodec.encodeS2c(
        OP_SECTOR_CLEAR,
        Map.of(
            "GotHitCountInSector", Integer.toUnsignedLong(gotHitCountInSector),
            "QuestMoviePath", normalizedPath,
            "isGainFirstClearReward", gainFirstClearReward));
  }

  public static SectorClearData decodeSectorClear(byte[] body) {
    Map<String, Object> decoded = P12BinaryWireCodec.decodeS2c(OP_SECTOR_CLEAR, body);
    int hitCount = ((Number) decoded.get("GotHitCountInSector")).intValue();
    String moviePath = (String) decoded.get("QuestMoviePath");
    boolean firstClear = Boolean.TRUE.equals(decoded.get("isGainFirstClearReward"));
    return new SectorClearData(hitCount, moviePath, firstClear);
  }

  public static Packet encodeEnableWarpGate(int result) {
    return P12BinaryWireCodec.encodeS2c(
        OP_ENABLE_WARP_GATE, Map.of("Result", Integer.toUnsignedLong(result)));
  }

  public static EnableWarpGateData decodeEnableWarpGate(byte[] body) {
    Map<String, Object> decoded = P12BinaryWireCodec.decodeS2c(OP_ENABLE_WARP_GATE, body);
    int result = ((Number) decoded.get("Result")).intValue();
    return new EnableWarpGateData(result);
  }

  public static Packet encodeOnSetStepLevelStage(String stepLevelId) {
    String normalizedId = stepLevelId == null ? "" : stepLevelId;
    return P12BinaryWireCodec.encodeS2c(
        OP_ON_SET_STEP_LEVEL_STAGE, Map.of("Id", normalizedId));
  }

  public static StepLevelStageData decodeOnSetStepLevelStage(byte[] body) {
    Map<String, Object> decoded = P12BinaryWireCodec.decodeS2c(OP_ON_SET_STEP_LEVEL_STAGE, body);
    return new StepLevelStageData((String) decoded.get("Id"));
  }

  public static Packet encodeChangeBuffDuration(
      int actorSerial, List<BuffDurationEntry> entries) {
    List<BuffDurationEntry> safe = entries == null ? List.of() : entries;
    return P12ConditionalS2cCodec.encodeChangeBuffDuration(
        new ChangeBuffDurationData(actorSerial, safe));
  }

  public static ChangeBuffDurationData decodeChangeBuffDuration(byte[] body) {
    return P12ConditionalS2cCodec.decodeChangeBuffDuration(body);
  }

  // Hidden wave, summoned NPC and stage schedule packets.
  public static final int OP_SYNC_MONSTER_WAVE_INFO = 0x08F3;
  public static final int OP_CREATE_NPC = 0x6D54;
  public static final int OP_POP_STAGE_SCHEDULE = 0x761C;
  public static final int OP_SET_POP_STAGE_INFOS = 0x7EAE;
  public static final int OP_SUMMON_NPC_BY_ITEM = 0xD66C;
  public static final int OP_NOTIFY_INTRUSION = 0x1DFB;

  private static final int LZMA_PROP_COUNT = 5;
  private static final int MAX_CONTAINER_ITEMS = 65535;
  private static final int MAP_TAG_OVERHEAD = 4;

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
    var fields = requireSchema(OP_SET_POP_STAGE_INFOS).fields();
    var struct = fields.get(0);
    var buffer = fields.get(1);
    if (infos.buffer.length > MAX_CONTAINER_ITEMS) {
      throw new IllegalArgumentException("Buffer exceeds 65535 items: " + infos.buffer.length);
    }
    // This array has one untagged byte per item, so its contents are already in wire order.
    var writer = new PacketWriter();
    writer.u16(struct.tag16()).u16(struct.type16());
    writer.u16(buffer.tag16()).u16(P12BinaryWireCodec.ARRAY_TYPE_TAG);
    writer.u32(infos.buffer.length).bytes(infos.buffer);
    writer.u32(infos.compressSize).u32(infos.uncompressSize).bytes(infos.properties);
    return new Packet(OP_SET_POP_STAGE_INFOS, writer.toByteArray());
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
    byte[] props = reader.bytes(LZMA_PROP_COUNT);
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

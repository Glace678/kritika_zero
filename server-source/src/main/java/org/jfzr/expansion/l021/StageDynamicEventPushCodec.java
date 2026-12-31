/* 【模块职责】作为 L021 全部 18 项原版 S2C 推帧与 Apple::DateTime 换算的唯一权威编解码器。
 * 【上游入口与下游输出】BossPhaseStateMachine、AuthoritativeTimeAttackController、HiddenWaveWarningScheduler 与 RoomReconnectSnapshot 统一调用本类。
 * 【线程模型与不变量】无状态纯静态工具类，线程安全；18 项 opcode、tag16、type16 与字段序 100% 忠于 p12_s2c_catalog.tsv。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更任何字段或标签后须运行全量 L021*Test 与 L021CodecWireParityTest。
 */

package org.jfzr.expansion.l021;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.P12ConditionalS2cCodec;
import org.jfzr.protocol.P12ConditionalS2cCodec.BuffDurationEntry;
import org.jfzr.protocol.P12ConditionalS2cCodec.ChangeBuffDurationData;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;

/**
 * Single authoritative S2C wire codec for all 18 L021 dynamic stage/boss/time-attack/hidden-wave
 * opcodes defined in {@code p12_s2c_catalog.tsv}.
 */
public final class StageDynamicEventPushCodec {
  // --- Boss Phase & Stage Dynamic Events (7) ---
  public static final int OP_ADD_RAID_PATTERN_BUFFS = 0x7E6B;
  public static final int OP_UPDATE_RAID_STAGE_STATE = 0x3105;
  public static final int OP_NOTIFY_FAIL_BUFF_IGNORED = 0x79D9;
  public static final int OP_SECTOR_CLEAR = 0x3D5E;
  public static final int OP_ENABLE_WARP_GATE = 0x43D1;
  public static final int OP_ON_SET_STEP_LEVEL_STAGE = 0x6009;
  public static final int OP_CHANGE_BUFF_DURATION = P12ConditionalS2cCodec.OP_CHANGE_BUFF_DURATION;

  // --- Time Attack & DPS (5) ---
  public static final int OP_ON_SPECIAL_TIME_ATTACK_CHANGE = 0x2EB7;
  public static final int OP_START_GUILD_TIME_RECORD = 0xE25C;
  public static final int OP_RESET_GUILD_TIME_RECORD = 0xF51E;
  public static final int OP_POP_STAGE_CLOSE = 0xDF84;
  public static final int OP_DPS_STAGE_INFOS_CHANGE = 0x4719;

  // --- Hidden Wave & Intrusion (6) ---
  public static final int OP_SYNC_MONSTER_WAVE_INFO = 0x08F3;
  public static final int OP_CREATE_NPC = 0x6D54;
  public static final int OP_POP_STAGE_SCHEDULE = 0x761C;
  public static final int OP_SET_POP_STAGE_INFOS = 0x7EAE;
  public static final int OP_SUMMON_NPC_BY_ITEM = 0xD66C;
  public static final int OP_NOTIFY_INTRUSION = 0x1DFB;

  public static final int TAG_END_TIME = 21771;
  public static final int TAG_COMPLETED_TIME = 46619;
  public static final int TAG_DATETIME_TYPE = P12BinaryWireCodec.DATETIME_TYPE_TAG;
  public static final int TAG_CURRENT_POP_STAGE_LIST = 46887;
  public static final int TAG_MAP_TYPE = P12BinaryWireCodec.MAP_TYPE_TAG;
  public static final int TAG_CLOSED_POP_STAGE_LIST = 63833;
  public static final int TAG_ARRAY_TYPE = P12BinaryWireCodec.ARRAY_TYPE_TAG;

  static final int TYPE_RAID_PATTERN_BUFF = OpcodeHash.hash16("AddRaidPatternBuffs::PatternBuff");
  static final int PATTERN_BUFF_ELEMENT_BYTES = 16;

  private static final long APPLE_EPOCH_SECONDS =
      LocalDate.of(1400, 1, 1).atStartOfDay().toEpochSecond(ZoneOffset.UTC);

  private StageDynamicEventPushCodec() {}

  public record RaidPatternBuffEntry(
      int actorSerial, int buffIdHash, int stacks, float durationSec) {}

  public record RaidStageStateData(
      String stageId, int changeStageState, long stageStateStartTime) {}

  public record SectorClearData(
      int gotHitCountInSector, String questMoviePath, boolean gainFirstClearReward) {}

  public record EnableWarpGateData(int result) {}

  public record StepLevelStageData(String id) {}

  public record SpecialTimeAttackChange(
      String timeAttackId,
      int changeType,
      long spentFatigue,
      boolean complete,
      boolean reward,
      long endTimeMicros,
      long completedTimeMicros) {}

  public record PopStageClose(
      Map<String, String> currentPopStages, List<String> closedPopStages) {}

  public record DpsStageInfo(String stageId, long dpsPoint) {}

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
      properties = StageDynamicEventWireSupport.normalizeLzmaProperties(properties);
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

  /** Converts UTC epoch milliseconds to Apple::DateTime microseconds since 1400-01-01T00:00:00Z. */
  public static long toAppleDateTimeMicros(long epochMillis) {
    if (epochMillis <= 0L) {
      return 0L;
    }
    Instant instant = Instant.ofEpochMilli(epochMillis);
    long secondsSince1400 = Math.subtractExact(instant.getEpochSecond(), APPLE_EPOCH_SECONDS);
    return Math.addExact(
        Math.multiplyExact(secondsSince1400, 1_000_000L), instant.getNano() / 1_000L);
  }

  // ==================== 1..7: Boss Phase & Stage Dynamic Events ====================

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
    return P12BinaryWireCodec.encodeS2c(
        OP_UPDATE_RAID_STAGE_STATE,
        Map.of(
            "StageId", StageDynamicEventWireSupport.safeString(stageId),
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
    return P12BinaryWireCodec.encodeS2c(
        OP_SECTOR_CLEAR,
        Map.of(
            "GotHitCountInSector", Integer.toUnsignedLong(gotHitCountInSector),
            "QuestMoviePath", StageDynamicEventWireSupport.safeString(questMoviePath),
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
    return new EnableWarpGateData(((Number) decoded.get("Result")).intValue());
  }

  public static Packet encodeOnSetStepLevelStage(String stepLevelId) {
    return P12BinaryWireCodec.encodeS2c(
        OP_ON_SET_STEP_LEVEL_STAGE,
        Map.of("Id", StageDynamicEventWireSupport.safeString(stepLevelId)));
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

  // ==================== 8..12: Time Attack & DPS ====================

  public static Packet encodeSpecialTimeAttackChange(SpecialTimeAttackChange payload) {
    if (payload == null) {
      throw new IllegalArgumentException("SpecialTimeAttackChange payload must not be null");
    }
    StageDynamicEventWireSupport.requireUnsigned32(payload.spentFatigue(), "spentFatigue");
    Map<String, Object> values = new LinkedHashMap<>(8);
    values.put("TimeAttackId", StageDynamicEventWireSupport.safeString(payload.timeAttackId()));
    values.put("ChangeType", Integer.toUnsignedLong(payload.changeType()));
    values.put("SpentFatigue", payload.spentFatigue());
    values.put("IsComplete", payload.complete());
    values.put("IsReward", payload.reward());
    values.put("EndTime", payload.endTimeMicros());
    values.put("CompletedTime", payload.completedTimeMicros());
    return P12BinaryWireCodec.encodeS2c(OP_ON_SPECIAL_TIME_ATTACK_CHANGE, values);
  }

  public static SpecialTimeAttackChange decodeSpecialTimeAttackChange(byte[] body) {
    Map<String, Object> decoded =
        P12BinaryWireCodec.decodeS2c(OP_ON_SPECIAL_TIME_ATTACK_CHANGE, body);
    return new SpecialTimeAttackChange(
        (String) decoded.get("TimeAttackId"),
        ((Number) decoded.get("ChangeType")).intValue(),
        ((Number) decoded.get("SpentFatigue")).longValue(),
        Boolean.TRUE.equals(decoded.get("IsComplete")),
        Boolean.TRUE.equals(decoded.get("IsReward")),
        ((Number) decoded.get("EndTime")).longValue(),
        ((Number) decoded.get("CompletedTime")).longValue());
  }

  public static Packet encodeStartGuildTimeRecord() {
    return P12BinaryWireCodec.encodeS2c(OP_START_GUILD_TIME_RECORD, Map.of());
  }

  public static void decodeStartGuildTimeRecord(byte[] body) {
    StageDynamicEventWireSupport.requireEmptyBody(body, OP_START_GUILD_TIME_RECORD);
  }

  public static Packet encodeResetGuildTimeRecord() {
    return P12BinaryWireCodec.encodeS2c(OP_RESET_GUILD_TIME_RECORD, Map.of());
  }

  public static void decodeResetGuildTimeRecord(byte[] body) {
    StageDynamicEventWireSupport.requireEmptyBody(body, OP_RESET_GUILD_TIME_RECORD);
  }

  public static Packet encodePopStageClose(PopStageClose payload) {
    return StageDynamicEventWireSupport.encodePopStageClose(payload);
  }

  public static PopStageClose decodePopStageClose(byte[] body) {
    return StageDynamicEventWireSupport.decodePopStageClose(body);
  }

  public static Packet encodeDpsStageInfosChange(DpsStageInfo payload) {
    if (payload == null) {
      throw new IllegalArgumentException("DpsStageInfo payload must not be null");
    }
    return P12BinaryWireCodec.encodeS2c(
        OP_DPS_STAGE_INFOS_CHANGE,
        Map.of(
            "StageId", StageDynamicEventWireSupport.safeString(payload.stageId()),
            "DpsPoint", payload.dpsPoint()));
  }

  public static DpsStageInfo decodeDpsStageInfosChange(byte[] body) {
    Map<String, Object> decoded = P12BinaryWireCodec.decodeS2c(OP_DPS_STAGE_INFOS_CHANGE, body);
    return new DpsStageInfo(
        (String) decoded.get("StageId"), ((Number) decoded.get("DpsPoint")).longValue());
  }

  // ==================== 13..18: Hidden Wave & Intrusion ====================

  public static Packet encodeSyncMonsterWaveInfo(MonsterWaveInfo info) {
    Objects.requireNonNull(info, "MonsterWaveInfo must not be null");
    StageDynamicEventWireSupport.requireUnsigned32(info.topPoint(), "TopPoint");
    StageDynamicEventWireSupport.requireUnsigned32(info.lastPoint(), "LastPoint");
    Map<String, Object> values = new LinkedHashMap<>(4);
    values.put("TopPoint", info.topPoint());
    values.put("LastPoint", info.lastPoint());
    values.put("LastPlayedDate", info.lastPlayedDate());
    return P12BinaryWireCodec.encodeS2c(OP_SYNC_MONSTER_WAVE_INFO, values);
  }

  public static MonsterWaveInfo decodeSyncMonsterWaveInfo(byte[] body) {
    Map<String, Object> decoded = P12BinaryWireCodec.decodeS2c(OP_SYNC_MONSTER_WAVE_INFO, body);
    return new MonsterWaveInfo(
        ((Number) decoded.get("TopPoint")).longValue(),
        ((Number) decoded.get("LastPoint")).longValue(),
        ((Number) decoded.get("LastPlayedDate")).longValue());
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

  public static PopStageSchedule decodePopStageSchedule(
      byte[] body,
      int keyByteSize,
      int valByteSize,
      boolean hasKeyType16,
      boolean hasValType16) {
    return StageDynamicEventWireSupport.decodePopStageSchedule(
        body, keyByteSize, valByteSize, hasKeyType16, hasValType16);
  }

  public static Packet encodeSetPopStageInfos(CompressedPopStageInfos infos) {
    Objects.requireNonNull(infos, "CompressedPopStageInfos must not be null");
    byte[] rawBuffer = infos.buffer();
    byte[] props = infos.properties();
    Map<String, Object> values = new LinkedHashMap<>(12);
    values.put(
        "Buffer",
        ContainerPayload.arrayOf(StageDynamicEventWireSupport.splitSingleBytes(rawBuffer), 0));
    values.put("CompressSize", infos.compressSize());
    values.put("UncompressSize", infos.uncompressSize());
    values.put("Propertices0", Byte.toUnsignedInt(props[0]));
    values.put("Propertices1", Byte.toUnsignedInt(props[1]));
    values.put("Propertices2", Byte.toUnsignedInt(props[2]));
    values.put("Propertices3", Byte.toUnsignedInt(props[3]));
    values.put("Propertices4", Byte.toUnsignedInt(props[4]));
    return P12BinaryWireCodec.encodeS2c(OP_SET_POP_STAGE_INFOS, values);
  }

  public static CompressedPopStageInfos decodeSetPopStageInfos(byte[] body) {
    return StageDynamicEventWireSupport.decodeSetPopStageInfos(body);
  }

  public static Packet encodeSummonNpcByItem(SummonNpcByItem summon) {
    Objects.requireNonNull(summon, "SummonNpcByItem must not be null");
    StageDynamicEventWireSupport.requireUnsigned32(
        summon.remainingChallengeCount(), "RemainingChallengeCount");
    StageDynamicEventWireSupport.requireUnsigned32(
        summon.reviveLimitCount(), "NpcSummonStageReviveLimitCount");
    Map<String, Object> values = new LinkedHashMap<>(8);
    values.put("Result", summon.result());
    values.put("RemainingChallengeCount", summon.remainingChallengeCount());
    values.put("NpcSummonStageReviveLimitCount", summon.reviveLimitCount());
    values.put("PlayerId", StageDynamicEventWireSupport.safeString(summon.playerId()));
    values.put("NpcId", StageDynamicEventWireSupport.safeString(summon.npcId()));
    return P12BinaryWireCodec.encodeS2c(OP_SUMMON_NPC_BY_ITEM, values);
  }

  public static Packet encodeNotifyIntrusion(IntrusionNotice notice) {
    Objects.requireNonNull(notice, "IntrusionNotice must not be null");
    return P12BinaryWireCodec.encodeS2c(
        OP_NOTIFY_INTRUSION, Map.of("IntrusionIdHash", notice.intrusionIdHash()));
  }

  public static Packet encodeCreateNpc(CreateNpcSpec spec) {
    Objects.requireNonNull(spec, "CreateNpcSpec must not be null");
    return StageDynamicEventWireSupport.encodeCreateNpc(spec);
  }
}

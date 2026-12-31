/* 【模块职责】为 L021 Boss 阶段锁血与动态事件提供 7 项原版 S2C 推帧的统一编解码入口。
 * 【上游入口与下游输出】BossPhaseStateMachine 组装事件载荷调用本类；底层委托 P12BinaryWireCodec 与 P12ConditionalS2cCodec。
 * 【线程模型与不变量】无状态纯工具类，线程安全；全部 7 项 opcode 与字段布局严格对齐 p12_s2c_catalog.tsv。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更任何字段顺序或标签后必须运行 L021BossPhaseLockTest 逐字节回读校验。
 */

package org.jfzr.expansion.l021;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
 * Unified S2C wire codec for the 7 Boss phase and stage dynamic event opcodes defined in
 * {@code p12_s2c_catalog.tsv}: {@code 0x7E6B}, {@code 0x3105}, {@code 0x79D9}, {@code 0x3D5E},
 * {@code 0x43D1}, {@code 0x6009}, and {@code 0x7E42}.
 */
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
}

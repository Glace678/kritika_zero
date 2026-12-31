// 【模块职责】组装并经由单一权威 StageDynamicEventPushCodec 编码队员断线重连进房时按序补发的房间战局快照。
// 【上游入口与下游输出】RoomDynamicPushBus.onMemberRejoin 调用本类输出 0x3105/0x7E6B/0x2EB7/0x7E42/0x08F3 协议帧；编码全量委派至 StageDynamicEventPushCodec。
// 【线程模型与不变量】所有快照视图 record 不可变；编码顺序固定且所有 date_time 经 toAppleDateTimeMicros 转换，未完成竞速 CompletedTime 恒为 0。
// 【安全修改指南（供人类与轻量 AI 阅读）】严禁在本类自建 Packet 编码器；改动后须运行 L021RoomIsolationAndReconnectTest 与 L021CodecWireParityTest。

package org.jfzr.expansion.l021;

import java.util.ArrayList;
import java.util.List;
import org.jfzr.expansion.l021.StageDynamicEventPushCodec.MonsterWaveInfo;
import org.jfzr.expansion.l021.StageDynamicEventPushCodec.RaidPatternBuffEntry;
import org.jfzr.expansion.l021.StageDynamicEventPushCodec.SpecialTimeAttackChange;
import org.jfzr.protocol.P12ConditionalS2cCodec;
import org.jfzr.protocol.Packet;

/**
 * Immutable room-scoped reconnect snapshot bridging Boss phase state, time-attack countdown,
 * active buff durations, and pending hidden-wave warnings into ordered S2C protocol packets
 * strictly via {@link StageDynamicEventPushCodec}.
 */
public final class RoomReconnectSnapshot {
  public static final int OP_SYNC_MONSTER_WAVE_INFO =
      StageDynamicEventPushCodec.OP_SYNC_MONSTER_WAVE_INFO;
  public static final int OP_SPECIAL_TIME_ATTACK_CHANGE =
      StageDynamicEventPushCodec.OP_ON_SPECIAL_TIME_ATTACK_CHANGE;
  public static final int OP_UPDATE_RAID_STAGE_STATE =
      StageDynamicEventPushCodec.OP_UPDATE_RAID_STAGE_STATE;
  public static final int OP_CREATE_NPC = StageDynamicEventPushCodec.OP_CREATE_NPC;
  public static final int OP_CHANGE_BUFF_DURATION =
      StageDynamicEventPushCodec.OP_CHANGE_BUFF_DURATION;
  public static final int OP_ADD_RAID_PATTERN_BUFFS =
      StageDynamicEventPushCodec.OP_ADD_RAID_PATTERN_BUFFS;
  public static final int OP_POP_STAGE_CLOSE = StageDynamicEventPushCodec.OP_POP_STAGE_CLOSE;

  @FunctionalInterface
  public interface StateProvider {
    RoomReconnectSnapshot capture(String roomInstanceId);
  }

  /**
   * Snapshot view of {@code BossPhaseStateMachine} state for reconnect recovery.
   */
  public record BossPhaseView(
      String stageId,
      int phaseState,
      long phaseStartTimeMs,
      boolean invincible,
      boolean broken,
      List<RaidPatternBuffEntry> patternBuffs) {
    public BossPhaseView {
      stageId = stageId == null ? "" : stageId;
      patternBuffs = patternBuffs == null ? List.of() : List.copyOf(patternBuffs);
    }
  }

  /**
   * Snapshot view of {@code AuthoritativeTimeAttackController} countdown state.
   * Explicitly separates {@code completed}, {@code endTimeMs}, and {@code completedTimeMs}
   * (always {@code 0L} when incomplete).
   */
  public record TimeAttackView(
      String timeAttackId,
      int changeType,
      long spentFatigue,
      long endTimeMs,
      long completedTimeMs,
      boolean completed,
      boolean rewarded) {
    public TimeAttackView {
      timeAttackId = timeAttackId == null ? "" : timeAttackId;
      if (spentFatigue < 0L || spentFatigue > 0xFFFFFFFFL) {
        throw new IllegalArgumentException("spentFatigue out of u32 range: " + spentFatigue);
      }
      if (endTimeMs < 0L || completedTimeMs < 0L) {
        throw new IllegalArgumentException("endTimeMs and completedTimeMs must be >= 0");
      }
      if (!completed) {
        completedTimeMs = 0L;
      }
    }
  }

  /**
   * Snapshot view of {@code HiddenWaveWarningScheduler} pending warning state.
   */
  public record HiddenWaveWarningView(
      boolean pending, long topPoint, long lastPoint, long lastPlayedDateMs) {
    public HiddenWaveWarningView {
      if (topPoint < 0L || lastPoint < 0L) {
        throw new IllegalArgumentException("topPoint and lastPoint must be >= 0");
      }
    }
  }

  private final String roomInstanceId;
  private final BossPhaseView bossPhase;
  private final TimeAttackView timeAttack;
  private final List<P12ConditionalS2cCodec.ChangeBuffDurationData> activeBuffs;
  private final HiddenWaveWarningView hiddenWaveWarning;

  public RoomReconnectSnapshot(
      String roomInstanceId,
      BossPhaseView bossPhase,
      TimeAttackView timeAttack,
      List<P12ConditionalS2cCodec.ChangeBuffDurationData> activeBuffs,
      HiddenWaveWarningView hiddenWaveWarning) {
    if (roomInstanceId == null || roomInstanceId.isBlank()) {
      throw new IllegalArgumentException("roomInstanceId must not be null or blank");
    }
    this.roomInstanceId = roomInstanceId;
    this.bossPhase = bossPhase;
    this.timeAttack = timeAttack;
    this.activeBuffs = activeBuffs == null ? List.of() : List.copyOf(activeBuffs);
    this.hiddenWaveWarning = hiddenWaveWarning;
  }

  public String roomInstanceId() {
    return roomInstanceId;
  }

  public BossPhaseView bossPhase() {
    return bossPhase;
  }

  public TimeAttackView timeAttack() {
    return timeAttack;
  }

  public List<P12ConditionalS2cCodec.ChangeBuffDurationData> activeBuffs() {
    return activeBuffs;
  }

  public HiddenWaveWarningView hiddenWaveWarning() {
    return hiddenWaveWarning;
  }

  /**
   * Encodes all present snapshot sections in strict deterministic recovery order:
   * {@code 0x3105 -> 0x7E6B -> 0x2EB7 -> 0x7E42* -> 0x08F3}.
   */
  public List<Packet> encodeOrderedFrames() {
    List<Packet> frames = new ArrayList<>();
    if (bossPhase != null) {
      long startTimeMicros =
          StageDynamicEventPushCodec.toAppleDateTimeMicros(bossPhase.phaseStartTimeMs());
      frames.add(
          StageDynamicEventPushCodec.encodeUpdateRaidStageState(
              bossPhase.stageId(), bossPhase.phaseState(), startTimeMicros));
      if (!bossPhase.patternBuffs().isEmpty()) {
        frames.add(
            StageDynamicEventPushCodec.encodeAddRaidPatternBuffs(bossPhase.patternBuffs()));
      }
    }
    if (timeAttack != null) {
      long endTimeMicros =
          StageDynamicEventPushCodec.toAppleDateTimeMicros(timeAttack.endTimeMs());
      long completedTimeMicros =
          timeAttack.completed()
              ? StageDynamicEventPushCodec.toAppleDateTimeMicros(timeAttack.completedTimeMs())
              : 0L;
      frames.add(
          StageDynamicEventPushCodec.encodeSpecialTimeAttackChange(
              new SpecialTimeAttackChange(
                  timeAttack.timeAttackId(),
                  timeAttack.changeType(),
                  timeAttack.spentFatigue(),
                  timeAttack.completed(),
                  timeAttack.rewarded(),
                  endTimeMicros,
                  completedTimeMicros)));
    }
    for (P12ConditionalS2cCodec.ChangeBuffDurationData buffData : activeBuffs) {
      if (buffData != null && !buffData.entries().isEmpty()) {
        frames.add(
            StageDynamicEventPushCodec.encodeChangeBuffDuration(
                buffData.actorSerial(), buffData.entries()));
      }
    }
    if (hiddenWaveWarning != null && hiddenWaveWarning.pending()) {
      long lastPlayedMicros =
          StageDynamicEventPushCodec.toAppleDateTimeMicros(hiddenWaveWarning.lastPlayedDateMs());
      frames.add(
          StageDynamicEventPushCodec.encodeSyncMonsterWaveInfo(
              new MonsterWaveInfo(
                  hiddenWaveWarning.topPoint(),
                  hiddenWaveWarning.lastPoint(),
                  lastPlayedMicros)));
    }
    return List.copyOf(frames);
  }
}

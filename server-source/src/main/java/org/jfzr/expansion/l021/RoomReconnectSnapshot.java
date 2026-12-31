// 【模块职责】组装并编码队员断线重连进房时按序补发的房间战局快照（Boss 阶段、模式 Buff、竞速倒计时、激活 Buff 与待触发隐藏波次预警）。
// 【上游入口与下游输出】RoomDynamicPushBus.onMemberRejoin 调用本类编码 0x3105/0x7E6B/0x2EB7/0x7E42/0x08F3 协议帧；数据来自外部状态机快照提供器。
// 【线程模型与不变量】所有快照视图 record 不可变；编码顺序固定且由房间派发锁串行化，保证不与实时事件交错乱序。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整快照帧顺序或字段映射后须运行 L021RoomIsolationAndReconnectTest 验证回读一致。

package org.jfzr.expansion.l021;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12ConditionalS2cCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;

/**
 * Immutable room-scoped reconnect snapshot bridging Boss phase state, time-attack countdown,
 * active buff durations, and pending hidden-wave warnings into ordered S2C protocol packets.
 */
public final class RoomReconnectSnapshot {
  public static final int OP_SYNC_MONSTER_WAVE_INFO = 0x08F3;
  public static final int OP_SPECIAL_TIME_ATTACK_CHANGE = 0x2EB7;
  public static final int OP_UPDATE_RAID_STAGE_STATE = 0x3105;
  public static final int OP_CREATE_NPC = 0x6D54;
  public static final int OP_CHANGE_BUFF_DURATION = P12ConditionalS2cCodec.OP_CHANGE_BUFF_DURATION;
  public static final int OP_ADD_RAID_PATTERN_BUFFS = 0x7E6B;
  public static final int OP_POP_STAGE_CLOSE = 0xDF84;

  private static final int PATTERN_BUFF_TAG = 44531;
  private static final int FLAG_INVINCIBLE_MARKER = 0x7E6B0001;
  private static final int FLAG_BROKEN_MARKER = 0x7E6B0002;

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
      List<Integer> patternBuffHashes) {
    public BossPhaseView {
      stageId = stageId == null ? "" : stageId;
      patternBuffHashes = patternBuffHashes == null ? List.of() : List.copyOf(patternBuffHashes);
    }
  }

  /**
   * Snapshot view of {@code AuthoritativeTimeAttackController} countdown state.
   */
  public record TimeAttackView(
      String timeAttackId,
      int changeType,
      long spentFatigue,
      long remainingSeconds,
      long endTimeMs,
      boolean completed,
      boolean rewarded) {
    public TimeAttackView {
      timeAttackId = timeAttackId == null ? "" : timeAttackId;
      if (spentFatigue < 0L || remainingSeconds < 0L) {
        throw new IllegalArgumentException("spentFatigue and remainingSeconds must be >= 0");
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
      frames.add(encodeBossPhaseFrame(bossPhase));
      Packet patternFrame = encodePatternBuffsFrame(bossPhase);
      if (patternFrame != null) {
        frames.add(patternFrame);
      }
    }
    if (timeAttack != null) {
      frames.add(encodeTimeAttackFrame(timeAttack));
    }
    for (P12ConditionalS2cCodec.ChangeBuffDurationData buffData : activeBuffs) {
      if (buffData != null && !buffData.entries().isEmpty()) {
        frames.add(P12ConditionalS2cCodec.encodeChangeBuffDuration(buffData));
      }
    }
    if (hiddenWaveWarning != null && hiddenWaveWarning.pending()) {
      frames.add(encodeHiddenWaveWarningFrame(hiddenWaveWarning));
    }
    return List.copyOf(frames);
  }

  public static Packet encodeBossPhaseFrame(BossPhaseView view) {
    Objects.requireNonNull(view, "BossPhaseView must not be null");
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("StageId", view.stageId());
    fields.put("ChangeStageState", view.phaseState());
    fields.put("StageStateStartTime", view.phaseStartTimeMs());
    return P12BinaryWireCodec.encodeS2c(OP_UPDATE_RAID_STAGE_STATE, fields);
  }

  public static Packet encodePatternBuffsFrame(BossPhaseView view) {
    Objects.requireNonNull(view, "BossPhaseView must not be null");
    List<Integer> hashes = collectPatternHashes(view);
    if (hashes.isEmpty()) {
      return null;
    }
    List<byte[]> items = new ArrayList<>(hashes.size());
    for (int hash : hashes) {
      PacketWriter itemWriter = new PacketWriter();
      itemWriter.u32(Integer.toUnsignedLong(hash));
      items.add(itemWriter.toByteArray());
    }
    P12BinaryWireCodec.ContainerPayload payload =
        P12BinaryWireCodec.ContainerPayload.arrayOf(items, 0);
    return P12BinaryWireCodec.encodeS2c(
        OP_ADD_RAID_PATTERN_BUFFS, Map.of("AddPatternBuffs", payload));
  }

  public static Packet encodeTimeAttackFrame(TimeAttackView view) {
    Objects.requireNonNull(view, "TimeAttackView must not be null");
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("TimeAttackId", view.timeAttackId());
    fields.put("ChangeType", view.changeType());
    fields.put("SpentFatigue", view.spentFatigue());
    fields.put("IsComplete", view.completed());
    fields.put("IsReward", view.rewarded());
    fields.put("EndTime", view.endTimeMs());
    fields.put("CompletedTime", view.remainingSeconds());
    return P12BinaryWireCodec.encodeS2c(OP_SPECIAL_TIME_ATTACK_CHANGE, fields);
  }

  public static Packet encodeHiddenWaveWarningFrame(HiddenWaveWarningView view) {
    Objects.requireNonNull(view, "HiddenWaveWarningView must not be null");
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("TopPoint", view.topPoint());
    fields.put("LastPoint", view.lastPoint());
    fields.put("LastPlayedDate", view.lastPlayedDateMs());
    return P12BinaryWireCodec.encodeS2c(OP_SYNC_MONSTER_WAVE_INFO, fields);
  }

  /**
   * Decodes the scalar pattern buff hash array encoded by {@link #encodePatternBuffsFrame}.
   */
  public static List<Integer> decodePatternBuffHashes(byte[] body) {
    Objects.requireNonNull(body, "body must not be null");
    PacketReader reader = new PacketReader(body);
    int tag = reader.u16();
    int type = reader.u16();
    if (tag != PATTERN_BUFF_TAG || type != P12BinaryWireCodec.ARRAY_TYPE_TAG) {
      throw new IllegalArgumentException("Invalid 0x7E6B AddPatternBuffs header");
    }
    int count = (int) reader.u32();
    List<Integer> hashes = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      hashes.add((int) reader.u32());
    }
    return List.copyOf(hashes);
  }

  public static int invincibleMarkerHash() {
    return FLAG_INVINCIBLE_MARKER;
  }

  public static int brokenMarkerHash() {
    return FLAG_BROKEN_MARKER;
  }

  private static List<Integer> collectPatternHashes(BossPhaseView view) {
    List<Integer> hashes = new ArrayList<>(view.patternBuffHashes().size() + 2);
    if (view.invincible()) {
      hashes.add(FLAG_INVINCIBLE_MARKER);
    }
    if (view.broken()) {
      hashes.add(FLAG_BROKEN_MARKER);
    }
    hashes.addAll(view.patternBuffHashes());
    return hashes;
  }
}

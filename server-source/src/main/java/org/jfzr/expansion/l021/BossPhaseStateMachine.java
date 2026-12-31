/* 【模块职责】实现基于房间实例与 Boss 序列号的单调不可回退 Boss 阶段锁血与破防窗口状态机。
 * 【上游入口与下游输出】在伤害落地前与韧性破防边缘接入仲裁；输出截断后伤害与有序 S2C 推帧列表。
 * 【线程模型与不变量】实例锁保证单 Boss 阈值判断、置无敌标志与位图推进原子执行；阶段索引与位图永不回退。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更阈值、无敌时长或推帧顺序后须重跑 L021BossPhaseLockTest。
 */

package org.jfzr.expansion.l021;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.expansion.l021.RoomReconnectSnapshot.BossPhaseView;
import org.jfzr.expansion.l021.StageDynamicEventPushCodec.RaidPatternBuffEntry;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12ConditionalS2cCodec.BuffDurationEntry;
import org.jfzr.protocol.Packet;

/**
 * Monotonic, non-regressing Boss phase-lock and toughness-break state machine keyed by
 * {@code (roomInstanceId, bossSerial)}.
 */
public final class BossPhaseStateMachine {
  public static final double[] DEFAULT_THRESHOLDS = {0.70D, 0.40D, 0.15D};
  public static final long DEFAULT_INVINCIBLE_NANOS = 5_000_000_000L;
  public static final long DEFAULT_BREAK_WINDOW_NANOS = 4_000_000_000L;
  public static final int STAGE_STATE_PHASE_INVINCIBLE = 2;
  public static final int STAGE_STATE_TOUGHNESS_BROKEN = 3;

  private static final int MAX_PHASE_COUNT = 31;
  private static final int DEFAULT_BREAK_BUFF_SERIAL = 9021;
  private static final int DEFAULT_BREAK_BUFF_HASH =
      OpcodeHash.hash16("L021::BossToughnessBrokenVulnerable");

  public enum Outcome {
    APPLIED,
    PHASE_LOCKED,
    IGNORED
  }

  public record BossKey(long roomInstanceId, int bossSerial) {}

  public record PhaseConfig(
      double[] thresholds,
      long invincibleDurationNanos,
      String stageId,
      String stepLevelPrefix,
      int[] phaseBuffHashes) {
    public PhaseConfig {
      if (thresholds == null || thresholds.length == 0 || thresholds.length > MAX_PHASE_COUNT) {
        throw new IllegalArgumentException("Thresholds must contain 1..31 entries");
      }
      if (invincibleDurationNanos <= 0L) {
        throw new IllegalArgumentException("invincibleDurationNanos must be positive");
      }
      thresholds = Arrays.copyOf(thresholds, thresholds.length);
      validateThresholds(thresholds);
      stageId = stageId == null ? "" : stageId;
      stepLevelPrefix = stepLevelPrefix == null ? "BOSS_PHASE_" : stepLevelPrefix;
      phaseBuffHashes = buildBuffHashes(thresholds.length, phaseBuffHashes);
    }

    public static PhaseConfig defaults() {
      return new PhaseConfig(
          DEFAULT_THRESHOLDS, DEFAULT_INVINCIBLE_NANOS, "RAID_BOSS_STAGE", "BOSS_PHASE_", null);
    }

    public static PhaseConfig withThresholds(double... customThresholds) {
      return new PhaseConfig(
          customThresholds, DEFAULT_INVINCIBLE_NANOS, "RAID_BOSS_STAGE", "BOSS_PHASE_", null);
    }

    private static void validateThresholds(double[] values) {
      double previous = 1.0D;
      for (double ratio : values) {
        if (!Double.isFinite(ratio) || ratio <= 0.0D || ratio >= previous) {
          throw new IllegalArgumentException(
              "Thresholds must be strictly descending inside (0, 1)");
        }
        previous = ratio;
      }
    }

    private static int[] buildBuffHashes(int count, int[] supplied) {
      int[] resolved = new int[count];
      for (int index = 0; index < count; index++) {
        boolean hasSupplied = supplied != null && index < supplied.length && supplied[index] != 0;
        resolved[index] =
            hasSupplied
                ? supplied[index]
                : OpcodeHash.hash16("L021::BossPhasePatternBuff::" + (index + 1));
      }
      return resolved;
    }
  }

  public record DamageDecision(
      Outcome outcome,
      double appliedDamage,
      double resultingHp,
      boolean phaseTriggered,
      int triggeredPhaseIndex,
      int currentPhaseIndex,
      int triggeredPhaseMask,
      boolean invincible,
      long invincibleUntilNanos,
      List<Packet> frames) {}

  public record BreakWindowDecision(
      int bossSerial,
      int currentPhaseIndex,
      int triggeredPhaseMask,
      long toughnessBrokenUntilNanos,
      boolean vulnerable,
      List<Packet> frames) {}

  public record BossPhaseSnapshot(
      long roomInstanceId,
      int bossSerial,
      int currentPhaseIndex,
      int triggeredPhaseMask,
      long invincibleUntilNanos,
      long toughnessBrokenUntilNanos,
      boolean invincible,
      boolean toughnessBroken) {}

  private static final class BossState {
    int currentPhaseIndex;
    int triggeredPhaseMask;
    boolean invincibleActive;
    long invincibleUntilNanos;
    boolean breakActive;
    long toughnessBrokenUntilNanos;
    long lastStateStartNanos;

    boolean isInvincible(long nowNanos) {
      return invincibleActive && (invincibleUntilNanos - nowNanos) > 0L;
    }

    boolean isToughnessBroken(long nowNanos) {
      return breakActive && (toughnessBrokenUntilNanos - nowNanos) > 0L;
    }
  }

  private final long defaultRoomInstanceId;
  private final PhaseConfig config;
  private final Map<BossKey, BossState> states = new HashMap<>();
  private final Map<Long, Integer> lastBossByRoom = new HashMap<>();

  public static long roomKeyFor(String roomInstanceId) {
    if (roomInstanceId == null || roomInstanceId.isBlank()) {
      throw new IllegalArgumentException("roomInstanceId must not be null or blank");
    }
    long hash = 0xCBF29CE484222325L;
    for (int i = 0; i < roomInstanceId.length(); i++) {
      hash ^= roomInstanceId.charAt(i);
      hash *= 0x100000001B3L;
    }
    return hash;
  }

  public BossPhaseStateMachine() {
    this(0L, PhaseConfig.defaults());
  }

  public BossPhaseStateMachine(long roomInstanceId) {
    this(roomInstanceId, PhaseConfig.defaults());
  }

  public BossPhaseStateMachine(long roomInstanceId, PhaseConfig config) {
    this.defaultRoomInstanceId = roomInstanceId;
    this.config = Objects.requireNonNull(config, "config");
  }

  public synchronized DamageDecision evaluateIncomingDamage(
      int bossSerial, double currentHp, double maxHp, double incomingDamage, long nowNanos) {
    return evaluateIncomingDamage(
        defaultRoomInstanceId, bossSerial, currentHp, maxHp, incomingDamage, nowNanos);
  }

  public synchronized DamageDecision evaluateIncomingDamage(
      String roomInstanceId, int bossSerial, double currentHp, double maxHp,
      double incomingDamage, long nowNanos) {
    return evaluateIncomingDamage(
        roomKeyFor(roomInstanceId), bossSerial, currentHp, maxHp, incomingDamage, nowNanos);
  }

  public synchronized DamageDecision evaluateIncomingDamage(
      long roomInstanceId,
      int bossSerial,
      double currentHp,
      double maxHp,
      double incomingDamage,
      long nowNanos) {
    BossState state = stateFor(roomInstanceId, bossSerial);
    lastBossByRoom.put(roomInstanceId, bossSerial);
    if (state.isInvincible(nowNanos)) {
      return buildInvincibleIgnored(state, currentHp);
    }
    if (!isValidDamageInput(bossSerial, currentHp, maxHp, incomingDamage)) {
      return buildInvalidIgnored(state, currentHp);
    }
    int nextPhase = findNextUntriggeredPhase(state.triggeredPhaseMask);
    if (nextPhase >= 0) {
      double thresholdHp = maxHp * config.thresholds[nextPhase];
      if (currentHp - incomingDamage <= thresholdHp) {
        return lockPhaseAndEmitFrames(state, bossSerial, currentHp, thresholdHp, nextPhase, nowNanos);
      }
    }
    double applied = Math.min(currentHp, incomingDamage);
    double remaining = Math.max(0.0D, currentHp - applied);
    return new DamageDecision(
        Outcome.APPLIED,
        applied,
        remaining,
        false,
        -1,
        state.currentPhaseIndex,
        state.triggeredPhaseMask,
        false,
        state.invincibleUntilNanos,
        List.of());
  }

  public synchronized BreakWindowDecision onToughnessBroken(
      int bossSerial, long durationNanos, long nowNanos) {
    return onToughnessBroken(
        defaultRoomInstanceId,
        bossSerial,
        durationNanos,
        nowNanos,
        DEFAULT_BREAK_BUFF_SERIAL,
        DEFAULT_BREAK_BUFF_HASH);
  }

  public synchronized BreakWindowDecision onToughnessBroken(
      String roomInstanceId, int bossSerial, long durationNanos, long nowNanos) {
    return onToughnessBroken(
        roomKeyFor(roomInstanceId), bossSerial, durationNanos, nowNanos,
        DEFAULT_BREAK_BUFF_SERIAL, DEFAULT_BREAK_BUFF_HASH);
  }

  public synchronized BreakWindowDecision onToughnessBroken(
      long roomInstanceId,
      int bossSerial,
      long durationNanos,
      long nowNanos,
      int buffSerial,
      int buffIdHash) {
    long effectiveDuration = durationNanos > 0L ? durationNanos : DEFAULT_BREAK_WINDOW_NANOS;
    BossState state = stateFor(roomInstanceId, bossSerial);
    lastBossByRoom.put(roomInstanceId, bossSerial);
    long candidateUntil = nowNanos + effectiveDuration;
    if (!state.breakActive || (candidateUntil - state.toughnessBrokenUntilNanos) > 0L) {
      state.toughnessBrokenUntilNanos = candidateUntil;
    }
    state.breakActive = true;
    state.lastStateStartNanos = nowNanos;
    float durationSec = effectiveDuration / 1_000_000_000.0F;
    Packet buffDurationFrame =
        StageDynamicEventPushCodec.encodeChangeBuffDuration(
            bossSerial,
            List.of(new BuffDurationEntry(buffSerial, buffIdHash, 1, durationSec, durationSec)));
    Packet stageStateFrame =
        StageDynamicEventPushCodec.encodeUpdateRaidStageState(
            config.stageId, STAGE_STATE_TOUGHNESS_BROKEN, nowNanos);
    return new BreakWindowDecision(
        bossSerial,
        state.currentPhaseIndex,
        state.triggeredPhaseMask,
        state.toughnessBrokenUntilNanos,
        true,
        List.of(buffDurationFrame, stageStateFrame));
  }

  public synchronized BossPhaseSnapshot snapshot(int bossSerial, long nowNanos) {
    return snapshot(defaultRoomInstanceId, bossSerial, nowNanos);
  }

  public synchronized BossPhaseSnapshot snapshot(
      long roomInstanceId, int bossSerial, long nowNanos) {
    BossState state = states.get(new BossKey(roomInstanceId, bossSerial));
    if (state == null) {
      return new BossPhaseSnapshot(roomInstanceId, bossSerial, 0, 0, 0L, 0L, false, false);
    }
    return new BossPhaseSnapshot(
        roomInstanceId,
        bossSerial,
        state.currentPhaseIndex,
        state.triggeredPhaseMask,
        state.invincibleUntilNanos,
        state.toughnessBrokenUntilNanos,
        state.isInvincible(nowNanos),
        state.isToughnessBroken(nowNanos));
  }

  public synchronized BossPhaseSnapshot snapshot(
      String roomInstanceId, int bossSerial, long nowNanos) {
    return snapshot(roomKeyFor(roomInstanceId), bossSerial, nowNanos);
  }

  public synchronized BossPhaseView snapshotView(String roomInstanceId, long nowNanos) {
    return snapshotView(roomKeyFor(roomInstanceId), nowNanos);
  }

  public synchronized BossPhaseView snapshotView(long roomInstanceId, long nowNanos) {
    Integer bossSerial = lastBossByRoom.get(roomInstanceId);
    BossState state = bossSerial == null ? null : states.get(new BossKey(roomInstanceId, bossSerial));
    if (state == null) {
      return null;
    }
    boolean invincible = state.isInvincible(nowNanos);
    boolean broken = state.isToughnessBroken(nowNanos);
    int phaseState = invincible ? STAGE_STATE_PHASE_INVINCIBLE : state.currentPhaseIndex;
    if (!invincible && broken) {
      phaseState = STAGE_STATE_TOUGHNESS_BROKEN;
    }
    long startTimeMs = Math.max(0L, state.lastStateStartNanos / 1_000_000L);
    return new BossPhaseView(
        config.stageId(), phaseState, startTimeMs, invincible, broken, triggeredBuffHashes(state));
  }

  public synchronized void clearRoom(String roomInstanceId) {
    clearRoom(roomKeyFor(roomInstanceId));
  }

  public synchronized void clearRoom(long roomInstanceId) {
    states.keySet().removeIf(key -> key.roomInstanceId() == roomInstanceId);
    lastBossByRoom.remove(roomInstanceId);
  }

  private List<Integer> triggeredBuffHashes(BossState state) {
    List<Integer> hashes = new ArrayList<>(config.phaseBuffHashes.length);
    for (int index = 0; index < config.phaseBuffHashes.length; index++) {
      if ((state.triggeredPhaseMask & (1 << index)) != 0) {
        hashes.add(config.phaseBuffHashes[index]);
      }
    }
    return List.copyOf(hashes);
  }

  private BossState stateFor(long roomInstanceId, int bossSerial) {
    return states.computeIfAbsent(new BossKey(roomInstanceId, bossSerial), unused -> new BossState());
  }

  private boolean isValidDamageInput(
      int bossSerial, double currentHp, double maxHp, double incomingDamage) {
    return bossSerial > 0
        && Double.isFinite(currentHp)
        && Double.isFinite(maxHp)
        && Double.isFinite(incomingDamage)
        && maxHp > 0.0D
        && currentHp > 0.0D
        && incomingDamage > 0.0D;
  }

  private int findNextUntriggeredPhase(int triggeredMask) {
    for (int index = 0; index < config.thresholds.length; index++) {
      if ((triggeredMask & (1 << index)) == 0) {
        return index;
      }
    }
    return -1;
  }

  private DamageDecision lockPhaseAndEmitFrames(
      BossState state,
      int bossSerial,
      double currentHp,
      double thresholdHp,
      int phaseIndex,
      long nowNanos) {
    state.invincibleActive = true;
    state.invincibleUntilNanos = nowNanos + config.invincibleDurationNanos;
    state.lastStateStartNanos = nowNanos;
    state.triggeredPhaseMask |= (1 << phaseIndex);
    int nextPhaseNumber = phaseIndex + 1;
    if (nextPhaseNumber > state.currentPhaseIndex) {
      state.currentPhaseIndex = nextPhaseNumber;
    }
    double clampedHp = Math.min(currentHp, thresholdHp);
    double appliedDamage = Math.max(0.0D, currentHp - clampedHp);
    List<Packet> frames = buildPhaseTransitionFrames(bossSerial, phaseIndex, nowNanos);
    return new DamageDecision(
        Outcome.PHASE_LOCKED,
        appliedDamage,
        clampedHp,
        true,
        phaseIndex,
        state.currentPhaseIndex,
        state.triggeredPhaseMask,
        true,
        state.invincibleUntilNanos,
        frames);
  }

  private List<Packet> buildPhaseTransitionFrames(int bossSerial, int phaseIndex, long nowNanos) {
    float invincibleSec = config.invincibleDurationNanos / 1_000_000_000.0F;
    Packet failBuffIgnored = StageDynamicEventPushCodec.encodeNotifyFailBuffIgnored();
    Packet patternBuffs =
        StageDynamicEventPushCodec.encodeAddRaidPatternBuffs(
            List.of(
                new RaidPatternBuffEntry(
                    bossSerial, config.phaseBuffHashes[phaseIndex], 1, invincibleSec)));
    Packet raidStageState =
        StageDynamicEventPushCodec.encodeUpdateRaidStageState(
            config.stageId, STAGE_STATE_PHASE_INVINCIBLE, nowNanos);
    Packet stepLevelStage =
        StageDynamicEventPushCodec.encodeOnSetStepLevelStage(
            config.stepLevelPrefix + (phaseIndex + 1));
    return List.of(failBuffIgnored, patternBuffs, raidStageState, stepLevelStage);
  }

  private DamageDecision buildInvincibleIgnored(BossState state, double currentHp) {
    double safeHp = Double.isFinite(currentHp) ? Math.max(0.0D, currentHp) : 0.0D;
    return new DamageDecision(
        Outcome.IGNORED,
        0.0D,
        safeHp,
        false,
        -1,
        state.currentPhaseIndex,
        state.triggeredPhaseMask,
        true,
        state.invincibleUntilNanos,
        List.of(StageDynamicEventPushCodec.encodeNotifyFailBuffIgnored()));
  }

  private DamageDecision buildInvalidIgnored(BossState state, double currentHp) {
    double safeHp = Double.isFinite(currentHp) ? Math.max(0.0D, currentHp) : 0.0D;
    return new DamageDecision(
        Outcome.IGNORED,
        0.0D,
        safeHp,
        false,
        -1,
        state.currentPhaseIndex,
        state.triggeredPhaseMask,
        false,
        state.invincibleUntilNanos,
        List.of());
  }
}

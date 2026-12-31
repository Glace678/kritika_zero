/* 【模块职责】按剩余血量百分比追踪世界 Boss 严格单调递增的狂暴阶段（Phase 0/1/2/3）并发出不可变跃迁事件。
 * 【上游入口与下游输出】由 L017WorldBossLifecycleEngine 与 L017CombatDamageBridge 调用；输出 PhaseTransitionEvent 供广播与 Buff 挂钩。
 * 【线程模型与不变量】所有状态方法加锁同步；同一实例内阶段只升不降（>70%/<=70%/<=40%/<=15%），切换实例自动复位。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改阈值或倍率后运行 L017LifecycleStateMachineTest 验证单调性与多阈跨跃。
 */

package org.jfzr.expansion.l017;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

public final class L017EnragePhaseTracker {
  private static final long SAFE_MUL_LIMIT = Long.MAX_VALUE / 100L;

  public enum EnragePhase {
    PHASE_0(0, 100, 1.00, 1.00, "WB_NORMAL"),
    PHASE_1(1, 70, 1.15, 1.10, "WB_ENRAGE_PHASE_1"),
    PHASE_2(2, 40, 1.30, 1.20, "WB_ENRAGE_PHASE_2"),
    PHASE_3(3, 15, 1.50, 1.35, "WB_ENRAGE_PHASE_3");

    private final int phaseIndex;
    private final int thresholdPercent;
    private final double attackMultiplier;
    private final double speedMultiplier;
    private final String buffTag;

    EnragePhase(
        int phaseIndex,
        int thresholdPercent,
        double attackMultiplier,
        double speedMultiplier,
        String buffTag) {
      this.phaseIndex = phaseIndex;
      this.thresholdPercent = thresholdPercent;
      this.attackMultiplier = attackMultiplier;
      this.speedMultiplier = speedMultiplier;
      this.buffTag = buffTag;
    }

    public int phaseIndex() {
      return phaseIndex;
    }

    public int thresholdPercent() {
      return thresholdPercent;
    }

    public double attackMultiplier() {
      return attackMultiplier;
    }

    public double speedMultiplier() {
      return speedMultiplier;
    }

    public String buffTag() {
      return buffTag;
    }

    public static EnragePhase byIndex(int index) {
      return switch (index) {
        case 0 -> PHASE_0;
        case 1 -> PHASE_1;
        case 2 -> PHASE_2;
        case 3 -> PHASE_3;
        default -> throw new IllegalArgumentException("Unsupported enrage phase index: " + index);
      };
    }

    public static EnragePhase fromRemainingHp(long currentHp, long maxHp) {
      if (maxHp <= 0L) {
        throw new IllegalArgumentException("maxHp must be positive");
      }
      long clampedHp = Math.max(0L, Math.min(currentHp, maxHp));
      if (atOrBelowThreshold(clampedHp, maxHp, PHASE_3.thresholdPercent)) {
        return PHASE_3;
      }
      if (atOrBelowThreshold(clampedHp, maxHp, PHASE_2.thresholdPercent)) {
        return PHASE_2;
      }
      if (atOrBelowThreshold(clampedHp, maxHp, PHASE_1.thresholdPercent)) {
        return PHASE_1;
      }
      return PHASE_0;
    }

    private static boolean atOrBelowThreshold(long currentHp, long maxHp, int thresholdPercent) {
      if (maxHp <= SAFE_MUL_LIMIT) {
        return currentHp * 100L <= maxHp * thresholdPercent;
      }
      double ratio = ((double) currentHp * 100.0) / (double) maxHp;
      return ratio <= (double) thresholdPercent;
    }
  }

  public record PhaseTransitionEvent(
      long instanceId,
      EnragePhase previousPhase,
      EnragePhase currentPhase,
      long currentHp,
      long maxHp,
      double remainingPercent,
      Instant occurredAt) {
    public PhaseTransitionEvent {
      Objects.requireNonNull(previousPhase, "previousPhase");
      Objects.requireNonNull(currentPhase, "currentPhase");
      Objects.requireNonNull(occurredAt, "occurredAt");
      if (currentPhase.phaseIndex() <= previousPhase.phaseIndex()) {
        throw new IllegalArgumentException("Enrage phase transition must be strictly increasing");
      }
    }
  }

  private long trackedInstanceId = -1L;
  private EnragePhase currentPhase = EnragePhase.PHASE_0;

  public synchronized void reset(long instanceId) {
    this.trackedInstanceId = instanceId;
    this.currentPhase = EnragePhase.PHASE_0;
  }

  public synchronized long trackedInstanceId() {
    return trackedInstanceId;
  }

  public synchronized EnragePhase currentPhase() {
    return currentPhase;
  }

  public synchronized List<PhaseTransitionEvent> evaluate(
      long instanceId, long currentHp, long maxHp, Instant now) {
    Objects.requireNonNull(now, "now");
    if (instanceId <= 0L) {
      throw new IllegalArgumentException("instanceId must be positive");
    }
    if (maxHp <= 0L) {
      throw new IllegalArgumentException("maxHp must be positive");
    }
    if (trackedInstanceId != instanceId) {
      trackedInstanceId = instanceId;
      currentPhase = EnragePhase.PHASE_0;
    }
    long clampedHp = Math.max(0L, Math.min(currentHp, maxHp));
    EnragePhase target = EnragePhase.fromRemainingHp(clampedHp, maxHp);
    if (target.phaseIndex() <= currentPhase.phaseIndex()) {
      return List.of();
    }
    double remainingPct = computeRemainingPercent(clampedHp, maxHp);
    List<PhaseTransitionEvent> events = new ArrayList<>();
    for (int idx = currentPhase.phaseIndex() + 1; idx <= target.phaseIndex(); idx++) {
      EnragePhase prev = currentPhase;
      EnragePhase next = EnragePhase.byIndex(idx);
      currentPhase = next;
      events.add(
          new PhaseTransitionEvent(instanceId, prev, next, clampedHp, maxHp, remainingPct, now));
    }
    return List.copyOf(events);
  }

  public static double computeRemainingPercent(long currentHp, long maxHp) {
    if (maxHp <= 0L) {
      return 0.0;
    }
    long clampedHp = Math.max(0L, Math.min(currentHp, maxHp));
    return ((double) clampedHp * 100.0) / (double) maxHp;
  }
}

// 【模块职责】提供先验后锁的技能冷却风控胶囊，分离只读冷却预检、提交后写入及练习房减 CD 同步。
// 【上游入口与下游输出】供 CombatActionRouter 与 StagePracticeControl 接线调用；输出标准 FairPlay Signal，不改动战斗业务状态。
// 【线程模型与不变量】按 ownerId 分桶隔离并同步更新；precheckCooldown 绝不写入冷却表，仅 commitAcceptedCast 写入冷却截止时间与真实蓝耗。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更后运行 python3 server-source/build.py 与 org.jfzr.redteam.fuzz.L059_SkillCooldownCancelFuzzTest。

package org.jfzr.redteam.guards;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.fairplay.Signal;

/**
 * Check-then-commit cooldown guard preventing FairPlay false positives when {@code SkillCast.start}
 * rejects a cast or when {@code StagePracticeControl} reduces/clears practice room cooldowns.
 */
public final class L059_FairPlayCastSyncGuard {
  public static final int MAX_TRACKED_SKILLS = 256;
  public static final long MAX_PRACTICE_REDUCE_MS = 3_600_000L;
  private static final int COOLDOWN_WEIGHT = 60;
  private static final int RESOURCE_WEIGHT = 65;
  private static final int CAPACITY_WEIGHT = 60;

  private static final L059_FairPlayCastSyncGuard SHARED = new L059_FairPlayCastSyncGuard();

  private final ConcurrentHashMap<Long, OwnerCastState> owners = new ConcurrentHashMap<>();

  private static final class OwnerCastState {
    final Map<Integer, Long> readyUntilMs = new HashMap<>();
    long lastCommittedMpCost;
    long totalCommittedMpCost;
    long committedCastCount;
  }

  public static L059_FairPlayCastSyncGuard shared() {
    return SHARED;
  }

  /**
   * Read-only cooldown precheck invoked prior to {@code SkillCast.start}. Never allocates owner
   * state or writes to the cooldown table so rejected casts cannot poison subsequent retries.
   */
  public Signal precheckCooldown(long ownerId, int skillHash, long nowMs) {
    if (nowMs < 0L) {
      return new Signal(Signal.Kind.RESOURCE, RESOURCE_WEIGHT, nowMs, 0.0, false);
    }
    if (ownerId <= 0L) {
      return Signal.OK;
    }
    OwnerCastState state = owners.get(ownerId);
    if (state == null) {
      return Signal.OK;
    }
    synchronized (state) {
      Long readyUntil = state.readyUntilMs.get(skillHash);
      if (readyUntil != null && nowMs < readyUntil) {
        return new Signal(Signal.Kind.COOLDOWN, COOLDOWN_WEIGHT, readyUntil - nowMs, 0.0, false);
      }
      return Signal.OK;
    }
  }

  /**
   * Commits cooldown deadline and authoritative MP cost only after {@code SkillCast.start} /
   * {@code useSkill} returns {@code true}.
   */
  public Signal commitAcceptedCast(
      long ownerId, int skillHash, long nowMs, long cooldownMs, long authoritativeMpCost) {
    if (nowMs < 0L
        || cooldownMs < 0L
        || authoritativeMpCost < 0L
        || nowMs > Long.MAX_VALUE - cooldownMs) {
      return new Signal(Signal.Kind.RESOURCE, RESOURCE_WEIGHT, authoritativeMpCost, 0.0, false);
    }
    if (ownerId <= 0L) {
      return Signal.OK;
    }
    OwnerCastState state = owners.computeIfAbsent(ownerId, ignored -> new OwnerCastState());
    synchronized (state) {
      Long expectedReady = state.readyUntilMs.get(skillHash);
      if (expectedReady != null && nowMs < expectedReady) {
        return new Signal(
            Signal.Kind.COOLDOWN, COOLDOWN_WEIGHT, expectedReady - nowMs, 0.0, false);
      }
      state.readyUntilMs.values().removeIf(end -> end <= nowMs);
      if (state.readyUntilMs.size() >= MAX_TRACKED_SKILLS
          && !state.readyUntilMs.containsKey(skillHash)) {
        return new Signal(
            Signal.Kind.RESOURCE, CAPACITY_WEIGHT, state.readyUntilMs.size(), MAX_TRACKED_SKILLS - 1, false);
      }
      if (cooldownMs > 0L) {
        state.readyUntilMs.put(skillHash, nowMs + cooldownMs);
      } else {
        state.readyUntilMs.remove(skillHash);
      }
      state.lastCommittedMpCost = authoritativeMpCost;
      state.totalCommittedMpCost = saturatingAdd(state.totalCommittedMpCost, authoritativeMpCost);
      state.committedCastCount++;
      return Signal.OK;
    }
  }

  /**
   * Synchronizes practice room cooldown resets or reductions from
   * {@code StagePracticeControl.reduceCooldownsLocked}. A non-positive {@code reduceMs} clears all
   * cooldowns for the owner; a positive value shifts deadlines earlier (capped at 1 hour) and
   * removes entries that become ready at or before {@code nowMs}.
   */
  public int syncPracticeCooldownReduction(long ownerId, long reduceMs, long nowMs) {
    if (ownerId <= 0L) {
      return 0;
    }
    OwnerCastState state = owners.get(ownerId);
    if (state == null) {
      return 0;
    }
    synchronized (state) {
      int tracked = state.readyUntilMs.size();
      if (tracked == 0) {
        return 0;
      }
      if (reduceMs <= 0L) {
        state.readyUntilMs.clear();
        return tracked;
      }
      long cappedReduce = Math.min(reduceMs, MAX_PRACTICE_REDUCE_MS);
      long safeNow = Math.max(0L, nowMs);
      state.readyUntilMs.entrySet().removeIf(entry -> entry.getValue() - cappedReduce <= safeNow);
      state.readyUntilMs.replaceAll((skill, deadline) -> deadline - cappedReduce);
      return tracked;
    }
  }

  /**
   * Resolves authoritative MP cost matching {@code SkillCast.openCastWindow}: values in
   * {@code (0, 1]} represent a fraction of {@code maxMp}, whereas values {@code > 1} are flat MP.
   */
  public static long resolveAuthoritativeMpCost(double rawDefinitionMp, double maxMp) {
    if (!Double.isFinite(rawDefinitionMp) || rawDefinitionMp <= 0.0) {
      return 0L;
    }
    if (rawDefinitionMp <= 1.0) {
      if (!Double.isFinite(maxMp) || maxMp <= 0.0) {
        return 0L;
      }
      return (long) Math.ceil(rawDefinitionMp * maxMp);
    }
    return (long) Math.ceil(rawDefinitionMp);
  }

  public long remainingCooldownMs(long ownerId, int skillHash, long nowMs) {
    if (ownerId <= 0L || nowMs < 0L) {
      return 0L;
    }
    OwnerCastState state = owners.get(ownerId);
    if (state == null) {
      return 0L;
    }
    synchronized (state) {
      Long readyUntil = state.readyUntilMs.get(skillHash);
      if (readyUntil == null || nowMs >= readyUntil) {
        return 0L;
      }
      return readyUntil - nowMs;
    }
  }

  public long lastCommittedMpCost(long ownerId) {
    OwnerCastState state = owners.get(ownerId);
    if (state == null) {
      return 0L;
    }
    synchronized (state) {
      return state.lastCommittedMpCost;
    }
  }

  public long totalCommittedMpCost(long ownerId) {
    OwnerCastState state = owners.get(ownerId);
    if (state == null) {
      return 0L;
    }
    synchronized (state) {
      return state.totalCommittedMpCost;
    }
  }

  public long committedCastCount(long ownerId) {
    OwnerCastState state = owners.get(ownerId);
    if (state == null) {
      return 0L;
    }
    synchronized (state) {
      return state.committedCastCount;
    }
  }

  public int trackedSkillCount(long ownerId) {
    OwnerCastState state = owners.get(ownerId);
    if (state == null) {
      return 0;
    }
    synchronized (state) {
      return state.readyUntilMs.size();
    }
  }

  public void clearOwner(long ownerId) {
    if (ownerId > 0L) {
      owners.remove(ownerId);
    }
  }

  private static long saturatingAdd(long a, long b) {
    long sum = a + b;
    if (((a ^ sum) & (b ^ sum)) < 0L) {
      return Long.MAX_VALUE;
    }
    return sum;
  }
}

// 【模块职责】L059 技能冷却、0ms 连发与合法 Cancel 派生状态机防线胶囊。
// 【上游入口与下游输出】可单行接入 SkillCast.start 施法前门控；输出允许/拒绝判定与重试等待纳秒数。
// 【线程模型与不变量】按角色键在 ConcurrentHashMap 中隔离窗口并在单角色锁内更新；拒绝时绝不推进冷却或覆盖当前窗口。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后跑 python3 server-source/build.py 与 L059_SkillCooldownCancelFuzzTest。
package org.jfzr.redteam.guards;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.combat.SkillCast;

/** Independent defense capsule for cooldown, 0ms burst spam, and cancel-derivation enforcement. */
public final class L059_SkillCooldownCancelGuard {
  public static final long DEFAULT_GCD_NANOS = 150_000_000L;
  public static final long DEFAULT_MIN_CANCEL_WINDOW_NANOS = 120_000_000L;
  public static final long DEFAULT_ZERO_CD_FLOOR_NANOS = 300_000_000L;
  public static final long DEFAULT_ACTION_WINDOW_NANOS = 600_000_000L;

  public record Decision(boolean allowed, String reason, long retryAfterNanos) {
    public static Decision allow() {
      return new Decision(true, "OK", 0L);
    }

    public static Decision reject(String reason, long retryAfterNanos) {
      return new Decision(false, reason, Math.max(0L, retryAfterNanos));
    }
  }

  public record Policy(
      Map<String, Set<String>> allowedCancels,
      long gcdNanos,
      long minCancelWindowNanos,
      long zeroCooldownFloorNanos) {
    public Policy {
      Map<String, Set<String>> copied = new HashMap<>();
      if (allowedCancels != null) {
        for (Map.Entry<String, Set<String>> entry : allowedCancels.entrySet()) {
          if (entry.getKey() != null && !entry.getKey().isBlank() && entry.getValue() != null) {
            copied.put(entry.getKey(), Set.copyOf(entry.getValue()));
          }
        }
      }
      allowedCancels = Map.copyOf(copied);
      gcdNanos = Math.max(0L, gcdNanos);
      minCancelWindowNanos = Math.max(1L, minCancelWindowNanos);
      zeroCooldownFloorNanos = Math.max(1L, zeroCooldownFloorNanos);
    }

    public static Policy standard(Map<String, Set<String>> cancelGraph) {
      return new Policy(
          cancelGraph,
          DEFAULT_GCD_NANOS,
          DEFAULT_MIN_CANCEL_WINDOW_NANOS,
          DEFAULT_ZERO_CD_FLOOR_NANOS);
    }

    public boolean permitsCancel(String activeSkillId, String nextSkillId) {
      if (activeSkillId == null || nextSkillId == null || activeSkillId.equals(nextSkillId)) {
        return false;
      }
      Set<String> targets = allowedCancels.get(activeSkillId);
      return targets != null && targets.contains(nextSkillId);
    }
  }

  private static final class ActorWindow {
    final Map<String, Long> skillReadyUntil = new HashMap<>();
    String activeSkillId;
    long activeCastStartNanos;
    long activeWindowUntilNanos;
    long globalReadyUntilNanos;
  }

  public static final L059_SkillCooldownCancelGuard DEFAULT =
      new L059_SkillCooldownCancelGuard(Policy.standard(Map.of()));

  private final Policy policy;
  private final ConcurrentHashMap<Long, ActorWindow> actors = new ConcurrentHashMap<>();

  public L059_SkillCooldownCancelGuard(Policy policy) {
    if (policy == null) {
      throw new IllegalArgumentException("policy must not be null");
    }
    this.policy = policy;
  }

  public Decision evaluateAndCommit(
      long actorKey, SkillCast.Definition definition, long nowNanos, long actionDurationNanos) {
    if (actorKey <= 0L || definition == null || definition.id() == null || definition.id().isBlank()) {
      return Decision.reject("INVALID_ACTOR_OR_SKILL", 0L);
    }
    double cdSec = definition.cooldown();
    if (!Double.isFinite(cdSec) || cdSec < 0.0) {
      return Decision.reject("INVALID_COOLDOWN", 0L);
    }
    long effectiveCdNanos = Math.max(definition.ordinaryCooldownNanos(), policy.zeroCooldownFloorNanos());
    long windowNanos = actionDurationNanos > 0L ? actionDurationNanos : DEFAULT_ACTION_WINDOW_NANOS;
    ActorWindow state = actors.computeIfAbsent(actorKey, ignored -> new ActorWindow());
    synchronized (state) {
      return evaluateLocked(state, definition.id(), nowNanos, effectiveCdNanos, windowNanos);
    }
  }

  private Decision evaluateLocked(
      ActorWindow state, String skillId, long nowNanos, long effectiveCdNanos, long windowNanos) {
    Long skillReady = state.skillReadyUntil.get(skillId);
    if (skillReady != null && nowNanos - skillReady < 0L) {
      return Decision.reject("SKILL_ON_COOLDOWN", skillReady - nowNanos);
    }
    Decision activeCheck = checkActiveWindow(state, skillId, nowNanos);
    if (!activeCheck.allowed()) {
      return activeCheck;
    }
    if (state.activeSkillId != null && nowNanos - state.activeWindowUntilNanos >= 0L) {
      if (state.globalReadyUntilNanos != 0L && nowNanos - state.globalReadyUntilNanos < 0L) {
        return Decision.reject("GLOBAL_COOLDOWN", state.globalReadyUntilNanos - nowNanos);
      }
    }
    commitCast(state, skillId, nowNanos, effectiveCdNanos, windowNanos);
    return Decision.allow();
  }

  private Decision checkActiveWindow(ActorWindow state, String nextSkillId, long nowNanos) {
    if (state.activeSkillId == null || nowNanos - state.activeWindowUntilNanos >= 0L) {
      return Decision.allow();
    }
    long elapsed = nowNanos - state.activeCastStartNanos;
    if (elapsed < policy.minCancelWindowNanos()) {
      return Decision.reject(
          "CANCEL_TOO_EARLY_0MS_SPAM", policy.minCancelWindowNanos() - elapsed);
    }
    if (!policy.permitsCancel(state.activeSkillId, nextSkillId)) {
      return Decision.reject(
          "UNAUTHORIZED_CANCEL_TRANSITION", state.activeWindowUntilNanos - nowNanos);
    }
    return Decision.allow();
  }

  private void commitCast(
      ActorWindow state, String skillId, long nowNanos, long effectiveCdNanos, long windowNanos) {
    state.skillReadyUntil.put(skillId, nowNanos + effectiveCdNanos);
    state.activeSkillId = skillId;
    state.activeCastStartNanos = nowNanos;
    state.activeWindowUntilNanos = nowNanos + windowNanos;
    state.globalReadyUntilNanos = nowNanos + policy.gcdNanos();
  }

  public void resetActor(long actorKey) {
    actors.remove(actorKey);
  }
}

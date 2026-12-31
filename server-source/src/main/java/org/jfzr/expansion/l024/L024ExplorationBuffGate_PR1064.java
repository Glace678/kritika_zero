// 【模块职责】提供 L024 双路探索 Buff 互斥组唯一槽淘汰与服务端权威叠层/属性上限闸门。
// 【上游入口与下游输出】上游接收房间或角色激活请求，经白名单与解锁校验后只读调用 CombatModifiers 与 BuffTickScheduler。
// 【线程模型与不变量】按 scopeKey 分段加锁保证互斥组严格单槽；锁序固定为 ScopeTable -> 外部调度器，杜绝竞态双槽与死锁。
// 【修改后的验证入口】执行 python3 server-source/build.py 并运行 org.jfzr.expansion.L024ExplorationBuffGuardTest。

package org.jfzr.expansion.l024;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.combat.CombatModifiers;

/** Zero-trust server-authoritative mutex-group gate for CombatModifiers and BuffTickScheduler. */
public final class L024ExplorationBuffGate_PR1064 {
  public enum RejectReason {
    NONE,
    INVALID_REQUEST,
    BOSS_ONLY_EFFECT,
    NOT_WHITELISTED,
    EXPLORATION_LOCKED
  }

  public record ActivationRequest(
      String scopeKey,
      long characterId,
      int actorSerial,
      int casterSerial,
      String effectId,
      long nowMs) {}

  public record ActiveSlot(
      String effectId,
      String mutexGroup,
      String canonicalSourceKey,
      int stacks,
      long endTimeMs) {}

  public record GateDecision(
      boolean allowed,
      RejectReason rejectReason,
      String effectId,
      String mutexGroup,
      String canonicalSourceKey,
      String evictedEffectId,
      int appliedStacks,
      long endTimeMs,
      Map<String, Double> clampedDeltas,
      BuffTickScheduler.BuffSnapshot buffSnapshot) {
    static GateDecision rejected(RejectReason reason, String effectId) {
      return new GateDecision(
          false, reason, effectId == null ? "" : effectId, "", "", "", 0, 0L, Map.of(), null);
    }
  }

  private record SlotTransition(
      ActiveSlot nextSlot,
      String evictedEffectId,
      long effectiveRemainingMs,
      Map<String, Double> clampedDeltas) {}

  private static final class ScopeTable {
    final Map<String, ActiveSlot> activeByGroup = new HashMap<>();
  }

  private final L024ExplorationBuffPolicy policy;
  private final L024ExplorationEffectGuard_PR1064 unlockGuard;
  private final ConcurrentHashMap<String, ScopeTable> scopes = new ConcurrentHashMap<>();

  public L024ExplorationBuffGate_PR1064(
      L024ExplorationBuffPolicy policy, L024ExplorationEffectGuard_PR1064 unlockGuard) {
    if (policy == null || unlockGuard == null) {
      throw new IllegalArgumentException("policy and unlockGuard must not be null");
    }
    this.policy = policy;
    this.unlockGuard = unlockGuard;
  }

  public GateDecision applyToCombatModifiers(
      ActivationRequest request, CombatModifiers modifiers) {
    long modifierNow = request == null ? 0L : request.nowMs();
    return applyToCombatModifiers(request, modifiers, modifierNow, TimeUnit.MILLISECONDS);
  }

  /**
   * Explicitly ignores client-supplied source, stat deltas, and duration; uses server policy only.
   */
  public GateDecision applyToCombatModifiers(
      ActivationRequest request,
      String untrustedSource,
      Map<String, Double> untrustedDeltas,
      long untrustedDurationMs,
      CombatModifiers modifiers) {
    return applyToCombatModifiers(request, modifiers);
  }

  public GateDecision applyToCombatModifiers(
      ActivationRequest request,
      CombatModifiers modifiers,
      long modifierNow,
      TimeUnit modifierClockUnit) {
    if (modifiers == null || modifierClockUnit == null) {
      return GateDecision.rejected(RejectReason.INVALID_REQUEST, safeEffectId(request));
    }
    return executeGated(request, modifiers, null, modifierNow, modifierClockUnit);
  }

  public GateDecision applyToBuffScheduler(
      ActivationRequest request, BuffTickScheduler scheduler) {
    if (scheduler == null) {
      return GateDecision.rejected(RejectReason.INVALID_REQUEST, safeEffectId(request));
    }
    return executeGated(request, null, scheduler, 0L, TimeUnit.MILLISECONDS);
  }

  /** Explicitly ignores client-supplied BuffSpec fields; uses server policy only. */
  public GateDecision applyToBuffScheduler(
      ActivationRequest request,
      BuffTickScheduler.BuffSpec untrustedSpec,
      BuffTickScheduler scheduler) {
    return applyToBuffScheduler(request, scheduler);
  }

  public GateDecision applyDual(
      ActivationRequest request, CombatModifiers modifiers, BuffTickScheduler scheduler) {
    long modifierNow = request == null ? 0L : request.nowMs();
    return applyDual(request, modifiers, scheduler, modifierNow, TimeUnit.MILLISECONDS);
  }

  public GateDecision applyDual(
      ActivationRequest request,
      CombatModifiers modifiers,
      BuffTickScheduler scheduler,
      long modifierNow,
      TimeUnit modifierClockUnit) {
    if (modifiers == null || scheduler == null || modifierClockUnit == null) {
      return GateDecision.rejected(RejectReason.INVALID_REQUEST, safeEffectId(request));
    }
    return executeGated(request, modifiers, scheduler, modifierNow, modifierClockUnit);
  }

  public Optional<ActiveSlot> activeSlot(String scopeKey, String mutexGroup, long nowMs) {
    if (scopeKey == null || scopeKey.isBlank() || mutexGroup == null || mutexGroup.isBlank()) {
      return Optional.empty();
    }
    ScopeTable table = scopes.get(scopeKey.strip());
    if (table == null) {
      return Optional.empty();
    }
    synchronized (table) {
      ActiveSlot slot = table.activeByGroup.get(mutexGroup.strip());
      if (slot == null || nowMs >= slot.endTimeMs()) {
        table.activeByGroup.remove(mutexGroup.strip());
        return Optional.empty();
      }
      return Optional.of(slot);
    }
  }

  public int activeSlotCount(String scopeKey, long nowMs) {
    if (scopeKey == null || scopeKey.isBlank()) {
      return 0;
    }
    ScopeTable table = scopes.get(scopeKey.strip());
    if (table == null) {
      return 0;
    }
    synchronized (table) {
      table.activeByGroup.values().removeIf(slot -> nowMs >= slot.endTimeMs());
      return table.activeByGroup.size();
    }
  }

  public int evictScope(
      String scopeKey, int actorSerial, BuffTickScheduler scheduler, long nowMs) {
    if (scopeKey == null || scopeKey.isBlank()) {
      return 0;
    }
    ScopeTable table = scopes.get(scopeKey.strip());
    if (table == null) {
      return 0;
    }
    int evicted = 0;
    synchronized (table) {
      for (ActiveSlot slot : table.activeByGroup.values()) {
        if (scheduler != null) {
          scheduler.detachById(actorSerial, slot.effectId(), Integer.MAX_VALUE, nowMs);
        }
        evicted++;
      }
      table.activeByGroup.clear();
    }
    return evicted;
  }

  private GateDecision executeGated(
      ActivationRequest request,
      CombatModifiers modifiers,
      BuffTickScheduler scheduler,
      long modifierNow,
      TimeUnit modifierClockUnit) {
    RejectReason basicError = validateRequest(request);
    if (basicError != RejectReason.NONE) {
      return GateDecision.rejected(basicError, safeEffectId(request));
    }
    L024ExplorationBuffPolicy.BuffRule rule = policy.findRule(request.effectId()).orElse(null);
    if (rule == null) {
      return GateDecision.rejected(RejectReason.NOT_WHITELISTED, request.effectId().strip());
    }
    if (rule.explorationEffect()
        && !unlockGuard.isUnlocked(request.characterId(), rule.unlockEntryKey())) {
      return GateDecision.rejected(RejectReason.EXPLORATION_LOCKED, rule.effectId());
    }
    ScopeTable table = scopes.computeIfAbsent(request.scopeKey().strip(), ignored -> new ScopeTable());
    synchronized (table) {
      SlotTransition transition = computeTransition(table, rule, request.nowMs());
      BuffTickScheduler.BuffSnapshot snapshot = null;
      if (scheduler != null) {
        snapshot = applySchedulerLocked(request, rule, transition, scheduler);
      }
      if (modifiers != null) {
        applyModifiersLocked(transition, modifiers, modifierNow, modifierClockUnit);
      }
      ActiveSlot slot = transition.nextSlot();
      table.activeByGroup.put(rule.mutexGroup(), slot);
      return new GateDecision(
          true, RejectReason.NONE, slot.effectId(), slot.mutexGroup(), slot.canonicalSourceKey(),
          transition.evictedEffectId(), slot.stacks(), slot.endTimeMs(),
          transition.clampedDeltas(), snapshot);
    }
  }

  private RejectReason validateRequest(ActivationRequest request) {
    if (request == null || request.scopeKey() == null || request.scopeKey().isBlank()
        || request.effectId() == null || request.effectId().isBlank() || request.nowMs() < 0L) {
      return RejectReason.INVALID_REQUEST;
    }
    if (policy.isBossOnly(request.effectId())) {
      return RejectReason.BOSS_ONLY_EFFECT;
    }
    return RejectReason.NONE;
  }

  private SlotTransition computeTransition(
      ScopeTable table, L024ExplorationBuffPolicy.BuffRule rule, long nowMs) {
    ActiveSlot existing = table.activeByGroup.get(rule.mutexGroup());
    boolean expired = existing != null && nowMs >= existing.endTimeMs();
    if (expired) {
      table.activeByGroup.remove(rule.mutexGroup());
      existing = null;
    }
    String evicted = "";
    int nextStacks = 1;
    long nextEndTimeMs = saturatingAdd(nowMs, rule.maxDurationMs());
    if (existing != null && existing.effectId().equals(rule.effectId())) {
      nextStacks = Math.min(rule.maxStacks(), existing.stacks() + 1);
      if (!rule.refreshOnStack()) {
        nextEndTimeMs = existing.endTimeMs();
      }
    } else if (existing != null) {
      evicted = existing.effectId();
    }
    long remainingMs = Math.max(1L, nextEndTimeMs - nowMs);
    String sourceKey = L024ExplorationBuffPolicy.canonicalSourceKey(rule.mutexGroup());
    ActiveSlot nextSlot =
        new ActiveSlot(rule.effectId(), rule.mutexGroup(), sourceKey, nextStacks, nextEndTimeMs);
    Map<String, Double> clamped = policy.clampTotalStatDeltas(rule, nextStacks);
    return new SlotTransition(nextSlot, evicted, remainingMs, clamped);
  }

  private BuffTickScheduler.BuffSnapshot applySchedulerLocked(
      ActivationRequest request,
      L024ExplorationBuffPolicy.BuffRule rule,
      SlotTransition transition,
      BuffTickScheduler scheduler) {
    if (!transition.evictedEffectId().isEmpty()) {
      scheduler.detachById(
          request.actorSerial(), transition.evictedEffectId(), Integer.MAX_VALUE, request.nowMs());
    }
    detachStaleMutexBuffs(request.actorSerial(), rule, scheduler, request.nowMs());
    BuffTickScheduler.BuffSpec authoritativeSpec = new BuffTickScheduler.BuffSpec(
        rule.effectId(),
        rule.category(),
        1,
        rule.maxStacks(),
        rule.maxDurationMs(),
        0L,
        0.0,
        0.0,
        policy.authoritativePerStackDeltas(rule),
        rule.refreshOnStack(),
        false);
    return scheduler.applyBuff(
        request.actorSerial(), request.casterSerial(), authoritativeSpec, request.nowMs());
  }

  private void detachStaleMutexBuffs(
      int actorSerial,
      L024ExplorationBuffPolicy.BuffRule incomingRule,
      BuffTickScheduler scheduler,
      long nowMs) {
    List<BuffTickScheduler.BuffSnapshot> active = scheduler.activeBuffs(actorSerial, nowMs);
    for (BuffTickScheduler.BuffSnapshot snap : active) {
      if (snap.buffId().equals(incomingRule.effectId())) {
        continue;
      }
      Optional<L024ExplorationBuffPolicy.BuffRule> existingRule = policy.findRule(snap.buffId());
      if (existingRule.isPresent()
          && existingRule.get().mutexGroup().equals(incomingRule.mutexGroup())) {
        scheduler.detachById(actorSerial, snap.buffId(), Integer.MAX_VALUE, nowMs);
      }
    }
  }

  private void applyModifiersLocked(
      SlotTransition transition,
      CombatModifiers modifiers,
      long modifierNow,
      TimeUnit modifierClockUnit) {
    long durationInUnit = modifierClockUnit.convert(transition.effectiveRemainingMs(), TimeUnit.MILLISECONDS);
    long until = saturatingAdd(modifierNow, Math.max(1L, durationInUnit));
    modifiers.put(transition.nextSlot().canonicalSourceKey(), transition.clampedDeltas(), until);
  }

  private static String safeEffectId(ActivationRequest request) {
    if (request == null || request.effectId() == null) {
      return "";
    }
    return request.effectId().strip();
  }

  private static long saturatingAdd(long base, long delta) {
    long sum = base + delta;
    if (((base ^ sum) & (delta ^ sum)) < 0L) {
      return delta >= 0L ? Long.MAX_VALUE : Long.MIN_VALUE;
    }
    return sum;
  }
}

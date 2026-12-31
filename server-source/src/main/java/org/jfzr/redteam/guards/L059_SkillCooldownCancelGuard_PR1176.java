// 【模块职责】维护角色级跨房间单调技能冷却台账，隔离墙钟回拨并区分 0ms 同技连发与原版 Cancel 派生取消窗。
// 【上游入口与下游输出】供 SkillCast.start、StageCombatLoadout.bindCombatOnWriter 与 SpecialAttackStateService.handle 单行接入，输出不可变放行/拒绝判定。
// 【线程模型与不变量】全局台账使用 ConcurrentHashMap，单角色台账加锁保证判定与提交原子性；全链路仅依赖单调纳秒时钟。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改冷却或取消窗判定后，编译运行 L059_SkillCooldownCancelFuzzTest_PR1176 验证连发、切图与回拨场景。
package org.jfzr.redteam.guards;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * 角色级跨房间单调冷却与原版 Cancel 取消派生防护胶囊。
 */
public final class L059_SkillCooldownCancelGuard_PR1176 {
  public static final long DEFAULT_GLOBAL_COOLDOWN_NANOS = 150_000_000L;
  public static final long MAX_GLOBAL_LOCK_NANOS = 500_000_000L;
  public static final long DEFAULT_SPECIAL_ACTIVE_NANOS = 15_000_000_000L;
  public static final long DEFAULT_SPECIAL_COOLDOWN_NANOS = 30_000_000_000L;

  private static final L059_SkillCooldownCancelGuard_PR1176 SHARED =
      new L059_SkillCooldownCancelGuard_PR1176(System::nanoTime);

  public enum Reason {
    ALLOWED,
    ALLOWED_CANCEL_DERIVATIVE,
    INVALID_ARGUMENT,
    SAME_SKILL_COOLDOWN,
    GLOBAL_COOLDOWN,
    CANCEL_WINDOW_CLOSED,
    SPECIAL_ATTACK_COOLDOWN
  }

  public record Decision(boolean allowed, Reason reason, long remainingNanos, boolean bypassedGcd) {
    public static Decision allow(boolean bypassedGcd) {
      Reason code = bypassedGcd ? Reason.ALLOWED_CANCEL_DERIVATIVE : Reason.ALLOWED;
      return new Decision(true, code, 0L, bypassedGcd);
    }

    public static Decision reject(Reason reason, long remainingNanos) {
      return new Decision(false, reason, Math.max(0L, remainingNanos), false);
    }
  }

  public record CancelRule(
      String fromSkillId, String toSkillId, long windowStartNanos, long windowEndNanos) {
    public CancelRule {
      if (fromSkillId == null || fromSkillId.isBlank()) {
        throw new IllegalArgumentException("fromSkillId must not be blank");
      }
      if (toSkillId == null || toSkillId.isBlank()) {
        throw new IllegalArgumentException("toSkillId must not be blank");
      }
      if (fromSkillId.equals(toSkillId)) {
        throw new IllegalArgumentException("same skill cannot cancel into itself");
      }
      if (windowStartNanos < 0L || windowEndNanos < windowStartNanos) {
        throw new IllegalArgumentException("invalid cancel window");
      }
    }

    public boolean containsElapsed(long elapsedNanos) {
      return elapsedNanos >= windowStartNanos && elapsedNanos <= windowEndNanos;
    }
  }

  private record CancelPair(String fromSkillId, String toSkillId) {}

  private static final class CharacterLedger {
    final Map<String, Long> skillReadyAtNanos = new HashMap<>();
    String lastSkillId;
    long lastCastAtNanos;
    boolean hasGlobalLock;
    long globalReadyAtNanos;
    boolean hasSpecialCooldown;
    long specialCooldownUntilNanos;
    boolean hasSpecialActive;
    long specialActiveUntilNanos;

    void pruneExpired(long nowNanos) {
      Iterator<Map.Entry<String, Long>> it = skillReadyAtNanos.entrySet().iterator();
      while (it.hasNext()) {
        if (nowNanos - it.next().getValue() >= 0L) {
          it.remove();
        }
      }
      if (hasGlobalLock && nowNanos - globalReadyAtNanos >= 0L) {
        hasGlobalLock = false;
      }
      if (hasSpecialCooldown && nowNanos - specialCooldownUntilNanos >= 0L) {
        hasSpecialCooldown = false;
      }
      if (hasSpecialActive && nowNanos - specialActiveUntilNanos >= 0L) {
        hasSpecialActive = false;
      }
    }

    void clearTransientRoomAction() {
      lastSkillId = null;
      lastCastAtNanos = 0L;
      hasGlobalLock = false;
      globalReadyAtNanos = 0L;
    }

    void clearAll() {
      skillReadyAtNanos.clear();
      clearTransientRoomAction();
      hasSpecialCooldown = false;
      specialCooldownUntilNanos = 0L;
      hasSpecialActive = false;
      specialActiveUntilNanos = 0L;
    }
  }

  private final LongSupplier monotonicNanos;
  private final ConcurrentHashMap<Integer, CharacterLedger> ledgers = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<CancelPair, CancelRule> cancelRules = new ConcurrentHashMap<>();

  public L059_SkillCooldownCancelGuard_PR1176() {
    this(System::nanoTime);
  }

  public L059_SkillCooldownCancelGuard_PR1176(LongSupplier monotonicNanos) {
    this.monotonicNanos = Objects.requireNonNull(monotonicNanos, "monotonicNanos");
    registerDefaultCancelRules();
  }

  public static L059_SkillCooldownCancelGuard_PR1176 shared() {
    return SHARED;
  }

  private void registerDefaultCancelRules() {
    // 原版双斩等常见派生取消窗：40ms-145ms 内允许顺滑衔接，避开 0ms 瞬发外挂。
    registerCancelRule(new CancelRule("F_DoubleSlash", "F_DoubleSlash_AA", 40_000_000L, 145_000_000L));
    registerCancelRule(new CancelRule("F_DoubleSlash", "F_SpinSlash", 50_000_000L, 145_000_000L));
    registerCancelRule(new CancelRule("F_DoubleSlash", "F_UpperSlash", 45_000_000L, 145_000_000L));
  }

  public void registerCancelRule(CancelRule rule) {
    Objects.requireNonNull(rule, "rule");
    cancelRules.put(new CancelPair(rule.fromSkillId(), rule.toSkillId()), rule);
  }

  public Decision evaluateAndCommitSkillCast(
      int characterId, String skillId, long skillCooldownNanos) {
    return evaluateAndCommitSkillCast(
        characterId, skillId, skillCooldownNanos, DEFAULT_GLOBAL_COOLDOWN_NANOS);
  }

  public Decision evaluateAndCommitSkillCast(
      int characterId, String skillId, long skillCooldownNanos, long globalLockNanos) {
    if (characterId <= 0 || skillId == null || skillId.isBlank()
        || skillCooldownNanos < 0L || globalLockNanos < 0L) {
      return Decision.reject(Reason.INVALID_ARGUMENT, 0L);
    }
    long effectiveGcd = Math.min(globalLockNanos, MAX_GLOBAL_LOCK_NANOS);
    CharacterLedger ledger = ledgers.computeIfAbsent(characterId, ignored -> new CharacterLedger());
    synchronized (ledger) {
      long nowNanos = monotonicNanos.getAsLong();
      Decision sameSkill = checkSameSkillCooldown(ledger, skillId, nowNanos);
      if (sameSkill != null) {
        return sameSkill;
      }
      Decision gcdDecision = checkGlobalOrCancel(ledger, skillId, nowNanos);
      if (gcdDecision != null && !gcdDecision.allowed()) {
        return gcdDecision;
      }
      boolean bypassed = gcdDecision != null && gcdDecision.bypassedGcd();
      commitSkillCast(ledger, skillId, skillCooldownNanos, effectiveGcd, nowNanos);
      return Decision.allow(bypassed);
    }
  }

  private Decision checkSameSkillCooldown(
      CharacterLedger ledger, String skillId, long nowNanos) {
    Long readyAt = ledger.skillReadyAtNanos.get(skillId);
    if (readyAt == null) {
      return null;
    }
    long diff = nowNanos - readyAt;
    if (diff < 0L) {
      return Decision.reject(Reason.SAME_SKILL_COOLDOWN, -diff);
    }
    return null;
  }

  private Decision checkGlobalOrCancel(
      CharacterLedger ledger, String skillId, long nowNanos) {
    if (!ledger.hasGlobalLock) {
      return null;
    }
    long gcdDiff = nowNanos - ledger.globalReadyAtNanos;
    if (gcdDiff >= 0L) {
      return null;
    }
    if (ledger.lastSkillId == null) {
      return Decision.reject(Reason.GLOBAL_COOLDOWN, -gcdDiff);
    }
    CancelRule rule = cancelRules.get(new CancelPair(ledger.lastSkillId, skillId));
    if (rule == null) {
      return Decision.reject(Reason.GLOBAL_COOLDOWN, -gcdDiff);
    }
    long elapsedNanos = nowNanos - ledger.lastCastAtNanos;
    if (rule.containsElapsed(elapsedNanos)) {
      return Decision.allow(true);
    }
    return Decision.reject(Reason.CANCEL_WINDOW_CLOSED, -gcdDiff);
  }

  private void commitSkillCast(
      CharacterLedger ledger,
      String skillId,
      long skillCooldownNanos,
      long effectiveGcd,
      long nowNanos) {
    ledger.pruneExpired(nowNanos);
    if (skillCooldownNanos > 0L) {
      ledger.skillReadyAtNanos.put(skillId, nowNanos + skillCooldownNanos);
    }
    ledger.lastSkillId = skillId;
    ledger.lastCastAtNanos = nowNanos;
    ledger.hasGlobalLock = effectiveGcd > 0L;
    ledger.globalReadyAtNanos = nowNanos + effectiveGcd;
  }

  /**
   * 进出副本/重连绑定房间时调用。
   * 默认保留未到期长 CD 与必杀技冷却，仅清理房间内动作取消上下文；
   * 只有合法练习房显式重置（explicitPracticeReset = true）才允许清空全部冷却。
   */
  public void onRoomReset(int characterId, boolean explicitPracticeReset) {
    if (characterId <= 0) {
      return;
    }
    CharacterLedger ledger = ledgers.get(characterId);
    if (ledger == null) {
      return;
    }
    synchronized (ledger) {
      if (explicitPracticeReset) {
        ledger.clearAll();
        return;
      }
      ledger.clearTransientRoomAction();
      ledger.pruneExpired(monotonicNanos.getAsLong());
    }
  }

  public Decision tryTriggerSpecialAttack(int characterId) {
    return tryTriggerSpecialAttack(
        characterId, DEFAULT_SPECIAL_COOLDOWN_NANOS, DEFAULT_SPECIAL_ACTIVE_NANOS);
  }

  /**
   * 使用单调纳秒时钟判定并锁定必杀技冷却，完全免疫 NTP 墙钟回拨。
   */
  public Decision tryTriggerSpecialAttack(
      int characterId, long cooldownNanos, long activeDurationNanos) {
    if (characterId <= 0 || cooldownNanos < 0L || activeDurationNanos < 0L) {
      return Decision.reject(Reason.INVALID_ARGUMENT, 0L);
    }
    CharacterLedger ledger = ledgers.computeIfAbsent(characterId, ignored -> new CharacterLedger());
    synchronized (ledger) {
      long nowNanos = monotonicNanos.getAsLong();
      if (ledger.hasSpecialCooldown) {
        long diff = nowNanos - ledger.specialCooldownUntilNanos;
        if (diff < 0L) {
          return Decision.reject(Reason.SPECIAL_ATTACK_COOLDOWN, -diff);
        }
      }
      ledger.hasSpecialCooldown = cooldownNanos > 0L;
      ledger.specialCooldownUntilNanos = nowNanos + cooldownNanos;
      ledger.hasSpecialActive = activeDurationNanos > 0L;
      ledger.specialActiveUntilNanos = nowNanos + activeDurationNanos;
      return Decision.allow(false);
    }
  }

  public boolean isSpecialAttackOnCooldown(int characterId) {
    return remainingSpecialCooldownNanos(characterId) > 0L;
  }

  public long remainingSpecialCooldownNanos(int characterId) {
    if (characterId <= 0) {
      return 0L;
    }
    CharacterLedger ledger = ledgers.get(characterId);
    if (ledger == null) {
      return 0L;
    }
    synchronized (ledger) {
      if (!ledger.hasSpecialCooldown) {
        return 0L;
      }
      long diff = monotonicNanos.getAsLong() - ledger.specialCooldownUntilNanos;
      return diff < 0L ? -diff : 0L;
    }
  }

  public long remainingSkillCooldownNanos(int characterId, String skillId) {
    if (characterId <= 0 || skillId == null || skillId.isBlank()) {
      return 0L;
    }
    CharacterLedger ledger = ledgers.get(characterId);
    if (ledger == null) {
      return 0L;
    }
    synchronized (ledger) {
      Long readyAt = ledger.skillReadyAtNanos.get(skillId);
      if (readyAt == null) {
        return 0L;
      }
      long diff = monotonicNanos.getAsLong() - readyAt;
      return diff < 0L ? -diff : 0L;
    }
  }

  public void evictCharacter(int characterId) {
    if (characterId > 0) {
      ledgers.remove(characterId);
    }
  }
}
